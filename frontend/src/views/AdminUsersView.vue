<script setup>
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, Search } from '@element-plus/icons-vue'
import http from '../api/http'
import UserAvatar from '../components/common/UserAvatar.vue'

const goalLabels = {
  COURSE_STUDY: '课程同步',
  EXAM_408: '考研 408',
  INTERVIEW: '面试求职',
  PROJECT: '工程实践'
}

const styleLabels = {
  BALANCED: '均衡标准',
  INTUITIVE: '通俗类比',
  RIGOROUS: '严谨推导',
  CONCISE: '精炼要点'
}

const loading = ref(false)
const updatingId = ref('')
const page = ref(1)
const size = ref(20)
const total = ref(0)
const items = ref([])

const filters = reactive({
  keyword: '',
  role: '',
  status: ''
})

/** 按筛选条件分页拉取平台账号列表。 */
async function loadUsers(targetPage = page.value) {
  loading.value = true
  page.value = targetPage
  try {
    const { data } = await http.get('/admin/users', {
      params: {
        keyword: filters.keyword.trim() || undefined,
        role: filters.role || undefined,
        status: filters.status || undefined,
        page: page.value,
        size: size.value
      }
    })
    items.value = data.data.items || []
    total.value = Number(data.data.total || 0)
  } catch (error) {
    ElMessage.error(error.response?.data?.detail || '加载平台用户列表失败')
  } finally {
    loading.value = false
  }
}

/** 提交筛选并回到第 1 页。 */
function searchUsers() {
  void loadUsers(1)
}

/** 清空筛选条件重新加载全量列表。 */
function resetFilters() {
  filters.keyword = ''
  filters.role = ''
  filters.status = ''
  void loadUsers(1)
}

/** 启用或停用学生账号（停用时二次确认并同步吊销该学生在线会话）。 */
async function toggleAccountStatus(row) {
  if (updatingId.value || row.role !== 'STUDENT') return
  const disabling = row.accountStatus === 'ACTIVE'
  const nextStatus = disabling ? 'DISABLED' : 'ACTIVE'
  const actionLabel = disabling ? '停用' : '重新启用'
  try {
    await ElMessageBox.confirm(
      disabling
        ? `停用学生「${row.displayName}」后，该账号当前登录会话将立即失效且无法继续登录。确认继续吗？`
        : `确认重新启用学生「${row.displayName}」的账号访问权限吗？`,
      `${actionLabel}账号确认`,
      {
        type: disabling ? 'warning' : 'info',
        confirmButtonText: `确认${actionLabel}`,
        cancelButtonText: '取消'
      }
    )
  } catch {
    return
  }

  updatingId.value = row.userId
  try {
    const { data } = await http.patch(`/admin/users/${row.userId}/status`, { accountStatus: nextStatus })
    const updated = data.data
    items.value = items.value.map(u => (u.userId === row.userId ? updated : u))
    ElMessage.success(`已${actionLabel}账号「${updated.displayName}」`)
  } catch (error) {
    ElMessage.error(error.response?.data?.detail || `${actionLabel}账号失败`)
  } finally {
    updatingId.value = ''
  }
}

/** 格式化后台用户列表时间戳。 */
function formatTime(iso) {
  if (!iso) return '—'
  const d = new Date(iso)
  return Number.isNaN(d.getTime()) ? String(iso) : d.toLocaleString('zh-CN', { hour12: false })
}

onMounted(() => {
  void loadUsers(1)
})
</script>

