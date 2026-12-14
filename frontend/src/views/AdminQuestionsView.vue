<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Upload } from '@element-plus/icons-vue'
import http from '../api/http'
import {
  adminAssetUrl,
  availabilityLabels,
  difficultyLabels,
  formatDateTime,
  questionError,
  reviewLabels
} from '../api/questions'
import { useAdminContextStore } from '../stores/adminContext'
import QuestionEditorDialog from '../components/questions/QuestionEditorDialog.vue'
import QuestionCsvImportDialog from '../components/questions/QuestionCsvImportDialog.vue'

const route = useRoute()
const adminCtx = useAdminContextStore()

const courseTitle = ref('')
const chapters = ref([])
const items = ref([])
const total = ref(0)
const loading = ref(false)
const actionBusy = ref('')
const tableRef = ref(null)
const selectedRows = ref([])
const batchBusy = ref(false)
const batchProgress = ref({ done: 0, total: 0, label: '' })

const filters = reactive({
  chapterId: '',
  knowledgePointId: '',
  difficulty: '',
  reviewStatus: '',
  availabilityStatus: '',
  keyword: '',
  page: 1,
  pageSize: 20
})

const editorState = ref(null)
const csvDialogOpen = ref(false)
const detailItem = ref(null)
const previewImageUrl = ref('')
let outlineSeq = 0
let listSeq = 0

const courseId = computed(() => {
  if (typeof route.query.courseId === 'string' && route.query.courseId) return route.query.courseId
  return adminCtx.selectedCourseId || ''
})

const availablePoints = computed(() => {
  if (!filters.chapterId) return chapters.value.flatMap(c => c.knowledgePoints || [])
  const ch = chapters.value.find(c => String(c.chapterId) === String(filters.chapterId))
  return ch?.knowledgePoints || []
})

/** 加载当前所选课程的章节与知识点目录（忽略切课前的过期响应）。 */
async function loadOutline() {
  if (!courseId.value) return
  const seq = ++outlineSeq
  try {
    const { data } = await http.get(`/admin/courses/${courseId.value}`)
    if (seq !== outlineSeq) return
    courseTitle.value = data.data.title || ''
    chapters.value = data.data.chapters || []
  } catch {
    if (seq === outlineSeq) chapters.value = []
  }
}

/** 清空当前表格已勾选题目行。 */
function clearBatchSelection() {
  selectedRows.value = []
  tableRef.value?.clearSelection?.()
}

/** 按当前全局课程与筛选条件分页加载正式题库（忽略过期请求响应）。 */
async function loadQuestions() {
  if (!courseId.value) return
  const seq = ++listSeq
  loading.value = true
  try {
    const params = {
      page: filters.page,
      pageSize: filters.pageSize,
      ...(filters.chapterId ? { chapterId: filters.chapterId } : {}),
      ...(filters.knowledgePointId ? { knowledgePointId: filters.knowledgePointId } : {}),
      ...(filters.difficulty ? { difficulty: filters.difficulty } : {}),
      ...(filters.reviewStatus ? { reviewStatus: filters.reviewStatus } : {}),
      ...(filters.availabilityStatus ? { availabilityStatus: filters.availabilityStatus } : {}),
      ...(filters.keyword.trim() ? { keyword: filters.keyword.trim() } : {})
    }
    const { data } = await http.get(`/admin/courses/${courseId.value}/questions`, { params })
    if (seq !== listSeq) return
    items.value = data.data.items || []
    total.value = data.data.total || 0
    clearBatchSelection()
  } catch (err) {
    if (seq === listSeq) ElMessage.error(questionError(err, '加载题目列表失败'))
  } finally {
    if (seq === listSeq) loading.value = false
  }
}

watch(
  courseId,
  async next => {
    if (!next) return
    adminCtx.setSelectedCourseId(next)
    filters.chapterId = ''
    filters.knowledgePointId = ''
    filters.page = 1
    clearBatchSelection()
    await loadOutline()
    await loadQuestions()
  },
  { immediate: true }
)

