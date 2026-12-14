<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import http from '../api/http'
import { questionError } from '../api/questions'
import CourseChatPanel from '../components/chat/CourseChatPanel.vue'

const router = useRouter()

const loadingCourses = ref(false)
const courses = ref([])
const selectedCourseId = ref('')

const currentCourse = computed(() => courses.value.find(c => String(c.courseId) === String(selectedCourseId.value)))

/** 加载本人全部相关课程（重点包含已下架的只读历史课程与已发布课程）。 */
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
    ElMessage.error(questionError(err, '加载历史对话课程列表失败'))
  } finally {
    loadingCourses.value = false
  }
}

onMounted(loadCourses)
</script>

<template>
  <div class="history-page">
    <header class="cm-topbar">
      <div class="cm-topbar-left">
        <div>
          <h1 class="cm-topbar-title">历史对话归档</h1>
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
          已下架 · 只读历史
        </el-tag>
        <el-button
          v-if="currentCourse && !currentCourse.readOnly"
          type="primary"
          size="small"
          @click="router.push({ name: 'student-course', params: { courseId: selectedCourseId } })"
        >
          进入课程空间伴学 →
        </el-button>
      </div>
    </header>

    <div class="cm-page-body" v-loading="loadingCourses">
      <div v-if="!loadingCourses && !courses.length" class="cm-card">
        <el-empty description="暂无历史课程会话">
          <el-button type="primary" @click="router.push({ name: 'student' })">前往课程广场</el-button>
        </el-empty>
      </div>

      <div v-else-if="selectedCourseId" class="history-chat-box">
        <CourseChatPanel
          :key="selectedCourseId"
          :course-id="selectedCourseId"
          :force-read-only="Boolean(currentCourse?.readOnly)"
          :compact="false"
        />
      </div>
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

.history-chat-box {
  height: calc(100vh - 150px);
  min-height: 540px;
}
</style>
