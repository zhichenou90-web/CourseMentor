<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { ChatDotRound } from '@element-plus/icons-vue'
import http from '../../api/http'
import { difficultyLabels, questionError, studentAssetUrl } from '../../api/questions'

const props = defineProps({
  courseId: { type: String, required: true },
  chapters: { type: Array, default: () => [] },
  initialQuestionId: { type: String, default: '' },
  externalChapterId: { type: String, default: '' },
  externalPointId: { type: String, default: '' }
})

const emit = defineEmits(['ask-ai', 'clear-question-focus', 'clear-filters'])

const loading = ref(false)
const questions = ref([])
const total = ref(0)
const viewMode = ref('focus') // focus | list
const focusIndex = ref(0)
const focusedQuestionId = ref(props.initialQuestionId || '')

const filters = reactive({
  chapterId: '',
  knowledgePointId: '',
  difficulty: '',
  page: 1,
  pageSize: 50
})

// 按题目版本保存学生当前选择、幂等键与已提交判分结果
const selections = reactive({})
const submitKeys = reactive({})
const results = reactive({})
const submittingId = ref('')
const previewUrl = ref('')

const currentFocusQuestion = computed(() => questions.value[focusIndex.value] || null)
const answeredCount = computed(() =>
  questions.value.reduce((acc, q) => (results[questionKey(q)] ? acc + 1 : acc), 0)
)
const hasActiveFilters = computed(() =>
  Boolean(focusedQuestionId.value || filters.chapterId || filters.knowledgePointId || filters.difficulty)
)

/** 清除全部章节、知识点、难度及错题定位筛选条件并重新加载题目列表。 */
function clearAllFilters() {
  focusedQuestionId.value = ''
  filters.chapterId = ''
  filters.knowledgePointId = ''
  filters.difficulty = ''
  filters.page = 1
  focusIndex.value = 0
  emit('clear-question-focus')
  emit('clear-filters')
  void loadQuestions()
}

/** 从空白练习状态一键唤醒 AI 伴学生成一道即时练手单选题。 */
function tryAiInstantPractice() {
  emit('ask-ai', {
    text: '请根据本课程核心知识点，为我生成一道即时练习单选题。',
    chapterId: filters.chapterId || '',
    autoSend: true
  })
}

/** 按课程与筛选条件加载当前已发布的正式单选题；指定重练题号时精准定位最新版。 */
async function loadQuestions() {
  loading.value = true
  try {
    const params = focusedQuestionId.value
      ? { page: 1, pageSize: 1, questionId: focusedQuestionId.value }
      : {
          page: filters.page,
          pageSize: filters.pageSize,
          ...(filters.chapterId ? { chapterId: filters.chapterId } : {}),
          ...(filters.knowledgePointId ? { knowledgePointId: filters.knowledgePointId } : {}),
          ...(filters.difficulty ? { difficulty: filters.difficulty } : {})
        }
    const { data } = await http.get(`/courses/${props.courseId}/exercise-questions`, { params })
    questions.value = data.data.items || []
    total.value = data.data.total || 0
    if (focusedQuestionId.value) {
      focusIndex.value = 0
    } else if (focusIndex.value >= questions.value.length) {
      focusIndex.value = 0
    }
  } catch (err) {
    ElMessage.error(questionError(err, '加载正式练习题失败'))
  } finally {
    loading.value = false
  }
}

/** 退出定向错题重练模式，恢复展示完整练习题库。 */
function exitQuestionFocus() {
  focusedQuestionId.value = ''
  filters.page = 1
  focusIndex.value = 0
  emit('clear-question-focus')
  void loadQuestions()
}

/** 修改难度筛选时退出定向错题聚焦并回到第一页重新查询。 */
function applyDifficultyFilter() {
  if (focusedQuestionId.value) {
    focusedQuestionId.value = ''
    emit('clear-question-focus')
  }
  filters.page = 1
  focusIndex.value = 0
  void loadQuestions()
}

