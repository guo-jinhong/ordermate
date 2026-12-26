"""FastAPI v2 -> 隔离 Java/MySQL + 独立 Redis 的基础验收。由隔离 runner 调用。"""
import asyncio,json,os,subprocess,sys,tempfile,time,uuid,re
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'agent-service'))
import httpx
from fastapi.testclient import TestClient
from redis.asyncio import Redis
from app.config import Settings
from app.main import create_app
from app.v2.client import V2Client
from app.v2.service import ProcurementService

passed=0
def check(name,condition):
    global passed
    if not condition:raise AssertionError(name)
    passed+=1;print('PASS '+name,flush=True)

def main():
    cfg=Settings.from_env();base=os.environ['V2_API_BASE'];secret=os.environ['AGENT_SERVICE_TOKEN']
    docker=subprocess.run(['docker','run','-d','--rm','-p','127.0.0.1::6379','redis:7','redis-server','--save','','--appendonly','no'],capture_output=True,text=True,check=True).stdout.strip()
    if not re.fullmatch('[a-f0-9]{64}',docker):raise RuntimeError('Unexpected disposable Redis identifier')
    try:
        port=subprocess.run(['docker','port',docker,'6379/tcp'],capture_output=True,text=True,check=True).stdout.strip().split(':')[-1]
        redis_url='redis://127.0.0.1:'+port+'/0'
        async def verify():
            nonlocal docker
            cache=Redis.from_url(redis_url,decode_responses=True,socket_timeout=1,socket_connect_timeout=1)
            for _ in range(40):
                try:await cache.ping();break
                except Exception:await asyncio.sleep(.1)
            else:raise RuntimeError('Disposable Redis not ready')
            with httpx.Client(base_url=base,trust_env=False,timeout=20) as java:
                def account():
                    name='v2foundation_'+uuid.uuid4().hex[:10]
                    response=java.post('/users/register',json={'username':name,'password':'Foundation!123','email':name+'@example.com'},headers={'X-Forwarded-For':'127.0.0.3'})
                    response.raise_for_status()
                    token=java.post('/users/login',json={'username':name,'password':'Foundation!123'},headers={'X-Forwarded-For':'127.0.0.3'}).json()['data']
                    return name,token
                name,token=account();_,other=account()
                headers={'Authorization':'Bearer '+token}
                address=java.post('/addresses',json={'name':'测试','phone':'13900001111','province':'广东省','city':'深圳市','district':'南山区','address':'验收路1号','isDefault':1},headers=headers).json()['data']['id']
                catalog=java.get('/v2/agent/catalog/products',params={'size':50},headers={**headers,'X-Agent-Service-Token':secret}).json()['data']['products']
                product=next(p for p in catalog if p['stock']>=1)
            with tempfile.TemporaryDirectory(dir=ROOT/'.runtime',prefix='v2-foundation-') as tmp:
                settings=Settings(openai_api_key=None,openai_model=cfg.openai_model,openai_base_url=None,
                    ecommerce_api_base_url=base,request_timeout_seconds=5,max_tool_rounds=3,agent_mode='demo',
                    agent_service_token=secret,operation_db_path=str(Path(tmp)/'legacy-ops.db'),sqlite_path=str(Path(tmp)/'kb.db'))
                app=create_app(settings)
                # 这里仅替换 v2 缓存，旧接口仍使用自己的 SQLite 操作日志。
                # FastAPI 测试线程独立，真实 Redis 在下方使用同一服务类单独验收。
                cid=str(uuid.uuid4());request=str(uuid.uuid4());requirement=str(uuid.uuid4())
                with TestClient(app) as client:
                    def post(path,data):
                        response=client.post(path,json=data,headers=headers)
                        if response.status_code!=200:raise AssertionError((path,response.status_code,response.json()))
                        return response.json()
                    check('v2 匿名拒绝',client.get('/v2/conversations').status_code==401)
                    post('/v2/conversations',{'clientRequestId':cid,'title':'采购基础验收'})
                    check('跨账号会话拒绝',client.get('/v2/conversations/'+cid,headers={'Authorization':'Bearer '+other}).status_code==404)
                    requirements={'schemaVersion':1,'items':[{'requirementId':requirement,'categoryId':product['categoryId'],
                        'productType':product['productType'],'quantity':1,'constraints':[],'preferences':[]}],
                        'compatibilityRules':[],'ranking':'PRICE_ASC'}
                    def turn(commands,message='采购测试',rid=None):return post('/v2/conversations/'+cid+'/chat',{
                        'clientRequestId':rid or str(uuid.uuid4()),'message':message,'commands':commands})
                    turn([{'operation':'create_task','arguments':{'budget':'99999.00','requirements':requirements}}])
                    published=turn([{'operation':'publish','arguments':{'options':[{'slot':1,'strategy':'BUDGET',
                        'items':[{'productId':product['productId'],'requirementAllocations':[{'requirementId':requirement,'quantity':1}]}]}]}}])
                    option=published['data'][0]['state']['group']['options'][0]
                    prepared=turn([{'operation':'select','arguments':{'optionId':option['id']}},
                        {'operation':'prepare','arguments':{'addressId':address,'paymentMethod':'DEMO'}}],rid=request)
                    confirmation=prepared['confirmation'];check('Agent 完成选择和确认准备',confirmation['status']=='PENDING')
                    history=client.get('/v2/conversations/'+cid+'/messages',headers=headers).json()
                    check('消息卡片持久化且不存确认 token',any(m.get('cardPayload',{}).get('cards') for m in history['items'] if m.get('cardPayload')) and confirmation['token'] not in json.dumps(history))
                    replay=turn([{'operation':'read_task','arguments':{}}],rid=request)
                    check('重复请求只恢复原 run',replay['replayed'] is True)
                    for _ in range(11):turn([{'operation':'read_task','arguments':{}}],message='读取当前采购任务')
                    # 通过真实 Java 接口构造历史夹具，避免用批量 Agent 请求触发正常聊天限流。
                    with httpx.Client(base_url=base,trust_env=False,timeout=10) as fixture:
                        backend_headers={**headers,'X-Agent-Service-Token':secret}
                        for _ in range(42):
                            started=fixture.post('/v2/agent/conversations/'+cid+'/runs',json={'clientRequestId':str(uuid.uuid4()),'text':'历史分页夹具'},headers=backend_headers)
                            started.raise_for_status();run=started.json()['data']
                            finished=fixture.post('/v2/agent/conversations/'+cid+'/runs/'+run['runId']+'/finish',
                                json={'generationState':'COMPLETED','text':'历史夹具回复','cardPayload':None},
                                headers={**backend_headers,'X-Agent-Run-Id':run['runId'],'X-Agent-Run-Owner':run['runOwner']})
                            finished.raise_for_status()
                    old=turn([{'operation':'read_task','arguments':{}}],rid=request)
                    check('超过最新一页的旧 run 仍恢复原消息',old['replayed'] and old['message']['id']==prepared['runId'])
                    detail=client.get('/v2/conversations/'+cid,headers=headers).json()
                    check('闭合消息摘要已保存并可恢复',detail['conversation']['summaryVersion']>=1 and bool(detail['conversation'].get('summary')))
                    # HTTP 客户端线程与此事件循环分离，缓存连接不跨循环共享；另建服务验证真实 Redis。
                java_client=V2Client(base,secret)
                service=ProcurementService(java_client,cache)
                await service.context(cid,token)
                check('真实 Redis 缓存已生成',bool(await cache.keys('om:v2:context:*')))
                await cache.flushdb()  # 仅本轮独立 Redis，没有用户数据卷。
                check('缓存清空后从 Java 重建',bool((await service.context(cid,token))['conversation']['summary']))
                subprocess.run(['docker','stop',docker],capture_output=True,check=True)
                check('Redis 停机仍可回源读取',bool((await service.context(cid,token))['task']))
                # --rm 容器停止即删除；新建同端口空 Redis，验证没有缓存也能恢复。
                await cache.aclose()
                docker=subprocess.run(['docker','run','-d','--rm','-p','127.0.0.1:'+port+':6379','redis:7','redis-server','--save','','--appendonly','no'],capture_output=True,text=True,check=True).stdout.strip()
                if not re.fullmatch('[a-f0-9]{64}',docker):raise RuntimeError('Unexpected disposable Redis identifier')
                cache=Redis.from_url(redis_url,decode_responses=True,socket_timeout=1,socket_connect_timeout=1)
                for _ in range(40):
                    try:await cache.ping();break
                    except Exception:await asyncio.sleep(.1)
                check('Redis 重建后任务仍可恢复',bool((await ProcurementService(java_client,cache).context(cid,token))['task']))
                await java_client.close();await cache.aclose()
                live_model=None
                if cfg.openai_api_key and os.getenv("ORDERMATE_V2_LIVE_MODEL")=="1":
                    from openai import AsyncOpenAI
                    options={'api_key':cfg.openai_api_key,'max_retries':0}
                    if cfg.openai_base_url:options['base_url']=cfg.openai_base_url
                    live_model=AsyncOpenAI(**options)
                app2=create_app(settings,model_client=live_model)
                with TestClient(app2) as client:
                    recovered=client.get('/v2/conversations/'+cid,headers=headers)
                    check('Agent 重建后找回原任务',recovered.status_code==200 and recovered.json()['task']['selection']['planId']==option['planId'])
                    with httpx.Client(base_url=base,trust_env=False,timeout=10) as login_client:
                        relogin=login_client.post('/users/login',json={'username':name,'password':'Foundation!123'},headers={'X-Forwarded-For':'127.0.0.3'})
                        relogin.raise_for_status();headers={'Authorization':'Bearer '+relogin.json()['data']}
                    again=client.get('/v2/conversations/'+cid,headers=headers)
                    check('重新登录按账号恢复原选择',again.status_code==200 and again.json()['task']['selection']['planId']==option['planId'])
                    class LostReceipt(httpx.AsyncBaseTransport):
                        def __init__(self,inner):self.inner,self.dropped=inner,False
                        async def handle_async_request(self,request):
                            response=await self.inner.handle_async_request(request)
                            if request.method=='POST' and request.url.path.endswith('/decision') and not self.dropped and response.status_code==200:
                                self.dropped=True;await response.aread();await response.aclose()
                                raise httpx.ReadError('injected lost receipt',request=request)
                            return response
                        async def aclose(self):await self.inner.aclose()
                    transport=app2.state.procurement.java._http
                    transport._transport=LostReceipt(transport._transport)
                    lost=client.post('/v2/confirmations/'+confirmation['id']+'/decision',json={'conversationId':cid,'approved':True},headers=headers)
                    check('Java 已提交但回执丢失时不重写',lost.status_code==503 and lost.json()['resultUnknown'])
                    restored=client.get('/v2/confirmations/'+confirmation['id'],params={'conversationId':cid},headers=headers)
                    check('原确认只读恢复已提交订单',restored.status_code==200 and restored.json()['confirmation']['status']=='EXECUTED')
                    decision=client.post('/v2/confirmations/' +confirmation['id']+'/decision',json={'conversationId':cid,'approved':True},headers=headers)
                    check('确认代理创建订单',decision.status_code==200 and decision.json()['status']=='EXECUTED')
                    order=decision.json()['orderSummary']['orderId']
                    repeated=client.post('/v2/confirmations/'+confirmation['id']+'/decision',json={'conversationId':cid,'approved':True},headers=headers)
                    check('重复批准返回同一订单',repeated.status_code==200 and repeated.json()['orderSummary']['orderId']==order)
                    completed=client.get('/v2/conversations/'+cid,headers=headers)
                    check('完成任务从权威详情恢复订单摘要',completed.status_code==200 and completed.json()['task']['task']['orderSummary']['orderId']==order)
                    denied=client.get('/v2/confirmations/'+confirmation['id'],params={'conversationId':cid},headers={'Authorization':'Bearer '+other})
                    check('跨账号确认恢复拒绝',denied.status_code==404)
                    fresh=str(uuid.uuid4())
                    cleared=client.post('/v2/conversations/'+cid+'/clear',json={'clientRequestId':fresh},headers=headers)
                    check('清空归档旧会话并创建新会话',cleared.status_code==200 and cleared.json()['conversation']['id']==fresh)
                    if live_model is not None:
                        probe=client.post('/v2/conversations/'+fresh+'/chat',json={'clientRequestId':str(uuid.uuid4()),
                            'message':'请不要调用任何工具，只用一句话请我提供采购预算、品类和数量。'},headers=headers)
                        if probe.status_code==200:check('真实模型经 v2 Agent 完成无业务写入的对话',bool(probe.json().get('answer')) and probe.json().get('data')==[])
                        else:print('UNVERIFIED live model: HTTP '+str(probe.status_code),flush=True)
                    else:print('UNVERIFIED live model: disabled or not configured',flush=True)
            print('合计：Agent 基础通过 '+str(passed)+' 项',flush=True)
        asyncio.run(verify())
    finally:
        subprocess.run(['docker','rm','-f',docker],capture_output=True)

if __name__=='__main__':main()
