<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import http from '../../api/http'
import { documentBase, documentData, documentError, jobLabels } from '../../api/documents'
import { renderSafeMarkdown } from '../../utils/markdown'

const props = defineProps({
  /** 当前版本资源路径，例如 /admin/courses/1/documents/2/versions/3 */
  versionPath: { type: String, required: true },
  /** 所属课程编号，用于调用任务重试接口 */
  courseId: { type: [String, Number], required: true },
  /** 当前选中的资料版本详情对象 */
  version: { type: Object, required: true },
  /** 是否为允许编辑与触发切分的候选版本 */
  candidate: { type: Boolean, default: false }
})

const emit = defineEmits(['updated', 'open-chunks'])

const viewModeOptions = [
  { label: '图文预览', value: 'preview' },
  { label: '源码编辑', value: 'edit' },
  { label: '左右对照', value: 'split' }
]

const loading = ref(false)
const converting = ref(false)
const saving = ref(false)
const chunking = ref(false)
const retrying = ref(false)
const errorMessage = ref('')

const markdownData = ref(null)
const draftContent = ref('')
const undoSnapshot = ref(null)
const viewMode = ref('split')

const pageFrom = ref(null)
const pageTo = ref(null)
const skipBlankPages = ref(true)

let convertSignature = ''
let convertKey = ''
let chunkSignature = ''
let chunkKey = ''
let retrySignature = ''
let retryKey = ''

const busy = computed(() => loading.value || converting.value || saving.value || chunking.value || retrying.value)
const editable = computed(() => props.candidate && !busy.value)
const isDirectTextFormat = computed(() => ['MD', 'TXT'].includes(props.version?.sourceFormat))
const isImageFormat = computed(() => props.version?.sourceFormat === 'IMAGE')
const needsExternalAuth = computed(
  () => !isDirectTextFormat.value && !isImageFormat.value && !props.version?.allowedScope?.externalTextProcessingAllowed
)

const markdownJob = computed(() => props.version?.markdownJob || null)
const chunkJob = computed(() => props.version?.chunkJob || null)
const markdownJobActive = computed(() => ['QUEUED', 'RUNNING'].includes(markdownJob.value?.status))
const chunkJobActive = computed(() => ['QUEUED', 'RUNNING'].includes(chunkJob.value?.status))
const markdownReady = computed(() => Boolean(props.version?.markdownReady || markdownData.value?.markdownReady))

const dirty = computed(() => markdownReady.value && draftContent.value !== (markdownData.value?.content ?? ''))

const assetMap = computed(() => {
  const map = new Map()
  for (const asset of markdownData.value?.assets || []) {
    if (asset?.assetKey) map.set(asset.assetKey, asset)
  }
  return map
})

const assetsWithStatus = computed(() => {
  const text = draftContent.value || ''
  return (markdownData.value?.assets || []).map(asset => ({
    ...asset,
    url: `/api/v1${props.versionPath}/assets/${asset.assetId}`,
    referenced: text.includes(`asset://${asset.assetKey}`)
  }))
})

const renderedHtml = computed(() =>
  renderSafeMarkdown(draftContent.value, {
    showPageBadges: true,
    resolveAssetUrl: assetKey => {
      const asset = assetMap.value.get(assetKey)
      return asset ? `/api/v1${props.versionPath}/assets/${asset.assetId}` : ''
    }
  })
)

const canJumpToChunks = computed(
  () => chunkJob.value?.status === 'SUCCEEDED' || (props.version?.chunkCounts?.total ?? 0) > 0
)

/** 从版本对象同步转换页码范围的初始默认值。 */
function syncDefaultPageRange(version) {
  pageFrom.value = version?.ingestPageFrom ?? null
  pageTo.value = version?.ingestPageTo ?? null
}

/** 加载当前版本的标准图文 Markdown 内容及关联图片资产列表。 */
async function loadMarkdown(forceReplace = false) {
  if (!props.version?.markdownReady) {
    markdownData.value = null
    if (!dirty.value || forceReplace) {
      draftContent.value = ''
      undoSnapshot.value = null
    }
    return
  }
  loading.value = true
  errorMessage.value = ''
  try {
    const data = await documentData(`${props.versionPath}/markdown`)
    const prevRevision = markdownData.value?.revision
    markdownData.value = data
    if (forceReplace || !dirty.value || prevRevision !== data.revision) {
      draftContent.value = data.content || ''
      undoSnapshot.value = null
    }
  } catch (error) {
    errorMessage.value = documentError(error)
  } finally {
    loading.value = false
  }
}

