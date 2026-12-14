<script setup>
import { computed, reactive, ref } from 'vue'
import { Document, UploadFilled } from '@element-plus/icons-vue'
import http from '../../api/http'
import { documentBase, documentError, resolveFormatMeta } from '../../api/documents'

const props = defineProps({ courseId: { type: String, required: true }, chapters: { type: Array, required: true } })
const emit = defineEmits(['close', 'uploaded'])
const title = ref('')
const chapterId = ref('')
const ingestPageFrom = ref(null)
const ingestPageTo = ref(null)
const sourceNote = ref('')
const licenseNote = ref('')
const allowedScope = reactive({
  localDemoUse: false,
  studentPreviewAllowed: false,
  externalTextProcessingAllowed: false,
  externalImageProcessingAllowed: false
})
const maxPdfMiB = 100
const file = ref()
const fileInput = ref(null)
const dragging = ref(false)
const fileRevision = ref(0)
const detectedFormat = ref('PDF')
const busy = ref(false)
const errorMessage = ref('')
let signature
let operationKey

const showPageRange = computed(() => !['MD', 'TXT', 'IMAGE'].includes(detectedFormat.value))
const detectedMeta = computed(() => resolveFormatMeta(detectedFormat.value))
const formatHintText = computed(() => {
  if (detectedFormat.value === 'PPTX' || detectedFormat.value === 'DOCX') {
    return '上传仅在本地使用 LibreOffice 转出预览 PDF 并扫描页数（0 云端额度消耗）；完整原件保留供学生阅读，随后可在详情页按目标页码区间触发 DocMind 标准 Markdown 转换。'
  }
  if (detectedFormat.value === 'MD' || detectedFormat.value === 'TXT') {
    return 'Markdown / 文本资料免消耗云端 DocMind 额度，上传后将自动生成可审校的标准 Markdown 草稿，可直接微调并按 80 字重叠整篇切分入库。'
  }
  if (detectedFormat.value === 'IMAGE') {
    return '图片资料将在网页内原生缩放展示；建议上传后在切片校对环节补充文字说明以利检索。'
  }
  return '上传 PDF 时仅做本地免费扫描（不耗云端 DocMind 额度）；填写下方起始/结束页可在后续转 Markdown 时跳过封面、版权页与目录并自动剔除空白页，完整原件仍保留供受权学生在线阅读。'
})

/** 根据文件扩展名与 MIME 类型识别受支持的资料格式。 */
function detectFileFormat(nextFile) {
  const name = (nextFile?.name || '').toLowerCase()
  const type = (nextFile?.type || '').toLowerCase()
  if (name.endsWith('.pdf') || type === 'application/pdf') return 'PDF'
  if (name.endsWith('.pptx') || type.includes('presentationml')) return 'PPTX'
  if (name.endsWith('.docx') || type.includes('wordprocessingml')) return 'DOCX'
  if (name.endsWith('.md') || name.endsWith('.markdown') || type === 'text/markdown') return 'MD'
  if (name.endsWith('.txt') || type === 'text/plain') return 'TXT'
  if (/\.(png|jpe?g|webp)$/.test(name) || ['image/png', 'image/jpeg', 'image/webp'].includes(type)) return 'IMAGE'
  return ''
}

/** 校验并记录选中的多格式资料原件，若资料名称留空则自动回填文件名。 */
function setPickedFile(nextFile) {
  if (!nextFile) return
  const fmt = detectFileFormat(nextFile)
  if (!fmt) {
    errorMessage.value = '暂不支持该文件格式，请选择 PDF、PPTX、DOCX、Markdown、TXT 或常见图片（PNG/JPEG/WebP）。'
    return
  }
  errorMessage.value = ''
  file.value = nextFile
  detectedFormat.value = fmt
  fileRevision.value += 1
  if (['MD', 'TXT', 'IMAGE'].includes(fmt)) {
    ingestPageFrom.value = null
    ingestPageTo.value = null
  }
  if (!title.value.trim()) {
    title.value = (nextFile.name || '').replace(/\.(pdf|pptx|docx|markdown|md|txt|png|jpe?g|webp)$/i, '').slice(0, 255)
  }
}

/** 保存通过点击文件对话框选中的 PDF。 */
function pick(event) {
  setPickedFile(event.target.files?.[0])
  event.target.value = ''
}

