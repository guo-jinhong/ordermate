import { defineStore } from 'pinia'

export type ViewMode = 'customer' | 'developer'
function rememberedWorkspace():'chat'|'procurement'{try{return sessionStorage.getItem('ordermate_workspace_mode')==='procurement'?'procurement':'chat'}catch{return 'chat'}}

export const useViewStore = defineStore('view', {
  state: () => ({
    viewMode: 'customer' as ViewMode,
    sidebarOpen: false,
    loginPanelOpen: false,
    workspaceMode: rememberedWorkspace(),
  }),

  getters: {
    inspectorOpen: (state): boolean => state.viewMode === 'developer',
  },

  actions: {
    setWorkspaceMode(mode:'chat'|'procurement'):void{
      this.workspaceMode=mode
      try{sessionStorage.setItem('ordermate_workspace_mode',mode)}catch{/* 可选界面偏好，不影响业务历史。 */}
    },
    openAccount(): void {
      this.loginPanelOpen = true
      this.openSidebar()
    },
    setViewMode(mode: ViewMode): void {
      this.viewMode = mode
      if (mode === 'developer') this.sidebarOpen = false
    },

    openSidebar(): void {
      this.viewMode = 'customer'
      this.sidebarOpen = true
    },

    closeSidebar(): void {
      this.sidebarOpen = false
    },

    closeOverlays(): void {
      this.sidebarOpen = false
      this.viewMode = 'customer'
    },
  },
})
