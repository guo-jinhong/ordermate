"""隔离 Vue 人工浏览器验收：由 runner 建唯一库，本脚本仅启动临时 Agent/Vite。

就绪信息在 .runtime/batch5-browser.json；写入 .runtime/batch5-browser.stop 后自动清理。
不会启动或迁移开发库，不打印服务凭证或用户JWT。
"""
import argparse,json,os,shutil,socket,subprocess,sys,tempfile,time,uuid
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'agent-service'))
from app.config import Settings


def settings(tmp):
    cfg=Settings.from_env();live=os.environ.get('ORDERMATE_V2_LIVE_MODEL')=='1'
    return Settings(openai_api_key=cfg.openai_api_key if live else None,openai_model=cfg.openai_model,
        openai_base_url=cfg.openai_base_url if live else None,ecommerce_api_base_url=os.environ['V2_API_BASE'],
        agent_service_token=os.environ['AGENT_SERVICE_TOKEN'],request_timeout_seconds=5,max_tool_rounds=7,
        agent_mode='live' if live else 'demo',operation_db_path=str(Path(tmp)/'ops.db'),sqlite_path=str(Path(tmp)/'kb.db'))


def port():
    with socket.socket() as s:s.bind(('127.0.0.1',0));return s.getsockname()[1]


def main():
    from fastapi.testclient import TestClient
    from app.main import create_app
    import httpx
    runtime=ROOT/'.runtime';stop=runtime/'batch5-browser.stop';ready=runtime/'batch5-browser.json'
    stop.unlink(missing_ok=True);ready.unlink(missing_ok=True)
    processes=[]
    with tempfile.TemporaryDirectory(dir=runtime,prefix='vue-check-') as tmp:
        username='vuecheck_'+uuid.uuid4().hex[:8];password='VueCheck!123'
        with httpx.Client(base_url=os.environ['V2_API_BASE'],trust_env=False) as java:
            java.post('/users/register',json=dict(username=username,password=password,email=username+'@example.com')).raise_for_status()
            token=java.post('/users/login',json=dict(username=username,password=password)).json()['data']
            auth={'Authorization':'Bearer '+token}
            java.post('/addresses',headers=auth,json=dict(name='测试用户',phone='13800001234',province='广东省',city='深圳市',district='南山区',address='采购验收路1号',isDefault=1)).raise_for_status()
            catalog=java.get('/v2/agent/catalog/products?size=50',headers={**auth,'X-Agent-Service-Token':os.environ['AGENT_SERVICE_TOKEN']}).json()['data']['products']
        cid=str(uuid.uuid4());second=str(uuid.uuid4())
        with TestClient(create_app(settings(tmp))) as client:
            for identifier,title in [(cid,'手机与充电器采购'),(second,'另一段采购会话')]:
                response=client.post('/v2/conversations',headers=auth,json=dict(clientRequestId=identifier,title=title));response.raise_for_status()
            def turn(commands):
                response=client.post(f'/v2/conversations/{cid}/chat',headers=auth,json=dict(clientRequestId=str(uuid.uuid4()),message='采购方案验收',commands=commands))
                response.raise_for_status();return response.json()
            entries=[next(p for p in catalog if p['productType']==kind) for kind in ('smartphone','charger')]
            turn([dict(operation='set_requirements',arguments=dict(budget='9000.00',items=[dict(categoryId=p['categoryId'],productType=p['productType'],quantity=1) for p in entries]))])
            result=turn([dict(operation='recommend',arguments={})])
            assert result['data'][0]['generated']
        env=os.environ.copy();agent_port,vue_port=port(),port()
        env.update(V2_CHECK_TMP=tmp,V2_CHECK_PORT=str(agent_port),VITE_AGENT_TARGET='http://127.0.0.1:'+str(agent_port),PYTHONUTF8='1')
        try:
            with (runtime/'batch5-agent-server.log').open('w',encoding='utf-8') as log,(runtime/'batch5-vite.log').open('w',encoding='utf-8') as vite_log:
                processes.append(subprocess.Popen([sys.executable,__file__,'--agent'],cwd=ROOT,env=env,stdout=log,stderr=subprocess.STDOUT,creationflags=subprocess.CREATE_NO_WINDOW))
                processes.append(subprocess.Popen([shutil.which('node'),str(ROOT/'frontend/node_modules/vite/bin/vite.js'),'--host','127.0.0.1','--port',str(vue_port)],cwd=ROOT/'frontend',env=env,stdout=vite_log,stderr=subprocess.STDOUT,creationflags=subprocess.CREATE_NO_WINDOW))
                with httpx.Client(trust_env=False) as health:
                    for _ in range(150):
                        if any(p.poll() is not None for p in processes):raise RuntimeError('临时服务退出，请检查本轮日志')
                        try:
                            if health.get(f'http://127.0.0.1:{agent_port}/health').status_code==200 and health.get(f'http://127.0.0.1:{vue_port}').status_code==200:break
                        except httpx.HTTPError:pass
                        time.sleep(.2)
                    else:raise RuntimeError('临时服务启动超时')
                ready.write_text(json.dumps(dict(url=f'http://127.0.0.1:{vue_port}',username=username,password=password,conversationId=cid,secondId=second),ensure_ascii=False),encoding='utf-8')
                print('READY 隔离 Vue/Agent 浏览器验收，连接信息已写入 .runtime/batch5-browser.json',flush=True)
                deadline=time.monotonic()+1800
                while not stop.exists():
                    if time.monotonic()>deadline:raise RuntimeError('浏览器验收超时，自动清理')
                    if any(p.poll() is not None for p in processes):raise RuntimeError('临时服务异常退出')
                    time.sleep(.5)
        finally:
            for p in reversed(processes):
                if p.poll() is None:
                    p.terminate()
                    try:p.wait(timeout=10)
                    except subprocess.TimeoutExpired:p.kill();p.wait(timeout=5)
            ready.unlink(missing_ok=True);stop.unlink(missing_ok=True)
            print('PASS 本轮临时 Agent/Vite 已清理',flush=True)


if __name__=='__main__':
    parser=argparse.ArgumentParser();parser.add_argument('--agent',action='store_true');args=parser.parse_args()
    if args.agent:
        import uvicorn
        from app.main import create_app
        uvicorn.run(create_app(settings(os.environ['V2_CHECK_TMP'])),host='127.0.0.1',port=int(os.environ['V2_CHECK_PORT']))
    else:main()