/** 专注模式下支持键盘快捷键：1-4 / A-D 选选项、Enter 提交、左右方向键切题。 */
function handleKeyboardShortcut(event) {
  if (viewMode.value !== 'focus' || previewUrl.value || !currentFocusQuestion.value) return
  if (event.ctrlKey || event.metaKey || event.altKey) return
  const tag = event.target?.tagName
  if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || event.target?.isContentEditable) return

  const q = currentFocusQuestion.value
  const qKey = questionKey(q)
  const key = event.key

  if (key === 'ArrowLeft') {
    if (focusIndex.value > 0) {
      event.preventDefault()
      focusIndex.value--
    }
    return
  }
  if (key === 'ArrowRight') {
    if (focusIndex.value < questions.value.length - 1) {
      event.preventDefault()
      focusIndex.value++
    }
    return
  }
  if (key === 'Enter') {
    if (!results[qKey] && selections[qKey]) {
      event.preventDefault()
      void submitAnswer(q)
    }
    return
  }

  if (results[qKey]) return
  const upper = key.toUpperCase()
  const digitIdx = ['1', '2', '3', '4'].indexOf(key)
  let targetKey = ''
  if (digitIdx >= 0 && q.options?.[digitIdx]) {
    targetKey = q.options[digitIdx].key
  } else if (['A', 'B', 'C', 'D'].includes(upper) && q.options?.some(opt => opt.key === upper)) {
    targetKey = upper
  }
  if (targetKey) {
    event.preventDefault()
    selections[qKey] = targetKey
    onSelectOption(qKey)
  }
}

onMounted(() => window.addEventListener('keydown', handleKeyboardShortcut))
onBeforeUnmount(() => window.removeEventListener('keydown', handleKeyboardShortcut))

watch(() => props.courseId, () => {
  focusedQuestionId.value = props.initialQuestionId || ''
  filters.chapterId = focusedQuestionId.value ? '' : (props.externalChapterId || '')
  filters.knowledgePointId = focusedQuestionId.value ? '' : (props.externalPointId || '')
  filters.page = 1
  focusIndex.value = 0
  void loadQuestions()
}, { immediate: true })

watch(() => props.initialQuestionId, next => {
  if (next) {
    focusedQuestionId.value = String(next)
    filters.chapterId = ''
    filters.knowledgePointId = ''
    filters.difficulty = ''
    filters.page = 1
    focusIndex.value = 0
    void loadQuestions()
  }
})

watch(
  () => [props.externalChapterId, props.externalPointId],
  ([chId, ptId]) => {
    focusedQuestionId.value = ''
    filters.chapterId = chId || ''
    filters.knowledgePointId = ptId || ''
    filters.page = 1
    focusIndex.value = 0
    void loadQuestions()
  }
)

/** 更改某道题选项时重置本次提交的幂等键。 */
function onSelectOption(qKey) {
  submitKeys[qKey] = crypto.randomUUID()
}

/** 构造唯一版本键，区分同一题目不同发布版本。 */
function questionKey(q) {
  return `${q.questionId}:${q.questionVersionId}`
}

/** 提交单道正式单选题作答（幂等防重，遇 409 版本冲突提示并自动重载）。 */
async function submitAnswer(q) {
  const qKey = questionKey(q)
  const selected = selections[qKey]
  if (!selected) {
    ElMessage.warning('请先选择一个选项后再提交')
    return
  }
  if (!submitKeys[qKey]) submitKeys[qKey] = crypto.randomUUID()
  submittingId.value = qKey
  try {
    const { data } = await http.post(
      `/courses/${props.courseId}/answer-attempts`,
      { questionId: q.questionId, questionVersionId: q.questionVersionId, selectedOptionKey: selected },
      { headers: { 'Idempotency-Key': submitKeys[qKey] } }
    )
    results[qKey] = data.data
    ElMessage.success(data.data.isCorrect ? '回答正确，已计入学习统计' : '回答有误，已自动记入错题本')
  } catch (err) {
    const code = err?.response?.data?.code
    ElMessage.error(questionError(err, '提交答案失败'))
    if (code === 'VERSION_CONFLICT') {
      await loadQuestions()
    }
  } finally {
    submittingId.value = ''
  }
}

/** 清除单道题的当前作答结果以便主动再次练习（生成新幂等键计作新一次提交）。 */
function retryQuestion(q) {
  const qKey = questionKey(q)
  delete results[qKey]
  delete selections[qKey]
  submitKeys[qKey] = crypto.randomUUID()
}

/** 触发右侧 AI 伴学分屏讲解当前题目关联的知识点。 */
function askAiAboutQuestion(q) {
  emit('ask-ai', {
    text: `请结合课程讲义，帮我系统梳理知识点「${q.knowledgePointTitle}」的核心原理与常见解题易错点。`,
    chapterId: q.chapterId || ''
  })
}

