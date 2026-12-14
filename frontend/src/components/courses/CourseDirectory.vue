<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { CopyDocument, Plus, Reading, Search, Star, StarFilled } from '@element-plus/icons-vue'
import http from '../../api/http'
import { courseError, courseStates, getCourses, getLearningCourses } from '../../api/courses'
import { useAdminContextStore } from '../../stores/adminContext'
import { useAuthStore } from '../../stores/auth'
import { useStudentContextStore } from '../../stores/studentContext'
import CourseEditor from './CourseEditor.vue'
import UserAvatar from '../common/UserAvatar.vue'

const goalTextMap = {
  COURSE_STUDY: '课程同步研习',
  EXAM_408: '计算机考研 408',
  INTERVIEW: '技术面试求职',
  PROJECT: '工程与项目实践'
}

const props = defineProps({ admin: Boolean })
const router = useRouter()
const auth = useAuthStore()
const adminCtx = useAdminContextStore()
const studentCtx = useStudentContextStore()

const coverThemes = [
  '#18181b',
  '#2563eb',
  '#0f766e',
  '#52525b'
]

const resumeTarget = computed(() => {
  if (studentCtx.recentLearningCourses.length) return studentCtx.recentLearningCourses[0]
  if (studentCtx.recentCourse?.courseId) return studentCtx.recentCourse
  const first = result.value.items?.[0]
  return first ? { courseId: first.courseId, title: first.title } : null
})

const resumeStripItems = computed(() => {
  if (props.admin || applied.value.keyword) return []
  return studentCtx.recentLearningCourses.slice(0, 3)
})

const myCourseCount = computed(() => studentCtx.learningCourses.length)

/** 按课程序号返回克制的卡片顶部强调线色彩。 */
function coverStyle(idx) {
  return { borderTopColor: coverThemes[idx % coverThemes.length] }
}

const base = props.admin ? '/admin/courses' : '/courses'
const activeTab = ref('all')
const filters = reactive({ keyword: '', status: '' })
const applied = ref({})
const result = ref({ items: [], page: 1, pageSize: 20, total: 0 })
const loading = ref(false)
const errorMessage = ref('')
const adding = ref(false)
let requestNumber = 0

/** 按当前视角（全部课程/我的课程）、筛选和页码载入课程列表，忽略被新请求替代的旧结果。 */
async function load(page = 1) {
  const request = ++requestNumber
  loading.value = true
  errorMessage.value = ''
  try {
    const response =
      !props.admin && activeTab.value === 'mine'
        ? await getLearningCourses({ keyword: applied.value.keyword, page })
        : await getCourses(base, { ...applied.value, page })
    if (request === requestNumber) result.value = response
  } catch (error) {
    if (request === requestNumber) errorMessage.value = courseError(error)
  } finally {
    if (request === requestNumber) loading.value = false
  }
}

/** 切换「全部课程 / 我的课程」页签并按当前关键词重新加载第一页。 */
function switchTab(tab) {
  if (activeTab.value === tab) return
  activeTab.value = tab
  void load(1)
}

/** 切换指定课程的收藏状态；若当前停留在「我的课程」页签则同步刷新当前页。 */
async function handleToggleBookmark(course) {
  try {
    const nextBookmarked = await studentCtx.toggleBookmark(course)
    ElMessage.success(nextBookmarked ? `已将《${course.title}》加入我的课程` : `已将《${course.title}》移出收藏`)
    if (!props.admin && activeTab.value === 'mine') {
      await load(result.value.page || 1)
    }
  } catch (error) {
    ElMessage.error(courseError(error))
  }
}

/** 应用当前筛选条件，并从第一页重新查询。 */
function search() {
  applied.value = { keyword: filters.keyword.trim() || undefined, status: filters.status || undefined }
  void load()
}

