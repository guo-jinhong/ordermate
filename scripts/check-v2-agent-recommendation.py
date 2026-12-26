"""第四批：FastAPI 高层工具 -> 真实 Java/MySQL；仅由隔离 HTTP runner 调用。"""
import json
import os
import sys
import tempfile
import uuid
import httpx
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'agent-service'))
from fastapi.testclient import TestClient
from app.config import Settings
from app.main import create_app


def main():
    # 复用已有真实 HTTP 夹具函数，避免重复维护注册/商品契约。
    source = (ROOT / 'scripts/check-v2-multi-option-api.py').read_text(encoding='utf-8')
    scope = {'__file__': __file__}
    exec(compile(source[:source.index('jwt = register(')], __file__, 'exec'), scope)
    jwt = scope['register']('batch4_' + uuid.uuid4().hex[:10])
    scope.update(jwt=jwt, service={'X-Agent-Service-Token': os.environ['AGENT_SERVICE_TOKEN']})
    products = scope['same_type'](scope['catalog']())
    checks = 0
    def check(name, condition):
        nonlocal checks
        if not condition: raise AssertionError(name)
        checks += 1; print('PASS 第四批 ' + name, flush=True)
    cfg = Settings.from_env()
    live = os.environ.get('ORDERMATE_V2_LIVE_MODEL') == '1'
    with tempfile.TemporaryDirectory(dir=ROOT / '.runtime', prefix='batch4-') as tmp:
        settings = Settings(openai_api_key=cfg.openai_api_key if live else None,
            openai_model=cfg.openai_model, openai_base_url=cfg.openai_base_url if live else None,
            ecommerce_api_base_url=os.environ['V2_API_BASE'], agent_service_token=os.environ['AGENT_SERVICE_TOKEN'],
            request_timeout_seconds=5, max_tool_rounds=7, agent_mode='live' if live else 'demo',
            operation_db_path=str(Path(tmp)/'ops.db'), sqlite_path=str(Path(tmp)/'kb.db'))
        with TestClient(create_app(settings)) as client:
            headers = {'Authorization': 'Bearer ' + jwt}
            cid = str(uuid.uuid4())
            def post(path, body):
                result = client.post(path, headers=headers, json=body)
                if result.status_code != 200:
                    raise AssertionError((path, result.status_code, result.json()))
                return result.json()
            post('/v2/conversations', {'clientRequestId': cid})
            def turn(commands, text='采购测试', request_id=None, conversation=cid):
                body = dict(clientRequestId=request_id or str(uuid.uuid4()), message=text)
                if commands is not None: body['commands'] = commands
                return post(f'/v2/conversations/{conversation}/chat', body)
            def command(op, **args):return {'operation': op, 'arguments': args}
            p = products[0]
            incomplete = turn([command('set_requirements', items=[{'categoryId': p['categoryId'], 'productType': p['productType']}])])
            check('缺预算和数量集中澄清且不创建任务', incomplete['data'][0]['needsInput'] and
                  client.get('/v2/conversations/'+cid, headers=headers).json()['conversation'].get('activeTaskId') is None)
            item = dict(categoryId=p['categoryId'], productType=p['productType'], quantity=1, constraints=[], preferences=[])
            turn([command('set_requirements', budget='99999.00', items=[item])])
            rid = str(uuid.uuid4())
            published = turn([command('recommend')], request_id=rid)
            view = published['data'][0]['state']; option = view['group']['options'][0]
            check('程序选出真实最低价商品并发布', option['items'][0]['productId'] == p['productId'])
            check('未自动选中且推荐解释持久化', view['selection'] is None and '商品合计' in published['answer'] and
                any('商品合计' in m.get('text', '') for m in client.get('/v2/conversations/'+cid+'/messages', headers=headers).json()['items']))
            replay = turn([command('recommend')], request_id=rid)
            check('同请求只恢复原消息', replay['replayed'])
            replaced = turn([command('recommend', optionId=option['id'], kind='WHOLE')])
            current = replaced['data'][0]['state']['group']['options'][0]
            check('换整套保持策略且更换商品', current['strategy']=='BUDGET' and current['revision']==2 and current['planId']!=option['planId'])
            target = dict(requirementId=view['task']['requirements']['items'][0]['requirementId'], productId=current['items'][0]['productId'])
            changed = turn([command('recommend', optionId=option['id'], kind='ITEM', target=target)])
            check('换单项经 Java 范围校验', changed['data'][0]['generated'])
            before = changed['data'][0]['state']['task']['requirements']
            updated = turn([command('set_requirements', budget='0.01')])
            latest = updated['data'][0]['state']
            check('仅改预算保留原需求和ID', latest['task']['requirements']==before)
            impossible = turn([command('recommend')])
            check('预算不足无解不发布', not impossible['data'][0]['generated'] and impossible['data'][0]['state']['group'] is None)
            check('无解解释没有宣称绝对无货', '本轮' in impossible['answer'])
            recovery=str(uuid.uuid4());post('/v2/conversations',{'clientRequestId':recovery})
            turn([command('set_requirements',budget='99999.00',items=[item])],conversation=recovery)
            class LostPublish(httpx.AsyncBaseTransport):
                def __init__(self,inner):self.inner,self.dropped=inner,False
                async def handle_async_request(self,request):
                    response=await self.inner.handle_async_request(request)
                    if request.method=='POST' and request.url.path.endswith('/option-groups') and not self.dropped and response.status_code==200:
                        self.dropped=True;await response.aread();await response.aclose()
                        raise httpx.ReadError('injected lost publish receipt',request=request)
                    return response
                async def aclose(self):await self.inner.aclose()
            transport=client.app.state.procurement.java._http
            transport._transport=LostPublish(transport._transport)
            lost=client.post('/v2/conversations/'+recovery+'/chat',headers=headers,json={
                'clientRequestId':str(uuid.uuid4()),'message':'生成备选','commands':[command('recommend')]})
            restored=client.get('/v2/conversations/'+recovery,headers=headers).json()['task']
            group=restored['group']['id']
            check('发布已提交但丢回执按未知处理',lost.status_code==503 and lost.json()['resultUnknown'] and group)
            recovered=turn([command('recommend')],conversation=recovery)['data'][0]
            check('恢复原组不重复发布',not recovered['generated'] and recovered['state']['group']['id']==group)
            four=str(uuid.uuid4());post('/v2/conversations',{'clientRequestId':four})
            catalog=scope['catalog']()
            entries=[next(p for p in catalog if p['productType']==kind) for kind in ('smartphone','charger','headphones','keyboard')]
            turn([command('set_requirements',budget='9000.00',items=[dict(categoryId=p['categoryId'],productType=p['productType'],
                 quantity=2 if p['productType']=='smartphone' else 1) for p in entries])],conversation=four)
            before=client.get('/v2/conversations/'+four,headers=headers).json()['task']['task']['requirements']
            ids={r['productType']:r['requirementId'] for r in before['items']}
            turn([command('set_requirements',compatibilityRules=[dict(type='CHARGING_CONNECTOR_MATCH',
                deviceRequirementId=ids['smartphone'],accessoryRequirementId=ids['charger'])])],conversation=four)
            combined=turn([command('recommend')],conversation=four)['data'][0]['state']['group']['options'][0]
            check('四类需求不均数量及充电兼容经 Java 重算',sum(i['quantity'] for i in combined['items'])==5 and len(combined['items'])==4)
            if live and cfg.openai_api_key:
                # 两个独立会话：完整选购与缺项澄清，失败时使脚本失败，不能仅打印通过。
                for case in ('buy', 'clarify', 'multi'):
                    fresh = str(uuid.uuid4()); post('/v2/conversations', {'clientRequestId':fresh})
                    if case == 'buy':
                        text = f"请帮我选购1件{p['name']}，商品总预算99999元。只生成备选并说明依据，不选择、不准备确认。请查目录，类型是{p['productType']}，品类编号{p['categoryId']}。"
                    elif case == 'clarify':
                        text = '我想买点商品，请先问我需要补充哪些采购条件，不要替我猜数量和预算。'
                    else:
                        text = '请生成采购备选并说明依据：总预算9000元，要2台128GB及以上的智能手机（smartphone）和1个USB-C充电器（charger，connector_type=usb_c）。请查真实目录和属性；不选择、不准备确认。'
                    response = turn(None, text, conversation=fresh)
                    if case == 'buy':
                        state = client.get('/v2/conversations/'+fresh, headers=headers).json()
                        task = state.get('task') or {}
                        check('真实模型完整采购生成组合且不自动选择', bool(task.get('group')) and task.get('selection') is None and '商品合计' in response['answer'])
                    elif case == 'clarify':
                        check('真实模型缺项先澄清不创建任务', bool(response['answer']) and not
                            client.get('/v2/conversations/'+fresh, headers=headers).json()['conversation'].get('activeTaskId'))
                    else:
                        task=client.get('/v2/conversations/'+fresh,headers=headers).json().get('task') or {}
                        requirements=task.get('task',{}).get('requirements',{})
                        items=requirements.get('items',[])
                        if not task.get('group'):
                            print('DIAGNOSTIC multi '+json.dumps({'answer':response.get('answer'),'requirements':requirements,
                                'results':response.get('data')},ensure_ascii=False),flush=True)
                        check('真实模型多品类数量和硬条件未丢失', bool(task.get('group')) and
                            sorted(i['quantity'] for i in items)==[1,2] and
                            any(c['attribute']=='storage_gb' and c['operator']=='gte' and c['value']==128 for i in items for c in i.get('constraints',[])))
                        original_ids={i['requirementId'] for i in items}
                        turn(None,'只把商品总预算改成8500元，其余品类、数量和硬条件不变，然后重新生成备选，仍不要选择或准备确认。',conversation=fresh)
                        changed=client.get('/v2/conversations/'+fresh,headers=headers).json()['task']
                        check('真实模型后续改预算保留需求ID和条件', changed['task']['budget']=='8500.00' and
                            {i['requirementId'] for i in changed['task']['requirements']['items']}==original_ids and
                            changed['task']['requirements']['items']==items and bool(changed['group']))
            else:
                print('UNVERIFIED 第四批真实模型采购评测：未启用或未配置', flush=True)
    print(f'合计：第四批 Agent 通过 {checks} 项', flush=True)


if __name__ == '__main__':main()
