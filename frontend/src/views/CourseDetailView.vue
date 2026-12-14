<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ArrowDown, ArrowUp, ChatDotRound, Close, FullScreen, MagicStick, ScaleToOriginal } from '@element-plus/icons-vue'
import http from '../api/http'
import { courseError, courseStates } from '../api/courses'
import { useAdminContextStore } from '../stores/adminContext'
import { useStudentContextStore } from '../stores/studentContext'
import ChapterOutline from '../components/courses/ChapterOutline.vue'
import CourseDocuments from '../components/documents/CourseDocuments.vue'
import CourseEditor from '../components/courses/CourseEditor.vue'
import CoursePracticePanel from '../components/questions/CoursePracticePanel.vue'
import CourseWrongQuestionsPanel from '../components/questions/CourseWrongQuestionsPanel.vue'
import CourseChatPanel from '../components/chat/CourseChatPanel.vue'
import LearningPlanPanel from '../components/plan/LearningPlanPanel.vue'

const route = useRoute()
const router = useRouter()
const adminCtx = useAdminContextStore()
const studentCtx = useStudentContextStore()

const admin = computed(() => route.name === 'admin-course')
const courseId = computed(() => String(route.params.courseId || ''))
const url = computed(() => `${admin.value ? '/admin' : ''}/courses/${courseId.value}`)

const validTabs = ['docs', 'practice', 'wrong', 'plan']
const studentTab = ref('docs')
const initialQuestionId = computed(() => (route.query.questionId ? String(route.query.questionId) : ''))

const course = ref(null)
const errorMessage = ref('')
const loading = ref(false)
const editor = ref(null)
const confirmation = ref(null)
const reason = ref('')
const busy = ref(false)

// 学生端章节与知识点联动筛选
const selectedChapterId = ref('')
const selectedPointId = ref('')
const kpToggleOverride = ref(null)
const isReadingDoc = ref(false)
const outlineExpandedInReader = ref(false)
const copilotRef = ref(null)
const docsRef = ref(null)
const isCompactViewport = ref(typeof window !== 'undefined' ? window.innerWidth <= 1024 : false)
const mobileDrawerOpen = ref(false)

let requestNumber = 0
let mediaQueryList = null

/** 监听视口尺寸切换桌面分屏与移动端底部 AI 抽屉模式。 */
function syncViewport() {
  if (mediaQueryList) isCompactViewport.value = mediaQueryList.matches
}

onMounted(() => {
  if (typeof window !== 'undefined' && window.matchMedia) {
    mediaQueryList = window.matchMedia('(max-width: 1024px)')
    isCompactViewport.value = mediaQueryList.matches
    mediaQueryList.addEventListener?.('change', syncViewport)
  }
})

onUnmounted(() => {
  mediaQueryList?.removeEventListener?.('change', syncViewport)
})

const showKpRow = computed(() => {
  if (!activeChapter.value?.knowledgePoints?.length) return false
  if (kpToggleOverride.value !== null) return kpToggleOverride.value
  return studentTab.value === 'docs'
})

/** 根据当前视口切换桌面分屏或移动端底部 AI 伴学抽屉。 */
function toggleCopilotPanel() {
  if (isCompactViewport.value) {
    mobileDrawerOpen.value = !mobileDrawerOpen.value
  } else {
    studentCtx.toggleCopilot()
  }
}

const activeChapter = computed(() => {
  if (!course.value?.chapters?.length) return null
  if (!selectedChapterId.value) return course.value.chapters[0]
  return course.value.chapters.find(c => String(c.chapterId) === String(selectedChapterId.value)) || course.value.chapters[0]
})

/** 根据路由 query.tab 同步学生端工作区页签，非全屏问答页签自动复位 copilotFullscreen 防止遮挡左区。 */
function syncTabFromRoute() {
  const raw = String(route.query.tab || '')
  if (raw === 'chat') {
    studentCtx.copilotOpen = true
    studentCtx.copilotFullscreen = true
    return
  }
  studentCtx.copilotFullscreen = false
  if (raw === 'outline') {
    studentTab.value = 'docs'
    return
  }
  if (validTabs.includes(raw)) {
    studentTab.value = raw
  }
}

