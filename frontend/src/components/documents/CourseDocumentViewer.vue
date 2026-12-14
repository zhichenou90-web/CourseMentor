<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { ArrowLeft, ChatDotRound, FullScreen, ScaleToOriginal, TopRight, ZoomIn, ZoomOut } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import http from '../../api/http'
import { documentError, resolveFormatMeta, resolvePreviewType } from '../../api/documents'
import { Close } from '@element-plus/icons-vue'
import { findBestQuoteBlockIndex, findHeadingTargetIndex, renderSafeMarkdown } from '../../utils/markdown'
import { copyCodeText, handleMarkdownCodeAction } from '../../utils/codeActions'
import PdfCanvasViewer from './PdfCanvasViewer.vue'

const props = defineProps({
  title: { type: String, default: '课程资料' },
  previewUrl: { type: String, required: true },
  fallbackUrl: { type: String, default: '' },
  sourceFormat: { type: String, default: 'PDF' },
  previewType: { type: String, default: '' },
  initialPage: { type: Number, default: 1 },
  initialSection: { type: String, default: '' },
  initialQuote: { type: String, default: '' },
  initialQuoteBadge: { type: String, default: '' },
  printedPages: { type: Object, default: () => ({}) },
  chapterTitle: { type: String, default: '' },
  canAskAi: { type: Boolean, default: true },
  showBack: { type: Boolean, default: true }
})

const emit = defineEmits(['back', 'ask-ai', 'page-change'])

const pdfViewerRef = ref(null)
const markdownArticleRef = ref(null)
const expandedCode = ref(null)
const totalPages = ref(0)
const currentPage = ref(1)
const pageInput = ref(1)
const zoom = ref(1)
const fullscreen = ref(false)

const textLoading = ref(false)
const textError = ref('')
const textContent = ref('')
const imageError = ref('')
const activeQuoteBanner = ref(null)

const effectivePreviewType = computed(() =>
  resolvePreviewType({ previewType: props.previewType, sourceFormat: props.sourceFormat })
)
const formatMeta = computed(() => resolveFormatMeta(props.sourceFormat))
const resolvedFallback = computed(() => {
  if (effectivePreviewType.value === 'PDF') {
    return (props.fallbackUrl || props.previewUrl).split('#')[0] + '#page=' + currentPage.value
  }
  if (props.fallbackUrl) return props.fallbackUrl
  return props.previewUrl
})
const renderedMarkdown = computed(() => (effectivePreviewType.value === 'MARKDOWN' ? renderSafeMarkdown(textContent.value) : ''))

/** 把 `/api/v1/...` 转换成挂在 `http` 实例（自带 baseURL）上的相对请求路径。 */
function apiRelativePath(url) {
  return url.startsWith('/api/v1') ? url.slice('/api/v1'.length) : url
}

/** 读取 Markdown 或纯文本资料原文。 */
async function loadTextBody() {
  if (effectivePreviewType.value !== 'MARKDOWN' && effectivePreviewType.value !== 'TEXT') return
  textLoading.value = true
  textError.value = ''
  textContent.value = ''
  try {
    const res = await http.get(apiRelativePath(props.previewUrl), { responseType: 'text' })
    textContent.value = typeof res.data === 'string' ? res.data : String(res.data || '')
    if (effectivePreviewType.value === 'MARKDOWN' && (props.initialQuote || props.initialSection)) {
      await nextTick()
      jumpToCitation({
        sectionTitle: props.initialSection,
        quoteText: props.initialQuote,
        page: props.initialPage,
        badge: props.initialQuoteBadge
      })
    } else if (effectivePreviewType.value === 'TEXT' && props.initialQuote) {
      activeQuoteBanner.value = { badge: props.initialQuoteBadge || '', text: props.initialQuote }
    }
  } catch (err) {
    textError.value = documentError(err)
  } finally {
    textLoading.value = false
  }
}

let highlightTimer = null

