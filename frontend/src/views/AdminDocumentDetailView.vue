<script setup>
import { computed, onUnmounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useRoute, useRouter } from 'vue-router'
import http from '../api/http'
import { availabilityLabels, documentBase, documentData, documentError, jobLabels, resolveFormatMeta, resolvePreviewType } from '../api/documents'
import CourseDocumentViewer from '../components/documents/CourseDocumentViewer.vue'
import DocumentMarkdownWorkbench from '../components/documents/DocumentMarkdownWorkbench.vue'
import ParsedPagePreview from '../components/documents/ParsedPagePreview.vue'

const route = useRoute()
const router = useRouter()
const detail = ref()
const selected = ref('')
const errorMessage = ref('')
const refreshing = ref(false)
const retrying = ref(false)
const writing = ref(false)
const inlinePreviewOpen = ref(false)
const courseChapters = ref([])
const editChapterId = ref('')
const savingChapter = ref(false)
const url = computed(() => `${documentBase(route.params.courseId)}/documents/${route.params.documentId}`)
const version = computed(() => detail.value?.versions.find(item => item.versionId === selected.value))
const versionPath = computed(() => `${url.value}/versions/${version.value?.versionId}`)
const candidate = computed(() => detail.value?.document.candidate.versionId === selected.value && !version.value?.isCurrentVersion)
const indexActive = computed(() => version.value?.indexStatus === 'BUILDING')
const reviewLabels = { DRAFT: '草稿', PENDING_REVIEW: '待审核', APPROVED: '审核通过', RETURNED: '已退回' }
const indexLabels = { NOT_READY: '待构建', BUILDING: '构建中', READY: '已就绪', FAILED: '构建失败' }
const scopeLabels = {
  localDemoUse: '本地演示',
  studentPreviewAllowed: '学生预览',
  externalTextProcessingAllowed: '第三方文本处理',
  externalImageProcessingAllowed: '第三方图片处理'
}

/** 构造版本切换选项与标签，清晰区分当前发布版、候选版与历史版。 */
function versionTagLabel(item) {
  if (!item) return ''
  if (item.isCurrentVersion) return `v${item.versionNo}（当前发布）`
  if (detail.value?.document?.candidate?.versionId === item.versionId) return `v${item.versionNo}（候选版）`
  return `v${item.versionNo}（历史版）`
}
let timer
let requestNumber = 0
let retryKey
let retryAttempt
let writeSignature
let writeKey

/** 刷新资料及任务状态，在后台解析或索引构建运行中自动每 2 秒轮询。 */
async function load() {
  const request = ++requestNumber
  clearTimeout(timer)
  refreshing.value = true
  errorMessage.value = ''
  try {
    const data = await documentData(url.value)
    if (request !== requestNumber) return
    detail.value = data
    editChapterId.value = data.document?.chapterId ? String(data.document.chapterId) : ''
    if (!data.versions.some(item => item.versionId === selected.value)) selected.value = data.document.candidate.versionId
    if (data.versions.some(item => [item.job, item.markdownJob, item.chunkJob, item.indexJob].some(job => ['QUEUED', 'RUNNING'].includes(job?.status)))) {
      timer = setTimeout(load, 2000)
    }
  } catch (error) {
    if (request === requestNumber) errorMessage.value = documentError(error)
  } finally {
    if (request === requestNumber) refreshing.value = false
  }
}

/** 加载当前课程的启用章节列表，供管理员修正资料展示归属。 */
async function loadCourseChapters() {
  try {
    const { data } = await http.get(`/admin/courses/${route.params.courseId}`)
    courseChapters.value = (data.data?.chapters || []).filter(ch => ch.status !== 'DISABLED')
  } catch {
    courseChapters.value = []
  }
}

/** 保存资料的展示归属章节（空字符串表示整门课程，不覆写既有切片归属）。 */
async function saveChapterAssignment() {
  if (savingChapter.value || !detail.value) return
  savingChapter.value = true
  errorMessage.value = ''
  try {
    await http.patch(url.value, { chapterId: editChapterId.value ? editChapterId.value : null })
    ElMessage.success('已更新资料归属章节')
    await load()
  } catch (error) {
    errorMessage.value = documentError(error)
  } finally {
    savingChapter.value = false
  }
}

