"""Local E2E: isolated schema + ephemeral Redis + two app processes + counted real model calls."""
import concurrent.futures
import contextlib
import http.client
import http.server
import json
import os
import pathlib
import socket
import subprocess
import tempfile
import threading
import time
import urllib.parse
import uuid
from test_turn_migration import ROOT, mysql


def port():
    with socket.socket() as s:
        s.bind(('127.0.0.1', 0))
        return s.getsockname()[1]


def eventually(check, timeout=40):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            if check():
                return
        except OSError:
            pass
        time.sleep(.2)
    raise AssertionError(f'timeout waiting for {check}')


class Relay(http.server.BaseHTTPRequestHandler):
    """Count requests at the model boundary. Forward only synthetic inputs to the configured service."""
    calls = []
    delay = 0

    def log_message(self, *args):
        pass

    def do_POST(self):
        base = urllib.parse.urlsplit(os.environ['AGENT_MODEL_BASE_URL'])
        assert base.scheme == 'https' and self.path.endswith('/chat/completions')
        body = self.rfile.read(int(self.headers['Content-Length']))
        summary = '你负责整理客服历史' in json.dumps(json.loads(body), ensure_ascii=False)
        self.calls.append('summary' if summary else 'chat')
        time.sleep(self.delay)
        upstream = http.client.HTTPSConnection(base.hostname, base.port, timeout=55)
        try:
            upstream.request('POST', self.path, body, {
                'Content-Type': 'application/json',
                'Authorization': 'Bearer ' + os.environ['AGENT_MODEL_API_KEY']})
            res = upstream.getresponse()
            self.send_response(res.status)
            self.send_header('Content-Type', res.getheader('Content-Type'))
            self.end_headers()
            if res.status != 200:
                print('upstream HTTP', res.status)
            for line in res:
                self.wfile.write(line)
                self.wfile.flush()
        except (ConnectionResetError, BrokenPipeError):
            pass
        finally:
            upstream.close()


@contextlib.contextmanager
def process(args, env, log):
    with open(log, 'w') as out:
        proc = subprocess.Popen(args, env=env, stdout=out, stderr=subprocess.STDOUT)
        try:
            yield proc
        finally:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(10)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()


def request_http(p, path, data=None, method='GET', disconnect=False):
    conn = http.client.HTTPConnection('127.0.0.1', p, timeout=90)
    try:
        conn.request(method, path, json.dumps(data).encode() if data else None,
                     {'Content-Type': 'application/json'})
        res = conn.getresponse()
        if disconnect:
            assert res.status == 200
            res.readline()
            return
        raw = res.read().decode()
        if 'text/event-stream' not in res.getheader('Content-Type', ''):
            return res.status, json.loads(raw) if raw else {}
        events = {}
        for frame in raw.replace('\r','').split('\n\n'):
            parts = dict(line.split(':', 1) for line in frame.splitlines() if ':' in line)
            if 'event' in parts and 'data' in parts:
                events[parts['event'].strip()] = json.loads(parts['data'])
        return res.status, events
    finally:
        conn.close()


def ask(p, key, question, session=None, disconnect=False):
    data = dict(question=question, sessionId=session, requestId=key)
    return request_http(p, '/api/ask', data, 'POST', disconnect)


def done(result):
    code, events = result
    assert code == 200 and 'done' in events, (code, events.get('error'), list(events))
    assert events['done']['answer']
    return events['done']['sessionId']


def start_app(stack, directory, env, name):
    p = port()
    log = directory / (name+'.log')
    jar = next((ROOT/'target').glob('agent-learning-*.jar'))
    proc = stack.enter_context(process(['java', '-jar', str(jar), '--server.address=127.0.0.1',
                                        '--server.port='+str(p)], env, log))

    def ready():
        if proc.poll() is not None:
            raise RuntimeError('App failed, check ' + str(log))
        return request_http(p, '/actuator/health')[0] == 200
    eventually(ready)
    return p


def verify_cache_lease(rp):
    script = ROOT/'src/main/resources/redis/save-owned-state.lua'
    def redis(*args):
        return subprocess.check_output(['redis-cli','-h','127.0.0.1','-p',str(rp),*args],text=True).strip()
    redis('SET','lease-test','successor')
    redis('SET','version-test','7')
    redis('SET','state-test','new')
    def attempt(token,version):
        return redis('--eval',str(script),'lease-test','state-test','version-test','index-test',
                     ',',token,version,'next','agent_state','60')
    assert attempt('expired','7')=='-1'
    assert attempt('successor','6')=='-1'
    assert redis('GET','state-test')=='new'
    assert attempt('successor','7')=='8'
    assert redis('GET','state-test')=='next'
    print('PASS Redis stale token and stale version both rejected')


