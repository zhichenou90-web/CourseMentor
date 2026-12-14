import { ref } from 'vue'
import { defineStore } from 'pinia'
import { getCourses } from '../api/courses'

const STORAGE_KEY = 'cm_admin_selected_course_id'

/**
 * 管理员全局持久化课程上下文：在课程、资料、知识库、题库四大模块之间自动同步当前所选课程。
 */
export const useAdminContextStore = defineStore('adminContext', () => {
  const saved = typeof localStorage !== 'undefined' ? localStorage.getItem(STORAGE_KEY) || '' : ''
  const selectedCourseId = ref(saved)
  const courses = ref([])
  const loading = ref(false)
  const loaded = ref(false)

  /**
   * 写入当前选中的管理课程 ID，并同步持久化到 localStorage。
   * @param {string|number} courseId 课程编号
   */
  function setSelectedCourseId(courseId) {
    const next = courseId ? String(courseId) : ''
    selectedCourseId.value = next
    if (typeof localStorage !== 'undefined') {
      if (next) localStorage.setItem(STORAGE_KEY, next)
      else localStorage.removeItem(STORAGE_KEY)
    }
  }

  /**
   * 拉取管理端课程清单；若尚未选定课程则默认选中第一门课，支持强刷。
   * @param {boolean} force 是否强制重新从后端拉取
   */
  async function ensureCourses(force = false) {
    if (loading.value || (loaded.value && !force)) return courses.value
    loading.value = true
    try {
      const page = await getCourses('/admin/courses', { page: 1, pageSize: 100 })
      courses.value = page.items || []
      loaded.value = true
      if (selectedCourseId.value && !courses.value.some(c => String(c.courseId) === selectedCourseId.value)) {
        setSelectedCourseId(courses.value[0]?.courseId || '')
      } else if (!selectedCourseId.value && courses.value.length) {
        setSelectedCourseId(courses.value[0].courseId)
      }
    } finally {
      loading.value = false
    }
    return courses.value
  }

  /** 清空管理员上下文缓存（退出登录时调用）。 */
  function reset() {
    courses.value = []
    loaded.value = false
    setSelectedCourseId('')
  }

  return { selectedCourseId, courses, loading, loaded, setSelectedCourseId, ensureCourses, reset }
})