/** 对可重试的失败任务发起重试，网络重试时复用同一幂等键。 */
async function retry(job) {
  if (!job?.retryable || retrying.value) return
  const identity = `${job.jobId}:${job.attemptNo}`
  if (retryAttempt !== identity) {
    retryAttempt = identity
    retryKey = crypto.randomUUID()
  }
  retrying.value = true
  errorMessage.value = ''
  try {
    await http.post(
      `${documentBase(route.params.courseId)}/document-jobs/${job.jobId}/retry`,
      { expectedAttemptNo: job.attemptNo },
      { headers: { 'Idempotency-Key': retryKey } }
    )
    await load()
  } catch (error) {
    errorMessage.value = documentError(error)
  } finally {
    retrying.value = false
  }
}

/** 提交候选版本的审核、索引构建、发布或下架操作，复用幂等键。 */
async function transition(action, decision) {
  if (writing.value || retrying.value || !version.value) return
  const path = (action === 'unpublish' ? url.value : versionPath.value) + '/' + action
  const body = { expectedRevision: version.value.revision }
  if (decision) body.decision = decision
  const messages = { review: '已保存资料审核结果', 'index-jobs': '已提交索引构建', publish: '资料已发布', unpublish: '资料已下架' }
  writing.value = true
  try {
    try {
      if (decision === 'RETURN') {
        const answer = await ElMessageBox.prompt('填写需要修正的内容。', '退回资料', {
          confirmButtonText: '确认退回',
          cancelButtonText: '取消',
          inputValidator: value => (!!value?.trim() && value.trim().length <= 512) || '请填写 512 字以内的原因。'
        })
        body.reason = answer.value.trim()
      }
      if (action === 'publish') {
        await ElMessageBox.confirm('确认将此版本发布到当前课程知识库？', '发布资料', {
          type: 'warning',
          confirmButtonText: '确定',
          cancelButtonText: '取消'
        })
      }
      if (action === 'unpublish') {
        const answer = await ElMessageBox.prompt('可填写下架原因（选填，最多 500 字）。', '下架资料', {
          confirmButtonText: '确认下架',
          cancelButtonText: '取消',
          inputPlaceholder: '选填：例如内容修订待重发',
          inputValidator: value => !value || value.trim().length <= 500 || '下架原因不能超过 500 字。'
        })
        if (answer.value?.trim()) body.reason = answer.value.trim()
      }
    } catch {
      return
    }
    errorMessage.value = ''
    const signature = path + JSON.stringify(body)
    if (signature !== writeSignature) {
      writeSignature = signature
      writeKey = crypto.randomUUID()
    }
    await http.post(path, body, { headers: { 'Idempotency-Key': writeKey } })
    ElMessage.success(messages[action])
    await load()
  } catch (error) {
    errorMessage.value = documentError(error)
  } finally {
    writing.value = false
  }
}