def tests(a, b, sql, redis_port):
    q = '请只回复数字7291。' + '这是测试，请记住订单编号7291。'*16
    def first(i):
        return ask([a,b][i%2], 'first', q)
    with concurrent.futures.ThreadPoolExecutor(20) as pool:
        results = list(pool.map(first,range(20)))
    print('concurrent first', [r[0] for r in results], Relay.calls)
    assert all(r[0] in (200,409) for r in results)
    r = next(r for r in results if r[0]==200)
    s = done(r)
    assert sql('SELECT COUNT(*) FROM agent_conversation') == '1'
    assert sql('SELECT COUNT(*) FROM turn') == '1'
    assert sql("SELECT COUNT(*) FROM turn WHERE status='SUCCEEDED' AND model_name IS NOT NULL AND "
               "request_payload->>'$.schemaVersion'=1 AND execution_config->>'$.stream'='true' AND "
               "LENGTH(request_hash)=64 AND attempt_no=1") == '1'
    replay = ask(b,'first',q)
    assert done(replay)==s and replay[1]['done']==r[1]['done'] and 'delta' not in replay[1]
    assert Relay.calls==['chat'], Relay.calls
    assert ask(b,'first','changed',s)[0]==409
    assert ask(b,'new','x',str(uuid.uuid4()))[0]==404
    print('PASS lost first response, cross-instance replay, changed question, missing session, calls=1')
    # Clear only the disposable server's conversation keys.
    redis = ['redis-cli','-h','127.0.0.1','-p',str(redis_port)]
    keys = subprocess.check_output(redis+['KEYS','*'+s+'*'],text=True).splitlines()
    assert any('state:' in k for k in keys)
    subprocess.check_call(redis+['DEL']+keys,stdout=subprocess.DEVNULL)
    follow = ask(b,'follow','刚才我要求记住的订单编号是多少？只回复数字。',s)
    assert done(follow)==s and '7291' in follow[1]['done']['answer']
    assert done(ask(b,'same',q,s))==s
    print('summary', Relay.calls, sql("SELECT memory_summary_through_id,memory_summary_failures FROM agent_conversation"))
    assert sql("SELECT COUNT(*) FROM agent_conversation WHERE memory_summary_through_id>0")=='1'
    page = request_http(a,'/api/sessions/'+s+'?limit=1')[1]
    assert len(page['messages'])==2 and page['nextBeforeTurnId']
    prev = request_http(b,'/api/sessions/'+s+'?limit=1&beforeTurnId='+str(page['nextBeforeTurnId']))[1]
    assert prev['messages'][0]['turnId'] != page['messages'][0]['turnId']
    print('PASS Redis cold restore, same question with new key, rolling summary, history cursor')
    other = done(ask(b,None,'只回复OK'))
    assert ask(a,'first',q,other)[0]==409
    assert sql('SELECT COUNT(*) FROM turn WHERE request_id IS NULL')=='1'
    print('PASS old client + wrong session')
    Relay.delay=2
    ask(a,'cancel','只回复ABC',other,True)
    eventually(lambda: sql("SELECT status FROM turn WHERE request_id='cancel'")=='INTERRUPTED',12)
    Relay.delay=0
    original=sql("SELECT CONCAT(id,turn_id) FROM turn WHERE request_id='cancel'")
    assert done(ask(b,'cancel','只回复ABC',other))==other
    assert sql("SELECT CONCAT(id,turn_id) FROM turn WHERE request_id='cancel' AND attempt_no=2 AND status='SUCCEEDED'")==original
    print('PASS disconnect, same row retry, attempt=2')
    assert request_http(a,'/api/sessions/'+s,method='DELETE')[0]==200
    assert ask(b,'first',q)[0]==404
    assert sql("SELECT COUNT(*) FROM turn WHERE status='DELETED' AND user_message IS NULL AND request_hash IS NULL AND answer IS NULL AND session_id IS NULL")=='3'
    print('PASS deletion & replay denied')
    # Use a real timeout on one instance. The other has a normal generation deadline.
    Relay.delay = 9
    timeout_q = '请只回答数字58'
    expired = ask(a,'timeout',timeout_q)
    Relay.delay = 0
    assert expired[0]==200 and expired[1]['error']['retryable'], expired[0]
    sid = expired[1]['start']['sessionId']
    prior=sql("SELECT turn_id FROM turn WHERE request_id='timeout' AND status='FAILED'")
    assert prior and done(ask(b,'timeout',timeout_q))==sid
    assert sql("SELECT turn_id FROM turn WHERE request_id='timeout' AND status='SUCCEEDED' AND attempt_no=2")==prior
    print('PASS real generation timeout → FAILED → same-key retry, attempt=2')

    # Synthetic old bindings and abandoned execution injected only into this disposable schema.
    sql(f"""INSERT INTO turn (user_id,session_id,request_id,request_hash,request_payload,status,attempt_no)
        VALUES ('agent-learning-user','{sid}','legacy',SHA2('只回答1',256),JSON_OBJECT('schemaVersion',0),'LEGACY_BOUND',0);
        INSERT INTO turn (user_id,session_id,turn_id,user_message,request_id,request_hash,request_payload,
           status,attempt_no,attempt_started_at,created_at)
        VALUES ('agent-learning-user','{sid}',UUID(),'旧提问','orphan',SHA2('旧提问',256),JSON_OBJECT('schemaVersion',0),
           'RUNNING',1,NOW()-INTERVAL 1 HOUR,NOW()-INTERVAL 1 HOUR);
        UPDATE agent_conversation SET active_turn_id=(SELECT turn_id FROM turn WHERE request_id='orphan'),
        active_attempt_no=1 WHERE session_id='{sid}'""")
    eventually(lambda: sql("SELECT status FROM turn WHERE request_id='orphan'")=='INTERRUPTED',10)
    assert sql(f"SELECT COUNT(*) FROM agent_conversation WHERE session_id='{sid}' AND active_turn_id IS NULL AND active_attempt_no IS NULL")=='1'
    assert ask(b,'legacy','不同')[0]==409
    assert done(ask(b,'legacy','只回答1'))==sid
    assert sql("SELECT COUNT(*) FROM turn WHERE request_id='legacy' AND status='SUCCEEDED' AND attempt_no=1")=='1'
    before = len(Relay.calls)
    blocked=ask(a,'orphan','旧提问')
    assert blocked[0]==409 and not blocked[1]['retryable'] and len(Relay.calls)==before
    print('PASS orphan sweep, v0 legacy recovery, old retry blocked without model')
    for query, expected in [
        ("SELECT id FROM turn WHERE user_id='agent-learning-user' AND request_id='timeout'",'uk_turn_user_request'),
        (f"SELECT id FROM turn WHERE session_id='{sid}' AND status='SUCCEEDED' ORDER BY id DESC LIMIT 1",'idx_turn_session_status_id'),
        ("SELECT id FROM turn WHERE status='RUNNING' AND attempt_started_at<NOW() ORDER BY attempt_started_at,id LIMIT 100",'idx_turn_status_attempt_started')]:
        plan=sql('EXPLAIN '+query).split('\t')
        assert plan[6]==expected,plan
        print('EXPLAIN',plan[4],plan[6])
    # Fault injection: take over the same turn while its previous real response is in flight.
    Relay.delay = 2
    with concurrent.futures.ThreadPoolExecutor(1) as worker:
        late = worker.submit(ask,b,'late','请仅回复18')
        eventually(lambda: sql("SELECT COUNT(*) FROM turn WHERE request_id='late' AND status='RUNNING'")=='1')
        sql("""START TRANSACTION;
            UPDATE agent_conversation SET active_attempt_no=2
                WHERE active_turn_id=(SELECT turn_id FROM turn WHERE request_id='late');
            UPDATE turn SET attempt_no=2 WHERE request_id='late';
            COMMIT;""")
        result = late.result()
    Relay.delay = 0
    assert 'error' in result[1] and 'done' not in result[1]
    assert sql("""SELECT COUNT(*) FROM turn t JOIN agent_conversation c ON t.turn_id=c.active_turn_id
        WHERE t.request_id='late' AND c.active_attempt_no=2 AND t.attempt_no=2
        AND t.status='RUNNING' AND t.answer IS NULL""")=='1'
    print('PASS fault injection: stale real response cannot commit or clear successor')
    print('model counter',Relay.calls)


