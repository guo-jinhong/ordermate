from __future__ import annotations
import json
from typing import Any, Literal
from uuid import UUID
from fastapi import APIRouter, Depends, HTTPException, Request
from pydantic import BaseModel, ConfigDict, Field, StrictBool, ValidationError
from app.v2.client import V2Client,V2Error
from app.v2.service import ProcurementService,identifier,safe_context

class CreateConversation(BaseModel):
    model_config=ConfigDict(extra='forbid')
    clientRequestId: UUID
    title: str|None=Field(default=None,max_length=100)
class Command(BaseModel):
    model_config=ConfigDict(extra='forbid')
    operation: Literal['catalog','addresses','create_task','read_task','cancel_task','capabilities','search','publish','select','update_requirements','replace','reset','prepare','recommend','set_requirements']
    arguments: dict[str,Any]=Field(default_factory=dict)
class ModelCommand(BaseModel):
    model_config=ConfigDict(extra='forbid')
    operation: Literal['catalog','addresses','read_task','cancel_task','capabilities','select','reset','prepare','recommend','set_requirements']
    arguments: dict[str,Any]=Field(default_factory=dict)
class Turn(BaseModel):
    model_config=ConfigDict(extra='forbid')
    clientRequestId: UUID
    message: str=Field(min_length=1,max_length=4000)
    commands: list[Command]|None=Field(default=None,max_length=12)
class Decision(BaseModel):
    model_config=ConfigDict(extra='forbid')
    conversationId: UUID
    approved: StrictBool

