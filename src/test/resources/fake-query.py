#!/usr/bin/env python3
import json
import os
import pathlib
import signal
import sys
import time

root = pathlib.Path(__file__).parent

def record(obj):
    with (root / 'trace').open('a') as out:
        print(json.dumps(obj, ensure_ascii=False), file=out)

def receive(method, notification=False):
    msg = json.loads(sys.stdin.readline())
    assert msg['jsonrpc'] == '2.0' and msg['method'] == method
    assert ('id' not in msg) == notification
    if msg.get('params', {}).get('arguments', {}).get('sql', '').startswith('EXPLAIN '):
        with (root / 'plans').open('a') as out:
            print(msg['params']['arguments']['sql'], file=out)
        if (root / 'missing').exists() and 't_demo_payment' in msg['params']['arguments']['sql']:
            send(msg, dict(isError=True, content=[dict(type='text', text=(root / 'missing').read_text())]))
            return receive(method, notification)
        plan = root / 'plan'
        send(msg, dict(content=[dict(type='text', text=plan.read_text() if plan.exists() else '[{"type":"const","rows":1}]')]))
        return receive(method, notification)
    record(msg)
    return msg

def send(msg, result):
    print(json.dumps(dict(jsonrpc='2.0', id=msg['id'], result=result)), flush=True)

record(sys.argv)
with (root / 'pids').open('a') as out:
    print(os.getpid(), file=out)
if (root / 'stderr').exists():
    sys.stderr.write((root / 'stderr').read_text())
sys.stderr.write('stderrPrivate' * 30000)
sys.stderr.flush()
if (root / 'hang').exists():
    signal.signal(signal.SIGTERM, signal.SIG_IGN)
    for name in ['child', 'grandchild']:
        if os.fork():
            time.sleep(45)
            sys.exit(1)
        (root / name).write_text(str(os.getpid()))
    while True:
        (root / 'pulse.tmp').write_text(str(time.time()))
        (root / 'pulse.tmp').replace(root / 'pulse')
        time.sleep(0.03)

result = (root / 'result').read_text()
if sys.argv[1:3] == ['sls', 'GetLogs']:
    print(result)
    sys.exit(1 if (root / 'error').exists() else 0)

init = receive('initialize')
assert init['params']['protocolVersion'] == '2024-11-05'
send(init, dict(protocolVersion='2024-11-05', capabilities={}, serverInfo=dict(name='fake', version='1')))
receive('notifications/initialized', True)
while True:
    call = receive('tools/call')
    result = (root / 'result').read_text()
    if (root / 'failOnce').exists():
        fault = (root / 'failOnce').read_text()
        (root / 'failOnce').unlink()
        if fault == 'exit':
            sys.exit(1)
        if fault == 'badId':
            call['id'] += 10
        send(call, dict(isError=True, content=[dict(type='text', text=fault)]))
        continue
    if (root / 'metadata').exists():
        sql = call['params']['arguments']['sql']
        result = json.dumps([dict(table_comment='表注释', table_rows=1234) if 'schema.tables' in sql
                    else dict(column_name='password',column_type='varchar(60)',column_comment='密码摘要') if 'schema.columns' in sql
                    else dict(index_name='idx_pair',column_name='password',seq_in_index=1)], ensure_ascii=False)
    if (root / 'slow').exists():
        num = int(call['params']['arguments']['sql'].split(' LIMIT')[0].split()[-1])
        (root / ('start%d' % num)).write_text(str(time.monotonic()))
        time.sleep(1 + (5 - num) * .04)
        result = 'result%d' % num
        (root / ('done%d' % num)).write_text(str(time.monotonic()))
    print(json.dumps(dict(jsonrpc='2.0', method='notifications/message', params={})), flush=True)
    send(call, dict(isError=(root / 'error').exists(), content=[
        dict(type='text', text=result if (root / 'error').exists() else '资料'), dict(type='image', text='imagePrivate'), dict(type='text', text=result)]))
