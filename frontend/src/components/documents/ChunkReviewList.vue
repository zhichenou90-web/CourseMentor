<script setup>
defineProps({
  chunks: { type: Array, required: true },
  original: { type: String, required: true },
  assetBase: { type: String, default: '' },
  chapters: { type: Array, required: true },
  selected: { type: Array, required: true },
  editable: Boolean
})
defineEmits(['edit', 'review', 'select', 'compare'])
const statuses = { PENDING_REVIEW: '待审核', RETURNED: '已退回', APPROVED: '已通过' }
const kinds = { FIGURE: '图示说明', TABLE: '表格说明', TEXT: '正文' }
const qualityMeta = {
  PASS: { label: '质检正常', type: 'success' },
  WARNING: { label: '质检提示', type: 'warning' },
  ERROR: { label: '质检错误', type: 'danger' }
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

/** 显示当前课程可匹配的章节名称。 */
function chapterTitle(chapters, id) {
  return chapters.find(chapter => chapter.chapterId === id)?.title || '待归类章节'
}

/** 显示切片归属的知识点名称。 */
function pointTitle(chapters, item) {
  const chapter = chapters.find(row => row.chapterId === item.chapterId)
  return chapter?.knowledgePoints.find(point => point.knowledgePointId === item.knowledgePointId)?.title || '待归类知识点'
}
</script>
<template>
  <el-empty v-if="!chunks.length" description="当前范围没有切片" />
  <div v-else class="chunk-list">
    <article v-for="item in chunks" :key="item.chunkId" class="chunk"
             :class="{ warning: item.qualityStatus === 'WARNING', danger: item.qualityStatus === 'ERROR' }">
      <header>
        <input v-if="editable && item.enabled" type="checkbox" class="selection"
               :checked="selected.includes(item.chunkId)"
               :aria-label="'选择 ' + (item.title || '正文切片') + '（' + item.chunkId + '）'"
               @change="$emit('select', item.chunkId, $event.target.checked)" />
        <h2>{{ item.title || '正文切片' }}</h2>
        <el-tag size="small" :type="item.enabled && item.reviewStatus === 'APPROVED' ? 'success' : 'info'">
          {{ item.enabled ? statuses[item.reviewStatus] : '已停用' }}
        </el-tag>
        <el-tag v-if="item.qualityStatus" size="small" :type="(qualityMeta[item.qualityStatus] || qualityMeta.PASS).type">
          {{ (qualityMeta[item.qualityStatus] || qualityMeta.PASS).label }}
        </el-tag>
        <el-tag v-if="item.autoClassified" size="small" effect="plain">自动推荐归属</el-tag>
      </header>
      <div class="source">
        <span>{{ kinds[item.kind] }}</span>
        <a :href="original + '#page=' + item.pdfPageFrom" target="_blank" rel="noopener">
          PDF 第 {{ item.pdfPageFrom }}{{ item.pdfPageTo !== item.pdfPageFrom ? '–' + item.pdfPageTo : '' }} 页
        </a>
        <el-button link type="primary" size="small" @click="$emit('compare', item)">同屏对照原页</el-button>
        <span v-if="item.printedPageLabel">页签 {{ item.printedPageLabel }}</span>
        <span>{{ chapterTitle(chapters, item.chapterId) }} · {{ pointTitle(chapters, item) }}</span>
      </div>
      <div v-if="item.qualityFlags?.length" class="flags">
        <el-tag v-for="flag in item.qualityFlags" :key="flag" size="small" type="warning" effect="plain">
          {{ flag === 'UNMATCHED_KP' && item.knowledgePointId ? '已补齐知识点' : (flagLabels[flag] || flag) }}
        </el-tag>
      </div>
      <div v-if="item.assetId && assetBase" class="compare-layout">
        <figure class="asset-pane">
          <a :href="assetBase + '/' + item.assetId" target="_blank" rel="noopener" title="新窗口查看大图">
            <img :src="assetBase + '/' + item.assetId" :alt="item.title || '自动提取示意图'" loading="lazy" />
          </a>
          <figcaption>自动裁切原图（点击新窗口放大）</figcaption>
        </figure>
        <pre>{{ item.content }}</pre>
      </div>
      <pre v-else>{{ item.content }}</pre>
      <p v-if="item.reviewNote" class="note">审核说明 {{ item.reviewNote }}</p>
      <div v-if="editable && item.enabled" class="actions">
        <el-button size="small" @click="$emit('edit', item)">编辑切片</el-button>
        <el-button size="small" type="primary" plain @click="$emit('review', item, 'APPROVE')">审核通过</el-button>
        <el-button size="small" @click="$emit('review', item, 'RETURN')">退回</el-button>
        <el-button size="small" link type="danger" @click="$emit('review', item, 'DISABLE')">停用</el-button>
      </div>
    </article>
  </div>
</template>
<style scoped>
.chunk-list { display: grid; gap: 12px; }
.chunk { padding: 16px; border: 1px solid var(--cm-border); border-radius: 10px; background: var(--cm-surface); }
.chunk.warning { border-left: 4px solid var(--cm-warning); }
.chunk.danger { border-left: 4px solid var(--cm-danger); }
header,.source,.actions,.flags { display: flex; align-items: center; flex-wrap: wrap; gap: 8px 10px; }
.flags { margin-bottom: 8px; }
.selection { width: 18px; height: 18px; margin: 0; cursor: pointer; accent-color: var(--cm-primary); }
h2 { font-size: 17px; margin: 0; overflow-wrap: anywhere; color: var(--cm-ink); }
.source { font-size: 13px; color: var(--cm-muted); margin: 8px 0; }
.source a { color: var(--cm-primary); }
.compare-layout { display: grid; grid-template-columns: minmax(220px, 320px) minmax(0, 1fr); gap: 14px; align-items: start; margin: 10px 0; }
.asset-pane { margin: 0; padding: 8px; border: 1px solid var(--cm-border); border-radius: 8px; background: var(--cm-surface-soft); }
.asset-pane img { width: 100%; max-height: 260px; object-fit: contain; display: block; border-radius: 4px; }
.asset-pane figcaption { font-size: 12px; color: var(--cm-muted); margin-top: 6px; text-align: center; }
pre { margin: 12px 0; white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.6; }
.compare-layout pre { margin: 0; }
.note { color: var(--cm-warning); margin: 8px 0; }
@media (max-width: 780px) { .compare-layout { grid-template-columns: minmax(0, 1fr); } }
</style>