/** 计算答题卡单个题号的视觉状态类。 */
function sheetItemClass(q, idx) {
  const res = results[questionKey(q)]
  return [
    'sheet-num',
    {
      current: idx === focusIndex.value,
      ok: Boolean(res?.isCorrect),
      err: Boolean(res && !res.isCorrect)
    }
  ]
}
</script>

<template>
  <section class="practice">
    <el-alert
      v-if="focusedQuestionId"
      type="info"
      :closable="false"
      show-icon
      title="已为你精准定位当前错题的最新已发布版本，可直接作答重练。"
    >
      <template #default>
        <el-button size="small" type="primary" plain @click="exitQuestionFocus">查看全部练习题</el-button>
      </template>
    </el-alert>

    <div class="bar">
      <div class="bar-filters">
        <el-select
          v-model="filters.difficulty"
          clearable
          size="small"
          placeholder="全部难度"
          style="width: 120px;"
          @change="applyDifficultyFilter"
        >
          <el-option label="基础" value="EASY" />
          <el-option label="中等" value="MEDIUM" />
          <el-option label="较难" value="HARD" />
        </el-select>
        <el-button size="small" @click="loadQuestions">刷新</el-button>
        <span v-if="questions.length" class="progress-badge">
          本页已判分 {{ answeredCount }} / {{ questions.length }}
        </span>
      </div>

      <el-segmented
        v-model="viewMode"
        size="small"
        :options="[
          { label: '单题专注 + 答题卡', value: 'focus' },
          { label: '全部列表', value: 'list' }
        ]"
      />
    </div>

    <div v-loading="loading" class="stage">
      <el-empty
        v-if="!loading && !questions.length"
        :description="hasActiveFilters ? '当前筛选条件下暂无已发布的正式练习题' : '本课程暂未发布正式练习题'"
      >
        <el-button v-if="hasActiveFilters" type="primary" plain size="small" @click="clearAllFilters">
          清除筛选，查看全部题目
        </el-button>
        <el-button v-else type="primary" size="small" :icon="ChatDotRound" @click="tryAiInstantPractice">
          去 AI 伴学试做即时题
        </el-button>
      </el-empty>

      <!-- 单题专注模式 -->
      <div v-else-if="viewMode === 'focus' && currentFocusQuestion" class="focus-layout">
        <div class="focus-main">
          <article :class="['q-card', { highlight: initialQuestionId && String(currentFocusQuestion.questionId) === String(initialQuestionId) }]">
            <header class="q-head">
              <div class="q-tags">
                <span class="q-num">第 {{ (filters.page - 1) * filters.pageSize + focusIndex + 1 }} 题</span>
                <span class="q-meta-sep">·</span>
                <span class="q-meta-txt">{{ currentFocusQuestion.chapterTitle }} / {{ currentFocusQuestion.knowledgePointTitle }}</span>
                <span class="q-meta-sep">·</span>
                <span class="q-meta-txt">{{ difficultyLabels[currentFocusQuestion.difficulty]?.label }}</span>
              </div>
              <el-button size="small" text type="primary" :icon="ChatDotRound" @click="askAiAboutQuestion(currentFocusQuestion)">
                让 AI 讲解考点
              </el-button>
            </header>

            <p class="stem">{{ currentFocusQuestion.stem }}</p>

            <div v-if="currentFocusQuestion.stemImages?.length" class="img-row">
              <img
                v-for="img in currentFocusQuestion.stemImages"
                :key="img.assetId"
                :src="studentAssetUrl(courseId, img.assetId)"
                :alt="img.altText || '题干配图'"
                @click="previewUrl = studentAssetUrl(courseId, img.assetId)"
              />
            </div>

            <el-radio-group
              v-model="selections[questionKey(currentFocusQuestion)]"
              :disabled="Boolean(results[questionKey(currentFocusQuestion)])"
              class="opt-group"
              @change="onSelectOption(questionKey(currentFocusQuestion))"
            >
              <label
                v-for="opt in currentFocusQuestion.options"
                :key="opt.key"
                :class="[
                  'opt-item',
                  {
                    selected: selections[questionKey(currentFocusQuestion)] === opt.key,
                    correct: results[questionKey(currentFocusQuestion)] && results[questionKey(currentFocusQuestion)].correctOptionKey === opt.key,
                    wrong: results[questionKey(currentFocusQuestion)] && !results[questionKey(currentFocusQuestion)].isCorrect && selections[questionKey(currentFocusQuestion)] === opt.key
                  }
                ]"
              >
                <el-radio :value="opt.key">
                  <span class="opt-key">{{ opt.key }}.</span> {{ opt.text }}
                </el-radio>
                <img
                  v-if="opt.imageAssetId"
                  class="opt-img"
                  :src="studentAssetUrl(courseId, opt.imageAssetId)"
                  :alt="opt.imageAltText || `选项 ${opt.key} 配图`"
                  @click.stop.prevent="previewUrl = studentAssetUrl(courseId, opt.imageAssetId)"
                />
              </label>
            </el-radio-group>

            <div class="actions">
              <el-button
                v-if="!results[questionKey(currentFocusQuestion)]"
                type="primary"
                :loading="submittingId === questionKey(currentFocusQuestion)"
                @click="submitAnswer(currentFocusQuestion)"
              >
                提交答案并即时判分
              </el-button>
              <template v-else>
                <el-button @click="retryQuestion(currentFocusQuestion)">再练一次</el-button>
                <el-button
                  v-if="focusIndex < questions.length - 1"
                  type="primary"
                  @click="focusIndex++"
                >
                  下一题 →
                </el-button>
              </template>
            </div>

            <section
              v-if="results[questionKey(currentFocusQuestion)]"
              :class="['result-box', results[questionKey(currentFocusQuestion)].isCorrect ? 'ok' : 'wrong']"
            >
              <p class="result-title">
                <strong>{{ results[questionKey(currentFocusQuestion)].isCorrect ? '✓ 回答正确' : '✕ 回答错误' }}</strong>
                <span>你的选择：{{ results[questionKey(currentFocusQuestion)].selectedOptionKey }}</span>
                <span>正确答案：{{ results[questionKey(currentFocusQuestion)].correctOptionKey }}</span>
              </p>
              <p class="exp">{{ results[questionKey(currentFocusQuestion)].explanation }}</p>
              <div v-if="results[questionKey(currentFocusQuestion)].explanationImages?.length" class="img-row">
                <img
                  v-for="img in results[questionKey(currentFocusQuestion)].explanationImages"
                  :key="img.assetId"
                  :src="studentAssetUrl(courseId, img.assetId)"
                  :alt="img.altText || '解析配图'"
                  @click="previewUrl = studentAssetUrl(courseId, img.assetId)"
                />
              </div>
            </section>
          </article>

          <div class="focus-nav">
            <el-button :disabled="focusIndex === 0" @click="focusIndex--">← 上一题</el-button>
            <span class="nav-pos">本页第 {{ focusIndex + 1 }} / {{ questions.length }} 题</span>
            <el-button :disabled="focusIndex >= questions.length - 1" @click="focusIndex++">下一题 →</el-button>
          </div>
          <p class="kbd-hint">快捷键：1–4 选选项 · Enter 提交 · ← / → 切题</p>
        </div>

        <aside class="sheet-card">
          <h4>本页题号答题卡</h4>
          <div class="sheet-grid">
            <button
              v-for="(q, idx) in questions"
              :key="questionKey(q)"
              type="button"
              :class="sheetItemClass(q, idx)"
              @click="focusIndex = idx"
            >
              {{ (filters.page - 1) * filters.pageSize + idx + 1 }}
            </button>
          </div>
          <div class="sheet-legend">
            <span><i class="dot ok" />答对</span>
            <span><i class="dot err" />错题</span>
            <span><i class="dot cur" />当前</span>
          </div>
        </aside>
      </div>

      <!-- 全部列表模式 -->
      <div v-else class="list">
        <article
          v-for="(q, idx) in questions"
          :key="questionKey(q)"
          :class="['q-card', { highlight: initialQuestionId && String(q.questionId) === String(initialQuestionId) }]"
        >
          <header class="q-head">
            <div class="q-tags">
              <span class="q-num">第 {{ (filters.page - 1) * filters.pageSize + idx + 1 }} 题</span>
              <span class="q-meta-sep">·</span>
              <span class="q-meta-txt">{{ q.chapterTitle }} / {{ q.knowledgePointTitle }}</span>
              <span class="q-meta-sep">·</span>
              <span class="q-meta-txt">{{ difficultyLabels[q.difficulty]?.label }}</span>
            </div>
            <el-button size="small" text type="primary" :icon="ChatDotRound" @click="askAiAboutQuestion(q)">
              让 AI 讲解考点
            </el-button>
          </header>

          <p class="stem">{{ q.stem }}</p>

          <div v-if="q.stemImages?.length" class="img-row">
            <img
              v-for="img in q.stemImages"
              :key="img.assetId"
              :src="studentAssetUrl(courseId, img.assetId)"
              :alt="img.altText || '题干配图'"
              @click="previewUrl = studentAssetUrl(courseId, img.assetId)"
            />
          </div>

          <el-radio-group
            v-model="selections[questionKey(q)]"
            :disabled="Boolean(results[questionKey(q)])"
            class="opt-group"
            @change="onSelectOption(questionKey(q))"
          >
            <label v-for="opt in q.options" :key="opt.key" class="opt-item">
              <el-radio :value="opt.key">
                <span class="opt-key">{{ opt.key }}.</span> {{ opt.text }}
              </el-radio>
              <img
                v-if="opt.imageAssetId"
                class="opt-img"
                :src="studentAssetUrl(courseId, opt.imageAssetId)"
                :alt="opt.imageAltText || `选项 ${opt.key} 配图`"
                @click.stop.prevent="previewUrl = studentAssetUrl(courseId, opt.imageAssetId)"
              />
            </label>
          </el-radio-group>

          <div class="actions">
            <el-button
              v-if="!results[questionKey(q)]"
              type="primary"
              :loading="submittingId === questionKey(q)"
              @click="submitAnswer(q)"
            >
              提交答案
            </el-button>
            <el-button v-else @click="retryQuestion(q)">再练一次</el-button>
          </div>

          <section v-if="results[questionKey(q)]" :class="['result-box', results[questionKey(q)].isCorrect ? 'ok' : 'wrong']">
            <p class="result-title">
              <strong>{{ results[questionKey(q)].isCorrect ? '✓ 回答正确' : '✕ 回答错误' }}</strong>
              <span>你的选择：{{ results[questionKey(q)].selectedOptionKey }}</span>
              <span>正确答案：{{ results[questionKey(q)].correctOptionKey }}</span>
            </p>
            <p class="exp">{{ results[questionKey(q)].explanation }}</p>
            <div v-if="results[questionKey(q)].explanationImages?.length" class="img-row">
              <img
                v-for="img in results[questionKey(q)].explanationImages"
                :key="img.assetId"
                :src="studentAssetUrl(courseId, img.assetId)"
                :alt="img.altText || '解析配图'"
                @click="previewUrl = studentAssetUrl(courseId, img.assetId)"
              />
            </div>
          </section>
        </article>
      </div>
    </div>

    <div v-if="total > filters.pageSize" class="pager">
      <el-pagination
        background
        layout="total, prev, pager, next, jumper"
        :total="total"
        :page-size="filters.pageSize"
        v-model:current-page="filters.page"
        @current-change="loadQuestions"
      />
    </div>

    <el-dialog v-if="previewUrl" :model-value="true" title="题目配图放大预览" width="min(92vw, 760px)" @close="previewUrl = ''">
      <img :src="previewUrl" alt="题目大图" style="max-width: 100%; display: block; margin: 0 auto;" />
    </el-dialog>
  </section>
