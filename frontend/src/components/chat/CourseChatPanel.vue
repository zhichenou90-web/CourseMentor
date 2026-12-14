<script setup>
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Delete, Plus, Promotion, TopRight } from '@element-plus/icons-vue'
import http from '../../api/http'
import { formatDateTime, questionError } from '../../api/questions'
import { renderSafeMarkdown } from '../../utils/markdown'
import { copyCodeText, handleMarkdownCodeAction } from '../../utils/codeActions'
import { useAuthStore } from '../../stores/auth'
import UserAvatar from '../common/UserAvatar.vue'

const auth = useAuthStore()

const props = defineProps({
  courseId: { type: String, required: true },
  chapters: { type: Array, default: () => [] },
  forceReadOnly: { type: Boolean, default: false },
  compact: { type: Boolean, default: false },
  inlineCitationPreview: { type: Boolean, default: false }
})

const emit = defineEmits(['open-citation'])

const conversations = ref([])
const activeConvId = ref('')
const selectedConvIds = ref([])
const batchMode = ref(false)
const loadingConvs = ref(false)
const deletingConvs = ref(false)

const messages = ref([])
const nextBeforeSeq = ref(null)
const serverReadOnly = ref(false)
const loadingMsgs = ref(false)
const loadingOlder = ref(false)
const sending = ref(false)

const inputText = ref('')
const selectedChapterId = ref('')
const activePageFocus = ref(null)
const previewFigureUrl = ref('')
const expandedCode = ref(null)
const streamEl = ref(null)

let convReqSeq = 0
let msgReqSeq = 0
let convLoadPromise = null
let skipNextConvLoad = false

// 记录 AI 即时练习卡片的临时选中项与解析展开状态（不持久化为正式答题）
const practicePick = reactive({})
const revealAnswer = reactive({})

const isReadOnly = computed(() => props.forceReadOnly || serverReadOnly.value)

const outcomeTags = {
  ANSWERED: { label: '已作答', tone: 'success' },
  PARTIAL: { label: '部分结果', tone: 'warning' },
  NEEDS_CLARIFICATION: { label: '需补充说明', tone: 'info' },
  INSUFFICIENT_EVIDENCE: { label: '资料依据不足', tone: 'warning' },
  INSUFFICIENT_LEARNING_DATA: { label: '暂无学习记录', tone: 'info' }
}

const intentLabels = {
  course_qa: '课程答疑',
  wrong_review: '错题查询',
  learning_analysis: '学习分析',
  mixed_help: '学情+知识辅导',
  practice_generation: 'AI 即时练习',
  practice_review: '即时题点评',
  action_guidance: '功能引导',
  clarify: '范围澄清'
}

/** 构造经权限校验的回答引用资料流基础地址。 */
function citationStreamUrl(convId, cite) {
  return `/api/v1/me/courses/${props.courseId}/conversations/${convId}/citations/${cite.citationId}/preview`
}

/** 构造新标签页兜底跳转地址（PDF 附加页码锚点）。 */
function citationPdfUrl(convId, cite) {
  const base = citationStreamUrl(convId, cite)
  return (!cite.previewType || cite.previewType === 'PDF') ? `${base}#page=${cite.pdfPageFrom}` : base
}

/** 按资料格式生成引用卡片的来源位置描述（Markdown 展示小节标题，PDF 展示页码）。 */
function citationLocationText(cite) {
  const pType = cite.previewType || 'PDF'
  if (pType === 'MARKDOWN' || pType === 'TEXT') {
    const raw = String(cite.sectionTitle || '').trim()
    if (!raw) return '文档正文'
    const parts = raw.split(' / ').map(s => s.trim()).filter(Boolean)
    return parts.length > 1 ? parts.slice(-1)[0] : raw
  }
  if (pType === 'IMAGE') return '图片原件'
  const pageRange = cite.pdfPageTo !== cite.pdfPageFrom ? `${cite.pdfPageFrom}–${cite.pdfPageTo}` : `${cite.pdfPageFrom}`
  return `PDF 第 ${pageRange} 页`
}

/** 响应消息区代码块复制与展开弹窗操作。 */
function handleChatMarkdownClick(event) {
  void handleMarkdownCodeAction(event, payload => {
    expandedCode.value = payload
  })
}

/** 复制代码展开弹窗里的全部代码。 */
async function copyExpandedChatCode() {
  if (!expandedCode.value?.code) return
  if (await copyCodeText(expandedCode.value.code)) {
    ElMessage.success('已复制完整代码')
  }
}

/** 在课程空间内触发左侧页内阅读器直接跳转对应资料、页码与具体引用原句。 */
function openInlineCitation(convId, cite, badge = '') {
  emit('open-citation', {
    citation: cite,
    citationBadge: badge,
    conversationId: convId,
    previewUrl: citationStreamUrl(convId, cite),
    fallbackUrl: citationPdfUrl(convId, cite)
  })
}

/** 构造受权资料示意图裁片预览地址。 */
function figureAssetUrl(assetId) {
  return `/api/v1/courses/${props.courseId}/document-assets/${assetId}`
}

/** 切换历史会话批量选择模式，关闭时清空已勾选项。 */
function toggleBatchMode() {
  batchMode.value = !batchMode.value
  if (!batchMode.value) selectedConvIds.value = []
}

/** 将消息列表滚动至底部，方便查看最新回复。 */
async function scrollToBottom() {
  await nextTick()
  if (streamEl.value) {
    streamEl.value.scrollTop = streamEl.value.scrollHeight
  }
}

/** 判断消息流是否处于底部附近（避免打断用户主动向上翻阅历史）。 */
function isNearBottom() {
  const box = streamEl.value
  if (!box) return true
  return box.scrollHeight - box.scrollTop - box.clientHeight <= 120
}