/** 清理 Markdown 阅读区残留的小节/原句高亮标记与内联 <mark> 包装。 */
function clearCitationHighlights(container) {
  if (!container) return
  container.querySelectorAll('.cm-heading-target').forEach(el => el.classList.remove('cm-heading-target'))
  container.querySelectorAll('.cm-quote-target').forEach(el => el.classList.remove('cm-quote-target'))
  container.querySelectorAll('mark.cm-quote-mark').forEach(mark => {
    const parent = mark.parentNode
    if (!parent) return
    parent.replaceChild(document.createTextNode(mark.textContent || ''), mark)
    parent.normalize()
  })
}

/** 收集目标小节管辖区间（至下一个同级或更高级标题为止）内的候选块级 DOM 元素。 */
function collectSectionBlocks(container, allBlocks, targetHeadingEl) {
  if (!targetHeadingEl) return allBlocks
  const headingLevel = Number(targetHeadingEl.tagName.slice(1)) || 1
  const headings = Array.from(
    container.querySelectorAll(
      'h1[data-cm-heading], h2[data-cm-heading], h3[data-cm-heading], h4[data-cm-heading], h5[data-cm-heading], h6[data-cm-heading]'
    )
  )
  const headingIdx = headings.indexOf(targetHeadingEl)
  let nextBoundary = null
  for (let i = headingIdx + 1; i < headings.length; i++) {
    const lvl = Number(headings[i].tagName.slice(1)) || 1
    if (lvl <= headingLevel) {
      nextBoundary = headings[i]
      break
    }
  }
  const scoped = allBlocks.filter(el => {
    const afterStart = Boolean(targetHeadingEl.compareDocumentPosition(el) & Node.DOCUMENT_POSITION_FOLLOWING)
    if (!afterStart) return false
    if (!nextBoundary) return true
    return Boolean(el.compareDocumentPosition(nextBoundary) & Node.DOCUMENT_POSITION_FOLLOWING)
  })
  return scoped.length ? scoped : allBlocks
}

/** 在已定位的块级元素内部寻找单文本节点中的精确引文或核心连续片段并用 <mark> 局部标亮。 */
function highlightQuoteSubstring(blockEl, quoteText) {
  const cleanQuote = String(quoteText || '').replace(/[…]+$/g, '').trim()
  if (cleanQuote.length < 6) return
  const candidateNeedles = [cleanQuote]
  cleanQuote
    .split(/[·，。！？；：]/)
    .map(seg => seg.trim())
    .filter(seg => seg.length >= 8)
    .sort((a, b) => b.length - a.length)
    .slice(0, 3)
    .forEach(seg => candidateNeedles.push(seg))

  const walker = document.createTreeWalker(blockEl, NodeFilter.SHOW_TEXT)
  const textNodes = []
  let cur = walker.nextNode()
  while (cur) {
    if (cur.nodeValue && cur.nodeValue.trim().length >= 4) {
      textNodes.push(cur)
    }
    cur = walker.nextNode()
  }

  for (const needle of candidateNeedles) {
    const lowerNeedle = needle.toLowerCase()
    for (const node of textNodes) {
      const hay = node.nodeValue
      const pos = hay.toLowerCase().indexOf(lowerNeedle)
      if (pos < 0) continue
      const targetNode = pos > 0 ? node.splitText(pos) : node
      if (targetNode.nodeValue.length > needle.length) {
        targetNode.splitText(needle.length)
      }
      const mark = document.createElement('mark')
      mark.className = 'cm-quote-mark'
      targetNode.parentNode?.insertBefore(mark, targetNode)
      mark.appendChild(targetNode)
      return
    }
  }
}