</template>

<style scoped>
.practice {
  display: grid;
  gap: 14px;
}

.bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.bar-filters {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  align-items: center;
}

.progress-badge {
  font-size: 12.5px;
  color: var(--cm-muted);
  font-weight: 500;
}

.q-meta-sep {
  color: var(--cm-border-strong);
}

.q-meta-txt {
  font-size: 12.5px;
  color: var(--cm-muted);
}

.kbd-hint {
  margin: 0;
  font-size: 12px;
  color: var(--cm-muted);
  text-align: center;
}

.actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  align-items: center;
}

.stage {
  min-height: 140px;
}

.focus-layout {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 190px;
  gap: 14px;
  align-items: start;
}

.focus-main {
  display: grid;
  gap: 12px;
}

.focus-nav {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
}

.nav-pos {
  font-size: 12.8px;
  color: var(--cm-muted);
}

.sheet-card {
  background: var(--cm-surface);
  border: 1px solid var(--cm-border);
  border-radius: 12px;
  padding: 14px;
  display: grid;
  gap: 10px;
}

.sheet-card h4 {
  margin: 0;
  font-size: 14px;
  font-family: var(--cm-font-serif);
  color: var(--cm-ink);
}

.sheet-hint {
  margin: -6px 0 0;
  font-size: 12px;
  color: var(--cm-muted);
}

