<script setup>
import { ref, reactive, computed, watch, nextTick, onMounted, onBeforeUnmount } from 'vue'
import {
  askA, loadDocA, uploadPdfA, listDocsA,
  ingestB, askB, healthB,
  getToken, getUsername, setAuth, clearAuth, login, register,
  cacheStats, clearCache,
  evalLatest, evalInit, evalRun, evalProgress, evalHistory, evalHistoryDetail,
  assistantChat, assistantHistory, assistantSessions, assistantDeleteSession
} from './api'

// 当前线路：'A' 硅基流动远程 / 'B' Ollama 本地
const route = ref('A')
const question = ref('')
const answer = ref('')
const status = ref('')
const busy = ref(false)
const docText = ref('')
const docs = ref([])
const ollamaOk = ref(null)

// ---------- Redis 缓存状态（2026-12-17 新增） ----------
const cacheHit = ref(null)   // null=还没问 / true=命中 / false=未命中
const costMs = ref(null)     // 本次问答耗时（毫秒）
const cacheInfo = ref(null)  // /rag/cache/stats 返回的统计

// ---------- 登录态（2026-12-17 新增） ----------
const token = ref(getToken())
const username = ref(getUsername())
const authMode = ref('login') // 'login' 登录 / 'register' 注册
const authBusy = ref(false)
const authError = ref('')
const authForm = reactive({ username: '', password: '', confirm: '' })

function switchAuthMode(mode) {
  authMode.value = mode
  authError.value = ''
}

async function submitAuth() {
  if (authBusy.value) return
  authError.value = ''
  const u = authForm.username.trim()
  const p = authForm.password
  if (!u || !p) {
    authError.value = '请输入用户名和密码'
    return
  }
  if (authMode.value === 'register') {
    if (!/^[A-Za-z0-9_]{3,20}$/.test(u)) {
      authError.value = '用户名需为 3-20 位字母、数字或下划线'
      return
    }
    if (p.length < 6) {
      authError.value = '密码至少 6 位'
      return
    }
    if (p !== authForm.confirm) {
      authError.value = '两次输入的密码不一致'
      return
    }
  }
  authBusy.value = true
  try {
    const data = authMode.value === 'login' ? await login(u, p) : await register(u, p)
    setAuth(data.token, data.username)
    token.value = data.token
    username.value = data.username
    authForm.password = ''
    authForm.confirm = ''
    status.value = `欢迎，${data.username}，请先选择线路并入库文档`
    await refreshDocs()
    if (route.value === 'B') checkHealth()
    loadEvalLatest(true)
    loadEvalHistory()
    resumeEvalIfRunning()
    refreshSessions()
  } catch (e) {
    authError.value = e.response?.data?.msg || e.message || '操作失败'
  } finally {
    authBusy.value = false
  }
}

function logout() {
  clearAuth() // JWT 无状态：前端删掉 token 即退出，服务端不用记 session
  token.value = ''
  username.value = ''
  answer.value = ''
  status.value = ''
  authMode.value = 'login'
  authError.value = ''
  stopTyping()
  asSessions.value = []
}

function onAuthExpired() {
  token.value = ''
  username.value = ''
  authError.value = '登录已过期，请重新登录'
  stopTyping()
  asSessions.value = []
}

// ---------- 原有功能（逻辑未改动） ----------
function setRoute(r) {
  route.value = r
  status.value = `已切换到线路 ${r}（${r === 'A' ? '硅基流动远程 API' : 'Ollama 本地模型'}）`
  answer.value = ''
  cacheHit.value = null
  costMs.value = null
  if (r === 'B') checkHealth()
}

async function checkHealth() {
  try {
    const res = await healthB()
    ollamaOk.value = res.available === true
  } catch (e) {
    ollamaOk.value = false
  }
}

async function ask() {
  if (!question.value.trim()) {
    status.value = '请先输入问题'
    return
  }
  busy.value = true
  status.value = route.value === 'A' ? '正在调用硅基流动远程模型…' : '正在调用 Ollama 本地模型（首次可能较慢）…'
  answer.value = ''
  cacheHit.value = null
  costMs.value = null
  try {
    const q = question.value.trim()
    // 两条线路的后端返回统一为 {answer, cacheHit, costMs}
    const res = route.value === 'A' ? await askA(q) : await askB(q)
    answer.value = res.answer || ''
    cacheHit.value = res.cacheHit === true
    costMs.value = res.costMs
    status.value = res.cacheHit
      ? `缓存命中：答案直接来自 Redis，耗时 ${res.costMs}ms（本次没有调用大模型）`
      : `回答完成（未命中缓存，答案已写入 Redis），耗时 ${res.costMs}ms`
    refreshCacheInfo()
  } catch (e) {
    status.value = '问答失败：' + (e.response?.data?.msg || e.message)
  } finally {
    busy.value = false
  }
}

// ---------- Redis 缓存统计 / 清空（演示用） ----------
async function refreshCacheInfo() {
  try {
    cacheInfo.value = await cacheStats()
  } catch (e) {
    cacheInfo.value = null
  }
}

async function doClearCache() {
  try {
    const res = await clearCache()
    status.value = `已清空 Redis 缓存（删除 ${res.cleared} 条），再问同一个问题会重新走完整链路`
    await refreshCacheInfo()
  } catch (e) {
    status.value = '清空缓存失败：' + (e.response?.data?.msg || e.message)
  }
}

async function ingestText() {
  if (!docText.value.trim()) {
    status.value = '请先粘贴政策文本'
    return
  }
  busy.value = true
  status.value = '文档切片并向量化入库中…'
  try {
    if (route.value === 'A') {
      const msg = await loadDocA(docText.value)
      status.value = msg || '线路 A 入库完成'
    } else {
      const res = await ingestB(docText.value, 300)
      status.value = `线路 B 入库完成，共 ${res.chunks} 个切片`
    }
    docText.value = ''
    await refreshDocs()
  } catch (e) {
    status.value = '入库失败：' + (e.response?.data?.msg || e.message)
  } finally {
    busy.value = false
  }
}

async function onPdfChange(e) {
  const file = e.target.files?.[0]
  if (!file) return
  busy.value = true
  status.value = '上传 PDF 并入库（线路 A）…'
  try {
    const info = await uploadPdfA(file)
    status.value = `PDF 上传成功：${info.docName || file.name}`
    await refreshDocs()
  } catch (err) {
    status.value = 'PDF 上传失败：' + (err.response?.data?.msg || err.message)
  } finally {
    busy.value = false
    e.target.value = ''
  }
}

async function refreshDocs() {
  try {
    docs.value = await listDocsA()
  } catch (e) {
    docs.value = []
  }
}

// ---------- A/B 评测可视化（2026-12-26 v2：40 题规则判分 + 多轮重复 + runId 归档） ----------
// /eval/latest 结构：{formatVersion:3, runId, savedAt, rounds, durationMs, dataset,
//   summary:{lineA,lineB,comparison}(各轮均值), aggregate:{lineA,lineB,comparison,perRound}, stability,
//   records(最后一轮), roundRecords, csv, archive, archiveCsv}
// v2（formatVersion=2，单轮）仍可读：无 runId/aggregate/stability，按 1 轮展示
const evalData = ref(null)
const evalLoading = ref(false)
const evalRunning = ref(false)
const evalStatus = ref('')
const evalOpen = ref(null)      // 当前展开答案对比的题目索引
const evalRounds = ref(3)       // 本次跑批重复轮数（1 / 3 / 5）
const evalHistoryList = ref([]) // 归档列表摘要
const evalViewing = ref('')     // 正在查看的历史 runId，'' = 最新结果
const evalProg = ref(null)      // 最近一次 /eval/progress 快照（仅调试/扩展用）
let evalPollTimer = null

// 旧版（6 题人工打分，formatVersion<2）只提示重跑，不混入新表格；v2/v3 均为 40 题新口径
const evalLegacy = computed(() => {
  const d = evalData.value
  const version = Number(d?.formatVersion ?? 1)
  return !!d && (version < 2 || !d.summary || !d.summary.lineA)
})
const evalSummary = computed(() => (evalLegacy.value ? null : (evalData.value?.summary || null)))
const evalLineA = computed(() => evalSummary.value?.lineA || {})
const evalLineB = computed(() => evalSummary.value?.lineB || {})
const evalCmp = computed(() => evalSummary.value?.comparison || {})
const evalDataset = computed(() => evalData.value?.dataset || null)
const evalRoundsN = computed(() => Math.max(1, Number(evalData.value?.rounds ?? 1)))
const evalHasMulti = computed(() => evalRoundsN.value > 1 && !!evalData.value?.aggregate)
const evalAggA = computed(() => evalData.value?.aggregate?.lineA || null)
const evalAggB = computed(() => evalData.value?.aggregate?.lineB || null)
const evalPerRound = computed(() => evalData.value?.aggregate?.perRound || [])
const evalStabMap = computed(() => {
  const m = {}
  for (const s of (evalData.value?.stability || [])) {
    if (s && s.id) m[s.id] = s
  }
  return m
})

function numOf(v) {
  if (v === null || v === undefined || v === '') return null
  const n = Number(v)
  return Number.isFinite(n) ? n : null
}
function asNum(obj, key) {
  return obj && obj[key] !== undefined && obj[key] !== null ? numOf(obj[key]) : null
}
function pct(v) {
  const n = numOf(v)
  if (n === null) return '—'
  return (Math.round(n * 1000) / 10) + '%'
}
function msText(v) {
  const n = numOf(v)
  return n === null ? '—' : `${n}ms`
}
function ratioText(v) {
  const n = numOf(v)
  return n === null ? '—' : n.toFixed(2) + '×'
}
function deltaPct(v) {
  const n = numOf(v)
  if (n === null) return '—'
  const d = Math.round(n * 1000) / 10
  return (d > 0 ? '+' : '') + d + ' 个百分点'
}
function deltaMs(v) {
  const n = numOf(v)
  if (n === null) return '—'
  return (n > 0 ? '+' : '') + n + 'ms'
}
function aggStd(agg, key) {
  const v = numOf(agg?.[key]?.std)
  return v === null ? null : v
}
function stdPct(agg, key) {
  const v = aggStd(agg, key)
  return v === null ? '—' : (Math.round(v * 1000) / 10) + '%'
}
function stdMs(agg, key) {
  const v = aggStd(agg, key)
  return v === null ? '—' : `${v}ms`
}
function pmPct(value, agg, key) {
  return evalHasMulti.value && agg ? `${pct(value)} ± ${stdPct(agg, key)}` : pct(value)
}
function pmMs(value, agg, key) {
  return evalHasMulti.value && agg ? `${msText(value)} ± ${stdMs(agg, key)}` : msText(value)
}
function docLabel(key) {
  const docs = evalDataset.value?.documents || []
  const hit = docs.find((d) => d && d.key === key)
  return hit ? hit.name : key
}

