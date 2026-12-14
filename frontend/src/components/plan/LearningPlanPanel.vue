<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { MagicStick } from '@element-plus/icons-vue'
import http from '../../api/http'
import { formatDateTime, questionError } from '../../api/questions'
import { useAuthStore } from '../../stores/auth'

const auth = useAuthStore()

const props = defineProps({
  courseId: { type: String, required: true },
  readOnly: { type: Boolean, default: false }
})

const planStatuses = {
  SCHEDULED: { label: '待开始', tone: 'info' },
  ACTIVE: { label: '进行中', tone: 'primary' },
  COMPLETED: { label: '已完成', tone: 'success' },
  EXPIRED: { label: '已到期', tone: 'warning' }
}

const loadingPlans = ref(false)
const plans = ref([])
const selectedPlan = ref(null)
const loadingDetail = ref(false)
const completingTaskId = ref('')
let planListSeq = 0
let planDetailSeq = 0

/** 按本地时区格式化日期为 YYYY-MM-DD，避免北京时间 0–8 点使用 UTC 导致跨天偏差。 */
function formatLocalDate(d) {
  const year = d.getFullYear()
  const month = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${year}-${month}-${day}`
}

// 草案生成表单与预览状态
const todayStr = formatLocalDate(new Date())
const nextWeekStr = formatLocalDate(new Date(Date.now() + 6 * 86400 * 1000))
const draftForm = reactive({
  focus: '',
  startDate: todayStr,
  endDate: nextWeekStr,
  availableMinutesPerDay: auth.user?.dailyTargetMinutes || 45
})
const generating = ref(false)
const confirming = ref(false)
const draftResult = ref(null)

const activePlan = computed(() => plans.value.find(p => p.status === 'ACTIVE' || p.status === 'SCHEDULED'))

const focusPresets = [
  '链表与栈队列核心操作',
  '二叉树遍历与性质推导',
  '图的最短路径与拓扑排序',
  '排序与查找时间复杂度对比'
]

/** 将推荐复习主题快捷填入草案目标输入框。 */
function pickFocusPreset(preset) {
  draftForm.focus = preset
}

/** 加载当前课程的本人全部学习计划概况，并默认展开最新一份计划（带请求序号防覆盖）。 */
async function loadPlans(preferPlanId = '') {
  if (!props.courseId) return
  const seq = ++planListSeq
  loadingPlans.value = true
  try {
    const { data } = await http.get(`/me/courses/${props.courseId}/plans`, { params: { page: 1, pageSize: 50 } })
    if (seq !== planListSeq) return
    plans.value = data.data.items || []
    const targetId = preferPlanId || selectedPlan.value?.planId || plans.value[0]?.planId
    if (targetId && plans.value.some(p => p.planId === targetId)) {
      await loadPlanDetail(targetId)
    } else {
      selectedPlan.value = null
    }
  } catch (err) {
    if (seq === planListSeq) ElMessage.error(questionError(err, '加载学习计划失败'))
  } finally {
    if (seq === planListSeq) loadingPlans.value = false
  }
}

/** 读取单份学习计划详情及全部任务列表（带请求序号防覆盖）。 */
async function loadPlanDetail(planId) {
  const seq = ++planDetailSeq
  loadingDetail.value = true
  try {
    const { data } = await http.get(`/me/courses/${props.courseId}/plans/${planId}`)
    if (seq === planDetailSeq) selectedPlan.value = data.data
  } catch (err) {
    if (seq === planDetailSeq) ElMessage.error(questionError(err, '读取计划详情失败'))
  } finally {
    if (seq === planDetailSeq) loadingDetail.value = false
  }
}

/** 请求 AI 生成当前课程的个性化学习计划草案（已有有效计划时也允许预览，不落库）。 */
async function generateDraft() {
  if (props.readOnly || generating.value) return
  generating.value = true
  draftResult.value = null
  try {
    const { data } = await http.post(
      `/me/courses/${props.courseId}/plan-drafts`,
      {
        focus: draftForm.focus.trim() || undefined,
        startDate: draftForm.startDate || undefined,
        endDate: draftForm.endDate || undefined,
        availableMinutesPerDay: draftForm.availableMinutesPerDay
      },
      { headers: { 'Idempotency-Key': crypto.randomUUID() }, timeout: 60000 }
    )
    draftResult.value = data.data
    if (!data.data.draft) {
      ElMessage.warning(data.data.message || '未能生成计划草案，请调整条件后重试')
    } else {
      ElMessage.success('已生成个性化学习计划草案，请预览核对后点击确认保存')
    }
  } catch (err) {
    ElMessage.error(questionError(err, '生成学习计划草案失败'))
  } finally {
    generating.value = false
  }
}

/** 使用服务端签名的 draftToken 与 confirmationKey 独立确认并持久化正式计划。 */
async function confirmDraft() {
  if (!draftResult.value?.draft || !draftResult.value?.draftToken || confirming.value) return
  confirming.value = true
  try {
    const { data } = await http.post(
      `/me/courses/${props.courseId}/plans`,
      { draft: draftResult.value.draft, draftToken: draftResult.value.draftToken },
      { headers: { 'Idempotency-Key': draftResult.value.confirmationKey } }
    )
    ElMessage.success('学习计划已正式保存并生效！')
    draftResult.value = null
    await loadPlans(data.data.planId)
  } catch (err) {
    const problem = err?.response?.data
    if (problem?.code === 'ACTIVE_PLAN_EXISTS') {
      ElMessage.warning(problem.detail || '当前课程已有有效计划，请先完成或等待到期后再保存新计划。')
    } else {
      ElMessage.error(questionError(err, '保存学习计划失败'))
    }
  } finally {
    confirming.value = false
  }
}

/** 标记单条学习任务为已完成，最后一条完成时自动完成计划并释放该课名额。 */
async function completeTask(task) {
  if (props.readOnly || task.status === 'COMPLETED' || !selectedPlan.value) return
  completingTaskId.value = task.taskId
  try {
    const { data } = await http.patch(
      `/me/courses/${props.courseId}/plans/${selectedPlan.value.planId}/tasks/${task.taskId}`,
      { status: 'COMPLETED' },
      { headers: { 'Idempotency-Key': crypto.randomUUID() } }
    )
    ElMessage.success(
      data.data.planStatus === 'COMPLETED'
        ? '全部任务已完成，本计划已标记完成，现在可以保存新的学习计划！'
        : '任务已完成，计划进度已更新'
    )
    await loadPlans(selectedPlan.value.planId)
  } catch (err) {
    ElMessage.error(questionError(err, '更新任务状态失败'))
  } finally {
    completingTaskId.value = ''
  }
}

watch(() => props.courseId, () => {
  draftResult.value = null
  selectedPlan.value = null
  void loadPlans()
}, { immediate: true })
</script>

<template>
  <section class="plan-panel">
    <el-alert
      v-if="readOnly"
      type="warning"
      :closable="false"
      show-icon
      title="当前课程已下架，已保存的学习计划及任务进度仅支持只读回看，无法生成新草案或修改任务状态。"
    />

    <!-- AI 草案生成区 -->
    <section v-if="!readOnly" class="cm-card draft-box">
      <div class="box-head">
        <div>
          <h3 class="cm-section-title">生成个性化学习计划草案</h3>
        </div>
        <span v-if="activePlan" class="cm-dot-badge warning">
          <i />已有有效计划（{{ planStatuses[activePlan.status]?.label }}）：仍可预览新草案，完成或到期后方可保存
        </span>
      </div>

      <div class="form-row">
        <el-input
          v-model="draftForm.focus"
          placeholder="可选：复习重点（如：重点突破单链表逆置与循环队列判空满）"
          style="flex: 2; min-width: 240px;"
        />
        <el-date-picker v-model="draftForm.startDate" type="date" value-format="YYYY-MM-DD" placeholder="开始日期" style="width: 142px;" />
        <el-date-picker v-model="draftForm.endDate" type="date" value-format="YYYY-MM-DD" placeholder="结束日期" style="width: 142px;" />
        <div class="minutes-field">
          <el-input-number v-model="draftForm.availableMinutesPerDay" :min="15" :max="240" :step="15" style="width: 122px;" />
          <span class="unit">分钟/天</span>
        </div>
        <el-button type="primary" :icon="MagicStick" :loading="generating" @click="generateDraft">AI 生成计划草案</el-button>
      </div>

      <!-- 待确认草案预览卡片 -->
      <div v-if="draftResult?.draft" class="draft-preview">
        <header class="preview-head">
          <div>
            <span class="cm-dot-badge warning"><i />待确认草案（尚未落库）</span>
            <h4 class="draft-title">{{ draftResult.draft.title }}</h4>
            <p class="meta">
              周期：{{ draftResult.draft.startDate }} 至 {{ draftResult.draft.endDate }}
              <span v-if="draftResult.draft.basis">
                · 依据：{{ draftResult.draft.basis.type === 'LEARNING_STATS' ? `个人学习统计（${draftResult.draft.basis.validAttempts} 次作答）` : '课程目录与学习目标' }}
              </span>
            </p>
            <p v-if="draftResult.message" class="note">{{ draftResult.message }}</p>
          </div>
          <div class="preview-actions">
            <el-button @click="draftResult = null">取消预览</el-button>
            <el-button type="success" :loading="confirming" @click="confirmDraft">独立确认并保存计划</el-button>
          </div>
        </header>

        <el-table :data="draftResult.draft.tasks" size="small" border>
          <el-table-column prop="scheduledDate" label="安排日期" width="115" />
          <el-table-column prop="title" label="学习任务" min-width="240" />
          <el-table-column label="关联知识点" width="145">
            <template #default="{ row }">{{ row.knowledgePointTitle || '综合复习' }}</template>
          </el-table-column>
          <el-table-column label="预计时长" width="96">
            <template #default="{ row }">{{ row.estimatedMinutes }} 分钟</template>
          </el-table-column>
        </el-table>
      </div>
    </section>

    <!-- 零计划空态合并为单一新中式三步引导卡片 -->
    <section v-if="!loadingPlans && !plans.length && !draftResult?.draft" class="cm-card plan-guide-card" v-loading="loadingPlans">
      <div class="guide-head">
        <span class="guide-seal">计</span>
        <div>
          <h3 class="cm-section-title">开启你的本课个性化学习计划</h3>
        </div>
      </div>

      <ol class="guide-steps">
        <li>
          <strong>1. 设定复习重点与每日投入</strong>
          <span>选择复习日期范围与每日学习时长，或点选下方常见复习主题快速填入。</span>
        </li>
        <li>
          <strong>2. AI 结合学情生成草案</strong>
          <span>智能体按当前课程作答统计与错题记录编排逐日任务，生成阶段不会直接落库。</span>
        </li>
        <li>
          <strong>3. 独立确认保存并打卡</strong>
          <span>预览满意后点击“独立确认并保存计划”，即可在此按日打卡并推进完成度。</span>
        </li>
      </ol>

      <div v-if="!readOnly" class="preset-row">
        <span class="preset-label">常用焦点：</span>
        <button
          v-for="preset in focusPresets"
          :key="preset"
          type="button"
          class="preset-chip"
          @click="pickFocusPreset(preset)"
        >
          {{ preset }}
        </button>
      </div>
    </section>

    <!-- 已保存计划与逐日打卡区 -->
    <section v-else class="saved-grid" v-loading="loadingPlans">
      <aside class="cm-card plan-list">
        <h3 class="cm-section-title" style="font-size: 14.5px;">已保存计划（{{ plans.length }}）</h3>
        <el-empty v-if="!loadingPlans && !plans.length" :image-size="48" description="尚未保存学习计划" />
        <button
          v-for="p in plans"
          :key="p.planId"
          type="button"
          :class="['plan-item', { active: selectedPlan?.planId === p.planId }]"
          @click="loadPlanDetail(p.planId)"
        >
          <div class="pi-top">
            <strong>{{ p.title }}</strong>
            <span :class="['cm-dot-badge', p.status === 'COMPLETED' ? 'success' : (p.status === 'ACTIVE' ? 'primary' : 'muted')]">
              <i />{{ planStatuses[p.status]?.label }}
            </span>
          </div>
          <span class="pi-meta">{{ p.startDate }} ~ {{ p.endDate }} · 进度 {{ p.completedTasks }}/{{ p.totalTasks }}</span>
        </button>
      </aside>

      <div class="cm-card plan-detail" v-loading="loadingDetail">
        <el-empty v-if="!selectedPlan" description="选择左侧计划查看任务明细，或在上方生成你的第一份学习计划" />
        <template v-else>
          <header class="detail-head">
            <div>
              <h3 class="cm-section-title">{{ selectedPlan.title }}</h3>
              <p class="meta">
                周期：{{ selectedPlan.startDate }} 至 {{ selectedPlan.endDate }} ·
                确认时间：{{ formatDateTime(selectedPlan.confirmedAt) }}
              </p>
            </div>
            <span :class="['cm-dot-badge', selectedPlan.status === 'COMPLETED' ? 'success' : (selectedPlan.status === 'ACTIVE' ? 'primary' : 'muted')]">
              <i />{{ planStatuses[selectedPlan.status]?.label }}
            </span>
          </header>

          <el-progress
            :percentage="selectedPlan.totalTasks ? Math.round((selectedPlan.completedTasks / selectedPlan.totalTasks) * 100) : 0"
            :status="selectedPlan.status === 'COMPLETED' ? 'success' : ''"
            style="margin-bottom: 14px;"
          />

          <el-table :data="selectedPlan.tasks" border>
            <el-table-column prop="scheduledDate" label="日期" width="112" />
            <el-table-column prop="title" label="任务内容" min-width="220" />
            <el-table-column label="知识点" width="140">
              <template #default="{ row }">{{ row.knowledgePointTitle || '—' }}</template>
            </el-table-column>
            <el-table-column label="时长" width="88">
              <template #default="{ row }">{{ row.estimatedMinutes }} 分钟</template>
            </el-table-column>
            <el-table-column label="状态" width="96">
              <template #default="{ row }">
                <span :class="['cm-dot-badge', row.status === 'COMPLETED' ? 'success' : 'muted']">
                  <i />{{ row.status === 'COMPLETED' ? '已完成' : '待完成' }}
                </span>
              </template>
            </el-table-column>
            <el-table-column v-if="!selectedPlan.readOnly && selectedPlan.status !== 'EXPIRED'" label="打卡操作" width="120">
              <template #default="{ row }">
                <el-button
                  v-if="row.status !== 'COMPLETED'"
                  size="small"
                  type="primary"
                  :loading="completingTaskId === row.taskId"
                  @click="completeTask(row)"
                >
                  标为完成
                </el-button>
                <span v-else class="done-txt">{{ formatDateTime(row.completedAt) }}</span>
              </template>
            </el-table-column>
          </el-table>
        </template>
      </div>
    </section>
  </section>
</template>

<style scoped>
.plan-panel {
  display: grid;
  gap: 16px;
}

.draft-box {
  display: grid;
  gap: 14px;
}

.box-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
  flex-wrap: wrap;
}

.form-row {
  display: flex;
  gap: 8px;
  align-items: center;
  flex-wrap: wrap;
}

.minutes-field {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
}

.unit {
  font-size: 13px;
  color: var(--cm-muted);
  white-space: nowrap;
}

.draft-preview {
  padding: 16px;
  background: var(--cm-primary-soft);
  border: 1px solid rgba(31, 106, 100, 0.25);
  border-radius: 10px;
  display: grid;
  gap: 12px;
}

.plan-guide-card {
  display: grid;
  gap: 14px;
  border-left: 4px solid var(--cm-primary);
}

.guide-head {
  display: flex;
  align-items: center;
  gap: 12px;
}

.guide-seal {
  width: 34px;
  height: 34px;
  border-radius: 6px;
  background: var(--cm-seal);
  color: #fffefc;
  font-family: var(--cm-font-serif);
  font-weight: 800;
  font-size: 17px;
  display: grid;
  place-items: center;
  flex-shrink: 0;
}

.guide-steps {
  margin: 0;
  padding: 0;
  list-style: none;
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
}

.guide-steps li {
  background: var(--cm-surface-soft);
  border: 1px solid var(--cm-border);
  border-radius: 8px;
  padding: 12px;
  display: grid;
  gap: 4px;
}

.guide-steps li strong {
  font-size: 13.5px;
  font-family: var(--cm-font-serif);
  color: var(--cm-ink);
}

.guide-steps li span {
  font-size: 12.2px;
  color: var(--cm-muted);
  line-height: 1.55;
}

.preset-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.preset-label {
  font-size: 12.5px;
  color: var(--cm-muted);
  font-weight: 600;
}

.preset-chip {
  border: 1px solid var(--cm-border-strong);
  background: var(--cm-surface);
  color: var(--cm-primary);
  border-radius: 999px;
  padding: 4px 12px;
  font-size: 12.2px;
  cursor: pointer;
  transition: border-color 0.14s ease, background 0.14s ease;
}

.preset-chip:hover {
  border-color: var(--cm-primary);
  background: var(--cm-primary-soft);
}

.preview-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
  flex-wrap: wrap;
}

.draft-title {
  margin: 6px 0 0;
  font-size: 15.5px;
  color: var(--cm-ink);
}

.preview-actions {
  display: flex;
  gap: 8px;
}

.meta {
  margin: 4px 0 0;
  font-size: 12.2px;
  color: var(--cm-muted);
}

.note {
  margin: 4px 0 0;
  font-size: 13px;
  color: var(--cm-ink-2);
}

.saved-grid {
  display: grid;
  grid-template-columns: 280px minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}

.plan-list {
  padding: 14px;
  display: grid;
  gap: 9px;
}

.plan-item {
  border: 1px solid var(--cm-border);
  border-radius: 8px;
  background: var(--cm-surface-soft);
  padding: 11px;
  text-align: left;
  cursor: pointer;
  display: grid;
  gap: 4px;
}

.plan-item.active {
  background: var(--cm-primary-soft);
  border-color: var(--cm-primary);
}

.pi-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  color: var(--cm-ink);
}

.pi-meta {
  font-size: 11.8px;
  color: var(--cm-muted);
}

.plan-detail {
  min-height: 240px;
}

.detail-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
  margin-bottom: 12px;
}

.done-txt {
  font-size: 11.5px;
  color: var(--cm-muted);
}

@media (max-width: 860px) {
  .saved-grid,
  .guide-steps {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
