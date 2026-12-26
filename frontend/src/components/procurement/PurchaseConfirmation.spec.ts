import { mount } from '@vue/test-utils'
import { describe,it,expect,vi,afterEach } from 'vitest'
import PurchaseConfirmation from './PurchaseConfirmation.vue'
import type { ConfirmationResult } from '../../types/procurement'
function fixture(expiresAt:string):ConfirmationResult{return {confirmation:{id:'f',conversationId:'c',taskId:'t',planId:'p',optionId:'o',optionRevision:1,requirementsVersion:1,selectionVersion:1,
  status:'PENDING',expiresAt,totalAmount:'20.00',items:[],shippingSummary:{name:'张*',phone:'138****1234',address:'收货路'},paymentMethod:'DEMO',remark:null},expired:false,orderSummary:null,errorCode:null,message:''}}

describe('采购确认',()=>{
  afterEach(()=>vi.useRealTimers())
  it('倒计时过期立即禁用决定且不自动提交',async()=>{
    vi.useFakeTimers();vi.setSystemTime(new Date('2026-12-03T00:00:00Z'))
    const result=fixture('2026-12-03T00:00:01Z')
    const wrapper=mount(PurchaseConfirmation,{props:{result,current:true,disabled:false,busy:false}})
    expect(wrapper.get('button[data-approve]').attributes('disabled')).toBeUndefined()
    await vi.advanceTimersByTimeAsync(1100)
    expect(wrapper.get('button[data-approve]').attributes('disabled')).toBeDefined()
    expect(wrapper.emitted('decision')).toBeUndefined();wrapper.unmount()
  })
  it('旧版本确认不能因本地仍为PENDING而批准',()=>{
    const result=fixture('2099-01-01T00:00:00Z')
    const wrapper=mount(PurchaseConfirmation,{props:{result,current:false,disabled:false,busy:false}})
    expect(wrapper.get('button[data-approve]').attributes('disabled')).toBeDefined()
    expect(wrapper.text()).toContain('已变化');wrapper.unmount()
  })
})
