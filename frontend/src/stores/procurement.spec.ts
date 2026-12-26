import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { nextTick } from 'vue'
import { procurementApi, ProcurementError } from '../api/procurement'
import { useProcurementStore } from './procurement'
import { useSessionStore } from './session'

vi.mock('../api/procurement',async original=>({...(await original<typeof import('../api/procurement')>()),
  procurementApi:{list:vi.fn(),create:vi.fn(),detail:vi.fn(),messages:vi.fn(),turn:vi.fn(),archive:vi.fn(),confirmation:vi.fn(),decide:vi.fn(),addresses:vi.fn()}}))

function detail(id:string,version=1){return {conversation:{id,status:'ACTIVE',title:id,lastSeq:0},messages:[],task:{taskId:'task-'+id,conversationId:id,
  taskVersion:version,requirementsVersion:1,selectionVersion:0,group:null,selection:null,task:{status:'READY_TO_PLAN',budget:'100.00',requirements:{items:[],ranking:'PRICE_ASC'}}}}}

describe('采购会话状态隔离',()=>{
  beforeEach(()=>{setActivePinia(createPinia());vi.resetAllMocks();sessionStorage.clear();
    const session=useSessionStore();session.$patch({accessToken:'jwt',username:'alice',authStatus:'authenticated'})
    vi.mocked(procurementApi.messages).mockResolvedValue({items:[],nextBeforeSeq:null})
    vi.mocked(procurementApi.list).mockResolvedValue({items:[],nextCursor:null})
  })
  it('切换会话后迟到的读取不能覆盖新会话',async()=>{
    let resolveA!:(v:unknown)=>void
    vi.mocked(procurementApi.detail).mockImplementation(async id=>id==='a'?await new Promise<unknown>(r=>{resolveA=r}) as never:detail(id) as never)
    const store=useProcurementStore();const first=store.open('a');await store.open('b');resolveA(detail('a'));await first
    expect(store.activeId).toBe('b');expect(store.context?.conversation.id).toBe('b')
  })
  it('退出登录立即清空采购数据，迟到结果不能回填',async()=>{
    let resolve!:(v:unknown)=>void
    vi.mocked(procurementApi.detail).mockImplementation(async()=>await new Promise<unknown>(r=>{resolve=r}) as never)
    const store=useProcurementStore();const opening=store.open('a')
    useSessionStore().clear();await nextTick();resolve(detail('a'));await opening
    expect(store.context).toBeNull();expect(store.activeId).toBeNull()
  })
  it('同会话按钮重复点击只提交一次，切换后旧写回执不覆盖当前视图',async()=>{
    vi.mocked(procurementApi.detail).mockImplementation(async id=>detail(id) as never)
    let resolve!:(v:unknown)=>void
    vi.mocked(procurementApi.turn).mockImplementation(async()=>await new Promise<unknown>(r=>{resolve=r}) as never)
    const store=useProcurementStore();await store.open('a')
    const sending=store.send('生成方案',[{operation:'recommend',arguments:{}}],'option-a')
    await store.send('生成方案',[{operation:'recommend',arguments:{}}],'option-a')
    expect(procurementApi.turn).toHaveBeenCalledTimes(1)
    await store.open('b');resolve({answer:'旧回复',data:[]});await sending
    expect(store.activeId).toBe('b');expect(store.context?.conversation.id).toBe('b')
    expect(store.messages.some(m=>m.text==='旧回复')).toBe(false)
  })
  it('新建后更新会话列表，不归档原会话',async()=>{
    vi.mocked(procurementApi.detail).mockImplementation(async id=>detail(id) as never)
    vi.mocked(procurementApi.create).mockResolvedValue({id:'new',status:'ACTIVE',title:'new'})
    const store=useProcurementStore();await store.create()
    expect(procurementApi.list).toHaveBeenCalledTimes(1);expect(procurementApi.archive).not.toHaveBeenCalled()
  })
  it('未知写入在原请求仍PENDING时阻止再次提交',async()=>{
    vi.mocked(procurementApi.detail).mockImplementation(async id=>detail(id) as never)
    const store=useProcurementStore();await store.open('a')
    vi.mocked(procurementApi.messages).mockResolvedValue({items:[{id:'pending',seq:2,role:'ASSISTANT',text:'',generationState:'PENDING'}],nextBeforeSeq:null})
    vi.mocked(procurementApi.turn).mockRejectedValue(new ProcurementError('待核实','WRITE_RESULT_UNKNOWN',true,503))
    await store.send('生成方案',[{operation:'recommend',arguments:{}}])
    expect(store.unknown).toBe(true);expect(store.writable).toBe(false)
  })
  it('历史确认绑定不匹配时不得批准',async()=>{
    vi.mocked(procurementApi.detail).mockImplementation(async id=>detail(id) as never)
    const store=useProcurementStore();await store.open('a')
    store.confirmation={confirmation:{id:'old',status:'PENDING',expiresAt:'2099-01-01T00:00:00Z'},expired:false} as never
    await store.decide(true)
    expect(procurementApi.decide).not.toHaveBeenCalled()
  })
  it('刷新保留已加载的完整历史，不重新打开已结束的分页',async()=>{
    vi.mocked(procurementApi.detail).mockImplementation(async id=>detail(id) as never)
    vi.mocked(procurementApi.messages).mockResolvedValueOnce({items:[{id:'old',seq:1,role:'USER',text:'旧消息'}],nextBeforeSeq:null})
    const store=useProcurementStore();await store.open('a')
    vi.mocked(procurementApi.messages).mockResolvedValue({items:[{id:'new',seq:2,role:'ASSISTANT',text:'新消息'}],nextBeforeSeq:2})
    await store.refresh();expect(store.nextBeforeSeq).toBeNull();expect(store.messages).toHaveLength(2)
  })
  it('已完成任务从所属历史确认恢复同一订单，不重发决定',async()=>{
    const value=detail('a');value.task.task.status='COMPLETED'
    vi.mocked(procurementApi.detail).mockResolvedValue(value as never)
    vi.mocked(procurementApi.messages).mockResolvedValue({items:[{id:'m',seq:2,role:'ASSISTANT',text:'请确认',cardPayload:{cards:[{type:'confirmation',taskId:'task-a',confirmationId:'f',planId:'p'}]}}],nextBeforeSeq:null})
    vi.mocked(procurementApi.confirmation).mockResolvedValue({confirmation:{id:'f',status:'EXECUTED'},orderSummary:{orderId:7,orderNo:'ORD7',totalAmount:'10.00'}} as never)
    const store=useProcurementStore();await store.open('a')
    expect(store.confirmation?.orderSummary?.orderNo).toBe('ORD7')
    expect(procurementApi.decide).not.toHaveBeenCalled()
  })
  it('服务端核实租期已过期后允许显式继续，不能被旧PENDING永久锁住',async()=>{
    const value=detail('a');Object.assign(value.conversation,{runLeaseExpired:true})
    vi.mocked(procurementApi.detail).mockResolvedValue(value as never)
    vi.mocked(procurementApi.messages).mockResolvedValue({items:[{id:'crashed',seq:2,role:'ASSISTANT',text:'',generationState:'PENDING'}],nextBeforeSeq:null})
    const store=useProcurementStore();await store.open('a')
    expect(store.writable).toBe(true)
    expect(procurementApi.turn).not.toHaveBeenCalled()
  })
  it('新建会话尚未完成时不能把需求发到旧会话',async()=>{
    vi.mocked(procurementApi.detail).mockImplementation(async id=>detail(id) as never)
    let resolve!:(v:unknown)=>void
    vi.mocked(procurementApi.create).mockImplementation(async()=>await new Promise<unknown>(r=>{resolve=r}) as never)
    const store=useProcurementStore();await store.open('old')
    const creating=store.create();expect(store.writable).toBe(false)
    await store.send('这是新需求');expect(procurementApi.turn).not.toHaveBeenCalled()
    resolve({id:'new'});await creating;expect(store.activeId).not.toBe('old')
  })
})
