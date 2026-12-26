import { fileURLToPath, URL } from 'node:url'

import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vite'
const agentTarget=process.env.VITE_AGENT_TARGET ?? 'http://127.0.0.1:8000'

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    port: 5173,
    strictPort: true,
    proxy: {
      '/v2': { target: agentTarget, changeOrigin: true, timeout: 100_000, proxyTimeout: 100_000 },
      '/cart': { target: agentTarget, changeOrigin: true },
      '/health': { target: agentTarget, changeOrigin: true },
      '/auth': { target: agentTarget, changeOrigin: true },
      '/chat': {
        target: agentTarget,
        changeOrigin: true,
        timeout: 310_000,
        proxyTimeout: 310_000,
      },
      '/operations': { target: agentTarget, changeOrigin: true },
      '/confirm': { target: agentTarget, changeOrigin: true },
      '/conversation': { target: agentTarget, changeOrigin: true },
    },
  },
  test: {
    environment: 'jsdom',
    exclude: ['tests/**', 'e2e/**', 'node_modules/**', 'dist/**'],
  },
})
