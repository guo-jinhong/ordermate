import importlib.util
from pathlib import Path
import socket
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import httpx
import pytest


def support():
    path=Path(__file__).resolve().parents[2]/'scripts/acceptance_support.py'
    spec=importlib.util.spec_from_file_location('acceptance_support',path)
    module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
    return module


def test_resource_guard_rejects_existing_or_unrelated_docker_names():
    guard=support().require_owned
    for name in ['ordermate-mysql-1','ruoyi-redis','ecommerce_db','om6_bad;docker prune','om6_abcdef123456-other']:
        with pytest.raises(ValueError):guard(name,'om6_abcdef123456')
    guard('om6_abcdef123456-mysql','om6_abcdef123456')


def test_proxy_drops_only_receipt_after_actual_single_backend_write():
    cls=support().FaultProxy
    writes=[]
    class Backend(BaseHTTPRequestHandler):
        def do_POST(self):
            self.rfile.read(int(self.headers.get('Content-Length',0)));writes.append(self.path)
            body=b'{"code":200,"data":{"id":7}}';self.send_response(200);self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body)
        def log_message(self,*args):pass
    server=ThreadingHTTPServer(('127.0.0.1',0),Backend)
    thread=threading.Thread(target=server.serve_forever,daemon=True);thread.start()
    try:
        with cls('http://127.0.0.1:'+str(server.server_port)) as proxy:
            proxy.arm('/write','after','drop')
            with httpx.Client(trust_env=False) as client:
                with pytest.raises(httpx.HTTPError):client.post(proxy.url+'/write',json={'a':1})
                assert writes==['/write']
                assert client.post(proxy.url+'/write',json={'a':1}).status_code==200
                assert writes==['/write','/write']
    finally:server.shutdown();server.server_close()