/** 历史归档模式加载后定位到最近一次学生提问顶端，避免长回答强制沉底。 */
async function scrollAfterHistoryLoad() {
  await nextTick()
  const box = streamEl.value
  if (!box) return
  if (props.compact) {
    box.scrollTop = box.scrollHeight
    return
  }
  const studentRows = box.querySelectorAll('.msg-row.student')
  const lastStudent = studentRows.length ? studentRows[studentRows.length - 1] : null
  if (lastStudent) {
    box.scrollTop = Math.max(0, lastStudent.offsetTop - 16)
  } else {
    box.scrollTop = box.scrollHeight
  }
}

/** 加载当前课程的本人会话列表，避免与 activeConvId 监听器双发 /messages。 */
async function loadConversations(preferId = '', reloadMessages = true) {
  if (!props.courseId) return
  const seq = ++convReqSeq
  loadingConvs.value = true
  selectedConvIds.value = []
  const run = (async () => {
    try {
      const { data } = await http.get(`/me/courses/${props.courseId}/conversations`, { params: { page: 1, pageSize: 50 } })
      if (seq !== convReqSeq) return
      conversations.value = data.data.items || []
      const prevActive = activeConvId.value
      let nextActive = prevActive
      if (preferId && conversations.value.some(c => c.conversationId === preferId)) {
        nextActive = preferId
      } else if (!conversations.value.some(c => c.conversationId === prevActive)) {
        nextActive = conversations.value[0]?.conversationId || ''
      }
      if (!reloadMessages && nextActive !== prevActive) {
        skipNextConvLoad = true
      }
      activeConvId.value = nextActive
      if (nextActive && nextActive === prevActive && reloadMessages) {
        await loadMessages(nextActive, false)
      } else if (!nextActive) {
        messages.value = []
        nextBeforeSeq.value = null
      }
    } catch (err) {
      if (seq === convReqSeq) ElMessage.error(questionError(err, '加载会话列表失败'))
    } finally {
      if (seq === convReqSeq) loadingConvs.value = false
    }
  })()
  convLoadPromise = run
  try {
    await run
  } finally {
    if (convLoadPromise === run) convLoadPromise = null
  }
}

/** 读取指定会话的历史消息（appendOlder=true 时向前分页拼接更早原文，带请求序号防覆盖）。 */
async function loadMessages(convId, appendOlder) {
  if (!convId) return
  const seq = ++msgReqSeq
  if (appendOlder) loadingOlder.value = true
  else loadingMsgs.value = true
  try {
    const params = { limit: 20 }
    if (appendOlder && nextBeforeSeq.value) params.beforeSeq = nextBeforeSeq.value
    const { data } = await http.get(`/me/courses/${props.courseId}/conversations/${convId}/messages`, { params })
    if (seq !== msgReqSeq) return
    serverReadOnly.value = Boolean(data.data.readOnly)
    nextBeforeSeq.value = data.data.nextBeforeSeq
    if (appendOlder) {
      messages.value = [...(data.data.items || []), ...messages.value]
    } else {
      messages.value = data.data.items || []
      await scrollAfterHistoryLoad()
    }
    return true
  } catch (err) {
    if (seq === msgReqSeq) ElMessage.error(questionError(err, '加载会话消息失败'))
    return false
  } finally {
    if (seq === msgReqSeq) {
      loadingMsgs.value = false
      loadingOlder.value = false
    }
  }
}

/** 在当前已发布课程中新建会话并切换到该会话。 */
async function createConversation() {
  if (isReadOnly.value) return
  try {
    const { data } = await http.post(
      `/me/courses/${props.courseId}/conversations`,
      { title: '新课程对话' },
      { headers: { 'Idempotency-Key': crypto.randomUUID() } }
    )
    const created = data.data
    await loadConversations(created.conversationId)
  } catch (err) {
    ElMessage.error(questionError(err, '新建会话失败'))
  }
}

