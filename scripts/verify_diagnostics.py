"""Run after mvn package. Private MySQL, Redis, model and knowledge service on loopback only."""
import argparse
import base64
import contextlib
import hashlib
import http.client
import json
import os
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import subprocess
import tempfile
import threading
import time
from e2e_turn_requests import eventually, port, process, start_app

SECRET = 'local-test-only-' * 3


class Stub(BaseHTTPRequestHandler):
    fail_once = True

    def log_message(self, *args):
        pass

    def do_GET(self):
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.end_headers()
        self.wfile.write(json.dumps({'code': 0, 'data': {
            'answerable': False, 'decision': 'HANDOFF',
            'trace': {'bm25Hits': 5, 'knnHits': 3, 'rerankKept': 1},
            'hits': [{'id': 'test', 'excerpt': 'private-evidence', 'score': .99}]
        }}).encode())

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        if 'fail_once' in json.dumps(body) and Stub.fail_once:
            Stub.fail_once = False
            self.send_error(400)
            return
        self.send_response(200)
        self.send_header('Content-Type', 'text/event-stream')
        self.end_headers()
        time.sleep(.12)
        for delta, reason in [({'role': 'assistant', 'content': '测试回答'}, None), ({}, 'stop')]:
            data = dict(id='stub', object='chat.completion.chunk', model='local', created=1,
                        choices=[dict(index=0, delta=delta, finish_reason=reason)])
            if reason:
                data['usage'] = dict(prompt_tokens=100, completion_tokens=12, total_tokens=112)
            self.wfile.write(('data: '+json.dumps(data)+'\n\n').encode())
        self.wfile.write(b'data: [DONE]\n\n')


def api(p, path, payload=None, user='demo.one', method=None, expected=200):
    auth = base64.b64encode((user+':'+SECRET).encode()).decode()
    conn = http.client.HTTPConnection('127.0.0.1', p, timeout=20)
    try:
        conn.request(method or ('POST' if payload else 'GET'), path,
                     json.dumps(payload) if payload else None, {
                         'Authorization': 'Basic '+auth, 'Content-Type': 'application/json', 'X-Agent-Request': '1'})
        res = conn.getresponse()
        raw = res.read().decode()
        assert res.status == expected, (path, res.status, raw[:180])
        if 'text/event-stream' not in res.getheader('Content-Type', ''):
            return json.loads(raw) if raw else {}
        frames = {}
        for frame in raw.replace('\r','').split('\n\n'):
            parts = dict(line.split(':',1) for line in frame.splitlines() if ':' in line)
            if 'event' in parts and 'data' in parts:
                frames[parts['event'].strip()] = json.loads(parts['data'])
        return frames
    finally:
        conn.close()


def verify_browser(port, folder):
    from playwright.sync_api import sync_playwright, expect
    root = 'http://127.0.0.1:'+str(port)
    with sync_playwright() as p:
        b=p.chromium.launch(channel='chrome',headless=True)
        c=b.new_context(http_credentials={'username':'demo.one','password':SECRET}, viewport={'width':1440,'height':1000})
        errors=[]
        c.on('page',lambda page: page.on('pageerror',lambda error:errors.append(str(error))))
        page=c.new_page()
        page.goto(root+'/',wait_until='networkidle')
        page.set_default_timeout(3000)
        recent=c.request.get(root+'/api/diagnostics/recent').json()['items']
        expect(page.get_by_role('link', name='监控面板')).to_be_visible(timeout=1500)
        with c.expect_page() as monitor:
            page.get_by_role('link',name='监控面板').click()
        page=monitor.value
        page.wait_for_load_state('networkidle')
        expect(page.locator('.record')).to_have_count(len(recent))
        page.screenshot(path=folder/'monitor-desktop.png',full_page=True)
        page.select_option('#series','tokens')
        expect(page.locator('#legend')).to_contain_text('输入')
        expect(page.locator('#trend')).to_contain_text('112')
        page.select_option('#series','duration')
        expect(page.locator('#legend')).to_contain_text('整轮均值')
        page.select_option('#series','executions')
        page.select_option('#agent','learning-agent')
        expect(page.locator('.record')).to_have_count(len(recent)-1)
        page.select_option('#agent','')
        expect(page.locator('.record')).to_have_count(len(recent))
        page.select_option('#status','FAILED')
        expect(page.locator('.record')).to_have_count(1)
        expect(page.locator('#attempt')).to_have_value('1')
        page.select_option('#attempt','2')
        expect(page.locator('#attempt')).to_have_value('2')
        page.get_by_role('button',name='模型',exact=True).click()
        expect(page.locator('#nodes')).to_contain_text('模型调用')
        page.select_option('#status','DEGRADED')
        expect(page.locator('#nodes')).to_contain_text('调用知识平台')
        page.get_by_role('button',name='RAG',exact=True).click()
        page.locator('summary').filter(has_text='调用知识平台').click()
        expect(page.locator('#nodes')).to_contain_text('HANDOFF')
        page.set_viewport_size({'width':390,'height':844})
        assert page.evaluate('document.documentElement.scrollWidth <= innerWidth')
        page.screenshot(path=folder/'monitor-mobile.png',full_page=True)
        page.goto(root+'/',wait_until='networkidle')
        page.locator('#question').fill("你好")
        page.locator('#send-button').click()
        expect(page.locator('.assistant .message-content').last).to_have_text('测试回答')
        link=page.get_by_role('link', name='查看诊断').last
        with c.expect_page() as tab:
            link.click()
        panel=tab.value
        panel.wait_for_load_state('networkidle')
        expect(panel.locator('#nodes')).to_contain_text('模型调用')
        print('open from chat:',panel.url)
        page.reload(wait_until='networkidle')
        expect(link).to_be_visible()
        assert link.get_attribute('href') in panel.url
        assert not errors,errors
        print("PASS: chat, history, dashboard, retries, filters, mobile")
        b.close()


