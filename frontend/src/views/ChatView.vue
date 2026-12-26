<script setup lang="ts">
import ChatWorkspace from '../components/chat/ChatWorkspace.vue'
import ProcurementWorkspace from '../components/procurement/ProcurementWorkspace.vue'
import { useViewStore } from '../stores/view'
const view=useViewStore()
</script>

<template>
  <div class="workspace-container">
    <nav aria-label="助手功能" class="workspace-nav"><button type="button" :aria-pressed="view.workspaceMode==='chat'" @click="view.setWorkspaceMode('chat')">客服对话</button><button type="button" :aria-pressed="view.workspaceMode==='procurement'" @click="view.setWorkspaceMode('procurement')">智能采购</button></nav>
    <ChatWorkspace v-if="view.workspaceMode==='chat'" /><ProcurementWorkspace v-else />
  </div>
</template>
<style scoped>
.workspace-container{min-height:0;min-width:0;display:grid;grid-template-rows:auto minmax(0,1fr);overflow:hidden}.workspace-nav{display:flex;gap:8px;padding:8px 24px;background:var(--color-surface);border-bottom:1px solid var(--color-line)}button{min-height:40px;padding:8px 16px;border:1px solid transparent;border-radius:var(--radius-pill);background:transparent;color:var(--color-muted);font-weight:600}button[aria-pressed="true"]{background:var(--color-primary-soft);color:var(--color-primary-ink);border-color:var(--color-line)}@media(max-width:680px){.workspace-nav{padding-inline:12px}button{min-height:44px}}
</style>
