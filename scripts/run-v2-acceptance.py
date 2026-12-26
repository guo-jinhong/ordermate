"""第六批可重复验收。默认固定业务/故障；--live-model另跑20个真实模型样本；--browser另跑真实Vue。

使用独立Docker MySQL/Redis及本轮卷，结束自动清理，不连接开发数据库。
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import subprocess
import sys
import time
import uuid
import httpx
from acceptance_stack import Stack,ROOT
from acceptance_support import Report


class Acceptance:
    def __init__(self,stack):
        self.s=stack;self.r=Report(stack.artifacts/'report.json');self.r.meta={'scope':'isolated DEMO fixtures','modelEnabled':stack.live,
            'images':{'mysql':stack.mysql_image,'redis':stack.redis_image}}
        self.client=httpx.Client(trust_env=False,timeout=80,headers={'X-Forwarded-For':'127.0.0.6'})
        self.username='accept_'+uuid.uuid4().hex[:10];self.password='Acceptance!123'
        self.call('POST','/users/register',dict(username=self.username,password=self.password,email=self.username+'@example.com'),java=True,auth=False)
        self.token=self.call('POST','/users/login',dict(username=self.username,password=self.password),java=True,auth=False)
        self.address=self.call('POST','/addresses',dict(name='验收用户',phone='13800001234',province='广东省',city='深圳市',district='南山区',address='演示验收路1号',isDefault=1),java=True)['id']
        self.browser_cases={}
    def call(self,method,path,body=None,java=False,auth=True,expected=200):
        headers={}
        match=__import__('re').search(r'/v2/conversations/([a-f0-9-]{36})/chat',path)
        if match:
            # 每个独立样本模拟独立本机客户端，不用批量夹具消耗浏览器的正常限流名额。
            value=uuid.UUID(match.group(1)).bytes
            headers['X-Forwarded-For']=f'127.1.{value[0]}.{max(1,value[1])}'
        if auth:headers['Authorization']='Bearer '+self.token
        if java and path.startswith('/v2/agent'):headers['X-Agent-Service-Token']=self.s.service
        response=self.client.request(method,(self.s.java_base if java else self.s.agent_base)+path,headers=headers,json=body)
        if response.status_code!=expected:raise RuntimeError(f'{method} {path}: HTTP {response.status_code} '+str(response.json().get('errorCode','')))
        payload=response.json();return payload.get('data') if java else payload
    def turn(self,cid,commands=None,text='固定验收操作',rid=None):
        return self.call('POST',f'/v2/conversations/{cid}/chat',dict(clientRequestId=rid or str(uuid.uuid4()),message=text,**({'commands':commands} if commands is not None else {})))
    def command(self,op,**args):return dict(operation=op,arguments=args)
    def context(self,cid):return self.call('GET','/v2/conversations/'+cid)
    def create(self,title='第六批采购验收',items=None,budget='500.00',publish=True):
        cid=str(uuid.uuid4());self.call('POST','/v2/conversations',dict(clientRequestId=cid,title=title))
        if items is None:items=[dict(categoryId=1,productType=k,quantity=1,query='验收') for k in ('smartphone','charger')]
        self.turn(cid,[self.command('set_requirements',budget=budget,items=items)])
        if publish:self.turn(cid,[self.command('recommend')])
        return cid
    def select(self,cid,index=0):
        option=self.context(cid)['task']['group']['options'][index]
        self.turn(cid,[self.command('select',optionId=option['id'],expectedOptionRevision=option['revision'],planId=option['planId'])]);return option
    def prepare(self,cid):return self.turn(cid,[self.command('prepare',addressId=self.address,paymentMethod='DEMO')])['confirmation']
    def result(self,cid,fid):return self.call('GET',f'/v2/confirmations/{fid}?conversationId={cid}')
    def decide(self,cid,fid,approved=True):return self.call('POST',f'/v2/confirmations/{fid}/decision',dict(conversationId=cid,approved=approved))
    def stock(self):return self.s.sql('SELECT id,stock FROM products ORDER BY id')
    def order_count(self,tid):
        return self.s.sql('SELECT COUNT(*) FROM orders o JOIN om_selection_tasks t ON o.user_id=t.user_id AND o.idempotency_key=t.purchase_intent_key WHERE t.id=%s',(tid,))[0][0]
    def business(self):
        r=self.r;cid=self.create();self.browser_cases['normal']=cid
        view=self.context(cid)['task'];options=view['group']['options']
        r.check('B01_three_distinct',len(options)==3 and [o['strategy'] for o in options]==['BUDGET','NEWEST','POPULAR'])
        chosen=self.select(cid);confirmation=self.prepare(cid);selection=self.context(cid)['task']['selectionVersion']
        other=options[1];before=chosen['planId']
        response=self.turn(cid,[self.command('recommend',optionId=other['id'],kind='WHOLE')])
        after=self.context(cid)['task']
        r.check('B02_unselected_replacement_preserves_confirmation',after['selectionVersion']==selection and after['selection']['planId']==before and self.result(cid,confirmation['id'])['confirmation']['status']=='PENDING')
        # ITEM 缺少替代：限定唯一耳机，不能偷偷替换其他需求或消耗版本。
        unique=self.create(items=[dict(categoryId=1,productType='headphones',quantity=1,query='验收耳机')]);self.select(unique);uf=self.prepare(unique)
        uv=self.context(unique)['task'];uo=uv['group']['options'][0];item=uo['items'][0];allocation=item['requirementAllocations'][0]
        result=self.turn(unique,[self.command('recommend',optionId=uo['id'],kind='ITEM',target=dict(requirementId=allocation['requirementId'],productId=item['productId']))])
        latest=self.context(unique)['task']
        r.check('B03_no_alternative_keeps_versions',not result['data'][0]['generated'] and latest['selectionVersion']==uv['selectionVersion'] and latest['group']['options'][0]['revision']==uo['revision'] and self.result(unique,uf['id'])['confirmation']['status']=='PENDING')
        # 共同预算更新使全组及旧确认失效。
        self.turn(unique,[self.command('set_requirements',budget='50.00')]);invalid=self.result(unique,uf['id'])
        r.check('B04_shared_requirements_invalidates',self.context(unique)['task']['group'] is None and invalid['confirmation']['status']!='PENDING')
        for mode,count in [('missing',1),('zero',2),('stale',2)]:
            self.s.facts(mode);case=self.create(title='资料状态：'+mode)
            found=self.context(case)['task']['group']['options']
            r.check('B05_data_'+mode,len(found)==count and (mode=='missing' or all(o['strategy']!='POPULAR' for o in found)))
            self.browser_cases[mode]=case
        self.s.facts()
        low=self.create(title='预算不足',budget='0.01');self.browser_cases['no_solution']=low
        r.check('B06_no_solution_no_publication',self.context(low)['task']['group'] is None)
        # 竞争操作实际同时发起，不用顺序调用冒充并发。
        concurrent=self.create();option=self.select(concurrent);f=self.prepare(concurrent);tid=self.context(concurrent)['task']['taskId'];stocks=self.stock()
        with ThreadPoolExecutor(2) as pool:
            futures=[pool.submit(self.decide,concurrent,f['id']) for _ in range(2)]
            results=[p.result() for p in futures]
        r.check('B07_concurrent_same_confirmation_once',len({v['orderSummary']['orderId'] for v in results})==1 and self.order_count(tid)==1)
        expected={i['productId']:i['quantity'] for i in option['items']};now=dict(self.stock())
        r.check('B08_inventory_once',all(now[pid]==stock-expected.get(pid,0) for pid,stock in stocks))
        race=self.create();o=self.select(race);f=self.prepare(race);tid=self.context(race)['task']['taskId']
        def replace():
            try:return self.turn(race,[self.command('recommend',optionId=o['id'],kind='WHOLE')])
            except RuntimeError:return {'conflict':True}
        def approve():
            try:return self.decide(race,f['id'])
            except RuntimeError:return {'conflict':True}
        with ThreadPoolExecutor(2) as pool:
            a=pool.submit(replace);b=pool.submit(approve);a.result();b.result()
        view=self.context(race)['task'];state=self.result(race,f['id'])['confirmation']['status']
        r.check('B09_replacement_approval_race',self.order_count(tid)<=1 and (view['task']['status']=='COMPLETED' and state=='EXECUTED' or view['selection'] is None and state!='EXECUTED'))
        switch=self.create();original=self.select(switch);f=self.prepare(switch);before=self.context(switch)['task'];target=before['group']['options'][1]
        def switch_option():
            try:return self.turn(switch,[self.command('select',optionId=target['id'],expectedOptionRevision=target['revision'],planId=target['planId'])])
            except RuntimeError:return {'conflict':True}
        def approve_old():
            try:return self.decide(switch,f['id'])
            except RuntimeError:return {'conflict':True}
        with ThreadPoolExecutor(2) as pool:
            a=pool.submit(switch_option);b=pool.submit(approve_old);a.result();b.result()
        after=self.context(switch)['task'];count=self.order_count(after['taskId']);status=self.result(switch,f['id'])['confirmation']['status']
        r.check('B10_selection_approval_race',(count==1 and status=='EXECUTED' and after['selection']['optionId']==original['id']) or
                (count==0 and status!='EXECUTED' and after['selection']['optionId']==target['id']))
        # 真实报价/可售变化后批准应被拒绝，不以静态错误夹具代替业务重验。
        for field,changed in [('price','101.00'),('stock',0),('status',0)]:
            case=self.create();o=self.select(case);f=self.prepare(case);task=self.context(case)['task'];stocks=self.stock()
            pid=next(i['productId'] for i in o['items'] if i['productId']==9001)
            old=self.s.sql(f'SELECT {field} FROM products WHERE id=%s',(pid,))[0][0]
            self.s.sql(f'UPDATE products SET {field}=%s WHERE id=%s',(changed,pid))
            try:
                try:self.decide(case,f['id'])
                except RuntimeError:pass
                result=self.result(case,f['id'])
                current=result['confirmation'];expected_code={'price':'PRICE_CHANGED','stock':'STOCK_CHANGED','status':'PLAN_STALE'}[field]
                r.check('B11_changed_'+field+'_rejects_order',current['status']=='INVALIDATED' and result['errorCode']==expected_code and self.order_count(task['taskId'])==0,
                        str({'status':current['status'],'errorCode':result['errorCode']}))
            finally:self.s.sql(f'UPDATE products SET {field}=%s WHERE id=%s',(old,pid))
            r.check('B12_'+field+'_no_inventory_side_effect',self.stock()==stocks)
        self.browser_cases['normal']=self.create(title='三策略比较与换荐')
        self.browser_cases['empty']=self.create(title='新的空采购会话',publish=False)
        r.meta['browserCases']=self.browser_cases;r.save()
    def faults(self):
        r=self.r
        # 缩短租期仅在故障阶段的本轮Java进程使用，正常模型评测仍用90秒。
        self.s.start_java(lease=3)
        for phase in ('before','after'):
            cid=self.create(publish=False);tid=self.context(cid)['task']['taskId'];rid=str(uuid.uuid4())
            self.s.proxy.arm('/option-groups',phase,'hold',drop_after_hold=True)
            with ThreadPoolExecutor(1) as pool:
                future=pool.submit(self.turn,cid,[self.command('recommend')],'崩溃恢复验收',rid)
                if not self.s.proxy.reached.wait(15):raise RuntimeError('fault gate not reached')
                self.s.kill('agent');self.s.proxy.release.set()
                try:future.result()
                except (httpx.HTTPError,RuntimeError):pass
            self.s.start_agent();view=self.context(cid)
            exists=view['task']['group'] is not None
            r.check('F01_agent_kill_'+phase,exists==(phase=='after'))
            # 新run取得已过期租期；旧PENDING必须收敛且不能重放发布。
            if phase=='before':
                deadline=time.monotonic()+6
                while self.s.sql('SELECT run_lease_expires_at>UTC_TIMESTAMP() FROM om_conversations WHERE id=%s',(cid,))[0][0] and time.monotonic()<deadline:time.sleep(.1)
                self.turn(cid,[self.command('read_task')]);page=self.call('GET',f'/v2/conversations/{cid}/messages')
                r.check('F02_run_takeover_'+phase,all(m['generationState']!='PENDING' for m in page['items'] if m['role']=='ASSISTANT') and self.order_count(tid)==0)
            else:
                self.browser_cases['interrupted']=cid
                r.check('F02_committed_group_readonly_recovery',view['task']['group'] is not None and self.order_count(tid)==0)
        for kind in ('agent','java'):
            cid=self.create();self.select(cid);f=self.prepare(cid);tid=self.context(cid)['task']['taskId'];stocks=self.stock()
            self.s.proxy.arm('/decision','after','hold',drop_after_hold=True)
            with ThreadPoolExecutor(1) as pool:
                future=pool.submit(self.decide,cid,f['id'])
                if not self.s.proxy.reached.wait(15):raise RuntimeError('decision gate not reached')
                self.s.kill(kind);self.s.proxy.release.set()
                try:future.result()
                except (httpx.HTTPError,RuntimeError):pass
            self.s.start_agent() if kind=='agent' else self.s.start_java(lease=3)
            result=self.result(cid,f['id']);order=result['orderSummary']['orderId']
            repeated=self.decide(cid,f['id'])
            r.check('F03_commit_then_kill_'+kind,result['confirmation']['status']=='EXECUTED' and repeated['orderSummary']['orderId']==order and self.order_count(tid)==1)
            self.browser_cases['completed']=cid
        # 真正停在未提交事务中：独立库触发器只暂停目标商品的订单项插入。
        rollback=self.create();self.select(rollback);f=self.prepare(rollback);tid=self.context(rollback)['task']['taskId'];stocks=self.stock()
        trigger='om6_delay_'+self.s.prefix[4:]
        self.s.sql(f'CREATE TRIGGER {trigger} BEFORE INSERT ON order_items FOR EACH ROW BEGIN IF NEW.product_id=9001 THEN DO SLEEP(12); END IF; END')
        with ThreadPoolExecutor(1) as pool:
            future=pool.submit(self.decide,rollback,f['id']);observed=False;end=time.monotonic()+10
            while time.monotonic()<end:
                count=self.s.sql('SELECT COUNT(*) FROM orders o JOIN om_selection_tasks t ON o.user_id=t.user_id AND o.idempotency_key=t.purchase_intent_key WHERE t.id=%s',(tid,),uncommitted=True)[0][0]
                if count==1:observed=True;break
                time.sleep(.05)
            r.check('F08_uncommitted_order_observed',observed)
            self.s.kill('java')
            try:future.result()
            except (httpx.HTTPError,RuntimeError):pass
        self.s.start_java(lease=3);self.s.sql(f'DROP TRIGGER {trigger}')
        r.check('F09_java_kill_transaction_rollback',observed and self.order_count(tid)==0 and self.stock()==stocks and self.result(rollback,f['id'])['confirmation']['status']=='PENDING')
        self.decide(rollback,f['id']);r.check('F10_explicit_retry_after_rollback_once',self.order_count(tid)==1)
        cid=self.browser_cases['completed'];original=self.context(cid)['task']['task']['orderSummary']
        name=self.s.prefix+'-redis';self.s.docker('stop',name)
        r.check('F04_redis_down_read_fallback',self.context(cid)['task']['task']['orderSummary']==original)
        self.s.kill('agent');failed=False
        try:self.s.start_agent(wait=10)
        except RuntimeError:failed=True
        r.check('F04b_checkpoint_cold_start_requires_redis',failed,'旧checkpoint启动依赖，不能宣称完整应用Redis离线冷启动可用')
        self.s.docker('start',name);self.s.recreate('redis');self.s.start_agent()
        r.check('F05_redis_container_rebuilt',self.context(cid)['task']['task']['orderSummary']==original)
        # 数据卷重建验证必须包含真实订单和库存，不以一个marker代替业务数据。
        stocks=self.stock();self.s.kill('java');self.s.recreate('mysql');self.s.start_java()
        r.check('F06_mysql_volume_rebuilt',self.context(cid)['task']['task']['orderSummary']==original and self.stock()==stocks)
        self.s.start_agent();r.check('F07_full_agent_restart_restore',self.context(cid)['task']['task']['orderSummary']==original)
    def browser(self):
        output=ROOT/'output/playwright'/self.s.prefix;output.mkdir(parents=True,exist_ok=True)
        state=dict(url=self.s.url,username=self.username,password=self.password,cases=self.browser_cases,output=str(output).replace('\\','/'),live=self.s.live)
        snippet='async page => { const config='+json.dumps(state,ensure_ascii=False)+';\n'+(ROOT/'scripts/check-v2-acceptance-browser.js').read_text(encoding='utf-8')+'\n}'
        code=self.s.private/'browser.js';code.write_text(snippet,encoding='utf-8')
        session=self.s.prefix
        def cli(*args):
            with (self.s.artifacts/'browser.log').open('a',encoding='utf-8') as log:
                return subprocess.run(['cmd.exe','/d','/c','npx','--yes','--package','@playwright/cli','playwright-cli','-s='+session,*args],cwd=ROOT,env=self.s.env,stdout=log,stderr=subprocess.STDOUT,timeout=240).returncode
        try:
            if cli('open',self.s.url):raise RuntimeError('browser open failed')
            self.r.check('UI_full_stack',cli('run-code','--filename='+str(code))==0)
        finally:cli('close')
    def serve(self):
        ready=ROOT/'.runtime/batch6-preview.json';stop=ROOT/'.runtime/batch6-preview.stop'
        if ready.exists():raise RuntimeError('已有验收预览，请先结束原预览')
        stop.unlink(missing_ok=True)
        preview_cases={**self.browser_cases,'normal':self.create(title='三策略采购体验')}
        data=dict(prefix=self.s.prefix,url=self.s.url,username=self.username,password=self.password,cases=preview_cases,
                  dataKind='DEMO fixtures',expiresInMinutes=30)
        self.r.meta['manualAcceptance']='pending user review';self.r.save()
        ready.write_text(json.dumps(data,ensure_ascii=False,indent=2),encoding='utf-8')
        print('PREVIEW '+self.s.url+' 临时账号见 .runtime/batch6-preview.json；写入 batch6-preview.stop 结束',flush=True)
        try:
            end=time.monotonic()+1800
            while not stop.exists() and time.monotonic()<end:
                if any(p.poll() is not None for p in self.s.processes.values()):raise RuntimeError('预览服务异常退出')
                time.sleep(.5)
        finally:ready.unlink(missing_ok=True);stop.unlink(missing_ok=True)


def main():
    parser=argparse.ArgumentParser();parser.add_argument('--live-model',action='store_true');parser.add_argument('--browser',action='store_true')
    parser.add_argument('--serve',action='store_true',help='验收后保留30分钟独立预览，供用户手动体验；不迁移开发库')
    parser.add_argument('--model-cases',nargs='+',choices=[f'M{i:02d}' for i in range(1,21)],help='仅复核指定模型样本，保留之前独立报告')
    parser.add_argument('--phase',choices=['all','business','faults','model'],default='all')
    args=parser.parse_args();stack=Stack(args.live_model)
    try:
        stack.start();work=Acceptance(stack)
        if args.phase in ('all','business'):work.business()
        if args.live_model and args.phase in ('all','model'):
            from acceptance_models import evaluate
            evaluate(work,args.model_cases)
        if args.phase in ('all','faults'):work.faults()
        if args.browser:work.browser()
        print('RESULT '+str(stack.artifacts/'report.json'),flush=True)
        if work.r.failed:raise SystemExit(1)
        if args.serve:work.serve()
    finally:stack.close()


if __name__=='__main__':main()
