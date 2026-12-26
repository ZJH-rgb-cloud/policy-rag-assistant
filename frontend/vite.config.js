import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// 评测跑批是长请求（默认 3 轮 × 40 题 × A/B 约 20~30 分钟，5 轮更久），代理超时放宽到 60 分钟
const LONG_TIMEOUT = 3600000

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