/** 打开单道题目预览抽屉，展示题干、选项、解析配图与授权信息。 */
async function openDetail(row) {
  try {
    const { data } = await http.get(`/admin/courses/${courseId.value}/questions/${row.questionId}`)
    detailItem.value = data.data
  } catch (err) {
    ElMessage.error(questionError(err, '读取题目详情失败'))
  }
}

/** 提交题目草稿审核。 */
async function submitReview(row) {
  actionBusy.value = row.questionId
  try {
    await http.post(
      `/admin/courses/${courseId.value}/questions/${row.questionId}/versions/${row.versionId}/submit-review`,
      { expectedRevision: row.revision },
      { headers: { 'Idempotency-Key': crypto.randomUUID() } }
    )
    ElMessage.success('已提交审核')
    await loadQuestions()
  } catch (err) {
    ElMessage.error(questionError(err, '提交审核失败'))
  } finally {
    actionBusy.value = ''
  }
}

/** 执行题目审核通过或退回操作。 */
async function reviewQuestion(row, decision) {
  let reason = ''
  if (decision === 'RETURN') {
    try {
      const res = await ElMessageBox.prompt('请输入退回修正原因', '退回题目', {
        confirmButtonText: '确认退回',
        cancelButtonText: '取消',
        inputPattern: /\S+/,
        inputErrorMessage: '请填写原因'
      })
      reason = res.value
    } catch {
      return
    }
  }
  actionBusy.value = row.questionId
  try {
    await http.post(
      `/admin/courses/${courseId.value}/questions/${row.questionId}/versions/${row.versionId}/review`,
      { decision, reason: reason || undefined, expectedRevision: row.revision },
      { headers: { 'Idempotency-Key': crypto.randomUUID() } }
    )
    ElMessage.success(decision === 'APPROVE' ? '审核已通过' : '已退回草稿')
    await loadQuestions()
  } catch (err) {
    ElMessage.error(questionError(err, '审核操作失败'))
  } finally {
    actionBusy.value = ''
  }
}

/** 发布已审核通过的题目版本至学生正式练习范围。 */
async function publishQuestion(row) {
  actionBusy.value = row.questionId
  try {
    await http.post(
      `/admin/courses/${courseId.value}/questions/${row.questionId}/publish`,
      { versionId: row.versionId, expectedRevision: row.revision },
      { headers: { 'Idempotency-Key': crypto.randomUUID() } }
    )
    ElMessage.success('题目已发布至正式练习')
    await loadQuestions()
  } catch (err) {
    ElMessage.error(questionError(err, '发布题目失败'))
  } finally {
    actionBusy.value = ''
  }
}

/** 下架正式题目，立即退出学生新练习但保留历史答题记录。 */
async function unpublishQuestion(row) {
  try {
    await ElMessageBox.confirm('下架后该题将立即退出学生新练习范围，既有答题和错题历史保留。确定下架？', '下架题目', {
      type: 'warning',
      confirmButtonText: '确认下架',
      cancelButtonText: '取消'
    })
  } catch {
    return
  }
  actionBusy.value = row.questionId
  try {
    await http.post(
      `/admin/courses/${courseId.value}/questions/${row.questionId}/unpublish`,
      { expectedRevision: row.revision },
      { headers: { 'Idempotency-Key': crypto.randomUUID() } }
    )
    ElMessage.success('题目已下架')
    await loadQuestions()
  } catch (err) {
    ElMessage.error(questionError(err, '下架失败'))
  } finally {
    actionBusy.value = ''
  }
}