def router(service:ProcurementService,auth,settings,model,limiter):
    api=APIRouter(prefix='/v2')
    async def token(value=Depends(auth)):
        if not value:raise HTTPException(401,detail='请先登录。')
        return value
    @api.get('/addresses')
    async def address_choices(access=Depends(token)):
        # 仅所属用户的界面读取；不经过模型或上下文缓存。
        rows=await service.java.request('GET','/account-addresses',access)
        items=[]
        for row in rows:
            phone=str(row.get('phone') or '')
            masked=phone[:3]+'****'+phone[-4:] if len(phone)>=7 else '***'
            address=''.join(str(row.get(k) or '') for k in ('province','city','district','address'))
            items.append({'id':row['id'],'label':f"{row.get('name','收件人')} · {masked} · {address}",
                          'isDefault':row.get('isDefault')==1})
        return {'items':items}
    @api.post('/conversations')
    async def create(body:CreateConversation,access=Depends(token)):
        return await service.java.request('POST','/conversations',access,body=body.model_dump(mode='json'))
    @api.get('/conversations')
    async def conversations(limit:int=30,beforeUpdatedAt:str|None=None,beforeId:UUID|None=None,access=Depends(token)):
        if not 1<=limit<=100:raise HTTPException(422,detail='limit 超出范围')
        return await service.java.request('GET','/conversations',access,params={k:v for k,v in {'limit':limit,'beforeUpdatedAt':beforeUpdatedAt,'beforeId':str(beforeId) if beforeId else None}.items() if v is not None})
    @api.get('/conversations/{conversation_id}')
    async def detail(conversation_id:UUID,access=Depends(token)):
        return await service.context(str(conversation_id),access)
    @api.get('/conversations/{conversation_id}/messages')
    async def messages(conversation_id:UUID,beforeSeq:int|None=None,limit:int=30,access=Depends(token)):
        if not 1<=limit<=100 or beforeSeq is not None and beforeSeq<1:raise HTTPException(422,detail='分页参数无效')
        return await service.java.request('GET',f'/conversations/{conversation_id}/messages',access,params={k:v for k,v in {'limit':limit,'beforeSeq':beforeSeq}.items() if v is not None})
    @api.post('/conversations/{conversation_id}/archive')
    async def archive(conversation_id:UUID,access=Depends(token)):
        if settings.public_readonly:raise HTTPException(403,detail='当前演示为只读模式')
        return await service.java.request('POST',f'/conversations/{conversation_id}/archive',access,body={})
    @api.post('/conversations/{conversation_id}/clear')
    async def clear(conversation_id:UUID,body:CreateConversation,access=Depends(token)):
        if settings.public_readonly:raise HTTPException(403,detail='当前演示为只读模式')
        if str(conversation_id)==str(body.clientRequestId):raise HTTPException(422,detail='新会话必须使用新的标识')
        old=await service.java.request('GET',f'/conversations/{conversation_id}',access)
        if old['status']!='ARCHIVED':await service.java.request('POST',f'/conversations/{conversation_id}/archive',access,body={})
        fresh=await service.java.request('POST','/conversations',access,body=body.model_dump(mode='json'))
        return {'archivedConversationId':str(conversation_id),'conversation':fresh}
    @api.get('/confirmations/{confirmation_id}')
    async def confirmation(confirmation_id:UUID,conversationId:UUID,access=Depends(token)):
        # 只给所属交互恢复 token；不得用此响应构造模型上下文。
        return await service.java.request('GET',f'/confirmations/{confirmation_id}',access,params={'conversationId':str(conversationId)})
    @api.post('/confirmations/{confirmation_id}/decision')
    async def decide(confirmation_id:UUID,body:Decision,access=Depends(token)):
        if settings.public_readonly:raise HTTPException(403,detail='当前演示为只读模式')
        return await service.decision(str(body.conversationId),str(confirmation_id),body.approved,access)
    @api.post('/conversations/{conversation_id}/chat')
    @limiter.limit('20/minute')
    async def chat(request:Request,conversation_id:UUID,body:Turn,access=Depends(token)):
        if len(body.model_dump_json().encode())>256*1024:raise HTTPException(413,detail='请求过大')
        if settings.public_readonly:raise HTTPException(403,detail='当前演示为只读模式')
        async def action(run,context):
            results=[];interaction=None
            async def execute(command,index):
                nonlocal interaction
                raw=await service.execute(str(conversation_id),access,str(body.clientRequestId),index,
                    command.operation,command.arguments,run)
                if command.operation=='prepare':interaction=raw['state']['confirmation']
                results.append(safe_context(raw))
                return safe_context(raw)
            if body.commands is not None:
                for index,command in enumerate(body.commands):await execute(command,index)
                answer='已处理，请查看最新任务和确认状态。'
            else:
                if model is None:raise V2Error('MODEL_NOT_CONFIGURED',503)
                from app.v2.dialogue import PROCUREMENT_PROMPT
                prompt=PROCUREMENT_PROMPT
                messages=[{'role':'system','content':prompt}, {'role':'system','content':json.dumps(safe_context(context),ensure_ascii=False)}, {'role':'user','content':safe_context(body.message)}]
                tool={'type':'function','function':{'name':'procurement','description':'调用采购工具；每次调用后查看真实结果，再决定下一步。',
                    'parameters':ModelCommand.model_json_schema()}}
                answer='本轮处理达到上限，请查看任务后继续。'
                for index in range(settings.max_tool_rounds):
                    response=await model.chat.completions.create(model=settings.openai_model,messages=messages,tools=[tool],parallel_tool_calls=False,timeout=20)
                    message=response.choices[0].message
                    calls=message.tool_calls or []
                    if not calls:answer=message.content or '请补充采购条件。';break
                    serialized=[{'id':c.id,'type':'function','function':{'name':c.function.name,'arguments':c.function.arguments}} for c in calls]
                    if len(calls)!=1 or calls[0].function.name!='procurement':
                        # 某些兼容模型会忽略 parallel_tool_calls=false；不执行其中任何一个。
                        messages.append({'role':'assistant','content':message.content,'tool_calls':serialized})
                        for call in calls:
                            messages.append({'role':'tool','tool_call_id':call.id,'content':json.dumps({'errorCode':'INVALID_MODEL_TOOLS',
                                'message':'本批工具未执行。每轮仅调用一个 procurement；信息不足时直接询问用户。'},ensure_ascii=False)})
                        continue
                    try:
                        command=ModelCommand.model_validate_json(calls[0].function.arguments)
                    except ValidationError:
                        messages.append({'role':'assistant','content':message.content,'tool_calls':serialized})
                        messages.append({'role':'tool','tool_call_id':calls[0].id,'content':'{"errorCode":"INVALID_ARGUMENT","message":"工具参数无效，本次未执行，请按工具结构修正或澄清。"}'})
                        continue
                    try:
                        value=await execute(command,index)
                    except V2Error as exc:
                        if exc.unknown or exc.status>=500:raise
                        value={'errorCode':exc.code,'needsInput':True,'message':'请读取当前任务或澄清条件，不要重复提交写操作。'}
                    messages.append({'role':'assistant','content':message.content,'tool_calls':[{'id':calls[0].id,'type':'function','function':{'name':'procurement','arguments':calls[0].function.arguments}}]})
                    messages.append({'role':'tool','tool_call_id':calls[0].id,'content':json.dumps(value,ensure_ascii=False)})
                    if command.operation=='recommend' and value.get('answer'):
                        # 组合工具已给出基于Java事实的完整解释，直接交回用户选择，避免额外模型调用耗尽预算。
                        answer=value['answer'];break
            if interaction:answer='已准备采购清单，请核对后确认，当前尚未下单。'
            elif results:
                explained=next((r['answer'] for r in reversed(results) if isinstance(r,dict) and r.get('answer')),None)
                if explained:answer=explained
                elif body.commands is not None:answer='已处理采购请求，请查看最新任务状态。'
            cards=[]
            for value in reversed(results):
                latest=value.get('state',value) if isinstance(value,dict) else {}
                if not isinstance(latest,dict):continue
                group=latest.get('group')
                if group:
                    for option in group.get('options',[]):
                        cards.append({'type':'selection_plan','taskId':latest['taskId'],'planId':option['planId'],
                            'title':'采购备选方案','totalAmount':option['totalAmount']})
                    break
            if interaction:cards.append({'type':'confirmation','taskId':interaction['taskId'],'planId':interaction['planId'],
                'confirmationId':interaction['id'],'description':'请核对采购清单后确认','status':interaction['status']})
            # 以明确成功的真实工具结果生成展示卡片；不存原始工具参数。
            return {'answer':answer,'data':results,'confirmation':interaction,
                    'cardPayload':{'schemaVersion':1,'cards':cards,'toolCalls':[]}}
        return await service.turn(str(conversation_id),str(body.clientRequestId),body.message,access,action)
    return api
