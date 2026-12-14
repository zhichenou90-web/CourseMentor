import { createRouter, createWebHistory } from 'vue-router'
import { ElMessage } from 'element-plus'
import { homeFor, useAuthStore } from '../stores/auth'

const LoginView = () => import('../views/LoginView.vue')
const EmailAccountView = () => import('../views/EmailAccountView.vue')
const SystemStatusView = () => import('../views/SystemStatusView.vue')
const StudentLayout = () => import('../views/StudentLayout.vue')
const StudentCoursesView = () => import('../views/StudentCoursesView.vue')
const StudentWrongQuestionsView = () => import('../views/StudentWrongQuestionsView.vue')
const StudentStatisticsView = () => import('../views/StudentStatisticsView.vue')
const StudentPlansView = () => import('../views/StudentPlansView.vue')
const StudentHistoryView = () => import('../views/StudentHistoryView.vue')
const AccountProfileView = () => import('../views/AccountProfileView.vue')
const AdminLayout = () => import('../views/AdminLayout.vue')
const AdminCoursesView = () => import('../views/AdminCoursesView.vue')
const CourseDetailView = () => import('../views/CourseDetailView.vue')
const AdminDocumentsView = () => import('../views/AdminDocumentsView.vue')
const AdminDocumentDetailView = () => import('../views/AdminDocumentDetailView.vue')
const AdminChunksView = () => import('../views/AdminChunksView.vue')
const AdminKnowledgeBaseView = () => import('../views/AdminKnowledgeBaseView.vue')
const AdminQuestionsView = () => import('../views/AdminQuestionsView.vue')
const AdminUsersView = () => import('../views/AdminUsersView.vue')
const NotFoundView = () => import('../views/NotFoundView.vue')

/** 按旧版 /student/learning?tab=xxx 查询参数映射至新的独立一级模块路由。 */
function redirectLegacyLearning(to) {
  const tab = String(to.query.tab || '')
  if (tab === 'wrong') return { name: 'student-wrong-questions' }
  if (tab === 'plan') return { name: 'student-plans' }
  if (tab === 'chat') return { name: 'student-history' }
  return { name: 'student-statistics' }
}

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', redirect: { name: 'login' } },
    { path: '/login', name: 'login', component: LoginView },
    { path: '/register', name: 'register', component: EmailAccountView },
    { path: '/reset-password', name: 'reset-password', component: EmailAccountView, props: { reset: true } },
    { path: '/status', name: 'status', component: SystemStatusView },
    {
      path: '/student',
      component: StudentLayout,
      meta: { role: 'STUDENT' },
      children: [
        { path: '', name: 'student', component: StudentCoursesView },
        { path: 'courses/:courseId', name: 'student-course', component: CourseDetailView },
        { path: 'wrong-questions', name: 'student-wrong-questions', component: StudentWrongQuestionsView },
        { path: 'statistics', name: 'student-statistics', component: StudentStatisticsView },
        { path: 'plans', name: 'student-plans', component: StudentPlansView },
        { path: 'history', name: 'student-history', component: StudentHistoryView },
        { path: 'profile', name: 'student-profile', component: AccountProfileView },
        // 向后兼容旧版聚合入口，自动映射至独立模块
        { path: 'learning', name: 'student-learning', redirect: redirectLegacyLearning }
      ]
    },
    {
      path: '/admin',
      component: AdminLayout,
      meta: { role: 'ADMIN' },
      children: [
        { path: '', name: 'admin', component: AdminCoursesView },
        { path: 'courses/:courseId', name: 'admin-course', component: CourseDetailView },
        { path: 'documents', name: 'admin-documents', component: AdminDocumentsView },
        { path: 'knowledge-base', name: 'admin-knowledge-base', component: AdminKnowledgeBaseView },
        { path: 'questions', name: 'admin-questions', component: AdminQuestionsView },
        { path: 'users', name: 'admin-users', component: AdminUsersView },
        { path: 'profile', name: 'admin-profile', component: AccountProfileView },
        { path: 'courses/:courseId/documents/:documentId', name: 'admin-document', component: AdminDocumentDetailView },
        { path: 'courses/:courseId/documents/:documentId/versions/:versionId/chunks', name: 'admin-chunks', component: AdminChunksView }
      ]
    },
    { path: '/:pathMatch(.*)*', name: 'not-found', component: NotFoundView }
  ]
})

// 恢复登录会话并按角色隔离路由访问权限。
router.beforeEach(async to => {
  if (!to.meta.role && to.name !== 'login') return
  const auth = useAuthStore()
  let user
  try {
    user = await auth.restore()
  } catch {
    ElMessage.error('无法连接登录服务，请稍后重试')
    return to.name === 'login' || { name: 'login' }
  }
  if (!user && to.meta.role) return { name: 'login' }
  if (user && (to.name === 'login' || user.role !== to.meta.role)) {
    return { name: homeFor(user.role) }
  }
})

export default router