/** 批量顺序执行题库审核、发布或下架操作并展示完成进度。 */
async function runBatchAction(type) {
  if (batchBusy.value || !selectedRows.value.length) return
  const actionMeta = {
    'submit-review': {
      label: '批量提审',
      filter: r => r.reviewStatus === 'DRAFT' || r.reviewStatus === 'RETURNED',
      confirm: count => `将为符合条件的 ${count} 道草稿/退回题目依次提交审核，是否继续？`,
      exec: r => http.post(
        `/admin/courses/${courseId.value}/questions/${r.questionId}/versions/${r.versionId}/submit-review`,
        { expectedRevision: r.revision },
        { headers: { 'Idempotency-Key': crypto.randomUUID() } }
      )
    },
    approve: {
      label: '批量通过',
      filter: r => r.reviewStatus !== 'APPROVED' && r.currentVersionId !== r.versionId,
      confirm: count => `将为符合条件的 ${count} 道待审核题目依次审核通过，是否继续？`,
      exec: r => http.post(
        `/admin/courses/${courseId.value}/questions/${r.questionId}/versions/${r.versionId}/review`,
        { decision: 'APPROVE', expectedRevision: r.revision },
        { headers: { 'Idempotency-Key': crypto.randomUUID() } }
      )
    },
    publish: {
      label: '批量发布',
      filter: r => r.reviewStatus === 'APPROVED' && (r.availabilityStatus !== 'PUBLISHED' || r.currentVersionId !== r.versionId),
      confirm: count => `将为符合条件的 ${count} 道已通过审核题目发布至学生正式练习范围，是否继续？`,
      exec: r => http.post(
        `/admin/courses/${courseId.value}/questions/${r.questionId}/publish`,
        { versionId: r.versionId, expectedRevision: r.revision },
        { headers: { 'Idempotency-Key': crypto.randomUUID() } }
      )
    },
    unpublish: {
      label: '批量下架',
      filter: r => r.availabilityStatus === 'PUBLISHED',
      confirm: count => `将下架选中的 ${count} 道已发布题目，下架后退出新练习并保留既有答题与错题历史，是否继续？`,
      exec: r => http.post(
        `/admin/courses/${courseId.value}/questions/${r.questionId}/unpublish`,
        { expectedRevision: r.revision },
        { headers: { 'Idempotency-Key': crypto.randomUUID() } }
      )
    }
  }[type]

  if (!actionMeta) return
  const eligible = selectedRows.value.filter(actionMeta.filter)
  if (!eligible.length) {
    ElMessage.warning(`当前已选题目中没有符合「${actionMeta.label}」前置条件的记录`)
    return
  }

  try {
    await ElMessageBox.confirm(actionMeta.confirm(eligible.length), actionMeta.label, {
      type: type === 'unpublish' ? 'warning' : 'info',
      confirmButtonText: '确认执行',
      cancelButtonText: '取消'
    })
  } catch {
    return
  }

  batchBusy.value = true
  batchProgress.value = { done: 0, total: eligible.length, label: actionMeta.label }
  let succeeded = 0
  let failed = 0
  try {
    for (const row of eligible) {
      try {
        await actionMeta.exec(row)
        succeeded += 1
      } catch {
        failed += 1
      } finally {
        batchProgress.value.done += 1
      }
    }
    if (failed === 0) {
      ElMessage.success(`${actionMeta.label}完成：成功处理 ${succeeded} 道题目`)
    } else {
      ElMessage.warning(`${actionMeta.label}完成：成功 ${succeeded} 道，失败 ${failed} 道`)
    }
    clearBatchSelection()
    await loadQuestions()
  } finally {
    batchBusy.value = false
  }
}
</script>