/** 切换学生课程工作台页签时双向同步 URL 查询参数，支持刷新保活与前进后退。 */
function handleTabChange(next) {
  kpToggleOverride.value = null
  if (next !== 'docs') isReadingDoc.value = false
  const nextQuery = { ...route.query, tab: next }
  if (next !== 'practice') delete nextQuery.questionId
  void router.replace({ name: 'student-course', params: { courseId: courseId.value }, query: nextQuery })
}

/** 同步页内阅读器开关状态，打开原件阅读时自动让出上方章节筛选空间。 */
function handleReadingChange(reading) {
  isReadingDoc.value = reading
  if (!reading) outlineExpandedInReader.value = false
}

/** 读取当前课程详情，忽略切课前发出的旧请求响应。 */
async function load() {
  const request = ++requestNumber
  loading.value = true
  errorMessage.value = ''
  try {
    const { data } = await http.get(url.value)
    if (request !== requestNumber) return
    course.value = data.data
    if (!admin.value && course.value) {
      studentCtx.setRecentCourse({ courseId: course.value.courseId, title: course.value.title })
      await nextTick()
      const queued = studentCtx.consumeAiPrompt(courseId.value)
      if (queued) {
        if (isCompactViewport.value) {
          mobileDrawerOpen.value = true
          await nextTick()
        }
        copilotRef.value?.applyExternalPrompt(queued.text, queued.chapterId, queued.autoSend)
      }
    } else if (admin.value && course.value) {
      adminCtx.setSelectedCourseId(course.value.courseId)
    }
  } catch (error) {
    if (request === requestNumber) errorMessage.value = courseError(error)
  } finally {
    if (request === requestNumber) loading.value = false
  }
}

watch(url, () => {
  course.value = null
  editor.value = null
  confirmation.value = null
  selectedChapterId.value = ''
  selectedPointId.value = ''
  syncTabFromRoute()
  void load()
}, { immediate: true })

watch(() => route.query.tab, syncTabFromRoute)

/** 按节点类型和新增/编辑动作打开课程目录编辑器。 */
function edit(kind, existing, chapter) {
  let path = url.value
  const label = { course: '课程', chapter: '章节', point: '知识点' }[kind]
  if (kind === 'chapter') path += '/chapters' + (existing ? '/' + existing.chapterId : '')
  if (kind === 'point') {
    path += `/chapters/${chapter.chapterId}/knowledge-points`
    if (existing) path += '/' + existing.knowledgePointId
  }
  editor.value = {
    title: (existing ? '编辑' : '新增') + label,
    kind,
    entry: existing,
    /** 保存课程/章节/知识点编辑并刷新详情与全局课程缓存。 */
    async save(body) {
      await http[existing ? 'patch' : 'post'](path, body)
      ElMessage.success('已保存')
      await adminCtx.ensureCourses(true)
      await load()
    }
  }
}

/** 准备课程发布或下架确认弹窗（携带修订号）。 */
function confirmStatus() {
  const publish = course.value.status !== 'PUBLISHED'
  confirmation.value = { publish, path: url.value, revision: course.value.revision, error: '' }
  reason.value = ''
}

/** 提交课程发布或下架状态变更，重复提交时复用幂等键。 */
async function changeStatus() {
  if (busy.value) return
  const action = confirmation.value
  const body = { expectedRevision: action.revision }
  if (!action.publish && reason.value.trim()) body.reason = reason.value.trim()
  const signature = JSON.stringify(body)
  if (action.signature !== signature) {
    action.key = crypto.randomUUID()
    action.signature = signature
  }
  busy.value = true
  action.error = ''
  try {
    await http.post(action.path + (action.publish ? '/publish' : '/unpublish'), body, {
      headers: { 'Idempotency-Key': action.key }
    })
    confirmation.value = null
    ElMessage.success(action.publish ? '课程已发布' : '课程已下架')
    await adminCtx.ensureCourses(true)
    await load()
  } catch (error) {
    action.error = courseError(error)
  } finally {
    busy.value = false
  }
}