/** 根据引用上下文（小节路径、句级摘录与页码）跳转并高亮原件对应句子；未命中原句时平滑回退到小节定位。 */
function jumpToCitation({ sectionTitle = '', quoteText = '', page = 1, badge = '' } = {}) {
  const cleanQuote = String(quoteText || '').trim()
  if (effectivePreviewType.value === 'PDF') {
    const targetPage = Math.max(1, Number(page) || 1)
    currentPage.value = targetPage
    pageInput.value = targetPage
    pdfViewerRef.value?.jumpToPage(targetPage, true)
    activeQuoteBanner.value = cleanQuote ? { badge: String(badge || ''), text: cleanQuote } : null
    return true
  }

  if (effectivePreviewType.value !== 'MARKDOWN') {
    activeQuoteBanner.value = cleanQuote ? { badge: String(badge || ''), text: cleanQuote } : null
    return Boolean(cleanQuote)
  }

  const container = markdownArticleRef.value
  if (!container) return false
  clearCitationHighlights(container)
  activeQuoteBanner.value = cleanQuote ? { badge: String(badge || ''), text: cleanQuote } : null

  const headings = Array.from(
    container.querySelectorAll(
      'h1[data-cm-heading], h2[data-cm-heading], h3[data-cm-heading], h4[data-cm-heading], h5[data-cm-heading], h6[data-cm-heading]'
    )
  )
  const headingIdx = sectionTitle
    ? findHeadingTargetIndex(
        headings.map(h => ({
          heading: h.getAttribute('data-cm-heading') || '',
          path: h.getAttribute('data-cm-heading-path') || h.getAttribute('data-cm-heading') || ''
        })),
        sectionTitle
      )
    : -1
  const targetHeadingEl = headingIdx >= 0 ? headings[headingIdx] : null

  if (cleanQuote) {
    const allBlocks = Array.from(container.querySelectorAll('p, li, tr, blockquote, pre'))
    const scopedBlocks = collectSectionBlocks(container, allBlocks, targetHeadingEl)
    let blockIdx = findBestQuoteBlockIndex(
      scopedBlocks.map(el => el.textContent || ''),
      cleanQuote
    )
    let matchedEl = blockIdx >= 0 ? scopedBlocks[blockIdx] : null

    if (!matchedEl && scopedBlocks.length !== allBlocks.length) {
      blockIdx = findBestQuoteBlockIndex(
        allBlocks.map(el => el.textContent || ''),
        cleanQuote
      )
      matchedEl = blockIdx >= 0 ? allBlocks[blockIdx] : null
    }

    if (matchedEl) {
      highlightQuoteSubstring(matchedEl, cleanQuote)
      matchedEl.classList.add('cm-quote-target')
      matchedEl.scrollIntoView({ behavior: 'smooth', block: 'center' })
      clearTimeout(highlightTimer)
      highlightTimer = setTimeout(() => {
        clearCitationHighlights(container)
      }, 5500)
      return true
    }
  }

  return jumpToSection(sectionTitle)
}

/** 在渲染后的 Markdown 文档中按完整标题路径优先查找匹配的小节标题，平滑滚动定位并高亮提示。 */
function jumpToSection(sectionTitle) {
  const raw = String(sectionTitle || '').trim()
  const container = markdownArticleRef.value
  if (!raw || !container) return false
  const headings = Array.from(
    container.querySelectorAll(
      'h1[data-cm-heading], h2[data-cm-heading], h3[data-cm-heading], h4[data-cm-heading], h5[data-cm-heading], h6[data-cm-heading]'
    )
  )
  if (!headings.length) return false

  const targetIndex = findHeadingTargetIndex(
    headings.map(h => ({
      heading: h.getAttribute('data-cm-heading') || '',
      path: h.getAttribute('data-cm-heading-path') || h.getAttribute('data-cm-heading') || ''
    })),
    raw
  )
  const targetEl = targetIndex >= 0 ? headings[targetIndex] : null
  if (!targetEl) return false

  clearCitationHighlights(container)
  targetEl.scrollIntoView({ behavior: 'smooth', block: 'start' })
  targetEl.classList.add('cm-heading-target')
  clearTimeout(highlightTimer)
  highlightTimer = setTimeout(() => {
    targetEl.classList.remove('cm-heading-target')
  }, 2600)
  return true
}

