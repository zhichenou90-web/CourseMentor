<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import {
  Collection,
  Document,
  EditPen,
  Expand,
  Files,
  Fold,
  Menu as MenuIcon,
  Monitor,
  SwitchButton,
  User
} from '@element-plus/icons-vue'
import { useAuthStore } from '../stores/auth'
import { useAdminContextStore } from '../stores/adminContext'
import UserAvatar from '../components/common/UserAvatar.vue'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const adminCtx = useAdminContextStore()

const leaving = ref(false)
const mobileOpen = ref(false)
const collapsed = ref(false)

const navItems = [
  { name: 'admin', label: '课程管理', icon: Collection, match: ['admin', 'admin-course'] },
  { name: 'admin-documents', label: '资料管理', icon: Document, match: ['admin-documents', 'admin-document'] },
  { name: 'admin-knowledge-base', label: '知识库管理', icon: Files, match: ['admin-knowledge-base', 'admin-chunks'] },
  { name: 'admin-questions', label: '题库管理', icon: EditPen, match: ['admin-questions'] },
  { name: 'admin-users', label: '用户管理', icon: User, match: ['admin-users'] }
]

const currentCourseLabel = computed(() => {
  const found = adminCtx.courses.find(c => String(c.courseId) === String(adminCtx.selectedCourseId))
  return found?.title || '未选定课程'
})

/** 判断当前管理菜单项是否高亮。 */
function isItemActive(item) {
  return item.match.includes(String(route.name))
}

/** 跳转到对应管理模块，自动继承全局当前选定课程。 */
function openModule(item) {
  mobileOpen.value = false
  if (['admin-documents', 'admin-knowledge-base', 'admin-questions'].includes(item.name) && adminCtx.selectedCourseId) {
    void router.push({ name: item.name, query: { courseId: adminCtx.selectedCourseId } })
  } else {
    void router.push({ name: item.name })
  }
}

/** 在侧栏切换全局管理课程，同步更新当前所在模块路由（详情/切片页联动回到对应新课程主列表）。 */
function handleCourseSwitch(courseId) {
  adminCtx.setSelectedCourseId(courseId)
  const name = String(route.name)
  if (['admin-documents', 'admin-knowledge-base', 'admin-questions'].includes(name)) {
    void router.replace({ name, query: courseId ? { courseId } : {} })
  } else if (name === 'admin-document') {
    void router.push({ name: 'admin-documents', query: courseId ? { courseId } : {} })
  } else if (name === 'admin-chunks') {
    void router.push({ name: 'admin-knowledge-base', query: courseId ? { courseId } : {} })
  } else if (name === 'admin-course' && courseId) {
    void router.push({ name: 'admin-course', params: { courseId } })
  }
}

/** 同步路由中的 courseId 到全局课程上下文。 */
watch(
  () => [route.params.courseId, route.query.courseId],
  ([paramId, queryId]) => {
    const incoming = paramId || queryId
    if (incoming && String(incoming) !== String(adminCtx.selectedCourseId)) {
      adminCtx.setSelectedCourseId(String(incoming))
    }
  },
  { immediate: true }
)

/** 管理员退出登录并清理全局上下文。 */
async function handleLogout() {
  if (leaving.value) return
  leaving.value = true
  try {
    await auth.logout()
    adminCtx.reset()
    await router.replace({ name: 'login' })
  } catch {
    ElMessage.error('退出失败，请检查连接后重试')
  } finally {
    leaving.value = false
  }
}

onMounted(() => {
  void adminCtx.ensureCourses()
})
</script>

