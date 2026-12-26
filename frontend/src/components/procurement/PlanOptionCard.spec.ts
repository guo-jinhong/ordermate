import { mount } from '@vue/test-utils'
import { describe,it,expect } from 'vitest'
import PlanOptionCard from './PlanOptionCard.vue'
import type { PlanOption } from '../../types/procurement'

describe('采购方案卡',()=>{
  it('拆分分配的替换按钮携带真实需求ID和商品ID',async()=>{
    const option={id:'o',revision:2,planId:'p',strategy:'BUDGET',status:'ACTIVE',totalAmount:'20.00',canSelect:true,selected:false,
      exclusionLimitReached:false,evidence:{},items:[{productId:7,name:'共享商品',quantity:3,unitPrice:'6.00',lineAmount:'18.00',attributes:{},
      requirementAllocations:[{requirementId:'a',quantity:1},{requirementId:'b',quantity:2}]}]} as PlanOption
    const wrapper=mount(PlanOptionCard,{props:{option,requirements:[],disabled:false,busy:false,selected:false}})
    const buttons=wrapper.findAll('button').filter(b=>b.text().includes('替换'))
    expect(buttons).toHaveLength(2);await buttons[1]!.trigger('click')
    expect(wrapper.emitted('item')?.[0]).toEqual([{requirementId:'b',productId:7}])
  })
  it('缺失销量证据时不宣称真实热销，失效卡不能执行',()=>{
    const option={id:'o',revision:2,strategy:'POPULAR',status:'INVALIDATED',totalAmount:'20.00',items:[],evidence:{dataKind:'DEMO'},canSelect:false} as unknown as PlanOption
    const wrapper=mount(PlanOptionCard,{props:{option,requirements:[],disabled:false,busy:false,selected:false}})
    expect(wrapper.text()).toContain('演示');expect(wrapper.findAll('button').every(b=>b.attributes('disabled')!==undefined)).toBe(true)
  })
})