const evalRows = computed(() => {
  if (evalLegacy.value) return []
  const list = evalData.value?.records || []
  const stabs = evalStabMap.value
  return list.map((r, i) => {
    const answerable = r.answerable !== false
    return {
      idx: i,
      id: r.id || `Q${i + 1}`,
      category: r.category || '',
      answerable,
      question: r.question || '',
      expectedDocs: r.expectedDocs || [],
      referenceAnswer: r.referenceAnswer || '',
      stab: stabs[r.id] || null,
      a: {
        search: numOf(r.aSearchMs) ?? 0,
        gen: numOf(r.aGenMs) ?? 0,
        total: numOf(r.aTotalMs) ?? 0,
        answer: r.aAnswer || '',
        recalled: (r.aRetrievedDocs || []).filter(Boolean),
        recall: answerable ? asNum(r, 'aRecallAt3') : null,
        coverage: answerable ? asNum(r, 'aFactCoverage') : null,
        refused: r.aRefused === true,
        correct: r.aCorrect === true,
        error: r.aError || ''
      },
      b: {
        search: numOf(r.bSearchMs) ?? 0,
        gen: numOf(r.bGenMs) ?? 0,
        total: numOf(r.bTotalMs) ?? 0,
        answer: r.bAnswer || '',
        recalled: (r.bRetrievedDocs || []).filter(Boolean),
        recall: answerable ? asNum(r, 'bRecallAt3') : null,
        coverage: answerable ? asNum(r, 'bFactCoverage') : null,
        refused: r.bRefused === true,
        correct: r.bCorrect === true,
        error: r.bError || ''
      }
    }
  })
})

const evalMaxMs = computed(() => {
  const rows = evalRows.value
  if (!rows.length) return 1
  return Math.max(1, ...rows.flatMap((r) => [r.a.total, r.b.total]))
})

// 多轮波动题：某线在 N 轮中不是全对（含应拒答题未全拒答）的题
const evalUnstable = computed(() => {
  if (!evalHasMulti.value) return []
  const n = evalRoundsN.value
  const out = []
  for (const r of evalRows.value) {
    const s = r.stab
    if (!s) continue
    const parts = []
    if (s.aCorrectRounds !== n) parts.push(`A ${s.aCorrectRounds}/${n}`)
    if (s.bCorrectRounds !== n) parts.push(`B ${s.bCorrectRounds}/${n}`)
    if (parts.length) out.push(`${r.id}（${parts.join('，')}）`)
  }
  return out
})

async function loadEvalHistory() {
  try {
    evalHistoryList.value = (await evalHistory(10)) || []
  } catch (e) {
    evalHistoryList.value = []
  }
}

async function loadEvalLatest(silent = false) {
  if (evalLoading.value || evalRunning.value) return
  evalLoading.value = true
  try {
    const data = await evalLatest()
    evalData.value = data || null
    evalViewing.value = ''
    if (!silent) {
      if (!data) {
        evalStatus.value = '暂无评估结果，请管理员点击「重新跑评估」'
      } else if (evalLegacy.value) {
        evalStatus.value = `读取到旧版 6 题人工口径结果（formatVersion=${data.formatVersion ?? 1}），请管理员点击「重新跑评估」按新口径重跑`
      } else {
        evalStatus.value = `已加载最近一次评估结果（${data.savedAt || '时间未知'}${data.runId ? ' · ' + data.runId : ''}）`
      }
    }
  } catch (e) {
    if (!silent) evalStatus.value = '读取评估结果失败：' + (e.response?.data?.msg || e.message)
  } finally {
    evalLoading.value = false
  }
}

async function viewEvalHistory(runId) {
  if (evalRunning.value || evalLoading.value) return
  evalLoading.value = true
  try {
    const data = await evalHistoryDetail(runId)
    evalViewing.value = runId
    evalData.value = data || null
    evalOpen.value = null
    evalStatus.value = `正在查看历史归档 ${runId}（${data?.savedAt || '时间未知'}${data?.rounds ? ' · ' + data.rounds + ' 轮' : ''}）`
  } catch (e) {
    evalStatus.value = '读取历史归档失败：' + (e.response?.data?.msg || e.message)
  } finally {
    evalLoading.value = false
  }
}

async function viewEvalLatest() {
  await loadEvalLatest()
}

function stopEvalPolling() {
  if (evalPollTimer) {
    clearInterval(evalPollTimer)
    evalPollTimer = null
  }
}

// 跑批期间每 3 秒轮询 /eval/progress；resumed=true 表示页面刷新后接管后台任务，结束时自动刷新结果
function startEvalPolling(resumed = false) {
  stopEvalPolling()
  let sawRunning = resumed
  const tick = async () => {
    try {
      const p = await evalProgress()
      evalProg.value = p
      if (!p) return
      if (p.running) {
        sawRunning = true
        if (p.phase === 'run') {
          const total = p.elapsedMs || 0
          const mins = Math.floor(total / 60000)
          const secs = Math.floor((total % 60000) / 1000)
          evalStatus.value = `② 第 ${p.round}/${p.totalRounds} 轮 · 本轮已完成 ${p.doneQuestions}/${p.totalQuestions} 题 · 已用时 ${mins} 分 ${String(secs).padStart(2, '0')} 秒（完成后自动刷新结果）`
        } else if (p.phase === 'init') {
          evalStatus.value = '① 重置评测语料：清空 A/B 向量库与缓存，灌入 8 篇评测文档…'
        }
      } else if (resumed && sawRunning) {
        stopEvalPolling()
        evalRunning.value = false
        evalStatus.value = p.phase === 'done'
          ? '后台评估已完成，正在刷新结果…'
          : `后台评估未正常完成（${p.message || '未知原因'}），请查看后端日志`
        if (p.phase === 'done') {
          await loadEvalLatest()
          await loadEvalHistory()
        }
      }
    } catch (e) {
      // 进度轮询失败不打断主请求，下一次 tick 重试
    }
  }
  tick()
  evalPollTimer = setInterval(tick, 3000)
}

async function resumeEvalIfRunning() {
  try {
    const p = await evalProgress()
    evalProg.value = p
    if (p && p.running) {
      evalRunning.value = true
      evalViewing.value = ''
      evalStatus.value = p.phase === 'run'
        ? `后台正在跑批：第 ${p.round}/${p.totalRounds} 轮（本轮 ${p.doneQuestions}/${p.totalQuestions} 题），已恢复进度显示…`
        : '后台正在重置评测语料…'
      startEvalPolling(true)
    }
  } catch (e) {
    // 忽略：进度接口不可用时不影响页面
  }
}

async function runEval() {
  if (evalRunning.value) return
  const rounds = Number(evalRounds.value) || 3
  const ok = window.confirm(
    `将先清空两条线路的向量库与旧问答缓存，灌入 8 篇评测文档（A/B 同一份语料），再对 40 道题各跑 A/B 两条链路，重复 ${rounds} 轮（每轮约 2~3 分钟，${rounds} 轮约 ${Math.round(rounds * 2.5)} 分钟；模型较慢时会更久）。每轮都独立清缓存冷跑 + 热缓存复测，结果按 runId 归档到 eval_history/。会消耗硅基流动额度并占用本地 Ollama，仅管理员账号可操作，继续？`
  )
  if (!ok) return
  evalRunning.value = true
  evalOpen.value = null
  evalViewing.value = ''
  evalStatus.value = '① 重置评测语料：清空 A/B 向量库与缓存，灌入 8 篇评测文档…'
  startEvalPolling()
  try {
    await evalInit()
    evalStatus.value = `② 正在执行 ${rounds} 轮评测（40 题 × A/B），请耐心等待…`
    const data = await evalRun(rounds)
    stopEvalPolling()
    evalStatus.value = '③ 评估完成，刷新结果与归档列表…'
    // 注意：此时 evalRunning 仍为 true，不能走 loadEvalLatest（有运行中保护会直接返回），这里直接取
    try {
      const latest = await evalLatest()
      evalData.value = latest || data || null
    } catch (e) {
      evalData.value = data || null
    }
    await loadEvalHistory()
    evalStatus.value = data
      ? `评估完成：${data.runId || ''}（${data.rounds || rounds} 轮）已归档到 ${data.archive || 'eval_history/'}，根目录 CSV：${data.csv || 'rag_eval_result.csv'}`
      : '评估完成，但未读取到结果文件'
  } catch (e) {
    stopEvalPolling()
    evalStatus.value = '评估失败：' + (e.response?.data?.msg || e.message)
  } finally {
    stopEvalPolling()
    evalRunning.value = false
  }
}

function toggleEvalRow(i) {
  evalOpen.value = evalOpen.value === i ? null : i
}

// ---------- 智能助手（2026-12-23 新增）：原「政策问答」面板不动，另起一个页签 ----------
const viewTab = ref('policy')        // 'policy' 原有政策问答 / 'assistant' 智能助手
const asMode = ref('auto')           // 仅本地 local / 自动 auto / 联网 web
const asQuestion = ref('')
const asBusy = ref(false)
const asTyping = ref(false)          // B3b：回答逐字显示中（仅前端展示效果）
const asMessages = ref([])           // [{role:'user'|'assistant', content, display?, typing?, reply?}]
const asSessionId = ref(genSessionId())
const asSessions = ref([])           // B3a：历史会话列表 [{sessionId,title,turns,lastTime}]
const asMessagesEl = ref(null)       // 消息容器，用于自动滚到底部
let typingTimer = null

function genSessionId() {
  return 's' + Date.now().toString(36) + Math.random().toString(36).slice(2, 8)
}
const asModeOptions = [
  { value: 'local', label: '仅本地', desc: '只查已入库政策文档并引用原文，不联网、不用模型常识（等同原政策问答线路 A）' },
  { value: 'auto', label: '自动（默认）', desc: '先查本地库，命中引原文；没命中则：天气→免费天气接口、政策/最新→联网搜索、常识闲聊→大模型直答' },
  { value: 'web', label: '联网', desc: '强制阿里云百炼联网搜索再整理，答案附来源链接；失败自动降级为模型知识并标注' }
]
const asModeDesc = computed(() => asModeOptions.find((m) => m.value === asMode.value)?.desc || '')
const asExamples = [
  '东莞今天天气怎么样',
  '讲个笑话',
  '2026年东莞人才补贴最新政策是什么',
  '什么是 RAG？'
]

function stopTyping() {
  if (typingTimer) {
    clearInterval(typingTimer)
    typingTimer = null
  }
  asTyping.value = false
}

function scrollMessagesBottom() {
  nextTick(() => {
    const el = asMessagesEl.value
    if (el) el.scrollTop = el.scrollHeight
  })
}

function formatSessionTime(t) {
  if (!t) return ''
  const s = String(t)
  return s.length >= 16 ? s.slice(5, 16).replace('T', ' ') : s
}

async function refreshSessions() {
  if (!token.value) {
    asSessions.value = []
    return
  }
  try {
    asSessions.value = await assistantSessions()
  } catch (e) {
    asSessions.value = []
  }
}

function newAssistantSession() {
  stopTyping()
  asSessionId.value = genSessionId()
  asMessages.value = []
  asQuestion.value = ''
}

