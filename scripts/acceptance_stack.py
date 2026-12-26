"""第六批全栈环境：独立Docker数据卷/数据库/进程；所有破坏性操作限定本轮资源。"""
import importlib.util
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
import uuid
import httpx
import pymysql
from acceptance_support import FaultProxy,free_port,require_owned

ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'agent-service'))
from app.config import Settings


class Stack:
    def __init__(self,live=False):
        self.prefix='om6_'+uuid.uuid4().hex[:12];self.database='ordermate_check_'+uuid.uuid4().hex
        self.password=secrets.token_urlsafe(24);self.service=secrets.token_urlsafe(48);self.live=live
        self.mysql_port=free_port();self.redis_port=free_port();self.java_port=free_port();self.agent_port=free_port();self.vue_port=free_port()
        self.java_base=f'http://127.0.0.1:{self.java_port}/api';self.agent_base=f'http://127.0.0.1:{self.agent_port}'
        self.url=f'http://127.0.0.1:{self.vue_port}';self.processes={};self.handles=[];self.resources=[]
        self.artifacts=ROOT/'.runtime'/self.prefix;self.artifacts.mkdir(parents=True)
        self.temp=tempfile.TemporaryDirectory(dir=ROOT/'.runtime',prefix=self.prefix+'-private-')
        self.private=Path(self.temp.name).resolve();assert self.private.is_relative_to((ROOT/'.runtime').resolve())
        self.proxy=None;self.started=time.monotonic()
    def docker(self,*args,check=True):
        result=subprocess.run(['docker',*args],capture_output=True,text=True,encoding='utf-8',errors='replace')
        if check and result.returncode:raise RuntimeError('Docker operation failed: '+args[0]+' '+result.stderr[-1200:])
        return result.stdout.strip()
    def container(self,kind):
        name=require_owned(self.prefix+'-'+kind,self.prefix);volume=require_owned(name+'-data',self.prefix)
        if volume not in self.resources:self.docker('volume','create',volume);self.resources.append(volume)
        if name not in self.resources:self.resources.append(name)
        common=['run','-d','--name',name,'-p',f'127.0.0.1:{self.mysql_port if kind=="mysql" else self.redis_port}:{3306 if kind=="mysql" else 6379}']
        if kind=='mysql':args=common+['-e','MYSQL_ROOT_PASSWORD='+self.password,'-v',volume+':/var/lib/mysql',self.mysql_image]
        else:args=common+['-v',volume+':/data',self.redis_image,'redis-server','--appendonly','yes']
        self.docker(*args)
    def sql(self,statement,params=None,uncommitted=False):
        with pymysql.connect(host='127.0.0.1',port=self.mysql_port,user='root',password=self.password,database=self.database,autocommit=True,connect_timeout=3) as db:
            with db.cursor() as c:
                if uncommitted:c.execute('SET SESSION TRANSACTION ISOLATION LEVEL READ UNCOMMITTED')
                c.execute(statement,params);return c.fetchall()
    def start(self):
        spec=importlib.util.spec_from_file_location('java_runner',ROOT/'scripts/run-v2-java-http-check.py')
        module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
        self.java,self.env=module.java_environment();self.env['PYTHONUTF8']='1'
        self.mysql_image=self.docker('image','inspect','mysql:8.0','--format','{{.Id}}')
        self.redis_image=self.docker('image','inspect','redis:latest','--format','{{.Id}}')
        subprocess.run(['cmd.exe','/d','/c','.\\mvnw.cmd','-o','-DskipTests','package','-q'],cwd=ROOT,env=self.env,check=True)
        for kind in ('mysql','redis'):self.container(kind)
        import redis
        cache=redis.Redis(host='127.0.0.1',port=self.redis_port,socket_timeout=1)
        for _ in range(60):
            try:cache.ping();break
            except redis.RedisError:time.sleep(.2)
        else:raise RuntimeError('独立Redis未就绪')
        modules=str(cache.execute_command('MODULE','LIST'));cache.close()
        if 'search' not in modules or 'ReJSON' not in modules:raise RuntimeError('验收Redis缺少旧checkpoint必需的Search/JSON模块')
        for _ in range(150):
            try:
                with pymysql.connect(host='127.0.0.1',port=self.mysql_port,user='root',password=self.password,autocommit=True,connect_timeout=1) as db:
                    with db.cursor() as c:c.execute(f'CREATE DATABASE IF NOT EXISTS `{self.database}` CHARACTER SET utf8mb4')
                break
            except pymysql.MySQLError:time.sleep(.5)
        else:raise RuntimeError('本轮独立MySQL未就绪')
        self.proxy=FaultProxy('http://127.0.0.1:'+str(self.java_port));self.proxy.__enter__()
        self.start_java()
        self.seed()
        self.start_agent()
        env=self.env|{'VITE_AGENT_TARGET':self.agent_base}
        self.spawn('vite',[shutil.which('node'),str(ROOT/'frontend/node_modules/vite/bin/vite.js'),'--host','127.0.0.1','--port',str(self.vue_port)],env,ROOT/'frontend')
        self.wait_http(self.url)
        print('READY '+self.prefix+' isolated Vue/Agent/Java/MySQL/Redis',flush=True)
        return self
    def spawn(self,name,command,env,cwd=ROOT):
        handle=(self.artifacts/(name+'.log')).open('a',encoding='utf-8');self.handles.append(handle)
        p=subprocess.Popen(command,cwd=cwd,env=env,stdout=handle,stderr=subprocess.STDOUT,creationflags=subprocess.CREATE_NO_WINDOW)
        self.processes[name]=p;return p
    def kill(self,name):
        p=self.processes.get(name)
        if p and p.poll() is None:p.kill();p.wait(timeout=10)
    def start_java(self,lease=90):
        self.kill('java')
        env=self.env|dict(SPRING_DATASOURCE_URL=f'jdbc:mysql://127.0.0.1:{self.mysql_port}/{self.database}?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC',
            SPRING_DATASOURCE_USERNAME='root',SPRING_DATASOURCE_PASSWORD=self.password,SPRING_PROFILES_ACTIVE='dev',SPRING_JPA_HIBERNATE_DDL_AUTO='validate',
            SERVER_ADDRESS='127.0.0.1',SERVER_PORT=str(self.java_port),AGENT_SERVICE_TOKEN=self.service,AGENT_RUN_LEASE_SECONDS=str(lease),
            AGENT_RECOMMENDATION_DATA_DOMAIN='DEMO',LOGGING_LEVEL_COM_ECOMMERCE='WARN',LOGGING_LEVEL_ORG_HIBERNATE_SQL='OFF',
            LOGGING_LEVEL_ORG_HIBERNATE_ORM_JDBC_BIND='OFF')
        self.spawn('java',[str(self.java),'-jar',str(ROOT/'target/ecommerce-order-system-1.0.0.jar'),f'--agent.run-lease-seconds={lease}'],env)
        self.wait_http(self.java_base+'/products?page=0&size=1')
    def start_agent(self,cache=True,wait=60):
        self.kill('agent')
        data=dict(java=self.proxy.url+'/api',redis=f'redis://127.0.0.1:{self.redis_port}/0' if cache else None,service=self.service,live=self.live,
                  tmp=str(self.private),port=self.agent_port,mysqlPort=self.mysql_port,mysqlPassword=self.password,database=self.database,diagnostics=str(self.artifacts))
        config=self.private/'agent.json';config.write_text(json.dumps(data),encoding='utf-8')
        self.spawn('agent',[sys.executable,__file__,'--agent',str(config)],self.env)
        self.wait_http(self.agent_base+'/health',seconds=wait)
    def wait_http(self,url,seconds=60):
        end=time.monotonic()+seconds
        with httpx.Client(trust_env=False,timeout=2) as client:
            while time.monotonic()<end:
                if url.startswith(self.agent_base) and self.processes.get('agent') and self.processes['agent'].poll() is not None:
                    raise RuntimeError('临时Agent退出，请检查本轮agent.log')
                try:
                    if client.get(url).status_code==200:return
                except httpx.HTTPError:pass
                time.sleep(.2)
        raise RuntimeError('临时服务未就绪：'+url)
    def seed(self):
        raw=(ROOT/'src/main/resources/sql/data.sql').read_text(encoding='utf-8')
        for statement in re.findall(r'INSERT INTO (?:users|categories|products) \([\s\S]*?;',raw):self.sql(statement)
        env=self.env|dict(MYSQL_HOST='127.0.0.1',MYSQL_PORT=str(self.mysql_port),MYSQL_DATABASE=self.database,DB_USERNAME='root',DB_PASSWORD=self.password)
        subprocess.run([sys.executable,str(ROOT/'scripts/seed-v2-demo-catalog.py'),'--apply'],cwd=ROOT,env=env,check=True,stdout=subprocess.DEVNULL)
        items=[(9001,'验收手机A','100.00','smartphone','Nova',128,'usb_c'),(9002,'验收手机B','120.00','smartphone','Orion',256,'usb_c'),
               (9003,'验收手机C','140.00','smartphone','Aster',128,'usb_c'),(9004,'验收手机D','160.00','smartphone','Nova',256,'lightning'),
               (9011,'验收充电器A','10.00','charger','Volt',None,'usb_c'),(9012,'验收充电器B','12.00','charger','Volt',None,'lightning'),
               (9013,'验收充电器C','18.00','charger','Aster',None,'usb_c'),(9015,'验收耳机','25.00','headphones','SoundWave',None,None),
               (9016,'验收键盘','30.00','keyboard','KeyWorks',None,None),(9017,'验收鼠标','15.00','mouse','Point',None,None)]
        for pid,name,price,kind,brand,storage,port in items:
            attrs=dict(product_type=kind,brand=brand)
            if storage:attrs['storage_gb']=storage
            if port:attrs['charging_port']=port
            if kind=='charger':attrs['connector_type']=port
            self.sql('INSERT INTO products(id,name,description,price,stock,category_id,status,sold_count,attributes,attributes_version) VALUES(%s,%s,%s,%s,40,1,1,0,%s,1)',
                     (pid,name,'第六批人工DEMO验收商品',price,json.dumps(attrs)))
        self.facts()
    def facts(self,mode='normal'):
        self.sql('DELETE FROM om_product_release_facts')
        self.sql('DELETE FROM om_sales_metric_items');self.sql('DELETE FROM om_sales_metric_runs')
        if mode=='missing':return
        for pid in [9001,9002,9003,9004,9011,9012,9013,9015,9016,9017]:
            self.sql("INSERT INTO om_product_release_facts VALUES(%s,1,%s,'DEMO','fixture:batch6:release',UTC_TIMESTAMP())",(pid,f'2025-{pid%4+1:02d}-01'))
        metric=str(uuid.uuid4());stale=mode=='stale'
        shift=7 if stale else 0
        self.sql("INSERT INTO om_sales_metric_runs(id,refresh_key,data_kind,status,window_start,window_end,as_of,completed_at) VALUES(%s,%s,'DEMO','COMPLETE',UTC_TIMESTAMP()-INTERVAL 30 DAY-INTERVAL %s HOUR,UTC_TIMESTAMP()-INTERVAL %s HOUR,UTC_TIMESTAMP()-INTERVAL %s HOUR,UTC_TIMESTAMP())",(metric,'DEMO:batch6:'+metric,shift,shift,shift))
        counts={9001:2,9002:50,9003:10,9004:3,9011:1,9012:10,9013:30,9015:8,9016:2,9017:1}
        for pid,count in counts.items():self.sql('INSERT INTO om_sales_metric_items VALUES(%s,%s,%s)',(metric,pid,0 if mode=='zero' else count))
    def recreate(self,kind):
        name=require_owned(self.prefix+'-'+kind,self.prefix);self.docker('rm','-f',name);self.container(kind)
        if kind=='redis':
            import redis
            client=redis.Redis(host='127.0.0.1',port=self.redis_port,socket_timeout=1)
            for _ in range(60):
                try:client.ping();break
                except redis.RedisError:time.sleep(.2)
            client.close()
        else:
            for _ in range(120):
                try:self.sql('SELECT 1');break
                except pymysql.MySQLError:time.sleep(.5)
    def close(self):
        for name in reversed(list(self.processes)):self.kill(name)
        if self.proxy:self.proxy.__exit__(None,None,None)
        for handle in self.handles:handle.close()
        for name in reversed(self.resources):
            require_owned(name,self.prefix)
            if not name.endswith('-data'):
                (self.artifacts/(name.rsplit('-',1)[-1]+'-container.log')).write_text(self.docker('logs',name,check=False),encoding='utf-8')
            self.docker('volume','rm',name,check=False) if name.endswith('-data') else self.docker('rm','-f',name,check=False)
        self.temp.cleanup();print('CLEANED '+self.prefix+' owned processes/containers/volumes',flush=True)