/** 选中章节过滤右侧内容，再次点击同一章节取消筛选。 */
function selectChapter(chId) {
  selectedChapterId.value = String(selectedChapterId.value) === String(chId) ? '' : String(chId)
  selectedPointId.value = ''
}

/** 将资料/知识点/练习/错题的追问无缝发送到右侧 AI 伴学分屏。 */
async function handleAskAi(payload) {
  if (isCompactViewport.value) {
    mobileDrawerOpen.value = true
  } else {
    studentCtx.copilotOpen = true
  }
  await nextTick()
  if (copilotRef.value) {
    const nextChapterId = payload.pageFocus ? '' : (payload.chapterId || selectedChapterId.value)
    copilotRef.value.applyExternalPrompt(payload.text, nextChapterId, Boolean(payload.autoSend), payload.pageFocus || null)
  }
}

/** 清除课程学习空间当前的章节、知识点与错题定位筛选。 */
function clearStudyFilters() {
  selectedChapterId.value = ''
  selectedPointId.value = ''
  clearQuestionFocus()
}

/** 从本课错题一键跳转正式练习并精准定位原题。 */
function handlePracticeFromWrong(questionId) {
  studentTab.value = 'practice'
  void router.replace({ name: 'student-course', params: { courseId: courseId.value }, query: { tab: 'practice', questionId } })
}

/** 退出定向错题重练后清除路由上的 questionId 参数。 */
function clearQuestionFocus() {
  if (!route.query.questionId) return
  void router.replace({ name: 'student-course', params: { courseId: courseId.value }, query: { tab: 'practice' } })
}

/** 响应右侧 AI 回答里的资料引用，切换至左侧课程资料并在网页阅读器内直接跳转对应页码。 */
async function handleOpenCitation(payload) {
  const cite = payload?.citation
  if (!cite) return
  if (studentCtx.copilotFullscreen) {
    studentCtx.copilotFullscreen = false
  }
  if (isCompactViewport.value) {
    mobileDrawerOpen.value = false
  }
  if (studentTab.value !== 'docs') {
    studentTab.value = 'docs'
    await router.replace({ name: 'student-course', params: { courseId: courseId.value }, query: { tab: 'docs' } })
  }
  await nextTick()
  docsRef.value?.openDocument({
    documentId: cite.documentId,
    versionId: cite.documentVersionId,
    title: cite.documentTitle || '引用课程资料',
    sourceFormat: cite.sourceFormat || 'PDF',
    previewType: cite.previewType || 'PDF',
    previewUrl: payload.previewUrl,
    fallbackUrl: payload.fallbackUrl,
    page: cite.pdfPageFrom || 1,
    sectionTitle: cite.sectionTitle || '',
    quoteText: cite.quoteText || '',
    citationBadge: payload.citationBadge || ''
  })
}
</script>

