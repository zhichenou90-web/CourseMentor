<script setup>
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as pdfjsLib from 'pdfjs-dist'

// 显式指向本地打包的 PDF.js Worker，离线与内网演示环境零外部 CDN 依赖
pdfjsLib.GlobalWorkerOptions.workerSrc = new URL('pdfjs-dist/build/pdf.worker.min.mjs', import.meta.url).toString()

const props = defineProps({
  url: { type: String, required: true },
  initialPage: { type: Number, default: 1 },
  zoom: { type: Number, default: 1 }
})

const emit = defineEmits(['loaded', 'page-change', 'error'])

const scrollBoxEl = ref(null)
const loading = ref(false)
const loadError = ref('')
const totalPages = ref(0)
const currentPage = ref(1)
const highlightedPage = ref(0)
const baseAspectRatio = ref(1.414)
const containerWidth = ref(720)
const pageDims = ref({})

const canvasRefs = new Map()
const pageWrapperRefs = new Map()
const renderedScaleMap = new Map()
const activeTasks = new Map()
const visiblePages = new Set()

let pdfDoc = null
let loadingTask = null
let loadSeq = 0
let intersectionObserver = null
let resizeObserver = null
let renderScheduled = false
let resizeRaf = 0
let highlightTimer = null
let programmaticScrollUntil = 0

/** 绑定或解绑指定页码的画布 DOM 引用。 */
function bindCanvas(pageNo, el) {
  if (el) canvasRefs.set(pageNo, el)
  else canvasRefs.delete(pageNo)
}

/** 绑定或解绑指定页码的外层容器引用以便精确滚动与观察可见性。 */
function bindPageWrap(pageNo, el) {
  if (el) {
    pageWrapperRefs.set(pageNo, el)
    intersectionObserver?.observe(el)
  } else {
    const prev = pageWrapperRefs.get(pageNo)
    if (prev) intersectionObserver?.unobserve(prev)
    pageWrapperRefs.delete(pageNo)
  }
}

/** 计算给定页在容器内显示的 CSS 宽高（zoom=1 时自适应可用宽度）。 */
function pageBoxStyle(pageNo) {
  const ratio = pageDims.value[pageNo] || baseAspectRatio.value
  const avail = Math.max(260, containerWidth.value - 36)
  const w = Math.round(avail * Math.max(0.5, Math.min(2.4, props.zoom)))
  const h = Math.round(w * ratio)
  return { width: `${w}px`, height: `${h}px` }
}

/** 调度可视窗口及其前后缓冲页的 Canvas 按需绘制，同时清理远离视口的画布内存。 */
function scheduleRender() {
  if (renderScheduled || !pdfDoc) return
  renderScheduled = true
  requestAnimationFrame(() => {
    renderScheduled = false
    void renderAroundViewport()
  })
}

/** 根据可视页集合渲染邻近页面，并在跨页时释放远距离页面的显存占用。 */
async function renderAroundViewport() {
  if (!pdfDoc) return
  const anchor = visiblePages.size ? Math.min(...visiblePages) : currentPage.value
  const minKeep = Math.max(1, anchor - 2)
  const maxKeep = Math.min(totalPages.value, anchor + 3)

  // 释放远距离已渲染画布，确保 300 页教材连续滚动不堆积内存
  for (const [pNo] of Array.from(renderedScaleMap.entries())) {
    if (pNo < anchor - 8 || pNo > anchor + 8) {
      const c = canvasRefs.get(pNo)
      if (c) {
        c.width = 0
        c.height = 0
      }
      renderedScaleMap.delete(pNo)
    }
  }

  for (let pNo = minKeep; pNo <= maxKeep; pNo++) {
    await renderSinglePage(pNo)
  }
}

