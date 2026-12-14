<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { UploadFilled } from '@element-plus/icons-vue'
import DocumentUploadDialog from '../components/documents/DocumentUploadDialog.vue'
import { availabilityLabels, documentBase, documentData, documentError, jobLabels, resolveFormatMeta } from '../api/documents'
import { useAdminContextStore } from '../stores/adminContext'

const route = useRoute()
const router = useRouter()
const adminCtx = useAdminContextStore()

const course = ref()
const chapterId = ref('')
const keyword = ref('')
const availability = ref('')
const page = ref({ items: [], page: 1, pageSize: 20, total: 0 })
const loading = ref(false)
const uploadOpen = ref(false)
const errorMessage = ref('')

const courseId = computed(() => {
  if (typeof route.query.courseId === 'string' && route.query.courseId) return route.query.courseId
  return adminCtx.selectedCourseId || ''
})

const publishedCount = computed(() => (page.value.items || []).filter(d => d.availabilityStatus === 'PUBLISHED').length)
const failedCount = computed(() => (page.value.items || []).filter(d => d.candidate?.job?.status === 'FAILED').length)

let requestNumber = 0

/** 载入当前课程的章节与资料列表，只采纳最后一次请求结果。 */
async function load(number = 1) {
  if (!courseId.value) return
  const id = courseId.value
  const request = ++requestNumber
  errorMessage.value = ''
  loading.value = true
  try {
    const [selected, data] = await Promise.all([
      course.value?.courseId === id ? course.value : documentData(documentBase(id)),
      documentData(documentBase(id) + '/documents', {
        chapterId: chapterId.value || undefined,
        keyword: keyword.value.trim() || undefined,
        availabilityStatus: availability.value || undefined,
        page: number
      })
    ])
    if (request === requestNumber) {
      course.value = selected
      page.value = data
    }
  } catch (error) {
    if (request === requestNumber) errorMessage.value = documentError(error)
  } finally {
    if (request === requestNumber) loading.value = false
  }
}

/** 切课时重置筛选条件并刷新当前课程资料。 */
function changeCourse() {
  requestNumber += 1
  course.value = undefined
  chapterId.value = ''
  keyword.value = ''
  availability.value = ''
  uploadOpen.value = false
  page.value = { items: [], page: 1, pageSize: 20, total: 0 }
  loading.value = false
  errorMessage.value = ''
  if (courseId.value) {
    adminCtx.setSelectedCourseId(courseId.value)
    void load(1)
  }
}

/** 上传成功后进入该资料的解析与审核详情页。 */
function openUploaded(result) {
  uploadOpen.value = false
  void router.push({ name: 'admin-document', params: { courseId: courseId.value, documentId: result.documentId } })
}

/** 返回解析任务状态对应的标签色调。 */
function jobTone(status) {
  if (status === 'SUCCEEDED') return 'success'
  if (status === 'FAILED') return 'danger'
  if (status === 'RUNNING' || status === 'QUEUED') return 'warning'
  return 'info'
}

/** 返回任务状态对应的极简圆点色调。 */
function jobDotTone(status) {
  if (status === 'SUCCEEDED') return 'success'
  if (status === 'FAILED') return 'danger'
  return 'primary'
}

/** 返回学生侧发布状态对应的极简圆点色调。 */
function availDotTone(status) {
  if (status === 'PUBLISHED') return 'success'
  if (status === 'DISABLED') return 'danger'
  return 'muted'
}

watch(courseId, changeCourse, { immediate: true })
</script>

