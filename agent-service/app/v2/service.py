from __future__ import annotations
import asyncio
import hashlib
import json
import logging
import re
from uuid import UUID, uuid5
from typing import Any
from app.v2.client import Run, V2Error, business_write_started
logger=logging.getLogger(__name__)
_PRIVATE={'token','confirmationToken','access_token','authorization','runOwner','owner','serviceToken',
          'addressSnapshot','addressHash','shippingSummary','address','phone','remark','arguments',
          'accessToken','confirmation_token','run_owner','service_token','X-Agent-Service-Token'}
def safe_context(value):
    if isinstance(value,dict):return {k:safe_context(v) for k,v in value.items() if k not in _PRIVATE}
    if isinstance(value,list):return [safe_context(v) for v in value]
    if isinstance(value,str):
        value=re.sub(r'om2_[A-Za-z0-9_-]{20,}', '[confirmation]',value)
        return re.sub(r'\beyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+','[credential]',value)
    return value

def identifier(value):
    try:return str(UUID(str(value)))
    except (ValueError,TypeError,AttributeError):raise V2Error('INVALID_ARGUMENT',400)

class ContextCache:
    """仅缓存已脱敏的闭合消息；每次先取得 Java 权威版本，不缓存确认 token。"""
    def __init__(self,redis=None,ttl=300):self.redis,self.ttl=redis,ttl
    def key(self,token,conversation,version):
        identity=hashlib.sha256(token.encode()).hexdigest()
        return f'om:v2:context:{identity}:{conversation}:{version}'
    async def get(self,key):
        if self.redis is None:return None
        try:
            value=await self.redis.get(key)
            parsed=json.loads(value) if value else None
            return parsed if isinstance(parsed,list) and all(isinstance(m,dict) for m in parsed) else None
        except Exception:return None
    async def put(self,key,value):
        if self.redis is not None:
            try:await self.redis.set(key,json.dumps(safe_context(value),ensure_ascii=False),ex=self.ttl)
            except Exception:logger.info('v2 context cache unavailable; Java remains authoritative')

