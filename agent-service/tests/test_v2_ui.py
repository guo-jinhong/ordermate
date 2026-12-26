from types import SimpleNamespace as N
from fastapi import FastAPI
from fastapi.testclient import TestClient


def test_address_choices_are_authenticated_and_only_expose_display_fields():
    from app.v2.routes import router
    from app.v2.service import ProcurementService
    seen=[]
    class Java:
        async def request(self,method,path,token,**kwargs):
            seen.append((method,path,token))
            return [dict(id=3,name='测试收件人',phone='13800001234',province='广东省',city='深圳市',district='南山区',address='验收路1号',isDefault=1,userId=99)]
    app=FastAPI();app.include_router(router(ProcurementService(Java()),lambda:'jwt',N(),None,N(limit=lambda *a,**kw:lambda f:f)))
    with TestClient(app) as client:response=client.get('/v2/addresses')
    assert response.status_code==200
    item=response.json()['items'][0]
    assert set(item)=={'id','label','isDefault'} and '验收路1号' in item['label'] and '13800001234' not in item['label']
    assert seen==[('GET','/account-addresses','jwt')]


def test_completed_order_restores_even_when_confirmation_card_is_outside_latest_message_page():
    import asyncio
    from app.v2.service import ProcurementService
    class Java:
        async def request(self,method,path,token,**kwargs):
            if path=='/conversations/c':return {'id':'c','activeTaskId':'t','lastSeq':100,'summaryVersion':1}
            if path.endswith('/messages'):return {'items':[]}
            if path=='/tasks/t/options':return {'taskId':'t','task':{'status':'COMPLETED','orderSummary':None}}
            if path=='/tasks/t':return {'task':{'orderSummary':{'orderId':7,'orderNo':'ORD7','totalAmount':'20.00'}}}
            raise AssertionError(path)
    context=asyncio.run(ProcurementService(Java()).context('c','jwt'))
    assert context['task']['task']['orderSummary']['orderId']==7