<template>
  <div class="docs-page">
    <header class="cm-topbar">
      <div class="cm-topbar-left">
        <div>
          <h1 class="cm-topbar-title">资料管理与解析流水线</h1>
          <p class="cm-topbar-sub">
            {{ course ? `当前课程：《${course.title}》` : '请在左侧选择管理课程' }}
          </p>
        </div>
      </div>
      <div class="top-actions">
        <el-button v-if="course" @click="load(page.page)">刷新状态</el-button>
        <el-button type="primary" :icon="UploadFilled" :disabled="!course" @click="uploadOpen = true">上传课程资料</el-button>
      </div>
    </header>

    <div class="cm-page-body">
      <el-alert v-if="errorMessage" type="error" :title="errorMessage" :closable="false" show-icon>
        <template #default><el-button link type="primary" @click="load(page.page)">重试</el-button></template>
      </el-alert>

      <div v-else-if="!courseId" class="cm-card">
        <el-empty description="请在左侧边栏选择要管理的课程" />
      </div>

      <template v-else>
        <!-- 扁平流程概览条，替代 4 块大型静态步骤方框 -->
        <section class="summary-bar" aria-label="资料处理概览">
          <div class="sum-stats">
            <span>共 <strong>{{ page.total }}</strong> 份原件</span>
            <span class="sep">·</span>
            <span>当前页已发布 <strong>{{ publishedCount }}</strong> 份</span>
            <template v-if="failedCount">
              <span class="sep">·</span>
              <span class="cm-dot-badge danger"><i />含 {{ failedCount }} 份解析失败可重试</span>
            </template>
          </div>
          <span class="sum-flow">上传授权 → 解析提图 → 切片抽检 → 双路发布</span>
        </section>

        <section class="cm-card">
          <form v-if="course" class="filters" aria-label="资料筛选" @submit.prevent="load(1)">
            <el-input v-model="keyword" placeholder="搜索资料名称" clearable maxlength="128" style="width: 220px;" @clear="load(1)" />
            <el-select v-model="chapterId" placeholder="全部章节" clearable style="width: 170px;" @change="load(1)">
              <el-option v-for="item in course.chapters" :key="item.chapterId" :label="item.title" :value="item.chapterId" />
            </el-select>
            <el-select v-model="availability" placeholder="全部发布状态" clearable style="width: 150px;" @change="load(1)">
              <el-option v-for="(label, key) in availabilityLabels" :key="key" :label="label" :value="key" />
            </el-select>
            <el-button type="primary" native-type="submit">查询</el-button>
          </form>

          <div v-loading="loading">
            <el-table v-if="page.items.length" :data="page.items" row-key="documentId" border>
              <el-table-column label="资料名称" min-width="240">
                <template #default="{ row }">
                  <div class="doc-name-cell">
                    <span class="fmt-code">{{ resolveFormatMeta(row.candidate.sourceFormat).short }}</span>
                    <router-link class="doc-link" :to="{ name: 'admin-document', params: { courseId, documentId: row.documentId } }">
                      {{ row.candidate.title }}
                    </router-link>
                  </div>
                </template>
              </el-table-column>
              <el-table-column label="所属章节" min-width="140">
                <template #default="{ row }">{{ row.chapterTitle || '整门课程' }}</template>
              </el-table-column>
              <el-table-column label="后台处理任务状态" width="146">
                <template #default="{ row }">
                  <span :class="['cm-dot-badge', row.candidate.job?.status ? jobDotTone(row.candidate.job.status) : (row.availabilityStatus === 'PUBLISHED' ? 'success' : 'muted')]">
                    <i />{{ row.candidate.job?.status ? (jobLabels[row.candidate.job.status] || row.candidate.job.status) : (row.availabilityStatus === 'PUBLISHED' ? '复用原件就绪' : '暂无任务') }}
                  </span>
                </template>
              </el-table-column>
              <el-table-column label="学生侧发布状态" width="132">
                <template #default="{ row }">
                  <span :class="['cm-dot-badge', availDotTone(row.availabilityStatus)]">
                    <i />{{ availabilityLabels[row.availabilityStatus] }}
                  </span>
                </template>
              </el-table-column>
              <el-table-column label="操作" width="180">
                <template #default="{ row }">
                  <el-button
                    link
                    type="primary"
                    @click="router.push({ name: 'admin-document', params: { courseId, documentId: row.documentId } })"
                  >
                    解析与版本详情
                  </el-button>
                </template>
              </el-table-column>
            </el-table>
            <el-empty v-else-if="!loading" description="当前筛选范围暂无资料，点击右上角上传 PDF" />
          </div>

          <div v-if="page.total > page.pageSize && !errorMessage" class="pager">
            <el-pagination
              background
              layout="total, prev, pager, next, jumper"
              :current-page="page.page"
              :page-size="page.pageSize"
              :total="page.total"
              @current-change="load"
            />
          </div>
        </section>
      </template>
    </div>

    <DocumentUploadDialog
      v-if="uploadOpen && course"
      :course-id="courseId"
      :chapters="course.chapters"
      @close="uploadOpen = false"
      @uploaded="openUploaded"
    />
  </div>
</template>

<style scoped>
.top-actions {
  display: flex;
  gap: 8px;
  align-items: center;
}

.summary-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 10px 16px;
  background: var(--cm-surface);
  border: 1px solid var(--cm-border);
  border-radius: 10px;
  font-size: 13px;
  color: var(--cm-ink-2);
}

.sum-stats {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.sum-stats strong {
  color: var(--cm-ink);
}

.sep {
  color: var(--cm-border-strong);
}

.sum-flow {
  font-size: 12px;
  color: var(--cm-muted);
}

.filters {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 14px;
}

.doc-name-cell {
  display: flex;
  align-items: center;
  gap: 8px;
}

.fmt-code {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 11px;
  font-weight: 600;
  color: var(--cm-muted);
  letter-spacing: 0.03em;
}

.doc-link {
  font-weight: 600;
}

.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 14px;
}
</style>