<template>
  <div class="cm-page">
    <header class="page-head">
      <div>
        <h1 class="cm-page-title">平台用户管理</h1>
      </div>
      <el-button :icon="Refresh" :loading="loading" @click="loadUsers()">刷新列表</el-button>
    </header>

    <section class="cm-card filter-bar">
      <el-input
        v-model="filters.keyword"
        placeholder="搜索昵称、登录账号或绑定邮箱"
        clearable
        style="max-width: 280px;"
        @keyup.enter="searchUsers"
      />
      <el-select v-model="filters.role" placeholder="全部角色" clearable style="width: 140px;" @change="searchUsers">
        <el-option label="学生账号" value="STUDENT" />
        <el-option label="管理员账号" value="ADMIN" />
      </el-select>
      <el-select v-model="filters.status" placeholder="全部状态" clearable style="width: 140px;" @change="searchUsers">
        <el-option label="正常可用" value="ACTIVE" />
        <el-option label="已停用" value="DISABLED" />
      </el-select>
      <el-button type="primary" :icon="Search" @click="searchUsers">筛选</el-button>
      <el-button @click="resetFilters">重置</el-button>
      <span class="total-note">共 {{ total }} 个账号</span>
    </section>

    <section class="cm-card table-card">
      <el-table v-loading="loading" :data="items" empty-text="当前筛选条件下暂无账号">
        <el-table-column label="用户" min-width="220">
          <template #default="{ row }">
            <div class="user-cell">
              <UserAvatar
                :avatar-url="row.avatarUrl"
                :avatar-preset="row.avatarPreset"
                :display-name="row.displayName"
                :size="34"
              />
              <div class="user-meta">
                <strong>{{ row.displayName }}</strong>
                <small>{{ row.loginName }}</small>
              </div>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="角色" width="100">
          <template #default="{ row }">
            <span>{{ row.role === 'ADMIN' ? '管理员' : '学生' }}</span>
          </template>
        </el-table-column>

        <el-table-column label="安全邮箱" min-width="210">
          <template #default="{ row }">
            <div v-if="row.email" class="email-cell">
              <span :class="['cm-dot-badge', row.emailVerified ? 'success' : 'warning']">
                <i />{{ row.emailVerified ? '已验证' : '待验证' }}
              </span>
              <span class="email-text">{{ row.email }}</span>
            </div>
            <span v-else class="muted-text">未绑定邮箱</span>
          </template>
        </el-table-column>

        <el-table-column label="学习目标与偏好" min-width="190">
          <template #default="{ row }">
            <div v-if="row.role === 'STUDENT'" class="pref-cell">
              <span>{{ goalLabels[row.learningGoal] || row.learningGoal }} · {{ row.dailyTargetMinutes }}分/天</span>
              <small>AI 风格：{{ styleLabels[row.aiAnswerStyle] || row.aiAnswerStyle }}</small>
            </div>
            <span v-else class="muted-text">教研管理账号</span>
          </template>
        </el-table-column>

        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <span :class="['cm-dot-badge', row.accountStatus === 'ACTIVE' ? 'success' : 'danger']">
              <i />{{ row.accountStatus === 'ACTIVE' ? '正常' : '已停用' }}
            </span>
          </template>
        </el-table-column>

        <el-table-column label="创建时间" width="175">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>

        <el-table-column label="操作" width="120" fixed="right">
          <template #default="{ row }">
            <el-button
              v-if="row.role === 'STUDENT'"
              link
              :type="row.accountStatus === 'ACTIVE' ? 'danger' : 'primary'"
              :loading="updatingId === row.userId"
              @click="toggleAccountStatus(row)"
            >
              {{ row.accountStatus === 'ACTIVE' ? '停用账号' : '启用账号' }}
            </el-button>
            <span v-else class="muted-text">受保护</span>
          </template>
        </el-table-column>
      </el-table>

      <div v-if="total > size" class="pager-row">
        <el-pagination
          v-model:current-page="page"
          :page-size="size"
          :total="total"
          layout="prev, pager, next"
          @current-change="loadUsers"
        />
      </div>
    </section>
  </div>
</template>

<style scoped>
.page-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 16px;
  margin-bottom: 16px;
  flex-wrap: wrap;
}

.filter-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 14px 16px;
  margin-bottom: 16px;
}

.total-note {
  margin-left: auto;
  font-size: 12.5px;
  color: var(--cm-muted);
}

.table-card {
  padding: 8px 14px 14px;
}

.user-cell {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.user-meta {
  display: grid;
  min-width: 0;
}

.user-meta strong {
  font-size: 13.5px;
  color: var(--cm-ink);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.user-meta small {
  font-size: 11.5px;
  color: var(--cm-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.email-cell {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.email-text {
  font-size: 12.8px;
  color: var(--cm-ink-2);
}

.pref-cell {
  display: grid;
  gap: 2px;
  font-size: 12.5px;
  color: var(--cm-ink-2);
}

.pref-cell small {
  font-size: 11.5px;
  color: var(--cm-muted);
}

.muted-text {
  font-size: 12.5px;
  color: var(--cm-muted);
}

.pager-row {
  display: flex;
  justify-content: flex-end;
  margin-top: 14px;
}
</style>
