import { computed, ref, watch } from 'vue'
import { defineStore } from 'pinia'
import { procurementApi, ProcurementError } from '../api/procurement'
import type { AddressChoice, ConfirmationResult, Conversation, ConversationCursor, PlanOption, ProcurementCommand, ProcurementContext, ProcurementMessage } from '../types/procurement'
import { useSessionStore } from './session'

export const useProcurementStore=defineStore('procurement',()=>{
  const session=useSessionStore()
  const conversations=ref<Conversation[]>([]),nextCursor=ref<ConversationCursor|null>(null)
  const activeId=ref<string|null>(null),context=ref<ProcurementContext|null>(null)
  const messages=ref<ProcurementMessage[]>([]),nextBeforeSeq=ref<number|null>(null)
  const confirmation=ref<ConfirmationResult|null>(null),addresses=ref<AddressChoice[]>([])
  const error=ref(''),notice=ref(''),unknown=ref(false),loading=ref(false),listing=ref(false),historyLoading=ref(false)
  const locks=ref<Record<string,{id:string;target:string;text:string}>>({})
  const uncertainRun=ref<string|null>(null),uncertainDecision=ref<string|null>(null)
  const creating=ref(false)
  let epoch=0,readVersion=0,listVersion=0
  const task=computed(()=>context.value?.task??null)
  const busy=computed(()=>activeId.value?locks.value[activeId.value]?.target??null:null)
  const pendingText=computed(()=>activeId.value?locks.value[activeId.value]?.text??'':'')
  const writable=computed(()=>session.isAuthenticated&&context.value?.conversation.status==='ACTIVE'&&!creating.value&&!loading.value&&!busy.value&&!unknown.value&&(!messages.value.some(m=>m.generationState==='PENDING')||context.value.conversation.runLeaseExpired===true))
  const confirmationCurrent=computed(()=>{
    const c=confirmation.value?.confirmation,t=task.value,s=t?.selection
    return !!c&&!!t&&!!s&&s.activeConfirmation?.id===c.id&&s.optionId===c.optionId&&s.planId===c.planId&&
      s.optionRevision===c.optionRevision&&t.requirementsVersion===c.requirementsVersion&&t.selectionVersion===c.selectionVersion
  })
  const isCurrent=(id:string,token:string,version:number)=>activeId.value===id&&session.accessToken===token&&epoch===version
  const rememberKey=()=>`ordermate:procurement:${session.username??''}`
  function reset(){epoch++;readVersion++;listVersion++;activeId.value=null;context.value=null;messages.value=[];conversations.value=[];
    nextCursor.value=null;nextBeforeSeq.value=null;confirmation.value=null;addresses.value=[];locks.value={};error.value='';notice.value='';unknown.value=false;uncertainRun.value=null;uncertainDecision.value=null;loading.value=false;listing.value=false;creating.value=false;historyLoading.value=false}
  watch(()=>session.accessToken,reset,{flush:'sync'})
  function fail(cause:unknown){error.value=cause instanceof Error?cause.message:'本次操作未完成。';if(cause instanceof ProcurementError&&cause.unknown)unknown.value=true}
  async function list(more=false){
    const token=session.accessToken;if(!token||listing.value)return
    const version=++listVersion;listing.value=true
    try{const page=await procurementApi.list(token,more?nextCursor.value:null);if(token!==session.accessToken||version!==listVersion)return
      const rows=more?[...conversations.value,...page.items]:page.items
      conversations.value=[...new Map(rows.map(c=>[c.id,c])).values()];nextCursor.value=page.nextCursor
    }catch(cause){if(token===session.accessToken&&version===listVersion)fail(cause)}
    finally{if(version===listVersion)listing.value=false}
  }
  async function refresh(){
    const id=activeId.value,token=session.accessToken,version=epoch,reading=++readVersion
    if(!id||!token)return
    loading.value=true
    try{
      const [value,page]=await Promise.all([procurementApi.detail(id,token),procurementApi.messages(id,token)])
      if(!isCurrent(id,token,version)||reading!==readVersion)return
      context.value=value
      const previousLast=messages.value.at(-1)?.seq??0
      const gap=messages.value.length>0&&(page.items[0]?.seq??0)>previousLast+1
      const existing=gap?[]:messages.value.filter(m=>!page.items.some(n=>n.id===m.id))
      messages.value=[...existing,...page.items].sort((a,b)=>a.seq-b.seq)
      if(existing.length===0)nextBeforeSeq.value=page.nextBeforeSeq
      error.value=''
      if(uncertainRun.value&&page.items.some(m=>m.requestId===uncertainRun.value&&m.role==='ASSISTANT'&&(m.generationState!=='PENDING'||value.conversation.runLeaseExpired===true))){
        uncertainRun.value=null;unknown.value=false
      }
      // 最新任务/选择恢复后再核实原交互，旧历史确认不能自动变成新的购买授权。
      const current=value.task?.selection?.activeConfirmation?.id
      if(current)await readConfirmation(current)
      else if(value.task?.task.status==='COMPLETED'){
        const card=[...messages.value].reverse().flatMap(m=>m.cardPayload?.cards??[]).find(c=>c.type==='confirmation'&&c.taskId===value.task?.taskId&&c.confirmationId)
        if(card?.confirmationId)await readConfirmation(card.confirmationId)
      }
      else if(confirmation.value&&confirmation.value.confirmation.status==='PENDING')await readConfirmation(confirmation.value.confirmation.id)
    }catch(cause){if(isCurrent(id,token,version)&&reading===readVersion)fail(cause)}
    finally{if(isCurrent(id,token,version)&&reading===readVersion)loading.value=false}
  }
  async function open(id:string){epoch++;readVersion++;activeId.value=id;context.value=null;messages.value=[];nextBeforeSeq.value=null;confirmation.value=null;
    addresses.value=[];error.value='';notice.value='';unknown.value=false;uncertainRun.value=null;uncertainDecision.value=null;historyLoading.value=false
    try{sessionStorage.setItem(rememberKey(),id)}catch{/* 历史仍可从服务器读取。 */}
    await refresh()
  }
  async function initialize(){await list();if(!session.isAuthenticated||activeId.value)return
    let saved:string|null=null;try{saved=sessionStorage.getItem(rememberKey())}catch{/* 可选记住当前会话。 */}
    const id=saved??conversations.value[0]?.id;if(id)await open(id)
  }
  async function create(){const token=session.accessToken;if(!token||listing.value||creating.value)return;creating.value=true;listing.value=true;error.value=''
    const id=crypto.randomUUID()
    try{await procurementApi.create(token,id);if(token!==session.accessToken)return;await open(id);listing.value=false;await list()}
    catch(cause){if(token===session.accessToken){fail(cause);listing.value=false;await list()}}
    finally{if(token===session.accessToken){listing.value=false;creating.value=false}}
  }
  async function older(){const id=activeId.value,token=session.accessToken,version=epoch,before=nextBeforeSeq.value
    if(!id||!token||!before||historyLoading.value)return;historyLoading.value=true
    try{const page=await procurementApi.messages(id,token,before);if(!isCurrent(id,token,version))return
      messages.value=[...new Map([...page.items,...messages.value].map(m=>[m.id,m])).values()].sort((a,b)=>a.seq-b.seq);nextBeforeSeq.value=page.nextBeforeSeq
    }catch(cause){if(isCurrent(id,token,version))fail(cause)}finally{if(isCurrent(id,token,version))historyLoading.value=false}
  }
  async function readConfirmation(fid:string){const id=activeId.value,token=session.accessToken,version=epoch;if(!id||!token)return
    try{const result=await procurementApi.confirmation(fid,id,token);if(isCurrent(id,token,version)){
      confirmation.value=result
      if(uncertainDecision.value===fid&&(result.confirmation.status!=='PENDING'||result.expired)){uncertainDecision.value=null;unknown.value=false}
    }}
    catch(cause){if(isCurrent(id,token,version))fail(cause)}
  }
  async function loadAddresses(){const token=session.accessToken,version=epoch;if(!token)return
    try{const result=await procurementApi.addresses(token);if(version===epoch&&token===session.accessToken)addresses.value=result.items}
    catch(cause){if(version===epoch&&token===session.accessToken)fail(cause)}
  }
  async function send(text:string,commands?:ProcurementCommand[],target='chat'){
    const id=activeId.value,token=session.accessToken,version=epoch
    if(!id||!token||!writable.value)return
    const requestId=crypto.randomUUID();locks.value[id]={id:requestId,target,text};error.value='';notice.value=''
    try{const result=await procurementApi.turn(id,token,requestId,text,commands);if(!isCurrent(id,token,version))return
      notice.value=result.answer??result.message?.text??'已处理，请核对当前状态。'
      if(result.confirmation)await readConfirmation(result.confirmation.id)
      await refresh();void list()
    }catch(cause){if(isCurrent(id,token,version)){fail(cause);if(unknown.value){uncertainRun.value=requestId;await refresh();notice.value='已尝试读取最新状态。请核对结果后再继续，未重复提交操作。'}}}
    finally{if(locks.value[id]?.id===requestId)delete locks.value[id]}
  }
  function optionArguments(option:PlanOption){return {optionId:option.id,expectedRequirementsVersion:task.value?.requirementsVersion,
    expectedSelectionVersion:task.value?.selectionVersion,expectedOptionRevision:option.revision,basePlanId:option.planId}}
  async function replace(option:PlanOption,target?:{requirementId:string;productId:number}){
    const {expectedSelectionVersion:_,...args}=optionArguments(option)
    await send(target?'替换这个商品，其他商品和数量保持不变。':'换一套不同的组合，保持原推荐方向。',
      [{operation:'recommend',arguments:{...args,kind:target?'ITEM':'WHOLE',...(target?{target}:{}),replaceAllProducts:false}}],option.id)
  }
  async function select(option:PlanOption){await send('选择这套采购方案。',[{operation:'select',arguments:optionArguments(option)}],option.id)}
  async function prepare(addressId:number){const selected=task.value?.selection;if(!selected)return
    await send('请按选中方案和这个地址准备确认清单，当前先不下单。',[{operation:'prepare',arguments:{addressId,paymentMethod:'DEMO',
      expectedRequirementsVersion:task.value?.requirementsVersion,expectedSelectionVersion:task.value?.selectionVersion,
      expectedOptionRevision:selected.optionRevision,planId:selected.planId}}],'prepare')}
  async function resetExclusions(option:PlanOption){await send('重新考虑这套方案以前换掉的商品。',[{operation:'reset',arguments:optionArguments(option)}],option.id)}
  async function decide(approved:boolean){const id=activeId.value,token=session.accessToken,version=epoch,result=confirmation.value
    if(!id||!token||!result||!writable.value||!confirmationCurrent.value||result.expired||Date.parse(result.confirmation.expiresAt)<=Date.now()||result.confirmation.status!=='PENDING')return
    const requestId=crypto.randomUUID();locks.value[id]={id:requestId,target:'decision',text:approved?'正在提交确认…':'正在放弃本次确认…'};error.value=''
    try{const response=await procurementApi.decide(id,result.confirmation.id,approved,token);if(!isCurrent(id,token,version))return
      notice.value=response.message;await readConfirmation(result.confirmation.id);await refresh()
    }catch(cause){if(isCurrent(id,token,version)){fail(cause);if(unknown.value)uncertainDecision.value=result.confirmation.id;await readConfirmation(result.confirmation.id);await refresh()}}
    finally{if(locks.value[id]?.id===requestId)delete locks.value[id]}
  }
  async function archive(){const id=activeId.value,token=session.accessToken,version=epoch;if(!id||!token||!writable.value)return
    const rid=crypto.randomUUID();locks.value[id]={id:rid,target:'archive',text:'正在归档…'}
    try{await procurementApi.archive(id,token);if(isCurrent(id,token,version)){await refresh();await list()}}
    catch(cause){if(isCurrent(id,token,version))fail(cause)}finally{if(locks.value[id]?.id===rid)delete locks.value[id]}
  }
  return {conversations,nextCursor,activeId,context,messages,nextBeforeSeq,task,confirmation,confirmationCurrent,addresses,error,notice,unknown,loading,listing,historyLoading,busy,pendingText,writable,
    initialize,list,open,create,refresh,older,readConfirmation,loadAddresses,send,replace,select,prepare,resetExclusions,decide,archive,reset}
})