async function switchSession(id) {
  if (!id || asBusy.value || asTyping.value || id === asSessionId.value) return
  stopTyping()
  asSessionId.value = id
  asMessages.value = []
  try {
    const rows = await assistantHistory(id)
    asMessages.value = (rows || []).flatMap((r) => {
      const list = []
      if (r.question) list.push({ role: 'user', content: r.question })
      if (r.answer) list.push({ role: 'assistant', content: r.answer, reply: null })
      return list
    })
  } catch (e) {
    asMessages.value.push({
      role: 'assistant',
      content: '加载历史记录失败：' + (e.response?.data?.msg || e.message || '未知错误'),
      reply: { route: 'error', routeLabel: '加载失败', notice: '', links: [], sources: [] }
    })
  }
  scrollMessagesBottom()
}

async function deleteSession(id, ev) {
  if (ev) ev.stopPropagation()
  if (!id || asBusy.value || asTyping.value) return
  if (!window.confirm('删除这个会话的全部问答记录？')) return
  try {
    await assistantDeleteSession(id)
    if (id === asSessionId.value) newAssistantSession()
    await refreshSessions()
  } catch (e) {
    window.alert('删除失败：' + (e.response?.data?.msg || e.message || '未知错误'))
  }
}

// B3b：新回答逐字显示（接口仍整段返回，仅前端做打字机效果；总时长约 0.4–1.8 秒）
function typeOut(msg) {
  const full = msg.content || ''
  if (!full) return
  stopTyping()
  msg.display = ''
  msg.typing = true
  asTyping.value = true
  const total = Math.min(1800, Math.max(400, full.length * 12))
  const step = Math.max(1, Math.ceil(full.length / (total / 24)))
  let shown = 0
  let tick = 0
  typingTimer = setInterval(() => {
    tick++
    shown = Math.min(full.length, shown + step)
    msg.display = full.slice(0, shown)
    if (shown >= full.length) {
      clearInterval(typingTimer)
      typingTimer = null
      msg.typing = false
      asTyping.value = false
    }
    if (tick % 5 === 0) scrollMessagesBottom()
  }, 24)
}

async function sendAssistant(text) {
  const q = (typeof text === 'string' ? text : asQuestion.value).trim()
  if (!q || asBusy.value || asTyping.value) return
  asQuestion.value = ''
  asMessages.value.push({ role: 'user', content: q })
  scrollMessagesBottom()
  asBusy.value = true
  try {
    const res = await assistantChat({ sessionId: asSessionId.value, question: q, mode: asMode.value })
    asMessages.value.push({ role: 'assistant', content: res.answer || '', reply: res })
    // 取数组里的响应式代理对象再逐字更新，直接改局部原始对象不会触发 Vue 重渲染
    const msg = asMessages.value[asMessages.value.length - 1]
    asBusy.value = false
    typeOut(msg)       // 逐字显示；结束后 asTyping 自动变回 false
    refreshSessions()  // 侧栏同步新会话/轮数
  } catch (e) {
    asMessages.value.push({
      role: 'assistant',
      content: '请求失败：' + (e.response?.data?.msg || e.message || '未知错误'),
      reply: { route: 'error', routeLabel: '调用失败', notice: '', links: [], sources: [] }
    })
  } finally {
    asBusy.value = false
    scrollMessagesBottom()
  }
}
function routeTagClass(route) {
  return {
    'tag-local': route === 'local',
    'tag-model': route === 'model',
    'tag-weather': route === 'weather',
    'tag-web': route === 'web',
    'tag-error': route === 'error'
  }
}
// 助手回答里的 **加粗** 简单渲染成 <strong>（先转义 HTML，避免注入）
function prettyText(text) {
  const safe = (text || '').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
  return safe.replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>')
}

watch(viewTab, (tab) => {
  if (tab === 'assistant') {
    refreshSessions()
    scrollMessagesBottom()
  }
})

onMounted(() => {
  window.addEventListener('auth-expired', onAuthExpired)
  if (token.value) {
    refreshDocs()
    checkHealth()
    refreshCacheInfo()
    loadEvalLatest(true)
    loadEvalHistory()
    resumeEvalIfRunning()
    refreshSessions()
  }
})

onBeforeUnmount(() => {
  stopTyping()
  stopEvalPolling()
  window.removeEventListener('auth-expired', onAuthExpired)
})
</script>

