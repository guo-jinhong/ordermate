"""第四批三策略真实契约验收；人工 DEMO 快照，不冒充真实市场销量或生产资料。"""
import json
import os
import sys
import tempfile
import uuid
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'agent-service'))
from fastapi.testclient import TestClient
from app.config import Settings
from app.main import create_app


def main():
    source=(ROOT/'scripts/check-v2-multi-option-api.py').read_text(encoding='utf-8')
    scope={'__file__':__file__}
    exec(compile(source[:source.index('jwt = register(')],__file__,'exec'),scope)
    token=scope['register']('strategy_'+uuid.uuid4().hex[:10])
    scope.update(jwt=token,service={'X-Agent-Service-Token':os.environ['AGENT_SERVICE_TOKEN']})
    phones=[p for p in scope['catalog']() if p['productType']=='smartphone']
    assert len(phones)>=2
    admin=os.environ['V2_API_ADMIN_JWT']
    for i,p in enumerate(phones):
        status,result=scope['call']('PUT',f"/v2/agent/admin/products/{p['productId']}/release-fact",
            {'expectedVersion':0,'releaseDate':f'2025-{i+1:02d}-01','sourceKind':'DEMO','sourceRef':'fixture:agent-strategy'},
            jwt=admin,headers=scope['service'])
        assert status==200,(status,result)
    passed=0
    def check(name,condition):
        nonlocal passed
        if not condition:raise AssertionError(name)
        passed+=1; print('PASS 三策略 '+name,flush=True)
    cfg=Settings.from_env()
    with tempfile.TemporaryDirectory(dir=ROOT/'.runtime',prefix='strategy-') as tmp:
        settings=Settings(openai_api_key=None,openai_model=cfg.openai_model,openai_base_url=None,
            ecommerce_api_base_url=os.environ['V2_API_BASE'],agent_service_token=os.environ['AGENT_SERVICE_TOKEN'],
            request_timeout_seconds=5,max_tool_rounds=5,agent_mode='demo',
            operation_db_path=str(Path(tmp)/'ops.db'),sqlite_path=str(Path(tmp)/'kb.db'))
        with TestClient(create_app(settings)) as client:
            cid=str(uuid.uuid4());headers={'Authorization':'Bearer '+token}
            def post(path,body):
                response=client.post(path,headers=headers,json=body)
                assert response.status_code==200,(response.status_code,response.json())
                return response.json()
            post('/v2/conversations',{'clientRequestId':cid})
            def turn(op,args):return post(f'/v2/conversations/{cid}/chat',{'clientRequestId':str(uuid.uuid4()),'message':'三策略测试',
                'commands':[{'operation':op,'arguments':args}]})
            turn('set_requirements',{'budget':'99999.00','items':[dict(categoryId=phones[0]['categoryId'],productType='smartphone',quantity=q) for q in (1,2)]})
            result=turn('recommend',{})['data'][0]
            options=result['state']['group']['options']
            check('三种方向真实落库且不重复', [o['strategy'] for o in options]==['BUDGET','NEWEST','POPULAR'] and len({o['plan']['combinationHash'] for o in options})==3)
            check('上市来源与版本由 Java 核实', all(f['sourceKind']=='DEMO' and f['sourceRef']=='fixture:agent-strategy' for f in options[1]['evidence']['releaseFacts']))
            check('销量统计域与窗口明确为演示',options[2]['evidence']['dataKind']=='DEMO' and options[2]['evidence']['windowStart'])
            check('新品和销量解释带真实事实', '2025-' in result['answer'] and '演示订单样本' in result['answer'])
            selected=options[0]
            turn('select',{'optionId':selected['id']})
            other=options[1]
            replacement=turn('recommend',{'optionId':other['id'],'kind':'WHOLE'})['data'][0]
            state=replacement['state']
            check('更新未选中套保留选择版本',state['selection']['optionId']==selected['id'] and state['selectionVersion']==1)
            check('换整套保持 NEWEST 证据与策略',next(o for o in state['group']['options'] if o['id']==other['id'])['strategy']=='NEWEST')
            # ITEM 无替代也必须保持选中/确认，不用调用写入后失败来伪装无解。
            check('未自动准备下单确认',state['selection']['activeConfirmation'] is None)
    print('合计：三策略真实接口通过 '+str(passed)+' 项',flush=True)


if __name__=='__main__':main()
