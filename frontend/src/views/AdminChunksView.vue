<script setup>
import { computed, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import http from '../api/http'
import { documentBase, documentData, documentError, jobLabels } from '../api/documents'
import ChunkBatchDialog from '../components/documents/ChunkBatchDialog.vue'
import ChunkEditor from '../components/documents/ChunkEditor.vue'
import ChunkReviewList from '../components/documents/ChunkReviewList.vue'

const route = useRoute()
const router = useRouter()
const course = ref()
const version = ref()
const items = ref({ items: [], total: 0, pageSize: 50, page: 1 })
const pdfPages = ref(0)
const first = ref(1)
const last = ref(1)
const status = ref('')
const qualityStatus = ref('')
const keyword = ref('')
const editor = ref()
const batch = ref()
const quickPublishOpen = ref(false)
const quickChapterId = ref('')
const quickPointId = ref('')
const selectedIds = ref([])
const loading = ref(false)
const writing = ref(false)
const errorMessage = ref('')
const compareTarget = ref(null)
const comparePageData = ref(null)
const compareLoading = ref(false)
const compareError = ref('')
let compareSeq = 0
const base = computed(() => documentBase(route.params.courseId))
const path = computed(() => `${base.value}/documents/${route.params.documentId}/versions/${route.params.versionId}`)
const job = computed(() => version.value?.chunkJob)
const processing = computed(() => ['QUEUED', 'RUNNING'].includes(job.value?.status))
const editable = computed(() => version.value?.parsedReady && !version.value.isCurrentVersion
  && !['BUILDING', 'READY'].includes(version.value.indexStatus) && !processing.value && !writing.value)
const selectedChunks = computed(() => items.value.items.filter(item => selectedIds.value.includes(item.chunkId)))
const pendingText = computed(() => items.value.items.filter(item =>
  item.enabled && item.kind === 'TEXT' && item.reviewStatus === 'PENDING_REVIEW'))
const canSelectPending = computed(() => pendingText.value.some(item => !selectedIds.value.includes(item.chunkId)))
const quickPoints = computed(() => course.value?.chapters
  ?.find(item => item.chapterId === quickChapterId.value)?.knowledgePoints?.filter(point => point.enabled) || [])
const filters = { PENDING_REVIEW: '待审核', APPROVED: '已通过', RETURNED: '已退回', DISABLED: '已停用' }
const qualityFilters = {
  FIGURE: '含图', REVIEW: '需要人工复核', BLOCKING: '阻止一键发布',
  PASS: '质检正常', WARNING: '所有告警', ERROR: '所有错误'
}
const flagLabels = {
  AUTO_FIGURE_CAPTION: 'AI自动图注',
  LOW_VLM_CONFIDENCE: 'VLM置信度偏低',
  FIGURE_CAPTION_REQUIRED: '待补图示说明',
  VLM_FALLBACK: '读图已降级',
  CODE_BLOCK_DETECTED: '含代码块',
  UNMATCHED_KP: '待补知识点',
  GARBLED_TEXT: '疑似乱码',
  SHORT_CONTENT: '内容偏短',
  EMPTY_CONTENT: '正文为空'
}
let timer
let requestNumber = 0
let generateSignature
let generateKey

/** 读取当前版本、候选列表和物理页数，后台任务运行中每 2 秒自动刷新。 */
async function load(page = items.value.page) {
  const number = ++requestNumber
  clearTimeout(timer)
  const location = path.value
  loading.value = true
  selectedIds.value = []
  errorMessage.value = ''
  try {
    const [record, lesson] = await Promise.all([
      documentData(location),
      course.value || documentData(base.value)
    ])
    const result = await documentData(location + '/knowledge-chunks', {
      page,
      pageSize: 50,
      status: status.value || undefined,
      qualityStatus: qualityStatus.value || undefined,
      keyword: keyword.value.trim() || undefined
    })
    const count = pdfPages.value || (record.parsedReady
      ? (await documentData(location + '/parsed-pages', { pageSize: 1 })).total
      : 0)
    if (number !== requestNumber) return
    const firstLoad = !version.value
    version.value = record
    course.value = lesson
    items.value = result
    pdfPages.value = count
    if (firstLoad && record.ingestPageFrom && count > 0) {
      first.value = Math.min(record.ingestPageFrom, count)
      const targetEnd = Math.min(record.ingestPageTo || count, count)
      last.value = Math.min(targetEnd, first.value + 11)
    } else {
      if (!Number.isInteger(first.value) || first.value > count) first.value = 1
      if (!Number.isInteger(last.value) || last.value > count) last.value = first.value
    }
    if (processing.value) timer = setTimeout(load, 2000)
  } catch (error) {
    if (number === requestNumber) errorMessage.value = documentError(error)
  } finally {
    if (number === requestNumber) loading.value = false
  }
}

/** 统一提交切片生成任务（复用幂等键并自动刷新切片列表）。 */
async function submitChunkJob(payload, successMessage = '') {
  const signature = JSON.stringify(payload)
  if (signature !== generateSignature) {
    generateSignature = signature
    generateKey = crypto.randomUUID()
  }
  writing.value = true
  errorMessage.value = ''
  try {
    await http.post(path.value + '/chunk-jobs', payload, { headers: { 'Idempotency-Key': generateKey } })
    generateSignature = undefined
    if (successMessage) ElMessage.success(successMessage)
    await load(1)
  } catch (error) {
    errorMessage.value = documentError(error)
  } finally {
    writing.value = false
  }
}

/** 按 PDF 物理页序区间提交切片生成任务（单次最多 12 页，作为未转标准 Markdown 时的兜底方式）。 */
async function generate() {
  if (!editable.value) return
  if (!Number.isInteger(first.value) || !Number.isInteger(last.value) || last.value < first.value
      || last.value > pdfPages.value || last.value - first.value >= 12) {
    errorMessage.value = '请选择有效区间，每次最多 12 页。'
    return
  }
  await submitChunkJob({ pdfPageFrom: first.value, pdfPageTo: last.value, expectedRevision: version.value.revision })
}

/** 基于当前版本已审校的标准 Markdown 全篇一键执行 80 字重叠统一切分。 */
async function generateFromMarkdown() {
  if (!editable.value || !version.value?.markdownReady) return
  await submitChunkJob(
    { expectedRevision: version.value.revision },
    '已提交标准 Markdown 全篇切分任务（80字重叠）'
  )
}

/** 对可恢复的切片生成失败任务发起重试。 */
async function retry() {
  if (writing.value || !job.value?.retryable) return
  writing.value = true
  try {
    await http.post(
      `${base.value}/document-jobs/${job.value.jobId}/retry`,
      { expectedAttemptNo: job.value.attemptNo },
      { headers: { 'Idempotency-Key': crypto.randomUUID() } }
    )
    await load(1)
  } catch (error) {
    errorMessage.value = documentError(error)
  } finally {
    writing.value = false
  }
}

/** 提交单条切片审核决定（通过 / 退回 / 停用）。 */
async function review(item, decision) {
  if (!editable.value) return
  let reason
  try {
    if (decision === 'RETURN') {
      const answer = await ElMessageBox.prompt('请填写需要修正的内容。', '退回切片', {
        inputValidator: value => (!!value?.trim() && value.length <= 512) || '请填写 512 字以内的原因'
      })
      reason = answer.value.trim()
    }
    if (decision === 'DISABLE') {
      await ElMessageBox.confirm('停用后，这条切片不会进入待发布范围。', '停用切片', { type: 'warning' })
    }
  } catch {
    return
  }
  if (!editable.value) return
  writing.value = true
  try {
    const action = decision === 'DISABLE' ? 'disable' : 'review'
    await http.post(
      `${base.value}/knowledge-chunks/${item.chunkId}/${action}`,
      { decision, reason, expectedRevision: item.revision },
      { headers: { 'Idempotency-Key': crypto.randomUUID() } }
    )
    ElMessage.success('已保存审核状态')
    await load()
  } catch (error) {
    errorMessage.value = documentError(error)
  } finally {
    writing.value = false
  }
}

/** 切换单条切片的批量勾选状态。 */
function selectChunk(id, selected) {
  if (selected) {
    selectedIds.value = [...new Set([...selectedIds.value, id])]
  } else {
    selectedIds.value = selectedIds.value.filter(value => value !== id)
  }
}

/** 一键勾选本页所有待审核正文切片。 */
function selectPendingText() {
  selectedIds.value = [...new Set([...selectedIds.value, ...pendingText.value.map(item => item.chunkId)])]
}

/** 打开批量审核弹窗。 */
function openBatch(decision) {
  if (!editable.value || loading.value || !selectedChunks.value.length) return
  batch.value = { decision, chunks: selectedChunks.value, path: path.value }
}

/** 快速点击质检总览徽标筛选对应等级切片。 */
function filterByQuality(level) {
  status.value = ''
  keyword.value = ''
  qualityStatus.value = qualityStatus.value === level ? '' : level
  void load(1)
}

/** 极简审核一键批准并自动触发索引构建与发布。 */
async function submitApproveAndPublish() {
  if (!editable.value || !version.value) return
  if ((quickChapterId.value && !quickPointId.value) || (!quickChapterId.value && quickPointId.value)) {
    errorMessage.value = '兜底归属须同时选择章节和知识点，或均留空。'
    return
  }
  writing.value = true
  errorMessage.value = ''
  try {
    await http.post(
      path.value + '/approve-and-publish',
      {
        expectedRevision: version.value.revision,
        defaultChapterId: quickChapterId.value ? Number(quickChapterId.value) : null,
        defaultKnowledgePointId: quickPointId.value ? Number(quickPointId.value) : null,
        includeWarnings: true
      },
      { headers: { 'Idempotency-Key': crypto.randomUUID() } }
    )
    quickPublishOpen.value = false
    ElMessage.success('已一键批准切片并提交索引构建，两路就绪后将自动发布')
    void router.push({
      name: 'admin-document',
      params: { courseId: route.params.courseId, documentId: route.params.documentId }
    })
  } catch (error) {
    errorMessage.value = documentError(error)
  } finally {
    writing.value = false
  }
}

/** 批量操作保存后刷新列表。 */
function batchSaved(count, decision) {
  batch.value = undefined
  ElMessage.success('已' + (decision === 'APPROVE' ? '通过' : '停用') + ' ' + count + ' 条切片')
  void load()
}

/** 单条切片保存后刷新列表。 */
function saved() {
  editor.value = undefined
  void load()
}

/** 打开“同屏对照原页”双栏抽屉，加载切片所在物理页解析文本与切片全文对照。 */
async function openCompare(item) {
  compareTarget.value = item
  comparePageData.value = null
  compareError.value = ''
  const seq = ++compareSeq
  compareLoading.value = true
  try {
    const res = await documentData(path.value + '/parsed-pages', {
      page: item.pdfPageFrom || 1,
      pageSize: 1
    })
    if (seq !== compareSeq) return
    comparePageData.value = res.items?.[0] || null
  } catch (err) {
    if (seq === compareSeq) compareError.value = documentError(err)
  } finally {
    if (seq === compareSeq) compareLoading.value = false
  }
}

/** 根据课程目录解析切片归属的章节与知识点可读名称。 */
function compareAttribution(item) {
  if (!item) return ''
  const ch = course.value?.chapters?.find(c => c.chapterId === item.chapterId)
  const pt = ch?.knowledgePoints?.find(p => p.knowledgePointId === item.knowledgePointId)
  return `${ch?.title || '待归类章节'} · ${pt?.title || '待归类知识点'}`
}

/** 切换版本时重置状态并重新加载。 */
function resetView() {
  course.value = undefined
  version.value = undefined
  editor.value = undefined
  batch.value = undefined
  items.value = { items: [], total: 0, pageSize: 50, page: 1 }
  pdfPages.value = 0
  first.value = 1
  last.value = 1
  generateSignature = undefined
  void load(1)
}

/** 离开页面时取消轮询定时器。 */
function stop() {
  clearTimeout(timer)
  requestNumber += 1
}

watch(path, resetView, { immediate: true })
onUnmounted(stop)
</script>

<template>
  <div class="chunks-page">
    <header class="cm-topbar">
      <div class="cm-topbar-left">
        <el-button size="small" @click="router.push({ name: 'admin-document', params: { courseId: route.params.courseId, documentId: route.params.documentId } })">
          ← 返回资料详情
        </el-button>
        <div v-if="version">
          <h1 class="cm-topbar-title">切片质检与校对 · {{ version.title }}</h1>
          <p class="cm-topbar-sub">
            版本 v{{ version.versionNo }} · 共 {{ pdfPages }} 页
            <span v-if="version.ingestPageFrom"> · 入库范围 P{{ version.ingestPageFrom }}–{{ version.ingestPageTo }}</span>
          </p>
        </div>
      </div>

      <div v-if="version" class="top-actions">
        <el-tag v-if="version.isCurrentVersion" type="success" effect="light">当前已发布版本 · 只读</el-tag>
        <template v-else>
          <el-button :disabled="!editable" @click="editor = {}">手工新增切片</el-button>
          <el-button type="success" :disabled="!editable || !items.total" @click="quickPublishOpen = true">
            ✦ 一键批准并构建发布
          </el-button>
        </template>
      </div>
    </header>

    <div class="cm-page-body">
      <el-alert
        v-if="version?.isCurrentVersion"
        type="info"
        :closable="false"
        show-icon
        title="当前为已发布生效版本（只读模式），切片与正文内容已锁定，如需调整请返回资料详情新建候选修订版。"
      >
        <template #default>
          <el-button
            size="small"
            type="primary"
            plain
            @click="router.push({ name: 'admin-document', params: { courseId: route.params.courseId, documentId: route.params.documentId } })"
          >
            返回资料详情创建候选修订版 →
          </el-button>
        </template>
      </el-alert>

      <!-- 自动质检总览条：平铺筛选链，消除多余药丸按钮 -->
      <section v-if="version?.qualitySummary" class="cm-card quality-bar" aria-label="自动质检总览">
        <span class="q-title">启用切片抽检：</span>
        <button type="button" :class="['q-tab', { active: !qualityStatus }]" @click="filterByQuality('')">
          全部
        </button>
        <button type="button" :class="['q-tab', { active: qualityStatus === 'FIGURE' }]" @click="filterByQuality('FIGURE')">
          含图 {{ version.qualitySummary.figureCount }}
        </button>
        <button type="button" :class="['q-tab', { active: qualityStatus === 'REVIEW' }]" @click="filterByQuality('REVIEW')">
          需人工复核 {{ version.qualitySummary.reviewCount }}
        </button>
        <button type="button" :class="['q-tab', { active: qualityStatus === 'BLOCKING' }]" @click="filterByQuality('BLOCKING')">
          阻止发布 {{ version.qualitySummary.errorCount }}
        </button>
        <small>含图可与其他分类重叠；仅代码/自动图注可在“所有告警”查看。</small>
      </section>

      <!-- 标准 Markdown 一键整篇切分（主路径） / 物理页区间切分（离线兜底） + 筛选控制 -->
      <section class="cm-card controls-card">
        <form v-if="version?.markdownReady" class="controls" @submit.prevent="generateFromMarkdown">
          <span class="ctrl-label">标准 Markdown 全篇切分（80字重叠，图文一体自动关联）：</span>
          <el-button type="primary" size="small" native-type="submit" :disabled="!editable">
            按标准 Markdown 一键切分入库
          </el-button>
          <el-button
            size="small"
            link
            type="primary"
            @click="router.push({ name: 'admin-document', params: { courseId: route.params.courseId, documentId: route.params.documentId } })"
          >
            前往修订标准 Markdown →
          </el-button>
          <span v-if="job" class="job-pill">
            生成任务：<strong>{{ job.status === 'SUCCEEDED' ? '生成完成' : jobLabels[job.status] }}</strong>
            <span v-if="job.errorSummary">（{{ job.errorSummary }}）</span>
            <el-button v-if="job.retryable" :disabled="writing" link type="primary" size="small" @click="retry">重试</el-button>
          </span>
        </form>

        <form v-else-if="version?.parsedReady" class="controls" @submit.prevent="generate">
          <span class="ctrl-label">补切物理页区间（单次 ≤12 页）：</span>
          <el-input-number v-model="first" size="small" :min="1" :max="pdfPages || 1" :precision="0" style="width: 110px;" />
          <span>至</span>
          <el-input-number v-model="last" size="small" :min="1" :max="pdfPages || 1" :precision="0" style="width: 110px;" />
          <el-button type="primary" size="small" native-type="submit" :disabled="!editable">生成正文候选</el-button>
          <span v-if="job" class="job-pill">
            生成任务：<strong>{{ job.status === 'SUCCEEDED' ? '生成完成' : jobLabels[job.status] }}</strong>
            <span v-if="job.errorSummary">（{{ job.errorSummary }}）</span>
            <el-button v-if="job.retryable" :disabled="writing" link type="primary" size="small" @click="retry">重试</el-button>
          </span>
        </form>

        <form v-if="version" class="controls" aria-label="筛选切片" @submit.prevent="load(1)">
          <el-select v-model="status" size="small" placeholder="全部状态" clearable style="width: 128px;">
            <el-option v-for="(label, key) in filters" :key="key" :value="key" :label="label" />
          </el-select>
          <el-select v-model="qualityStatus" size="small" placeholder="全部质检" clearable style="width: 128px;">
            <el-option v-for="(label, key) in qualityFilters" :key="key" :value="key" :label="label" />
          </el-select>
          <el-input v-model="keyword" size="small" placeholder="搜索标题或正文" maxlength="128" style="width: 210px;" />
          <el-button size="small" type="primary" native-type="submit">查询</el-button>
          <el-button size="small" @click="load()">刷新</el-button>

          <div v-if="editable && items.items.length" class="batch-inline">
            <el-button size="small" :disabled="loading || !canSelectPending" @click="selectPendingText">全选本页待审正文</el-button>
            <span class="sel-count">已选 {{ selectedChunks.length }} 条</span>
            <el-button size="small" type="primary" plain :disabled="loading || !selectedChunks.length" @click="openBatch('APPROVE')">批量通过</el-button>
            <el-button size="small" type="danger" plain :disabled="loading || !selectedChunks.length" @click="openBatch('DISABLE')">批量停用</el-button>
          </div>
        </form>

        <el-alert v-if="errorMessage" type="error" :title="errorMessage" :closable="false" show-icon />
      </section>

      <section v-if="version" v-loading="loading" class="cm-card">
        <ChunkReviewList
          :chunks="items.items"
          :original="'/api/v1' + path + '/original'"
          :asset-base="'/api/v1' + path + '/assets'"
          :chapters="course?.chapters || []"
          :editable="editable && !loading"
          :selected="selectedIds"
          @select="selectChunk"
          @edit="item => editor = { chunk: item }"
          @review="review"
          @compare="openCompare"
        />

        <div v-if="items.total > items.pageSize" class="pager">
          <el-pagination
            background
            layout="total, prev, pager, next, jumper"
            :current-page="items.page"
            :page-size="items.pageSize"
            :total="items.total"
            @current-change="load"
          />
        </div>
      </section>
    </div>

    <el-dialog v-model="quickPublishOpen" title="一键批准并构建发布" width="min(94vw, 520px)">
      <div class="quick-form">
        <p>将批量批准本版本所有启用切片、通过版本审核并启动 Chroma + BM25 索引构建；两路就绪后自动切换为正式版本。</p>
        <p class="hint">若存在尚未自动匹配知识点的切片，可在此指定兜底章节与知识点（已归类切片不受影响）：</p>
        <el-select v-model="quickChapterId" placeholder="兜底章节（可选）" clearable @change="quickPointId = ''">
          <el-option
            v-for="ch in (course?.chapters || []).filter(item => item.enabled)"
            :key="ch.chapterId"
            :label="ch.title"
            :value="ch.chapterId"
          />
        </el-select>
        <el-select v-model="quickPointId" :disabled="!quickChapterId" placeholder="兜底知识点（可选）" clearable>
          <el-option v-for="pt in quickPoints" :key="pt.knowledgePointId" :label="pt.title" :value="pt.knowledgePointId" />
        </el-select>
        <div class="quick-actions">
          <el-button :disabled="writing" @click="quickPublishOpen = false">取消</el-button>
          <el-button type="primary" :loading="writing" @click="submitApproveAndPublish">确认一键发布</el-button>
        </div>
      </div>
    </el-dialog>

    <ChunkBatchDialog
      v-if="batch"
      :batch="batch"
      :chapters="course?.chapters || []"
      @close="batch = undefined"
      @saved="batchSaved"
    />

    <ChunkEditor
      v-if="editor && version"
      :course-id="route.params.courseId"
      :path="path"
      :chapters="course?.chapters || []"
      :chunk="editor.chunk"
      :max-page="pdfPages"
      :suggested-page="first"
      :source-chapter="version.chapterId"
      @close="editor = undefined"
      @saved="saved"
    />

    <el-drawer
      v-if="compareTarget"
      :model-value="true"
      :title="`同屏对照原页 · PDF 第 ${compareTarget.pdfPageFrom} 页`"
      size="min(96vw, 960px)"
      @close="compareTarget = null"
    >
      <div class="compare-drawer-grid">
        <section class="compare-pane" v-loading="compareLoading">
          <header class="pane-head">
            <strong>PDF 第 {{ compareTarget.pdfPageFrom }} 页解析原文</strong>
            <div class="pane-head-meta">
              <span v-if="comparePageData?.printedPageLabel">页签 {{ comparePageData.printedPageLabel }}</span>
              <a
                :href="'/api/v1' + path + '/original#page=' + compareTarget.pdfPageFrom"
                target="_blank"
                rel="noopener"
              >
                新窗口打开 PDF 原页 →
              </a>
            </div>
          </header>
          <el-alert v-if="compareError" type="error" :title="compareError" :closable="false" />
          <pre v-else-if="comparePageData?.text" class="pane-pre">{{ comparePageData.text }}</pre>
          <el-empty v-else-if="!compareLoading" description="该物理页暂无解析正文" />
        </section>

        <section class="compare-pane">
          <header class="pane-head">
            <strong>{{ compareTarget.title || '正文切片' }}</strong>
            <el-tag size="small" :type="compareTarget.enabled && compareTarget.reviewStatus === 'APPROVED' ? 'success' : 'info'">
              {{ compareTarget.enabled ? (filters[compareTarget.reviewStatus] || compareTarget.reviewStatus) : '已停用' }}
            </el-tag>
          </header>
          <p class="pane-sub">
            归属：{{ compareAttribution(compareTarget) }} ｜ 页码：P{{ compareTarget.pdfPageFrom }}{{ compareTarget.pdfPageTo !== compareTarget.pdfPageFrom ? `–${compareTarget.pdfPageTo}` : '' }}
          </p>
          <div v-if="compareTarget.qualityFlags?.length" class="pane-flags">
            <el-tag v-for="flag in compareTarget.qualityFlags" :key="flag" size="small" type="warning" effect="plain">
              {{ flagLabels[flag] || flag }}
            </el-tag>
          </div>
          <pre class="pane-pre">{{ compareTarget.content }}</pre>
        </section>
      </div>
    </el-drawer>
  </div>
</template>

<style scoped>
.top-actions {
  display: flex;
  gap: 8px;
  align-items: center;
  flex-wrap: wrap;
}

.quality-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 14px 18px;
}

