<script setup lang="ts">
import { computed,nextTick,ref,watch } from 'vue'
import { Plus,RefreshCw,Send } from '@lucide/vue'
import { useProcurementStore } from '../../stores/procurement'
import { useSessionStore } from '../../stores/session'
import { useViewStore } from '../../stores/view'
import PlanOptionCard from './PlanOptionCard.vue'
import PurchaseConfirmation from './PurchaseConfirmation.vue'
const store=useProcurementStore(),session=useSessionStore(),view=useViewStore()
const prompt=ref(''),addressId=ref<number|null>(null),archiveQuestion=ref(false),scroll=ref<HTMLElement|null>(null),plans=ref<HTMLElement|null>(null)
const options=computed(()=>store.task?.group?.options??[])
const completed=computed(()=>['COMPLETED','CANCELLED'].includes(store.task?.task.status??''))
const order=computed(()=>store.task?.task.orderSummary??store.confirmation?.orderSummary)
const budgetAmount=computed(()=>options.value.find(o=>o.strategy==='BUDGET')?.totalAmount)
const historicalCards=computed(()=>store.messages.flatMap(message=>(message.cardPayload?.cards??[]).filter(c=>c.type==='confirmation'&&c.confirmationId).map(card=>({messageId:message.id,card}))))
watch(()=>session.isAuthenticated,authenticated=>{
  if(authenticated){if(store.activeId){void store.refresh();void store.list()}else void store.initialize()}
},{immediate:true})
watch(()=>store.activeId,()=>{addressId.value=null;archiveQuestion.value=false;prompt.value=''})
watch(()=>store.addresses,rows=>{if(!rows.some(a=>a.id===addressId.value))addressId.value=rows.find(a=>a.isDefault)?.id??rows[0]?.id??null})
watch(()=>store.task?.selection?.optionId,()=>{addressId.value=null})
watch(()=>store.task?.group?.id,async id=>{if(id){await nextTick();plans.value?.scrollIntoView({block:'start'})}})
async function send(){if(!prompt.value.trim()||!store.writable)return
  await store.send(prompt.value.trim());if(!store.error)prompt.value=''
  await nextTick();if(options.value.length)plans.value?.scrollIntoView({block:'start',behavior:'smooth'})
}
async function older(){const el=scroll.value,height=el?.scrollHeight??0,top=el?.scrollTop??0;await store.older();await nextTick();if(el)el.scrollTop=top+el.scrollHeight-height}
async function archive(){archiveQuestion.value=false;await store.archive()}
</script>

