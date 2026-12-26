import axios from 'axios'

// 开发环境用 vite 代理（见 vite.config.js），后端固定在 8080
const http = axios.create({
  baseURL: '/',
  timeout: 300000 // 本地 Ollama 生成较慢，超时放宽到 5 分钟
})

// ---------- 登录态：token 存在浏览器 localStorage（刷新页面不丢） ----------
const TOKEN_KEY = 'policy_rag_token'
const USER_KEY = 'policy_rag_user'

export function getToken() {
  return localStorage.getItem(TOKEN_KEY) || ''
}

export function getUsername() {
  return localStorage.getItem(USER_KEY) || ''
}

export function setAuth(token, username) {
  localStorage.setItem(TOKEN_KEY, token)
  localStorage.setItem(USER_KEY, username || '')
}

export function clearAuth() {
  localStorage.removeItem(TOKEN_KEY)
  localStorage.removeItem(USER_KEY)
}

// 请求拦截器：每个请求自动带上 Authorization: Bearer <token>
http.interceptors.request.use((config) => {
  const token = getToken()
  if (token) config.headers.Authorization = `Bearer ${token}`
  return config
})

// 响应拦截器：token 失效（后端返回 401）→ 清掉登录态，通知页面回到登录页
http.interceptors.response.use(
  (resp) => resp,
  (error) => {
    const body = error.response?.data
    if (error.response?.status === 401 || body?.code === 401) {
      clearAuth()
      window.dispatchEvent(new CustomEvent('auth-expired'))
    }
    return Promise.reject(error)
  }
)

// 统一拆包 Result {code,msg,data}
function unwrap(resp) {
  const body = resp.data
  if (body && body.code === 200) return body.data
  throw new Error(body?.msg || '请求失败')
}

// ---------- 登录 / 注册 ----------
export function login(username, password) {
  return http.post('/api/auth/login', { username, password }).then(unwrap) // data: {token, username}
}

export function register(username, password) {
  return http.post('/api/auth/register', { username, password }).then(unwrap) // data: {token, username}
}

// ---------- 线路 A：硅基流动远程 API ----------
export function askA(question) {
  return http.post('/rag/ask', { question }).then(unwrap) // data: {answer, cacheHit, costMs}
}

export function loadDocA(content) {
  return http.post('/rag/loadDoc', { content }).then(unwrap) // data 为提示字符串
}

export function uploadPdfA(file) {
  const form = new FormData()
  form.append('file', file)
  return http.post('/api/document/upload', form, {
    headers: { 'Content-Type': 'multipart/form-data' }
  }).then(unwrap)
}

export function listDocsA() {
  return http.get('/api/document/list').then(unwrap)
}

// ---------- 线路 B：Ollama 本地全链路 ----------
export function ingestB(text, chunkSize = 300) {
  return http.post('/rag/b/ingest', { text, chunkSize }).then(unwrap) // data: {chunks, message}
}

export function askB(question) {
  return http.post('/rag/b/chat', { question }).then(unwrap) // data: {answer, cacheHit, costMs}
}

export function healthB() {
  return http.get('/rag/b/health').then(unwrap) // data: {available}
}

// ---------- Redis 问答缓存 ----------
export function cacheStats() {
  return http.get('/rag/cache/stats').then(unwrap) // data: {available, cachedKeys, hit, miss, ttlMinutes}
}

export function clearCache() {
  return http.delete('/rag/cache').then(unwrap) // data: {cleared}
}

// ---------- A/B 双链路评测（2026-12-26 v2：40 题规则判分 + 多轮重复 + runId 归档） ----------
export function evalLatest() {
  return http.get('/eval/latest').then(unwrap) // data: {formatVersion, runId, savedAt, rounds, dataset, summary, aggregate, stability, records, csv, archive} 或 null
}

// 2026-12-26：/eval/init 为破坏性操作，后端要求管理员 + confirm=true，前端 runEval 已弹二次确认
export function evalInit() {
  return http.get('/eval/init', { params: { confirm: true } }).then(unwrap) // 清空 A/B 两库与缓存，灌入 8 篇评测文档
}

// rounds = 1~5（默认 3 轮，每轮 40 题 × A/B 约 7~8 分钟）；超时放宽到 60 分钟
export function evalRun(rounds = 3) {
  return http.get('/eval/run', { params: { rounds }, timeout: 3600000 }).then(unwrap)
  // data: {formatVersion:3, runId, savedAt, rounds, durationMs, dataset, summary, aggregate, stability, records, roundRecords, csv, archive}
}

// 跑批进度（前端每 3 秒轮询）：{running, phase, runId, round, totalRounds, doneQuestions, totalQuestions, elapsedMs, message}
export function evalProgress() {
  return http.get('/eval/progress').then(unwrap)
}

// 归档列表（摘要，按 runId 倒序）：[{runId, savedAt, rounds, durationMs, summary, archive}]
export function evalHistory(limit = 10) {
  return http.get('/eval/history', { params: { limit } }).then(unwrap)
}

// 某次归档的完整结果（结构与 /eval/latest 相同）
export function evalHistoryDetail(runId) {
  return http.get(`/eval/history/${encodeURIComponent(runId)}`).then(unwrap)
}

// ---------- 智能助手（2026-12-23 新增）：库内 RAG + 库外 AI 兜底 ----------
// payload: {sessionId, question, mode: 'local' | 'auto' | 'web'}
// data: {answer, sessionId, mode, route, routeLabel, cacheHit, costMs, degraded, notice, sources[], links[]}
export function assistantChat(payload) {
  return http.post('/api/assistant/chat', payload, { timeout: 120000 }).then(unwrap)
}

export function assistantHistory(sessionId) {
  return http.get('/api/assistant/history', { params: { sessionId } }).then(unwrap)
}

// 2026-12-23 B3a：会话侧栏
// data: [{sessionId, title, turns, lastTime}]，按最后活跃倒序
export function assistantSessions(limit = 20) {
  return http.get('/api/assistant/sessions', { params: { limit } }).then(unwrap)
}

// 删除某会话全部记录，data: {sessionId, deleted}
export function assistantDeleteSession(sessionId) {
  return http.delete(`/api/assistant/sessions/${encodeURIComponent(sessionId)}`).then(unwrap)
}