watch(
  () => [props.versionPath, props.version?.markdownReady, props.version?.revision, props.version?.markdownJob?.status],
  ([newPath], oldVal) => {
    const pathChanged = !oldVal || newPath !== oldVal[0]
    if (pathChanged) {
      syncDefaultPageRange(props.version)
      markdownData.value = null
      draftContent.value = ''
      undoSnapshot.value = null
    }
    if (props.version?.markdownReady) {
      loadMarkdown(pathChanged)
    }
  },
  { immediate: true }
)

/** 校验管理员输入的省额度页码区间是否合法。 */
function validatePageRange() {
  const from = pageFrom.value
  const to = pageTo.value
  const total = props.version?.totalPages
  if (from != null && (!Number.isInteger(from) || from < 1)) {
    return '起始页必须为大于等于 1 的整数。'
  }
  if (to != null && (!Number.isInteger(to) || to < 1)) {
    return '结束页必须为大于等于 1 的整数。'
  }
  if (total && ((from != null && from > total) || (to != null && to > total))) {
    return `页码范围不能超过原件总页数（${total} 页）。`
  }
  if (from != null && to != null && to < from) {
    return '结束页不能小于起始页。'
  }
  return ''
}

/** 提交标准化图文 Markdown 转换任务（PDF/Office 走阿里云 DocMind 省额度切片，纯文本走本地同步转换）。 */
async function triggerConvert() {
  if (!editable.value || markdownJobActive.value) return
  const rangeError = validatePageRange()
  if (rangeError) {
    errorMessage.value = rangeError
    return
  }
  if (markdownReady.value) {
    try {
      await ElMessageBox.confirm(
        '重新转换将覆盖当前版本的标准化图文 Markdown 正文与手动微调内容，确认继续吗？',
        '重新转换标准 Markdown',
        { type: 'warning', confirmButtonText: '确认重转', cancelButtonText: '取消' }
      )
    } catch {
      return
    }
  }
  const payload = {
    pdfPageFrom: pageFrom.value || null,
    pdfPageTo: pageTo.value || null,
    skipBlankPages: skipBlankPages.value,
    expectedRevision: props.version.revision
  }
  const signature = `${props.versionPath}:convert:${JSON.stringify(payload)}`
  if (signature !== convertSignature) {
    convertSignature = signature
    convertKey = crypto.randomUUID()
  }
  converting.value = true
  errorMessage.value = ''
  try {
    await http.post(`${props.versionPath}/markdown-jobs`, payload, {
      headers: { 'Idempotency-Key': convertKey }
    })
    ElMessage.success('已提交标准化图文 Markdown 转换任务')
    emit('updated')
  } catch (error) {
    errorMessage.value = documentError(error)
  } finally {
    converting.value = false
  }
}

/** 保存管理员对标准化 Markdown 的手工微调内容，返回最新版本号。 */
async function saveMarkdown(silent = false) {
  if (!editable.value || !markdownReady.value) return null
  if (!draftContent.value.trim()) {
    errorMessage.value = 'Markdown 正文不能为空，请保留至少一段有效课程内容。'
    return null
  }
  saving.value = true
  errorMessage.value = ''
  try {
    const expectedRevision = markdownData.value?.revision ?? props.version.revision
    const { data: envelope } = await http.put(`${props.versionPath}/markdown`, {
      content: draftContent.value,
      expectedRevision
    })
    const data = envelope?.data ?? envelope
    markdownData.value = data
    draftContent.value = data.content || ''
    undoSnapshot.value = null
    if (!silent) {
      ElMessage.success('已保存 Markdown 审校微调，请继续切分入库')
    }
    emit('updated')
    return data.revision
  } catch (error) {
    errorMessage.value = documentError(error)
    return null
  } finally {
    saving.value = false
  }
}