def agent(config):
    from dataclasses import replace
    data=json.loads(Path(config).read_text(encoding='utf-8'))
    os.environ.update(OPERATION_DB_PATH=str(Path(data['tmp'])/'ops.db'),SQLITE_PATH=str(Path(data['tmp'])/'kb.db'),DB_TYPE='sqlite',
        MYSQL_HOST='127.0.0.1',MYSQL_PORT=str(data['mysqlPort']),MYSQL_USER='root',MYSQL_PASSWORD=data['mysqlPassword'],MYSQL_DATABASE=data['database'],REDIS_URL=data['redis'] or '')
    from app.main import create_app
    import uvicorn
    cfg=Settings.from_env()
    cfg=replace(cfg,openai_api_key=cfg.openai_api_key if data['live'] else None,agent_mode='live' if data['live'] else 'demo',
        ecommerce_api_base_url=data['java'],agent_service_token=data['service'],redis_url=data['redis'],db_type='sqlite',ecommerce_backend='api',
        operation_db_path=str(Path(data['tmp'])/'ops.db'),sqlite_path=str(Path(data['tmp'])/'kb.db'),max_tool_rounds=7,public_demo=False,public_readonly=False)
    cfg=replace(cfg,embedding_api_key=None,rerank_base_url=None,openai_fallback_api_key=None)
    app=create_app(cfg)
    # 仅验收进程记录异常类型链；不输出消息、原始参数、JWT或Key，不改变原HTTP错误响应。
    from app.v2.client import V2Error
    original=app.exception_handlers[V2Error]
    @app.exception_handler(V2Error)
    async def diagnostics(request,error):
        chain=[];cause=error
        while cause is not None:
            chain.append({'type':type(cause).__name__,'status':getattr(cause,'status_code',None)})
            cause=cause.__cause__
        with (Path(data['diagnostics'])/'error-types.jsonl').open('a',encoding='utf-8') as stream:
            stream.write(json.dumps(dict(path=request.url.path,code=error.code,unknown=error.unknown,causes=chain))+'\n')
        return await original(request,error)
    uvicorn.run(app,host='127.0.0.1',port=data['port'],access_log=False)


if __name__=='__main__':
    if len(sys.argv)==3 and sys.argv[1]=='--agent':agent(sys.argv[2])