class ProcurementService:
    def __init__(self,java,redis=None,timeout=60):self.java,self.cache,self.timeout=java,ContextCache(redis),timeout
    async def context(self,conversation,token):
        detail=await self.java.request('GET',f'/conversations/{conversation}',token)
        version=f"{detail.get('lastSeq',0)}:{detail.get('summaryVersion',0)}:{detail.get('updatedAt','')}"
        key=self.cache.key(token,conversation,version)
        messages=await self.cache.get(key)
        if messages is None:
            page=await self.java.request('GET',f'/conversations/{conversation}/messages',token,params={'limit':30})
            messages=[safe_context(m) for m in page['items'] if m.get('generationState')!='PENDING']
            await self.cache.put(key,messages)
        first=min((m.get('seq',0) for m in messages),default=0)
        result={'conversation':safe_context(detail),'messages':messages,
                'historyTruncated':first>detail.get('summaryThroughSeq',0)+1}
        if detail.get('activeTaskId'):
            result['task']=safe_context(await self.java.request('GET',f"/tasks/{detail['activeTaskId']}/options",token))
            if result['task'].get('task',{}).get('status')=='COMPLETED':
                # OptionsView 不带订单摘要；从所属任务详情只读恢复，不依赖确认卡仍在最近一页。
                completed=await self.java.request('GET',f"/tasks/{detail['activeTaskId']}",token)
                result['task']['task']['orderSummary']=safe_context(completed['task'].get('orderSummary'))
        return result
    async def turn(self,conversation,request_id,text,token,action):
        marker=business_write_started.set(False)
        try:return await self._turn(conversation,request_id,text,token,action)
        finally:business_write_started.reset(marker)
    async def _turn(self,conversation,request_id,text,token,action):
        start=await self.java.request('POST',f'/conversations/{conversation}/runs',token,
                                      body={'clientRequestId':request_id,'text':text})
        if not start.get('created'):
            before=None;seen=set();message=None
            try:
                async with asyncio.timeout(self.timeout):
                    for _ in range(100):
                        params={'limit':100}
                        if before is not None:params['beforeSeq']=before
                        page=await self.java.request('GET',f'/conversations/{conversation}/messages',token,params=params)
                        message=next((m for m in page['items'] if m['id']==start['runId']),None)
                        if message is not None:break
                        before=page.get('nextBeforeSeq')
                        if before is None or before in seen:break
                        seen.add(before)
            except TimeoutError:raise V2Error('RUN_RESULT_UNAVAILABLE',503,retryable=True)
            if message is None:raise V2Error('RUN_RESULT_UNAVAILABLE',503,retryable=True)
            return {'replayed':True,'runId':start['runId'],'generationState':start.get('generationState'),'message':message}
        run=Run(start['runId'],start['runOwner'])
        answer='本次处理未完成，请重新读取当前任务。';cards={'schemaVersion':1,'cards':[],'toolCalls':[]}
        state='FAILED';result={};failure=None
        try:
            async with asyncio.timeout(self.timeout):
                context=await self.context(conversation,token)
                context['messages']=[m for m in context['messages'] if m.get('id') not in start.get('messageIds',[])]
                result=await action(run,context)
                answer=result.get('answer','处理完成，请查看最新任务。')[:12000]
                cards=result.get('cardPayload',cards)
                summary=result.get('summary')
                if summary is None:
                    previous=context['conversation']
                    closed=[m for m in context['messages'] if m.get('id') not in start.get('messageIds',[]) and
                            m.get('seq',0)>previous.get('summaryThroughSeq',0)]
                    if len(closed)>=20 and not context.get("historyTruncated"):
                        # 摘录真实闭合消息，不从关键词猜测业务已经执行。
                        through=max(m['seq'] for m in closed)
                        excerpt='\n'.join(f"{m.get('role')}: {m.get('text','')}" for m in closed)
                        summary={'expectedSummaryVersion':previous.get('summaryVersion',0),
                            'throughSeq':through,'summary':safe_context((previous.get('summary') or '')+'\n'+excerpt)[-12000:]}

                if summary:
                    try:await self.java.request('PUT',f'/conversations/{conversation}/summary',token,body=summary,run=run)
                    except V2Error:logger.info('v2 summary result unavailable; finish still required')
                state='COMPLETED'
        except BaseException as exc:
            state='INTERRUPTED' if isinstance(exc,asyncio.CancelledError) else 'FAILED'
            failure=exc
        # 独立的短暂收尾预算；断流不能导致放任 run 长期占用。
        try:
            finish=asyncio.create_task(self.java.request('POST',f'/conversations/{conversation}/runs/{run.id}/finish',token,
                body={'generationState':state,'text':answer,'cardPayload':cards},run=run))
            await asyncio.shield(asyncio.wait_for(finish,timeout=10))
        except Exception:
            if failure is None:raise V2Error('RUN_FINISH_UNKNOWN',503,unknown=True)
        if failure is not None:
            if isinstance(failure,(V2Error,asyncio.CancelledError)):raise failure
            code='EXECUTION_TIMEOUT' if isinstance(failure,TimeoutError) else 'AGENT_EXECUTION_FAILED'
            raise V2Error(code,504 if isinstance(failure,TimeoutError) else 503,
                          unknown=business_write_started.get()) from failure
        return {'replayed':False,'runId':run.id,'answer':answer,**{k:v for k,v in result.items() if k not in {'summary','answer','cardPayload'}}}

    async def execute(self,conversation,token,request_id,index,operation,args,run):
        detail=await self.java.request('GET',f'/conversations/{conversation}',token)
        rid=str(uuid5(UUID(request_id),str(index)+':'+operation))
        if operation=='set_requirements':
            from app.v2.requirements import normalize_requirements
            self.fields(args,{'budget','items','compatibilityRules','ranking','expectedRequirementsVersion'})
            catalog=await self.java.request('GET','/catalog/categories',token)
            task=detail.get('activeTaskId')
            previous=await self.java.request('GET',f'/tasks/{task}/options',token) if task else None
            if previous and args.get('expectedRequirementsVersion',previous['requirementsVersion'])!=previous['requirementsVersion']:
                raise V2Error('REQUIREMENTS_VERSION_CONFLICT',409)
            extracted={k:v for k,v in args.items() if k!='expectedRequirementsVersion'}
            normalized=normalize_requirements(extracted,catalog,rid,previous['task'] if previous else None)
            if normalized['clarifications']:
                return {'needsInput':True,'answer':'请补充或确认：'+'；'.join(normalized['clarifications']),
                        'clarifications':normalized['clarifications']}
            body={'clientRequestId':rid,**normalized['body']}
            if previous:
                body['expectedRequirementsVersion']=previous['requirementsVersion']
                return await self.java.request('PATCH',f'/tasks/{task}/requirements',token,body=body,run=run)
            body['recommendationMode']='MULTI'
            return await self.java.request('POST',f'/conversations/{conversation}/tasks',token,body=body,run=run)
        if operation=='recommend':
            from app.v2.recommendation import RecommendationEngine
            self.fields(args,{'optionId','kind','target','replaceAllProducts','expectedRequirementsVersion','expectedOptionRevision','basePlanId'})
            task=detail.get('activeTaskId')
            if not task:raise V2Error('TASK_NOT_FOUND',409)
            return await RecommendationEngine(self.java).recommend(task,token,rid,run,args)
        if operation in {'catalog','addresses'}:
            self.fields(args,set())
            if operation=='catalog':return await self.java.request('GET','/catalog/categories',token)
            addresses=await self.java.request('GET','/account-addresses',token)
            return {'addresses':[{'id':a['id'],'isDefault':a.get('isDefault',0)} for a in addresses]}
        if operation=='capabilities' and not detail.get('activeTaskId'):
            self.fields(args,set())
            return await self.java.request('GET','/recommendation-capabilities',token)
        if operation=='create_task':
            self.fields(args,{'budget','requirements'})
            return await self.java.request('POST',f'/conversations/{conversation}/tasks',token,
                body={'clientRequestId':rid,'recommendationMode':'MULTI',**args},run=run)
        task=detail.get('activeTaskId')
        if not task:raise V2Error('TASK_NOT_FOUND',409)
        view=await self.java.request('GET',f'/tasks/{task}/options',token)
        args=dict(args)
        for key,actual,code in [('expectedRequirementsVersion',view.get('requirementsVersion'),'REQUIREMENTS_VERSION_CONFLICT'),
                                ('expectedSelectionVersion',view.get('selectionVersion'),'SELECTION_VERSION_CONFLICT')]:
            if key in args:
                expected=args.pop(key)
                if type(expected) is not int:raise V2Error('INVALID_ARGUMENT',400)
                if expected!=actual:raise V2Error(code,409)
        if operation in {'select','replace','reset','prepare'}:
            selected=view.get('selection') if operation=='prepare' else None
            option=selected or next((o for o in (view.get('group') or {}).get('options',[]) if o['id']==args.get('optionId')),None)
            for key in ('expectedOptionRevision','basePlanId','planId'):
                if key not in args:continue
                expected=args.pop(key)
                actual=(option or {}).get('optionRevision',(option or {}).get('revision')) if key=='expectedOptionRevision' else (option or {}).get('planId')
                if key=='expectedOptionRevision' and type(expected) is not int:raise V2Error('INVALID_ARGUMENT',400)
                if key!='expectedOptionRevision':expected=identifier(expected)
                if expected!=actual:raise V2Error('OPTION_VERSION_CONFLICT',409)
        if operation=='read_task':
            self.fields(args,set())
            return view
        if operation=='cancel_task':
            self.fields(args,set())
            return await self.java.request('POST',f'/tasks/{task}/cancel',token,
                body={'expectedTaskVersion':view['taskVersion']},run=run)
        if operation=='capabilities':return await self.java.request('GET','/recommendation-capabilities',token,params={'taskId':task})
        if operation=='search':
            self.fields(args,{'strategy','requirementId','optionId','expectedOptionRevision','basePlanId','kind','target','replaceAllProducts','after','limit'})
            return await self.java.request('POST',f'/tasks/{task}/candidate-search',token,body={'requirementsVersion':view['requirementsVersion'],**args},read_only=True)
        body={'clientRequestId':rid,'expectedRequirementsVersion':view['requirementsVersion']}
        if operation=='publish':
            self.fields(args,{'options'});path=f'/tasks/{task}/option-groups';body.update(args)
        elif operation=='update_requirements':
            self.fields(args,{'budget','requirements'});path=f'/tasks/{task}/requirements';body.update(args)
        elif operation in {'select','replace','reset'}:
            allowed={'optionId'}|({'kind','target','replaceAllProducts','strategy','items','evidenceContext'} if operation=='replace' else set())
            self.fields(args,allowed)
            option=next((o for o in (view.get('group') or {}).get('options',[]) if o['id']==args.get('optionId')),None)
            if option is None:raise V2Error('OPTION_NOT_FOUND',404)
            oid=identifier(option['id']);body['expectedOptionRevision']=option['revision']
            if operation=='select':body.update(expectedSelectionVersion=view['selectionVersion'],planId=option['planId'])
            if operation=='replace':body.update(basePlanId=option['planId'],**{k:v for k,v in args.items() if k!='optionId'})
            suffix={'select':'select','replace':'replacements','reset':'reset-exclusions'}[operation]
            path=f'/tasks/{task}/options/{oid}/{suffix}'
        elif operation=='prepare':
            self.fields(args,{'addressId','paymentMethod','remark'})
            selected=view.get('selection')
            if not selected:raise V2Error('OPTION_NOT_SELECTED',409)
            body.update(expectedSelectionVersion=view['selectionVersion'],planId=selected['planId'],**args)
            path=f'/tasks/{task}/selected-confirmations'
        else:raise V2Error('OPERATION_NOT_SUPPORTED',400)
        return await self.java.request('PATCH' if operation=='update_requirements' else 'POST',path,token,body=body,run=run)
    @staticmethod
    def fields(args,allowed):
        if not isinstance(args,dict) or set(args)-allowed:raise V2Error('INVALID_ARGUMENT',400)
    async def decision(self,conversation,confirmation_id,approved,token):
        # token 仅由所属 Java 确认读取，调用方只提供历史 ID 和决定。
        result=await self.java.request('GET',f'/confirmations/{identifier(confirmation_id)}',token,params={'conversationId':conversation})
        # 使用 Java 已有的所属历史 ID 决定入口，避免把 token 放入 HTTP URL 日志。
        return await self.java.request('POST',f"/confirmations/id/{identifier(confirmation_id)}/decision",token,
            body={'conversationId':conversation,'approved':approved})
