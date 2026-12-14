<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { documentBase, documentData, documentError } from '../api/documents'
import { useAdminContextStore } from '../stores/adminContext'
import RetrievalTestPanel from '../components/documents/RetrievalTestPanel.vue'

const route = useRoute()
const router = useRouter()
const adminCtx = useAdminContextStore()

const activeTab = ref('chunks')
const course = ref()
const documents = ref([])
const chapterId = ref('')
const knowledgePointId = ref('')
const documentId = ref('')
const status = ref('')
const qualityStatus = ref('')
const keyword = ref('')
const publishedOnly = ref(true)
const page = ref({ items: [], page: 1, pageSize: 20, total: 0 })
const loading = ref(false)
const errorMessage = ref('')
const activeChunk = ref(null)

const reviewLabels = { PENDING_REVIEW: '待审核', APPROVED: '已通过', RETURNED: '已退回', DISABLED: '已停用' }
const qualityLabels = { PASS: '正常', WARNING: '告警', ERROR: '错误', FIGURE: '含图', REVIEW: '需要人工复核', BLOCKING: '阻止一键发布' }
const kindLabels = { TEXT: '正文', FIGURE: '图示', TABLE: '表格' }

const courseId = computed(() => {
  if (typeof route.query.courseId === 'string' && route.query.courseId) return route.query.courseId
  return adminCtx.selectedCourseId || ''
})

const knowledgePoints = computed(() => {
  if (!course.value) return []
  const chapters = chapterId.value
    ? course.value.chapters.filter(item => item.chapterId === chapterId.value)
    : course.value.chapters
  return chapters.flatMap(item => item.knowledgePoints || [])
})

let requestNumber = 0

/** 根据当前全局课程与多维筛选查询跨资料切片列表。 */
async function load(number = 1) {
  if (!courseId.value) return
  const id = courseId.value
  const request = ++requestNumber
  errorMessage.value = ''
  loading.value = true
  try {
    const [selected, docPage, chunkPage] = await Promise.all([
      course.value?.courseId === id ? course.value : documentData(documentBase(id)),
      course.value?.courseId === id && documents.value.length
        ? { items: documents.value }
        : documentData(documentBase(id) + '/documents', { pageSize: 100 }),
      documentData(documentBase(id) + '/knowledge-chunks', {
        chapterId: chapterId.value || undefined,
        knowledgePointId: knowledgePointId.value || undefined,
        documentId: documentId.value || undefined,
        publishedOnly: publishedOnly.value ? true : undefined,
        status: publishedOnly.value ? 'APPROVED' : (status.value || undefined),
        qualityStatus: qualityStatus.value || undefined,
        keyword: keyword.value.trim() || undefined,
        page: number
      })
    ])
    if (request === requestNumber) {
      course.value = selected
      documents.value = docPage.items
      page.value = chunkPage
    }
  } catch (error) {
    if (request === requestNumber) errorMessage.value = documentError(error)
  } finally {
    if (request === requestNumber) loading.value = false
  }
}

/** 切换课程时重置筛选条件并刷新切片与检索测试上下文。 */
function resetForCourse() {
  requestNumber += 1
  course.value = undefined
  documents.value = []
  chapterId.value = ''
  knowledgePointId.value = ''
  documentId.value = ''
  status.value = ''
  qualityStatus.value = ''
  keyword.value = ''
  publishedOnly.value = true
  page.value = { items: [], page: 1, pageSize: 20, total: 0 }
  errorMessage.value = ''
  loading.value = false
  if (courseId.value) {
    adminCtx.setSelectedCourseId(courseId.value)
    void load(1)
  }
}

/** 一键清空切片多维筛选并恢复仅看已发布切片。 */
function resetFilters() {
  chapterId.value = ''
  knowledgePointId.value = ''
  documentId.value = ''
  status.value = ''
  qualityStatus.value = ''
  keyword.value = ''
  publishedOnly.value = true
  void load(1)
}

/** 切换章节时清理不匹配的知识点筛选。 */
function handleChapterChange() {
  if (knowledgePointId.value && !knowledgePoints.value.some(item => item.knowledgePointId === knowledgePointId.value)) {
    knowledgePointId.value = ''
  }
}

/** 计算切片展示状态文案。 */
function statusLabel(row) {
  return row.enabled ? (reviewLabels[row.reviewStatus] || row.reviewStatus) : reviewLabels.DISABLED
}

/** 返回质检等级标签颜色。 */
function qualityTone(level) {
  if (level === 'ERROR') return 'danger'
  if (level === 'WARNING') return 'warning'
  return 'success'
}

/** 跳转到对应资料版本的切片左右对照质检工作台。 */
function openVersionChunks(row) {
  void router.push({
    name: 'admin-chunks',
    params: { courseId: row.courseId, documentId: row.documentId, versionId: row.versionId }
  })
}

watch(courseId, resetForCourse, { immediate: true })
</script>

