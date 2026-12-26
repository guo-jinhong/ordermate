import { fetchJson, HttpError } from '../lib/http'
import type { AddressChoice, ConfirmationResult, Conversation, ConversationCursor, DecisionResult, MessagePage, ProcurementCommand, ProcurementContext, TurnResult } from '../types/procurement'

export class ProcurementError extends Error {
  constructor(message:string,readonly code:string|null,readonly unknown:boolean,readonly status:number){super(message)}
}
async function request<T>(path:string,token:string,method='GET',body?:unknown):Promise<T>{
  try{return await fetchJson<T>('/v2'+path,{accessToken:token,method,...(body===undefined?{}:{body:JSON.stringify(body)}),signal:AbortSignal.timeout(method==='GET'?15000:90000)})}
  catch(error){
    if(error instanceof HttpError){
      const data=error.payload as {errorCode?:string;resultUnknown?:boolean;message?:string}|null
      const unknown=data?.resultUnknown===true||(method!=='GET'&&error.status>=500&&data?.resultUnknown!==false)
      throw new ProcurementError(unknown?'操作结果待核实，请先刷新当前状态，暂时不要重复提交。':data?.message||error.message,data?.errorCode??null,unknown,error.status)
    }
    throw new ProcurementError(method==='GET'?'读取失败，请检查连接后刷新。':'请求回执未收到，请先刷新核实，暂时不要重复提交。',null,method!=='GET',0)
  }
}
export const procurementApi={
  list:(token:string,cursor?:ConversationCursor|null)=>request<{items:Conversation[];nextCursor:ConversationCursor|null}>('/conversations'+(cursor?'?'+new URLSearchParams({beforeUpdatedAt:cursor.updatedAt,beforeId:cursor.id}):''),token),
  create:(token:string,id:string)=>request<Conversation>('/conversations',token,'POST',{clientRequestId:id,title:'新的采购会话'}),
  detail:(id:string,token:string)=>request<ProcurementContext>(`/conversations/${encodeURIComponent(id)}`,token),
  messages:(id:string,token:string,before?:number|null)=>request<MessagePage>(`/conversations/${encodeURIComponent(id)}/messages?limit=30${before?`&beforeSeq=${before}`:''}`,token),
  archive:(id:string,token:string)=>request(`/conversations/${encodeURIComponent(id)}/archive`,token,'POST',{}),
  turn:(id:string,token:string,requestId:string,message:string,commands?:ProcurementCommand[])=>request<TurnResult>(`/conversations/${encodeURIComponent(id)}/chat`,token,'POST',{clientRequestId:requestId,message,...(commands?{commands}:{})}),
  addresses:(token:string)=>request<{items:AddressChoice[]}>('/addresses',token),
  confirmation:(id:string,cid:string,token:string)=>request<ConfirmationResult>(`/confirmations/${encodeURIComponent(id)}?conversationId=${encodeURIComponent(cid)}`,token),
  decide:(cid:string,id:string,approved:boolean,token:string)=>request<DecisionResult>(`/confirmations/${encodeURIComponent(id)}/decision`,token,'POST',{conversationId:cid,approved}),
}
