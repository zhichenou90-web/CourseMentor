<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import http from '../api/http'
import { questionError } from '../api/questions'
import { useStudentContextStore } from '../stores/studentContext'
import CourseWrongQuestionsPanel from '../components/questions/CourseWrongQuestionsPanel.vue'

const router = useRouter()
const studentCtx = useStudentContextStore()

const loadingCourses = ref(false)
const courses = ref([])
const selectedCourseId = ref('')

const currentCourse = computed(() => courses.value.find(c => String(c.courseId) === String(selectedCourseId.value)))

/** 加载本人有学习记录的课程（含已下架只读）并与已发布课程去重合并，便于随时查看。 */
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
    ElMessage.error(questionError(err, '加载错题本课程列表失败'))
  } finally {
    loadingCourses.value = false
  }
}

/** 跳回对应课程空间的正式练习页并精准定位错题重练。 */
function handlePractice(questionId) {
  if (!selectedCourseId.value) return
  void router.push({
    name: 'student-course',
    params: { courseId: selectedCourseId.value },
    query: { tab: 'practice', questionId }
  })
}

/** 将错题归因提示投入学生上下文并跳入课程空间右侧 AI 伴学分屏。 */
function handleAskAi(payload) {
  if (!selectedCourseId.value) return
  studentCtx.queueAiPrompt({
    courseId: selectedCourseId.value,
    text: payload.text,
    chapterId: payload.chapterId,
    autoSend: false
  })
  void router.push({
    name: 'student-course',
    params: { courseId: selectedCourseId.value },
    query: { tab: 'wrong' }
  })
}

onMounted(loadCourses)
</script>

<template>
  <div class="wrong-page">
    <header class="cm-topbar">
      <div class="cm-topbar-left">
        <div>
          <h1 class="cm-topbar-title">个人错题本</h1>
        </div>
      </div>

      <div class="course-controls">
        <el-select
          v-model="selectedCourseId"
          placeholder="选择课程查看错题"
          style="width: 260px;"
          :loading="loadingCourses"
        >
          <el-option
            v-for="c in courses"
            :key="c.courseId"
            :label="`${c.title}${c.readOnly ? '（已下架·只读）' : ''}`"
            :value="String(c.courseId)"
          />
        </el-select>
        <el-tag v-if="currentCourse?.readOnly" type="warning">已下架 · 个人历史只读</el-tag>
      </div>
    </header>

    <div class="cm-page-body" v-loading="loadingCourses">
      <div v-if="!loadingCourses && !courses.length" class="cm-card">
        <el-empty description="暂无可查看的课程记录，请先进入课程广场开始练习">
          <el-button type="primary" @click="router.push({ name: 'student' })">前往课程广场</el-button>
        </el-empty>
      </div>

      <CourseWrongQuestionsPanel
        v-else-if="selectedCourseId"
        :key="selectedCourseId"
        :course-id="selectedCourseId"
        :read-only="Boolean(currentCourse?.readOnly)"
        @practice-question="handlePractice"
        @ask-ai="handleAskAi"
      />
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
</style>
