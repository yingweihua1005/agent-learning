"""Two real JVMs, MySQL and Redis. Deterministic local OpenAI, embedding and ES protocol doubles."""
import base64
import contextlib
import hashlib
import http.client
import http.server
import json
import os
import pathlib
import secrets
import tempfile
import threading
import time
import uuid
from e2e_turn_requests import ROOT, eventually, mysql, port, process, start_app

USER = 'alpha.lin'
OTHER = 'beta.lin'
SECRET = secrets.token_hex(32)
PREF = '以后默认用中文'
EVENT = '我们完成了滚动摘要改造'


class Remote(http.server.BaseHTTPRequestHandler):
    calls = []
    docs = {}
    fail_search = False
    batches = []
    wait = threading.Event()
    started = threading.Event()

    def log_message(self, *args):
        pass

    def reply(self, body):
        self.send_response(200)
        self.send_header('Content-Type','application/json')
        self.end_headers()
        self.wfile.write(json.dumps(body).encode())

    def do_DELETE(self):
        self.docs.pop(self.path.split('/')[-1],None)
        self.reply({'result':'deleted'})

    def do_PUT(self):
        body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        if '/_doc/' in self.path:
            self.docs[self.path.split('/')[-1]]=body
        self.reply({'acknowledged':True})

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        if self.path.endswith('embeddings'):
            return self.reply({'data':[{'embedding':[0.1,0.5,0.4]}]})
        if self.path.endswith('_search'):
            if self.fail_search:
                self.send_error(503)
                return
            assert body['knn']['filter']['term']['owner']
            # Intentionally return every tenant to verify MySQL reauthorization.
            return self.reply({'hits':{'hits':[{'_id':k} for k in self.docs]}})
        msgs=body['messages']
        if not body.get('stream'):
            rows=json.loads(msgs[-1]['content'])
            self.batches.append(rows)
            candidates=[]
            for row in rows:
                if EVENT in row['text']:
                    candidates.append(dict(key='episode',value=EVENT,evidence=EVENT,source=row['id']))
                if '延迟' in row['text']:
                    self.started.set()
                    self.wait.wait(15)
                    candidates.append(dict(key='preference.detail',value='详细',evidence='以后详细回答',source=row['id']))
            return self.reply({'choices':[{'message':{'content':json.dumps({'memories':candidates})}}]})
        self.calls.append(body)
        self.send_response(200)
        self.send_header('Content-Type','text/event-stream')
        self.end_headers()
        def chunk(delta, reason=None):
            data=dict(id='chatcmpl-1',object='chat.completion.chunk',model='local',created=1,
                      choices=[dict(index=0,delta=delta,finish_reason=reason)])
            self.wfile.write(('data: '+json.dumps(data)+'\n\n').encode())
        if msgs[-1].get('content')==PREF and body.get('tools'):
            args=dict(key='preference.language',value='中文',evidence=PREF)
            tool=dict(index=0,id='call_1',type='function',function=dict(name='memory_save',arguments=json.dumps(args)))
            chunk(dict(role='assistant',tool_calls=[tool]))
            chunk({},'tool_calls')
        else:
            chunk(dict(role='assistant',content='确认回复'))
            chunk({},'stop')
        self.wfile.write(b'data: [DONE]\n\n')


def api(p,path='/api/memory',body=None,user=USER,expected=200,method=None):
    conn=http.client.HTTPConnection('127.0.0.1',p,timeout=75)
    headers={'Content-Type':'application/json','X-Agent-Request':'1'}
    if user:
        headers['Authorization']='Basic '+base64.b64encode((user+':'+SECRET).encode()).decode()
    conn.request(method or ('POST' if body else 'GET'),path,json.dumps(body).encode() if body else None,headers)
    r=conn.getresponse()
    raw=r.read().decode()
    conn.close()
    assert r.status==expected,(r.status,path,raw[:300])
    if 'text/event-stream' in r.getheader('Content-Type',''):
        assert 'event:done' in raw,raw[:400]
        return json.loads(raw.split('data:')[1].split('\n')[0])['sessionId']
    return json.loads(raw) if raw else None


