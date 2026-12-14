<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import http from '../api/http'
import { questionError } from '../api/questions'
import LearningPlanPanel from '../components/plan/LearningPlanPanel.vue'

const router = useRouter()

const loadingCourses = ref(false)
const courses = ref([])
const selectedCourseId = ref('')

const currentCourse = computed(() => courses.value.find(c => String(c.courseId) === String(selectedCourseId.value)))

/** 同时合并全部已发布课程与有历史记录的已下架课程，保证零答题记录的已发布课程也可直接创建计划。 */
async function loadCourses() {
  loadingCourses.value = true
  try {
    const [pubRes, learnRes] = await Promise.all([
      http.get('/courses', { params: { page: 1, pageSize: 100 } }),
      http.get('/me/learning-courses', { params: { page: 1, pageSize: 100 } }).catch(() => ({ data: { data: { items: [] } } }))
    ])
    const map = new Map()
    for (const pub of pubRes.data.data?.items || []) {
      map.set(String(pub.courseId), {
        courseId: pub.courseId,
        title: pub.title,
        status: pub.status || 'PUBLISHED',
        readOnly: false
      })
    }
    for (const item of learnRes.data.data?.items || []) {
      if (!map.has(String(item.courseId))) {
        map.set(String(item.courseId), item)
      }
    }
    courses.value = Array.from(map.values())
    if (courses.value.length && !selectedCourseId.value) {
      selectedCourseId.value = String(courses.value[0].courseId)
    }
  } catch (err) {
    ElMessage.error(questionError(err, '加载计划课程列表失败'))
  } finally {
    loadingCourses.value = false
  }
}

onMounted(loadCourses)
</script>

<template>
  <div class="plans-page">
    <header class="cm-topbar">
      <div class="cm-topbar-left">
        <div>
          <h1 class="cm-topbar-title">个性化学习计划中心</h1>
        </div>
      </div>

      <div class="course-controls">
        <el-tag v-if="currentCourse?.readOnly" type="warning">已下架 · 计划只读</el-tag>
      </div>
    </header>

    <div class="cm-page-body" v-loading="loadingCourses">
      <div v-if="!loadingCourses && !courses.length" class="cm-card">
        <el-empty description="当前暂无可用课程">
          <el-button type="primary" @click="router.push({ name: 'student' })">前往课程广场</el-button>
        </el-empty>
      </div>

      <template v-else-if="courses.length">
        <!-- 横向课程切换胶囊条 -->
        <div class="course-pills">
          <button
            v-for="c in courses"
            :key="c.courseId"
            type="button"
            :class="['c-pill', { active: String(c.courseId) === String(selectedCourseId) }]"
            @click="selectedCourseId = String(c.courseId)"
          >
            <span>{{ c.title }}</span>
            <small v-if="c.readOnly">已下架只读</small>
          </button>
        </div>

        <LearningPlanPanel
          v-if="selectedCourseId"
          :key="selectedCourseId"
          :course-id="selectedCourseId"
          :read-only="Boolean(currentCourse?.readOnly)"
        />
      </template>
    </div>
  </div>
</template>

<style scoped>
.course-controls {
  display: flex;
  align-items: center;
  gap: 8px;
}

.course-pills {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.c-pill {
  border: 1px solid var(--cm-border);
  background: var(--cm-surface);
  color: var(--cm-ink-2);
  padding: 8px 14px;
  border-radius: 8px;
  cursor: pointer;
  font-size: 13.2px;
  font-weight: 700;
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.c-pill.active {
  background: var(--cm-primary);
  border-color: var(--cm-primary);
  color: #ffffff;
  box-shadow: 0 4px 12px rgba(31, 106, 100, 0.22);
}

.c-pill small {
  font-size: 11px;
  opacity: 0.88;
  padding: 1px 6px;
  border-radius: 999px;
  background: rgba(28, 36, 38, 0.12);
}
</style>