/** 创建草稿课程，刷新全局课程缓存并进入管理详情页。 */
async function create(body) {
  const { data } = await http.post(base, body)
  await adminCtx.ensureCourses(true)
  adminCtx.setSelectedCourseId(data.data.courseId)
  await router.push({ name: 'admin-course', params: { courseId: data.data.courseId } })
}

/** 为当前角色构造指定课程的目标路由（支持学生端指定初始标签）。 */
function courseRoute(id, tab = '') {
  if (props.admin) return { name: 'admin-course', params: { courseId: id } }
  return { name: 'student-course', params: { courseId: id }, ...(tab ? { query: { tab } } : {}) }
}

/** 管理员从课程列表直接切换某门课程上下文并跳转。 */
function openAdminCourse(id) {
  adminCtx.setSelectedCourseId(id)
  void router.push({ name: 'admin-course', params: { courseId: id } })
}

/** 将后端 ISO 时间格式化为中文短时间，缺失或非法日期时安全降级。 */
function formatTime(value) {
  if (!value) return '—'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return '—'
  return date.toLocaleString('zh-CN', { dateStyle: 'short', timeStyle: 'short' })
}

/** 截取管理端课程标识短码以便列表阅读。 */
function shortCode(code) {
  if (!code) return '—'
  return code.length > 16 ? `${code.slice(0, 14)}…` : code
}

/** 复制完整课程标识并反馈提示。 */
async function copyCode(code) {
  if (!code) return
  try {
    await navigator.clipboard?.writeText(code)
    ElMessage.success('已复制完整课程标识')
  } catch {
    ElMessage.info(code)
  }
}

onMounted(() => {
  void load()
  if (!props.admin) {
    void studentCtx.loadLearningCourses()
  }
})
</script>