def verify(a,b,sql):
    def change(action,**values):
        return api(b,body=dict(action=action,revision=api(a)['revision'],**values))
    def ask(q,key,user=USER):
        return api(a,'/api/ask',dict(question=q,requestId=key),user)
    api(a,user=None,expected=401)
    assert not api(a)['enabled']
    change('ENABLE')
    api(b,body=dict(action='PAUSE',revision=0),expected=409)
    sql("CREATE TRIGGER fail_memory BEFORE INSERT ON agent_memory_item FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test rollback'")
    try:
        ask(PREF,'req001')
        raise RuntimeError('write failure unnoticed')
    except AssertionError as e:
        assert 'event:error' in str(e),e
    finally:
        sql("DROP TRIGGER fail_memory")
    assert sql("select status from turn where request_id='req001'")=='FAILED'
    assert sql("select count(*) from agent_memory_job")=='0' and not api(a)['items']
    session=ask(PREF,'req001')
    assert sql("select attempt_no from turn where request_id='req001'")=='2'
    print('PASS forced transaction rollback and retry')
    assert api(b)['items'][0]['value_text']=='中文',len(Remote.calls)
    count=len(Remote.calls)
    assert ask(PREF,'req001')==session and len(Remote.calls)==count
    assert sql("select count(*) from agent_memory_job where kind='DISTILL'")=='1'
    print('PASS tool, transaction, replay, optimistic locking')
    ask(EVENT,'req002')
    assert 'preference.language=中文' in json.dumps(Remote.calls[-1],ensure_ascii=False)
    eventually(lambda: bool(Remote.docs),20)
    ask('上次改造了什么','req003')
    assert EVENT in json.dumps(Remote.calls[-1],ensure_ascii=False)
    api(b,'/api/sessions/'+session,user=OTHER,expected=404)
    api(b,body={'action':'ENABLE','revision':0},user=OTHER)
    ask('上次改造了什么','req003',OTHER)
    other=json.dumps(Remote.calls[-1],ensure_ascii=False)
    assert EVENT not in other and 'preference.language=中文' not in other
    print('PASS distillation, embedding, recall, tenant isolation including hostile search hits')
    Remote.fail_search=True
    ask('之前的滚动摘要怎么改的','req009')
    assert EVENT in json.dumps(Remote.calls[-1],ensure_ascii=False)
    assert 'preference.language=中文' in json.dumps(Remote.calls[-1],ensure_ascii=False)
    Remote.fail_search=False
    print('PASS degraded search preserves chat and profile')
    key='preference.language'
    change('SET',key=key,value='英文')
    ask(PREF,'req004')
    assert api(a)['items'][0]['value_text']=='英文'
    change('BLOCK',key=key)
    ask(PREF,'req005')
    assert api(a)['items'][0]['state']=='BLOCKED'
    change('UNBLOCK',key=key)
    assert not api(a)['items']
    change('DELETE_EPISODE',id=api(a)['episodes'][0]['id'])
    eventually(lambda:not Remote.docs,10)
    n=len(Remote.batches)
    ask(EVENT,'req006')
    eventually(lambda:any(r['text']==EVENT for batch in Remote.batches[n:] for r in batch),15)
    change('PAUSE')
    ask('上次怎么说','req007')
    assert not Remote.calls[-1].get('tools') and not api(a)['episodes']
    print('PASS manual priority, block, tombstone, ES delete, pause')
    change('ENABLE')
    ask('以后详细回答，延迟','req008')
    assert Remote.started.wait(15)
    change('CLEAR')
    change('ENABLE')
    Remote.wait.set()
    time.sleep(1)
    assert not api(a)['items'] and not api(a)['episodes']
    print('PASS clear and re-enable during model execution')
    source=ask('我们修复了跨会话缓存故障','req010')
    api(b,'/api/sessions/'+source,method='DELETE')
    assert sql("SELECT COUNT(*) FROM agent_memory_job WHERE session_id='"+source+"'")=='0'
    print('PASS delete source cancels pending distillation')


def verify_ui(port_number):
    from playwright.sync_api import sync_playwright
    with sync_playwright() as pw:
        browser = pw.chromium.launch()
        page = browser.new_page(http_credentials={'username':OTHER,'password':SECRET},
                                viewport={'width':390,'height':844})
        page.set_default_timeout(8000)
        page.goto(f'http://127.0.0.1:{port_number}/')
        page.locator('#manage-memory').click()
        page.locator('select[aria-label="属性"]').select_option('preference.code')
        page.locator('select[aria-label="属性值"]').select_option('Python')
        page.get_by_text('保存或更改').click()
        page.get_by_text('代码示例 · Python（手动）').wait_for()
        page.get_by_text('删除并屏蔽',exact=True).click()
        page.get_by_text('解除屏蔽').wait_for()
        page.get_by_text('暂停记忆',exact=True).click()
        page.get_by_text('开启记忆',exact=True).wait_for()
        assert page.locator('#memory').evaluate('e => e.scrollWidth <= e.clientWidth')
        page.locator('#memory-close').click()
        page.locator('#question').fill('问答验证')
        page.locator('#send-button').click()
        page.get_by_text('确认回复',exact=True).first.wait_for()
        browser.close()
        print('PASS Chromium mobile settings, manual edit, delete, pause, chat')


