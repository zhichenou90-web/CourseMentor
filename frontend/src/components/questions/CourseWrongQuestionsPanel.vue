<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { ChatDotRound, RefreshRight } from '@element-plus/icons-vue'
import http from '../../api/http'
import { difficultyLabels, formatDateTime, questionError, studentAssetUrl } from '../../api/questions'

const props = defineProps({
  courseId: { type: String, required: true },
  chapterId: { type: String, default: '' },
  knowledgePointId: { type: String, default: '' },
  readOnly: { type: Boolean, default: false }
})

const emit = defineEmits(['practice-question', 'ask-ai'])

const loading = ref(false)
const pageData = ref({ items: [], page: 1, pageSize: 20, total: 0 })
let loadSeq = 0
const difficultyFilter = ref('')
const statusFilter = ref('ALL') // ALL | ACTIVE | RESTRICTED
const sortMode = ref('RECENT') // RECENT | COUNT
const expandedMap = reactive({})
const previewUrl = ref('')

/** 按当前课程及可选章节/知识点筛选条件加载本人归并错题列表（带请求序号防并发覆盖）。 */
async function loadWrongQuestions(page = pageData.value.page) {
  if (!props.courseId) return
  const seq = ++loadSeq
  loading.value = true
  try {
    const { data } = await http.get(`/me/courses/${props.courseId}/wrong-questions`, {
      params: {
        page,
        pageSize: 20,
        ...(props.chapterId ? { chapterId: props.chapterId } : {}),
        ...(props.knowledgePointId ? { knowledgePointId: props.knowledgePointId } : {})
      }
    })
    if (seq !== loadSeq) return
    pageData.value = data.data || { items: [], page: 1, pageSize: 20, total: 0 }
  } catch (err) {
    if (seq === loadSeq) ElMessage.error(questionError(err, '加载错题本失败'))
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

const filteredItems = computed(() => {
  let list = [...(pageData.value.items || [])]
  if (props.chapterId) {
    list = list.filter(w => !w.chapterId || String(w.chapterId) === String(props.chapterId))
  }
  if (props.knowledgePointId) {
    list = list.filter(w => !w.knowledgePointId || String(w.knowledgePointId) === String(props.knowledgePointId))
  }
  if (difficultyFilter.value) {
    list = list.filter(w => w.difficulty === difficultyFilter.value)
  }
  if (statusFilter.value === 'ACTIVE') {
    list = list.filter(w => w.canPractice)
  } else if (statusFilter.value === 'RESTRICTED') {
    list = list.filter(w => !w.canPractice)
  }
  if (sortMode.value === 'COUNT') {
    list.sort((a, b) => (b.wrongCount || 0) - (a.wrongCount || 0))
  }
  return list
})

const highFreqCount = computed(() => (pageData.value.items || []).filter(w => (w.wrongCount || 0) >= 2).length)
const hasActiveFilter = computed(() =>
  Boolean(difficultyFilter.value || statusFilter.value !== 'ALL' || sortMode.value !== 'RECENT')
)

/** 一键清空难度、状态与排序筛选，恢复默认视图。 */
function resetFilters() {
  difficultyFilter.value = ''
  statusFilter.value = 'ALL'
  sortMode.value = 'RECENT'
}

/** 切换单条错题的参考答案与解析展开状态。 */
function toggleAnalysis(qid) {
  expandedMap[qid] = !expandedMap[qid]
}

/** 构造错题归因提示并通知父级联动右侧 AI 伴学分屏。 */
function askAiForWrong(w) {
  const prompt = `我在知识点「${w.knowledgePointTitle}」的一道单选题中累计答错 ${w.wrongCount} 次，最近错选了 ${w.lastSelectedOptionKey}。请结合课程资料帮我分析常见易错点，并讲清这道题的解题思路：${(w.stem || '').slice(0, 180)}`
  emit('ask-ai', { text: prompt, chapterId: w.chapterId || '' })
}

watch(
  [() => props.courseId, () => props.chapterId, () => props.knowledgePointId],
  ([nextCourse], [prevCourse] = []) => {
    if (nextCourse !== prevCourse) {
      pageData.value = { items: [], page: 1, pageSize: 20, total: 0 }
    }
    void loadWrongQuestions(1)
  },
  { immediate: true }
)

defineExpose({ reload: loadWrongQuestions })
</script>

<template>
  <section class="wrong-panel">
    <div class="summary-strip">
      <div class="sum-plain">
        <span>当前课程错题 <strong>{{ pageData.total }}</strong> 道</span>
        <span class="sum-sep">·</span>
        <span>本页高频错题（≥2次）<strong :class="{ 'bad-pick': highFreqCount > 0 }">{{ highFreqCount }}</strong> 道</span>
      </div>
      <div class="filter-controls">
        <el-select v-model="difficultyFilter" clearable size="small" placeholder="全部难度" style="width: 112px;">
          <el-option label="基础" value="EASY" />
          <el-option label="中等" value="MEDIUM" />
          <el-option label="较难" value="HARD" />
        </el-select>
        <el-select v-model="statusFilter" size="small" style="width: 132px;">
          <el-option label="全部错题" value="ALL" />
          <el-option label="可重练错题" value="ACTIVE" />
          <el-option label="已下架摘要" value="RESTRICTED" />
        </el-select>
        <el-select v-model="sortMode" size="small" style="width: 132px;">
          <el-option label="最近出错优先" value="RECENT" />
          <el-option label="错误次数优先" value="COUNT" />
        </el-select>
        <el-button v-if="hasActiveFilter" size="small" link type="primary" @click="resetFilters">重置筛选</el-button>
        <el-button size="small" @click="loadWrongQuestions(pageData.page)">刷新</el-button>
      </div>
    </div>

    <div v-loading="loading" class="wrong-list">
      <el-empty
        v-if="!loading && !filteredItems.length"
        :description="pageData.total ? '当前筛选条件下暂无匹配错题' : '本课程目前没有错题记录，继续保持！'"
      >
        <el-button v-if="hasActiveFilter" type="primary" plain @click="resetFilters">重置筛选</el-button>
      </el-empty>

      <article v-for="w in filteredItems" :key="w.questionId" class="wrong-card">
        <header class="w-head">
          <div class="w-tags">
            <span class="w-kp">{{ w.chapterTitle }} / {{ w.knowledgePointTitle }}</span>
            <span class="w-sep">·</span>
            <span class="bad-pick">累计错 {{ w.wrongCount }} 次</span>
            <template v-if="difficultyLabels[w.difficulty]">
              <span class="w-sep">·</span>
              <span class="w-diff">{{ difficultyLabels[w.difficulty].label }}</span>
            </template>
            <template v-if="!w.canPractice">
              <span class="w-sep">·</span>
              <span class="cm-dot-badge warning"><i />已下架 · 仅保留摘要</span>
            </template>
          </div>
          <div v-if="w.canPractice && !readOnly" class="w-actions">
            <el-button size="small" plain :icon="ChatDotRound" @click="askAiForWrong(w)">AI 错因辅导</el-button>
            <el-button size="small" type="primary" :icon="RefreshRight" @click="emit('practice-question', w.questionId)">
              去重练
            </el-button>
          </div>
        </header>

        <div class="w-meta">
          <span>题目 #{{ w.questionId }}（版本 #{{ w.questionVersionId }}）</span>
          <span>最近选答：<strong class="bad-pick">{{ w.lastSelectedOptionKey }}</strong></span>
          <span>最近错题时间：{{ formatDateTime(w.lastWrongAt) }}</span>
        </div>

        <template v-if="w.canPractice">
          <p class="w-stem">{{ w.stem }}</p>
          <div v-if="w.stemImages?.length" class="img-row">
            <img
              v-for="img in w.stemImages"
              :key="img.assetId"
              :src="studentAssetUrl(courseId, img.assetId)"
              :alt="img.altText || '错题题干配图'"
              @click="previewUrl = studentAssetUrl(courseId, img.assetId)"
            />
          </div>

          <div class="analysis-toggle">
            <el-button link type="primary" size="small" @click="toggleAnalysis(w.questionId)">
              {{ expandedMap[w.questionId] ? '收起答案与解析' : '查看正确答案与解析' }}
            </el-button>
          </div>

          <div v-if="expandedMap[w.questionId]" class="analysis-box">
            <p class="right-ans"><strong>正确答案：{{ w.correctOptionKey }}</strong></p>
            <p class="exp-text">{{ w.explanation || '暂无文字解析' }}</p>
            <div v-if="w.explanationImages?.length" class="img-row">
              <img
                v-for="img in w.explanationImages"
                :key="img.assetId"
                :src="studentAssetUrl(courseId, img.assetId)"
                :alt="img.altText || '解析配图'"
                @click="previewUrl = studentAssetUrl(courseId, img.assetId)"
              />
            </div>
          </div>
        </template>
      </article>
    </div>

    <div v-if="pageData.total > pageData.pageSize" class="pager">
      <el-pagination
        background
        layout="total, prev, pager, next"
        :total="pageData.total"
        :page-size="pageData.pageSize"
        :current-page="pageData.page"
        @current-change="loadWrongQuestions"
      />
    </div>

    <el-dialog v-if="previewUrl" :model-value="true" title="错题配图放大预览" width="min(92vw, 760px)" @close="previewUrl = ''">
      <img :src="previewUrl" alt="错题大图" style="max-width: 100%; display: block; margin: 0 auto;" />
    </el-dialog>
  </section>
</template>

<style scoped>
.wrong-panel {
  display: grid;
  gap: 14px;
}

.summary-strip {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 12px 14px;
  background: var(--cm-surface);
  border: 1px solid var(--cm-border);
  border-radius: 11px;
}

.sum-plain {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  color: var(--cm-ink-2);
}

.sum-sep,
.w-sep {
  color: var(--cm-border-strong);
}

.w-kp {
  font-size: 13px;
  font-weight: 600;
  color: var(--cm-ink);
}

.w-diff {
  font-size: 12.2px;
  color: var(--cm-muted);
}

.filter-controls {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-left: auto;
}

.wrong-list {
  display: grid;
  gap: 12px;
  min-height: 120px;
}

.wrong-card {
  padding: 16px 18px;
  background: var(--cm-surface);
  border: 1px solid var(--cm-border);
  border-radius: 12px;
  display: grid;
  gap: 10px;
  box-shadow: var(--cm-shadow-sm);
}

.w-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 10px;
  flex-wrap: wrap;
}

.w-tags,
.w-actions {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
  align-items: center;
}

.w-meta {
  display: flex;
  gap: 14px;
  flex-wrap: wrap;
  font-size: 12.2px;
  color: var(--cm-muted);
}

.bad-pick {
  color: var(--cm-danger);
}

.w-stem {
  margin: 0;
  font-size: 14.2px;
  font-weight: 600;
  color: var(--cm-ink);
  white-space: pre-wrap;
  line-height: 1.65;
}

.img-row {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
}

.img-row img {
  max-width: 220px;
  max-height: 150px;
  border: 1px solid var(--cm-border);
  border-radius: 8px;
  cursor: zoom-in;
}

.analysis-box {
  padding: 12px 14px;
  border-radius: 9px;
  background: #f0fdf4;
  border: 1px solid #bbf7d0;
  display: grid;
  gap: 8px;
}

.right-ans {
  margin: 0;
  color: #065f46;
}

.exp-text {
  margin: 0;
  font-size: 13.5px;
  color: var(--cm-ink-2);
  white-space: pre-wrap;
}

.pager {
  display: flex;
  justify-content: flex-end;
}
</style>