.sheet-grid {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 6px;
}

.sheet-num {
  height: 32px;
  border-radius: 7px;
  border: 1px solid transparent;
  background: var(--cm-surface-soft);
  color: var(--cm-ink-2);
  font-weight: 600;
  font-size: 12.5px;
  cursor: pointer;
  transition: background 0.14s ease, color 0.14s ease;
}

.sheet-num:hover {
  background: #e2e8f0;
  color: var(--cm-ink);
}

.sheet-num.current {
  border-color: var(--cm-primary);
  background: var(--cm-primary);
  color: #ffffff;
}

.sheet-num.ok {
  background: var(--cm-success-soft);
  border-color: var(--cm-success);
  color: var(--cm-success);
}

.sheet-num.err {
  background: var(--cm-danger-soft);
  border-color: var(--cm-danger);
  color: var(--cm-danger);
}

.sheet-legend {
  display: flex;
  gap: 10px;
  font-size: 11.5px;
  color: var(--cm-muted);
}

.dot {
  display: inline-block;
  width: 8px;
  height: 8px;
  border-radius: 3px;
  margin-right: 4px;
}

.dot.ok { background: var(--cm-success); }
.dot.err { background: var(--cm-danger); }
.dot.cur { background: var(--cm-primary); }

.list {
  display: grid;
  gap: 14px;
}