/** 单选删除本人会话（截断超长标题避免确认弹窗溢出，且不影响已保存的正式答题、错题和学习计划）。 */
async function deleteOne(conv) {
  const rawTitle = String(conv.title || '该会话')
  const safeTitle = rawTitle.length > 24 ? `${rawTitle.slice(0, 24)}…` : rawTitle
  try {
    await ElMessageBox.confirm(
      `确认删除会话「${safeTitle}」及其问答原文和即时练习记录？已保存的正式答题、错题与学习计划不受影响。`,
      '删除会话',
      { type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  deletingConvs.value = true
  try {
    await http.delete(`/me/courses/${props.courseId}/conversations/${conv.conversationId}`)
    ElMessage.success('会话已删除')
    await loadConversations()
  } catch (err) {
    ElMessage.error(questionError(err, '删除会话失败'))
  } finally {
    deletingConvs.value = false
  }
}

/** 多选批量删除本人同课程会话。 */
async function batchDelete() {
  if (!selectedConvIds.value.length) return
  try {
    await ElMessageBox.confirm(
      `确认批量删除已勾选的 ${selectedConvIds.value.length} 个会话？已保存的正式答题、错题与学习计划不受影响。`,
      '批量删除会话',
      { type: 'warning', confirmButtonText: '确认批量删除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  deletingConvs.value = true
  try {
    const { data } = await http.post(
      `/me/courses/${props.courseId}/conversation-deletions`,
      { conversationIds: selectedConvIds.value },
      { headers: { 'Idempotency-Key': crypto.randomUUID() } }
    )
    ElMessage.success(`已删除 ${data.data.deletedCount} 个会话`)
    batchMode.value = false
    await loadConversations()
  } catch (err) {
    ElMessage.error(questionError(err, '批量删除失败'))
  } finally {
    deletingConvs.value = false
  }
}

/** 解析单个 SSE 文本帧并回调对应事件处理器。 */
function dispatchSseFrame(rawFrame, handlers) {
  let eventName = 'message'
  const dataLines = []
  for (const line of rawFrame.split(/\r?\n/)) {
    if (!line || line.startsWith(':')) continue
    if (line.startsWith('event:')) {
      eventName = line.slice(6).trim()
    } else if (line.startsWith('data:')) {
      dataLines.push(line.slice(5).replace(/^ /, ''))
    }
  }
  if (!dataLines.length) return
  let parsed
  try {
    parsed = JSON.parse(dataLines.join('\n'))
  } catch {
    return
  }
  if (eventName === 'accepted') handlers.onAccepted?.(parsed)
  else if (eventName === 'status') handlers.onStatus?.(parsed)
  else if (eventName === 'delta') handlers.onDelta?.(parsed)
  else if (eventName === 'done') handlers.onDone?.(parsed)
  else if (eventName === 'error') handlers.onError?.(parsed)
}

/** 通过原生 fetch 消费后端 SSE 流式问答接口，实时吐出状态、正文增量与最终权威 TurnView。 */
async function streamTurnRequest(convId, payload, handlers) {
  const { data: csrfEnvelope } = await http.get('/auth/csrf')
  const csrfToken = csrfEnvelope?.data?.csrfToken || ''
  const response = await fetch(`/api/v1/me/courses/${props.courseId}/conversations/${convId}/turns/stream`, {
    method: 'POST',
    credentials: 'same-origin',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
      'X-CSRF-Token': csrfToken,
      'Idempotency-Key': crypto.randomUUID()
    },
    body: JSON.stringify(payload)
  })
  if (!response.ok) {
    let detail = 'AI 回复失败，请稍后重试'
    try {
      const problem = await response.json()
      if (problem?.detail) detail = problem.detail
    } catch {
      // 非 JSON 错误体沿用默认中文提示
    }
    throw new Error(detail)
  }
  if (!response.body) {
    throw new Error('浏览器未接收到流式响应正文')
  }
  const reader = response.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let buffer = ''
  let doneReceived = false
  let streamError = ''

  const wrappedHandlers = {
    ...handlers,
    onDone(turnView) {
      doneReceived = true
      handlers.onDone?.(turnView)
    },
    onError(errObj) {
      streamError = errObj?.detail || 'AI 流式回复中断，请稍后重试'
    }
  }

  while (true) {
    const { done, value } = await reader.read()
    if (done) break
    buffer += decoder.decode(value, { stream: true })
    const parts = buffer.split(/\r?\n\r?\n/)
    buffer = parts.pop() || ''
    for (const frame of parts) {
      if (frame.trim()) dispatchSseFrame(frame, wrappedHandlers)
      if (streamError) throw new Error(streamError)
    }
  }
  buffer += decoder.decode()
  if (buffer.trim()) {
    dispatchSseFrame(buffer, wrappedHandlers)
    if (streamError) throw new Error(streamError)
  }
  if (!doneReceived) {
    throw new Error('流式连接意外结束，请刷新核对或重试')
  }
}

/** 替换消息流中指定临时 ID 的占位条目。 */
function replaceMessageById(targetId, replacement) {
  const idx = messages.value.findIndex(item => item.messageId === targetId)
  if (idx !== -1) {
    messages.value.splice(idx, 1, replacement)
  } else {
    messages.value.push(replacement)
  }
}

/** 拦截问答输入框按键：按 Enter（不含 Shift）或 Ctrl+Enter 时触发发送并始终阻止纯空格插入换行。 */
function onComposerKeydown(event) {
  if (event.isComposing) return
  if (event.key === 'Enter' && (!event.shiftKey || event.ctrlKey)) {
    event.preventDefault()
    if (inputText.value.trim()) {
      void sendTurn()
    }
  }
}

/** 发送一轮流式课程提问：立刻清空输入框并将用户问题与 AI 流式占位气泡加入聊天区。 */
async function sendTurn(overridePayload = null) {
  if (isReadOnly.value || sending.value) return
  const text = (overridePayload?.text ?? inputText.value).trim()
  if (!text) return

  // 立即清空输入框与暂存的页级锁定上下文，并将用户问题与 AI 占位气泡推入聊天窗口
  const sentPageFocus = overridePayload ? null : (activePageFocus.value ? { ...activePageFocus.value } : null)
  if (!overridePayload) {
    inputText.value = ''
    activePageFocus.value = null
  }
  sending.value = true

  const tempUserId = `temp-user-${Date.now()}-${Math.random().toString(16).slice(2, 6)}`
  const tempAiId = `temp-ai-${Date.now()}-${Math.random().toString(16).slice(2, 6)}`
  const tempUser = reactive({
    messageId: tempUserId,
    speaker: 'STUDENT',
    content: text,
    createdAt: new Date().toISOString(),
    optimistic: true
  })
  const tempAi = reactive({
    messageId: tempAiId,
    speaker: 'ASSISTANT',
    content: '',
    createdAt: new Date().toISOString(),
    streaming: true,
    streamStage: '正在提交问题并准备课程会话…',
    citations: []
  })
  messages.value.push(tempUser, tempAi)
  await scrollToBottom()

  let userPersisted = false
  let acceptedUserMsgId = ''
  let targetConvId = ''
  try {
    if (convLoadPromise) await convLoadPromise
    if (!activeConvId.value) {
      const { data } = await http.post(
        `/me/courses/${props.courseId}/conversations`,
        { title: text.slice(0, 24) },
        { headers: { 'Idempotency-Key': crypto.randomUUID() } }
      )
      skipNextConvLoad = true
      activeConvId.value = data.data.conversationId
    }
    targetConvId = activeConvId.value
    const payload = {
      text,
      ...(!sentPageFocus && selectedChapterId.value ? { chapterId: selectedChapterId.value } : {}),
      ...(overridePayload?.practiceRef ? { practiceRef: overridePayload.practiceRef } : {}),
      ...(overridePayload?.selectedOptionKey ? { selectedOptionKey: overridePayload.selectedOptionKey } : {}),
      ...(sentPageFocus ? {
        pageFocus: {
          ...(sentPageFocus.documentId ? { documentId: String(sentPageFocus.documentId) } : {}),
          versionId: String(sentPageFocus.versionId),
          pdfPage: Number(sentPageFocus.pdfPage)
        }
      } : {})
    }

    let pendingScroll = false
    const scheduleFollowScroll = () => {
      if (pendingScroll || !isNearBottom()) return
      pendingScroll = true
      requestAnimationFrame(() => {
        pendingScroll = false
        if (streamEl.value) streamEl.value.scrollTop = streamEl.value.scrollHeight
      })
    }

    await streamTurnRequest(targetConvId, payload, {
      onAccepted(accepted) {
        if (accepted?.userMessage) {
          acceptedUserMsgId = String(accepted.userMessage.messageId || '')
          userPersisted = true
          if (activeConvId.value === targetConvId) {
            replaceMessageById(tempUserId, accepted.userMessage)
          }
        }
        tempAi.streamStage = '已收到问题，正在分析意图…'
      },
      onStatus(statusObj) {
        if (statusObj?.label) tempAi.streamStage = statusObj.label
        scheduleFollowScroll()
      },
      onDelta(deltaObj) {
        if (typeof deltaObj?.text === 'string' && deltaObj.text) {
          tempAi.streamStage = ''
          tempAi.content += deltaObj.text
          scheduleFollowScroll()
        }
      },
      onDone(turnView) {
        userPersisted = true
        if (activeConvId.value === targetConvId) {
          if (turnView?.userMessage) {
            replaceMessageById(acceptedOrTempId(turnView.userMessage.messageId, tempUserId), turnView.userMessage)
          }
          if (turnView?.assistantMessage) {
            replaceMessageById(tempAiId, turnView.assistantMessage)
          }
        }
      }
    })
    if (isNearBottom()) await scrollToBottom()
    await loadConversations(targetConvId, false)
  } catch (err) {
    // 失败后先向服务端权威历史接口回查同步，避免出现“气泡留在页面但刷新丢失”或“已保存回答却报错”的不一致
    let synced = false
    if (targetConvId && activeConvId.value === targetConvId) {
      synced = await loadMessages(targetConvId, false)
    }
    if (synced) {
      const userIdx = acceptedUserMsgId
        ? messages.value.findIndex(item => String(item.messageId) === acceptedUserMsgId)
        : -1
      const hasSavedReply = userIdx !== -1 && messages.value.slice(userIdx + 1).some(item => item.speaker === 'ASSISTANT')
      if (hasSavedReply) {
        ElMessage.warning('流式连接曾中断，已自动从历史记录同步完整回复')
        void loadConversations(targetConvId, false)
        return
      }
      if (userIdx === -1 && !overridePayload) {
        if (!inputText.value) inputText.value = text
        if (sentPageFocus && !activePageFocus.value) activePageFocus.value = sentPageFocus
      }
    } else {
      messages.value = messages.value.filter(
        item => item.messageId !== tempAiId && (userPersisted || item.messageId !== tempUserId)
      )
      if (!userPersisted && !overridePayload) {
        if (!inputText.value) inputText.value = text
        if (sentPageFocus && !activePageFocus.value) activePageFocus.value = sentPageFocus
      }
    }
    ElMessage.error(err?.response ? questionError(err, 'AI 回复失败，请稍后重试') : (err?.message || 'AI 回复失败，请稍后重试'))
  } finally {
    sending.value = false
  }
}

/** 返回已存在消息列表中应被权威 userMessage 替换的目标标识（优先匹配真实 ID，其次临时 ID）。 */
function acceptedOrTempId(realId, tempId) {
  if (messages.value.some(item => item.messageId === realId)) return realId
  return tempId
}

/** 供父组件（资料、知识点、练习、错题）一键带入上下文提问，支持传入页级锚点。 */
async function applyExternalPrompt(text, chapterId = '', autoSend = false, pageFocus = null) {
  if (isReadOnly.value) return
  activePageFocus.value = pageFocus ? { ...pageFocus } : null
  if (pageFocus) {
    selectedChapterId.value = ''
  } else if (chapterId) {
    selectedChapterId.value = String(chapterId)
  }
  inputText.value = text
  if (convLoadPromise) await convLoadPromise
  if (autoSend) {
    void sendTurn({ text })
  }
}

/** 提交聊天即时单选题的作答选项并请 AI 按同会话原题参考答案点评。 */
function submitPracticeChoice(msgId, pq) {
  const key = `${msgId}:${pq.questionNo}`
  const choice = practicePick[key]
  if (!choice) {
    ElMessage.warning('请先选择一个选项')
    return
  }
  void sendTurn({
    text: `针对第 ${pq.questionNo} 题，我选 ${choice}，请帮我核对并讲讲解析。`,
    practiceRef: { messageId: msgId, questionNo: pq.questionNo },
    selectedOptionKey: choice
  })
}

/** 基于同会话中已展示的 AI 即时题请求生成一道同类变式题。 */
function requestVariant(msgId, pq) {
  void sendTurn({
    text: `请按刚才第 ${pq.questionNo} 题的考点，帮我再出一道变式单选题。`,
    practiceRef: { messageId: msgId, questionNo: pq.questionNo }
  })
}

watch(() => props.courseId, () => {
  activeConvId.value = ''
  messages.value = []
  selectedChapterId.value = ''
  activePageFocus.value = null
  void loadConversations()
}, { immediate: true })

watch(activeConvId, next => {
  if (skipNextConvLoad) {
    skipNextConvLoad = false
    return
  }
  if (next) void loadMessages(next, false)
})

defineExpose({ applyExternalPrompt })
</script>

<template>
  <section :class="['chat-shell', { compact }]">
    <!-- 完整模式左侧会话栏 -->
    <aside v-if="!compact" class="conv-sidebar">
      <div class="side-head">
        <strong>课程会话 ({{ conversations.length }})</strong>
        <div class="side-head-actions">
          <el-button v-if="conversations.length" size="small" text @click="toggleBatchMode">
            {{ batchMode ? '完成' : '批量管理' }}
          </el-button>
          <el-button v-if="!isReadOnly" size="small" type="primary" :icon="Plus" @click="createConversation">新建</el-button>
        </div>
      </div>
      <div v-if="batchMode" class="batch-bar">
        <span>已选 {{ selectedConvIds.length }} 项</span>
        <el-button size="small" type="danger" :disabled="!selectedConvIds.length" :loading="deletingConvs" @click="batchDelete">
          批量删除
        </el-button>
      </div>
      <div v-loading="loadingConvs" class="conv-list">
        <el-empty v-if="!loadingConvs && !conversations.length" :image-size="44" description="暂无会话" />
        <el-checkbox-group v-else v-model="selectedConvIds" class="conv-group">
          <div
            v-for="c in conversations"
            :key="c.conversationId"
            :class="['conv-item', { active: c.conversationId === activeConvId }]"
          >
            <el-checkbox v-if="batchMode" :value="c.conversationId" @click.stop />
            <button type="button" class="conv-btn" @click="activeConvId = c.conversationId">
              <span class="conv-title">{{ c.title }}</span>
              <span class="conv-time">{{ formatDateTime(c.lastActivityAt) }}</span>
            </button>
            <el-button v-if="batchMode" link type="danger" size="small" :icon="Delete" @click.stop="deleteOne(c)" />
          </div>
        </el-checkbox-group>
      </div>
    </aside>

    <!-- 主对话区 -->
    <div class="chat-main">
      <!-- 紧凑分屏模式顶部会话切换条 -->
      <div v-if="compact" class="compact-conv-bar">
        <el-select
          v-model="activeConvId"
          size="small"
          placeholder="选择或新建本课会话"
          style="flex: 1; min-width: 0;"
        >
          <el-option
            v-for="c in conversations"
            :key="c.conversationId"
            :label="c.title"
            :value="c.conversationId"
          />
        </el-select>
        <el-button v-if="!isReadOnly" size="small" type="primary" plain :icon="Plus" @click="createConversation">新会话</el-button>
      </div>

      <el-alert
        v-if="isReadOnly"
        type="warning"
        :closable="false"
        show-icon
        class="ro-banner"
        title="当前课程已下架，仅支持只读回看本人既有对话原文，已禁止新建会话和继续提问。"
      />

      <div ref="streamEl" v-loading="loadingMsgs" class="msg-stream">
        <div v-if="nextBeforeSeq" class="load-more">
          <el-button size="small" plain :loading="loadingOlder" @click="loadMessages(activeConvId, true)">
            加载更早的历史原文
          </el-button>
        </div>

        <div v-if="!loadingMsgs && !messages.length" class="welcome-empty">
          <strong>课程专属 RAG 伴学已就绪</strong>
          <p>
            {{ isReadOnly
              ? '该会话暂无消息记录。'
              : '检索范围已锁定当前课程的有效切片（不跨课混检）。你可以提问概念、追问教材页码图解、查错题或让我出一道即时单选题。' }}
          </p>
        </div>

        <article
          v-for="m in messages"
          :key="m.messageId"
          :class="['msg-row', m.speaker === 'STUDENT' ? 'student' : 'assistant']"
        >
          <UserAvatar
            v-if="m.speaker === 'STUDENT'"
            :avatar-url="auth.user?.avatarUrl"
            :avatar-preset="auth.user?.avatarPreset"
            :display-name="auth.user?.displayName || '我'"
            :size="28"
            :rounded="8"
          />
          <div v-else class="msg-avatar">AI</div>
          <div class="msg-bubble">
            <header class="msg-meta">
              <strong>{{ m.speaker === 'STUDENT' ? (auth.user?.displayName || '我') : 'CourseMentor AI' }}</strong>
              <span v-if="m.intent && intentLabels[m.intent]" class="meta-text">· {{ intentLabels[m.intent] }}</span>
              <span
                v-if="m.outcome && outcomeTags[m.outcome]"
                :class="['meta-outcome', outcomeTags[m.outcome].tone]"
              >
                · {{ outcomeTags[m.outcome].label }}
              </span>
              <span class="time">{{ formatDateTime(m.createdAt) }}</span>
            </header>

            <div v-if="m.speaker === 'STUDENT'" class="student-text">{{ m.content }}</div>
            <template v-else>
              <div v-if="m.streaming && m.streamStage" class="streaming-stage" aria-live="polite">
                <span class="pulse-dot" />
                <span>{{ m.streamStage }}</span>
              </div>
              <div v-if="m.content" class="cm-markdown" v-html="renderSafeMarkdown(m.content)" @click="handleChatMarkdownClick" />
              <div v-if="m.streaming" class="streaming-tail" aria-live="polite">
                <span class="typing-cursor" />
                <span>{{ m.content ? '正在流式生成中…' : '等待 AI 首段响应…' }}</span>
              </div>
            </template>

            <div v-if="m.dataBasis" class="basis-bar">
              个人数据依据：本课程有效正式作答 <strong>{{ m.dataBasis.validAttempts }}</strong> 次
              <span v-if="m.dataBasis.knowledgePointIds?.length">（覆盖 {{ m.dataBasis.knowledgePointIds.length }} 个知识点）</span>
            </div>

            <!-- AI 聊天即时练习卡片 -->
            <div v-if="m.practiceQuestions?.length" class="practice-list">
              <div v-for="pq in m.practiceQuestions" :key="pq.questionNo" class="pq-card">
                <div class="pq-head">
                  <span class="pq-no">第 {{ pq.questionNo }} 题</span>
                  <span class="pq-note">AI 生成练习 · 不计入正式统计</span>
                  <span v-if="pq.citationIds?.length" class="pq-cite">依据：{{ pq.citationIds.join('、') }}</span>
                </div>
                <p class="pq-stem">{{ pq.stem }}</p>
                <el-radio-group
                  v-model="practicePick[`${m.messageId}:${pq.questionNo}`]"
                  :disabled="isReadOnly || sending"
                  class="pq-opts"
                >
                  <el-radio v-for="opt in pq.options" :key="opt.key" :value="opt.key" class="pq-opt-row">
                    <strong>{{ opt.key }}.</strong> {{ opt.text }}
                  </el-radio>
                </el-radio-group>
                <div class="pq-actions">
                  <el-button
                    v-if="!isReadOnly"
                    size="small"
                    type="primary"
                    :loading="sending"
                    @click="submitPracticeChoice(m.messageId, pq)"
                  >
                    提交选项请 AI 点评
                  </el-button>
                  <el-button
                    size="small"
                    @click="revealAnswer[`${m.messageId}:${pq.questionNo}`] = !revealAnswer[`${m.messageId}:${pq.questionNo}`]"
                  >
                    {{ revealAnswer[`${m.messageId}:${pq.questionNo}`] ? '隐藏参考解析' : '查看参考答案与解析' }}
                  </el-button>
                  <el-button
                    v-if="!isReadOnly"
                    size="small"
                    plain
                    :disabled="sending"
                    @click="requestVariant(m.messageId, pq)"
                  >
                    再出一道变式题
                  </el-button>
                </div>
                <div v-if="revealAnswer[`${m.messageId}:${pq.questionNo}`]" class="pq-exp">
                  <p><strong>参考答案：{{ pq.referenceOptionKey }}</strong></p>
                  <p>{{ pq.explanation }}</p>
                </div>
              </div>
            </div>

            <!-- 可核对课程资料来源与句级原文摘录卡片 -->
            <div v-if="m.citations?.length" class="cite-list">
              <div
                v-for="(c, cIdx) in m.citations"
                :key="c.citationId"
                :class="['cite-card', { clickable: c.canPreview && inlineCitationPreview }]"
                :title="c.canPreview && inlineCitationPreview ? '点击定位并高亮原文' : ''"
                @click="c.canPreview && inlineCitationPreview && openInlineCitation(activeConvId, c, `E${cIdx + 1}`)"
              >
                <div class="cite-head">
                  <div class="cite-head-main">
                    <span class="cite-badge">E{{ cIdx + 1 }}</span>
                    <strong class="cite-loc">{{ citationLocationText(c) }}</strong>
                    <span v-if="(!c.previewType || c.previewType === 'PDF') && c.printedPageLabel" class="cite-muted">
                      （书页 {{ c.printedPageLabel }}）
                    </span>
                  </div>
                  <div v-if="c.canPreview" class="cite-actions">
                    <a
                      :href="citationPdfUrl(activeConvId, c)"
                      target="_blank"
                      rel="noopener"
                      :class="inlineCitationPreview ? 'cite-ext' : 'cite-ext-text'"
                      :title="inlineCitationPreview ? '在新标签页打开原件' : ''"
                      @click.stop
                    >
                      <template v-if="inlineCitationPreview"><el-icon><TopRight /></el-icon></template>
                      <template v-else>{{ (!c.previewType || c.previewType === 'PDF') ? '打开原页 PDF →' : '打开原件 →' }}</template>
                    </a>
                  </div>
                  <span v-else class="cite-muted">预览受限</span>
                </div>

                <p v-if="c.canPreview && c.quoteText" class="cite-quote">
                  “{{ c.quoteText }}”
                </p>

                <div class="cite-source">
                  <span>来源：《{{ c.documentTitle }}》</span>
                  <span v-if="c.figureLabel">· {{ c.figureLabel }}</span>
                  <span v-if="!c.canPreview" class="cite-muted">（当前版本或预览权限已关闭）</span>
                </div>

                <img
                  v-if="c.canPreviewFigure && c.figureAssetId"
                  class="cite-fig"
                  :src="figureAssetUrl(c.figureAssetId)"
                  :alt="c.figureLabel || '引用示意图'"
                  @click.stop="previewFigureUrl = figureAssetUrl(c.figureAssetId)"
                />
              </div>
            </div>
          </div>
        </article>
      </div>

      <footer v-if="!isReadOnly" class="composer">
        <div class="composer-tools">
          <el-tag
            v-if="activePageFocus"
            type="primary"
            size="small"
            closable
            effect="light"
            @close="activePageFocus = null"
          >
            已锁定：第 {{ activePageFocus.pdfPage }} 页
          </el-tag>
          <el-select
            v-if="chapters.length"
            v-model="selectedChapterId"
            clearable
            size="small"
            placeholder="可选：限定当前章节线索"
            style="width: 190px;"
          >
            <el-option v-for="ch in chapters" :key="ch.chapterId" :label="ch.title" :value="String(ch.chapterId)" />
          </el-select>
          <div class="quick-prompts">
            <button type="button" class="q-chip" @click="inputText = '帮我分析一下这门课我最近的学习情况和错题'">查学情与错题</button>
            <button type="button" class="q-chip" @click="inputText = '请根据本课程资料给我出一道单选题'">出 AI 即时题</button>
          </div>
        </div>
        <div class="composer-row" @keydown.capture="onComposerKeydown">
          <el-input
            v-model="inputText"
            type="textarea"
            :rows="compact ? 2 : 3"
            maxlength="2000"
            show-word-limit
            :placeholder="sending ? 'AI 正在流式回答上方问题，请稍候…' : '输入课程问题（Enter 发送，Shift+Enter 换行）'"
            :disabled="sending"
          />
          <el-button type="primary" :icon="Promotion" :loading="sending" :disabled="!inputText.trim()" @click="sendTurn()">
            发送
          </el-button>
        </div>
        <p class="privacy-hint">仅发送当前课程提问、近期对话片段与早期会话摘要、必要的学情与错题摘要及课程资料证据至语言模型，不含密码及个人联系信息。</p>
      </footer>
    </div>

    <el-dialog v-if="previewFigureUrl" :model-value="true" title="资料引用示意图放大核对" width="min(92vw, 760px)" @close="previewFigureUrl = ''">
      <img :src="previewFigureUrl" alt="引用示意图原图" style="max-width: 100%; display: block; margin: 0 auto;" />
    </el-dialog>

    <el-dialog
      v-if="expandedCode"
      :model-value="true"
      :title="`代码核对（${expandedCode.lang}）`"
      width="min(96vw, 860px)"
      @close="expandedCode = null"
    >
      <pre class="expanded-code-pre"><code>{{ expandedCode.code }}</code></pre>
      <template #footer>
        <el-button @click="expandedCode = null">关闭</el-button>
        <el-button type="primary" @click="copyExpandedChatCode">复制全部代码</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.chat-shell {
  display: grid;
  grid-template-columns: 248px minmax(0, 1fr);
  gap: 14px;
  height: 100%;
  min-height: 540px;
}

.chat-shell.compact {
  grid-template-columns: minmax(0, 1fr);
  min-height: 0;
}

.conv-sidebar {
  background: var(--cm-surface-soft);
  border: 1px solid var(--cm-border);
  border-radius: 10px;
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-height: 0;
}

.side-head,
.batch-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  font-size: 13px;
}

.side-head strong {
  white-space: nowrap;
}

.side-head-actions {
  display: flex;
  align-items: center;
  gap: 4px;
}

.conv-list {
  flex: 1;
  overflow-y: auto;
}

.conv-group {
  display: grid;
  gap: 6px;
}

.conv-item {
  display: flex;
  align-items: center;
  gap: 7px;
  padding: 8px 9px;
  border: 1px solid var(--cm-border);
  border-radius: 8px;
  background: var(--cm-surface);
}

.conv-item.active {
  background: var(--cm-primary-soft);
  border-color: var(--cm-primary-border);
}

.conv-btn {
  flex: 1;
  min-width: 0;
  border: 0;
  background: transparent;
  text-align: left;
  cursor: pointer;
  display: grid;
  gap: 2px;
  padding: 0;
}

.conv-title {
  font-size: 12.8px;
  font-weight: 600;
  color: var(--cm-ink);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.conv-time {
  font-size: 11px;
  color: var(--cm-muted);
}

.chat-main {
  background: var(--cm-surface);
  border: 1px solid var(--cm-border);
  border-radius: 10px;
  display: flex;
  flex-direction: column;
  min-height: 0;
  overflow: hidden;
}

.chat-shell.compact .chat-main {
  border: 0;
  border-radius: 0;
}

.compact-conv-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 12px;
  border-bottom: 1px solid #f1f5f9;
  background: #ffffff;
}

.ro-banner {
  border-radius: 0;
}

.msg-stream {
  flex: 1;
  overflow-y: auto;
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 16px;
  background: #ffffff;
}

.load-more {
  text-align: center;
}

.welcome-empty {
  margin: auto 0;
  padding: 22px 18px;
  border-radius: 12px;
  background: #f8fafc;
  border: 1px dashed var(--cm-border-strong);
  text-align: center;
  color: var(--cm-ink-2);
}

.welcome-empty strong {
  display: block;
  margin-bottom: 6px;
  color: var(--cm-primary);
}

.welcome-empty p {
  margin: 0;
  font-size: 13px;
}

.msg-row {
  display: flex;
  gap: 10px;
  align-items: flex-start;
  min-width: 0;
  width: 100%;
}

.msg-row.student {
  flex-direction: row-reverse;
}

.msg-avatar {
  width: 28px;
  height: 28px;
  border-radius: 8px;
  background: var(--cm-primary-soft);
  color: var(--cm-primary);
  font-size: 11px;
  font-weight: 700;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.msg-row.student .msg-avatar {
  background: #e2e8f0;
  color: var(--cm-ink);
}

.msg-bubble {
  min-width: 0;
  max-width: min(92%, calc(100% - 38px));
  padding: 2px 0;
  border: 0;
  background: transparent;
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 8px;
}

.msg-row.student .msg-bubble {
  max-width: min(86%, calc(100% - 38px));
  padding: 10px 14px;
  border-radius: 14px 14px 4px 14px;
  background: var(--cm-primary-soft);
}

.msg-meta {
  display: flex;
  gap: 7px;
  align-items: center;
  flex-wrap: wrap;
  font-size: 11.5px;
  color: var(--cm-muted);
}

.meta-text {
  font-size: 11.8px;
  color: var(--cm-muted);
}

.meta-outcome {
  font-size: 11.8px;
  font-weight: 500;
  color: var(--cm-muted);
}

.meta-outcome.success { color: var(--cm-success); }
.meta-outcome.warning { color: var(--cm-warning); }

.pq-note {
  font-size: 11.8px;
  color: var(--cm-warning);
  font-weight: 500;
}

.msg-meta .time {
  margin-left: auto;
}

.student-text {
  white-space: pre-wrap;
  word-break: break-word;
  overflow-wrap: anywhere;
  font-size: 13.8px;
  color: var(--cm-ink);
}

.streaming-stage,
.streaming-tail {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 12.2px;
  color: var(--cm-primary);
}

.streaming-stage {
  padding: 5px 10px;
  border-radius: 8px;
  background: var(--cm-primary-soft);
  width: fit-content;
}

.pulse-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--cm-primary);
  animation: cmPulse 1.2s ease-in-out infinite;
}

.typing-cursor {
  display: inline-block;
  width: 2px;
  height: 13px;
  background: var(--cm-primary);
  animation: cmBlink 0.9s steps(2, start) infinite;
}

@keyframes cmPulse {
  0%, 100% { opacity: 0.35; transform: scale(0.85); }
  50% { opacity: 1; transform: scale(1.1); }
}

@keyframes cmBlink {
  0%, 49% { opacity: 1; }
  50%, 100% { opacity: 0; }
}

.basis-bar {
  font-size: 12px;
  padding: 6px 10px;
  background: #f8fafc;
  border-radius: 8px;
  color: var(--cm-muted);
}

.practice-list {
  display: grid;
  gap: 10px;
}

.pq-card {
  padding: 12px;
  background: var(--cm-warning-soft);
  border: 1px solid rgba(194, 125, 26, 0.28);
  border-radius: 10px;
  display: grid;
  gap: 9px;
}

.pq-head {
  display: flex;
  gap: 8px;
  align-items: center;
  flex-wrap: wrap;
  font-size: 12px;
}

.pq-no {
  font-weight: 700;
  color: var(--cm-ink);
}

.pq-cite {
  color: var(--cm-primary);
}

.pq-stem {
  margin: 0;
  font-weight: 600;
  white-space: pre-wrap;
}

.pq-opts {
  display: grid;
  gap: 6px;
}

.pq-opt-row {
  height: auto;
  white-space: normal;
  line-height: 1.5;
  padding: 6px 9px;
  background: var(--cm-surface);
  border: 1px solid var(--cm-border);
  border-radius: 8px;
  margin-right: 0;
}

.pq-actions {
  display: flex;
  gap: 7px;
  flex-wrap: wrap;
}

.pq-exp {
  padding: 9px 11px;
  background: var(--cm-surface);
  border-left: 3px solid var(--cm-primary);
  border-radius: 6px;
  font-size: 13px;
}

.pq-exp p {
  margin: 3px 0;
  white-space: pre-wrap;
}

.cite-list {
  display: grid;
  gap: 8px;
}

.cite-card {
  padding: 9px 11px;
  background: #f8fafc;
  border: 1px solid #f1f5f9;
  border-radius: 9px;
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 7px;
  min-width: 0;
  max-width: 100%;
  transition: border-color 0.16s ease, background-color 0.16s ease;
}

.cite-card.clickable {
  cursor: pointer;
}

.cite-card.clickable:hover {
  border-color: var(--cm-primary-border);
  background: #f0f7ff;
}

.cite-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 8px;
  min-width: 0;
}

.cite-head-main {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  min-width: 0;
  font-size: 12px;
  color: var(--cm-ink-2);
}

.cite-loc {
  color: var(--cm-ink);
  font-weight: 600;
  overflow-wrap: anywhere;
}

.cite-actions {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
  white-space: nowrap;
}

.cite-quote {
  margin: 0;
  padding: 6px 9px;
  border-left: 3px solid var(--cm-primary);
  border-radius: 0 6px 6px 0;
  background: #ffffff;
  color: var(--cm-ink);
  font-size: 12.5px;
  line-height: 1.55;
  overflow-wrap: anywhere;
  display: -webkit-box;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 3;
  overflow: hidden;
}

.cite-source {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 11.5px;
  color: var(--cm-muted);
  overflow-wrap: anywhere;
}

.cite-ext-text {
  font-size: 12px;
  color: var(--cm-primary);
  text-decoration: none;
}

.cite-badge {
  padding: 1px 6px;
  background: var(--cm-surface-soft);
  color: var(--cm-ink);
  border-radius: 4px;
  font-weight: 600;
  font-size: 11px;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}

.cite-muted {
  color: var(--cm-muted);
}

.cite-ext {
  display: inline-flex;
  align-items: center;
  color: var(--cm-muted);
  padding: 2px 4px;
  border-radius: 4px;
}

.cite-ext:hover {
  color: var(--cm-primary);
  background: var(--cm-primary-soft);
}

.cite-fig {
  max-width: 240px;
  max-height: 150px;
  border: 1px solid var(--cm-border-strong);
  border-radius: 7px;
  cursor: zoom-in;
}

.composer {
  border-top: 1px solid var(--cm-border);
  padding: 11px 12px;
  background: var(--cm-surface);
  display: grid;
  gap: 8px;
}

.composer-tools {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.quick-prompts {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}

.q-chip {
  border: 0;
  background: var(--cm-surface-soft);
  color: var(--cm-ink-2);
  padding: 4px 9px;
  border-radius: 6px;
  font-size: 11.8px;
  cursor: pointer;
}

.q-chip:hover {
  color: var(--cm-ink);
  background: #e4e4e7;
}

.composer-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  gap: 8px;
  align-items: end;
}

.privacy-hint {
  margin: 0;
  font-size: 11px;
  line-height: 1.4;
  color: var(--cm-muted);
}

.expanded-code-pre {
  margin: 0;
  padding: 14px;
  border-radius: 8px;
  background: #18181b;
  color: #f4f4f5;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 13px;
  line-height: 1.6;
  max-height: 68vh;
  overflow: auto;
}

@media (max-width: 820px) {
  .chat-shell {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