<template>
  <div class="app">
    <!-- 未登录：登录 / 注册页 -->
    <div class="auth-page" v-if="!token">
      <div class="auth-card">
        <div class="auth-brand">
          <h1>政策智能问答系统</h1>
          <p>基于 RAG 的双线路对比实验 · SpringBoot3 + Qdrant</p>
        </div>
        <div class="auth-tabs" role="tablist" aria-label="登录或注册">
          <button
            :class="{ active: authMode === 'login' }"
            @click="switchAuthMode('login')"
            role="tab"
            :aria-selected="authMode === 'login'"
          >登录</button>
          <button
            :class="{ active: authMode === 'register' }"
            @click="switchAuthMode('register')"
            role="tab"
            :aria-selected="authMode === 'register'"
          >注册</button>
        </div>

        <label class="field-label" for="auth-user">用户名</label>
        <input
          id="auth-user"
          v-model.trim="authForm.username"
          class="auth-input"
          type="text"
          placeholder="3-20 位字母、数字或下划线"
          autocomplete="username"
        />

        <label class="field-label" for="auth-pass">密码</label>
        <input
          id="auth-pass"
          v-model="authForm.password"
          class="auth-input"
          type="password"
          placeholder="6-32 位"
          :autocomplete="authMode === 'login' ? 'current-password' : 'new-password'"
          @keyup.enter="submitAuth"
        />

        <template v-if="authMode === 'register'">
          <label class="field-label" for="auth-pass2">确认密码</label>
          <input
            id="auth-pass2"
            v-model="authForm.confirm"
            class="auth-input"
            type="password"
            placeholder="再输一遍密码"
            autocomplete="new-password"
            @keyup.enter="submitAuth"
          />
        </template>

        <p class="auth-error">{{ authError || ' ' }}</p>
        <button class="primary" :disabled="authBusy" @click="submitAuth">
          {{ authBusy ? '请稍候…' : (authMode === 'login' ? '登录' : '注册并登录') }}
        </button>
        <p class="auth-tip">
          {{ authMode === 'login' ? '没有账号？点上方“注册”新建一个' : '注册成功后自动登录；密码只保存加密后的哈希' }}
        </p>
      </div>
    </div>

    <!-- 已登录：主界面（布局与改版前一致） -->
    <template v-else>
      <header class="topbar">
        <div class="title">
          <h1>政策智能问答系统</h1>
          <p>基于 RAG 的双线路对比实验 · SpringBoot3 + Qdrant</p>
        </div>
        <div class="top-right">
          <div class="switch" role="tablist" aria-label="线路切换">
            <button
              :class="['route-btn', { active: route === 'A' }]"
              @click="setRoute('A')"
              role="tab"
              :aria-selected="route === 'A'"
            >线路 A · 硅基流动</button>
            <button
              :class="['route-btn', { active: route === 'B' }]"
              @click="setRoute('B')"
              role="tab"
              :aria-selected="route === 'B'"
            >线路 B · Ollama 本地</button>
          </div>
          <div class="user-chip">
            <span class="user-name">{{ username || '已登录' }}</span>
            <button class="logout-btn" @click="logout">退出登录</button>
          </div>
        </div>
      </header>

      <!-- 功能页签（2026-12-23 新增）：政策问答（原功能，一行未改） / 智能助手（库外问题 AI 兜底） -->
      <div class="view-tabs" role="tablist" aria-label="功能页签">
        <button
          :class="['view-tab', { active: viewTab === 'policy' }]"
          @click="viewTab = 'policy'"
          role="tab"
          :aria-selected="viewTab === 'policy'"
        >政策问答（原功能）</button>
        <button
          :class="['view-tab', { active: viewTab === 'assistant' }]"
          @click="viewTab = 'assistant'"
          role="tab"
          :aria-selected="viewTab === 'assistant'"
        >智能助手<span class="tab-badge">AI</span></button>
      </div>

      <template v-if="viewTab === 'policy'">
      <main class="layout">
        <!-- 左侧：知识库 / 文档入库 -->
        <section class="panel kb">
          <h2>知识库</h2>
          <p class="hint">当前入库线路：<b>{{ route }}</b></p>

          <div class="ollama-state" v-if="route === 'B'">
            <span :class="['dot', ollamaOk === true ? 'ok' : (ollamaOk === false ? 'bad' : 'gray')]"></span>
            {{ ollamaOk === true ? 'Ollama 服务正常' : (ollamaOk === false ? 'Ollama 未启动，请先运行 ollama serve' : '检测中…') }}
          </div>

          <label class="field-label">粘贴政策文本入库</label>
          <textarea
            v-model="docText"
            class="doc-input"
            placeholder="在此粘贴政策文件内容，点击入库后即可基于该文档问答…"
            rows="8"
          ></textarea>
          <button class="primary" :disabled="busy" @click="ingestText">入库到线路 {{ route }}</button>

          <div class="divider"><span>或</span></div>

          <label class="field-label">上传 PDF（仅线路 A 支持）</label>
          <input type="file" accept="application/pdf" @change="onPdfChange" :disabled="busy" />

          <h3 class="sub">已入库文档（线路 A 记录）</h3>
          <ul class="doc-list">
            <li v-for="d in docs" :key="d.id">
              <span>{{ d.docName || ('文档 #' + d.id) }}</span>
              <span :class="['badge', d.status === 1 ? 'ok' : 'wait']">
                {{ d.status === 1 ? '已完成' : '处理中' }}
              </span>
            </li>
            <li v-if="docs.length === 0" class="empty">暂无文档</li>
          </ul>
        </section>

        <!-- 右侧：问答 -->
        <section class="panel chat">
          <h2>智能问答</h2>
          <p class="hint">基于已入库的政策文档回答，自动标注来源线路</p>

          <div class="qa-input">
            <textarea
              v-model="question"
              rows="3"
              placeholder="输入你关于政策的问题，例如：一次性补贴金额是多少？"
              @keydown.ctrl.enter="ask"
            ></textarea>
            <button class="primary ask-btn" :disabled="busy" @click="ask">
              {{ busy ? '处理中…' : '提问（线路 ' + route + '）' }}
            </button>
          </div>

          <div class="answer-box">
            <div class="answer-head">
              <span>回答</span>
              <span class="answer-tags">
                <span v-if="cacheHit !== null" :class="['tag', cacheHit ? 'tag-cache' : 'tag-miss']">
                  {{ cacheHit ? '缓存命中' : '未命中缓存' }} · {{ costMs }}ms
                </span>
                <span :class="['tag', route === 'A' ? 'tag-a' : 'tag-b']">线路 {{ route }}</span>
              </span>
            </div>
            <div class="answer-content">{{ answer || '（等待提问…）' }}</div>
          </div>

          <div class="status" :class="{ err: status.includes('失败') }">{{ status }}</div>

          <div class="cache-bar" v-if="cacheInfo">
            <span>
              Redis：{{ cacheInfo.available ? '正常' : '不可用（已降级直连）' }}
              · 缓存条数 {{ cacheInfo.cachedKeys }}
              · 本次启动命中 {{ cacheInfo.hit }} / 未命中 {{ cacheInfo.miss }}
              · TTL {{ cacheInfo.ttlMinutes }} 分钟
            </span>
            <button type="button" class="link-btn" @click="doClearCache">清空缓存</button>
          </div>
        </section>
      </main>

      <!-- ===== A/B 双链路评测可视化（2026-12-26 v2：40 题 + 多轮重复 + runId 归档） ===== -->
      <section class="panel eval-panel">
        <div class="eval-head">
          <div>
            <h2>A/B 双链路评测对比</h2>
            <p class="hint">同一份评测语料（8 篇文档）灌入 A/B 两库 → 40 道题（32 可答 + 8 应拒答）× 重复轮数；检索 = 问题向量化 + Qdrant top3，答案按关键要点自动判定，延迟仅统计成功样本；主表为各轮均值（± 总体标准差），可展开各轮明细与逐题稳定度，批次按 runId 归档</p>
          </div>
          <div class="eval-actions">
            <span class="eval-time" v-if="evalData && evalData.savedAt">{{ evalViewing ? '历史批次' : '数据时间' }}：{{ evalData.savedAt }}</span>
            <span class="eval-admin-note">跑批仅管理员</span>
            <label class="eval-rounds-label" title="多轮重复评测：每轮独立清缓存冷跑，结果取均值并给出标准差">
              重复轮数
              <select v-model.number="evalRounds" class="eval-rounds-select" :disabled="evalLoading || evalRunning">
                <option :value="1">1 轮（约 2~3 分钟）</option>
                <option :value="3">3 轮（约 6~8 分钟）</option>
                <option :value="5">5 轮（约 10~15 分钟）</option>
              </select>
            </label>
            <button class="ghost-btn" :disabled="evalLoading || evalRunning" @click="loadEvalLatest()">
              {{ evalLoading ? '读取中…' : '刷新数据' }}
            </button>
            <button class="eval-run-btn" :disabled="evalLoading || evalRunning" @click="runEval">
              {{ evalRunning ? '评估中，请稍候…' : '重新跑评估' }}
            </button>
          </div>
        </div>
        <p class="eval-status" v-if="evalStatus">{{ evalStatus }}</p>

        <!-- 归档批次列表（eval_history/）：点一条查看该次完整结果 -->
        <div class="eval-history" v-if="evalHistoryList.length || evalViewing">
          <div class="eval-history-head">
            <span class="eval-history-title">结果归档（eval_history/，最近 {{ evalHistoryList.length }} 条）</span>
            <button class="link-btn" :disabled="evalRunning || evalLoading" @click="loadEvalHistory()">刷新归档</button>
            <button class="link-btn" v-if="evalViewing" :disabled="evalRunning || evalLoading" @click="viewEvalLatest()">回到最新结果</button>
          </div>
          <div class="eval-history-list">
            <button
              v-for="h in evalHistoryList"
              :key="h.runId"
              type="button"
              :class="['eval-hist-item', { active: evalViewing === h.runId }]"
              :disabled="evalRunning || evalLoading"
              @click="viewEvalHistory(h.runId)"
            >
              <b>{{ h.savedAt || h.runId }}</b>
              <span>{{ h.runId }} · {{ h.rounds || 1 }} 轮</span>
              <span>A 正确率 {{ pct(h.summary?.lineA?.answerAccuracy) }} · B {{ pct(h.summary?.lineB?.answerAccuracy) }}</span>
              <span>B 拒答 {{ pct(h.summary?.lineB?.refusalRate) }} · A {{ msText(h.summary?.lineA?.avgTotalMs) }} / B {{ msText(h.summary?.lineB?.avgTotalMs) }}</span>
            </button>
          </div>
        </div>

        <!-- 旧版 6 题人工口径：不和新口径混算，提示重跑 -->
        <div v-if="evalLegacy" class="eval-empty">
          当前结果文件是旧版 6 题人工打分口径（formatVersion={{ evalData.formatVersion ?? 1 }}，不含 Recall@3 / 拒答率 / P95）。
          请管理员点击「重新跑评估」按新口径（40 题：32 可答 + 8 应拒答）重跑后再查看。
        </div>

        <template v-else-if="evalRows.length && evalSummary">
          <div class="eval-dataset-line">
            <span>评测集：{{ evalDataset?.name || '政策问答 RAG A/B 评测集' }}（v{{ evalDataset?.version || '1.0' }}）</span>
            <span>题目：{{ evalDataset?.questionCount }} 道 = 可答 {{ evalDataset?.answerableCount }} + 应拒答 {{ evalDataset?.unanswerableCount }}</span>
            <span>语料：{{ evalDataset?.documentCount }} 篇（A/B 同一份）</span>
            <span v-if="evalData?.runId">批次：{{ evalData.runId }} · {{ evalRoundsN }} 轮{{ evalData.durationMs ? ' · 总耗时 ' + Math.round(evalData.durationMs / 1000) + 's' : '' }}</span>
            <span v-if="evalHasMulti" class="eval-agg-note">主表数值 = {{ evalRoundsN }} 轮均值，± 为总体标准差</span>
          </div>

          <!-- 指标卡片 -->
          <div class="eval-kpis">
            <div class="kpi kpi-a">
              <span class="kpi-label">线路 A · 硅基流动（远程）{{ evalHasMulti ? ' · ' + evalRoundsN + ' 轮均值' : '' }}</span>
              <span class="kpi-value">{{ pct(evalLineA.answerAccuracy) }}<i>答案正确率</i></span>
              <span class="kpi-sub">Recall@3 {{ pct(evalLineA.recallAt3) }}<template v-if="evalHasMulti"> ± {{ stdPct(evalAggA, 'recallAt3') }}</template> · 应拒答拒答率 {{ pct(evalLineA.refusalRate) }} · 可答误拒 {{ pct(evalLineA.falseRefusalRate) }}</span>
            </div>
            <div class="kpi kpi-b">
              <span class="kpi-label">线路 B · Ollama（本地）{{ evalHasMulti ? ' · ' + evalRoundsN + ' 轮均值' : '' }}</span>
              <span class="kpi-value">{{ pct(evalLineB.answerAccuracy) }}<i>答案正确率</i></span>
              <span class="kpi-sub">Recall@3 {{ pct(evalLineB.recallAt3) }}<template v-if="evalHasMulti"> ± {{ stdPct(evalAggB, 'recallAt3') }}</template> · 应拒答拒答率 {{ pct(evalLineB.refusalRate) }}<template v-if="evalHasMulti"> ± {{ stdPct(evalAggB, 'refusalRate') }}</template> · 可答误拒 {{ pct(evalLineB.falseRefusalRate) }}</span>
            </div>
            <div class="kpi kpi-diff">
              <span class="kpi-label">延迟 P50（成功样本）{{ evalHasMulti ? ' · ' + evalRoundsN + ' 轮均值' : '' }}</span>
              <span class="kpi-value">{{ msText(evalLineA.p50TotalMs) }}<i>A 线</i></span>
              <span class="kpi-sub">A P95 {{ msText(evalLineA.p95TotalMs) }} · B P50 {{ msText(evalLineB.p50TotalMs) }} / P95 {{ msText(evalLineB.p95TotalMs) }}</span>
            </div>
            <div class="kpi">
              <span class="kpi-label">热缓存命中率（冷跑后复测）</span>
              <span class="kpi-value">{{ pct(evalLineA.warmCacheHitRate) }}<i>A 线</i></span>
              <span class="kpi-sub">B 线 {{ pct(evalLineB.warmCacheHitRate) }} · 评测前已清缓存（冷命中 {{ pct(evalLineA.coldCacheHitRate) }} / {{ pct(evalLineB.coldCacheHitRate) }}）</span>
            </div>
          </div>

          <!-- 指标对比表：一眼看清两线差异与口径 -->
          <table class="eval-metrics">
            <thead>
              <tr>
                <th>指标</th>
                <th class="col-a">线路 A（远程）</th>
                <th class="col-b">线路 B（本地）</th>
                <th>口径说明</th>
              </tr>
            </thead>
            <tbody>
              <tr>
                <td class="strong">Recall@3</td>
                <td>{{ pmPct(evalLineA.recallAt3, evalAggA, 'recallAt3') }}</td>
                <td>{{ pmPct(evalLineB.recallAt3, evalAggB, 'recallAt3') }}</td>
                <td>32 道可答题中，期望文档出现在检索 top3 的比例</td>
              </tr>
              <tr>
                <td class="strong">答案正确率</td>
                <td>{{ pmPct(evalLineA.answerAccuracy, evalAggA, 'answerAccuracy') }}</td>
                <td>{{ pmPct(evalLineB.answerAccuracy, evalAggB, 'answerAccuracy') }}</td>
                <td>可答题：未拒答且关键要点全部命中</td>
              </tr>
              <tr>
                <td class="strong">要点覆盖率</td>
                <td>{{ pmPct(evalLineA.factCoverage, evalAggA, 'factCoverage') }}</td>
                <td>{{ pmPct(evalLineB.factCoverage, evalAggB, 'factCoverage') }}</td>
                <td>可答题各关键要点组命中率的平均值（部分命中也会计入）</td>
              </tr>
              <tr>
                <td class="strong">正确拒答率</td>
                <td>{{ pmPct(evalLineA.refusalRate, evalAggA, 'refusalRate') }}</td>
                <td>{{ pmPct(evalLineB.refusalRate, evalAggB, 'refusalRate') }}</td>
                <td>8 道库外题中，模型明确拒答（不编造）的比例</td>
              </tr>
              <tr>
                <td class="strong">可答题误拒率</td>
                <td>{{ pmPct(evalLineA.falseRefusalRate, evalAggA, 'falseRefusalRate') }}</td>
                <td>{{ pmPct(evalLineB.falseRefusalRate, evalAggB, 'falseRefusalRate') }}</td>
                <td>库内可答题被误拒答的比例（越低越好）</td>
              </tr>
              <tr>
                <td class="strong">综合正确率</td>
                <td>{{ pmPct(evalLineA.overallAccuracy, evalAggA, 'overallAccuracy') }}</td>
                <td>{{ pmPct(evalLineB.overallAccuracy, evalAggB, 'overallAccuracy') }}</td>
                <td>（可答答对 + 应拒答正确拒答）÷ {{ evalSummary.questionCount }} 题</td>
              </tr>
              <tr>
                <td class="strong">平均总耗时</td>
                <td>{{ pmMs(evalLineA.avgTotalMs, evalAggA, 'avgTotalMs') }}</td>
                <td>{{ pmMs(evalLineB.avgTotalMs, evalAggB, 'avgTotalMs') }}</td>
                <td>A = 检索 {{ msText(evalLineA.avgSearchMs) }} + 生成 {{ msText(evalLineA.avgGenMs) }}；B = 检索 {{ msText(evalLineB.avgSearchMs) }} + 生成 {{ msText(evalLineB.avgGenMs) }}</td>
              </tr>
              <tr>
                <td class="strong">延迟 P50 / P95</td>
                <td>{{ pmMs(evalLineA.p50TotalMs, evalAggA, 'p50TotalMs') }} / {{ pmMs(evalLineA.p95TotalMs, evalAggA, 'p95TotalMs') }}</td>
                <td>{{ pmMs(evalLineB.p50TotalMs, evalAggB, 'p50TotalMs') }} / {{ pmMs(evalLineB.p95TotalMs, evalAggB, 'p95TotalMs') }}</td>
                <td>仅成功样本；最近秩法（nearest-rank）{{ evalHasMulti ? '；各轮 P95 先各自计算再取均值/标准差' : '' }}</td>
              </tr>
              <tr>
                <td class="strong">热缓存命中率</td>
                <td>{{ pct(evalLineA.warmCacheHitRate) }}（均 {{ msText(evalLineA.warmAvgCacheMs) }}）</td>
                <td>{{ pct(evalLineB.warmCacheHitRate) }}（均 {{ msText(evalLineB.warmAvgCacheMs) }}）</td>
                <td>冷跑后写缓存，再同题读回；不代表线上自然命中率</td>
              </tr>
              <tr>
                <td class="strong">错误数</td>
                <td>{{ evalLineA.errorCount }} / {{ evalSummary.questionCount }}</td>
                <td>{{ evalLineB.errorCount }} / {{ evalSummary.questionCount }}</td>
                <td>外部接口失败条数（错误样本不计入延迟，但按答错计入正确率）</td>
              </tr>
            </tbody>
          </table>

          <p class="eval-compare">
            综合对比：B 线平均总耗时为 A 线的 {{ ratioText(evalCmp.latencyRatioBOverA) }}{{ evalHasMulti ? '（各轮比值的均值）' : '' }}；
            正确率差（B − A）{{ deltaPct(evalCmp.accuracyDelta) }}，
            Recall@3 差 {{ deltaPct(evalCmp.recallDelta) }}，
            正确拒答率差 {{ deltaPct(evalCmp.refusalDelta) }}，
            P95 差 {{ deltaMs(evalCmp.p95DeltaMs) }}。
          </p>

          <!-- 多轮重复明细：各轮指标 + 均值±标准差 + 逐题稳定度 -->
          <details class="eval-details" v-if="evalHasMulti" open>
            <summary>多轮重复明细（{{ evalRoundsN }} 轮；主表为均值 ± 总体标准差，逐题表为最后一轮）</summary>
            <table class="eval-metrics eval-rounds-table">
              <thead>
                <tr>
                  <th>轮次</th>
                  <th class="col-a">A 正确率 / Recall@3</th>
                  <th class="col-b">B 正确率 / Recall@3</th>
                  <th class="col-a">A 拒答率</th>
                  <th class="col-b">B 拒答率</th>
                  <th>A 平均总耗时</th>
                  <th>B 平均总耗时</th>
                  <th>A / B P95 总耗时</th>
                  <th>错误 A / B</th>
                  <th>本轮耗时</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="p in evalPerRound" :key="'pr' + p.round">
                  <td class="strong">第 {{ p.round }} 轮</td>
                  <td>{{ pct(p.summary?.lineA?.answerAccuracy) }} / {{ pct(p.summary?.lineA?.recallAt3) }}</td>
                  <td>{{ pct(p.summary?.lineB?.answerAccuracy) }} / {{ pct(p.summary?.lineB?.recallAt3) }}</td>
                  <td>{{ pct(p.summary?.lineA?.refusalRate) }}</td>
                  <td>{{ pct(p.summary?.lineB?.refusalRate) }}</td>
                  <td>{{ msText(p.summary?.lineA?.avgTotalMs) }}</td>
                  <td>{{ msText(p.summary?.lineB?.avgTotalMs) }}</td>
                  <td>{{ msText(p.summary?.lineA?.p95TotalMs) }} / {{ msText(p.summary?.lineB?.p95TotalMs) }}</td>
                  <td>{{ p.summary?.lineA?.errorCount ?? '—' }} / {{ p.summary?.lineB?.errorCount ?? '—' }}</td>
                  <td>{{ p.durationMs != null ? Math.round(p.durationMs / 1000) + 's' : '—' }}</td>
                </tr>
                <tr class="eval-mean-row">
                  <td class="strong">{{ evalRoundsN }} 轮均值 ± 标准差</td>
                  <td>{{ pmPct(evalLineA.answerAccuracy, evalAggA, 'answerAccuracy') }} / {{ pmPct(evalLineA.recallAt3, evalAggA, 'recallAt3') }}</td>
                  <td>{{ pmPct(evalLineB.answerAccuracy, evalAggB, 'answerAccuracy') }} / {{ pmPct(evalLineB.recallAt3, evalAggB, 'recallAt3') }}</td>
                  <td>{{ pmPct(evalLineA.refusalRate, evalAggA, 'refusalRate') }}</td>
                  <td>{{ pmPct(evalLineB.refusalRate, evalAggB, 'refusalRate') }}</td>
                  <td>{{ pmMs(evalLineA.avgTotalMs, evalAggA, 'avgTotalMs') }}</td>
                  <td>{{ pmMs(evalLineB.avgTotalMs, evalAggB, 'avgTotalMs') }}</td>
                  <td>{{ pmMs(evalLineA.p95TotalMs, evalAggA, 'p95TotalMs') }} / {{ pmMs(evalLineB.p95TotalMs, evalAggB, 'p95TotalMs') }}</td>
                  <td>{{ evalLineA.errorCount }} / {{ evalLineB.errorCount }}</td>
                  <td>—</td>
                </tr>
              </tbody>
            </table>
            <p class="eval-stability-line">
              逐题多轮稳定度：{{ evalUnstable.length
                ? '有波动题 ' + evalUnstable.length + ' 道：' + evalUnstable.join('；')
                : '全部 ' + evalRows.length + ' 题在 A/B 两线的判定均 ' + evalRoundsN + ' 轮一致' }}
            </p>
            <p class="eval-foot" style="margin-top:6px">标准差按总体标准差（÷N）计算；主表与卡片为各轮均值；逐题明细表展示最后一轮（第 {{ evalRoundsN }} 轮）的答案与耗时，全部轮次见归档 JSON。</p>
          </details>

          <!-- 逐题耗时条形图（默认折叠，40 行不占满页面） -->
          <details class="eval-details">
            <summary>逐题耗时条形图（{{ evalRows.length }} 题；浅色 = 检索，深色 = 生成）</summary>
            <div class="eval-chart">
              <div class="chart-legend">
                <span><i class="lg lg-a-s"></i>线路 A 检索</span>
                <span><i class="lg lg-a-g"></i>线路 A 生成</span>
                <span><i class="lg lg-b-s"></i>线路 B 检索</span>
                <span><i class="lg lg-b-g"></i>线路 B 生成</span>
                <span class="chart-note">条长 = 总耗时，鼠标悬停看数值</span>
              </div>
              <div class="chart-row" v-for="r in evalRows" :key="'c' + r.idx">
                <div class="chart-q">{{ r.id }} · {{ r.question }}</div>
                <div class="chart-bars">
                  <div class="bar-line">
                    <div
                      class="bar"
                      :title="`线路 A：检索 ${r.a.search}ms + 生成 ${r.a.gen}ms = ${r.a.total}ms`"
                      :style="{ width: (r.a.total / evalMaxMs * 100) + '%' }"
                    >
                      <span class="seg seg-a-s" :style="{ width: (r.a.total ? r.a.search / r.a.total * 100 : 0) + '%' }"></span>
                      <span class="seg seg-a-g" :style="{ width: (r.a.total ? r.a.gen / r.a.total * 100 : 0) + '%' }"></span>
                    </div>
                    <span class="bar-val">A {{ r.a.total }}ms</span>
                  </div>
                  <div class="bar-line">
                    <div
                      class="bar"
                      :title="`线路 B：检索 ${r.b.search}ms + 生成 ${r.b.gen}ms = ${r.b.total}ms`"
                      :style="{ width: (r.b.total / evalMaxMs * 100) + '%' }"
                    >
                      <span class="seg seg-b-s" :style="{ width: (r.b.total ? r.b.search / r.b.total * 100 : 0) + '%' }"></span>
                      <span class="seg seg-b-g" :style="{ width: (r.b.total ? r.b.gen / r.b.total * 100 : 0) + '%' }"></span>
                    </div>
                    <span class="bar-val">B {{ r.b.total }}ms</span>
                  </div>
                </div>
                <span :class="['win-tag', r.a.total === r.b.total ? 'win-t' : (r.a.total < r.b.total ? 'win-a' : 'win-b')]">
                  {{ r.a.total === r.b.total ? '持平' : (r.a.total < r.b.total ? 'A 更快' : 'B 更快') }}
                </span>
              </div>
            </div>
          </details>

          <!-- 逐题明细表 -->
          <table class="eval-table">
            <thead>
              <tr>
                <th>题号 / 分类</th>
                <th>问题</th>
                <th>类型</th>
                <th>Recall@3<br>A / B</th>
                <th>判定 A</th>
                <th>判定 B</th>
                <th v-if="evalHasMulti">多轮答对<br>A · B</th>
                <th>A 总计</th>
                <th>B 总计</th>
                <th>答案</th>
              </tr>
            </thead>
            <tbody>
              <template v-for="r in evalRows" :key="'t' + r.idx">
                <tr>
                  <td><span class="q-id">{{ r.id }}</span><br><span class="q-cat">{{ r.category }}</span></td>
                  <td class="q-cell">{{ r.question }}</td>
                  <td>
                    <span :class="['type-tag', r.answerable ? 'tag-ans' : 'tag-refuse']">
                      {{ r.answerable ? '可答' : '应拒答' }}
                    </span>
                  </td>
                  <td>
                    <template v-if="r.answerable">{{ pct(r.a.recall) }} / {{ pct(r.b.recall) }}</template>
                    <template v-else>—</template>
                  </td>
                  <td><span :class="['judge', r.a.correct ? 'ok' : 'bad']">{{ r.a.correct ? '正确' : '错误' }}</span></td>
                  <td><span :class="['judge', r.b.correct ? 'ok' : 'bad']">{{ r.b.correct ? '正确' : '错误' }}</span></td>
                  <td v-if="evalHasMulti" class="stab-cell">
                    <template v-if="r.stab">
                      <span :class="r.stab.aCorrectRounds === evalRoundsN ? 'stab-ok' : 'stab-vary'">{{ r.stab.aCorrectRounds }}/{{ evalRoundsN }}</span>
                      ·
                      <span :class="r.stab.bCorrectRounds === evalRoundsN ? 'stab-ok' : 'stab-vary'">{{ r.stab.bCorrectRounds }}/{{ evalRoundsN }}</span>
                    </template>
                    <template v-else>—</template>
                  </td>
                  <td>{{ r.a.total }}ms</td>
                  <td>{{ r.b.total }}ms</td>
                  <td>
                    <button class="link-btn" @click="toggleEvalRow(r.idx)">
                      {{ evalOpen === r.idx ? '收起答案' : '对比答案' }}
                    </button>
                  </td>
                </tr>
                <tr v-if="evalOpen === r.idx" class="answer-row">
                  <td :colspan="evalHasMulti ? 10 : 9">
                    <p class="eval-ref">
                      期望文档：{{ r.expectedDocs.length ? r.expectedDocs.map(docLabel).join('、') : '—（应拒答）' }}
                      <template v-if="r.referenceAnswer">　｜　参考答案：{{ r.referenceAnswer }}</template>
                    </p>
                    <div class="ans-grid">
                      <div class="ans-box ans-a">
                        <b>
                          线路 A · {{ r.a.correct ? '判定正确' : '判定错误' }}
                          · 召回 {{ r.a.recalled.length ? r.a.recalled.map(docLabel).join('、') : '—' }}
                          · 要点 {{ pct(r.a.coverage) }} · {{ r.a.refused ? '已拒答' : '未拒答' }} · {{ r.a.total }}ms
                        </b>
                        <p v-if="!r.a.error">{{ r.a.answer || '（无输出）' }}</p>
                        <p v-else class="ans-err">调用失败：{{ r.a.error }}</p>
                      </div>
                      <div class="ans-box ans-b">
                        <b>
                          线路 B · {{ r.b.correct ? '判定正确' : '判定错误' }}
                          · 召回 {{ r.b.recalled.length ? r.b.recalled.map(docLabel).join('、') : '—' }}
                          · 要点 {{ pct(r.b.coverage) }} · {{ r.b.refused ? '已拒答' : '未拒答' }} · {{ r.b.total }}ms
                        </b>
                        <p v-if="!r.b.error">{{ r.b.answer || '（无输出）' }}</p>
                        <p v-else class="ans-err">调用失败：{{ r.b.error }}</p>
                      </div>
                    </div>
                  </td>
                </tr>
              </template>
            </tbody>
          </table>
          <p class="eval-foot">
            <template v-if="evalData.archive">归档：{{ evalData.archive }} / {{ evalData.archiveCsv || 'eval_history/run-xxxx.csv' }}（逐轮逐题 CSV 首列 round）　｜　</template>
            根目录 CSV：{{ evalData.csv || 'rag_eval_result.csv' }}（{{ evalHasMulti ? '最后一轮' : '' }}逐题明细；aCorrect / bCorrect 为自动判定，aScore / bScore 两列留空供人工抽检打分；延迟只统计成功样本）
          </p>
        </template>
        <div v-else class="eval-empty">
          还没有评估结果。请管理员点击右上角「重新跑评估」生成（默认 3 轮约 6~8 分钟，会重置两条线路的评测向量库与缓存，并按 runId 归档）。
        </div>
      </section>
      </template>

      <!-- ===== 智能助手（2026-12-23 新增）：库内 RAG + 库外 AI 兜底 ===== -->
      <template v-else>
        <section class="panel assistant-panel">
          <div class="as-head">
            <div>
              <h2>智能助手</h2>
              <p class="hint">库内政策走 RAG 引原文；库外问题由 AI 兜底：常识直答、天气工具、政策/最新类联网搜索（阿里云百炼）</p>
            </div>
            <button class="ghost-btn" @click="newAssistantSession">新建会话</button>
          </div>

          <div class="mode-row">
            <span class="mode-label">回答模式</span>
            <div class="mode-switch" role="tablist" aria-label="回答模式">
              <button
                v-for="m in asModeOptions"
                :key="m.value"
                :class="['mode-btn', { active: asMode === m.value }]"
                @click="asMode = m.value"
                role="tab"
                :aria-selected="asMode === m.value"
              >{{ m.label }}</button>
            </div>
            <span class="mode-desc">{{ asModeDesc }}</span>
          </div>

          <div class="as-layout">
            <aside class="as-sessions" aria-label="历史会话">
              <div class="as-sessions-head">
                <span>历史会话</span>
                <button class="link-btn" type="button" :disabled="asBusy || asTyping" @click="refreshSessions">刷新</button>
              </div>
              <p v-if="!asSessions.length" class="as-sessions-empty">暂无历史会话，提问后自动保存到左侧</p>
              <div
                v-for="s in asSessions"
                :key="s.sessionId"
                :class="['as-session', { active: s.sessionId === asSessionId }]"
                role="button"
                tabindex="0"
                @click="switchSession(s.sessionId)"
                @keydown.enter="switchSession(s.sessionId)"
              >
                <div class="as-session-title" :title="s.title">{{ s.title || '（无标题）' }}</div>
                <div class="as-session-meta">
                  <span>{{ s.turns }} 轮 · {{ formatSessionTime(s.lastTime) }}</span>
                  <button class="session-del" type="button" title="删除会话" :disabled="asBusy || asTyping" @click="deleteSession(s.sessionId, $event)">删</button>
                </div>
              </div>
            </aside>

            <div class="as-main">
              <div class="as-messages" ref="asMessagesEl">
                <div v-if="!asMessages.length" class="as-empty">
                  <p>直接用大白话提问即可，下面几个例子可以直接点：</p>
                  <div class="as-examples">
                    <button v-for="(eg, i) in asExamples" :key="i" class="example-chip" :disabled="asBusy || asTyping" @click="sendAssistant(eg)">{{ eg }}</button>
                  </div>
                  <p class="as-empty-tip">同一个问题切「仅本地 / 自动 / 联网」对比，可以直观看到库内引用原文与库外 AI 兜底的区别；左侧可切换、删除历史会话。</p>
                </div>

                <div v-for="(m, i) in asMessages" :key="i" :class="['msg', m.role]">
                  <div class="msg-role">{{ m.role === 'user' ? '我' : '助手' }}</div>
                  <div class="msg-body">
                    <div class="msg-text" v-if="m.role === 'assistant'" v-html="prettyText(m.display != null ? m.display : m.content)"></div>
                    <div class="msg-text" v-else>{{ m.content }}</div>
                    <span v-if="m.role === 'assistant' && m.typing" class="typing-caret" aria-hidden="true"></span>
                    <template v-if="m.role === 'assistant' && m.reply">
                      <div class="msg-tags">
                        <span :class="['tag', routeTagClass(m.reply.route)]">{{ m.reply.routeLabel }}</span>
                        <span v-if="m.reply.cacheHit" class="tag tag-cache">缓存命中 · {{ m.reply.costMs }}ms</span>
                        <span v-else class="tag tag-miss">{{ m.reply.costMs }}ms</span>
                        <span v-if="m.reply.degraded" class="tag tag-warn">已降级</span>
                      </div>
                      <div class="msg-notice" v-if="m.reply.notice">{{ m.reply.notice }}</div>
                      <div class="msg-sources" v-if="m.reply.sources && m.reply.sources.length">
                        <span
                          v-for="(s, j) in m.reply.sources"
                          :key="j"
                          class="src-chip"
                          :title="s.snippet"
                        >{{ s.title }}<template v-if="s.score !== null && s.score !== undefined"> · 相似度 {{ s.score }}</template></span>
                      </div>
                      <ol class="msg-links" v-if="m.reply.links && m.reply.links.length">
                        <li v-for="(l, j) in m.reply.links" :key="j">
                          <a :href="l.url" target="_blank" rel="noopener noreferrer">{{ l.title || l.url }}</a>
                          <span class="link-site" v-if="l.site"> · {{ l.site }}</span>
                        </li>
                      </ol>
                    </template>
                  </div>
                </div>

                <div v-if="asBusy" class="msg assistant">
                  <div class="msg-role">助手</div>
                  <div class="msg-body"><div class="msg-text loading">思考中…（自动模式会先查本地政策库，再决定是否联网）</div></div>
                </div>
              </div>

              <div class="qa-input as-input">
                <textarea
                  v-model="asQuestion"
                  rows="3"
                  placeholder="输入任何问题：政策入库文档里的可以问，没入库的也可以问（天气、常识、最新政策…）；Ctrl+Enter 发送"
                  @keydown.ctrl.enter="sendAssistant()"
                ></textarea>
                <button class="primary ask-btn" :disabled="asBusy || asTyping" @click="sendAssistant()">
                  {{ asBusy ? '处理中…' : (asTyping ? '输出中…' : '发送（' + asModeOptions.find((m) => m.value === asMode)?.label + '）') }}
                </button>
              </div>
              <p class="as-foot">
                当前会话：{{ asSessionId }} · 自动/联网模式携带最近 3 轮上下文；仅本地为严格 RAG（不含上下文）；回答自动保存在左侧历史会话
              </p>
            </div>
          </div>
        </section>
      </template>
    </template>
  </div>