/** 按标准 Markdown 全篇执行 80 字重叠统一切分（如有未保存草稿会自动先保存）。 */
async function generateChunksFromMarkdown() {
  if (!editable.value || !markdownReady.value || chunkJobActive.value) return
  errorMessage.value = ''
  let latestRevision = markdownData.value?.revision ?? props.version.revision
  if (dirty.value) {
    const savedRevision = await saveMarkdown(true)
    if (savedRevision == null) return
    latestRevision = savedRevision
  }
  const payload = { expectedRevision: latestRevision }
  const signature = `${props.versionPath}:chunk:${latestRevision}`
  if (signature !== chunkSignature) {
    chunkSignature = signature
    chunkKey = crypto.randomUUID()
  }
  chunking.value = true
  try {
    await http.post(`${props.versionPath}/chunk-jobs`, payload, {
      headers: { 'Idempotency-Key': chunkKey }
    })
    ElMessage.success('已提交全篇标准 Markdown 切分任务（80字重叠）')
    emit('updated')
  } catch (error) {
    errorMessage.value = documentError(error)
  } finally {
    chunking.value = false
  }
}

/** 重试失败的转换或切分后台任务。 */
async function retryJob(job) {
  if (!job?.retryable || retrying.value) return
  const signature = `${job.jobId}:${job.attemptNo}`
  if (signature !== retrySignature) {
    retrySignature = signature
    retryKey = crypto.randomUUID()
  }
  retrying.value = true
  errorMessage.value = ''
  try {
    await http.post(
      `${documentBase(props.courseId)}/document-jobs/${job.jobId}/retry`,
      { expectedAttemptNo: job.attemptNo },
      { headers: { 'Idempotency-Key': retryKey } }
    )
    ElMessage.success('已重新提交任务')
    emit('updated')
  } catch (error) {
    errorMessage.value = documentError(error)
  } finally {
    retrying.value = false
  }
}

/** 从 Markdown 草稿中一键移除指定插图及其紧邻的关联图示解析说明引用块。 */
function removeAssetFromDraft(asset) {
  if (!editable.value) return
  const escapedKey = asset.assetKey.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
  const blockPattern = new RegExp(
    `(^|\\n)!\\[[^\\]]*\\]\\(asset:\\/\\/${escapedKey}(?:\\s+"[^"]*")?\\)[^\\n]*(?:\\n(?:\\s*\\n)*>\\s*\\*\\*(?:图示解析|待核对图示)\\*\\*[^\\n]*(?:\\n>[^\\n]*)*)?`,
    'g'
  )
  const next = draftContent.value.replace(blockPattern, '$1').replace(/\n{3,}/g, '\n\n')
  if (next === draftContent.value) {
    ElMessage.warning('当前草稿中未找到该插图引用。')
    return
  }
  undoSnapshot.value = draftContent.value
  draftContent.value = next.trim() + '\n'
  ElMessage.info('已移除该插图及关联说明，请点击「保存微调」或「切分入库」生效')
}

/** 将已移除的插图重新追加回草稿末尾，方便误删后恢复。 */
function reinsertAssetToDraft(asset) {
  if (!editable.value) return
  undoSnapshot.value = draftContent.value
  const label = asset.captionText?.slice(0, 30) || `第 ${asset.pdfPage || '?'} 页插图`
  const lines = [`![${label}](asset://${asset.assetKey})`]
  if (asset.captionText) {
    lines.push(`> **图示解析**：${asset.captionText}`)
  }
  const base = draftContent.value.replace(/\s+$/, '')
  draftContent.value = `${base}\n\n${lines.join('\n')}\n`
}

/** 撤销最近一次快捷删图/插图操作，或还原到最近一次已保存正文。 */
function undoLastAssetAction() {
  if (undoSnapshot.value == null) return
  draftContent.value = undoSnapshot.value
  undoSnapshot.value = null
}

/** 将草稿重置为最近一次已保存的服务器正文。 */
function resetDraftToSaved() {
  if (!markdownData.value) return
  undoSnapshot.value = null
  draftContent.value = markdownData.value.content || ''
}
</script>