<template>
  <div class="dir-page">
    <header class="cm-topbar">
      <div class="cm-topbar-left">
        <div>
          <h1 class="cm-topbar-title">{{ admin ? '课程与大纲管理' : '课程广场' }}</h1>
        </div>
      </div>

      <div class="top-actions">
        <form class="search-form" @submit.prevent="search">
          <el-input
            v-model="filters.keyword"
            size="default"
            clearable
            :placeholder="admin ? '搜索课程名称、简介或标识' : '搜索课程名称、简介或标识'"
            maxlength="128"
            style="width: 240px;"
            @clear="search"
          >
            <template #prefix><el-icon><Search /></el-icon></template>
          </el-input>
          <el-select v-if="admin" v-model="filters.status" placeholder="全部状态" clearable style="width: 128px;" @change="search">
            <el-option v-for="(state, key) in courseStates" :key="key" :value="key" :label="state.label" />
          </el-select>
          <el-button native-type="submit">查询</el-button>
        </form>
        <el-button v-if="admin" type="primary" :icon="Plus" @click="adding = true">新建课程</el-button>
      </div>
    </header>

    <div class="cm-page-body">
      <el-alert v-if="errorMessage" type="error" :title="errorMessage" :closable="false" show-icon>
        <template #default>
          <el-button link type="primary" @click="load(result.page)">重试</el-button>
        </template>
      </el-alert>

      <section v-else v-loading="loading" aria-label="课程列表">
        <!-- 管理员高密度表格视图 -->
        <div v-if="admin" class="cm-card">
          <el-table v-if="result.items.length" :data="result.items" row-key="courseId" border>
            <el-table-column label="课程名称" min-width="210">
              <template #default="{ row }">
                <button type="button" class="link-btn" @click="openAdminCourse(row.courseId)">{{ row.title }}</button>
              </template>
            </el-table-column>
            <el-table-column label="课程标识" min-width="175">
              <template #default="{ row }">
                <div class="code-cell">
                  <code class="short-code" :title="row.courseCode">{{ shortCode(row.courseCode) }}</code>
                  <el-button link size="small" :icon="CopyDocument" title="复制完整标识" @click="copyCode(row.courseCode)" />
                </div>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="108">
              <template #default="{ row }">
                <span :class="['cm-dot-badge', row.status === 'PUBLISHED' ? 'success' : (row.status === 'UNPUBLISHED' ? 'warning' : 'muted')]">
                  <i />{{ courseStates[row.status]?.label }}
                </span>
              </template>
            </el-table-column>
            <el-table-column label="章节数" prop="chapterCount" width="88" />
            <el-table-column label="更新时间" width="160">
              <template #default="{ row }">{{ formatTime(row.updatedAt) }}</template>
            </el-table-column>
            <el-table-column label="快捷进入" width="250">
              <template #default="{ row }">
                <el-button link type="primary" @click="openAdminCourse(row.courseId)">大纲详情</el-button>
                <el-button link type="primary" @click="() => { adminCtx.setSelectedCourseId(row.courseId); router.push({ name: 'admin-documents', query: { courseId: row.courseId } }) }">资料</el-button>
                <el-button link type="primary" @click="() => { adminCtx.setSelectedCourseId(row.courseId); router.push({ name: 'admin-knowledge-base', query: { courseId: row.courseId } }) }">知识库</el-button>
                <el-button link type="primary" @click="() => { adminCtx.setSelectedCourseId(row.courseId); router.push({ name: 'admin-questions', query: { courseId: row.courseId } }) }">题库</el-button>
              </template>
            </el-table-column>
          </el-table>
          <el-empty v-else-if="!loading" :description="applied.keyword || applied.status ? '没有符合条件的课程' : '暂无课程，请点击右上角新建'" />
        </div>

        <!-- 学生端极简编辑风欢迎概览 + 纯净课程卡片网格 -->
        <template v-else>
          <div class="student-hero">
            <div class="hero-user">
              <UserAvatar
                :avatar-url="auth.user?.avatarUrl"
                :avatar-preset="auth.user?.avatarPreset"
                :display-name="auth.user?.displayName || '同学'"
                :size="50"
                :rounded="12"
              />
              <div class="hero-copy">
                <h2>你好，{{ auth.user?.displayName || '同学' }}</h2>
                <p>
                  {{ auth.user?.bio || `当前学习目标：${goalTextMap[auth.user?.learningGoal] || '课程同步研习'}（每日目标 ${auth.user?.dailyTargetMinutes || 45} 分钟）` }}
                </p>
              </div>
            </div>
            <div class="hero-actions">
              <el-button
                v-if="resumeTarget"
                type="primary"
                :icon="Reading"
                @click="router.push(courseRoute(resumeTarget.courseId, 'docs'))"
              >
                继续研习《{{ resumeTarget.title }}》
              </el-button>
              <div class="hero-links">
                <button type="button" class="hero-link" @click="router.push({ name: 'student-wrong-questions' })">错题本</button>
                <span class="hero-sep">·</span>
                <button type="button" class="hero-link" @click="router.push({ name: 'student-statistics' })">学习统计</button>
                <span class="hero-sep">·</span>
                <button type="button" class="hero-link" @click="router.push({ name: 'student-plans' })">学习计划</button>
                <span class="hero-sep">·</span>
                <button type="button" class="hero-link" @click="router.push({ name: 'student-profile' })">个人设置</button>
              </div>
            </div>
          </div>

          <!-- 顶部最近/继续学习快捷横排（仅在非搜索态且存在最近在学/收藏课程时显示） -->
          <section v-if="resumeStripItems.length" class="resume-strip" aria-label="继续学习">
            <div class="resume-strip-head">
              <strong>继续学习</strong>
              <span>根据最近收藏、练习、AI 提问与学习计划自动同步</span>
            </div>
            <div class="resume-strip-grid">
              <article
                v-for="item in resumeStripItems"
                :key="item.courseId"
                class="resume-item"
                @click="router.push(courseRoute(item.courseId, 'docs'))"
              >
                <div class="resume-item-info">
                  <h4>{{ item.title }}</h4>
                  <p>
                    <template v-if="item.attemptCount > 0">已练 {{ item.attemptCount }} 题 · 错题 {{ item.wrongCount || 0 }} 道</template>
                    <template v-else-if="item.bookmarked">已加入我的课程 · 点击进入研习</template>
                    <template v-else>最近访问 · 点击继续学习</template>
                    <template v-if="item.lastActivityAt"> · {{ formatTime(item.lastActivityAt) }}</template>
                  </p>
                </div>
                <el-button type="primary" plain size="small" @click.stop="router.push(courseRoute(item.courseId, 'docs'))">
                  继续学习 →
                </el-button>
              </article>
            </div>
          </section>

          <!-- 页内双视角切换：全部课程 vs 我的课程 -->
          <div class="dir-tabs" role="tablist" aria-label="课程视图切换">
            <button
              type="button"
              role="tab"
              :aria-selected="activeTab === 'all'"
              :class="['dir-tab', { active: activeTab === 'all' }]"
              @click="switchTab('all')"
            >
              全部课程
              <span v-if="activeTab === 'all' && !applied.keyword" class="tab-count">{{ result.total }}</span>
            </button>
            <button
              type="button"
              role="tab"
              :aria-selected="activeTab === 'mine'"
              :class="['dir-tab', { active: activeTab === 'mine' }]"
              @click="switchTab('mine')"
            >
              我的课程
              <span v-if="myCourseCount > 0" class="tab-count">{{ myCourseCount }}</span>
            </button>
          </div>

          <div v-if="result.items.length" class="catalog-grid">
            <article
              v-for="(course, idx) in result.items"
              :key="course.courseId"
              class="course-card"
              :style="coverStyle(idx)"
            >
              <div class="card-meta-top">
                <div class="card-meta-left">
                  <span class="course-index">{{ String((result.page - 1) * result.pageSize + idx + 1).padStart(2, '0') }}</span>
                  <span class="chapter-meta">
                    共 {{ course.chapterCount ?? 0 }} 卷章节
                    <template v-if="course.lastActivityAt"> · 最近 {{ formatTime(course.lastActivityAt) }}</template>
                    <template v-else-if="course.updatedAt"> · {{ formatTime(course.updatedAt) }}</template>
                  </span>
                </div>
                <div class="card-meta-right">
                  <el-tag v-if="course.readOnly" size="small" type="warning">已下架 · 只读</el-tag>
                  <button
                    v-if="!course.readOnly || course.bookmarked || studentCtx.isBookmarked(course.courseId)"
                    type="button"
                    :disabled="studentCtx.isBookmarkPending(course.courseId)"
                    :class="['bookmark-btn', { active: course.bookmarked || studentCtx.isBookmarked(course.courseId) }]"
                    :title="(course.bookmarked || studentCtx.isBookmarked(course.courseId)) ? '移出我的课程' : '加入我的课程'"
                    @click.stop="handleToggleBookmark(course)"
                  >
                    <el-icon><component :is="(course.bookmarked || studentCtx.isBookmarked(course.courseId)) ? StarFilled : Star" /></el-icon>
                    <span>{{ (course.bookmarked || studentCtx.isBookmarked(course.courseId)) ? '已收藏' : '收藏' }}</span>
                  </button>
                </div>
              </div>
              <h3 class="course-title" @click="router.push(course.readOnly ? { name: 'student-history' } : courseRoute(course.courseId, 'docs'))">
                {{ course.title }}
              </h3>
              <p class="course-desc">{{ course.description || '涵盖核心章节讲义、RAG 智能答疑、专题练习与个性化学习计划。' }}</p>
              <p v-if="activeTab === 'mine' && (course.attemptCount > 0 || course.wrongCount > 0)" class="mine-stats">
                已练习 {{ course.attemptCount }} 次 · 错题 {{ course.wrongCount }} 道
              </p>
              <div v-if="!course.readOnly" class="card-actions">
                <el-button type="primary" style="flex: 1;" @click="router.push(courseRoute(course.courseId, 'docs'))">
                  进入学习
                </el-button>
                <el-button @click="router.push(courseRoute(course.courseId, 'practice'))">练习</el-button>
                <el-button @click="router.push(courseRoute(course.courseId, 'plan'))">计划</el-button>
              </div>
              <div v-else class="card-actions">
                <el-button style="flex: 1;" @click="router.push({ name: 'student-wrong-questions' })">查错题本</el-button>
                <el-button @click="router.push({ name: 'student-history' })">查历史对话</el-button>
              </div>
            </article>
          </div>
          <div v-else-if="!loading" class="cm-card">
            <el-empty
              :description="
                activeTab === 'mine'
                  ? (applied.keyword ? '「我的课程」下没有匹配该关键词的课程' : '暂无收藏或学习记录，可前往「全部课程」点击星标收藏或直接进入一门课程开始学习')
                  : (applied.keyword ? '没有符合搜索条件的已发布课程' : '当前暂无已发布课程，你仍可从左侧进入错题本或历史对话回看个人记录')
              "
            >
              <el-button v-if="activeTab === 'mine' && !applied.keyword" type="primary" @click="switchTab('all')">
                浏览全部课程
              </el-button>
            </el-empty>
          </div>
        </template>
      </section>

      <div v-if="result.total > result.pageSize && !errorMessage" class="pager">
        <el-pagination
          background
          :layout="result.total > result.pageSize * 5 ? 'total, prev, pager, next, jumper' : 'total, prev, pager, next'"
          :current-page="result.page"
          :page-size="result.pageSize"
          :total="result.total"
          @current-change="load"
        />
      </div>
    </div>

    <CourseEditor v-if="adding" title="新建课程" kind="course" :save="create" @close="adding = false" />
  </div>