<template>
  <main id="workspace" class="procurement-workspace" tabindex="-1">
    <section v-if="!session.isAuthenticated" class="login-empty"><h1>把采购需求交给 OrderMate</h1><p>告诉我预算、品类和数量，一起比较合适的组合。</p><p class="muted">登录后保存采购会话、方案和订单结果。</p><button class="primary" type="button" @click="view.openAccount()">登录并开始采购</button></section>
    <template v-else>
      <header class="conversation-bar">
        <label class="session-picker">采购会话<select aria-label="采购会话" :value="store.activeId??''" @change="store.open(($event.target as HTMLSelectElement).value)"><option disabled value="">请选择会话</option><option v-for="c in store.conversations" :key="c.id" :value="c.id">{{ c.title||'采购会话' }}{{ c.status==='ARCHIVED'?' · 已归档':'' }}</option></select></label>
        <button type="button" :disabled="store.listing" @click="store.create()"><Plus :size="16" aria-hidden="true" />新建采购</button>
        <button type="button" :disabled="!store.activeId||store.loading" @click="store.refresh()"><RefreshCw :size="16" aria-hidden="true" /><span>刷新状态</span></button>
        <button v-if="options.length" type="button" @click="plans?.scrollIntoView({block:'start',behavior:'smooth'})">当前方案</button>
        <button type="button" :disabled="!store.writable" aria-label="归档当前采购会话" @click="archiveQuestion=true">归档</button>
      </header>
      <div v-if="archiveQuestion" class="inline-question" role="group" aria-label="归档确认"><p>归档后保留历史，未完成的采购任务与确认将取消。</p><button type="button" @click="archive">确认归档</button><button type="button" @click="archiveQuestion=false">继续保留</button></div>
      <div ref="scroll" class="procurement-content">
        <button v-if="store.nextCursor" class="load-more" type="button" :disabled="store.listing" @click="store.list(true)">加载更多采购会话</button>
        <p v-if="store.loading" class="muted" role="status">正在读取当前采购状态…</p>
        <div v-if="store.error||store.unknown" class="feedback error" role="alert"><p>{{ store.error||'操作结果仍待核实，请稍后刷新状态，暂时不要重复提交。' }}</p><button type="button" :disabled="store.loading" @click="store.refresh()">只读刷新状态</button></div>
        <div v-if="!store.activeId&&!store.loading" class="start-empty"><p class="eyebrow">智能采购</p><h1>先说需求，再比较方案</h1><p>例如：预算 6000 元，需要两台手机和一个兼容的充电器。</p><button type="button" class="primary" :disabled="store.listing" @click="store.create()">新建采购会话</button></div>
        <template v-else-if="store.context">
          <p v-if="store.context.conversation.status==='ARCHIVED'" class="feedback">这段采购会话已归档，可以查看历史；继续采购请新建会话。</p>
          <button v-if="store.nextBeforeSeq" class="load-more" type="button" :disabled="store.historyLoading" @click="older">{{ store.historyLoading?'读取中…':'加载更早消息' }}</button>
          <section class="procurement-history" aria-label="采购对话记录">
            <article v-for="message in store.messages" :key="message.id" class="message" :class="{user:message.role==='USER'}">
              <p class="speaker">{{ message.role==='USER'?'您':'OrderMate' }}</p><p class="message-text">{{ message.text|| (message.generationState==='PENDING'?'这次请求尚未完成，请刷新核实当前状态。':'本轮未生成回复。') }}</p>
              <p v-if="['FAILED','INTERRUPTED'].includes(message.generationState??'')" class="muted">本轮处理未完成，请以最新采购状态为准。</p>
              <p v-for="(card,index) in (message.cardPayload?.cards??[]).filter(c=>c.type==='selection_plan')" :key="index" class="history-card">{{ card.title??'采购方案记录' }} · ¥{{ card.totalAmount }} <span>历史记录，操作请使用下方当前方案</span></p>
              <button v-for="entry in historicalCards.filter(e=>e.messageId===message.id)" :key="entry.card.confirmationId" type="button" :disabled="!!store.busy" @click="store.readConfirmation(entry.card.confirmationId!)">查看这次确认结果</button>
            </article>
          </section>
          <div v-if="store.busy" class="feedback pending" role="status"><span class="working-dot" />{{ store.pendingText }}<p class="muted">正在处理，请稍候。切换会话不会撤销已受理的操作。</p></div>
          <p v-if="store.notice&&!store.busy" class="feedback notice" role="status">{{ store.notice }}</p>
          <section v-if="options.length" ref="plans" class="current-plans" aria-label="当前采购方案">
            <div class="section-heading"><div><p class="eyebrow">当前采购方案</p><h2>按您的条件比较</h2></div><span v-if="store.task?.task.budget" class="budget">预算 ¥{{ store.task.task.budget }}</span></div>
            <p class="muted">最多展示三套不同组合。缺少可靠资料或没有不同组合时少展示；选择后仍需核对确认。</p>
            <div class="plan-grid"><PlanOptionCard v-for="option in options" :key="option.id" :option="option" :requirements="store.task?.task.requirements.items??[]"
              :disabled="!store.writable||completed" :busy="store.busy===option.id" :selected="store.task?.selection?.optionId===option.id" v-bind="budgetAmount?{budgetAmount}:{}"
              @whole="store.replace(option)" @item="store.replace(option,$event)" @select="store.select(option)" @reset="store.resetExclusions(option)" /></div>
          </section>
          <section v-if="store.task?.selection&&!completed&&store.context.conversation.status==='ACTIVE'" class="prepare-area" aria-label="核对收货地址">
            <h3>已选定方案，下一步核对收货信息</h3><p class="muted">这一步只准备确认清单，尚未下单。</p>
            <button v-if="!store.addresses.length" type="button" :disabled="!store.writable" @click="store.loadAddresses()">读取我的收货地址</button>
            <template v-else><label>收货地址<select v-model="addressId" aria-label="收货地址" :disabled="!store.writable"><option v-for="address in store.addresses" :key="address.id" :value="address.id">{{ address.label }}</option></select></label>
              <button type="button" class="primary" :disabled="!addressId||!store.writable" @click="addressId&&store.prepare(addressId)">核对并准备确认</button></template>
            <p v-if="!store.addresses.length" class="muted">如账号没有收货地址，请先维护地址后再继续。</p>
          </section>
          <PurchaseConfirmation v-if="store.confirmation" :result="store.confirmation" :current="store.confirmationCurrent" :disabled="!store.writable" :busy="store.busy==='decision'"
            @decision="store.decide" @refresh="store.readConfirmation(store.confirmation!.confirmation.id)" />
          <p v-if="order" class="feedback">这次采购已完成：订单 {{ order.orderNo }} · ¥{{ order.totalAmount }}。继续采购请新建会话。</p>
        </template>
      </div>
      <form class="procurement-composer" @submit.prevent="send"><label class="sr-only" for="purchase-message">采购需求</label><textarea id="purchase-message" v-model="prompt" rows="2" maxlength="4000" placeholder="告诉我采购预算、品类和数量，也可以继续调整条件…" :disabled="!store.activeId||!store.writable" @keydown.ctrl.enter.prevent="send" />
        <button type="submit" class="primary" :disabled="!store.writable||!prompt.trim()"><Send :size="17" aria-hidden="true" />发送需求</button><p class="muted">回复基于实际商品资料；当前采用演示下单，不会真实扣款。</p></form>
    </template>
  </main>