<template>
  <!-- ==================== 管理员端：课程详情与大纲管理 ==================== -->
  <div v-if="admin" class="admin-course-detail">
    <header class="cm-topbar">
      <div class="cm-topbar-left">
        <el-button @click="router.push({ name: 'admin' })">← 课程列表</el-button>
        <div v-if="course">
          <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap;">
            <h1 class="cm-topbar-title">{{ course.title }}</h1>
            <el-tag size="small" :type="courseStates[course.status]?.tone">{{ courseStates[course.status]?.label }}</el-tag>
          </div>
          <p class="cm-topbar-sub">{{ course.courseCode }} · 修订号 #{{ course.revision }}</p>
        </div>
      </div>
      <div v-if="course" class="top-btns">
        <el-button @click="edit('course', course)">编辑信息</el-button>
        <el-button @click="router.push({ name: 'admin-documents', query: { courseId: course.courseId } })">本课资料</el-button>
        <el-button @click="router.push({ name: 'admin-knowledge-base', query: { courseId: course.courseId } })">知识库</el-button>
        <el-button @click="router.push({ name: 'admin-questions', query: { courseId: course.courseId } })">本课题库</el-button>
        <el-button type="primary" plain @click="confirmStatus" v-if="course.status !== 'PUBLISHED'">发布课程</el-button>
        <el-button type="danger" plain @click="confirmStatus" v-else>下架课程</el-button>
      </div>
    </header>

    <div class="cm-page-body" v-loading="loading">
      <el-alert v-if="errorMessage" type="error" :title="errorMessage" :closable="false" show-icon>
        <template #default><el-button link type="primary" @click="load">重试</el-button></template>
      </el-alert>

      <template v-else-if="course">
        <div class="readiness-grid">
          <div class="ready-card primary">
            <span>已就绪资料</span>
            <strong>{{ course.readiness?.documents ?? 0 }} 份</strong>
            <small>可进入学生预览与知识库检索</small>
          </div>
          <div class="ready-card">
            <span>有效知识切片</span>
            <strong>{{ course.readiness?.chunks ?? 0 }} 条</strong>
            <small>Chroma + BM25 有效范围</small>
          </div>
          <div class="ready-card">
            <span>已发布正式题目</span>
            <strong>{{ course.readiness?.questions ?? 0 }} 道</strong>
            <small>学生正式练习与错题统计依据</small>
          </div>
        </div>

        <div v-if="course.description" class="cm-card">
          <h3 class="cm-section-title" style="margin-bottom: 6px;">课程简介</h3>
          <p class="course-desc-txt">{{ course.description }}</p>
        </div>

        <div class="cm-card">
          <div class="cm-section-head">
            <div>
              <h3 class="cm-section-title">章节与知识点三级目录</h3>
              <p class="cm-section-desc">发布课程前须至少配置一个启用章节及其归属的启用知识点。</p>
            </div>
            <el-button type="primary" @click="edit('chapter')">+ 新增章节</el-button>
          </div>
          <ChapterOutline
            :chapters="course.chapters"
            :admin="true"
            @edit-chapter="edit('chapter', $event)"
            @add-point="edit('point', null, $event)"
            @edit-point="(chapter, point) => edit('point', point, chapter)"
          />
        </div>
      </template>
    </div>

    <CourseEditor v-if="editor" v-bind="editor" @close="editor = null" />

    <el-dialog
      v-if="confirmation"
      :model-value="true"
      :title="confirmation.publish ? '发布课程' : '下架课程'"
      width="min(92vw, 460px)"
      :close-on-click-modal="false"
      :close-on-press-escape="!busy"
      :show-close="!busy"
      @close="confirmation = null"
    >
      <p v-if="confirmation.publish">发布后学生可浏览课程目录。至少需要一个启用的章节及该章节下的启用知识点。</p>
      <template v-else>
        <p>下架后将关闭学生侧的课程与资料入口并禁止续聊，个人历史对话、错题摘要、统计与计划记录保留只读。</p>
        <label for="unpublish-reason" style="display: block; margin-bottom: 6px; font-weight: 600;">下架原因（可选）</label>
        <el-input id="unpublish-reason" v-model="reason" type="textarea" maxlength="500" :disabled="busy" />
      </template>
      <el-alert v-if="confirmation.error" type="error" :title="confirmation.error" :closable="false" style="margin-top: 10px;" />
      <template #footer>
        <el-button :disabled="busy" @click="confirmation = null">取消</el-button>
        <el-button type="primary" :loading="busy" @click="changeStatus">确认{{ confirmation.publish ? '发布' : '下架' }}</el-button>
      </template>
    </el-dialog>
  </div>

  <!-- ==================== 学生端：课程空间 + 右侧 AI 伴学分屏 ==================== -->
  <div v-else class="student-course-shell">
    <header class="cm-topbar">
      <div class="cm-topbar-left">
        <el-button size="small" @click="router.push({ name: 'student' })">← 课程广场</el-button>
        <h1 class="cm-topbar-title">{{ course?.title || '课程空间' }}</h1>

        <el-segmented
          v-if="course && !studentCtx.copilotFullscreen"
          v-model="studentTab"
          size="small"
          style="margin-left: 4px;"
          :options="[
            { label: '课程资料', value: 'docs' },
            { label: '正式练习', value: 'practice' },
            { label: '本课错题', value: 'wrong' },
            { label: '学习计划', value: 'plan' }
          ]"
          @change="handleTabChange"
        />
      </div>

      <div v-if="course && !studentCtx.copilotFullscreen" class="top-btns">
        <button
          type="button"
          :class="['copilot-toggle', { on: isCompactViewport ? mobileDrawerOpen : studentCtx.copilotOpen }]"
          @click="toggleCopilotPanel"
        >
          <el-icon><MagicStick /></el-icon>
          <span>{{ isCompactViewport ? (mobileDrawerOpen ? '收起 AI 伴学' : '打开 AI 伴学') : `AI 伴学分屏：${studentCtx.copilotOpen ? '已开启' : '已收起'}` }}</span>
        </button>
      </div>
    </header>

    <!-- 课程已下架或无访问权限拦截页 -->
    <div v-if="errorMessage" class="cm-page-body">
      <div class="cm-card restricted-card">
        <el-empty description="该课程当前不可访问（可能已下架或尚未发布）">
          <p class="restricted-detail">{{ errorMessage }}</p>
          <div class="restricted-btns">
            <el-button type="primary" @click="router.push({ name: 'student' })">返回课程广场</el-button>
            <el-button @click="router.push({ name: 'student-history' })">前往历史对话只读查看</el-button>
            <el-button @click="router.push({ name: 'student-wrong-questions' })">前往个人错题本</el-button>
          </div>
        </el-empty>
      </div>
    </div>

    <!-- 正常课程空间 + 桌面 Split Copilot 分屏 -->
    <div
      v-else
      v-loading="loading"
      :class="[
        'split-stage',
        {
          'copilot-closed': !studentCtx.copilotOpen || isCompactViewport,
          'copilot-full': !isCompactViewport && studentCtx.copilotFullscreen
        }
      ]"
    >
      <!-- 左侧学习主区 -->
      <section v-if="course && (isCompactViewport || !studentCtx.copilotFullscreen)" class="left-study">
        <!-- 阅读器激活时默认折叠章节大条为微距指示栏，把视口空间让给教材原页 -->
        <div
          v-if="course.chapters?.length && studentTab === 'docs' && isReadingDoc && !outlineExpandedInReader"
          class="reader-outline-bar"
        >
          <span class="ro-chip">
            已筛选：<strong>{{ selectedChapterId ? activeChapter?.title : '全部章节' }}</strong>
          </span>
          <button type="button" class="kp-fold-btn" @click="outlineExpandedInReader = true">
            <span>展开章节与知识点筛选</span>
            <el-icon><ArrowDown /></el-icon>
          </button>
        </div>

        <!-- 单行极简章节筛选条（阅读器未展开或非阅读态展示） -->
        <div v-else-if="course.chapters?.length && studentTab !== 'plan'" class="outline-ribbon">
          <div class="ch-head-row">
            <div class="ch-row">
              <span class="ribbon-label">章节：</span>
              <button
                type="button"
                :class="['ch-pill', { active: !selectedChapterId }]"
                @click="() => { selectedChapterId = ''; selectedPointId = '' }"
              >
                全部章节
              </button>
              <button
                v-for="ch in course.chapters"
                :key="ch.chapterId"
                type="button"
                :class="['ch-pill', { active: String(selectedChapterId) === String(ch.chapterId) }]"
                @click="selectChapter(ch.chapterId)"
              >
                {{ ch.title }}
              </button>
            </div>
            <button
              v-if="studentTab === 'docs' && isReadingDoc"
              type="button"
              class="kp-fold-btn"
              @click="outlineExpandedInReader = false"
            >
              <span>收起筛选</span>
              <el-icon><ArrowUp /></el-icon>
            </button>
            <button
              v-else-if="activeChapter?.knowledgePoints?.length"
              type="button"
              class="kp-fold-btn"
              @click="kpToggleOverride = !showKpRow"
            >
              <span>{{ showKpRow ? '收起知识点' : '知识点追问' }}</span>
              <el-icon><component :is="showKpRow ? ArrowUp : ArrowDown" /></el-icon>
            </button>
          </div>

          <div v-if="showKpRow" class="kp-row">
            <span class="ribbon-label">{{ activeChapter.title }}：</span>
            <span
              v-for="pt in activeChapter.knowledgePoints"
              :key="pt.knowledgePointId"
              :class="['kp-chip', { active: String(selectedPointId) === String(pt.knowledgePointId) }]"
            >
              <button
                type="button"
                class="kp-select"
                @click="selectedPointId = String(selectedPointId) === String(pt.knowledgePointId) ? '' : String(pt.knowledgePointId)"
              >
                {{ pt.title }}
              </button>
              <button
                type="button"
                class="kp-ask"
                @click="handleAskAi({ text: `请结合本课程资料讲解知识点「${pt.title}」，标注教材出处并举一个易错示例。`, chapterId: activeChapter.chapterId })"
              >
                <el-icon><ChatDotRound /></el-icon> 问 AI
              </button>
            </span>
          </div>
        </div>

        <!-- 主区四个业务视图 -->
        <CourseDocuments
          v-if="studentTab === 'docs'"
          ref="docsRef"
          :key="`docs-${course.courseId}`"
          :course-id="String(course.courseId)"
          :chapter-id="selectedChapterId"
          @ask-ai="handleAskAi"
          @reading-change="handleReadingChange"
        />

        <CoursePracticePanel
          v-else-if="studentTab === 'practice'"
          :key="`practice-${course.courseId}`"
          :course-id="String(course.courseId)"
          :chapters="course.chapters || []"
          :initial-question-id="initialQuestionId"
          :external-chapter-id="selectedChapterId"
          :external-point-id="selectedPointId"
          @ask-ai="handleAskAi"
          @clear-question-focus="clearQuestionFocus"
          @clear-filters="clearStudyFilters"
        />

        <CourseWrongQuestionsPanel
          v-else-if="studentTab === 'wrong'"
          :key="`wrong-${course.courseId}`"
          :course-id="String(course.courseId)"
          :chapter-id="selectedChapterId"
          :knowledge-point-id="selectedPointId"
          @practice-question="handlePracticeFromWrong"
          @ask-ai="handleAskAi"
        />

        <LearningPlanPanel
          v-else
          :key="`plan-${course.courseId}`"
          :course-id="String(course.courseId)"
          :read-only="false"
        />
      </section>

      <!-- 桌面端右侧 AI 伴学分屏 -->
      <aside v-if="course && !isCompactViewport && studentCtx.copilotOpen" class="copilot-pane" aria-label="AI 伴学分屏">
        <header class="copilot-head">
          <div class="copilot-title">
            <span class="pulse-dot" />
            <span>AI 伴学副驾驶 · {{ course.title }}</span>
          </div>
          <div class="copilot-ctrls">
            <button
              type="button"
              class="copilot-btn"
              :title="studentCtx.copilotFullscreen ? '恢复左右分屏' : '展开全屏与多会话管理'"
              @click="studentCtx.toggleCopilotFullscreen()"
            >
              <el-icon><component :is="studentCtx.copilotFullscreen ? ScaleToOriginal : FullScreen" /></el-icon>
              <span>{{ studentCtx.copilotFullscreen ? '恢复分屏' : '全屏会话' }}</span>
            </button>
            <button type="button" class="copilot-btn" title="收起右侧伴学分屏" @click="studentCtx.toggleCopilot()">
              <el-icon><Close /></el-icon>
            </button>
          </div>
        </header>

        <div class="copilot-body">
          <CourseChatPanel
            ref="copilotRef"
            :key="`chat-${course.courseId}`"
            :course-id="String(course.courseId)"
            :chapters="course.chapters || []"
            :compact="!studentCtx.copilotFullscreen"
            :inline-citation-preview="true"
            @open-citation="handleOpenCitation"
          />
        </div>
      </aside>
    </div>

    <!-- 窄屏/移动端：悬浮唤醒钮 + 底部弹出真抽屉（避免深埋页面底端） -->
    <button
      v-if="course && isCompactViewport && !mobileDrawerOpen && !errorMessage"
      type="button"
      class="mobile-ai-fab"
      @click="mobileDrawerOpen = true"
    >
      <el-icon><MagicStick /></el-icon>
      <span>AI 伴学</span>
    </button>

    <el-drawer
      v-if="course && isCompactViewport"
      v-model="mobileDrawerOpen"
      direction="btt"
      size="86vh"
      :with-header="false"
      class="mobile-ai-drawer"
    >
      <div class="drawer-copilot">
        <header class="copilot-head">
          <div class="copilot-title">
            <span class="pulse-dot" />
            <span>AI 伴学 · {{ course.title }}</span>
          </div>
          <div class="copilot-ctrls">
            <button type="button" class="copilot-btn" @click="mobileDrawerOpen = false">
              <el-icon><Close /></el-icon>
              <span>收起</span>
            </button>
          </div>
        </header>
        <div class="copilot-body">
          <CourseChatPanel
            ref="copilotRef"
            :key="`chat-mobile-${course.courseId}`"
            :course-id="String(course.courseId)"
            :chapters="course.chapters || []"
            :compact="true"
            :inline-citation-preview="true"
            @open-citation="handleOpenCitation"
          />
        </div>
      </div>
    </el-drawer>
  </div>