<template>
  <div class="questions-page">
    <header class="cm-topbar">
      <div class="cm-topbar-left">
        <div>
          <h1 class="cm-topbar-title">结构化正式题库管理</h1>
          <p class="cm-topbar-sub">
            {{ courseTitle ? `当前课程：《${courseTitle}》` : '请在左侧选择管理课程' }}
          </p>
        </div>
      </div>

      <div class="head-actions">
        <el-button :icon="Upload" :disabled="!courseId" @click="csvDialogOpen = true">CSV 批量预检导入</el-button>
        <el-button type="primary" :icon="Plus" :disabled="!courseId" @click="editorState = { mode: 'create', editing: null }">
          新增带图单选题
        </el-button>
      </div>
    </header>

    <div class="cm-page-body">
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="数据边界说明：正式题库及题目静态配图与知识库严格分离，绝不写入 Chroma 向量库或 BM25 语料。"
      />

      <div v-if="!courseId" class="cm-card">
        <el-empty description="请在左侧边栏选择要管理的课程" />
      </div>

      <section v-else class="cm-card">
        <div class="filter-bar">
          <el-select
            v-model="filters.chapterId"
            clearable
            size="small"
            placeholder="按章节筛选"
            style="width: 165px;"
            @change="() => { filters.knowledgePointId = ''; filters.page = 1; loadQuestions() }"
          >
            <el-option v-for="ch in chapters" :key="ch.chapterId" :label="ch.title" :value="String(ch.chapterId)" />
          </el-select>
          <el-select
            v-model="filters.knowledgePointId"
            clearable
            size="small"
            placeholder="按知识点筛选"
            style="width: 165px;"
            @change="() => { filters.page = 1; loadQuestions() }"
          >
            <el-option v-for="pt in availablePoints" :key="pt.knowledgePointId" :label="pt.title" :value="String(pt.knowledgePointId)" />
          </el-select>
          <el-select
            v-model="filters.difficulty"
            clearable
            size="small"
            placeholder="难度"
            style="width: 105px;"
            @change="() => { filters.page = 1; loadQuestions() }"
          >
            <el-option label="基础" value="EASY" />
            <el-option label="中等" value="MEDIUM" />
            <el-option label="较难" value="HARD" />
          </el-select>
          <el-select
            v-model="filters.reviewStatus"
            clearable
            size="small"
            placeholder="审核状态"
            style="width: 118px;"
            @change="() => { filters.page = 1; loadQuestions() }"
          >
            <el-option label="草稿" value="DRAFT" />
            <el-option label="待审核" value="PENDING_REVIEW" />
            <el-option label="审核通过" value="APPROVED" />
            <el-option label="已退回" value="RETURNED" />
          </el-select>
          <el-select
            v-model="filters.availabilityStatus"
            clearable
            size="small"
            placeholder="发布状态"
            style="width: 118px;"
            @change="() => { filters.page = 1; loadQuestions() }"
          >
            <el-option label="未发布" value="UNPUBLISHED" />
            <el-option label="已发布" value="PUBLISHED" />
            <el-option label="已下架" value="DISABLED" />
          </el-select>
          <el-input
            v-model="filters.keyword"
            clearable
            size="small"
            placeholder="搜索题干关键词"
            style="width: 180px;"
            @keyup.enter="() => { filters.page = 1; loadQuestions() }"
            @clear="() => { filters.page = 1; loadQuestions() }"
          />
          <el-button size="small" type="primary" @click="() => { filters.page = 1; loadQuestions() }">查询</el-button>
        </div>

        <div v-if="selectedRows.length" class="batch-bar">
          <div class="batch-info">
            <strong>已选 {{ selectedRows.length }} 道题</strong>
            <span v-if="batchBusy" class="batch-progress">
              正在{{ batchProgress.label }}（{{ batchProgress.done }}/{{ batchProgress.total }}）
            </span>
          </div>
          <div class="batch-actions">
            <el-button size="small" type="warning" plain :disabled="batchBusy" @click="runBatchAction('submit-review')">批量提审</el-button>
            <el-button size="small" type="primary" plain :disabled="batchBusy" @click="runBatchAction('approve')">批量通过</el-button>
            <el-button size="small" type="success" :disabled="batchBusy" @click="runBatchAction('publish')">批量发布</el-button>
            <el-button size="small" type="danger" plain :disabled="batchBusy" @click="runBatchAction('unpublish')">批量下架</el-button>
            <el-button size="small" text :disabled="batchBusy" @click="clearBatchSelection">清空选择</el-button>
          </div>
        </div>

        <el-table
          ref="tableRef"
          v-loading="loading"
          :data="items"
          row-key="questionId"
          border
          empty-text="当前筛选条件下暂无题目，点击右上角新增或 CSV 导入"
          @selection-change="rows => (selectedRows = rows)"
        >
          <el-table-column type="selection" width="46" />
          <el-table-column label="题干摘要与目录" min-width="270">
            <template #default="{ row }">
              <div class="stem-cell">
                <span class="stem-text">{{ row.stem }}</span>
                <span
                  v-if="(row.stemImages?.length || 0) + (row.explanationImages?.length || 0) > 0 || row.options?.some(o => o.imageAssetId)"
                  class="cm-dot-badge primary"
                >
                  <i />含图
                </span>
              </div>
              <div class="meta-line">
                <span>#{{ row.questionId }} · v{{ row.versionNo }}</span>
                <span>{{ row.chapterTitle }} / {{ row.knowledgePointTitle }}</span>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="难度" width="76">
            <template #default="{ row }">
              <span class="diff-plain">{{ difficultyLabels[row.difficulty]?.label }}</span>
            </template>
          </el-table-column>
          <el-table-column label="审核状态" width="104">
            <template #default="{ row }">
              <span :class="['cm-dot-badge', row.reviewStatus === 'APPROVED' ? 'success' : (row.reviewStatus === 'RETURNED' ? 'danger' : (row.reviewStatus === 'PENDING_REVIEW' ? 'warning' : 'muted'))]">
                <i />{{ reviewLabels[row.reviewStatus]?.label }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="发布状态" width="96">
            <template #default="{ row }">
              <span :class="['cm-dot-badge', row.availabilityStatus === 'PUBLISHED' ? 'primary' : (row.availabilityStatus === 'DISABLED' ? 'danger' : 'muted')]">
                <i />{{ availabilityLabels[row.availabilityStatus]?.label }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="更新时间" width="160">
            <template #default="{ row }">{{ formatDateTime(row.updatedAt) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="270" fixed="right">
            <template #default="{ row }">
              <div class="ops">
                <el-button link type="primary" @click="openDetail(row)">预览</el-button>
                <el-button v-if="row.currentVersionId !== row.versionId" link type="primary" @click="editorState = { mode: 'edit', editing: row }">
                  编辑
                </el-button>
                <el-button v-else link type="primary" @click="editorState = { mode: 'new-version', editing: row }">
                  新建修订版
                </el-button>
                <el-button v-if="row.reviewStatus === 'DRAFT' || row.reviewStatus === 'RETURNED'" link type="warning" :loading="actionBusy === row.questionId" @click="submitReview(row)">
                  提审
                </el-button>
                <el-button v-if="row.reviewStatus !== 'APPROVED' && row.currentVersionId !== row.versionId" link type="success" :loading="actionBusy === row.questionId" @click="reviewQuestion(row, 'APPROVE')">
                  通过
                </el-button>
                <el-button v-if="row.reviewStatus === 'PENDING_REVIEW'" link type="danger" :loading="actionBusy === row.questionId" @click="reviewQuestion(row, 'RETURN')">
                  退回
                </el-button>
                <el-button v-if="row.reviewStatus === 'APPROVED' && (row.availabilityStatus !== 'PUBLISHED' || row.currentVersionId !== row.versionId)" link type="success" :loading="actionBusy === row.questionId" @click="publishQuestion(row)">
                  发布
                </el-button>
                <el-button v-if="row.availabilityStatus === 'PUBLISHED'" link type="danger" :loading="actionBusy === row.questionId" @click="unpublishQuestion(row)">
                  下架
                </el-button>
              </div>
            </template>
          </el-table-column>
        </el-table>

        <div v-if="total > filters.pageSize" class="pager">
          <el-pagination
            background
            layout="total, prev, pager, next, jumper"
            :total="total"
            :page-size="filters.pageSize"
            v-model:current-page="filters.page"
            @current-change="loadQuestions"
          />
        </div>
      </section>
    </div>

    <QuestionEditorDialog
      v-if="editorState"
      :course-id="courseId"
      :chapters="chapters"
      :mode="editorState.mode"
      :editing="editorState.editing"
      @close="editorState = null"
      @saved="loadQuestions"
    />

    <QuestionCsvImportDialog
      v-if="csvDialogOpen"
      :course-id="courseId"
      @close="csvDialogOpen = false"
      @imported="loadQuestions"
    />

    <el-drawer
      v-if="detailItem"
      :model-value="true"
      :title="`题目 #${detailItem.questionId}（v${detailItem.versionNo}）`"
      size="min(92vw, 580px)"
      @close="detailItem = null"
    >
      <div class="drawer-body">
        <div class="tags">
          <el-tag size="small">{{ detailItem.chapterTitle }} / {{ detailItem.knowledgePointTitle }}</el-tag>
          <el-tag size="small" :type="difficultyLabels[detailItem.difficulty]?.tone">{{ difficultyLabels[detailItem.difficulty]?.label }}</el-tag>
          <el-tag size="small" :type="availabilityLabels[detailItem.availabilityStatus]?.tone">
            {{ availabilityLabels[detailItem.availabilityStatus]?.label }}
          </el-tag>
        </div>
        <h3>题干</h3>
        <p class="pre">{{ detailItem.stem }}</p>
        <div v-if="detailItem.stemImages?.length" class="img-strip">
          <img
            v-for="img in detailItem.stemImages"
            :key="img.assetId"
            :src="adminAssetUrl(courseId, img.assetId)"
            :alt="img.altText || '题干配图'"
            @click="previewImageUrl = adminAssetUrl(courseId, img.assetId)"
          />
        </div>
        <h3>选项</h3>
        <ul class="opt-preview">
          <li v-for="opt in detailItem.options" :key="opt.key" :class="{ correct: opt.key === detailItem.correctOptionKey }">
            <strong>{{ opt.key }}.</strong> {{ opt.text }}
            <img v-if="opt.imageAssetId" :src="adminAssetUrl(courseId, opt.imageAssetId)" @click="previewImageUrl = adminAssetUrl(courseId, opt.imageAssetId)" />
          </li>
        </ul>
        <h3>标准答案与解析</h3>
        <p><strong>正确答案：{{ detailItem.correctOptionKey }}</strong></p>
        <p class="pre">{{ detailItem.explanation }}</p>
        <div v-if="detailItem.explanationImages?.length" class="img-strip">
          <img
            v-for="img in detailItem.explanationImages"
            :key="img.assetId"
            :src="adminAssetUrl(courseId, img.assetId)"
            :alt="img.altText || '解析配图'"
            @click="previewImageUrl = adminAssetUrl(courseId, img.assetId)"
          />
        </div>
        <p class="meta-note">来源：{{ detailItem.sourceNote }} ｜ 授权：{{ detailItem.licenseNote }}</p>
      </div>
    </el-drawer>

    <el-dialog v-if="previewImageUrl" :model-value="true" title="题目配图预览" width="min(92vw, 760px)" @close="previewImageUrl = ''">
      <img :src="previewImageUrl" alt="题目大图" style="max-width: 100%; display: block; margin: 0 auto;" />
    </el-dialog>
  </div>
</template>

<style scoped>
.head-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.filter-bar {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  align-items: center;
  margin-bottom: 14px;
}

.batch-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 10px 14px;
  margin-bottom: 12px;
  border-radius: 8px;
  background: var(--cm-primary-soft);
  border: 1px solid var(--cm-primary-border);
}

.batch-info {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 13px;
  color: var(--cm-primary);
}

.batch-progress {
  font-size: 12.5px;
  color: var(--cm-ink-2);
}

.batch-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  align-items: center;
}