</template>

<style scoped>
.procurement-workspace{display:flex;flex-direction:column;height:100%;min-height:0;min-width:0;background:var(--color-canvas)}.conversation-bar{display:flex;flex-wrap:wrap;gap:8px;align-items:center;padding:12px 24px;background:var(--color-surface);border-bottom:1px solid var(--color-line)}.session-picker{display:flex;gap:10px;align-items:center;flex:1;font-size:13px;min-width:170px}.session-picker select{min-width:0;width:100%;max-width:320px}.procurement-content{flex:1;min-height:0;overflow:auto;overscroll-behavior:contain;padding:24px clamp(16px,3vw,40px);display:flex;flex-direction:column;gap:20px}.procurement-history{display:grid;gap:16px}.message{max-width:90%;padding:16px 18px;border-radius:var(--radius-lg);background:var(--color-surface);border:1px solid var(--color-line);overflow-wrap:anywhere}.message.user{margin-left:auto;background:var(--color-primary-soft);border-color:transparent}.speaker{font-size:12px;font-weight:700;color:var(--color-muted);margin-bottom:6px}.message-text{white-space:pre-wrap}.history-card{padding:8px 0;border-top:1px solid var(--color-line);font-size:13px;margin-top:10px}.history-card span{display:block;color:var(--color-muted)}.plan-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(260px,100%),1fr));gap:16px;margin-top:16px}.section-heading{display:flex;justify-content:space-between;align-items:center;gap:12px;margin-bottom:10px}h2{font-size:23px}.eyebrow{font-size:12px;color:var(--color-primary-ink);font-weight:700;letter-spacing:.08em;margin-bottom:6px}.budget{font-size:13px;white-space:nowrap;color:var(--color-muted)}.muted{font-size:13px;color:var(--color-muted)}.feedback{padding:14px 16px;background:var(--color-primary-soft);border-radius:var(--radius-md);white-space:pre-wrap;overflow-wrap:anywhere}.error{background:var(--color-danger-soft);color:var(--color-danger)}.notice{font-size:14px}.pending{border:1px solid var(--color-line)}.working-dot{display:inline-block;width:8px;height:8px;border-radius:50%;background:var(--color-primary);margin-right:8px}.prepare-area{display:grid;gap:12px;padding:22px;border:1px solid var(--color-line);border-radius:var(--radius-lg);background:var(--color-surface)}.prepare-area label{display:grid;gap:8px}.prepare-area select{width:100%;min-width:0}.prepare-area h3{font-size:17px}.prepare-area button{justify-self:start}.procurement-composer{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:10px;padding:16px 24px;background:var(--color-surface);border-top:1px solid var(--color-line);padding-bottom:max(16px,env(safe-area-inset-bottom))}.procurement-composer p{grid-column:1/-1}.procurement-composer textarea{width:100%;resize:vertical;max-height:180px;min-height:56px}.start-empty{padding:40px 0;display:grid;gap:16px;justify-items:start}.start-empty h1,.login-empty h1{font-size:clamp(23px,3vw,32px)}.login-empty{margin:auto;display:grid;gap:18px;max-width:550px;padding:28px;justify-items:start}button,select,textarea{font:inherit;border-radius:var(--radius-md);border:1px solid var(--color-line);color:var(--color-ink);background:var(--color-surface);padding:10px 12px;min-height:44px}button{display:inline-flex;align-items:center;justify-content:center;gap:6px;font-weight:600}.primary{background:var(--color-primary);border-color:var(--color-primary);color:var(--color-on-primary)}button:disabled,textarea:disabled{opacity:.55;cursor:not-allowed}.inline-question{display:flex;flex-wrap:wrap;align-items:center;gap:10px;padding:12px 24px;background:var(--color-warning-soft)}.inline-question p{flex:1;min-width:200px}.load-more{align-self:center;font-size:13px}.sr-only{position:absolute;width:1px;height:1px;overflow:hidden;clip-path:inset(50%)}@media(max-width:680px){.conversation-bar{padding:10px 12px}.session-picker{flex-basis:100%}.procurement-content{padding:18px 12px}.message{max-width:100%}.procurement-composer{padding-inline:12px;gap:8px}.procurement-composer button{padding-inline:10px}.section-heading{align-items:start}.budget{white-space:normal}.prepare-area{padding:16px}.feedback{font-size:14px}}
</style>