def main():
    db='turn_e2e_'+uuid.uuid4().hex
    directory = pathlib.Path(tempfile.mkdtemp(prefix='turn-e2e-'))
    print('private logs',directory)
    mysql(f'CREATE DATABASE {db} CHARACTER SET utf8mb4')
    with contextlib.ExitStack() as stack:
        stack.callback(mysql, f'DROP DATABASE {db}')
        relay = stack.enter_context(http.server.ThreadingHTTPServer(('127.0.0.1',0),Relay))
        threading.Thread(target=relay.serve_forever, daemon=True).start()
        stack.callback(relay.shutdown)
        rp=port()
        redis=stack.enter_context(process(['redis-server','--port',str(rp),'--bind','127.0.0.1',
                       '--save','','--appendonly','no','--dir',str(directory)],None,directory/'redis.log'))
        time.sleep(.4)
        assert redis.poll() is None
        verify_cache_lease(rp)
        base = urllib.parse.urlsplit(os.environ['AGENT_MODEL_BASE_URL'])
        env=dict(os.environ,AGENT_DB_URL=f'jdbc:mysql://127.0.0.1:3306/{db}?serverTimezone=Asia/Shanghai',
                 AGENT_MODEL_BASE_URL='http://127.0.0.1:'+str(relay.server_port)+base.path,
                 AGENT_MODEL_API_KEY='local-counting-relay',AGENT_REDIS_URL=f'redis://127.0.0.1:{rp}',
                 AGENT_MAX_HISTORY_MESSAGES='2',AGENT_SSE_HEARTBEAT_INTERVAL='250ms',
                 AGENT_MEMORY_SUMMARY_TIMEOUT='35s', AGENT_ORPHAN_SWEEP_INTERVAL='1s')
        a=start_app(stack,directory,dict(env, AGENT_GENERATION_TIMEOUT='7s'),'a')
        b=start_app(stack,directory,env,'b')
        tests(a,b,lambda query:mysql(query,db),rp)


if __name__=='__main__':
    main()
