<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import http from '../api/http'
import { formatDateTime, questionError } from '../api/questions'
import { useStudentContextStore } from '../stores/studentContext'

const router = useRouter()
const studentCtx = useStudentContextStore()

const courses = ref([])
const selectedCourseId = ref('')
const loadingCourses = ref(false)
const loadingPanel = ref(false)

const stats = ref(null)
const historyPage = ref({ items: [], page: 1, pageSize: 20, total: 0 })
let statsSeq = 0

const currentCourse = computed(() => courses.value.find(c => String(c.courseId) === String(selectedCourseId.value)))

const chapterOverview = computed(() => {
  const list = stats.value?.knowledgePoints || []
  if (!list.length) return []
  const map = new Map()
  for (const kp of list) {
    const key = kp.chapterTitle || '未分章节'
    if (!map.has(key)) {
      map.set(key, { chapterTitle: key, validAttempts: 0, wrongCount: 0, pointCount: 0 })
    }
    const acc = map.get(key)
    acc.validAttempts += Number(kp.validAttempts || 0)
    acc.wrongCount += Number(kp.wrongCount || 0)
    acc.pointCount += 1
  }
  return Array.from(map.values()).map(item => {
    const correct = Math.max(0, item.validAttempts - item.wrongCount)
    const accuracy = item.validAttempts > 0 ? correct / item.validAttempts : null
    return { ...item, accuracy }
  })
})

/** 按正确率返回现代语义色，避免进度条出现异常红叉图标。 */
function accuracyColor(acc) {
  if (acc === null || acc === undefined) return '#94a3b8'
  if (acc >= 0.85) return '#059669'
  if (acc >= 0.6) return '#d97706'
  return '#dc2626'
}

/** 针对单条作答记录跳回课程空间重练该题最新版。 */
function retryHistoryQuestion(row) {
  if (!selectedCourseId.value || currentCourse.value?.readOnly) return
  void router.push({
    name: 'student-course',
    params: { courseId: selectedCourseId.value },
    query: { tab: 'practice', questionId: row.questionId }
  })
}

/** 针对单条作答记录一键唤起课程空间 AI 伴学讲解。 */
function askAiForHistory(row) {
  if (!selectedCourseId.value || currentCourse.value?.readOnly) return
  studentCtx.queueAiPrompt({
    courseId: selectedCourseId.value,
    text: `我在作答「${row.knowledgePointTitle || '本课题目'}」时选择了 ${row.selectedOptionKey}（正确答案 ${row.correctOptionKey || '未知'}），请结合题干「${(row.stem || '').slice(0, 60)}…」帮我分析易错原因。`,
    chapterId: row.chapterId || '',
    autoSend: false
  })
  void router.push({
    name: 'student-course',
    params: { courseId: selectedCourseId.value },
    query: { tab: 'practice' }
  })
}

/** 加载本人有学习记录的课程（含已下架只读）并与已发布课程去重合并。 */
async function loadCourses() {
  loadingCourses.value = true
  try {
    const [learnRes, pubRes] = await Promise.all([
      http.get('/me/learning-courses', { params: { page: 1, pageSize: 100 } }),
      http.get('/courses', { params: { page: 1, pageSize: 100 } }).catch(() => ({ data: { data: { items: [] } } }))
    ])
    const map = new Map()
    for (const item of learnRes.data.data?.items || []) {
      map.set(String(item.courseId), item)
    }
    for (const pub of pubRes.data.data?.items || []) {
      if (!map.has(String(pub.courseId))) {
        map.set(String(pub.courseId), {
          courseId: pub.courseId,
          title: pub.title,
          status: pub.status || 'PUBLISHED',
          readOnly: false
        })
      }
    }
    courses.value = Array.from(map.values())
    if (courses.value.length && !selectedCourseId.value) {
      selectedCourseId.value = String(courses.value[0].courseId)
    }
  } catch (err) {
    ElMessage.error(questionError(err, '加载学习课程列表失败'))
  } finally {
    loadingCourses.value = false
  }
}