</template>

<style scoped>
.top-btns {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.readiness-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 14px;
}

.ready-card {
  background: var(--cm-surface);
  border: 1px solid var(--cm-border);
  border-radius: 12px;
  padding: 16px 18px;
  display: grid;
  gap: 4px;
}

.ready-card.primary {
  background: var(--cm-primary-soft);
  border-color: var(--cm-primary-border);
  color: var(--cm-ink);
}

.ready-card span {
  font-size: 12.5px;
  color: var(--cm-muted);
}

.ready-card.primary span,
.ready-card.primary small {
  color: var(--cm-ink-2);
}

.ready-card strong {
  font-size: 24px;
  font-weight: 700;
}

.ready-card.primary strong {
  color: var(--cm-primary);
}

.ready-card small {
  font-size: 12px;
  color: var(--cm-muted);
}

.course-desc-txt {
  margin: 0;
  color: var(--cm-ink-2);
  white-space: pre-wrap;
}

/* 学生端 Split Copilot 分屏工作台 */
.student-course-shell {
  display: flex;
  flex-direction: column;
  min-height: 100vh;
}

.copilot-toggle {
  border: 1px solid var(--cm-border);
  background: #ffffff;
  color: var(--cm-ink-2);
  padding: 6px 11px;
  border-radius: 7px;
  cursor: pointer;
  font-size: 12.5px;
  font-weight: 500;
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.copilot-toggle:hover {
  background: var(--cm-surface-soft);
  color: var(--cm-ink);
}

.copilot-toggle.on {
  background: var(--cm-surface-soft);
  border-color: var(--cm-border-strong);
  color: var(--cm-ink);
  font-weight: 600;
}

.restricted-card {
  text-align: center;
  padding: 36px 20px;
}

.restricted-detail {
  margin: 0 0 16px;
  font-size: 13px;
  color: var(--cm-muted);
}

.restricted-btns {
  display: flex;
  justify-content: center;
  gap: 10px;
  flex-wrap: wrap;
}

.split-stage {
  flex: 1;
  display: grid;
  grid-template-columns: minmax(0, 1fr) clamp(360px, 31vw, 430px);
  min-height: calc(100vh - 56px);
}

.split-stage.copilot-closed {
  grid-template-columns: minmax(0, 1fr);
}

.split-stage.copilot-full {
  grid-template-columns: minmax(0, 1fr);
}

.left-study {
  padding: 14px 20px 28px;
  min-width: 0;
  max-width: 100%;
  overflow-x: clip;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.reader-outline-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 4px 2px;
}

.ro-chip {
  font-size: 12px;
  color: var(--cm-muted);
}

.ro-chip strong {
  color: var(--cm-ink-2);
  font-weight: 600;
}

.outline-ribbon {
  background: transparent;
  border: 0;
  border-bottom: 1px solid var(--cm-border);
  border-radius: 0;
  padding: 0 0 8px;
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  min-width: 0;
  max-width: 100%;
  gap: 8px;
}

.ch-head-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.ch-row {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: nowrap;
  overflow-x: auto;
  scrollbar-width: none;
  flex: 1;
  min-width: 0;
}

.ch-row::-webkit-scrollbar {
  display: none;
}

.kp-row {
  display: flex;
  align-items: center;
  gap: 10px 16px;
  flex-wrap: wrap;
  flex: 1;
  min-width: 0;
  padding-top: 6px;
  border-top: 1px solid var(--cm-border);
}

.kp-fold-btn {
  border: 0;
  background: transparent;
  color: var(--cm-muted);
  border-radius: 6px;
  padding: 4px 6px;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}

.kp-fold-btn:hover {
  background: var(--cm-surface-soft);
  color: var(--cm-ink);
}

.ribbon-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--cm-muted);
  flex-shrink: 0;
}