.stem-cell {
  display: flex;
  gap: 6px;
  align-items: flex-start;
}

.stem-text {
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  font-weight: 600;
}

.meta-line {
  display: flex;
  gap: 10px;
  margin-top: 4px;
  font-size: 12px;
  color: var(--cm-muted);
}

.ops {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 8px;
}

.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 14px;
}

.drawer-body {
  display: grid;
  gap: 10px;
}

.drawer-body h3 {
  margin: 6px 0 0;
  font-size: 14.5px;
}

.tags {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.pre {
  white-space: pre-wrap;
  margin: 0;
  line-height: 1.65;
}

.img-strip {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.img-strip img {
  max-width: 180px;
  max-height: 130px;
  border: 1px solid var(--cm-border);
  border-radius: 6px;
  cursor: zoom-in;
}

.opt-preview {
  margin: 0;
  padding: 0;
  list-style: none;
  display: grid;
  gap: 8px;
}

.opt-preview li {
  padding: 9px 11px;
  border: 1px solid var(--cm-border);
  border-radius: 8px;
  display: grid;
  gap: 6px;
}

.opt-preview li.correct {
  border-color: var(--cm-success);
  background: var(--cm-success-soft);
}

.opt-preview img {
  max-width: 160px;
  max-height: 110px;
  cursor: zoom-in;
}

.meta-note {
  font-size: 12px;
  color: var(--cm-muted);
}
</style>