def live_smoke(a,b):
    api(a,body=dict(action='ENABLE', revision=0))
    q='请记住，以后默认用中文。我们完成了滚动摘要改造。只需简短回复。'
    api(a,'/api/ask',dict(question=q,requestId='live1'))
    initial=api(b)
    print('live model tool origins', [v['origin'] for v in initial['items']],flush=True)
    eventually(lambda:api(b)['episodes'] or api(b)['failed'],85)
    data=api(b)
    print('live model episode count',len(data['episodes']),'failed tasks',data['failed'],flush=True)
    assert any(v['value_text']=='中文' and v['origin']=='TOOL' for v in data['items'])
    assert data['episodes'] and '滚动摘要' in data['episodes'][0]['content']
    print('PASS live tool, evidence check and distillation')


def main():
    live=os.environ.get('MEMORY_LIVE_MODEL')=='1'
    local_model={}
    for line in (ROOT/'.env').read_text().splitlines() if (ROOT/'.env').exists() else []:
        k,_,v=line.partition('=')
        if live and k in ('AGENT_MODEL_BASE_URL','AGENT_MODEL_API_KEY','AGENT_MODEL_NAME'):
            local_model[k]=v.strip().strip('"').strip("'")
        if k in ('AGENT_DB_USERNAME','AGENT_DB_PASSWORD'):
            os.environ.setdefault(k,v.strip().strip('"').strip("'"))
    db='memory_e2e_'+uuid.uuid4().hex
    directory=pathlib.Path(tempfile.mkdtemp(prefix='memory-e2e-'))
    print('private logs',directory,flush=True)
    mysql(f'CREATE DATABASE {db} CHARACTER SET utf8mb4')
    with contextlib.ExitStack() as stack:
        stack.callback(mysql,'DROP DATABASE '+db)
        relay=stack.enter_context(http.server.ThreadingHTTPServer(('127.0.0.1',0),Remote))
        threading.Thread(target=relay.serve_forever,daemon=True).start()
        stack.callback(relay.shutdown)
        rp=port()
        stack.enter_context(process(['redis-server','--port',str(rp),'--bind','127.0.0.1','--save','',
                       '--appendonly','no','--dir',str(directory)],None,directory/'redis.log'))
        url='http://127.0.0.1:'+str(relay.server_port)
        accounts=','.join(u+':'+hashlib.sha256(SECRET.encode()).hexdigest() for u in (USER,OTHER))
        env=dict(os.environ,AGENT_DB_URL=f'jdbc:mysql://127.0.0.1:3306/{db}?serverTimezone=Asia/Shanghai',
            AGENT_REDIS_URL=f'redis://127.0.0.1:{rp}',AGENT_MEMORY_ACCOUNTS=accounts,
            AGENT_MODEL_BASE_URL=url+'/v1',AGENT_MODEL_NAME='local',AGENT_MODEL_API_KEY='test',
            MEMORY_ES_URL=url+'/memory',MEMORY_EMBEDDING_URL=url+'/embeddings',MEMORY_EMBEDDING_MODEL='local',
            MEMORY_ES_API_KEY='',MEMORY_EMBEDDING_KEY='',MEMORY_IDLE_SECONDS='2',MEMORY_POLL_MS='250')
        if live:
            import urllib.parse
            endpoint=urllib.parse.urlsplit(local_model['AGENT_MODEL_BASE_URL'])
            if endpoint.scheme!='https' or endpoint.hostname!='api.deepseek.com':
                raise RuntimeError('Unexpected endpoint')
            env.update(local_model)
        a=start_app(stack,directory,env,'a')
        b=start_app(stack,directory,env,'b')
        if live:
            live_smoke(a,b)
            return
        verify(a,b,lambda query:mysql(query,db))
        if os.environ.get('MEMORY_TEST_UI')=='1':
            verify_ui(a)


if __name__=='__main__':
    main()