<template>
  <div :class="['b-shell', { collapsed }]">
    <div class="b-mobile-bar">
      <button type="button" class="b-mobile-btn" aria-label="展开管理菜单" @click="mobileOpen = !mobileOpen">
        <el-icon><MenuIcon /></el-icon>
      </button>
      <span class="b-mobile-brand">CourseMentor 管理后台</span>
    </div>

    <aside :class="['b-sidebar', { open: mobileOpen, collapsed }]" aria-label="管理后台导航">
      <div class="b-side-top">
        <div class="b-brand-row">
          <button type="button" class="b-brand" @click="openModule(navItems[0])">
            <span class="cm-brand-mark" aria-hidden="true">
              <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round">
                <rect x="3" y="3" width="7" height="7" rx="1.5" />
                <rect x="14" y="3" width="7" height="7" rx="1.5" />
                <rect x="14" y="14" width="7" height="7" rx="1.5" />
                <rect x="3" y="14" width="7" height="7" rx="1.5" />
              </svg>
            </span>
            <span v-if="!collapsed" class="b-brand-text">
              <strong>CourseMentor</strong>
              <small>教研管理后台</small>
            </span>
          </button>
          <button
            type="button"
            class="b-collapse-btn"
            :title="collapsed ? '展开侧栏' : '收起侧栏'"
            @click="collapsed = !collapsed"
          >
            <el-icon><component :is="collapsed ? Expand : Fold" /></el-icon>
          </button>
        </div>

        <!-- 全局持久化课程上下文切换器 -->
        <div v-if="!collapsed" class="b-context-box">
          <span class="b-context-label">当前管理课程</span>
          <el-select
            :model-value="adminCtx.selectedCourseId"
            filterable
            size="small"
            placeholder="选择管理课程"
            style="width: 100%;"
            @update:model-value="handleCourseSwitch"
          >
            <el-option
              v-for="c in adminCtx.courses"
              :key="c.courseId"
              :label="c.title"
              :value="String(c.courseId)"
            />
          </el-select>
        </div>

        <div v-if="!collapsed" class="b-group-label">管理模块</div>
        <nav class="b-nav">
          <button
            v-for="item in navItems"
            :key="item.name"
            type="button"
            :title="collapsed ? item.label : ''"
            :class="['b-nav-item', { active: isItemActive(item) }]"
            @click="openModule(item)"
          >
            <el-icon class="b-nav-ico"><component :is="item.icon" /></el-icon>
            <span v-if="!collapsed">{{ item.label }}</span>
          </button>
        </nav>
      </div>

      <div class="b-side-foot">
        <button
          type="button"
          class="b-status-link"
          :title="collapsed ? '系统连通状态' : ''"
          @click="router.push({ name: 'status' })"
        >
          <span class="b-status-dot" />
          <el-icon v-if="!collapsed"><Monitor /></el-icon>
          <span v-if="!collapsed">系统连通状态</span>
        </button>

        <div class="b-user-row">
          <button
            type="button"
            :class="['b-user-info-btn', { active: route.name === 'admin-profile' }]"
            :title="`${auth.user?.displayName || '教研管理员'} · 点击打开个人设置`"
            @click="() => { mobileOpen = false; router.push({ name: 'admin-profile' }) }"
          >
            <UserAvatar
              :avatar-url="auth.user?.avatarUrl"
              :avatar-preset="auth.user?.avatarPreset"
              :display-name="auth.user?.displayName || '管'"
              :size="32"
            />
            <div v-if="!collapsed" class="b-user-meta">
              <strong>{{ auth.user?.displayName || '教研管理员' }}</strong>
              <small :title="currentCourseLabel">当前：{{ currentCourseLabel }}</small>
            </div>
          </button>
          <button
            v-if="!collapsed"
            type="button"
            class="b-logout-btn"
            :disabled="leaving"
            title="退出登录"
            @click="handleLogout"
          >
            <el-icon><SwitchButton /></el-icon>
          </button>
        </div>
        <button
          v-if="collapsed"
          type="button"
          class="b-logout-btn collapsed-out"
          :disabled="leaving"
          title="退出登录"
          @click="handleLogout"
        >
          <el-icon><SwitchButton /></el-icon>
        </button>
      </div>
    </aside>

    <div v-if="mobileOpen" class="b-mask" @click="mobileOpen = false" />

    <main class="b-main">
      <router-view />
    </main>
  </div>
</template>

<style scoped>
.b-shell {
  display: grid;
  grid-template-columns: var(--cm-sidebar-width) minmax(0, 1fr);
  min-height: 100vh;
  background: var(--cm-canvas-bg);
  transition: grid-template-columns 0.18s ease;
}

.b-shell.collapsed {
  grid-template-columns: var(--cm-sidebar-collapsed) minmax(0, 1fr);
}

.b-mobile-bar {
  display: none;
}

.b-sidebar {
  background: var(--cm-sidebar-bg);
  color: var(--cm-sidebar-text);
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  padding: 16px 12px 14px;
  border-right: 1px solid var(--cm-sidebar-border);
  position: sticky;
  top: 0;
  height: 100vh;
  overflow-y: auto;
  overflow-x: hidden;
  z-index: 60;
}

.b-brand-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding-bottom: 14px;
  margin-bottom: 12px;
  border-bottom: 1px solid var(--cm-sidebar-border);
}

.b-sidebar.collapsed .b-brand-row {
  flex-direction: column;
  gap: 10px;
}

.b-brand {
  border: 0;
  background: transparent;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 2px;
  cursor: pointer;
  text-align: left;
  min-width: 0;
}

.b-brand-text {
  display: grid;
  gap: 1px;
}

.b-brand-text strong {
  color: var(--cm-ink);
  font-size: 15.5px;
  font-weight: 700;
  letter-spacing: -0.02em;
}

.b-brand-text small {
  color: var(--cm-sidebar-muted);
  font-size: 11px;
}

