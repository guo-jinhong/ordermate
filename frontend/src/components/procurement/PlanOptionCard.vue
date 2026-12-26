<script setup lang="ts">
import { computed } from 'vue'
import { Check, RefreshCw } from '@lucide/vue'
import type { PlanOption, Requirement } from '../../types/procurement'
const props=defineProps<{option:PlanOption;requirements:Requirement[];disabled:boolean;busy:boolean;selected:boolean;budgetAmount?:string}>()
defineEmits<{whole:[];item:[target:{requirementId:string;productId:number}];select:[];reset:[]}>()
const labels:Record<string,string>={BUDGET:'省预算',NEWEST:'新款优先',POPULAR:'演示销量优先',LEGACY:'原方案'}
const types:Record<string,string>={smartphone:'手机',charger:'充电器',headphones:'耳机',keyboard:'键盘',mouse:'鼠标',laptop:'电脑'}
const unavailable=computed(()=>props.disabled||props.option.status!=='ACTIVE')
const label=(rid:string)=>{const r=props.requirements.find(r=>r.requirementId===rid);return r?types[r.productType]??r.productType:'需求商品'}
const priceDifference=computed(()=>{
  if(!props.budgetAmount||props.option.strategy==='BUDGET')return ''
  const cent=(v:string)=>{const [a,b='']=v.split('.');return BigInt(a??'0')*100n+BigInt(b.padEnd(2,'0'))}
  const difference=cent(props.option.totalAmount)-cent(props.budgetAmount),amount=difference<0n?-difference:difference
  return difference===0n?'与省预算套同价':`比省预算套${difference>0n?'高':'低'} ${amount/100n}.${(amount%100n).toString().padStart(2,'0')} 元`
})
</script>

<template>
  <article class="plan-option" :class="{selected}" :aria-busy="busy" :data-option="option.id">
    <header><span class="direction">{{ labels[option.strategy]??'备选方案' }}</span><span v-if="selected" class="selected-label"><Check :size="15" aria-hidden="true" />已选择</span></header>
    <p class="amount"><small>¥</small>{{ option.totalAmount }}</p>
    <p class="muted">商品合计，未含运费与优惠</p><p v-if="priceDifference" class="difference">{{ priceDifference }}</p>
    <ul class="products">
      <li v-for="item in option.items" :key="item.productId">
        <div class="product-title"><strong>{{ item.name }}</strong><span>×{{ item.quantity }}</span></div>
        <p class="muted">单价 ¥{{ item.unitPrice }} · 小计 ¥{{ item.lineAmount }}</p>
        <button v-for="allocation in item.requirementAllocations" :key="allocation.requirementId" type="button" class="replace-item"
          :disabled="unavailable||option.exclusionLimitReached" :aria-label="`替换${item.name}（${label(allocation.requirementId)}×${allocation.quantity}）`"
          @click="$emit('item',{requirementId:allocation.requirementId,productId:item.productId})">
          <RefreshCw :size="13" aria-hidden="true" />替换{{ label(allocation.requirementId) }} ×{{ allocation.quantity }}
        </button>
      </li>
    </ul>
    <details class="evidence"><summary>推荐依据与限制</summary>
      <p v-if="option.strategy==='BUDGET'">满足硬条件后，优先降低本轮允许候选的商品合计。</p>
      <p v-else-if="option.strategy==='NEWEST'">按各项需求的上市日期等权比较，上市较新不等同于质量更好。</p>
      <p v-else-if="option.strategy==='POPULAR'">按本轮候选近30天销量名次等权比较，仅代表本系统演示订单样本。</p>
      <p v-else>保留原方案，换荐时将按当前可用方向重新核验。</p>
      <p v-for="fact in option.evidence?.releaseFacts??[]" :key="fact.productId">{{ option.items.find(i=>i.productId===fact.productId)?.name }}：{{ fact.releaseDate }} 上市；来源 {{ fact.sourceRef }}<span v-if="fact.sourceKind==='DEMO'">（演示资料）</span><span v-if="fact.reviewStale">，资料较久未复核</span>。</p>
      <template v-if="option.evidence?.dataKind==='DEMO'"><p>演示统计窗口：{{ option.evidence.windowStart }} 至 {{ option.evidence.windowEnd }}</p>
        <p v-for="metric in option.evidence.items??[]" :key="metric.productId">{{ option.items.find(i=>i.productId===metric.productId)?.name }}：{{ metric.units30d }} 件</p></template>
      <p v-if="option.evidence?.reported?.truncated">本轮搜索有截断，只代表已检查的候选。</p>
      <p v-else>仅比较本轮候选池；不同方向已去重，可能采用下一套不同组合。</p>
      <p>价格、库存和兼容条件将在提交时再次核实。</p>
    </details>
    <p v-if="option.status!=='ACTIVE'" class="muted">此方案已失效，请查看最新方案。</p>
    <footer>
      <button type="button" class="choose" :disabled="unavailable||!option.canSelect||selected" @click="$emit('select')">{{ selected?'已选择这套':'选择这套' }}</button>
      <button type="button" :disabled="unavailable||option.exclusionLimitReached" @click="$emit('whole')"><RefreshCw :size="15" aria-hidden="true" />{{ busy?'处理中…':'换一套' }}</button>
      <button v-if="option.exclusionLimitReached" type="button" class="reset" :disabled="unavailable" @click="$emit('reset')">重新考虑已换商品</button>
    </footer>
  </article>
</template>

<style scoped>
.plan-option{display:flex;flex-direction:column;min-width:0;padding:20px;border:1px solid var(--color-line);border-radius:var(--radius-lg);background:var(--color-surface);box-shadow:var(--shadow-sm)}
.plan-option.selected{border-color:var(--color-primary);box-shadow:0 0 0 1px var(--color-primary)}header{display:flex;justify-content:space-between;gap:8px;align-items:center}.direction{font-weight:700}.selected-label{display:inline-flex;align-items:center;color:var(--color-primary-ink);font-size:13px;gap:4px}.amount{font-size:30px;font-weight:700;letter-spacing:-1px;margin:14px 0 0}.amount small{font-size:17px;margin-right:4px}.muted{font-size:13px;color:var(--color-muted)}.difference{font-size:13px;color:var(--color-primary-ink);margin-top:4px}.products{list-style:none;padding:0;margin:18px 0}.products li{padding:12px 0;border-top:1px solid var(--color-line)}.product-title{display:flex;gap:12px;justify-content:space-between;overflow-wrap:anywhere}.product-title span{white-space:nowrap}.evidence{font-size:13px;color:var(--color-muted);margin-bottom:16px;overflow-wrap:anywhere}.evidence p{margin-top:8px}summary{cursor:pointer;min-height:36px;align-content:center;color:var(--color-primary-ink)}footer{display:flex;flex-wrap:wrap;gap:8px;margin-top:auto}button{display:inline-flex;align-items:center;justify-content:center;gap:6px;min-height:44px;border:1px solid var(--color-line);border-radius:var(--radius-md);background:var(--color-surface);padding:8px 12px;color:var(--color-ink);font-weight:600}button.choose{flex:1;color:var(--color-on-primary);background:var(--color-primary);border-color:var(--color-primary)}button:disabled{opacity:.52;cursor:not-allowed}.replace-item{font-size:13px;min-height:36px;margin-top:8px;padding:6px 8px;color:var(--color-primary-ink);background:var(--color-primary-soft)}.reset{width:100%;font-size:13px}@media(max-width:680px){.replace-item{min-height:44px}}
</style>
