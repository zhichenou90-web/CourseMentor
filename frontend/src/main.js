import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus, { ElMessage } from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'
import 'katex/dist/katex.min.css'
import './styles/theme.css'
import App from './App.vue'
import router from './router'
import http from './api/http'
import { useAuthStore } from './stores/auth'
import { useStudentContextStore } from './stores/studentContext'
import { useAdminContextStore } from './stores/adminContext'

const app = createApp(App)
app.use(createPinia())

// 统一拦截服务端会话过期响应，清除本地身份及双端课程上下文缓存并引导重新登录。
http.interceptors.response.use(response => response, error => {
  if (error.response?.data?.code === 'AUTH_REQUIRED' && error.config?.url !== '/auth/me') {
    const auth = useAuthStore()
    useStudentContextStore().reset()
    useAdminContextStore().reset()
    if (auth.user) {
      auth.user = null
      ElMessage.info('会话已结束，请重新登录')
      void router.replace({ name: 'login' })
    }
  }
  return Promise.reject(error)
})

app.use(router)
app.use(ElementPlus, { locale: zhCn })
app.mount('#app')