.b-collapse-btn {
  border: 0;
  background: transparent;
  color: var(--cm-muted);
  width: 28px;
  height: 28px;
  border-radius: 7px;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.b-collapse-btn:hover {
  background: var(--cm-sidebar-surface);
  color: var(--cm-ink);
}

.b-context-box {
  background: #ffffff;
  border: 1px solid var(--cm-border);
  border-radius: 10px;
  padding: 10px;
  display: grid;
  gap: 6px;
  margin-bottom: 12px;
}

.b-context-label {
  font-size: 11px;
  font-weight: 600;
  color: var(--cm-primary);
}

.b-context-tip {
  font-size: 11px;
  color: var(--cm-muted);
  line-height: 1.35;
}

.b-group-label {
  font-size: 11px;
  font-weight: 600;
  color: var(--cm-sidebar-muted);
  padding: 4px 10px 6px;
}

.b-nav {
  display: grid;
  gap: 3px;
}

.b-nav-item {
  width: 100%;
  border: 0;
  background: transparent;
  color: var(--cm-sidebar-text);
  padding: 9px 11px;
  border-radius: 9px;
  cursor: pointer;
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 13.5px;
  font-weight: 500;
  text-align: left;
  transition: background 0.14s ease, color 0.14s ease, box-shadow 0.14s ease;
}

.b-sidebar.collapsed .b-nav-item,
.b-sidebar.collapsed .b-status-link {
  justify-content: center;
  padding: 9px 0;
}

.b-nav-item:hover {
  background: var(--cm-sidebar-surface);
  color: var(--cm-ink);
}

.b-nav-item.active {
  background: #ffffff;
  color: var(--cm-ink);
  font-weight: 600;
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.08);
}

.b-nav-item.active .b-nav-ico {
  color: var(--cm-primary);
}

.b-nav-ico {
  font-size: 16px;
  color: var(--cm-muted);
  flex-shrink: 0;
}

.b-side-foot {
  border-top: 1px solid var(--cm-sidebar-border);
  padding-top: 12px;
  display: grid;
  gap: 8px;
}

.b-status-link {
  width: 100%;
  border: 0;
  background: transparent;
  color: var(--cm-muted);
  border-radius: 8px;
  padding: 7px 10px;
  cursor: pointer;
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 12px;
}

.b-status-link:hover {
  background: var(--cm-sidebar-surface);
  color: var(--cm-ink);
}

.b-status-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--cm-success);
  box-shadow: 0 0 0 3px rgba(5, 150, 105, 0.16);
  flex-shrink: 0;
}

.b-user-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 4px 2px;
}

.b-sidebar.collapsed .b-user-row {
  justify-content: center;
}

.b-user-info-btn {
  display: flex;
  align-items: center;
  gap: 9px;
  min-width: 0;
  flex: 1;
  border: 0;
  background: transparent;
  padding: 4px 6px;
  border-radius: 9px;
  cursor: pointer;
  text-align: left;
  transition: background 0.14s ease;
}

.b-user-info-btn:hover,
.b-user-info-btn.active {
  background: var(--cm-sidebar-surface);
}

.b-sidebar.collapsed .b-user-info-btn {
  justify-content: center;
  padding: 4px 0;
}

.b-user-meta {
  display: grid;
  min-width: 0;
}

.b-user-meta strong {
  font-size: 13px;
  color: var(--cm-ink);
}

.b-user-meta small {
  font-size: 11px;
  color: var(--cm-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.b-logout-btn {
  border: 1px solid var(--cm-border);
  background: #ffffff;
  color: var(--cm-muted);
  width: 30px;
  height: 30px;
  border-radius: 8px;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.b-logout-btn.collapsed-out {
  margin: 0 auto;
}

.b-logout-btn:hover {
  background: var(--cm-danger-soft);
  border-color: #fecaca;
  color: var(--cm-danger);
}

.b-main {
  min-width: 0;
  display: flex;
  flex-direction: column;
}

.b-mask {
  display: none;
}

@media (max-width: 960px) {
  .b-shell,
  .b-shell.collapsed {
    grid-template-columns: minmax(0, 1fr);
  }

  .b-collapse-btn {
    display: none;
  }

  .b-mobile-bar {
    display: flex;
    align-items: center;
    gap: 10px;
    background: #ffffff;
    color: var(--cm-ink);
    border-bottom: 1px solid var(--cm-border);
    padding: 10px 16px;
    position: sticky;
    top: 0;
    z-index: 50;
  }

  .b-mobile-btn {
    border: 1px solid var(--cm-border);
    background: var(--cm-surface-soft);
    color: var(--cm-ink);
    width: 34px;
    height: 34px;
    border-radius: 8px;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    cursor: pointer;
  }

  .b-mobile-brand {
    font-weight: 700;
    font-size: 15.5px;
  }

  .b-sidebar {
    position: fixed;
    left: -260px;
    top: 0;
    width: var(--cm-sidebar-width);
    transition: left 0.2s ease;
  }

  .b-sidebar.open {
    left: 0;
  }

  .b-mask {
    display: block;
    position: fixed;
    inset: 0;
    background: rgba(15, 23, 42, 0.35);
    z-index: 55;
  }
}
</style>