.q-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--cm-ink-2);
}

.q-tab {
  border: 0;
  border-bottom: 2px solid transparent;
  background: transparent;
  color: var(--cm-muted);
  padding: 4px 6px;
  font-size: 12.8px;
  font-weight: 500;
  cursor: pointer;
}

.q-tab:hover {
  color: var(--cm-ink);
}

.q-tab.active {
  color: var(--cm-ink);
  font-weight: 600;
  border-bottom-color: var(--cm-ink);
}

.clickable {
  cursor: pointer;
}

.controls-card {
  display: grid;
  gap: 12px;
  padding: 16px 18px;
}

.controls {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.ctrl-label,
.sel-count {
  font-size: 12.5px;
  color: var(--cm-muted);
}

.job-pill {
  font-size: 12.5px;
  padding: 4px 10px;
  border-radius: 999px;
  background: var(--cm-primary-soft);
  color: var(--cm-primary);
}

.batch-inline {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-left: auto;
}

.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 14px;
}

.quick-form {
  display: grid;
  gap: 12px;
}

.quick-form p {
  margin: 0;
  line-height: 1.55;
}

.quick-form .hint {
  font-size: 13px;
  color: var(--cm-muted);
}

.quick-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.compare-drawer-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px;
  align-items: start;
}

.compare-pane {
  border: 1px solid var(--cm-border);
  border-radius: 10px;
  background: var(--cm-surface);
  padding: 14px;
  display: grid;
  gap: 10px;
  min-height: 240px;
}

.pane-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding-bottom: 8px;
  border-bottom: 1px solid var(--cm-border);
}

.pane-head-meta {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 12.5px;
  color: var(--cm-muted);
}

.pane-sub {
  margin: 0;
  font-size: 12.5px;
  color: var(--cm-muted);
}

.pane-flags {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}

.pane-pre {
  margin: 0;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  line-height: 1.65;
  font-family: inherit;
  font-size: 13.4px;
  color: var(--cm-ink-2);
  background: var(--cm-surface-soft);
  border: 1px solid var(--cm-border);
  border-radius: 8px;
  padding: 12px;
  max-height: 68vh;
  overflow-y: auto;
}

@media (max-width: 820px) {
  .compare-drawer-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