/** 将单个 PDF 页面绘制到高分屏清晰的 Canvas 上，取消尚未完成的旧任务避免重叠。 */
async function renderSinglePage(pageNo) {
  if (!pdfDoc) return
  const canvas = canvasRefs.get(pageNo)
  if (!canvas) return
  const avail = Math.max(260, containerWidth.value - 36)
  const targetCssWidth = Math.round(avail * Math.max(0.5, Math.min(2.4, props.zoom)))
  const sig = `${targetCssWidth}:${window.devicePixelRatio || 1}`
  if (renderedScaleMap.get(pageNo) === sig) return

  const existing = activeTasks.get(pageNo)
  if (existing) {
    try {
      existing.cancel()
    } catch {
      // 忽略取消过程中已完成任务的异常
    }
  }

  const docSnapshot = pdfDoc
  try {
    const page = await docSnapshot.getPage(pageNo)
    if (pdfDoc !== docSnapshot) return
    const unscaled = page.getViewport({ scale: 1 })
    const ratio = unscaled.height / unscaled.width
    if (Math.abs((pageDims.value[pageNo] || 0) - ratio) > 0.002) {
      pageDims.value = { ...pageDims.value, [pageNo]: ratio }
    }

    const cssScale = targetCssWidth / unscaled.width
    const dpr = Math.min(window.devicePixelRatio || 1, 2)
    const viewport = page.getViewport({ scale: cssScale })

    canvas.width = Math.max(1, Math.floor(viewport.width * dpr))
    canvas.height = Math.max(1, Math.floor(viewport.height * dpr))
    canvas.style.width = `${Math.floor(viewport.width)}px`
    canvas.style.height = `${Math.floor(viewport.height)}px`

    const ctx = canvas.getContext('2d')
    if (!ctx) return
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0)
    ctx.fillStyle = '#ffffff'
    ctx.fillRect(0, 0, viewport.width, viewport.height)

    const task = page.render({ canvasContext: ctx, viewport })
    activeTasks.set(pageNo, task)
    await task.promise
    if (activeTasks.get(pageNo) === task) {
      activeTasks.delete(pageNo)
      renderedScaleMap.set(pageNo, sig)
    }
  } catch (err) {
    if (err?.name !== 'RenderingCancelledException') {
      // 单页渲染受阻时保留占位不崩溃整本阅览
    }
  }
}

/** 释放当前已加载的 PDF.js 文档、Worker 任务及画布状态。 */
async function destroyDocument() {
  for (const task of activeTasks.values()) {
    try {
      task.cancel()
    } catch {
      // 忽略
    }
  }
  activeTasks.clear()
  renderedScaleMap.clear()
  visiblePages.clear()
  if (loadingTask) {
    try {
      await loadingTask.destroy()
    } catch {
      // 忽略
    }
    loadingTask = null
  }
  if (pdfDoc) {
    try {
      await pdfDoc.destroy()
    } catch {
      // 忽略
    }
    pdfDoc = null
  }
}

