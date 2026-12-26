from types import SimpleNamespace as N
from uuid import uuid4
from fastapi import FastAPI
from fastapi.testclient import TestClient


def test_model_ignoring_serial_tool_flag_is_corrected_without_executing_batch():
    from app.v2.routes import router
    from app.v2.service import ProcurementService
    paths=[]; messages_seen=[]
    class Java:
        async def request(self,method,path,token,**kw):
            paths.append(path)
            if path.endswith('/runs'):return {'created':True,'runId':str(uuid4()),'runOwner':'owner'}
            if path.endswith('/messages'):return {'items':[]}
            return {'lastSeq':0,'summaryVersion':0,'summaryThroughSeq':0}
    class Model:
        async def create(self,**kw):
            messages_seen.append(list(kw['messages']))
            if len(messages_seen)==1:
                calls=[N(id=str(i),function=N(name='procurement',arguments='{"operation":"catalog","arguments":{}}')) for i in range(2)]
                return N(choices=[N(message=N(tool_calls=calls,content=None))])
            return N(choices=[N(message=N(tool_calls=[],content='请说明采购预算、品类和数量。'))])
    model=Model();model.chat=N(completions=model)
    limiter=N(limit=lambda *a,**kw:lambda f:f)
    app=FastAPI()
    app.include_router(router(ProcurementService(Java()),lambda:'jwt',
        N(public_readonly=False,max_tool_rounds=3,openai_model='fixture'),model,limiter))
    with TestClient(app) as client:
        result=client.post(f'/v2/conversations/{uuid4()}/chat',json={'clientRequestId':str(uuid4()),'message':'想买点东西'})
    assert result.status_code==200 and '数量' in result.json()['answer']
    assert not any('/catalog/' in p for p in paths)
    assert len([m for m in messages_seen[1] if m['role']=='tool'])==2


def test_completed_recommendation_uses_program_explanation_without_an_extra_model_round():
    from app.v2.routes import router
    from app.v2.service import ProcurementService
    from tests.test_v2_recommendation import Backend
    backend=Backend();original=backend.request
    async def request(method,path,token,**kwargs):
        if path.endswith('/runs'):return {'created':True,'runId':str(uuid4()),'runOwner':'owner'}
        if path.endswith('/messages'):return {'items':[]}
        if path.endswith('/finish'):return {}
        if path.startswith('/conversations/'):return {'activeTaskId':'task','lastSeq':0,'summaryVersion':0}
        return await original(method,path,token,**kwargs)
    backend.request=request
    class Model:
        count=0
        async def create(self,**kwargs):
            self.count+=1
            if self.count>1:raise AssertionError('program already produced the recommendation')
            return N(choices=[N(message=N(content=None,tool_calls=[N(id='tool1',function=N(name='procurement',arguments='{"operation":"recommend","arguments":{}}'))]))])
    model=Model();model.chat=N(completions=model)
    app=FastAPI();app.include_router(router(ProcurementService(backend),lambda:'jwt',
        N(public_readonly=False,max_tool_rounds=3,openai_model='fixture'),model,N(limit=lambda *a,**kw:lambda f:f)))
    with TestClient(app) as client:
        response=client.post(f'/v2/conversations/{uuid4()}/chat',json={'clientRequestId':str(uuid4()),'message':'推荐一套'})
    assert response.status_code==200 and model.count==1 and response.json()['data'][0]['generated']
