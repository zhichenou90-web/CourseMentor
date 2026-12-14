<script setup>
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { ChatDotRound, Document, Reading, TopRight } from '@element-plus/icons-vue'
import { documentData, documentError, resolveFormatMeta, resolvePreviewType } from '../../api/documents'
import { useAuthStore } from '../../stores/auth'
import CourseDocumentViewer from './CourseDocumentViewer.vue'

const props = defineProps({
  courseId: { type: String, required: true },
  chapterId: { type: String, default: '' }
})

const emit = defineEmits(['ask-ai', 'reading-change'])

const loading = ref(true)
const results = ref()
const errorMessage = ref('')
const readingDoc = ref(null)
const viewerRef = ref(null)
let loadSeq = 0
let openSeq = 0
const auth = useAuthStore()
const readingKey = computed(() => `cm:reading:${auth.user?.userId}:${props.courseId}`)

/** 只在本标签页保留版本与物理页码，不缓存原文或临时引用链接。 */
function rememberPage(page) {
  const doc = readingDoc.value
  if (!auth.user?.userId || !doc || doc.previewType !== 'PDF') return
  try {
    sessionStorage.setItem(readingKey.value, JSON.stringify({ versionId: doc.versionId, page }))
  } catch {
    // 浏览器禁止存储时仍可正常翻页。
  }
}

/** 主动返回列表后，刷新也停留在列表。 */
function closeReader() {
  openSeq++
  readingDoc.value = null
  try {
    sessionStorage.removeItem(readingKey.value)
  } catch {
    // 无存储权限时只关闭当前阅读器。
  }
}

/** 通过学生资料接口重新确认同一版本仍可阅读，防止旧记录打开下架资料。 */
async function restoreReader() {
  const seq = openSeq
  try {
    const saved = JSON.parse(sessionStorage.getItem(readingKey.value) || 'null')
    if (!saved?.versionId || !Number.isInteger(saved.page) || saved.page < 1) return
    const result = await documentData('/courses/' + props.courseId + '/documents', { versionId: saved.versionId })
    if (seq !== openSeq) return
    const doc = result.items.find(item => String(item.versionId) === String(saved.versionId))
    if (doc) await openInlineDoc(doc, saved.page)
    else closeReader()
  } catch {
    // 读取失败时保留资料列表作为入口。
  }
}

const visibleItems = computed(() => results.value?.items || [])

/** 构造后端实时校验授权的资料网页内预览地址（PPTX/DOCX 自动输出转码后 PDF）。 */
function preview(item, withPageAnchor = false) {
  const base = '/api/v1/courses/' + props.courseId + '/documents/' + item.documentId + '/versions/' + item.versionId + '/preview'
  return withPageAnchor && resolvePreviewType(item) === 'PDF' ? `${base}#page=1` : base
}

