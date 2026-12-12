"""Run against a disposable local MySQL schema using the mysql client and AGENT_DB_*."""
import os
import subprocess
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SQL = ROOT / 'src/main/resources/db/migration'


def mysql(query, schema=None, *, expect_error=False):
    env = dict(os.environ, MYSQL_PWD=os.environ['AGENT_DB_PASSWORD'])
    args = ['mysql', '-h127.0.0.1', '-P3306', '-u', env['AGENT_DB_USERNAME'],
            '--default-character-set=utf8mb4', '-NB']
    proc = subprocess.run(args + ([schema] if schema else []), input=query,
                          text=True, capture_output=True, env=env)
    if expect_error:
        assert proc.returncode and 'turn_guard' in proc.stderr, proc.stderr
    elif proc.returncode:
        raise RuntimeError(proc.stderr)
    return proc.stdout.strip()


def migration(version):
    files = list(SQL.glob(f'V{version}__*.sql'))
    assert len(files) == 1, f'expected migration V{version}'
    return files[0].read_text()


def exercise(mode):
    schema = 'turn_migration_' + uuid.uuid4().hex
    mysql(f'CREATE DATABASE {schema} CHARACTER SET utf8mb4')
    def run(query, **kwargs):
        return mysql(query, schema, **kwargs)
    try:
        for i in range(1, 6):
            run(migration(i))
        if mode != 'empty':
            run((ROOT / 'src/test/resources/db/turn-v5-fixtures.sql').read_text())
        bad = {
            'hash': "UPDATE agent_question_request SET question_sha256=SHA2('wrong',256) WHERE request_id='A'",
            'owner': "UPDATE turn SET user_id='other' WHERE turn_id='t1'",
            'duplicate': "INSERT INTO turn(turn_id,session_id,user_id,user_message,request_id,status) VALUES ('x','b','u','test','A','FAILED')"
        }
        if mode in bad:
            run(bad[mode])
            run(migration(6), expect_error=True)
            assert run('SELECT COUNT(*) FROM agent_question_request') == '4'
        else:
            run(migration(6))
            run(migration(7))
            run(migration(7))
            if mode == 'upgrade':
                assert run("SELECT COUNT(*) FROM turn WHERE status='LEGACY_BOUND'") == '2'
                assert run("SELECT COUNT(*) FROM turn WHERE status='DELETED' AND session_id IS NULL") == '1'
                assert run("SELECT COUNT(*) FROM turn WHERE request_id IS NULL") == '2'
                assert run("SELECT COUNT(*) FROM turn WHERE request_hash=SHA2('你好',256) AND id=1") == '1'
                run("UPDATE turn SET request_hash=SHA2('wrong',256) WHERE id=1")
                run(migration(8), expect_error=True)
                run("UPDATE turn SET request_hash=SHA2('你好',256) WHERE id=1")
            run(migration(8))
            assert not run("SHOW TABLES LIKE 'agent_question_request'")
        print('PASS', mode)
    finally:
        mysql(f'DROP DATABASE {schema}')


if __name__ == '__main__':
    for scenario in ['empty', 'upgrade', 'hash', 'owner', 'duplicate']:
        exercise(scenario)
