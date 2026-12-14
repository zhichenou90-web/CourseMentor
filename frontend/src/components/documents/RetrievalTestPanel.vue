<script setup>
import { computed, ref, watch } from 'vue'
import http from '../../api/http'
import { documentBase, documentError } from '../../api/documents'

const props = defineProps({
  courseId: { type: String, required: true },
  chapters: { type: Array, required: true }
})

const query = ref('')
const chapterId = ref('')
const knowledgePointId = ref('')
const running = ref(false)
const errorMessage = ref('')
const result = ref(null)

const outcomeMeta = {
  MATCHED: { label: '双路检索并重排命中', type: 'success' },
  DEGRADED_MATCH: { label: '降级模式命中（部分分支降级）', type: 'warning' },
  INSUFFICIENT_EVIDENCE: { label: '当前课程资料依据不足', type: 'info' },
  NO_PUBLISHED_DOCUMENTS: { label: '当前课程暂无已发布资料', type: 'info' },
  RETRIEVAL_UNAVAILABLE: { label: '两路检索均不可用', type: 'danger' }
}

const stageTitles = {
  bm25: '1. BM25 关键词召回（本地）',
  vector: '2. Chroma 语义向量召回',
  fusion: '3. 前 6 保护 + 等权 RRF 融合（上限 16）',
  rerank: '4. qwen3-rerank 文本重排'
}

const points = computed(() => {
  const list = chapterId.value
    ? props.chapters.filter(item => item.chapterId === chapterId.value)
    : props.chapters
  return list.flatMap(item => item.knowledgePoints || [])
})

/** 切换课程时清空上一门课的检索条件和结果。 */
function reset() {
  chapterId.value = ''
  knowledgePointId.value = ''
  result.value = null
  errorMessage.value = ''
}

/** 切换章节时清理不属于该章节的知识点筛选。 */
function onChapterChange() {
  if (knowledgePointId.value && !points.value.some(item => item.knowledgePointId === knowledgePointId.value)) {
    knowledgePointId.value = ''
  }
}

/** 提交当前课程的检索测试问题并展示各阶段召回、融合和重排结果。 */
async function executeTest() {
  if (running.value) return
  if (!query.value.trim()) {
    errorMessage.value = '请输入要测试的问题。'
    return
  }
  running.value = true
  errorMessage.value = ''
  try {
    const { data } = await http.post(documentBase(props.courseId) + '/retrieval-tests', {
      query: query.value.trim(),
      chapterId: chapterId.value ? Number(chapterId.value) : null,
      knowledgePointId: knowledgePointId.value ? Number(knowledgePointId.value) : null
    }, { timeout: 35000 })
    result.value = data.data
  } catch (error) {
    errorMessage.value = documentError(error)
  } finally {
    running.value = false
  }
}

/** 生成管理端原件 PDF 页码跳转链接。 */
function originalPageUrl(item) {
  return `/api/v1${documentBase(props.courseId)}/documents/${item.documentId}/versions/${item.documentVersionId}/original#page=${item.pdfPageFrom}`
}

/** 生成管理端资料图示裁片预览链接。 */
function assetImageUrl(item) {
  return `/api/v1${documentBase(props.courseId)}/documents/${item.documentId}/versions/${item.documentVersionId}/assets/${item.assetId}`
}

watch(() => props.courseId, reset)
</script>