/** 在当前课程资料区域内开启沉浸式阅读并定位到目标页码（同资料复用已加载流，秒级跳转）。 */
async function openInlineDoc(item, page) {
  const seq = ++openSeq
  const nextUrl = item.previewUrl || preview(item, false)
  const targetPage = Math.max(1, Number(page ?? item?.page) || 1)
  const sameDoc =
    readingDoc.value &&
    (readingDoc.value.previewUrl === nextUrl ||
      (item.documentId &&
        item.versionId &&
        String(readingDoc.value.documentId) === String(item.documentId) &&
        String(readingDoc.value.versionId) === String(item.versionId)))

  if (sameDoc) {
    readingDoc.value = {
      ...readingDoc.value,
      fallbackUrl: item.fallbackUrl || readingDoc.value.fallbackUrl,
      page: targetPage,
      sectionTitle: item.sectionTitle || '',
      quoteText: item.quoteText || '',
      citationBadge: item.citationBadge || ''
    }
    await nextTick()
    if (viewerRef.value?.jumpToCitation) {
      viewerRef.value.jumpToCitation({
        sectionTitle: item.sectionTitle || '',
        quoteText: item.quoteText || '',
        page: targetPage,
        badge: item.citationBadge || ''
      })
    } else if (readingDoc.value.previewType === 'MARKDOWN' && item.sectionTitle) {
      viewerRef.value?.jumpToSection(item.sectionTitle)
    } else {
      viewerRef.value?.jumpToPage(targetPage)
    }
    return
  }
  let metadata = item
  if (!item.printedPages && item.versionId && resolvePreviewType(item) === 'PDF') {
    const match = visibleItems.value.find(doc => String(doc.versionId) === String(item.versionId))
    if (match) metadata = match
    else {
      try {
        const result = await documentData('/courses/' + props.courseId + '/documents', { versionId: item.versionId })
        metadata = result.items.find(doc => String(doc.versionId) === String(item.versionId)) || item
      } catch {
        // 原件预览接口仍会独立校验权限。
      }
      if (seq !== openSeq) return
    }
  }
  readingDoc.value = {
    printedPages: metadata.printedPages || {},
    documentId: item.documentId,
    versionId: item.versionId,
    title: item.title,
    chapterTitle: item.chapterTitle || '',
    sourceFormat: item.sourceFormat || 'PDF',
    previewType: resolvePreviewType(item),
    previewUrl: nextUrl,
    fallbackUrl: item.fallbackUrl || (resolvePreviewType(item) === 'PDF' ? `${nextUrl}#page=${targetPage}` : nextUrl),
    page: targetPage,
    sectionTitle: item.sectionTitle || '',
    quoteText: item.quoteText || '',
    citationBadge: item.citationBadge || ''
  }
}

/** 联动右侧 AI 伴学分屏总结该资料核心考点。 */
function askAiAboutDoc(item) {
  const pType = resolvePreviewType(item)
  const locHint = pType === 'PDF' ? '并标注出处页码' : '并标注出处小节'
  emit('ask-ai', {
    text: `请结合课程资料《${item.title}》的核心内容，帮我总结本资料最重要的知识点、公式或算法易错点，${locHint}。`,
    chapterId: item.chapterId || ''
  })
}

/** 从页内阅读器顶部直接向右侧 AI 伴学提问当前阅读页面内容。 */
function askAiFromViewer(payload) {
  const pdfPage = Number(payload?.page || 0)
  const pageDesc = pdfPage > 0 ? `第 ${pdfPage} 页` : '核心内容'
  const pageFocus = pdfPage > 0 && readingDoc.value?.versionId
    ? {
        documentId: String(readingDoc.value.documentId || ''),
        versionId: String(readingDoc.value.versionId),
        pdfPage,
        title: payload?.title || readingDoc.value.title || ''
      }
    : null
  emit('ask-ai', {
    text: `我正在课程资料阅读器中查看《${payload.title}》的${pageDesc}，请结合教材原文帮我讲解这一页的重点知识、公式推导和常见易错点。`,
    chapterId: '',
    pageFocus
  })
}

watch([() => props.courseId, () => props.chapterId], () => {
  void load(1)
})

watch(readingDoc, val => {
  emit('reading-change', Boolean(val))
}, { immediate: true })

watch(() => props.courseId, () => {
  readingDoc.value = null
})

onMounted(() => {
  void load(1)
  void restoreReader()
})