<template>
  <section class="cm-card md-workbench">
    <header class="wb-head">
      <div>
        <h2>标准化图文 Markdown 审校工作台</h2>
        <p class="wb-sub">
          <template v-if="isDirectTextFormat">
            当前为文本/Markdown 资料，免消耗云端解析额度，可直接在下方审校后按 80 字重叠整篇切分入库。
          </template>
          <template v-else-if="isImageFormat">
            当前为单图资料，建议补充文字描述后直接纳入知识库检索。
          </template>
          <template v-else>
            原件完整保留供学生阅读；可仅截取目标章节页码并自动跳过空白页后调用 DocMind 转为图文一体的标准 Markdown。
          </template>
        </p>
      </div>
      <div class="wb-status-pills">
        <span class="cm-badge" :class="markdownReady ? 'is-success' : 'is-muted'">
          {{ markdownReady ? '标准 Markdown 已就绪' : '尚未转换标准 Markdown' }}
        </span>
        <span v-if="dirty" class="cm-badge is-warning">有未保存修改</span>
      </div>
    </header>

    <!-- 省额度转换配置与后台任务状态栏 -->
    <div class="wb-toolbar">
      <div v-if="!isDirectTextFormat && !isImageFormat" class="range-group">
        <label class="field-item">
          <span>解析起始页</span>
          <el-input-number
            v-model="pageFrom"
            size="small"
            :min="1"
            :max="version.totalPages || 9999"
            :precision="0"
            placeholder="留空全本"
            controls-position="right"
            :disabled="!editable || markdownJobActive"
          />
        </label>
        <label class="field-item">
          <span>结束页</span>
          <el-input-number
            v-model="pageTo"
            size="small"
            :min="1"
            :max="version.totalPages || 9999"
            :precision="0"
            placeholder="留空全本"
            controls-position="right"
            :disabled="!editable || markdownJobActive"
          />
        </label>
        <el-checkbox v-model="skipBlankPages" :disabled="!editable || markdownJobActive">
          跳过纯空白页（省额度）
        </el-checkbox>
        <span v-if="version.totalPages" class="total-pages-hint">原件共 {{ version.totalPages }} 页</span>
      </div>

      <div class="action-group">
        <el-button
          v-if="!isImageFormat"
          type="primary"
          plain
          size="small"
          :loading="converting || markdownJobActive"
          :disabled="!editable || markdownJobActive || needsExternalAuth"
          @click="triggerConvert"
        >
          {{ markdownReady ? '重新转换标准 Markdown' : isDirectTextFormat ? '初始化标准 Markdown' : '一键转为标准 Markdown（DocMind）' }}
        </el-button>

        <el-button
          v-if="markdownReady"
          size="small"
          :loading="saving"
          :disabled="!editable || !dirty"
          @click="saveMarkdown(false)"
        >
          保存微调
        </el-button>

        <el-button
          v-if="markdownReady"
          type="primary"
          size="small"
          :loading="chunking || chunkJobActive"
          :disabled="!editable || chunkJobActive"
          @click="generateChunksFromMarkdown"
        >
          {{ dirty ? '保存微调并切分入库' : '按标准 Markdown 切分入库' }}
        </el-button>

        <el-button
          v-if="canJumpToChunks"
          link
          type="primary"
          size="small"
          @click="emit('open-chunks')"
        >
          前往切片质检与一键发布 →
        </el-button>
      </div>
    </div>

    <p v-if="needsExternalAuth" class="wb-warn">
      当前资料未勾选「允许第三方文档解析」，无法调用阿里云 DocMind。若需转换请重新上传版本并勾选授权，或上传 .md 文件直通。
    </p>

    <div v-if="markdownJob || chunkJob" class="job-strip">
      <span v-if="markdownJob" class="job-pill">
        转换任务：<strong>{{ jobLabels[markdownJob.status] || markdownJob.status }}</strong>
        <span v-if="markdownJob.errorSummary">（{{ markdownJob.errorSummary }}）</span>
        <el-button v-if="markdownJob.retryable" :disabled="retrying" link type="primary" size="small" @click="retryJob(markdownJob)">
          重试
        </el-button>
      </span>
      <span v-if="chunkJob" class="job-pill">
        切分任务：<strong>{{ chunkJob.status === 'SUCCEEDED' ? '切分完成' : jobLabels[chunkJob.status] || chunkJob.status }}</strong>
        <span v-if="chunkJob.errorSummary">（{{ chunkJob.errorSummary }}）</span>
        <el-button v-if="chunkJob.retryable" :disabled="retrying" link type="primary" size="small" @click="retryJob(chunkJob)">
          重试
        </el-button>
      </span>
    </div>

    <p v-if="errorMessage" class="wb-error" role="alert">{{ errorMessage }}</p>

    <!-- 已抽取插图缩略条：支持一眼识别与一键从正文连同图示说明一并移除 -->
    <section v-if="markdownReady && assetsWithStatus.length" class="asset-strip">
      <div class="asset-strip-head">
        <span class="asset-title">已保留插图资产（{{ assetsWithStatus.filter(a => a.referenced).length }}/{{ assetsWithStatus.length }} 引用中）</span>
        <div class="asset-strip-tools">
          <el-button v-if="undoSnapshot !== null" link type="primary" size="small" :disabled="!editable" @click="undoLastAssetAction">
            撤销最近移除
          </el-button>
          <el-button v-if="dirty" link size="small" :disabled="!editable" @click="resetDraftToSaved">
            放弃未保存改动
          </el-button>
        </div>
      </div>
      <div class="asset-list">
        <article v-for="asset in assetsWithStatus" :key="asset.assetId" class="asset-card" :class="{ 'is-removed': !asset.referenced }">
          <img :src="asset.url" :alt="asset.captionText || asset.assetKey" loading="lazy" />
          <div class="asset-meta">
            <div class="asset-line">
              <span class="asset-page">第 {{ asset.pdfPage || '?' }} 页</span>
              <span class="asset-state">{{ asset.referenced ? '正文中' : '已移除' }}</span>
            </div>
            <p class="asset-cap" :title="asset.captionText">{{ asset.captionText || asset.assetKey }}</p>
            <el-button
              v-if="asset.referenced"
              type="danger"
              plain
              size="small"
              :disabled="!editable"
              @click="removeAssetFromDraft(asset)"
            >
              从正文移除
            </el-button>
            <el-button
              v-else
              plain
              size="small"
              :disabled="!editable"
              @click="reinsertAssetToDraft(asset)"
            >
              重新插入
            </el-button>
          </div>
        </article>
      </div>
    </section>

    <!-- 标准 Markdown 图文预览与微调编辑区 -->
    <template v-if="markdownReady">
      <div class="editor-bar">
        <div class="editor-meta">
          <span>审校视图</span>
          <span v-if="markdownData?.ingestPageFrom || markdownData?.ingestPageTo" class="meta-chip">
            已转换范围：第 {{ markdownData.ingestPageFrom || 1 }} – {{ markdownData.ingestPageTo || markdownData.totalPages || '?' }} 页
          </span>
          <span v-if="undoSnapshot !== null && !assetsWithStatus.length" class="meta-chip">
            <el-button link type="primary" size="small" @click="undoLastAssetAction">撤销最近移除</el-button>
          </span>
        </div>
        <el-segmented v-model="viewMode" :options="viewModeOptions" size="small" />
      </div>

      <div class="editor-grid" :class="`mode-${viewMode}`">
        <div v-if="viewMode !== 'preview'" class="source-pane">
          <div class="pane-label">标准 Markdown 源码（可删除多余目录页、修订错别字或删减公式噪声）</div>
          <el-input
            v-model="draftContent"
            type="textarea"
            :rows="18"
            resize="vertical"
            :readonly="!candidate"
            placeholder="标准化 Markdown 内容将显示在这里..."
          />
        </div>

        <div v-if="viewMode !== 'edit'" class="preview-pane">
          <div class="pane-label">图文一体渲染预览（入库切分与 RAG 召回即以此文本及插图说明为准）</div>
          <div class="md-preview" v-html="renderedHtml || '<p class=empty-md>暂无正文内容</p>'" />
        </div>
      </div>
    </template>

    <el-empty
      v-else-if="!loading && !markdownJobActive"
      description="尚未生成标准化图文 Markdown。请确认上方的省额度页码范围后点击「一键转为标准 Markdown」。"
      :image-size="68"
    />
  </section>
