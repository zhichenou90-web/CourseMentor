<script setup>
import { onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import {
  Calendar,
  ChatDotRound,
  Collection,
  DataAnalysis,
  Expand,
  Fold,
  Menu as MenuIcon,
  Monitor,
  Notebook,
  Reading,
  SwitchButton
} from '@element-plus/icons-vue'
import { useAuthStore } from '../stores/auth'
import { useStudentContextStore } from '../stores/studentContext'
import UserAvatar from '../components/common/UserAvatar.vue'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const studentCtx = useStudentContextStore()

const leaving = ref(false)
const mobileOpen = ref(false)
const collapsed = ref(false)

const navItems = [
  { name: 'student', label: '课程广场', icon: Collection },
  { name: 'student-wrong-questions', label: '错题本', icon: Notebook },
  { name: 'student-statistics', label: '学习统计与作答', icon: DataAnalysis },
  { name: 'student-plans', label: '学习计划', icon: Calendar },
  { name: 'student-history', label: '历史对话归档', icon: ChatDotRound }
]

/** 判断当前侧栏导航项是否处于激活状态。 */
function isNavActive(name) {
  return route.name === name
}

/** 点击侧栏菜单跳转并在移动端自动收起抽屉。 */
function navigateTo(location) {
  mobileOpen.value = false
  void router.push(location)
}

/** 退出当前学生账号并清理本地上下文。 */
async function handleLogout() {
  if (leaving.value) return
  leaving.value = true
  try {
    await auth.logout()
    studentCtx.reset()
    await router.replace({ name: 'login' })
  } catch {
    ElMessage.error('退出失败，请检查连接后重试')
  } finally {
    leaving.value = false
  }
}

onMounted(() => {
  if (auth.user?.role === 'STUDENT') {
    void studentCtx.loadLearningCourses()
  }
})
</script>

<template>
  <div :class="['b-shell', { collapsed }]">
    <div class="b-mobile-bar">
      <button type="button" class="b-mobile-btn" aria-label="展开导航菜单" @click="mobileOpen = !mobileOpen">
        <el-icon><MenuIcon /></el-icon>
      </button>
      <span class="b-mobile-brand">CourseMentor</span>
    </div>

    <aside :class="['b-sidebar', { open: mobileOpen, collapsed }]" aria-label="学生端主导航">
      <div class="b-side-top">
        <div class="b-brand-row">
          <button type="button" class="b-brand" title="返回课程广场" @click="navigateTo({ name: 'student' })">
            <span class="cm-brand-mark" aria-hidden="true">
              <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round">
                <path d="M4 19.5A2.5 2.5 0 0 1 6.5 17H20" />
                <path d="M6.5 2H20v20H6.5A2.5 2.5 0 0 1 4 19.5v-15A2.5 2.5 0 0 1 6.5 2z" />
              </svg>
            </span>
            <span v-if="!collapsed" class="b-brand-text">
              <strong>CourseMentor</strong>
              <small>智能学习工作台</small>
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

        <div v-if="!collapsed" class="b-group-label">学习空间</div>
        <nav class="b-nav">
          <button
            v-for="item in navItems"
            :key="item.name"
            type="button"
            :title="collapsed ? item.label : ''"
            :class="['b-nav-item', { active: isNavActive(item.name) }]"
            @click="navigateTo({ name: item.name })"
          >
            <el-icon class="b-nav-ico"><component :is="item.icon" /></el-icon>
            <span v-if="!collapsed">{{ item.label }}</span>
          </button>
        </nav>

        <template v-if="studentCtx.recentLearningCourses.length">
          <div v-if="!collapsed" class="b-group-label" style="margin-top: 10px;">最近学习</div>
          <div class="b-recent-list">
            <button
              v-for="rc in studentCtx.recentLearningCourses"
              :key="rc.courseId"
              type="button"
              :title="rc.title"
              :class="['b-recent-card', { active: route.name === 'student-course' && String(route.params.courseId) === String(rc.courseId) }]"
              @click="navigateTo({ name: 'student-course', params: { courseId: rc.courseId } })"
            >
              <el-icon class="b-recent-ico"><Reading /></el-icon>
              <span v-if="!collapsed" class="b-recent-meta">
                <strong>{{ rc.title }}</strong>
                <small>{{ rc.bookmarked ? '已收藏' : (rc.attemptCount > 0 ? `已练 ${rc.attemptCount} 题` : '继续上次学习') }}</small>
              </span>
            </button>
          </div>
        </template>
      </div>

      <div class="b-side-foot">
        <button
          type="button"
          class="b-status-link"
          :title="collapsed ? '系统连通状态' : ''"
          @click="navigateTo({ name: 'status' })"
        >
          <span class="b-status-dot" />
          <el-icon v-if="!collapsed"><Monitor /></el-icon>
          <span v-if="!collapsed">系统连通状态</span>
        </button>

        <div class="b-user-row">
          <button
            type="button"
            :class="['b-user-info-btn', { active: route.name === 'student-profile' }]"
            :title="`${auth.user?.displayName || '学习者'} · 点击打开个人中心`"
            @click="navigateTo({ name: 'student-profile' })"
          >
            <UserAvatar
              :avatar-url="auth.user?.avatarUrl"
              :avatar-preset="auth.user?.avatarPreset"
              :display-name="auth.user?.displayName || '学习者'"
              :size="32"
            />
            <div v-if="!collapsed" class="b-user-meta">
              <strong>{{ auth.user?.displayName || '学习者' }}</strong>
              <small>{{ auth.user?.email ? '个人中心与偏好' : '点此绑定邮箱' }}</small>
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
  margin-bottom: 10px;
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

.b-group-label {
  font-size: 11px;
  font-weight: 600;
  color: var(--cm-sidebar-muted);
  padding: 6px 10px;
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
.b-sidebar.collapsed .b-recent-card,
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

.b-recent-list {
  display: grid;
  gap: 6px;
}

.b-recent-card {
  width: 100%;
  border: 1px solid var(--cm-border);
  background: #ffffff;
  color: var(--cm-ink);
  border-radius: 10px;
  padding: 9px 10px;
  cursor: pointer;
  display: flex;
  align-items: center;
  gap: 9px;
  text-align: left;
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}

.b-recent-card:hover,
.b-recent-card.active {
  border-color: var(--cm-primary-border);
  background: var(--cm-primary-soft);
}

.b-recent-ico {
  font-size: 17px;
  color: var(--cm-primary);
  flex-shrink: 0;
}

.b-recent-meta {
  display: grid;
  gap: 1px;
  min-width: 0;
}

.b-recent-meta strong {
  font-size: 13px;
  color: var(--cm-ink);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.b-recent-meta small {
  font-size: 11px;
  color: var(--cm-muted);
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
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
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