defineExpose({
  openDocument: openInlineDoc
})
/** 加载当前课程及可选章节范围获准展示的已发布正式资料（带请求序号防并发覆盖）。 */
async function load(page = results.value?.page || 1) {
  const seq = ++loadSeq
  loading.value = true
  errorMessage.value = ''
  try {
    const params = {
      page,
      ...(props.chapterId ? { chapterId: props.chapterId } : {})
    }
    const res = await documentData('/courses/' + props.courseId + '/documents', params)
    if (seq === loadSeq) results.value = res
  } catch (error) {
    if (seq === loadSeq) errorMessage.value = documentError(error)
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}
</script>

<template>
  <section class="course-documents" :aria-busy="loading">
    <CourseDocumentViewer
      v-if="readingDoc"
      ref="viewerRef"
      :title="readingDoc.title"
      :chapter-title="readingDoc.chapterTitle"
      :source-format="readingDoc.sourceFormat"
      :preview-type="readingDoc.previewType"
      :preview-url="readingDoc.previewUrl"
      :fallback-url="readingDoc.fallbackUrl"
      :initial-page="readingDoc.page"
      :initial-section="readingDoc.sectionTitle || ''"
      :initial-quote="readingDoc.quoteText || ''"
      :initial-quote-badge="readingDoc.citationBadge || ''"
      :printed-pages="readingDoc.printedPages"
      @page-change="rememberPage"
      @back="closeReader"
      @ask-ai="askAiFromViewer"
    />

    <template v-else>
      <div class="cm-section-head">
        <div>
          <h3 class="cm-section-title">课程已发布资料</h3>
        </div>
        <el-button size="small" @click="load()">刷新资料</el-button>
      </div>

      <el-alert v-if="errorMessage" type="error" :title="errorMessage" :closable="false" show-icon>
        <template #default>
          <el-button link type="primary" @click="load()">重试加载</el-button>
        </template>
      </el-alert>

      <div v-else v-loading="loading" class="doc-grid">
        <el-empty
          v-if="!loading && !visibleItems.length"
          :description="props.chapterId ? '当前章节暂无可预览的已发布资料' : '当前课程暂无可预览的已发布资料'"
        />

        <article
          v-for="item in visibleItems"
          :key="item.documentId"
          class="doc-card clickable"
          @click="openInlineDoc(item, 1)"
        >
          <div class="doc-top">
            <span class="doc-badge">{{ resolveFormatMeta(item.sourceFormat).short }}</span>
            <span class="doc-chapter">{{ item.chapterTitle || '整门课程 · 各章通用' }}</span>
          </div>
          <h4 class="doc-title">{{ item.title }}</h4>
          <p class="doc-source">{{ item.sourceLabel || '课程授权教学资料' }}</p>
          <div class="doc-actions" @click.stop>
            <div class="doc-left-ops">
              <el-button size="small" type="primary" :icon="Reading" @click="openInlineDoc(item, 1)">
                页内阅读
              </el-button>
              <a class="ext-icon-link" :href="preview(item, true)" target="_blank" rel="noopener" title="在新标签页打开原件">
                <el-icon><TopRight /></el-icon>
              </a>
            </div>
            <el-button size="small" type="primary" plain :icon="ChatDotRound" @click="askAiAboutDoc(item)">
              问 AI
            </el-button>
          </div>
        </article>
      </div>

      <div v-if="results && results.total > results.pageSize" class="pager">
        <el-pagination
          background
          layout="prev, pager, next, jumper"
          :current-page="results.page"
          :page-size="results.pageSize"
          :total="results.total"
          @current-change="load"
        />
      </div>
    </template>
  </section>
</template>

<style scoped>
.course-documents {
  display: grid;
  gap: 14px;
}

.doc-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(290px, 1fr));
  gap: 14px;
  min-height: 110px;
}

.doc-card {
  background: var(--cm-surface);
  border: 1px solid var(--cm-border);
  border-radius: 12px;
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  box-shadow: var(--cm-shadow-sm);
  transition: border-color 0.16s ease, box-shadow 0.16s ease, transform 0.16s ease;
}

.doc-card.clickable {
  cursor: pointer;
}

.doc-card.clickable:hover {
  border-color: var(--cm-primary-border);
  box-shadow: var(--cm-shadow);
  transform: translateY(-2px);
}

.doc-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.doc-badge {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  color: var(--cm-muted);
  font-size: 11.5px;
  font-weight: 600;
}

.doc-chapter {
  font-size: 12px;
  color: var(--cm-muted);
}

.doc-title {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
  color: var(--cm-ink);
  line-height: 1.45;
}

.doc-source {
  margin: 0;
  font-size: 12.5px;
  color: var(--cm-muted);
  flex: 1;
}

.doc-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding-top: 10px;
  border-top: 1px dashed var(--cm-border);
}

.doc-left-ops {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.ext-icon-link {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: 6px;
  color: var(--cm-muted);
  border: 1px solid transparent;
}

.ext-icon-link:hover {
  color: var(--cm-primary);
  border-color: var(--cm-border);
  background: var(--cm-surface-soft);
}

.pager {
  display: flex;
  justify-content: flex-end;
}
</style>