</template>

<style scoped>
/* ===== 红金主题（2026-12-17 改版）：红 = 线路 A，金 = 线路 B ===== */
.app { max-width: 1200px; margin: 0 auto; padding: 24px 20px 48px; }
.topbar { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 16px; margin-bottom: 24px; }
.title h1 { margin: 0; font-size: 26px; color: #fff; letter-spacing: .5px; text-shadow: 0 2px 10px rgba(30, 0, 0, .35); }
.title p { margin: 6px 0 0; color: rgba(255, 255, 255, .78); font-size: 13px; }
.top-right { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.switch { display: flex; border: 1px solid rgba(255, 255, 255, .55); border-radius: 10px; overflow: hidden; background: #fff; box-shadow: 0 6px 18px rgba(30, 0, 0, .28); }
.route-btn { padding: 10px 18px; border: none; background: transparent; cursor: pointer; font-size: 14px; color: #7a1420; }
.route-btn + .route-btn { border-left: 1px solid #f0dcdc; }
.route-btn.active { color: #fff; font-weight: 600; }
.route-btn.active:first-child { background: #C8102E; }  /* 线路 A = 红 */
.route-btn.active:last-child { background: #A16207; }   /* 线路 B = 金 */
.user-chip { display: flex; align-items: center; gap: 8px; padding: 5px 6px 5px 12px; border-radius: 10px; background: rgba(255, 255, 255, .12); border: 1px solid rgba(255, 255, 255, .38); color: #fff; font-size: 13px; }
.user-name { max-width: 110px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.logout-btn { border: none; border-radius: 7px; padding: 5px 10px; font-size: 12px; font-weight: 600; cursor: pointer; background: #fff; color: #7a1420; }
.logout-btn:hover { background: #FFE9E4; }
.layout { display: grid; grid-template-columns: 360px 1fr; gap: 20px; align-items: start; }
.panel { background: #FFF9F7; border: 1px solid rgba(255, 255, 255, .6); border-radius: 16px; padding: 22px; box-shadow: 0 18px 42px rgba(25, 2, 2, .34); }
.panel h2 { margin: 0 0 4px; font-size: 18px; color: #7a1420; }
.hint { margin: 0 0 16px; color: #9a7a7a; font-size: 12px; }
.field-label { display: block; margin: 14px 0 6px; font-size: 13px; font-weight: 600; color: #6b3a3a; }
.doc-input, .qa-input textarea { width: 100%; box-sizing: border-box; border: 1px solid #e6c9c9; border-radius: 8px; padding: 10px; font-size: 14px; font-family: inherit; resize: vertical; background: #fff; color: #2b1b1b; }
.doc-input:focus, .qa-input textarea:focus { outline: 2px solid rgba(200, 16, 46, .18); border-color: #C8102E; }
button.primary { width: 100%; margin-top: 10px; padding: 11px; border: none; border-radius: 8px; background: #C8102E; color: #fff; font-size: 14px; font-weight: 600; cursor: pointer; transition: background .15s; }
button.primary:hover { background: #A00E24; }
button.primary:disabled { background: #d8b4ba; cursor: not-allowed; }
.divider { text-align: center; margin: 18px 0 8px; color: #b9989b; font-size: 12px; position: relative; }
.divider::before, .divider::after { content: ''; position: absolute; top: 50%; width: 42%; height: 1px; background: #f0dcdc; }
.divider::before { left: 0; } .divider::after { right: 0; }
.sub { margin: 22px 0 8px; font-size: 14px; color: #7a1420; }
.doc-list { list-style: none; padding: 0; margin: 0; }
.doc-list li { display: flex; justify-content: space-between; align-items: center; padding: 8px 0; border-bottom: 1px solid #f7e9e7; font-size: 13px; color: #4a3232; }
.doc-list .empty { color: #bba3a3; justify-content: center; }
.badge { font-size: 11px; padding: 2px 8px; border-radius: 10px; }
.badge.ok { background: #E6F6EA; color: #187A3A; }
.badge.wait { background: #FDF0DE; color: #A15C0B; }
.ollama-state { margin-bottom: 12px; font-size: 13px; display: flex; align-items: center; gap: 8px; color: #5a3a3a; }
.dot { width: 9px; height: 9px; border-radius: 50%; display: inline-block; }
.dot.ok { background: #22c55e; } .dot.bad { background: #ef4444; } .dot.gray { background: #b9a5a5; }
.qa-input textarea { margin-bottom: 4px; }
.ask-btn { width: auto; padding: 10px 22px; }
.answer-box { margin-top: 20px; border: 1px solid #f0dcdc; border-radius: 10px; min-height: 180px; background: #FFFDFC; }
.answer-head { display: flex; justify-content: space-between; align-items: center; padding: 10px 14px; border-bottom: 1px solid #f0dcdc; font-size: 13px; font-weight: 600; color: #7a1420; background: #FDF3F1; border-radius: 10px 10px 0 0; }
.tag { font-size: 11px; padding: 3px 10px; border-radius: 10px; color: #fff; }
.tag-a { background: #C8102E; } .tag-b { background: #A16207; }
/* ===== Redis 缓存标记与统计条（2026-12-17 新增） ===== */
.answer-tags { display: inline-flex; align-items: center; gap: 8px; flex-wrap: wrap; justify-content: flex-end; }
.tag-cache { background: #15803d; } .tag-miss { background: #9a7a7a; }
.cache-bar { margin-top: 10px; display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; font-size: 12px; color: #8a6a6a; background: #FDF3F1; border: 1px dashed #e6c9c9; border-radius: 8px; padding: 8px 12px; }
.link-btn { border: none; background: transparent; color: #C8102E; font-size: 12px; font-weight: 600; cursor: pointer; text-decoration: underline; padding: 0; }
.link-btn:hover { color: #a00e24; }
.answer-content { padding: 16px; font-size: 14px; line-height: 1.8; white-space: pre-wrap; color: #2b1b1b; }
.status { margin-top: 12px; font-size: 12px; color: #8a6a6a; min-height: 18px; }
.status.err { color: #C8102E; font-weight: 600; }

/* ===== 登录 / 注册页（2026-12-17 新增） ===== */
.auth-page { min-height: calc(100vh - 72px); display: flex; align-items: center; justify-content: center; }
.auth-card { width: 100%; max-width: 420px; background: #FFF9F7; border: 1px solid rgba(255, 255, 255, .6); border-top: 4px solid #C8102E; border-radius: 16px; padding: 30px 30px 22px; box-shadow: 0 24px 60px rgba(20, 0, 0, .45); }
.auth-brand h1 { margin: 0; font-size: 22px; color: #7a1420; }
.auth-brand p { margin: 6px 0 20px; font-size: 12px; color: #9a7a7a; }
.auth-tabs { display: flex; background: #F3E3E1; border-radius: 9px; padding: 4px; margin-bottom: 6px; }
.auth-tabs button { flex: 1; padding: 8px 0; border: none; border-radius: 7px; background: transparent; font-size: 14px; color: #7a1420; cursor: pointer; }
.auth-tabs button.active { background: #C8102E; color: #fff; font-weight: 600; }
.auth-input { width: 100%; box-sizing: border-box; border: 1px solid #e6c9c9; border-radius: 8px; padding: 10px 12px; font-size: 14px; font-family: inherit; background: #fff; color: #2b1b1b; }
.auth-input:focus { outline: 2px solid rgba(200, 16, 46, .18); border-color: #C8102E; }
.auth-error { margin: 10px 0 0; color: #C8102E; font-size: 12px; min-height: 16px; }
.auth-tip { margin: 12px 0 0; font-size: 12px; color: #a58a8a; text-align: center; }

/* ===== A/B 评测可视化（2026-12-17 新增） ===== */
.eval-panel { margin-top: 20px; }
.eval-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; flex-wrap: wrap; }
.eval-actions { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.eval-time { font-size: 12px; color: #9a7a7a; }
.eval-admin-note { font-size: 11px; color: #7a1420; background: #FDF3F1; border: 1px solid #f0dcdc; border-radius: 8px; padding: 4px 8px; }
.eval-dataset-line { display: flex; gap: 14px; flex-wrap: wrap; margin-top: 14px; padding: 10px 12px; border-radius: 10px; background: #FFF9F7; border: 1px solid #f0dcdc; font-size: 12px; color: #7a1420; }
.eval-metrics { width: 100%; margin-top: 14px; border-collapse: collapse; font-size: 12px; color: #4a3232; }
.eval-metrics th { text-align: left; padding: 8px 6px; color: #7a1420; font-weight: 600; border-bottom: 2px solid #f0dcdc; white-space: nowrap; }
.eval-metrics td { padding: 8px 6px; border-bottom: 1px solid #f7e9e7; vertical-align: top; line-height: 1.6; }
.eval-metrics td.strong { font-weight: 700; color: #2b1b1b; white-space: nowrap; }
.eval-metrics .col-a { color: #A00E24; }
.eval-metrics .col-b { color: #8a5a06; }
.eval-compare { margin: 12px 0 0; font-size: 12px; color: #7a1420; line-height: 1.8; }
.eval-details { margin-top: 16px; border: 1px solid #f0dcdc; border-radius: 12px; background: #FFFDFC; padding: 10px 14px; }
.eval-details summary { cursor: pointer; font-size: 12px; color: #7a1420; font-weight: 600; }
.eval-details .eval-chart { margin-top: 10px; border: none; padding: 0; background: transparent; }
.q-id { font-size: 11px; font-weight: 700; color: #A00E24; }
.q-cat { font-size: 10px; color: #9a7a7a; white-space: nowrap; }
.type-tag { display: inline-block; padding: 1px 7px; border-radius: 8px; font-size: 10px; font-weight: 600; white-space: nowrap; }
.tag-ans { background: #FDE7EA; color: #A00E24; }
.tag-refuse { background: #F7ECCF; color: #7a4a06; }
.judge { font-size: 12px; font-weight: 700; white-space: nowrap; }
.judge.ok { color: #1a7f37; }
.judge.bad { color: #C8102E; }
.eval-ref { margin: 0 0 8px; font-size: 11px; line-height: 1.7; color: #8a6a6a; }
.ans-box p.ans-err { color: #C8102E; font-size: 12px; }
.ghost-btn { padding: 8px 14px; border-radius: 8px; border: 1px solid #e6c9c9; background: #fff; color: #7a1420; font-size: 13px; cursor: pointer; }
.ghost-btn:hover { background: #FDF3F1; }
.ghost-btn:disabled { opacity: .55; cursor: not-allowed; }
.eval-run-btn { padding: 8px 16px; border: none; border-radius: 8px; background: #C8102E; color: #fff; font-size: 13px; font-weight: 600; cursor: pointer; }
.eval-run-btn:hover { background: #A00E24; }
.eval-run-btn:disabled { background: #d8b4ba; cursor: not-allowed; }
.eval-status { margin: 10px 0 0; font-size: 12px; color: #8a6a6a; }
.eval-rounds-label { display: inline-flex; align-items: center; gap: 6px; font-size: 12px; color: #7a1420; white-space: nowrap; }
.eval-rounds-select { padding: 6px 8px; border: 1px solid #e7c9c9; border-radius: 8px; background: #fff; color: #5a1a24; font-size: 12px; outline: none; cursor: pointer; }
.eval-rounds-select:disabled { background: #f6eeee; color: #b9989b; cursor: not-allowed; }
.eval-history { margin-top: 12px; padding: 10px 12px; border: 1px dashed #ecd3d3; border-radius: 12px; background: #FFFBF9; }
.eval-history-head { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; font-size: 12px; color: #7a1420; }
.eval-history-title { font-weight: 600; }
.eval-history-list { display: flex; gap: 8px; flex-wrap: wrap; margin-top: 8px; max-height: 170px; overflow-y: auto; }
.eval-hist-item { display: flex; flex-direction: column; gap: 2px; text-align: left; padding: 7px 10px; border: 1px solid #ecd3d3; border-radius: 10px; background: #fff; color: #5a1a24; font-size: 11px; line-height: 1.5; cursor: pointer; }
.eval-hist-item:hover { border-color: #C8102E; background: #FFF6F4; }
.eval-hist-item.active { border-color: #C8102E; background: #FDECEA; box-shadow: 0 0 0 1px #C8102E inset; }
.eval-hist-item b { font-size: 12px; color: #3a1218; }
.eval-hist-item:disabled { opacity: .6; cursor: not-allowed; }
.eval-agg-note { color: #A00E24; font-weight: 600; }
.eval-rounds-table { margin-top: 10px; }
.eval-rounds-table .eval-mean-row td { background: #FFF6F4; border-top: 2px solid #f0dcdc; }
.eval-stability-line { margin: 10px 0 0; font-size: 12px; color: #7a1420; line-height: 1.7; }
.stab-cell { white-space: nowrap; font-weight: 600; }
.stab-ok { color: #1a7f37; }
.stab-vary { color: #C8102E; }
.eval-kpis { display: grid; grid-template-columns: repeat(4, 1fr); gap: 12px; margin-top: 16px; }
.kpi { display: flex; flex-direction: column; gap: 4px; padding: 12px 14px; border-radius: 12px; background: #FFFDFC; border: 1px solid #f0dcdc; border-top: 3px solid #d9c2c2; }
.kpi-a { border-top-color: #C8102E; }
.kpi-b { border-top-color: #A16207; }
.kpi-diff { border-top-color: #7a1420; background: #FDF3F1; }
.kpi-label { font-size: 12px; color: #8a6a6a; }
.kpi-value { font-size: 26px; font-weight: 700; color: #2b1b1b; line-height: 1.15; }
.kpi-value i { font-style: normal; font-size: 12px; font-weight: 500; margin-left: 3px; color: #8a6a6a; }
.kpi-sub { font-size: 11px; color: #9a7a7a; line-height: 1.5; }
.eval-chart { margin-top: 18px; border: 1px solid #f0dcdc; border-radius: 12px; padding: 14px 16px; background: #FFFDFC; }
.chart-legend { display: flex; gap: 14px; flex-wrap: wrap; align-items: center; font-size: 11px; color: #8a6a6a; margin-bottom: 10px; }
.chart-legend span { display: inline-flex; align-items: center; gap: 5px; }
.lg { width: 14px; height: 8px; border-radius: 2px; display: inline-block; }
.lg-a-s, .seg-a-s { background: #F0A3AE; }
.lg-a-g, .seg-a-g { background: #C8102E; }
.lg-b-s, .seg-b-s { background: #E5C77A; }
.lg-b-g, .seg-b-g { background: #A16207; }
.chart-note { margin-left: auto; color: #b9989b; }
.chart-row { display: grid; grid-template-columns: 210px 1fr 62px; gap: 12px; align-items: center; padding: 8px 0; border-top: 1px dashed #f3e2e0; }
.chart-q { font-size: 12px; color: #4a3232; line-height: 1.45; }
.chart-bars { display: flex; flex-direction: column; gap: 4px; min-width: 0; }
.bar-line { display: flex; align-items: center; gap: 8px; }
.bar { display: flex; height: 14px; border-radius: 4px; overflow: hidden; min-width: 4px; transition: width .3s; }
.bar-val { font-size: 11px; color: #6b3a3a; white-space: nowrap; }
.seg { display: block; height: 100%; }
.win-tag { font-size: 11px; text-align: center; padding: 2px 0; border-radius: 8px; font-weight: 600; }
.win-a { background: #FDE7EA; color: #A00E24; }
.win-b { background: #F7ECCF; color: #7a4a06; }
.win-t { background: #eeeeee; color: #666666; }
.eval-table { width: 100%; margin-top: 18px; border-collapse: collapse; font-size: 12px; color: #4a3232; }
.eval-table th { text-align: left; font-weight: 600; color: #7a1420; padding: 8px 6px; border-bottom: 2px solid #f0dcdc; white-space: nowrap; }
.eval-table td { padding: 9px 6px; border-bottom: 1px solid #f7e9e7; vertical-align: middle; }
.eval-table td.strong { font-weight: 700; color: #2b1b1b; }
.eval-table .q-cell { max-width: 210px; }
.answer-row td { background: #FFFDFC; }
.ans-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.ans-box { padding: 10px 12px; border-radius: 8px; border: 1px solid #f0dcdc; background: #fff; }
.ans-box b { font-size: 11px; }
.ans-a { border-left: 3px solid #C8102E; }
.ans-b { border-left: 3px solid #A16207; }
.ans-box p { margin: 6px 0 0; font-size: 12px; line-height: 1.7; white-space: pre-wrap; color: #2b1b1b; max-height: 220px; overflow: auto; }
.eval-foot { margin: 12px 0 0; font-size: 11px; color: #b9989b; }
.eval-empty { margin-top: 14px; padding: 26px; text-align: center; font-size: 13px; color: #9a7a7a; border: 1px dashed #e6c9c9; border-radius: 10px; background: #FFFDFC; }
@media (max-width: 900px) {
  .eval-kpis { grid-template-columns: repeat(2, 1fr); }
  .chart-row { grid-template-columns: 1fr; }
  .ans-grid { grid-template-columns: 1fr; }
}

/* ===== 智能助手（2026-12-23 新增）：沿用红金主题 ===== */
.view-tabs { display: flex; gap: 8px; margin: 0 0 18px; flex-wrap: wrap; }
.view-tab { position: relative; padding: 9px 20px; border-radius: 10px; border: 1px solid rgba(255, 255, 255, .5); background: rgba(255, 255, 255, .14); color: #fff; font-size: 14px; cursor: pointer; }
.view-tab:hover { background: rgba(255, 255, 255, .24); }
.view-tab.active { background: #FFF9F7; color: #7a1420; font-weight: 700; border-color: #FFF9F7; box-shadow: 0 8px 20px rgba(20, 0, 0, .28); }
.tab-badge { margin-left: 6px; padding: 1px 6px; border-radius: 8px; font-size: 10px; font-weight: 700; background: #C8102E; color: #fff; vertical-align: 1px; }
.view-tab.active .tab-badge { background: #C8102E; color: #fff; }
.assistant-panel { min-height: 420px; }
.as-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 14px; flex-wrap: wrap; }
.as-head .hint { margin-bottom: 10px; }
.mode-row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; padding: 12px 14px; border: 1px dashed #e6c9c9; border-radius: 10px; background: #FFFDFC; }
.mode-label { font-size: 13px; font-weight: 600; color: #6b3a3a; }
.mode-switch { display: flex; border: 1px solid #e6c9c9; border-radius: 9px; overflow: hidden; background: #fff; }
.mode-btn { padding: 7px 14px; border: none; background: transparent; color: #7a1420; font-size: 13px; cursor: pointer; }
.mode-btn + .mode-btn { border-left: 1px solid #f0dcdc; }
.mode-btn.active { background: #C8102E; color: #fff; font-weight: 600; }
.mode-desc { font-size: 12px; color: #8a6a6a; flex: 1; min-width: 220px; line-height: 1.5; }
.as-messages { margin-top: 14px; border: 1px solid #f0dcdc; border-radius: 12px; background: #FFFDFC; padding: 14px; max-height: 560px; overflow-y: auto; display: flex; flex-direction: column; gap: 14px; }
.as-empty { text-align: center; padding: 26px 12px; color: #8a6a6a; font-size: 13px; }
.as-empty p { margin: 0 0 12px; }
.as-empty-tip { margin-top: 14px !important; font-size: 12px; color: #b9989b; }
.as-examples { display: flex; gap: 8px; justify-content: center; flex-wrap: wrap; }
.example-chip { padding: 7px 12px; border-radius: 16px; border: 1px solid #f0d0d0; background: #fff; color: #7a1420; font-size: 12px; cursor: pointer; }
.example-chip:hover { background: #FDEFF0; border-color: #C8102E; }
.example-chip:disabled { opacity: .55; cursor: not-allowed; }
.msg { display: flex; gap: 10px; align-items: flex-start; }
.msg-role { flex: 0 0 40px; padding-top: 5px; font-size: 12px; font-weight: 600; color: #9a7a7a; text-align: right; }
.msg-body { flex: 1; min-width: 0; padding: 10px 12px; border-radius: 10px; background: #fff; border: 1px solid #f0dcdc; }
.msg.user .msg-body { background: #FDF3F1; }
.msg-text { font-size: 14px; line-height: 1.8; color: #2b1b1b; white-space: pre-wrap; word-break: break-word; }
.msg-text strong { color: #7a1420; font-weight: 700; }
.msg-text.loading { color: #9a7a7a; }
.msg-tags { margin-top: 8px; display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.tag-local { background: #15803d; }
.tag-model { background: #A16207; }
.tag-weather { background: #0f766e; }
.tag-web { background: #C8102E; }
.tag-error { background: #9a7a7a; }
.tag-warn { background: #B45309; }
.msg-notice { margin-top: 8px; font-size: 12px; line-height: 1.6; color: #b4232e; background: #FFF6F4; border: 1px dashed #f0c9c9; border-radius: 8px; padding: 6px 9px; }
.msg-sources { margin-top: 8px; display: flex; gap: 6px; flex-wrap: wrap; }
.src-chip { font-size: 11px; padding: 3px 9px; border-radius: 10px; background: #EAF6EE; color: #14633a; border: 1px solid #bfe3cd; cursor: help; max-width: 100%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.msg-links { margin: 8px 0 0; padding-left: 18px; font-size: 12px; line-height: 1.8; }
.msg-links li { color: #8a6a6a; }
.msg-links a { color: #C8102E; text-decoration: none; word-break: break-all; }
.msg-links a:hover { text-decoration: underline; }
.link-site { color: #a58a8a; }
.as-input { margin-top: 14px; }
.as-input textarea { margin-bottom: 4px; }
.as-foot { margin: 10px 0 0; font-size: 12px; color: #9a7a7a; }

/* ===== B3a 会话侧栏 + B3b 打字机（2026-12-23 新增） ===== */
.as-layout { margin-top: 14px; display: grid; grid-template-columns: 208px minmax(0, 1fr); gap: 14px; align-items: start; }
.as-sessions { border: 1px solid #f0dcdc; border-radius: 12px; background: #FFFDFC; padding: 10px; max-height: 664px; overflow-y: auto; }
.as-sessions-head { display: flex; justify-content: space-between; align-items: center; font-size: 12px; font-weight: 700; color: #7a1420; padding: 2px 4px 8px; }
.link-btn { border: none; background: transparent; color: #C8102E; font-size: 12px; cursor: pointer; padding: 0 2px; }
.link-btn:disabled { opacity: .45; cursor: not-allowed; }
.as-sessions-empty { margin: 6px 4px; font-size: 12px; line-height: 1.6; color: #b9989b; }
.as-session { padding: 8px 9px; border-radius: 9px; border: 1px solid transparent; cursor: pointer; margin-bottom: 6px; background: #fff; }
.as-session:hover { border-color: #f0d0d0; background: #FDEFF0; }
.as-session.active { border-color: #C8102E; background: #FDEFF0; box-shadow: inset 3px 0 0 #C8102E; }
.as-session-title { font-size: 12px; color: #2b1b1b; line-height: 1.5; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.as-session-meta { margin-top: 5px; display: flex; justify-content: space-between; align-items: center; gap: 4px; font-size: 11px; color: #9a7a7a; }
.session-del { border: none; background: transparent; color: #C8102E; font-size: 11px; cursor: pointer; padding: 1px 4px; border-radius: 5px; }
.session-del:hover { background: #FBD9DC; }
.session-del:disabled { opacity: .4; cursor: not-allowed; }
.as-main { min-width: 0; }
.as-layout .as-messages { margin-top: 0; }
.typing-caret { display: inline-block; width: 7px; height: 14px; margin-left: 2px; background: #C8102E; vertical-align: -2px; animation: caret-blink .9s steps(2, start) infinite; }
@keyframes caret-blink { to { visibility: hidden; } }

@media (max-width: 860px) {
  .as-layout { grid-template-columns: 1fr; }
  .as-sessions { max-height: 170px; }
}
@media (max-width: 720px) {
  .msg-role { flex-basis: 32px; }
  .mode-desc { min-width: 0; }
}
</style>