/** 处理拖拽放入 PDF 原件的事件。 */
function onDrop(event) {
  dragging.value = false
  setPickedFile(event.dataTransfer?.files?.[0])
}

/** 清空已选择的 PDF 文件以便重新选择。 */
function clearPickedFile() {
  file.value = undefined
  fileRevision.value += 1
}

/** 将字节大小格式化为 MiB 字符串。 */
function formatSize(bytes) {
  return `${(Number(bytes || 0) / (1024 * 1024)).toFixed(2)} MiB`
}

/** 校验上传表单并提交原件与 JSON 元数据，同一请求重试时复用幂等键。 */
async function submit() {
  if (busy.value) return
  errorMessage.value = ''
  if (!file.value || file.value.size > maxPdfMiB * 1024 * 1024
      || !title.value.trim() || !sourceNote.value.trim() || !licenseNote.value.trim()) {
    errorMessage.value = `请填写标题、来源和授权说明，并选择 ${maxPdfMiB} MiB 以内的受支持资料文件。`
    return
  }

  const hasFrom = ingestPageFrom.value !== null && ingestPageFrom.value !== ''
  const hasTo = ingestPageTo.value !== null && ingestPageTo.value !== ''
  if (hasFrom !== hasTo || (hasFrom && (ingestPageFrom.value < 1 || ingestPageTo.value < ingestPageFrom.value || ingestPageTo.value > 500))) {
    errorMessage.value = '入库页码范围须成对填写，且起始页不大于结束页（1–500）。'
    return
  }

  const metadata = {
    title: title.value.trim(), chapterId: chapterId.value || null,
    ingestPageFrom: hasFrom ? Number(ingestPageFrom.value) : null,
    ingestPageTo: hasTo ? Number(ingestPageTo.value) : null,
    sourceNote: sourceNote.value.trim(), licenseNote: licenseNote.value.trim(), allowedScope
  }
  const encodedMetadata = JSON.stringify(metadata)
  const currentSignature = `${fileRevision.value}:${encodedMetadata}`
  if (signature !== currentSignature) {
    operationKey = crypto.randomUUID()
    signature = currentSignature
  }
  const body = new FormData()
  body.append('file', file.value)
  body.append('metadata', new Blob([encodedMetadata], { type: 'application/json' }))
  busy.value = true
  try {
    const { data } = await http.post(documentBase(props.courseId) + '/documents', body, {
      timeout: 120000,
      headers: { 'Idempotency-Key': operationKey }
    })
    emit('uploaded', data.data)
  } catch (error) {
    errorMessage.value = documentError(error)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <el-dialog :model-value="true" title="上传课程资料" width="min(94vw, 560px)"
             :close-on-click-modal="false" :close-on-press-escape="!busy" :show-close="!busy" @close="emit('close')">
    <form class="upload-form" @submit.prevent="submit">
      <label for="document-file">课程资料原件（支持 PDF / PPTX / DOCX / MD / TXT / 图片，最大 {{ maxPdfMiB }} MiB）</label>
      <div
        class="pdf-dropzone"
        :class="{ dragging, filled: Boolean(file) }"
        role="button"
        tabindex="0"
        @click="fileInput?.click()"
        @keydown.enter.prevent="fileInput?.click()"
        @dragover.prevent="dragging = true"
        @dragleave="dragging = false"
        @drop.prevent="onDrop"
      >
        <input
          ref="fileInput"
          id="document-file"
          type="file"
          accept=".pdf,.pptx,.docx,.md,.markdown,.txt,.png,.jpg,.jpeg,.webp,application/pdf,application/vnd.openxmlformats-officedocument.presentationml.presentation,application/vnd.openxmlformats-officedocument.wordprocessingml.document,text/markdown,text/plain,image/png,image/jpeg,image/webp"
          hidden
          @change="pick"
        >
        <template v-if="!file">
          <el-icon class="dz-icon"><UploadFilled /></el-icon>
          <p class="dz-title">拖拽文件到此区域，或点击选择课程资料</p>
          <span class="dz-sub">支持 PDF 讲义、PPTX/DOCX 课件（后台转 PDF）、Markdown/TXT 与 PNG/JPG/WebP</span>
        </template>
        <div v-else class="dz-file">
          <el-icon class="dz-file-icon"><Document /></el-icon>
          <div class="dz-file-meta">
            <strong>{{ file.name }}</strong>
            <span>{{ detectedMeta.label }} · {{ formatSize(file.size) }}</span>
          </div>
          <div class="dz-file-ops" @click.stop>
            <el-button size="small" link type="primary" @click="fileInput?.click()">更换</el-button>
            <el-button size="small" link type="danger" @click="clearPickedFile">移除</el-button>
          </div>
        </div>
      </div>
      <label for="document-title">资料名称</label>
      <el-input id="document-title" v-model="title" maxlength="255" required />
      <label for="document-chapter">关联章节</label>
      <el-select id="document-chapter" v-model="chapterId" placeholder="整门课程（可选）" clearable>
        <el-option v-for="chapter in chapters.filter(item => item.enabled)" :key="chapter.chapterId"
                   :label="chapter.title" :value="chapter.chapterId" />
      </el-select>
      <div v-if="showPageRange" class="page-range">
        <label>DocMind 省额度起始页（选填）
          <el-input-number v-model="ingestPageFrom" :min="1" :max="9999" :precision="0" placeholder="留空表示全本" controls-position="right" />
        </label>
        <label>DocMind 省额度结束页（选填）
          <el-input-number v-model="ingestPageTo" :min="1" :max="9999" :precision="0" placeholder="留空表示全本" controls-position="right" />
        </label>
      </div>
      <p class="hint">{{ formatHintText }}</p>
      <label for="document-source">资料来源</label>
      <el-input id="document-source" v-model="sourceNote" maxlength="512" required />
      <label for="document-license">授权说明</label>
      <el-input id="document-license" v-model="licenseNote" type="textarea" :rows="2" maxlength="512" required />
      <fieldset>
        <legend>已获准用途（可多选）</legend>
        <el-checkbox v-model="allowedScope.localDemoUse">本地演示</el-checkbox>
        <el-checkbox v-model="allowedScope.studentPreviewAllowed">学生预览</el-checkbox>
        <el-checkbox v-model="allowedScope.externalTextProcessingAllowed">允许第三方文本/文档解析（DocMind / 百炼）</el-checkbox>
        <el-checkbox v-model="allowedScope.externalImageProcessingAllowed">第三方图片处理</el-checkbox>
      </fieldset>
      <p v-if="errorMessage" role="alert" class="error">{{ errorMessage }}</p>
      <div class="actions">
        <el-button :disabled="busy" @click="emit('close')">取消</el-button>
        <el-button type="primary" native-type="submit" :loading="busy">上传并解析</el-button>
      </div>
    </form>
  </el-dialog>
</template>

<style scoped>
.upload-form { display: grid; gap: 10px; }
.pdf-dropzone {
  border: 1.5px dashed var(--cm-border-strong);
  border-radius: 10px;
  background: var(--cm-surface-soft);
  padding: 18px 16px;
  text-align: center;
  cursor: pointer;
  display: grid;
  justify-items: center;
  gap: 4px;
  transition: border-color 0.16s ease, background 0.16s ease;
}
.pdf-dropzone:hover,
.pdf-dropzone.dragging {
  border-color: var(--cm-primary);
  background: var(--cm-primary-soft);
}
.pdf-dropzone.filled {
  border-style: solid;
  border-color: var(--cm-primary-border);
  text-align: left;
  justify-items: stretch;
  padding: 12px 14px;
}
.dz-icon { font-size: 28px; color: var(--cm-primary); }
.dz-title { margin: 2px 0 0; font-size: 13.5px; font-weight: 700; color: var(--cm-ink); }
.dz-sub { font-size: 12px; color: var(--cm-muted); }
.dz-file { display: flex; align-items: center; gap: 10px; }
.dz-file-icon { font-size: 24px; color: var(--cm-primary); flex-shrink: 0; }
.dz-file-meta { flex: 1; min-width: 0; display: grid; gap: 2px; }
.dz-file-meta strong { font-size: 13.2px; color: var(--cm-ink); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.dz-file-meta span { font-size: 12px; color: var(--cm-muted); }
.dz-file-ops { display: flex; align-items: center; gap: 4px; flex-shrink: 0; }
.page-range { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
.page-range label { display: grid; gap: 4px; font-size: 13px; }
.hint { margin: -4px 0 2px; font-size: 12px; color: var(--cm-muted); }
fieldset { border: 1px solid var(--cm-border); margin: 4px 0 0; border-radius: 8px; min-width: 0; }
.error { color: var(--cm-danger); margin: 0; }
.actions { display: flex; justify-content: flex-end; }
</style>