/** 响应 Markdown 阅读区内部的代码复制与展开弹窗操作。 */
function handleMarkdownClick(event) {
  void handleMarkdownCodeAction(event, payload => {
    expandedCode.value = payload
  })
}

/** 复制展开弹窗中的完整代码文本。 */
async function copyExpandedCode() {
  if (!expandedCode.value?.code) return
  if (await copyCodeText(expandedCode.value.code)) {
    ElMessage.success('已复制完整代码')
  }
}

/** 同步子阅读器当前可见页码到页码跳转输入框，并向上冒泡。 */
function handlePdfPageChange(p) {
  currentPage.value = p
  pageInput.value = p
  emit('page-change', p)
}

/** 响应用户输入或点击上一页/下一页执行 PDF 页码定位。 */
function commitPageJump(nextPage = pageInput.value) {
  if (!totalPages.value) return
  const clamped = Math.max(1, Math.min(totalPages.value, Math.trunc(Number(nextPage) || 1)))
  pageInput.value = clamped
  pdfViewerRef.value?.jumpToPage(clamped, true)
}

/** 调整 PDF 或图片阅读缩放比例。 */
function adjustZoom(delta) {
  zoom.value = Number(Math.max(0.6, Math.min(2.2, zoom.value + delta)).toFixed(2))
}

/** 从阅读器顶部发起“问 AI 讲解当前页”或当前资料核心内容。 */
function askAiHere() {
  emit('ask-ai', {
    title: props.title,
    page: effectivePreviewType.value === 'PDF' ? currentPage.value : null,
    previewType: effectivePreviewType.value
  })
}

watch(
  () => [props.previewUrl, effectivePreviewType.value],
  () => {
    zoom.value = 1
    currentPage.value = Math.max(1, props.initialPage || 1)
    pageInput.value = currentPage.value
    imageError.value = ''
    activeQuoteBanner.value =
      effectivePreviewType.value === 'PDF' && props.initialQuote
        ? { badge: props.initialQuoteBadge || '', text: props.initialQuote }
        : null
    if (effectivePreviewType.value === 'MARKDOWN' || effectivePreviewType.value === 'TEXT') {
      void loadTextBody()
    }
  },
  { immediate: true }
)

defineExpose({
  jumpToPage: page => {
    currentPage.value = page
    pageInput.value = page
    pdfViewerRef.value?.jumpToPage(page, true)
  },
  jumpToSection,
  jumpToCitation
})
</script>

