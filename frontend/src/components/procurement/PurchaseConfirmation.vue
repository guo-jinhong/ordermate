<script setup lang="ts">
import { computed,onMounted,onUnmounted,ref } from 'vue'
import type { ConfirmationResult } from '../../types/procurement'
const props=defineProps<{result:ConfirmationResult;current:boolean;disabled:boolean;busy:boolean}>()
defineEmits<{decision:[approved:boolean];refresh:[]}>()
const now=ref(Date.now());let timer:ReturnType<typeof setInterval>|undefined
onMounted(()=>{timer=setInterval(()=>{now.value=Date.now()},1000)})
onUnmounted(()=>{if(timer)clearInterval(timer)})
const seconds=computed(()=>Math.max(0,Math.ceil((Date.parse(props.result.confirmation.expiresAt)-now.value)/1000)))
const expired=computed(()=>props.result.expired||!Number.isFinite(seconds.value)||seconds.value<=0)
const canDecide=computed(()=>props.current&&!props.disabled&&!expired.value&&props.result.confirmation.status==='PENDING')
const status=computed(()=>({PENDING:expired.value?'本次确认已过期':'请核对后确认',EXECUTED:'订单已创建',CANCELLED:'本次未操作',INVALIDATED:'方案已变化',EXPIRED:'本次确认已过期',REJECTED:'本次未下单，请核对最新方案',FAILED:'本次未完成',UNKNOWN:'结果待核实'}[props.result.confirmation.status]??'请查看最新结果'))
</script>
<template>
  <section class="purchase-confirmation" aria-label="采购确认">
    <header><h3>{{ status }}</h3><span>¥{{ result.confirmation.totalAmount }}</span></header>
    <ul><li v-for="item in result.confirmation.items" :key="item.productId"><span>{{ item.name }} ×{{ item.quantity }}</span><span>¥{{ item.lineAmount }}</span></li></ul>
    <p>{{ result.confirmation.shippingSummary.name }} · {{ result.confirmation.shippingSummary.phone }}</p>
    <p>{{ result.confirmation.shippingSummary.address }}</p>
    <p class="muted">演示下单，不会真实扣款。</p>
    <p v-if="!current&&result.confirmation.status==='PENDING'" role="status">方案或选择已变化，请重新选择并准备确认。</p>
    <p v-else-if="result.confirmation.status==='PENDING'&&!expired" class="countdown">请在 {{ seconds }} 秒内确认；未确认不会自动下单。</p>
    <p v-if="result.orderSummary" class="order-result">订单 {{ result.orderSummary.orderNo }} · ¥{{ result.orderSummary.totalAmount }}</p>
    <p v-if="result.message">{{ result.message }}</p>
    <footer>
      <button v-if="result.confirmation.status==='PENDING'" type="button" data-approve class="primary" :disabled="!canDecide" @click="$emit('decision',true)">{{ busy?'正在核实…':'确认下单' }}</button>
      <button v-if="result.confirmation.status==='PENDING'" type="button" :disabled="!canDecide" @click="$emit('decision',false)">本次先不下单</button>
      <button type="button" :disabled="busy" @click="$emit('refresh')">查看最新结果</button>
    </footer>
  </section>
</template>
<style scoped>
.purchase-confirmation{padding:22px;background:var(--color-surface);border:1px solid var(--color-primary);border-radius:var(--radius-lg);display:grid;gap:12px}header{display:flex;align-items:center;justify-content:space-between;gap:12px}h3{font-size:18px}header>span{font-size:22px;font-weight:700}ul{padding:0;margin:0;list-style:none}li{display:flex;justify-content:space-between;gap:16px;padding:8px 0;border-bottom:1px solid var(--color-line)}p{overflow-wrap:anywhere}.muted,.countdown{font-size:13px;color:var(--color-muted)}.order-result{font-weight:700;color:var(--color-primary-ink)}footer{display:flex;gap:8px;flex-wrap:wrap}button{min-height:44px;padding:8px 14px;background:var(--color-surface);color:var(--color-ink);border:1px solid var(--color-line);border-radius:var(--radius-md);font-weight:600}.primary{background:var(--color-primary);color:var(--color-on-primary);border-color:var(--color-primary)}button:disabled{opacity:.5;cursor:not-allowed}
</style>