.ch-pill {
  border: 0;
  border-bottom: 2px solid transparent;
  background: transparent;
  color: var(--cm-muted);
  padding: 5px 2px;
  border-radius: 0;
  cursor: pointer;
  font-size: 13px;
  font-weight: 500;
  flex-shrink: 0;
  transition: color 0.14s ease, border-color 0.14s ease;
}

.ch-pill:hover {
  color: var(--cm-ink);
}

.ch-pill.active {
  background: transparent;
  color: var(--cm-ink);
  font-weight: 600;
  border-bottom-color: var(--cm-ink);
}

.kp-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 2px 0;
  border-radius: 0;
  background: transparent;
  font-size: 12.5px;
}

.kp-chip.active .kp-select {
  color: var(--cm-ink);
  font-weight: 600;
  text-decoration: underline;
  text-underline-offset: 4px;
}

.kp-select {
  border: 0;
  background: transparent;
  cursor: pointer;
  padding: 0;
  color: var(--cm-ink-2);
  font-size: 12.5px;
}

.kp-ask {
  border: 0;
  background: transparent;
  color: var(--cm-accent);
  border-radius: 4px;
  padding: 1px 4px;
  font-size: 11.5px;
  font-weight: 500;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 3px;
}

.kp-ask:hover {
  background: var(--cm-accent-soft);
  color: #1d4ed8;
}