<template>
  <section :class="['viewer-shell', { fullscreen }]">
    <header class="viewer-bar">
      <div class="bar-left">
        <el-button v-if="showBack" size="small" text :icon="ArrowLeft" @click="emit('back')">列表</el-button>
        <span class="fmt-txt">{{ formatMeta.label }}</span>
        <h3 class="doc-name" :title="title">{{ title }}</h3>
      </div>

      <div class="bar-right">
        <template v-if="effectivePreviewType === 'PDF' && totalPages > 0">
          <div class="ctrl-group">
            <el-button size="small" :disabled="currentPage <= 1" @click="commitPageJump(currentPage - 1)">‹</el-button>
            <span class="page-jump">
              <input
                v-model.number="pageInput"
                type="number"
                class="page-num-input"
                :min="1"
                :max="totalPages"
                aria-label="跳转页码"
                @keyup.enter="commitPageJump()"
                @blur="commitPageJump()"
              />
              <span>/ {{ totalPages }}</span>
              <span v-if="printedPages[currentPage]" class="printed-badge">书页 {{ printedPages[currentPage] }}</span>
            </span>
            <el-button size="small" :disabled="currentPage >= totalPages" @click="commitPageJump(currentPage + 1)">›</el-button>
          </div>

          <div class="ctrl-group zoom-group">
            <el-button size="small" :icon="ZoomOut" title="缩小" @click="adjustZoom(-0.15)" />
            <button type="button" class="zoom-pill" title="恢复适应阅读区宽度" @click="zoom = 1">
              {{ Math.round(zoom * 100) }}%
            </button>
            <el-button size="small" :icon="ZoomIn" title="放大" @click="adjustZoom(0.15)" />
          </div>
        </template>

        <div v-else-if="effectivePreviewType === 'IMAGE'" class="ctrl-group">
          <el-button size="small" :icon="ZoomOut" @click="adjustZoom(-0.2)" />
          <button type="button" class="zoom-pill" @click="zoom = 1">{{ Math.round(zoom * 100) }}%</button>
          <el-button size="small" :icon="ZoomIn" @click="adjustZoom(0.2)" />
        </div>

        <el-button v-if="canAskAi" size="small" type="primary" :icon="ChatDotRound" @click="askAiHere">
          {{ effectivePreviewType === 'PDF' ? `问 AI 第 ${currentPage} 页` : '让 AI 讲解' }}
        </el-button>

        <el-button
          size="small"
          :icon="fullscreen ? ScaleToOriginal : FullScreen"
          :title="fullscreen ? '退出全屏' : '专注全屏'"
          @click="fullscreen = !fullscreen"
        />

        <a
          class="fallback-link"
          :href="resolvedFallback"
          target="_blank"
          rel="noopener"
          title="在新标签页打开原件"
        >
          <el-icon><TopRight /></el-icon>
        </a>
      </div>
    </header>

    <div v-if="activeQuoteBanner" class="quote-banner">
      <span class="qb-badge">{{ activeQuoteBanner.badge ? `引用 ${activeQuoteBanner.badge}` : '引用原文' }}</span>
      <span class="qb-text">“{{ activeQuoteBanner.text }}”</span>
      <button type="button" class="qb-close" title="收起对照条" aria-label="收起引用对照条" @click="activeQuoteBanner = null">
        <el-icon><Close /></el-icon>
      </button>
    </div>

    <PdfCanvasViewer
      v-if="effectivePreviewType === 'PDF'"
      ref="pdfViewerRef"
      :url="previewUrl"
      :initial-page="initialPage"
      :zoom="zoom"
      @loaded="n => (totalPages = n)"
      @page-change="handlePdfPageChange"
    />

    <div v-else-if="effectivePreviewType === 'MARKDOWN' || effectivePreviewType === 'TEXT'" v-loading="textLoading" class="text-stage">
      <el-alert v-if="textError" type="error" :title="textError" :closable="false" show-icon>
        <template #default><el-button link type="primary" @click="loadTextBody">重新加载</el-button></template>
      </el-alert>
      <article
        v-else-if="effectivePreviewType === 'MARKDOWN'"
        ref="markdownArticleRef"
        class="paper-sheet cm-markdown"
        v-html="renderedMarkdown"
        @click="handleMarkdownClick"
      />
      <article v-else class="paper-sheet plain-text">{{ textContent }}</article>
    </div>

    <div v-else class="image-stage">
      <el-alert v-if="imageError" type="error" :title="imageError" :closable="false" />
      <img
        v-else
        :src="previewUrl"
        :alt="title"
        class="stage-img"
        :style="{ width: `${Math.round(zoom * 100)}%` }"
        @error="imageError = '图片资料加载失败或暂无查看权限'"
      />
    </div>

    <el-dialog
      v-if="expandedCode"
      :model-value="true"
      :title="`代码核对（${expandedCode.lang}）`"
      width="min(96vw, 900px)"
      @close="expandedCode = null"
    >
      <pre class="expanded-code-pre"><code>{{ expandedCode.code }}</code></pre>
      <template #footer>
        <el-button @click="expandedCode = null">关闭</el-button>
        <el-button type="primary" @click="copyExpandedCode">复制全部代码</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.viewer-shell {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--cm-border);
  border-radius: 12px;
  background: var(--cm-surface);
  overflow: hidden;
  height: calc(100vh - 144px);
  min-height: 540px;
  box-shadow: var(--cm-shadow-sm);
}