/** 基于当前版本创建新候选版本（复用原件重新解析或重建索引，期间原版本持续服务）。 */
async function createCandidateVersion(mode) {
  if (writing.value || retrying.value || !version.value) return
  const label = mode === 'REINDEX' ? '复用原件与切片重建候选' : '复用原件重新解析'
  try {
    await ElMessageBox.confirm(
      `确认基于版本 ${version.value.versionNo} 执行「${label}」？原正式版本在发布前将继续服务。`,
      '创建新候选版本',
      { type: 'info', confirmButtonText: '确认创建', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  writing.value = true
  errorMessage.value = ''
  try {
    const body = new FormData()
    const meta = JSON.stringify({ mode, baseVersionId: Number(version.value.versionId) })
    body.append('metadata', new Blob([meta], { type: 'application/json' }))
    const { data } = await http.post(url.value + '/versions', body, {
      headers: { 'Idempotency-Key': crypto.randomUUID() }
    })
    ElMessage.success('已创建新候选版本')
    selected.value = data.data.versionId || ''
    await load()
  } catch (error) {
    errorMessage.value = documentError(error)
  } finally {
    writing.value = false
  }
}

/** 切换资料时重置状态并重新加载课程章节与资料详情。 */
function changeDocument() {
  detail.value = undefined
  selected.value = ''
  retryAttempt = undefined
  void loadCourseChapters()
  void load()
}

/** 离开页面时取消轮询定时器。 */
function stopPolling() {
  clearTimeout(timer)
  requestNumber += 1
}

watch(url, changeDocument, { immediate: true })
onUnmounted(stopPolling)
</script>

<template>
  <div class="doc-detail-page">
    <header class="cm-topbar">
      <div class="cm-topbar-left">
        <el-button size="small" @click="router.push({ name: 'admin-documents', query: { courseId: route.params.courseId } })">
          ← 返回资料管理
        </el-button>
        <div v-if="detail && version">
          <h1 class="cm-topbar-title">{{ version.title }}</h1>
          <p class="cm-topbar-sub">
            {{ resolveFormatMeta(version.sourceFormat).label }} · 版本 v{{ version.versionNo }} · {{ availabilityLabels[detail.document.availabilityStatus] }} · {{ detail.document.chapterTitle || '整门课程' }}
          </p>
        </div>
      </div>

      <div v-if="detail && version" class="top-actions">
        <el-select v-if="detail.versions.length > 1" v-model="selected" size="small" style="width: 200px;">
          <el-option v-for="item in detail.versions" :key="item.versionId" :label="versionTagLabel(item)" :value="item.versionId" />
        </el-select>
        <span v-else class="cm-meta-line">{{ versionTagLabel(version) }}</span>
        <el-button
          v-if="version.previewReady !== false"
          size="small"
          type="primary"
          plain
          @click="inlinePreviewOpen = true"
        >
          网页内预览
        </el-button>
        <a class="el-button el-button--small" :href="'/api/v1' + versionPath + '/original'" target="_blank" rel="noopener">新标签打开原件</a>
        <el-button
          v-if="version.parsedReady"
          size="small"
          type="primary"
          @click="router.push({ name: 'admin-chunks', params: { courseId: route.params.courseId, documentId: route.params.documentId, versionId: version.versionId } })"
        >
          进入切片质检与校对 →
        </el-button>
        <el-button size="small" :loading="refreshing" @click="load">刷新</el-button>
      </div>
    </header>

    <div class="cm-page-body" v-loading="refreshing && !detail">
      <el-alert v-if="errorMessage" type="error" :title="errorMessage" :closable="false" show-icon>
        <template #default><el-button link type="primary" @click="load">重新查询</el-button></template>
      </el-alert>

      <template v-if="detail && version">
        <section class="cm-card">
          <el-descriptions :column="2" border>
            <el-descriptions-item label="归属章节">
              <div class="chapter-edit-row">
                <el-select v-model="editChapterId" size="small" placeholder="整门课程" style="min-width: 190px; flex: 1;">
                  <el-option label="整门课程" value="" />
                  <el-option
                    v-for="ch in courseChapters"
                    :key="ch.chapterId"
                    :label="ch.title"
                    :value="String(ch.chapterId)"
                  />
                </el-select>
                <el-button
                  size="small"
                  type="primary"
                  plain
                  :loading="savingChapter"
                  :disabled="editChapterId === (detail.document.chapterId ? String(detail.document.chapterId) : '')"
                  @click="saveChapterAssignment"
                >
                  保存归属
                </el-button>
              </div>
              <div class="chapter-edit-hint">仅调整资料展示归属，不覆写既有切片归属</div>
            </el-descriptions-item>
            <el-descriptions-item label="知识库入库页码范围">
              {{ (version.ingestPageFrom || version.ingestPageTo) ? `第 ${version.ingestPageFrom || 1}–${version.ingestPageTo || version.totalPages || '末'} 页` : '全文' }}
            </el-descriptions-item>
            <el-descriptions-item label="资料来源">{{ version.sourceNote }}</el-descriptions-item>
            <el-descriptions-item label="授权许可">{{ version.licenseNote }}</el-descriptions-item>
            <el-descriptions-item label="已获准使用范围" :span="2">
              {{ Object.entries(scopeLabels).filter(([key]) => version.allowedScope[key]).map(([, label]) => label).join('、') || '暂无' }}
            </el-descriptions-item>
          </el-descriptions>
        </section>

        <!-- 解析任务与版本发布状态控制面板 -->
        <section class="status-grid">
          <div v-if="version.job" class="cm-card task-card" aria-live="polite">
            <div class="task-head">
              <strong>后台解析任务 · {{ jobLabels[version.job.status] }}</strong>
              <el-tag size="small" type="info">第 {{ version.job.attemptNo }} 次尝试</el-tag>
            </div>
            <p v-if="version.job.errorSummary" class="err-msg">{{ version.job.errorSummary }}</p>
            <div class="task-btns">
              <el-button v-if="version.job.retryable" type="primary" size="small" :loading="retrying" @click="retry(version.job)">
                重新解析
              </el-button>
            </div>
          </div>

          <div v-if="version.parsedReady" class="cm-card task-card" aria-live="polite">
            <div class="task-head">
              <strong>版本审核与双路索引发布</strong>
              <div style="display: flex; gap: 6px;">
                <el-tag size="small">审核：{{ reviewLabels[version.reviewStatus] }}</el-tag>
                <el-tag size="small" type="primary">索引：{{ indexLabels[version.indexStatus] }}</el-tag>
              </div>
            </div>
            <p v-if="!version.allowedScope.externalTextProcessingAllowed" class="hint-msg">
              当前版本未勾选“第三方文本处理”授权，仅支持本机审核；调用百炼构建索引须开启该授权。
            </p>
            <p v-if="version.indexStatus === 'FAILED' && version.indexJob?.errorSummary" class="err-msg">
              {{ version.indexJob.errorSummary }}
            </p>
            <div class="task-btns">
              <el-button v-if="candidate && ['PENDING_REVIEW', 'RETURNED'].includes(version.reviewStatus)" size="small" :disabled="writing" @click="transition('review', 'APPROVE')">
                通过资料审核
              </el-button>
              <el-button v-if="candidate && version.reviewStatus !== 'RETURNED' && !indexActive" size="small" :disabled="writing" @click="transition('review', 'RETURN')">
                退回资料
              </el-button>
              <el-button v-if="candidate && version.reviewStatus === 'APPROVED' && version.indexStatus === 'NOT_READY'" size="small" type="primary" :disabled="writing || !version.allowedScope.externalTextProcessingAllowed" @click="transition('index-jobs')">
                构建索引
              </el-button>
              <el-button v-if="candidate && version.indexStatus === 'FAILED' && version.indexJob?.retryable" size="small" type="primary" :loading="retrying" :disabled="writing" @click="retry(version.indexJob)">
                重试构建
              </el-button>
              <el-button v-if="candidate && version.indexStatus === 'FAILED' && !version.indexJob?.retryable" size="small" :disabled="writing || !version.allowedScope.externalTextProcessingAllowed" @click="transition('index-jobs')">
                重新构建
              </el-button>
              <el-button v-if="candidate && version.indexStatus === 'READY'" size="small" type="success" :disabled="writing" @click="transition('publish')">
                正式发布资料
              </el-button>
              <el-button v-if="version.isCurrentVersion" size="small" :disabled="writing" @click="createCandidateVersion('REINDEX')">
                新建候选重建索引
              </el-button>
              <el-button v-if="version.isCurrentVersion" size="small" :disabled="writing" @click="createCandidateVersion('REPARSE')">
                新建候选重新解析
              </el-button>
              <el-button v-if="version.isCurrentVersion" size="small" type="danger" plain :disabled="writing" @click="transition('unpublish')">
                下架资料
              </el-button>
            </div>
          </div>
        </section>

        <DocumentMarkdownWorkbench
          v-if="version.parsedReady"
          :key="`wb-${version.versionId}`"
          :version-path="versionPath"
          :course-id="route.params.courseId"
          :version="version"
          :candidate="candidate"
          @updated="load"
          @open-chunks="router.push({ name: 'admin-chunks', params: { courseId: route.params.courseId, documentId: route.params.documentId, versionId: version.versionId } })"
        />

        <section v-if="version.parsedReady" class="cm-card">
          <el-collapse>
            <el-collapse-item title="查看本地原始页扫描文本（调试与页码核对）" name="parsed-pages">
              <ParsedPagePreview :key="version.versionId" :version-path="versionPath" />
            </el-collapse-item>
          </el-collapse>
        </section>
      </template>
    </div>

    <el-drawer
      v-if="inlinePreviewOpen && version"
      :model-value="true"
      :title="`网页内预览 · ${version.title}`"
      size="min(96vw, 980px)"
      @close="inlinePreviewOpen = false"
    >
      <CourseDocumentViewer
        :title="version.title"
        :source-format="version.sourceFormat || 'PDF'"
        :preview-type="resolvePreviewType(version)"
        :preview-url="'/api/v1' + versionPath + ((version.sourceFormat === 'PPTX' || version.sourceFormat === 'DOCX') ? '/preview' : '/original')"
        :fallback-url="'/api/v1' + versionPath + '/original'"
        :can-ask-ai="false"
        :show-back="false"
      />
    </el-drawer>
  </div>
</template>

<style scoped>
.top-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.status-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(340px, 1fr));
  gap: 14px;
}

.task-card {
  display: grid;
  gap: 10px;
}

.task-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.task-btns {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.hint-msg {
  margin: 0;
  font-size: 12.8px;
  color: var(--cm-muted);
}

.err-msg {
  margin: 0;
  font-size: 13px;
  color: var(--cm-danger);
}

.chapter-edit-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.chapter-edit-hint {
  margin-top: 4px;
  font-size: 11.5px;
  color: var(--cm-muted);
}
</style>