/** 加载新的 PDF 流（支持 withCredentials 同源会话与 Range 64KB 按需分片）。 */
async function loadDocument() {
  const seq = ++loadSeq
  loading.value = true
  loadError.value = ''
  totalPages.value = 0
  pageDims.value = {}
  await destroyDocument()
  if (!props.url) {
    loading.value = false
    return
  }
  try {
    loadingTask = pdfjsLib.getDocument({
      url: props.url,
      withCredentials: true,
      rangeChunkSize: 65536,
      disableAutoFetch: true,
      disableStream: false
    })
    const doc = await loadingTask.promise
    if (seq !== loadSeq) {
      await doc.destroy()
      return
    }
    pdfDoc = doc
    totalPages.value = doc.numPages || 0
    if (totalPages.value > 0) {
      const firstPage = await doc.getPage(1)
      if (seq !== loadSeq) return
      const vp = firstPage.getViewport({ scale: 1 })
      baseAspectRatio.value = vp.height / vp.width
      pageDims.value = { 1: baseAspectRatio.value }
    }
    emit('loaded', totalPages.value)
    const target = clampPage(props.initialPage)
    currentPage.value = target
    emit('page-change', target)
    programmaticScrollUntil = performance.now() + 900
    await nextTick()
    updateContainerWidth(false)
    await new Promise(resolve => requestAnimationFrame(resolve))
    if (seq !== loadSeq || !pdfDoc) return
    if (target > 1) {
      await jumpToPage(target, false)
    } else {
      visiblePages.add(1)
      scheduleRender()
    }
  } catch (err) {
    if (seq === loadSeq) {
      loadError.value = err?.message || 'PDF 文档加载失败，请点击右上角新标签打开或刷新重试。'
      emit('error', loadError.value)
    }
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

/** 将目标页号钳制在合法页范围内。 */
function clampPage(rawPage) {
  if (!totalPages.value) return 1
  const n = Math.trunc(Number(rawPage) || 1)
  return Math.max(1, Math.min(totalPages.value, n))
}

/** 平滑或即时滚动定位至指定页码，并短暂亮显边框便于核对引用位置。 */
async function jumpToPage(rawPage, smooth = true) {
  const prevPage = currentPage.value
  const target = clampPage(rawPage)
  const useSmooth = smooth && Math.abs(target - prevPage) <= 4
  currentPage.value = target
  emit('page-change', target)
  programmaticScrollUntil = performance.now() + (useSmooth ? 1200 : 700)
  await nextTick()
  const el = pageWrapperRefs.get(target)
  const container = scrollBoxEl.value
  if (el && container) {
    const destTop = Math.max(0, el.offsetTop - 12)
    if (useSmooth) {
      container.scrollTo({ top: destTop, behavior: 'smooth' })
    } else {
      container.scrollTop = destTop
    }
    highlightedPage.value = target
    clearTimeout(highlightTimer)
    highlightTimer = setTimeout(() => {
      if (highlightedPage.value === target) highlightedPage.value = 0
    }, 2600)
  }
  visiblePages.clear()
  for (let p = Math.max(1, target - 1); p <= Math.min(totalPages.value, target + 2); p++) {
    visiblePages.add(p)
  }
  scheduleRender()
}

/** 测量滚动容器当前可用宽度，驱动自适应宽度重绘并在视口变化后保持当前阅读页位。 */
function updateContainerWidth(preserveCurrentPage = true) {
  if (!scrollBoxEl.value) return
  const next = scrollBoxEl.value.clientWidth
  if (next > 0 && Math.abs(next - containerWidth.value) > 2) {
    const anchorPage = currentPage.value
    containerWidth.value = next
    renderedScaleMap.clear()
    if (preserveCurrentPage && totalPages.value > 0 && anchorPage > 1) {
      programmaticScrollUntil = performance.now() + 500
      void nextTick().then(() => {
        const el = pageWrapperRefs.get(anchorPage)
        if (el && scrollBoxEl.value) {
          scrollBoxEl.value.scrollTop = Math.max(0, el.offsetTop - 12)
        }
        scheduleRender()
      })
    } else {
      scheduleRender()
    }
  }
}

/** 计算当前可视窗口中心线命中的主导页码（编程跳转稳定窗口内不反推覆盖）。 */
function updateCurrentPageFromVisible() {
  if (performance.now() < programmaticScrollUntil) return
  if (!visiblePages.size) return
  const container = scrollBoxEl.value
  if (!container) return
  const centerY = container.scrollTop + container.clientHeight * 0.35
  let bestPage = currentPage.value
  let bestDist = Number.POSITIVE_INFINITY
  for (const pNo of visiblePages) {
    const el = pageWrapperRefs.get(pNo)
    if (!el) continue
    const mid = el.offsetTop + el.offsetHeight * 0.5
    const dist = Math.abs(mid - centerY)
    if (dist < bestDist) {
      bestDist = dist
      bestPage = pNo
    }
  }
  if (bestPage !== currentPage.value) {
    currentPage.value = bestPage
    emit('page-change', bestPage)
  }
}

onMounted(() => {
  if (typeof IntersectionObserver !== 'undefined') {
    intersectionObserver = new IntersectionObserver(
      entries => {
        for (const entry of entries) {
          const pNo = Number(entry.target.dataset.pdfPage)
          if (!pNo) continue
          if (entry.isIntersecting) visiblePages.add(pNo)
          else visiblePages.delete(pNo)
        }
        updateCurrentPageFromVisible()
        scheduleRender()
      },
      { root: scrollBoxEl.value, rootMargin: '500px 0px', threshold: 0.01 }
    )
    for (const el of pageWrapperRefs.values()) {
      intersectionObserver.observe(el)
    }
  }
  if (typeof ResizeObserver !== 'undefined' && scrollBoxEl.value) {
    resizeObserver = new ResizeObserver(() => {
      cancelAnimationFrame(resizeRaf)
      resizeRaf = requestAnimationFrame(() => updateContainerWidth(true))
    })
    resizeObserver.observe(scrollBoxEl.value)
  }
  updateContainerWidth(false)
})

onBeforeUnmount(() => {
  clearTimeout(highlightTimer)
  cancelAnimationFrame(resizeRaf)
  intersectionObserver?.disconnect()
  resizeObserver?.disconnect()
  void destroyDocument()
})

watch(() => props.url, () => void loadDocument(), { immediate: true })
watch(() => props.zoom, () => {
  renderedScaleMap.clear()
  scheduleRender()
})
watch(() => props.initialPage, nextPage => {
  const normalized = clampPage(nextPage)
  if (pdfDoc && nextPage && normalized !== currentPage.value) {
    void jumpToPage(normalized, true)
  }
})

defineExpose({ jumpToPage })
</script>

<template>
  <div ref="scrollBoxEl" class="pdf-scroll" v-loading="loading">
    <el-alert v-if="loadError" type="error" :title="loadError" :closable="false" show-icon class="err-box">
      <template #default>
        <el-button link type="primary" @click="loadDocument">重试加载 PDF</el-button>
      </template>
    </el-alert>

    <div v-else-if="totalPages" class="pages-stack">
      <div
        v-for="pNo in totalPages"
        :key="pNo"
        :ref="el => bindPageWrap(pNo, el)"
        :data-pdf-page="pNo"
        :class="['pdf-page-sheet', { focused: highlightedPage === pNo }]"
        :style="pageBoxStyle(pNo)"
      >
        <canvas :ref="el => bindCanvas(pNo, el)" class="pdf-canvas" />
        <span class="page-watermark">第 {{ pNo }} / {{ totalPages }} 页</span>
      </div>
    </div>
  </div>
</template>

<style scoped>
.pdf-scroll {
  flex: 1;
  min-height: 360px;
  overflow-y: auto;
  overflow-x: auto;
  padding: 16px 14px 28px;
  background: #ece8df;
  border-radius: 0 0 10px 10px;
  position: relative;
}

.err-box {
  margin: 12px;
}

.pages-stack {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 14px;
}

.pdf-page-sheet {
  position: relative;
  background: #fffefc;
  border: 1px solid var(--cm-border-strong);
  border-radius: 4px;
  box-shadow: 0 4px 16px rgba(31, 35, 34, 0.08);
  overflow: hidden;
  transition: box-shadow 0.25s ease, border-color 0.25s ease;
  flex-shrink: 0;
}

.pdf-page-sheet.focused {
  border-color: var(--cm-primary);
  box-shadow: 0 0 0 3px rgba(31, 106, 100, 0.26), 0 8px 22px rgba(31, 35, 34, 0.14);
}

.pdf-canvas {
  display: block;
}

.page-watermark {
  position: absolute;
  right: 10px;
  bottom: 8px;
  padding: 2px 8px;
  border-radius: 999px;
  background: rgba(28, 36, 38, 0.66);
  color: #f7f5f0;
  font-size: 11px;
  pointer-events: none;
}
</style>