def verify(p, keep, browser):
    root = '/api/diagnostics/'
    assert api(p,root+'access')['enabled']
    assert api(p,root+'overview')['summary']['total'] == 0
    api(p,root+'overview?hours=0',expected=400)
    api(p,root+'recent?limit=101',expected=400)
    first = api(p,'/api/ask',{'question':'平台退款政策是什么？','requestId':'refund'})
    assert 'done' in first and 'delta' not in first
    tid = first['start']['turnId']
    eventually(lambda: len(api(p,root+'turns/'+tid)) == 1)
    row = api(p,root+'turns/'+tid)[0]
    assert row['answer_type']=='FALLBACK' and row['rag_calls']==1 and row['first_text_ms'] is None
    path = root+'executions/'+row['execution_id']
    detail = api(p,path)['detail']
    assert 'private-evidence' not in str(detail)
    assert any(n['attributes'].get('decision')=='HANDOFF' for n in detail['nodes'])
    api(p,path,user='demo.other',expected=404)
    assert not api(p,root+'turns/'+tid,user='demo.other')
    assert not api(p,root+'recent',user='demo.other')['items']
    ask = {'question':'我的订单 fail_once', 'requestId':'retry'}
    failed = api(p,'/api/ask',ask)
    assert 'error' in failed, failed
    retried = api(p,'/api/ask',ask)
    assert 'done' in retried and retried['start']['attemptNo']==2
    replay = api(p,'/api/ask',ask)['start']
    assert replay['replayed'] and replay['turnId']==failed['start']['turnId'] and replay['attemptNo']==2
    history = api(p,'/api/sessions/'+replay['sessionId'])['messages']
    assert history[-1]['attemptNo']==2 and history[-1]['turnId']==replay['turnId']
    turns = root+'turns/'+failed['start']['turnId']
    eventually(lambda: len(api(p,turns)) == 2)
    attempts = api(p,turns)
    assert [r['execution_status'] for r in attempts]==['SUCCEEDED','FAILED']
    assert attempts[0]['first_text_ms'] is not None and attempts[0]['model_calls']==1
    assert len(api(p,root+'recent?status=FAILED')['items'])==1
    assert len(api(p,root+'recent?agent=learning-agent')['items'])==2
    paged = api(p,root+'recent?limit=1')
    assert paged['more'] and len(paged['items'])==1
    assert 'detail' not in paged['items'][0] and 'fail_once' not in paged['items'][0]['preview']
    next_page = api(p,root+'recent?before='+str(paged['items'][0]['id']))
    assert not next_page['more'] and len(next_page['items'])==2
    assert [r['turn_id'] for r in api(p,root+'recent?status=DEGRADED')['items']]==[tid]
    overview = api(p,root+'overview')
    summary = overview['summary']
    assert summary['p95_ms']==max(a['total_ms'] for a in attempts+[row])
    assert summary['usage_count']==1 and summary['input_tokens']==100 and summary['output_tokens']==12
    assert sum(slot['total'] for slot in overview['trend'])==3
    assert sum(slot['input_tokens'] or 0 for slot in overview['trend'])==100
    assert summary['total']==3 and summary['succeeded']==2 and summary['failed']==1,summary
    assert api(p,root+'overview',user='demo.other')['summary']['total']==0
    print('PASS: platform refusal, retry, replay, isolation, dashboard counters',flush=True)
    if browser:
        verify_browser(p, Path('target'))
    if keep:
        print('Preview on http://127.0.0.1:'+str(p),flush=True)
        input()
    api(p,'/api/sessions/'+first['start']['sessionId'],method='DELETE')
    assert not api(p,root+'turns/'+tid)
    api(p,path,expected=404)
    print('PASS: session deletion')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--preview',action='store_true',help='hold until Enter for local browser checks')
    parser.add_argument('--browser',action='store_true',help='check desktop and mobile with Playwright and Chrome')
    args = parser.parse_args()
    with contextlib.ExitStack() as stack:
        d=Path(stack.enter_context(tempfile.TemporaryDirectory(prefix='diagnostic-it-',dir='/tmp')))
        print('Temporary test directory:',d,flush=True)
        mp,rp=port(),port()
        sql=['mysql','--no-defaults','--socket='+str(d/'m.sock'),'-uroot']
        base=['mysqld','--no-defaults','--datadir='+str(d/'db'),'--secure-file-priv=NULL']
        subprocess.run(base+['--initialize-insecure'],check=True,stderr=(d/'init.log').open('w'))
        stack.enter_context(process(base+['--socket='+str(d/'m.sock'),'--port='+str(mp),
                '--pid-file='+str(d/'m.pid'),'--mysqlx=OFF','--bind-address=127.0.0.1'],None,d/'mysql.log'))
        eventually(lambda: (d/'m.sock').exists() and subprocess.run(sql+['-e','SELECT 1'],
                        stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL).returncode==0)
        subprocess.run(sql+['-e',"CREATE DATABASE diagnostics; CREATE USER 'demo'@'127.0.0.1' IDENTIFIED BY 'local-only'; "
                              "GRANT ALL ON diagnostics.* TO 'demo'@'127.0.0.1';"],check=True)
        stack.enter_context(process(['redis-server','--port',str(rp),'--bind','127.0.0.1',
                    '--save','','--appendonly','no','--dir',str(d)],None,d/'redis.log'))
        stub=stack.enter_context(ThreadingHTTPServer(('127.0.0.1',0),Stub))
        threading.Thread(target=stub.serve_forever,daemon=True).start()
        stack.callback(stub.shutdown)
        url='http://127.0.0.1:'+str(stub.server_port)
        env={k:v for k,v in os.environ.items() if k in ('JAVA_HOME','HOME','PATH','LANG','TMPDIR')}
        env.update(AGENT_DB_URL=f'jdbc:mysql://127.0.0.1:{mp}/diagnostics?allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai',
              AGENT_DB_USERNAME='demo',AGENT_DB_PASSWORD='local-only', AGENT_MODEL_BASE_URL=url+'/v1',
              AGENT_MODEL_API_KEY='mock',AGENT_MODEL_NAME='local',AGENT_REDIS_URL=f'redis://127.0.0.1:{rp}',
              AGENT_KNOWLEDGE_ENABLED='true',RAG_SEARCH_URL=url+'/search',KB_CS_KEY='mock',KB_CS_SECRET='mock',
              AGENT_DIAGNOSTICS_ENABLED='true',AGENT_MEMORY_ACCOUNTS=','.join(
                u+':'+hashlib.sha256(SECRET.encode()).hexdigest() for u in ['demo.one','demo.other']))
        if args.preview:
            env['SPRING_WEB_RESOURCES_STATIC_LOCATIONS'] = (Path('src/main/resources/static').resolve().as_uri() + '/')
        verify(start_app(stack,d,env,'app'), args.preview, args.browser)
        env.pop('AGENT_MEMORY_ACCOUNTS')
        env.pop('AGENT_DIAGNOSTICS_ENABLED')
        disabled = start_app(stack,d,env,'disabled')
        assert not api(disabled,'/api/diagnostics/access')['enabled']
        api(disabled,'/api/diagnostics/overview',expected=403)
        local = start_app(stack,d,dict(env,SPRING_PROFILES_ACTIVE='monitor-local'),'local')
        assert api(local,'/api/diagnostics/access')['enabled']
        assert api(local,'/api/diagnostics/overview')['summary']['total']==0
        assert 'done' in api(local,'/api/ask',{'question':'你好','requestId':'local'})
        eventually(lambda: api(local,'/api/diagnostics/overview')['summary']['total']==1)
        print('PASS: disabled and local-only modes')


if __name__ == '__main__':
    main()
