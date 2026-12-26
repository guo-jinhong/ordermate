import json
import httpx
import pytest

@pytest.mark.asyncio
async def test_write_receipt_loss_is_unknown_and_never_retried():
    from app.v2.client import V2Client, V2Error
    calls=[]
    async def handler(request):
        calls.append(request)
        raise httpx.ReadTimeout("lost")
    transport=httpx.AsyncClient(base_url="http://java/api",transport=httpx.MockTransport(handler))
    client=V2Client("http://java/api","service-secret-32-characters-long",http=transport)
    with pytest.raises(V2Error) as caught:
        await client.request("POST","/tasks/x/selected-confirmations","jwt",body={})
    assert caught.value.unknown and len(calls)==1
    await client.close()

@pytest.mark.asyncio
async def test_java_structured_conflict_is_preserved():
    from app.v2.client import V2Client, V2Error
    async def handler(request):
        assert request.headers["Authorization"]=="Bearer jwt"
        assert request.headers["X-Agent-Service-Token"].startswith("service")
        return httpx.Response(409,json={"code":409,"data":{"errorCode":"OPTION_VERSION_CONFLICT","retryable":False}})
    http=httpx.AsyncClient(base_url="http://java/api",transport=httpx.MockTransport(handler))
    client=V2Client("http://java/api","service-secret-32-characters-long",http=http)
    with pytest.raises(V2Error) as caught: await client.request("POST","/tasks/x/options/y/select","jwt",body={})
    assert caught.value.code=="OPTION_VERSION_CONFLICT" and not caught.value.unknown
    await client.close()

def test_model_context_recursively_excludes_authority_and_private_data():
    from app.v2.service import safe_context
    result=safe_context({"token":"om2_secret","runOwner":"owner","addressSnapshot":{"address":"private"},
        "plan":{"id":"p","items":[{"name":"phone","token":"nested"}]}})
    assert result=={"plan":{"id":"p","items":[{"name":"phone"}]}}

@pytest.mark.asyncio
async def test_summary_failure_still_finishes_run():
    from app.v2.service import ProcurementService
    from app.v2.client import V2Error
    class Java:
        def __init__(self):self.calls=[]
        async def request(self,method,path,token,**kwargs):
            self.calls.append(path)
            if path.endswith("/runs"):return {"created":True,"runId":"r","runOwner":"owner"}
            if path.endswith("/summary"):raise V2Error("SUMMARY_VERSION_CONFLICT",409)
            if path.endswith("/finish"):return {"id":"r","text":"完成","generationState":"COMPLETED"}
            if path.endswith("/messages"):return {"items":[]}
            return {"id":"c","lastSeq":40,"summaryVersion":1,"summaryThroughSeq":0}
    java=Java();service=ProcurementService(java)
    async def action(run,context):return {"answer":"完成","summary":{"expectedSummaryVersion":1,"throughSeq":2,"summary":"已核实的历史"}}
    await service.turn("c","request","你好","jwt",action)
    assert java.calls.index("/conversations/c/summary")<java.calls.index("/conversations/c/runs/r/finish")

@pytest.mark.asyncio
async def test_replayed_run_does_not_execute_action_again():
    from app.v2.service import ProcurementService
    class Java:
        async def request(self,method,path,token,**kwargs):
            if path.endswith("/runs"):return {"created":False,"runId":"r","generationState":"COMPLETED"}
            if path.endswith("/messages"):return {"items":[{"id":"r","role":"ASSISTANT","text":"原回复"}]}
            return {"id":"c","lastSeq":2}
    async def forbidden(*args):raise AssertionError("replayed action")
    result=await ProcurementService(Java()).turn("c","request","hi","jwt",forbidden)
    assert result["replayed"] and result["message"]["text"]=="原回复"