.q-card {
  padding: 18px;
  background: var(--cm-surface);
  border: 1px solid var(--cm-border);
  border-radius: 10px;
  display: grid;
  gap: 12px;
  box-shadow: var(--cm-shadow-sm);
}

.q-card.highlight {
  border-color: var(--cm-primary);
  box-shadow: 0 0 0 2px rgba(31, 106, 100, 0.16);
}

.q-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.q-tags {
  display: flex;
  gap: 8px;
  align-items: center;
  flex-wrap: wrap;
}

.q-num {
  font-weight: 800;
  font-family: var(--cm-font-serif);
  color: var(--cm-ink);
}

.stem {
  margin: 0;
  font-size: 14.5px;
  font-weight: 600;
  white-space: pre-wrap;
  line-height: 1.65;
}

.img-row {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
}

.img-row img {
  max-width: 240px;
  max-height: 160px;
  border: 1px solid var(--cm-border);
  border-radius: 8px;
  cursor: zoom-in;
}

.opt-group {
  display: grid;
  gap: 8px;
}

.opt-item {
  display: grid;
  gap: 6px;
  padding: 10px 12px;
  border: 1px solid var(--cm-border);
  border-radius: 8px;
  background: var(--cm-surface);
  cursor: pointer;
  transition: border-color 0.14s ease, background 0.14s ease;
}

.opt-item.selected {
  border-color: var(--cm-primary);
  background: var(--cm-primary-soft);
}

.opt-item.correct {
  border-color: var(--cm-success);
  background: var(--cm-success-soft);
}

.opt-item.wrong {
  border-color: var(--cm-danger);
  background: var(--cm-danger-soft);
}

.opt-key {
  font-weight: 700;
}

.opt-img {
  max-width: 180px;
  max-height: 120px;
  border-radius: 6px;
  cursor: zoom-in;
  margin-left: 24px;
}

.result-box {
  padding: 12px 14px;
  border-radius: 8px;
  display: grid;
  gap: 8px;
}

.result-box.ok {
  background: var(--cm-success-soft);
  border: 1px solid rgba(46, 125, 91, 0.35);
  color: var(--cm-success);
}

.result-box.wrong {
  background: var(--cm-danger-soft);
  border: 1px solid rgba(184, 59, 42, 0.35);
  color: var(--cm-danger);
}

.result-title {
  margin: 0;
  display: flex;
  gap: 14px;
  flex-wrap: wrap;
}

.exp {
  margin: 0;
  white-space: pre-wrap;
  line-height: 1.65;
  color: var(--cm-ink-2);
}

.pager {
  display: flex;
  justify-content: flex-end;
}

@media (max-width: 820px) {
  .focus-layout {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
