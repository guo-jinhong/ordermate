"""第六批验收工具：受限资源归属、只在独立端口注入HTTP故障、逐项保留证据。"""
import json
import re
import socket
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import httpx


def require_owned(name, prefix):
    if not re.fullmatch(r'om6_[a-f0-9]{12}',prefix) or name not in {prefix+'-'+s for s in ('mysql','redis','mysql-data','redis-data')}:
        raise ValueError('拒绝操作非本轮Docker资源')
    return name


def free_port():
    with socket.socket() as s:
        s.bind(('127.0.0.1',0));return s.getsockname()[1]


class Report:
    def __init__(self,path):self.path=Path(path);self.rows=[];self.meta={}
    def check(self,code,condition,detail=''):
        row=dict(code=code,passed=bool(condition),detail=detail)
        self.rows.append(row);self.save()
        print(('PASS ' if condition else 'FAIL ')+code+(' '+detail if detail else ''),flush=True)
        return bool(condition)
    def save(self):self.path.write_text(json.dumps(dict(meta=self.meta,checks=self.rows),ensure_ascii=False,indent=2),encoding='utf-8')
    @property
    def failed(self):return [r for r in self.rows if not r['passed']]


class FaultProxy:
    """真实上游照常执行；可精确在转发前或收到上游回执后丢包/暂停，不重试。"""
    def __init__(self,target,port=0):
        self.target=target;self.lock=threading.Lock();self.rule=None
        self.reached=threading.Event();self.release=threading.Event();self.requests=[]
        owner=self
        class Handler(BaseHTTPRequestHandler):
            protocol_version='HTTP/1.1'
            def handle(self):
                try:super().handle()
                except (ConnectionResetError,ConnectionAbortedError):pass
            def do_GET(self):self.forward()
            def do_POST(self):self.forward()
            def do_PATCH(self):self.forward()
            def do_PUT(self):self.forward()
            def do_DELETE(self):self.forward()
            def log_message(self,*args):pass
            def disconnect(self):
                self.close_connection=True
                try:self.connection.shutdown(socket.SHUT_RDWR)
                except OSError:pass
                self.connection.close()
            def forward(self):
                content=self.rfile.read(int(self.headers.get('Content-Length',0)))
                with owner.lock:
                    rule=owner.rule if owner.rule and owner.rule['path'] in self.path and self.command!='GET' else None
                    if rule:owner.rule=None
                    owner.requests.append((self.command,self.path))
                def inject(stage):
                    if not rule or rule['phase']!=stage:return False
                    owner.reached.set()
                    if rule['action']=='hold':owner.release.wait(timeout=25)
                    if rule['action']=='drop' or rule.get('dropAfterHold'):
                        self.disconnect();return True
                    return False
                if inject('before'):return
                try:
                    headers={k:v for k,v in self.headers.items() if k.lower() not in {'host','connection','content-length'}}
                    with httpx.Client(trust_env=False,timeout=35) as client:
                        response=client.request(self.command,owner.target+self.path,headers=headers,content=content)
                    if inject('after'):return
                    body=response.content;self.send_response(response.status_code)
                    for k,v in response.headers.items():
                        if k.lower() not in {'connection','transfer-encoding','content-length','content-encoding'}:self.send_header(k,v)
                    self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body)
                except (httpx.HTTPError,OSError):self.disconnect()
        self.server=ThreadingHTTPServer(('127.0.0.1',port),Handler)
        self.server.daemon_threads=True
        self.url='http://127.0.0.1:'+str(self.server.server_port)
    def arm(self,path,phase,action,drop_after_hold=False):
        self.reached.clear();self.release.clear()
        with self.lock:self.rule=dict(path=path,phase=phase,action=action,dropAfterHold=drop_after_hold)
    def __enter__(self):
        self.thread=threading.Thread(target=self.server.serve_forever,daemon=True);self.thread.start();return self
    def __exit__(self,*args):
        self.release.set();self.server.shutdown();self.server.server_close();self.thread.join(timeout=2)