@pytest.mark.asyncio
async def test_context_cache_is_optional_and_never_substitutes_for_authorization():
    from app.v2.service import ProcurementService
    from app.v2.client import V2Error
    class Down:
        async def get(self,*a):raise ConnectionError()
        async def set(self,*a,**kw):raise ConnectionError()
    class Java:
        async def request(self,method,path,token,**kw):
            if token!='owner':raise V2Error('NOT_FOUND',404)
            if path.endswith('/messages'):return {'items':[{'id':'a','role':'ASSISTANT','text':'真实历史'}]}
            return {'id':'c','lastSeq':2,'summaryVersion':0,'updatedAt':'now'}
    service=ProcurementService(Java(),Down())
    assert (await service.context('c','owner'))['messages'][0]['text']=='真实历史'
    with pytest.raises(V2Error):await service.context('c','other')

@pytest.mark.asyncio
async def test_turn_timeout_after_business_attempt_is_unknown_and_finishes():
    import asyncio
    from app.v2.service import ProcurementService
    from app.v2.client import V2Error,business_write_started
    calls=[]
    class Java:
        async def request(self,method,path,token,**kw):
            calls.append(path)
            if path.endswith('/runs'):return {'created':True,'runId':'r','runOwner':'owner'}
            if path.endswith('/messages'):return {'items':[]}
            return {'id':'c','lastSeq':2}
    async def slow(run,context):
        business_write_started.set(True)
        await asyncio.sleep(.1)
    with pytest.raises(V2Error) as caught:
        await ProcurementService(Java(),timeout=.01).turn('c','request','hi','owner',slow)
    assert caught.value.code=='EXECUTION_TIMEOUT' and caught.value.unknown
    assert calls[-1].endswith('/finish')

@pytest.mark.asyncio
async def test_decision_proxy_keeps_confirmation_token_out_of_http_path():
    from app.v2.service import ProcurementService
    from uuid import uuid4
    calls=[]
    confirmation=str(uuid4());conversation=str(uuid4())
    class Java:
        async def request(self,method,path,token,**kw):
            calls.append(path)
            if method=='GET':return {'confirmation':{'id':confirmation,'token':'private-confirmation-token'}}
            return {'status':'EXECUTED'}
    assert (await ProcurementService(Java()).decision(conversation,confirmation,True,'jwt'))['status']=='EXECUTED'
    assert calls[-1]=='/confirmations/id/'+confirmation+'/decision'
    assert all('private-confirmation-token' not in path for path in calls)

@pytest.mark.asyncio
async def test_old_run_replay_pages_history_instead_of_reexecuting():
    from app.v2.service import ProcurementService
    class Java:
        async def request(self,method,path,token,**kw):
            if path.endswith('/runs'):return {'created':False,'runId':'old','generationState':'COMPLETED'}
            if kw.get('params',{}).get('beforeSeq')==10:return {'items':[{'id':'old','text':'历史原回复'}],'nextBeforeSeq':None}
            return {'items':[{'id':'new','seq':11}],'nextBeforeSeq':10}
    async def forbidden(*args):raise AssertionError('no replay')
    result=await ProcurementService(Java()).turn('c','request','hi','owner',forbidden)
    assert result['message']['text']=='历史原回复'

def test_bearer_jwt_pasted_into_text_is_not_model_context():
    from app.v2.service import safe_context
    jwt='eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2lnbmF0dXJl'
    assert jwt not in safe_context({'text':'Bearer '+jwt})['text']

@pytest.mark.asyncio
async def test_explicit_old_option_revision_is_not_silently_rebound_to_latest():
    from uuid import uuid4
    from app.v2.service import ProcurementService
    from app.v2.client import Run,V2Error
    option,plan=str(uuid4()),str(uuid4());writes=[]
    class Java:
        async def request(self,method,path,token,**kw):
            if method!='GET':writes.append(path)
            if path.endswith('/options'):return {'requirementsVersion':1,'selectionVersion':0,'group':{'options':[{'id':option,'planId':plan,'revision':2}]}}
            return {'activeTaskId':'task'}
    with pytest.raises(V2Error) as caught:
        await ProcurementService(Java()).execute('conversation','jwt',str(uuid4()),0,'select',
            {'optionId':option,'expectedOptionRevision':1},Run('run','owner'))
    assert caught.value.code=='OPTION_VERSION_CONFLICT' and not writes