.viewer-shell.fullscreen {
  position: fixed;
  inset: 14px;
  z-index: 2100;
  height: calc(100vh - 28px);
  box-shadow: 0 24px 60px rgba(15, 23, 42, 0.24);
}

.viewer-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  padding: 8px 12px;
  background: #ffffff;
  border-bottom: 1px solid var(--cm-border);
}

.bar-left {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  flex: 1;
}

.bar-right {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.ctrl-group {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}

.doc-name {
  margin: 0;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--cm-ink);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.fmt-txt {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--cm-muted);
  white-space: nowrap;
}

.printed-badge {
  color: var(--cm-ink-2);
  font-size: 12px;
  font-weight: 500;
  white-space: nowrap;
}

.page-jump {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  color: var(--cm-muted);
  white-space: nowrap;
}

.page-num-input {
  width: 46px;
  height: 24px;
  border: 1px solid var(--cm-border);
  border-radius: 6px;
  padding: 0 4px;
  text-align: center;
  font-size: 12px;
  background: var(--cm-surface-soft);
  color: var(--cm-ink);
}

.zoom-pill {
  border: 1px solid var(--cm-border);
  background: var(--cm-surface-soft);
  color: var(--cm-ink-2);
  border-radius: 6px;
  padding: 2px 7px;
  font-size: 11.5px;
  cursor: pointer;
}

.fallback-link {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  font-size: 13px;
  color: var(--cm-muted);
  border-radius: 6px;
  border: 1px solid var(--cm-border);
  background: #ffffff;
}

.fallback-link:hover {
  color: var(--cm-primary);
  border-color: var(--cm-primary-border);
  background: var(--cm-primary-soft);
}

.quote-banner {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 7px 12px;
  background: #fffbeb;
  border-bottom: 1px solid #fde68a;
  font-size: 12.2px;
  color: #78350f;
}

.qb-badge {
  flex-shrink: 0;
  padding: 1px 6px;
  border-radius: 4px;
  background: #fef3c7;
  color: #92400e;
  font-weight: 600;
  font-size: 11px;
}

.qb-text {
  flex: 1;
  min-width: 0;
  line-height: 1.5;
  overflow-wrap: anywhere;
}

.qb-close {
  border: 0;
  background: transparent;
  color: #92400e;
  cursor: pointer;
  padding: 2px;
  display: inline-flex;
  align-items: center;
  flex-shrink: 0;
}

.qb-close:hover {
  color: #451a03;
}

.text-stage,
.image-stage {
  flex: 1;
  min-height: 360px;
  overflow: auto;
  padding: 20px 18px;
  background: #f1f5f9;
}

.paper-sheet {
  max-width: 860px;
  margin: 0 auto;
  background: #ffffff;
  border: 1px solid var(--cm-border);
  border-radius: 10px;
  padding: 28px 32px;
  box-shadow: var(--cm-shadow-sm);
}

.plain-text {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  line-height: 1.85;
  color: var(--cm-ink);
  font-size: 14.5px;
}

.image-stage {
  display: flex;
  justify-content: center;
  align-items: flex-start;
}

.stage-img {
  max-width: none;
  height: auto;
  background: #fffefc;
  border: 1px solid var(--cm-border);
  border-radius: 6px;
  box-shadow: var(--cm-shadow-sm);
}

@media (max-width: 1120px) {
  .viewer-bar {
    flex-wrap: wrap;
  }
}

@media (max-width: 720px) {
  .viewer-shell {
    height: calc(100vh - 180px);
    min-height: 440px;
  }

  .zoom-group {
    display: none;
  }

  .bar-right {
    flex-wrap: wrap;
    max-width: 100%;
    width: 100%;
    justify-content: flex-start;
  }

  .text-stage,
  .image-stage {
    padding: 8px;
  }

  .paper-sheet {
    padding: 14px 12px;
  }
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
</style>
