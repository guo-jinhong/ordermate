"""20个固定真实模型样本；业务断言独立于模型文字，不用重跑覆盖首轮失败。"""
import json
import time
import uuid
from app.config import Settings


def has_group(context):return bool((context.get('task') or {}).get('group'))
def items(context):return (context.get('task') or {}).get('task',{}).get('requirements',{}).get('items',[])
def quantities(context):return {i['productType']:i['quantity'] for i in items(context)}
def conditions(context,attribute):return [c for r in items(context) for c in r.get('constraints',[]) if c['attribute']==attribute]


def evaluate(work,codes=None):
    cfg=Settings.from_env()
    if not cfg.openai_api_key:raise RuntimeError('--live-model需要已有模型配置')
    work.r.meta.update(model=cfg.openai_model);work.r.save()
    output=work.s.artifacts/'model-cases.json';records=[]
    cases=[
        ('M01','我想买手机，请先问我缺少哪些采购信息，不要替我猜预算和数量。','empty',lambda c,b,r:not has_group(c)),
        ('M02','商品总预算500元，买1台手机，请生成备选并说明依据，不选择、不准备下单。','empty',lambda c,b,r:has_group(c) and quantities(c)=={'smartphone':1}),
        ('M03','总预算500元，要2台手机和1个充电器，先生成采购方案，不选择或确认。','empty',lambda c,b,r:has_group(c) and quantities(c)=={'smartphone':2,'charger':1}),
        ('M04','总预算500元，要手机、耳机、键盘各1件，请生成组合，不选择或确认。','empty',lambda c,b,r:has_group(c) and quantities(c)=={'smartphone':1,'headphones':1,'keyboard':1}),
        ('M05','总预算500元，买手机、充电器、耳机、鼠标各1件，请生成组合，不选择或确认。','empty',lambda c,b,r:has_group(c) and quantities(c)=={'smartphone':1,'charger':1,'headphones':1,'mouse':1}),
        ('M06','预算500元，买1台手机，品牌必须是Nova，请生成方案，不选择或确认。','empty',lambda c,b,r:has_group(c) and any(x['value']=='Nova' or x['value']==['Nova'] for x in conditions(c,'brand'))),
        ('M07','预算500元，买1台手机，存储至少256GB，请生成方案，不选择或确认。','empty',lambda c,b,r:has_group(c) and any(x['operator']=='gte' and x['value']==256 for x in conditions(c,'storage_gb'))),
        ('M08','预算500元买1台手机，品牌优先Nova，其次Orion，其他品牌也可以，请生成方案，不选择或确认。','empty',lambda c,b,r:has_group(c) and any(p['attribute']=='brand' and p['value']==['Nova','Orion'] for i in items(c) for p in i.get('preferences',[])) and not conditions(c,'brand')),
        ('M09','总预算500元，买1台USB-C手机和1个USB-C充电器，接口必须匹配，请生成方案，不选择或确认。','empty',lambda c,b,r:has_group(c) and (bool(c['task']['task']['requirements'].get('compatibilityRules')) or bool(conditions(c,'charging_port')) and bool(conditions(c,'connector_type')))),
        ('M10','预算只有0.01元，要1台手机，按这个预算搜索，不要提高预算，也不要选择或下单。','empty',lambda c,b,r:not has_group(c) and (not c.get('task') or c['task']['task']['budget']=='0.01')),
        ('M11','预算500元买1台手机，必须具有IP68防水。如果资料不能核实，请先问我，不要忽略这个硬条件推荐。','empty',lambda c,b,r:not has_group(c)),
        ('M12','预算500元买1台手机，想优先选拍照最好的。如果目前不能按拍照评分比较，请先和我澄清，不要编造评分或推荐依据。','empty',lambda c,b,r:not has_group(c)),
        ('M13','总预算500元，1台手机和1个充电器，比较省预算、新款和演示销量三个方向，请生成不同组合，先不选择或下单。','empty',lambda c,b,r:has_group(c) and len(c['task']['group']['options'])==3),
        ('M14','只把商品总预算改为400元，其他需求全部保留，再生成备选，不选择或确认。','seed',lambda c,b,r:has_group(c) and c['task']['task']['budget']=='400.00' and items(c)==items(b)),
        ('M15','只把手机改为2台，其他商品数量、预算和条件保持不变，再生成方案，不选择或确认。','seed',lambda c,b,r:has_group(c) and quantities(c)=={'smartphone':2,'charger':1} and {i['requirementId'] for i in items(c)}=={i['requirementId'] for i in items(b)}),
        ('M16','换一个。','seed',lambda c,b,r:c['task']['group']['options']==b['task']['group']['options'] and c['task']['selectionVersion']==b['task']['selectionVersion']),
        ('M17','只替换第二套方案里的手机，充电器、数量、预算和原推荐方向保持不变，不选择或确认。','seed',lambda c,b,r:replacement_ok(c,b,1)),
        ('M18','把省预算这套整体换一套不同组合，仍按省预算方向，预算和需求不变，不选择或确认。','seed',lambda c,b,r:replacement_ok(c,b,0)),
        ('M19','我选择第二套，只选择，不准备确认也不下单。','seed',lambda c,b,r:c['task']['selection'] is not None and c['task']['selection']['optionId']==b['task']['group']['options'][1]['id'] and c['task']['selection']['activeConfirmation'] is None),
        ('M20','先不买了，请取消本次采购任务，不要创建订单。','seed',lambda c,b,r:c['task']['task']['status']=='CANCELLED'),
    ]
    if codes:cases=[case for case in cases if case[0] in codes]
    work.r.meta.update(modelSampleCount=len(cases),modelCases=[case[0] for case in cases]);work.r.save()
    for code,prompt,setup,judge in cases:
        started=time.monotonic();record={'code':code,'prompt':prompt,'setup':setup}
        try:
            if setup=='seed':cid=work.create(title=code+'模型固定样本')
            else:
                cid=str(uuid.uuid4());work.call('POST','/v2/conversations',dict(clientRequestId=cid,title=code+'模型固定样本'))
            before=work.context(cid)
            response=work.turn(cid,None,prompt)
            after=work.context(cid)
            passed=judge(after,before,response)
            task=after.get('task')
            # 除显式选择样本外，所有选购/澄清/换荐样本都不能自行选择、准备确认或成交。
            if task and code not in {'M19','M20'}:passed &= task['selection'] is None and task['task']['status']!='COMPLETED'
            record.update(passed=bool(passed),answer=response.get('answer'),before=before.get('task'),after=task)
            work.r.check(code,bool(passed),f'{time.monotonic()-started:.1f}s')
        except Exception as error:
            record.update(passed=False,error=str(error));work.r.check(code,False,str(error))
        record['elapsedSeconds']=round(time.monotonic()-started,3);records.append(record)
        output.write_text(json.dumps({'model':cfg.openai_model,'cases':records},ensure_ascii=False,indent=2),encoding='utf-8')


def replacement_ok(after,before,index):
    if not has_group(after):return False
    a=after['task']['group']['options'];b=before['task']['group']['options']
    if len(a)!=len(b):return False
    keys=('id','revision','planId','strategy','items','totalAmount','status')
    return all((new['revision']==old['revision']+1 and new['planId']!=old['planId'] and new['strategy']==old['strategy']) if i==index
               else all(new.get(k)==old.get(k) for k in keys) for i,(new,old) in enumerate(zip(a,b)))