/** 按当前课程加载统计数据与分页作答历史（带请求序号防止快切课程覆盖）。 */
async function loadStatsAndHistory(page = historyPage.value.page) {
  if (!selectedCourseId.value) return
  const seq = ++statsSeq
  loadingPanel.value = true
  try {
    const [statRes, histRes] = await Promise.all([
      http.get(`/me/courses/${selectedCourseId.value}/statistics`),
      http.get(`/me/courses/${selectedCourseId.value}/answer-attempts`, { params: { page, pageSize: 20 } })
    ])
    if (seq !== statsSeq) return
    stats.value = statRes.data.data
    historyPage.value = histRes.data.data || { items: [], page: 1, pageSize: 20, total: 0 }
  } catch (err) {
    if (seq === statsSeq) ElMessage.error(questionError(err, '加载学习统计与作答历史失败'))
  } finally {
    if (seq === statsSeq) loadingPanel.value = false
  }
}

/** 格式化 0-1 正确率为百分比或无数据提示。 */
function formatPercent(acc) {
  if (acc === null || acc === undefined) return '暂无答题数据'
  return `${(acc * 100).toFixed(1)}%`
}

/** 针对薄弱知识点一键跳入课程空间右侧 AI 伴学分屏发起专项辅导。 */
function askAiForPoint(row) {
  if (!selectedCourseId.value || currentCourse.value?.readOnly) return
  studentCtx.queueAiPrompt({
    courseId: selectedCourseId.value,
    text: `我在知识点「${row.title}」的练习中作答 ${row.validAttempts} 次、答错 ${row.wrongCount} 次，请结合课程资料帮我针对性串讲并出一道检验单选题。`,
    autoSend: false
  })
  void router.push({
    name: 'student-course',
    params: { courseId: selectedCourseId.value },
    query: { tab: 'practice' }
  })
}

watch(selectedCourseId, () => {
  historyPage.value.page = 1
  void loadStatsAndHistory(1)
})

onMounted(loadCourses)
</script>