.copilot-pane {
  border-left: 1px solid var(--cm-border);
  background: #ffffff;
  display: flex;
  flex-direction: column;
  position: sticky;
  top: 56px;
  height: calc(100vh - 56px);
}

.split-stage.copilot-full .copilot-pane {
  border-left: 0;
}

.copilot-head {
  padding: 11px 14px;
  background: #ffffff;
  border-bottom: 1px solid var(--cm-border);
  color: var(--cm-ink);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.copilot-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13.8px;
  font-weight: 700;
  min-width: 0;
}

.pulse-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--cm-success);
  box-shadow: 0 0 0 3px rgba(5, 150, 105, 0.16);
  flex-shrink: 0;
}

.copilot-ctrls {
  display: flex;
  gap: 6px;
}

.copilot-btn {
  border: 1px solid var(--cm-border);
  background: #ffffff;
  color: var(--cm-ink-2);
  border-radius: 7px;
  padding: 4px 9px;
  font-size: 11.8px;
  font-weight: 500;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.copilot-btn:hover {
  background: var(--cm-surface-soft);
  color: var(--cm-ink);
}

.copilot-body {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  padding: 0;
}

.split-stage.copilot-full .copilot-body {
  padding: 16px;
}

.mobile-ai-fab {
  position: fixed;
  right: 16px;
  bottom: 20px;
  z-index: 45;
  border: 1.5px solid #df7565;
  background: var(--cm-seal);
  color: #fffaf5;
  border-radius: 999px;
  padding: 10px 16px;
  font-size: 13.5px;
  font-weight: 700;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  box-shadow: 0 8px 22px rgba(184, 59, 42, 0.35);
  cursor: pointer;
}

.drawer-copilot {
  display: flex;
  flex-direction: column;
  height: 100%;
  background: var(--cm-surface);
}

:deep(.mobile-ai-drawer .el-drawer__body) {
  padding: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

@media (max-width: 1024px) {
  .left-study {
    padding: 14px 14px 74px;
  }

  .ch-head-row {
    flex-direction: column;
    align-items: stretch;
  }

  .ch-row {
    flex-wrap: nowrap;
    max-width: 100%;
    overflow-x: auto;
    padding-bottom: 4px;
    scrollbar-width: thin;
  }

  .kp-fold-btn {
    align-self: flex-start;
  }

  .readiness-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