</template>

<style scoped>
.md-workbench {
  display: grid;
  gap: 14px;
}

.wb-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
  flex-wrap: wrap;
}

.wb-head h2 {
  margin: 0;
  font-size: 16px;
}

.wb-sub {
  margin: 4px 0 0;
  color: var(--cm-muted);
  font-size: 13px;
  line-height: 1.5;
}

.wb-status-pills {
  display: flex;
  gap: 8px;
  align-items: center;
  flex-wrap: wrap;
}

.cm-badge {
  padding: 3px 10px;
  border-radius: 999px;
  font-size: 12px;
  font-weight: 600;
}

.cm-badge.is-success {
  background: rgba(19, 111, 99, 0.1);
  color: var(--cm-primary);
}

.cm-badge.is-muted {
  background: var(--cm-surface-soft);
  color: var(--cm-muted);
}

.cm-badge.is-warning {
  background: rgba(180, 114, 24, 0.14);
  color: #8f5708;
}

.wb-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding: 10px 12px;
  background: var(--cm-surface-soft);
  border-radius: 10px;
}

.range-group,
.action-group {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.field-item {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  color: var(--cm-ink-soft);
}

.field-item :deep(.el-input-number) {
  width: 112px;
}

.total-pages-hint {
  font-size: 12px;
  color: var(--cm-muted);
}

.wb-warn {
  margin: 0;
  padding: 8px 12px;
  border-radius: 8px;
  background: rgba(180, 114, 24, 0.1);
  color: #8f5708;
  font-size: 13px;
}

.wb-error {
  margin: 0;
  color: var(--cm-danger);
  font-size: 13px;
}

.job-strip {
  display: flex;
  gap: 16px;
  flex-wrap: wrap;
  font-size: 13px;
  color: var(--cm-muted);
}

.job-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.asset-strip {
  display: grid;
  gap: 8px;
  padding: 10px 12px;
  border: 1px solid var(--cm-border);
  border-radius: 10px;
  background: #fcfaf6;
}

.asset-strip-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.asset-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--cm-ink);
}