</template>

<style scoped>
.dir-page {
  width: 100%;
}

.dir-page .cm-page-body {
  max-width: none;
  margin: 0;
}

.top-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.search-form {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.link-btn {
  border: 0;
  background: transparent;
  padding: 0;
  color: var(--cm-primary);
  font-weight: 700;
  cursor: pointer;
  text-align: left;
}

.link-btn:hover {
  text-decoration: underline;
}

.student-hero {
  background: var(--cm-surface);
  border: 1px solid var(--cm-border);
  border-radius: 10px;
  padding: 18px 22px;
  margin-bottom: 18px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 18px;
  flex-wrap: wrap;
  max-width: 100%;
  overflow: hidden;
}

.hero-copy {
  min-width: 0;
  flex: 1;
}

.hero-copy h2 {
  margin: 0;
  font-size: 18.5px;
  font-weight: 700;
  letter-spacing: -0.02em;
  color: var(--cm-ink);
  overflow-wrap: anywhere;
  word-break: break-word;
}

.hero-copy p {
  margin: 4px 0 0;
  font-size: 13px;
  color: var(--cm-muted);
  overflow-wrap: anywhere;
  word-break: break-word;
}

.hero-actions {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 8px;
}

.hero-links {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.hero-user {
  display: flex;
  align-items: center;
  gap: 14px;
  min-width: 0;
  flex: 1 1 260px;
  max-width: 100%;
}

.hero-sep {
  color: var(--cm-border-strong);
}

.hero-link {
  border: 0;
  background: transparent;
  color: var(--cm-muted);
  padding: 2px 4px;
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
}

.hero-link:hover {
  color: var(--cm-ink);
  text-decoration: underline;
  text-underline-offset: 4px;
}

.resume-strip {
  margin-bottom: 18px;
  display: grid;
  gap: 10px;
}

.resume-strip-head {
  display: flex;
  align-items: baseline;
  gap: 10px;
  flex-wrap: wrap;
}

.resume-strip-head strong {
  font-size: 14.5px;
  color: var(--cm-ink);
}

.resume-strip-head span {
  font-size: 12px;
  color: var(--cm-muted);
}

.resume-strip-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(100%, 310px), 1fr));
  gap: 12px;
}

