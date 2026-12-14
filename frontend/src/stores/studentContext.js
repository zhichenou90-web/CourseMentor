import { computed, reactive, ref } from 'vue'
import { defineStore } from 'pinia'
import { bookmarkCourse, getLearningCourses, unbookmarkCourse } from '../api/courses'

const RECENT_COURSE_KEY = 'cm_student_recent_course'

/**
 * 学生端轻量级学习上下文：记住最近访问课程、服务端同步的在学/收藏课程列表、AI 伴学分屏开关状态与跨页联动提问队列。
 */
export const useStudentContextStore = defineStore('studentContext', () => {
  let initialRecent = null
  try {
    const raw = typeof localStorage !== 'undefined' ? localStorage.getItem(RECENT_COURSE_KEY) : null
    if (raw) initialRecent = JSON.parse(raw)
  } catch {
    initialRecent = null
  }

  const recentCourse = ref(initialRecent)
  const learningCourses = ref([])
  const learningLoaded = ref(false)
  const bookmarkPending = reactive({})
  let loadingPromise = null

  const copilotOpen = ref(true)
  const copilotFullscreen = ref(false)
  const pendingAiPrompt = ref(null)

  const bookmarkedIds = computed(() => {
    const set = new Set()
    for (const item of learningCourses.value) {
      if (item.bookmarked) set.add(String(item.courseId))
    }
    return set
  })

  /** 判断指定课程当前是否已被学生收藏。 */
  function isBookmarked(courseId) {
    return bookmarkedIds.value.has(String(courseId))
  }

  /** 判断指定课程是否处于收藏/取消收藏请求中。 */
  function isBookmarkPending(courseId) {
    return Boolean(bookmarkPending[String(courseId)])
  }

  /** 合并服务端最近活跃课程与本地当前进入课程，输出最多 3 门可继续学习的已发布课程。 */
  const recentLearningCourses = computed(() => {
    const active = learningCourses.value.filter(c => !c.readOnly && c.status !== 'UNPUBLISHED')
    const merged = []
    const seen = new Set()
    if (recentCourse.value?.courseId) {
      const rid = String(recentCourse.value.courseId)
      const matched = active.find(c => String(c.courseId) === rid)
      merged.push(
        matched || {
          courseId: rid,
          title: recentCourse.value.title,
          readOnly: false,
          attemptCount: 0,
          wrongCount: 0,
          bookmarked: false
        }
      )
      seen.add(rid)
    }
    for (const item of active) {
      const id = String(item.courseId)
      if (!seen.has(id)) {
        merged.push(item)
        seen.add(id)
      }
      if (merged.length >= 3) break
    }
    return merged.slice(0, 3)
  })

  /** 加载当前学生全部在学/收藏课程，供侧栏「最近学习」与课程广场联动复用。 */
  async function loadLearningCourses(force = false) {
    if (!force && learningLoaded.value) return learningCourses.value
    if (loadingPromise && !force) return loadingPromise
    const req = (async () => {
      try {
        const res = await getLearningCourses({ page: 1, pageSize: 50 })
        learningCourses.value = res?.items || []
        learningLoaded.value = true
      } catch {
        // 拉取失败时保留已有内存/本地兜底，不阻断主页面渲染
      } finally {
        if (loadingPromise === req) loadingPromise = null
      }
      return learningCourses.value
    })()
    loadingPromise = req
    return req
  }

  /** 切换指定课程的收藏状态并刷新在学课程缓存，返回切换后的最新收藏状态。 */
  async function toggleBookmark(course) {
    const id = String(course?.courseId || '')
    if (!id || bookmarkPending[id]) return isBookmarked(id)
    const currentlyBookmarked = isBookmarked(id)
    bookmarkPending[id] = true
    try {
      if (currentlyBookmarked) {
        await unbookmarkCourse(id)
      } else {
        await bookmarkCourse(id)
      }
      await loadLearningCourses(true)
      return !currentlyBookmarked
    } finally {
      delete bookmarkPending[id]
    }
  }

  /**
   * 记录学生最近进入的已发布课程，便于侧栏一键续学。
   * @param {{ courseId: string|number, title: string }} course 课程摘要
   */
  function setRecentCourse(course) {
    if (!course?.courseId) return
    const record = { courseId: String(course.courseId), title: course.title || `课程 #${course.courseId}` }
    recentCourse.value = record
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(RECENT_COURSE_KEY, JSON.stringify(record))
    }
  }

  /**
   * 投递一条跨页联动提问指令（如从独立错题本点击“AI 错因辅导”跳入课程空间右侧分屏）。
   * @param {{ courseId: string|number, text: string, chapterId?: string|number, autoSend?: boolean }} payload 提问载荷
   */
  function queueAiPrompt(payload) {
    pendingAiPrompt.value = {
      courseId: String(payload.courseId),
      text: payload.text,
      chapterId: payload.chapterId ? String(payload.chapterId) : '',
      autoSend: Boolean(payload.autoSend),
      id: Date.now()
    }
    copilotOpen.value = true
  }

  /** 消费并清空当前暂存的联动提问指令。 */
  function consumeAiPrompt(courseId) {
    if (!pendingAiPrompt.value) return null
    if (String(pendingAiPrompt.value.courseId) !== String(courseId)) return null
    const item = pendingAiPrompt.value
    pendingAiPrompt.value = null
    return item
  }

  /** 切换右侧 AI 伴学分屏开关。 */
  function toggleCopilot() {
    copilotOpen.value = !copilotOpen.value
    if (!copilotOpen.value) copilotFullscreen.value = false
  }

  /** 切换右侧 AI 伴学分屏全屏/分屏态。 */
  function toggleCopilotFullscreen() {
    copilotOpen.value = true
    copilotFullscreen.value = !copilotFullscreen.value
  }

  /** 退出登录或会话过期时清理本地记录并复位分屏状态。 */
  function reset() {
    recentCourse.value = null
    learningCourses.value = []
    learningLoaded.value = false
    loadingPromise = null
    for (const k of Object.keys(bookmarkPending)) {
      delete bookmarkPending[k]
    }
    pendingAiPrompt.value = null
    copilotOpen.value = true
    copilotFullscreen.value = false
    if (typeof localStorage !== 'undefined') {
      localStorage.removeItem(RECENT_COURSE_KEY)
    }
  }

  return {
    recentCourse,
    learningCourses,
    learningLoaded,
    recentLearningCourses,
    bookmarkedIds,
    isBookmarked,
    isBookmarkPending,
    loadLearningCourses,
    toggleBookmark,
    copilotOpen,
    copilotFullscreen,
    pendingAiPrompt,
    setRecentCourse,
    queueAiPrompt,
    consumeAiPrompt,
    toggleCopilot,
    toggleCopilotFullscreen,
    reset
  }
})