<template>
  <div class="stats-page">
    <header class="cm-topbar">
      <div class="cm-topbar-left">
        <div>
          <h1 class="cm-topbar-title">学习统计与作答历史</h1>
        </div>
      </div>

      <div class="course-controls">
        <el-select v-model="selectedCourseId" placeholder="选择课程" style="width: 260px;" :loading="loadingCourses">
          <el-option
            v-for="c in courses"
            :key="c.courseId"
            :label="`${c.title}${c.readOnly ? '（已下架·只读）' : ''}`"
            :value="String(c.courseId)"
          />
        </el-select>
        <el-tag v-if="currentCourse?.readOnly" type="warning">
          已下架 · 个人历史只读
        </el-tag>
        <el-button @click="loadStatsAndHistory(historyPage.page)">刷新</el-button>
      </div>
    </header>

    <div class="cm-page-body" v-loading="loadingCourses || loadingPanel">
      <div v-if="!loadingCourses && !courses.length" class="cm-card">
        <el-empty description="暂无课程学习记录">
          <el-button type="primary" @click="router.push({ name: 'student' })">前往课程广场</el-button>
        </el-empty>
      </div>

      <template v-else-if="stats">
        <!-- 4 格方案 B 统计 KPI -->
        <section class="kpi-grid">
          <div class="kpi-card highlight">
            <span class="kpi-label">有效正式作答</span>
            <strong class="kpi-val">{{ stats.validAttempts }} 次</strong>
            <small class="kpi-sub">不含聊天即时练习与重复重试</small>
          </div>
          <div class="kpi-card">
            <span class="kpi-label">答对次数</span>
            <strong class="kpi-val ok">{{ stats.correctCount }} 次</strong>
            <small class="kpi-sub">历史有效判定正确累计</small>
          </div>
          <div class="kpi-card">
            <span class="kpi-label">答错次数</span>
            <strong class="kpi-val bad">{{ stats.wrongCount }} 次</strong>
            <small class="kpi-sub">已自动归并至个人错题本</small>
          </div>
          <div class="kpi-card">
            <span class="kpi-label">综合正确率</span>
            <strong class="kpi-val">{{ formatPercent(stats.accuracy) }}</strong>
            <small class="kpi-sub">有效正确次数 / 有效作答次数</small>
          </div>
        </section>

        <!-- 按知识点掌握度表 -->
        <section class="cm-card">
          <div class="cm-section-head">
            <div>
              <h2 class="cm-section-title">按知识点掌握情况</h2>
            </div>
            <el-button
              v-if="currentCourse && !currentCourse.readOnly"
              size="small"
              type="primary"
              plain
              @click="router.push({ name: 'student-course', params: { courseId: selectedCourseId }, query: { tab: 'plan' } })"
            >
              基于统计生成学习计划 →
            </el-button>
          </div>

          <div v-if="chapterOverview.length" class="chapter-overview">
            <h3 class="overview-subhead">章节掌握概览</h3>
            <div class="chapter-bars">
              <div v-for="ch in chapterOverview" :key="ch.chapterTitle" class="chapter-bar-card">
                <div class="cb-top">
                  <strong class="cb-title">{{ ch.chapterTitle }}</strong>
                  <span class="cb-stat">
                    {{ ch.validAttempts }} 次作答 · {{ ch.accuracy === null ? '—' : `${Math.round(ch.accuracy * 100)}%` }}
                  </span>
                </div>
                <el-progress
                  :percentage="ch.accuracy === null ? 0 : Math.round(ch.accuracy * 100)"
                  :color="accuracyColor(ch.accuracy)"
                  :show-text="false"
                  :stroke-width="7"
                />
              </div>
            </div>
          </div>

          <el-empty v-if="!stats.knowledgePoints?.length" description="暂无答题数据，先去完成几道正式练习吧" />
          <el-table v-else :data="stats.knowledgePoints" border>
            <el-table-column prop="chapterTitle" label="所属章节" min-width="150" />
            <el-table-column prop="title" label="知识点" min-width="160" />
            <el-table-column prop="validAttempts" label="练习次数" width="96" />
            <el-table-column prop="wrongCount" label="错题次数" width="96" />
            <el-table-column label="正确率" width="180">
              <template #default="{ row }">
                <el-progress
                  v-if="row.accuracy !== null"
                  :percentage="Math.round(row.accuracy * 100)"
                  :color="accuracyColor(row.accuracy)"
                  :format="pct => `${pct}%`"
                />
                <span v-else>—</span>
              </template>
            </el-table-column>
            <el-table-column label="样本提示" width="110">
              <template #default="{ row }">
                <span :class="['cm-dot-badge', row.sampleStatus === 'LOW_SAMPLE' ? 'warning' : 'success']">
                  <i />{{ row.sampleStatus === 'LOW_SAMPLE' ? '样本较少' : '样本充足' }}
                </span>
              </template>
            </el-table-column>
            <el-table-column v-if="currentCourse && !currentCourse.readOnly" label="快捷辅导" width="120">
              <template #default="{ row }">
                <el-button link type="primary" size="small" @click="askAiForPoint(row)">AI 专项辅导</el-button>
              </template>
            </el-table-column>
          </el-table>
        </section>

        <!-- 逐次作答历史表 -->
        <section class="cm-card">
          <div class="cm-section-head">
            <div>
              <h2 class="cm-section-title">正式练习作答历史（{{ historyPage.total }}）</h2>
            </div>
          </div>

          <el-empty v-if="!historyPage.items?.length" description="暂无作答历史" />
          <template v-else>
            <el-table :data="historyPage.items" border row-key="attemptId">
              <el-table-column type="expand">
                <template #default="{ row }">
                  <div class="history-expand">
                    <template v-if="row.contentAccessible">
                      <p class="expand-stem"><strong>完整题干：</strong>{{ row.stem }}</p>
                      <div class="expand-meta">
                        <span>你的选择：<strong :class="row.isCorrect ? 'txt-ok' : 'txt-bad'">{{ row.selectedOptionKey }}</strong></span>
                        <span>正确答案：<strong class="txt-ok">{{ row.correctOptionKey || '—' }}</strong></span>
                      </div>
                      <p v-if="row.explanation" class="expand-exp"><strong>题目解析：</strong>{{ row.explanation }}</p>
                      <div v-if="!currentCourse?.readOnly" class="expand-actions">
                        <el-button size="small" type="primary" plain @click="retryHistoryQuestion(row)">再练一次</el-button>
                        <el-button size="small" text type="primary" @click="askAiForHistory(row)">让 AI 讲解错因</el-button>
                      </div>
                    </template>
                    <p v-else class="muted" style="margin: 0;">该题目已下架或暂不可访问，仅保留个人作答摘要与判题结果。</p>
                  </div>
                </template>
              </el-table-column>
              <el-table-column label="提交时间" width="170">
                <template #default="{ row }">{{ formatDateTime(row.submittedAt) }}</template>
              </el-table-column>
              <el-table-column label="知识点" min-width="180">
                <template #default="{ row }">{{ row.chapterTitle }} / {{ row.knowledgePointTitle }}</template>
              </el-table-column>
              <el-table-column label="题目内容" min-width="240">
                <template #default="{ row }">
                  <span v-if="row.contentAccessible">{{ row.stem }}</span>
                  <span v-else class="muted">题目 #{{ row.questionId }}（原内容当前受限，保留个人作答摘要）</span>
                </template>
              </el-table-column>
              <el-table-column prop="selectedOptionKey" label="我的选择" width="90" />
              <el-table-column label="判定结果" width="96">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.isCorrect ? 'success' : 'danger'">
                    {{ row.isCorrect ? '正确' : '错误' }}
                  </el-tag>
                </template>
              </el-table-column>
            </el-table>

            <div v-if="historyPage.total > historyPage.pageSize" class="pager">
              <el-pagination
                background
                layout="total, prev, pager, next"
                :total="historyPage.total"
                :page-size="historyPage.pageSize"
                :current-page="historyPage.page"
                @current-change="loadStatsAndHistory"
              />
            </div>
          </template>
        </section>
      </template>
    </div>
  </div>
