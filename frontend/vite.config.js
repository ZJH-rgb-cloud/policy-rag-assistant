import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// 评测跑批是长请求（40 题 × A/B 约 5~15 分钟），代理超时同步放宽到 30 分钟
const LONG_TIMEOUT = 1800000

export default defineConfig({
  plugins: [vue()],
  server: {
    port: 5173,
    proxy: {
      '/api': { target: 'http://localhost:8080', timeout: LONG_TIMEOUT, proxyTimeout: LONG_TIMEOUT },
      '/rag': { target: 'http://localhost:8080', timeout: LONG_TIMEOUT, proxyTimeout: LONG_TIMEOUT },
      '/eval': { target: 'http://localhost:8080', timeout: LONG_TIMEOUT, proxyTimeout: LONG_TIMEOUT }
    }
  }
})