.resume-item {
  background: var(--cm-surface);
  border: 1px solid var(--cm-border);
  border-radius: 10px;
  padding: 12px 14px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  cursor: pointer;
  transition: border-color 0.16s ease, background-color 0.16s ease;
}

.resume-item:hover {
  border-color: var(--cm-primary-border);
  background: #f8fbff;
}

.resume-item-info {
  min-width: 0;
  flex: 1;
}

.resume-item-info h4 {
  margin: 0;
  font-size: 14.5px;
  font-weight: 700;
  color: var(--cm-ink);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.resume-item-info p {
  margin: 3px 0 0;
  font-size: 12px;
  color: var(--cm-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.dir-tabs {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px;
  margin-bottom: 16px;
  background: var(--cm-surface-soft);
  border: 1px solid var(--cm-border);
  border-radius: 10px;
}

.dir-tab {
  border: 0;
  background: transparent;
  color: var(--cm-ink-2);
  font-size: 13.5px;
  font-weight: 600;
  padding: 6px 14px;
  border-radius: 7px;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  transition: background-color 0.15s ease, color 0.15s ease;
}

.dir-tab.active {
  background: #ffffff;
  color: var(--cm-ink);
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.08);
}

.tab-count {
  font-size: 11px;
  font-weight: 700;
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--cm-primary-soft);
  color: var(--cm-primary);
}

.catalog-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(100%, 310px), 1fr));
  gap: 16px;
  justify-content: start;
  align-items: stretch;
}

