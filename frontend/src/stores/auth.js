import { ref } from 'vue'
import { defineStore } from 'pinia'
import http from '../api/http'

/** 集中维护当前用户，并提供会话恢复、密码/验证码登录、注册、个人资料及退出操作。 */
export const useAuthStore = defineStore('auth', () => {
  const user = ref(null)

  /** 从服务端恢复当前用户，未认证时清空本地身份。 */
  async function restore() {
    try {
      const { data } = await http.get('/auth/me')
      user.value = data.data
    } catch (error) {
      if (error.response?.status !== 401) throw error
      user.value = null
    }
    return user.value
  }

  /** 提交账号/邮箱与密码登录并保存服务端核验后的用户信息。 */
  async function login(loginName, password) {
    const { data } = await http.post('/auth/login', { loginName, password })
    user.value = data.data
    return user.value
  }

  /** 请求发送登录/注册/重置密码用途的 6 位邮箱验证码。 */
  async function sendEmailCode(email, purpose) {
    await http.post('/auth/email/code', { email, purpose })
  }

  /** 使用邮箱与 6 位验证码快捷登录并同步当前用户状态。 */
  async function loginByEmailCode(email, code) {
    const { data } = await http.post('/auth/login/email-code', { email, code })
    user.value = data.data
    return user.value
  }

  /** 提交邮箱注册请求，服务端建号并自动建立会话后同步更新本地用户。 */
  async function registerAccount(payload) {
    const { data } = await http.post('/auth/register', payload)
    user.value = data.data
    return user.value
  }

  /** 主动从个人中心接口拉取最新完整用户资料。 */
  async function refreshProfile() {
    const { data } = await http.get('/account/profile')
    user.value = data.data
    return user.value
  }

  /** 更新个人昵称、简介、内置预设头像与学习偏好设置。 */
  async function updateProfile(payload) {
    const { data } = await http.patch('/account/profile', payload)
    user.value = data.data
    return user.value
  }

  /** 上传自定义头像图片文件并更新全站头像状态。 */
  async function uploadAvatar(file) {
    const form = new FormData()
    form.append('file', file)
    const { data } = await http.post('/account/avatar', form)
    user.value = data.data
    return user.value
  }

  /** 移除自定义或预设头像，恢复默认首字头像。 */
  async function removeAvatar() {
    const { data } = await http.delete('/account/avatar')
    user.value = data.data
    return user.value
  }

  /** 已登录账号申请绑定或换绑邮箱验证码。 */
  async function sendBindEmailCode(email) {
    await http.post('/account/email/code', { email })
  }

  /** 已登录账号校验验证码并确认绑定新邮箱。 */
  async function bindEmail(email, code) {
    const { data } = await http.post('/account/email/bind', { email, code })
    user.value = data.data
    return user.value
  }

  /** 已登录账号凭原密码修改登录密码。 */
  async function changePassword(currentPassword, newPassword) {
    await http.post('/account/password', { currentPassword, newPassword })
  }

  /** 使服务端会话失效，或者在会话已过期时直接清理本地用户。 */
  async function logout() {
    try {
      await http.post('/auth/logout')
    } catch (error) {
      if (error.response?.status !== 401) throw error
    }
    user.value = null
  }

  return {
    user,
    restore,
    login,
    sendEmailCode,
    loginByEmailCode,
    registerAccount,
    refreshProfile,
    updateProfile,
    uploadAvatar,
    removeAvatar,
    sendBindEmailCode,
    bindEmail,
    changePassword,
    logout
  }
})

/** 返回管理员或学生角色对应的主页路由名称。 */
export function homeFor(role) {
  return role === 'ADMIN' ? 'admin' : 'student'
}
