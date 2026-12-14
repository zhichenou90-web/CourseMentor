import axios from 'axios'

const http = axios.create({
  baseURL: '/api/v1',
  timeout: 15000,
  withCredentials: true
})

// 写入前取得当前会话的令牌，轮换或跨标签页重新登录后也能使用当前值。
http.interceptors.request.use(async config => {
  if (['post', 'put', 'patch', 'delete'].includes(config.method?.toLowerCase())) {
    const { data } = await http.get('/auth/csrf')
    config.headers.set('X-CSRF-Token', data.data.csrfToken)
  }
  return config
})

export default http