.code-cell {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.short-code {
  font-size: 12px;
  color: var(--cm-ink-2);
  background: var(--cm-surface-soft);
  padding: 2px 7px;
  border-radius: 5px;
}

.course-card {
  background: var(--cm-surface);
  border: 1px solid var(--cm-border);
  border-top: 2px solid var(--cm-ink);
  border-radius: 10px;
  padding: 18px 20px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  box-shadow: var(--cm-shadow-sm);
  transition: border-color 0.16s ease, box-shadow 0.16s ease;
}

.course-card:hover {
  border-color: var(--cm-border-strong);
  box-shadow: var(--cm-shadow);
}

.card-meta-top {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}

.card-meta-left {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  min-width: 0;
}

.card-meta-right {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.bookmark-btn {
  border: 1px solid var(--cm-border);
  background: var(--cm-surface);
  color: var(--cm-muted);
  border-radius: 6px;
  padding: 2px 8px;
  font-size: 11.5px;
  font-weight: 600;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  cursor: pointer;
  transition: all 0.15s ease;
}

.bookmark-btn:hover {
  border-color: #f59e0b;
  color: #b45309;
  background: #fffbeb;
}

.bookmark-btn.active {
  border-color: #fcd34d;
  background: #fef3c7;
  color: #b45309;
}

.bookmark-btn:disabled {
  opacity: 0.6;
  cursor: wait;
}

.mine-stats {
  margin: 0;
  font-size: 12px;
  color: var(--cm-primary);
  font-weight: 500;
}

.course-index {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
  font-weight: 700;
  color: var(--cm-muted);
}

.chapter-meta {
  font-size: 12px;
  color: var(--cm-muted);
}

.course-title {
  margin: 0;
  font-size: 18px;
  font-weight: 700;
  color: var(--cm-ink);
  letter-spacing: -0.015em;
  cursor: pointer;
}

.course-title:hover {
  color: var(--cm-accent);
}

.course-desc {
  margin: 0;
  font-size: 13.2px;
  color: var(--cm-muted);
  flex: 1;
  line-height: 1.62;
  white-space: pre-wrap;
}

.card-actions {
  display: flex;
  gap: 8px;
  padding-top: 4px;
}

.pager {
  display: flex;
  justify-content: flex-end;
}

@media (max-width: 780px) {
  .hero-actions {
    align-items: flex-start;
    width: 100%;
  }
}
</style>