.asset-strip-tools {
  display: flex;
  gap: 8px;
}

.asset-list {
  display: flex;
  gap: 10px;
  overflow-x: auto;
  padding-bottom: 4px;
}

.asset-card {
  flex: 0 0 210px;
  display: grid;
  gap: 6px;
  padding: 8px;
  border-radius: 8px;
  border: 1px solid var(--cm-border);
  background: #fff;
}

.asset-card.is-removed {
  opacity: 0.65;
  border-style: dashed;
}

.asset-card img {
  width: 100%;
  height: 104px;
  object-fit: contain;
  border-radius: 6px;
  background: #f5f2eb;
}

.asset-meta {
  display: grid;
  gap: 4px;
}

.asset-line {
  display: flex;
  justify-content: space-between;
  font-size: 12px;
  color: var(--cm-muted);
}

.asset-cap {
  margin: 0;
  font-size: 12px;
  line-height: 1.4;
  color: var(--cm-ink-soft);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.editor-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.editor-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  font-weight: 600;
}

.meta-chip {
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--cm-surface-soft);
  color: var(--cm-muted);
  font-weight: 400;
  font-size: 12px;
}

.editor-grid {
  display: grid;
  gap: 14px;
}

.editor-grid.mode-split {
  grid-template-columns: repeat(2, minmax(0, 1fr));
}

.source-pane,
.preview-pane {
  display: grid;
  gap: 6px;
  align-content: start;
  min-width: 0;
}

.pane-label {
  font-size: 12px;
  color: var(--cm-muted);
}

.source-pane :deep(textarea) {
  font-family: 'Cascadia Mono', 'Consolas', monospace;
  font-size: 13px;
  line-height: 1.6;
}

.md-preview {
  min-height: 380px;
  max-height: 540px;
  overflow: auto;
  padding: 14px 16px;
  border: 1px solid var(--cm-border);
  border-radius: 8px;
  background: #fff;
  font-size: 14px;
  line-height: 1.75;
}

.md-preview :deep(img) {
  max-width: 100%;
  max-height: 300px;
  object-fit: contain;
  border-radius: 8px;
  border: 1px solid var(--cm-border);
  background: #faf8f4;
  padding: 4px;
}

.md-preview :deep(blockquote) {
  margin: 8px 0;
  padding: 6px 12px;
  border-left: 3px solid var(--cm-primary);
  background: var(--cm-surface-soft);
  color: var(--cm-ink-soft);
  border-radius: 0 6px 6px 0;
}

.md-preview :deep(.md-page-divider) {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 14px 0 8px;
  color: var(--cm-muted);
  font-size: 12px;
}

.md-preview :deep(.md-page-divider)::before,
.md-preview :deep(.md-page-divider)::after {
  content: '';
  flex: 1;
  height: 1px;
  background: var(--cm-border);
}

.md-preview :deep(.md-table-wrap) {
  overflow-x: auto;
  margin: 8px 0;
}

.md-preview :deep(table) {
  border-collapse: collapse;
  width: 100%;
  font-size: 13px;
}

.md-preview :deep(th),
.md-preview :deep(td) {
  border: 1px solid var(--cm-border);
  padding: 6px 10px;
  text-align: left;
}

@media (max-width: 960px) {
  .editor-grid.mode-split {
    grid-template-columns: 1fr;
  }
}
</style>