<template>
  <section class="retrieval-panel">
    <form class="query-form" aria-label="检索测试表单" @submit.prevent="executeTest">
      <el-input
        v-model="query"
        placeholder="输入课程测试问题，例如：循环队列如何判断队满？或 比较顺序表和链表的插入操作"
        maxlength="500"
        clearable
      />
      <div class="sub-filters">
        <el-select v-model="chapterId" placeholder="全课程范围（可选章节）" clearable @change="onChapterChange">
          <el-option v-for="item in chapters" :key="item.chapterId" :label="item.title" :value="item.chapterId" />
        </el-select>
        <el-select v-model="knowledgePointId" placeholder="全部知识点（可选）" clearable>
          <el-option v-for="item in points" :key="item.knowledgePointId" :label="item.title" :value="item.knowledgePointId" />
        </el-select>
        <el-button type="primary" native-type="submit" :loading="running">执行检索测试</el-button>
      </div>
    </form>

    <p v-if="errorMessage" role="alert" class="error">{{ errorMessage }}</p>

    <div v-if="result" class="result-area">
      <div class="summary-bar">
        <el-tag :type="(outcomeMeta[result.outcome] || outcomeMeta.INSUFFICIENT_EVIDENCE).type" size="large">
          {{ (outcomeMeta[result.outcome] || { label: result.outcome }).label }}
        </el-tag>
        <span>有效资料版本：{{ result.scope?.publishedVersions?.length || 0 }} 份</span>
        <span v-if="result.timingsMs?.total !== undefined">总耗时：{{ result.timingsMs.total }} ms</span>
        <span v-if="result.queryInfo?.subQueries?.length > 1">
          拆分子问题：{{ result.queryInfo.subQueries.join(' ｜ ') }}
        </span>
      </div>

      <section class="evidence-section">
        <h2>最终入选证据（最多 6 条）</h2>
        <el-empty v-if="!result.evidence?.length" description="当前检索范围未命中足够证据" />
        <div v-else class="evidence-list">
          <article v-for="item in result.evidence" :key="item.chunkId" class="evidence-card">
            <header>
              <el-tag type="primary" effect="dark" size="small">{{ item.evidenceNo }}</el-tag>
              <strong>{{ item.title || '正文切片' }}</strong>
              <span class="doc-name">{{ item.documentTitle }}</span>
              <a :href="originalPageUrl(item)" target="_blank" rel="noopener">
                PDF 第 {{ item.pdfPageFrom }}{{ item.pdfPageTo !== item.pdfPageFrom ? '–' + item.pdfPageTo : '' }} 页
              </a>
            </header>
            <div class="scores">
              <span v-if="item.bm25Rank">BM25 #{{ item.bm25Rank }}</span>
              <span v-if="item.vectorRank">向量 #{{ item.vectorRank }}</span>
              <span>RRF {{ item.rrfScore }}</span>
              <span v-if="item.rerankScore !== null && item.rerankScore !== undefined">重排分 {{ item.rerankScore }}</span>
            </div>
            <div v-if="item.assetId" class="figure-preview">
              <a :href="assetImageUrl(item)" target="_blank" rel="noopener">
                <img :src="assetImageUrl(item)" :alt="item.title || '命中图示'" loading="lazy" />
              </a>
              <pre>{{ item.content }}</pre>
            </div>
            <pre v-else>{{ item.content }}</pre>
          </article>
        </div>
      </section>

      <el-collapse v-if="result.stages?.length" class="stages">
        <el-collapse-item
          v-for="stage in result.stages"
          :key="stage.stage"
          :name="stage.stage"
        >
          <template #title>
            <div class="stage-title">
              <span>{{ stageTitles[stage.stage] || stage.stage }}</span>
              <el-tag size="small" :type="stage.status === 'OK' ? 'success' : stage.status === 'DEGRADED' ? 'warning' : 'info'">
                {{ stage.status }}
              </el-tag>
              <span v-if="stage.elapsedMs !== undefined" class="muted">{{ stage.elapsedMs }} ms</span>
              <span class="muted">条数：{{ stage.items?.length ?? stage.hitCount ?? 0 }}</span>
            </div>
          </template>
          <p v-if="stage.note" class="stage-note">{{ stage.note }}</p>
          <el-table v-if="stage.items?.length" :data="stage.items" size="small" border>
            <el-table-column prop="chunkId" label="切片 ID" width="110" />
            <el-table-column v-if="stage.stage === 'fusion' || stage.stage === 'rerank'" prop="title" label="标题" min-width="180" show-overflow-tooltip />
            <el-table-column v-if="stage.stage === 'bm25' || stage.stage === 'vector'" prop="rank" label="排名" width="80" />
            <el-table-column v-if="stage.stage === 'bm25' || stage.stage === 'vector'" prop="score" label="分数" width="110" />
            <el-table-column v-if="stage.stage === 'fusion'" prop="bm25Rank" label="BM25排名" width="100" />
            <el-table-column v-if="stage.stage === 'fusion'" prop="vectorRank" label="向量排名" width="100" />
            <el-table-column v-if="stage.stage === 'fusion' || stage.stage === 'rerank'" prop="rrfScore" label="RRF分" width="100" />
            <el-table-column v-if="stage.stage === 'fusion'" prop="selectionReason" label="入选规则" min-width="150" />
            <el-table-column v-if="stage.stage === 'rerank'" prop="rerankScore" label="重排分" width="110" />
          </el-table>
        </el-collapse-item>
      </el-collapse>

      <div v-if="result.excluded?.length" class="excluded-box">
        <strong>复核阶段排除的候选（{{ result.excluded.length }} 条）：</strong>
        <ul>
          <li v-for="ex in result.excluded" :key="ex.versionId + ':' + ex.chunkId">
            版本 {{ ex.versionId }} / 切片 {{ ex.chunkId }} — {{ ex.reason }}
          </li>
        </ul>
      </div>
    </div>
  </section>
</template>

<style scoped>
.retrieval-panel { display: grid; gap: 14px; }
.query-form { display: grid; gap: 10px; }
.sub-filters { display: flex; flex-wrap: wrap; gap: 10px; align-items: center; }
.sub-filters .el-select { width: 210px; }
.error { color: var(--cm-danger); margin: 0; }
.result-area { display: grid; gap: 16px; }
.summary-bar { display: flex; flex-wrap: wrap; gap: 12px; align-items: center; padding: 12px 14px; border-radius: 8px; background: var(--cm-primary-soft); border: 1px solid var(--cm-primary-border); font-size: 13px; color: var(--cm-ink-2); }
.evidence-section h2 { margin: 0 0 10px; font-size: 17px; color: var(--cm-ink); }
.evidence-list { display: grid; gap: 12px; }
.evidence-card { padding: 14px; border: 1px solid var(--cm-border); border-radius: 10px; background: var(--cm-surface); }
.evidence-card header { display: flex; flex-wrap: wrap; gap: 8px 12px; align-items: center; }
.evidence-card a { color: var(--cm-primary); font-size: 13px; }
.doc-name { color: var(--cm-muted); font-size: 13px; }
.scores { display: flex; flex-wrap: wrap; gap: 10px; margin: 6px 0; font-size: 12px; color: var(--cm-muted); }
.figure-preview { display: grid; grid-template-columns: minmax(180px, 260px) minmax(0, 1fr); gap: 12px; align-items: start; margin-top: 8px; }
.figure-preview img { width: 100%; max-height: 220px; object-fit: contain; border: 1px solid var(--cm-border); border-radius: 6px; background: var(--cm-surface-soft); }
pre { margin: 8px 0 0; white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.6; font-size: 13px; }
.stage-title { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.muted { font-size: 12px; color: var(--cm-muted); }
.stage-note { margin: 0 0 8px; font-size: 13px; color: var(--cm-warning); }
.excluded-box { padding: 12px 14px; border-radius: 8px; background: var(--cm-surface-soft); border: 1px solid var(--cm-border); color: var(--cm-ink-2); font-size: 13px; }
.excluded-box ul { margin: 6px 0 0; padding-left: 18px; }
</style>