<template>
  <div class="kb-page">
    <header class="cm-topbar">
      <div class="cm-topbar-left">
        <div>
          <h1 class="cm-topbar-title">知识库管理与检索测试</h1>
          <p class="cm-topbar-sub">
            {{ course ? `当前课程：《${course.title}》` : '请在左侧选择管理课程' }}
          </p>
        </div>
      </div>

      <el-segmented
        v-if="courseId"
        v-model="activeTab"
        :options="[
          { label: '跨资料知识切片', value: 'chunks' },
          { label: '四阶段混合检索测试', value: 'retrieval-test' }
        ]"
      />
    </header>

    <div class="cm-page-body">
      <el-alert v-if="errorMessage" type="error" :title="errorMessage" :closable="false" show-icon>
        <template #default><el-button link type="primary" @click="load(page.page)">重试</el-button></template>
      </el-alert>

      <div v-else-if="!courseId" class="cm-card">
        <el-empty description="请在左侧边栏选择课程以管理切片或执行检索测试" />
      </div>

      <section v-else-if="activeTab === 'chunks'" class="cm-card">
        <form v-if="course" class="filters" aria-label="知识库切片筛选" @submit.prevent="load(1)">
          <el-select v-model="documentId" placeholder="全部资料" clearable>
            <el-option v-for="item in documents" :key="item.documentId" :label="item.candidate.title" :value="item.documentId" />
          </el-select>
          <el-select v-model="chapterId" placeholder="全部章节" clearable @change="handleChapterChange">
            <el-option v-for="item in course.chapters" :key="item.chapterId" :label="item.title" :value="item.chapterId" />
          </el-select>
          <el-select v-model="knowledgePointId" placeholder="全部知识点" clearable>
            <el-option v-for="item in knowledgePoints" :key="item.knowledgePointId" :label="item.title" :value="item.knowledgePointId" />
          </el-select>
          <el-select v-model="status" placeholder="全部状态" clearable :disabled="publishedOnly">
            <el-option v-for="(label, key) in reviewLabels" :key="key" :label="label" :value="key" />
          </el-select>
          <el-select v-model="qualityStatus" placeholder="全部质检" clearable>
            <el-option v-for="(label, key) in qualityLabels" :key="key" :label="label" :value="key" />
          </el-select>
          <el-input v-model="keyword" placeholder="标题或正文关键词" maxlength="128" clearable />
          <div class="filter-actions">
            <el-switch
              v-model="publishedOnly"
              inline-prompt
              active-text="仅已发布"
              inactive-text="含历史/停用"
              @change="load(1)"
            />
            <el-button type="primary" native-type="submit">查询</el-button>
            <el-button @click="resetFilters">重置</el-button>
          </div>
        </form>

        <div v-loading="loading">
          <el-table v-if="page.items.length" :data="page.items" row-key="chunkId" border>
            <el-table-column prop="title" label="切片标题" min-width="180" show-overflow-tooltip />
            <el-table-column label="类型" width="72">
              <template #default="{ row }">
                <span class="kind-plain">{{ kindLabels[row.kind] || row.kind }}</span>
              </template>
            </el-table-column>
            <el-table-column label="来源页" width="104">
              <template #default="{ row }">
                P{{ row.pdfPageFrom }}<span v-if="row.pdfPageTo !== row.pdfPageFrom">-{{ row.pdfPageTo }}</span>
              </template>
            </el-table-column>
            <el-table-column label="审核状态" width="96">
              <template #default="{ row }">{{ statusLabel(row) }}</template>
            </el-table-column>
            <el-table-column label="自动质检" width="104">
              <template #default="{ row }">
                <span :class="['cm-dot-badge', row.qualityStatus === 'ERROR' ? 'danger' : (row.qualityStatus === 'WARNING' ? 'warning' : 'success')]">
                  <i />{{ qualityLabels[row.qualityStatus] || row.qualityStatus || '正常' }}
                </span>
              </template>
            </el-table-column>
            <el-table-column label="正文摘要" min-width="240" show-overflow-tooltip>
              <template #default="{ row }">{{ row.content }}</template>
            </el-table-column>
            <el-table-column label="操作" width="175" fixed="right">
              <template #default="{ row }">
                <div class="kb-ops">
                  <el-button link type="primary" @click="activeChunk = row">查看全文</el-button>
                  <el-button link type="primary" @click="openVersionChunks(row)">版本校对</el-button>
                </div>
              </template>
            </el-table-column>
          </el-table>
          <el-empty v-else-if="!loading" description="当前筛选条件下暂无切片" />
        </div>

        <div v-if="page.total > page.pageSize" class="pager">
          <el-pagination
            background
            layout="total, prev, pager, next, jumper"
            :total="page.total"
            :current-page="page.page"
            :page-size="page.pageSize"
            @current-change="load"
          />
        </div>
      </section>

      <section v-else class="cm-card">
        <RetrievalTestPanel v-if="course" :course-id="courseId" :chapters="course.chapters || []" />
      </section>
    </div>

    <el-dialog :model-value="Boolean(activeChunk)" title="切片详情" width="min(92vw, 680px)" @close="activeChunk = null">
      <template v-if="activeChunk">
        <p class="meta">
          类型：{{ kindLabels[activeChunk.kind] || activeChunk.kind }} ｜ PDF 页序：{{ activeChunk.pdfPageFrom }}–{{ activeChunk.pdfPageTo }}
          ｜ 状态：{{ statusLabel(activeChunk) }} ｜ 修订号：{{ activeChunk.revision }}
        </p>
        <h3 style="margin: 0 0 8px;">{{ activeChunk.title || '无标题切片' }}</h3>
        <pre class="chunk-body">{{ activeChunk.content }}</pre>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.filters {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(148px, 1fr));
  gap: 10px;
  align-items: center;
  margin-bottom: 14px;
}

.filter-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.kb-ops {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  white-space: nowrap;
}

.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 14px;
}

.meta {
  margin: 0 0 10px;
  color: var(--cm-muted);
  font-size: 13px;
}

.chunk-body {
  white-space: pre-wrap;
  word-break: break-word;
  background: var(--cm-surface-soft);
  border: 1px solid var(--cm-border);
  padding: 12px 14px;
  border-radius: 9px;
  margin: 0;
  font-family: inherit;
  line-height: 1.65;
}
</style>