</template>

<style scoped>
.course-controls {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.kpi-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 14px;
}

.kpi-card {
  background: var(--cm-surface);
  border: 1px solid var(--cm-border);
  border-top: 3px solid var(--cm-border-strong);
  border-radius: 12px;
  padding: 16px 18px;
  display: grid;
  gap: 4px;
  box-shadow: var(--cm-shadow-sm);
}

.kpi-card.highlight {
  border-top-color: var(--cm-primary);
}

.kpi-label {
  font-size: 12.5px;
  color: var(--cm-muted);
  font-weight: 500;
}

.kpi-val {
  font-size: 27px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
  letter-spacing: -0.02em;
  color: var(--cm-ink);
}

.kpi-card.highlight .kpi-val {
  color: var(--cm-primary);
}

.kpi-val.ok {
  color: var(--cm-success);
}

.kpi-val.bad {
  color: var(--cm-danger);
}

.kpi-sub {
  font-size: 11.8px;
  color: var(--cm-muted);
}

.muted {
  color: var(--cm-muted);
  font-size: 13px;
}

.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 14px;
}

.chapter-overview {
  margin-bottom: 16px;
}

.overview-subhead {
  margin: 0 0 10px;
  font-size: 13px;
  font-weight: 600;
  color: var(--cm-ink-2);
}

.chapter-bars {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
  gap: 10px;
}

.chapter-bar-card {
  background: var(--cm-canvas-bg);
  border: 1px solid var(--cm-border);
  border-radius: 10px;
  padding: 10px 12px;
  display: grid;
  gap: 7px;
}

.cb-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
}

.cb-title {
  font-size: 13px;
  color: var(--cm-ink);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.cb-stat {
  font-size: 11.8px;
  color: var(--cm-muted);
  white-space: nowrap;
}

.history-expand {
  padding: 10px 16px;
  display: grid;
  gap: 8px;
  background: var(--cm-surface-soft);
}

.expand-stem,
.expand-exp {
  margin: 0;
  line-height: 1.65;
  color: var(--cm-ink-2);
  white-space: pre-wrap;
}

.expand-meta {
  display: flex;
  gap: 18px;
  font-size: 13px;
}

.txt-ok { color: var(--cm-success); }
.txt-bad { color: var(--cm-danger); }

.expand-actions {
  display: flex;
  gap: 10px;
  align-items: center;
}

@media (max-width: 900px) {
  .kpi-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
