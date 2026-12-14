<script setup>
import { computed, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Calendar, DataAnalysis, Monitor, Reading } from '@element-plus/icons-vue'
import { homeFor, useAuthStore } from '../stores/auth'

const router = useRouter()
const auth = useAuthStore()

// 登录方式切换：password（账号密码） | emailCode（邮箱验证码快捷登录）
const mode = ref('password')

const loginName = ref('')
const password = ref('')
const emailAddress = ref('')
const emailCode = ref('')

const submitting = ref(false)
const sendingCode = ref(false)
const errorMessage = ref('')
const infoMessage = ref('')
const remaining = ref(0)
const lastSentEmail = ref('')
let timer

const throttled = computed(() => emailAddress.value.trim().toLowerCase() === lastSentEmail.value && remaining.value > 0)

/** 切换登录方式时清空历史错误和提示文本。 */
function switchMode(nextMode) {
  if (mode.value === nextMode || submitting.value) return
  mode.value = nextMode
  errorMessage.value = ''
  infoMessage.value = ''
}

/** 启动单邮箱 60 秒验证码重发倒计时。 */
function startCooldown(address) {
  clearInterval(timer)
  lastSentEmail.value = address.toLowerCase()
  const expires = Date.now() + 60_000
  remaining.value = 60
  timer = setInterval(() => {
    remaining.value = Math.max(0, Math.ceil((expires - Date.now()) / 1000))
    if (remaining.value === 0) clearInterval(timer)
  }, 500)
}

onUnmounted(() => clearInterval(timer))

/** 请求发送用于快捷登录的 6 位邮箱验证码。 */
async function sendLoginCode() {
  if (sendingCode.value || throttled.value) return
  const address = emailAddress.value.trim()
  if (!/^[^\s@]+@[^\s@]+$/.test(address)) {
    errorMessage.value = '请输入有效的邮箱地址。'
    return
  }
  errorMessage.value = ''
  infoMessage.value = ''
  sendingCode.value = true
  try {
    await auth.sendEmailCode(address, 'LOGIN')
    startCooldown(address)
    infoMessage.value = '如果该邮箱已注册并完成验证，将收到 6 位登录验证码。如尚未注册，可先点击下方注册账号。'
  } catch (error) {
    errorMessage.value = error.response?.data?.detail || '验证码发送请求失败，请稍后重试。'
  } finally {
    sendingCode.value = false
  }
}

/** 根据当前登录页签分别提交账号密码登录或邮箱验证码登录。 */
async function submit() {
  if (submitting.value || sendingCode.value) return
  errorMessage.value = ''
  submitting.value = true
  try {
    if (mode.value === 'password') {
      await auth.login(loginName.value.trim(), password.value)
      password.value = ''
    } else {
      const address = emailAddress.value.trim()
      const code = emailCode.value.trim()
      if (!/^[^\s@]+@[^\s@]+$/.test(address) || !/^[0-9]{6}$/.test(code)) {
        errorMessage.value = '请输入有效的邮箱地址与 6 位数字验证码。'
        return
      }
      await auth.loginByEmailCode(address, code)
      emailCode.value = ''
    }
    ElMessage.success(`欢迎回来，${auth.user?.displayName || '学习者'}`)
    await router.replace({ name: homeFor(auth.user.role) })
  } catch (error) {
    errorMessage.value = error.response?.data?.detail || '登录服务暂时不可用，请重试。'
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <div class="auth-stage">
    <div class="auth-container">
      <section class="auth-intro">
        <div class="brand-row">
          <span class="cm-brand-mark" aria-hidden="true">
            <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round">
              <path d="M4 19.5A2.5 2.5 0 0 1 6.5 17H20" />
              <path d="M6.5 2H20v20H6.5A2.5 2.5 0 0 1 4 19.5v-15A2.5 2.5 0 0 1 6.5 2z" />
            </svg>
          </span>
          <span class="brand-name">CourseMentor</span>
          <span class="brand-sub">· AI 智能学习工作台</span>
        </div>

        <h1>让每一页教材，<br />都能与你实时对话</h1>
        <p class="intro-sub">
          面向计算机课程学习者的智能研习平台：按课程严格隔离教材原件与知识切片，支持原页定位答疑、真题演练与个性学习规划。
        </p>

        <ul class="feature-list">
          <li>
            <span class="feat-ico"><el-icon><Reading /></el-icon></span>
            <div>
              <strong>原文溯源精讲</strong>
              <small>对照教材双页码与配图精准问答，引用一键回跳原页</small>
            </div>
          </li>
          <li>
            <span class="feat-ico"><el-icon><DataAnalysis /></el-icon></span>
            <div>
              <strong>真题演练归因</strong>
              <small>正式题库即时判分、错题自动收录与薄弱知识点统计</small>
            </div>
          </li>
          <li>
            <span class="feat-ico"><el-icon><Calendar /></el-icon></span>
            <div>
              <strong>学情循序规划</strong>
              <small>结合有效题量、个人学习目标与每日时长定制学习日程</small>
            </div>
          </li>
        </ul>

        <div class="intro-foot">
          <router-link class="status-entry" :to="{ name: 'status' }">
            <el-icon><Monitor /></el-icon>
            <span>查看系统连通状态</span>
          </router-link>
        </div>
      </section>

      <section class="auth-card-wrap">
        <div class="auth-card" aria-labelledby="login-title">
          <div class="auth-head">
            <span class="kicker">欢迎回来</span>
            <h2 id="login-title">登录 CourseMentor</h2>
            <p>支持邮箱验证码快捷登录或使用平台账号密码登录。</p>
          </div>

          <div class="mode-tabs" role="tablist" aria-label="登录方式选择">
            <button
              type="button"
              role="tab"
              :aria-selected="mode === 'password'"
              :class="['mode-tab', { active: mode === 'password' }]"
              @click="switchMode('password')"
            >
              账号密码登录
            </button>
            <button
              type="button"
              role="tab"
              :aria-selected="mode === 'emailCode'"
              :class="['mode-tab', { active: mode === 'emailCode' }]"
              @click="switchMode('emailCode')"
            >
              邮箱验证码登录
            </button>
          </div>

          <form class="auth-form" @submit.prevent="submit">
            <template v-if="mode === 'password'">
              <div class="field">
                <label for="login-name">邮箱或平台账号</label>
                <el-input
                  id="login-name"
                  v-model="loginName"
                  size="large"
                  autocomplete="username"
                  maxlength="254"
                  placeholder="请输入邮箱或用户名"
                  required
                />
              </div>

              <div class="field">
                <label for="password">密码</label>
                <el-input
                  id="password"
                  v-model="password"
                  size="large"
                  type="password"
                  autocomplete="current-password"
                  maxlength="256"
                  placeholder="请输入登录密码"
                  show-password
                  required
                />
              </div>
            </template>

            <template v-else>
              <div class="field">
                <label for="login-email">已绑定邮箱</label>
                <div class="code-row">
                  <el-input
                    id="login-email"
                    v-model="emailAddress"
                    size="large"
                    type="email"
                    autocomplete="email"
                    maxlength="254"
                    placeholder="name@example.com"
                    required
                  />
                  <el-button size="large" :loading="sendingCode" :disabled="throttled || submitting" @click="sendLoginCode">
                    {{ throttled ? `${remaining}s` : '获取验证码' }}
                  </el-button>
                </div>
              </div>

              <el-alert v-if="infoMessage" type="info" :title="infoMessage" :closable="false" show-icon />

              <div class="field">
                <label for="login-email-code">6 位邮箱验证码</label>
                <el-input
                  id="login-email-code"
                  v-model="emailCode"
                  size="large"
                  inputmode="numeric"
                  autocomplete="one-time-code"
                  maxlength="6"
                  placeholder="请输入 6 位数字验证码"
                  required
                />
              </div>
            </template>

            <el-alert v-if="errorMessage" type="error" :title="errorMessage" :closable="false" show-icon />

            <el-button native-type="submit" type="primary" size="large" :loading="submitting" :disabled="sendingCode" class="submit-btn">
              {{ mode === 'password' ? '登录工作台' : '验证并登录' }}
            </el-button>
          </form>

          <nav class="account-links" aria-label="账号操作">
            <router-link :to="{ name: 'register' }">新自学者？邮箱注册账号</router-link>
            <router-link :to="{ name: 'reset-password' }">忘记密码？</router-link>
          </nav>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.auth-stage {
  min-height: 100vh;
  background-color: #fafafa;
  background-image: radial-gradient(#e4e4e7 1px, transparent 1px);
  background-size: 24px 24px;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: clamp(24px, 4vw, 56px);
}

.auth-container {
  width: 100%;
  max-width: 1040px;
  display: grid;
  grid-template-columns: 1.08fr minmax(350px, 430px);
  gap: clamp(32px, 5vw, 72px);
  align-items: center;
}

.brand-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.brand-name {
  font-size: 18px;
  font-weight: 700;
  color: var(--cm-ink);
  letter-spacing: -0.02em;
}

.brand-sub {
  font-size: 13px;
  color: var(--cm-muted);
}

.auth-intro h1 {
  margin: 22px 0 14px;
  font-size: clamp(30px, 3.4vw, 42px);
  font-weight: 800;
  line-height: 1.22;
  letter-spacing: -0.03em;
  color: var(--cm-ink);
}

.intro-sub {
  margin: 0;
  font-size: 15px;
  line-height: 1.72;
  color: var(--cm-ink-2);
  max-width: 500px;
}

.feature-list {
  list-style: none;
  margin: 28px 0 0;
  padding: 0;
  display: grid;
  gap: 16px;
}

.feature-list li {
  display: flex;
  align-items: flex-start;
  gap: 12px;
}

.feat-ico {
  width: 36px;
  height: 36px;
  border-radius: 10px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 17px;
  flex-shrink: 0;
  background: #ffffff;
  border: 1px solid var(--cm-border);
  color: var(--cm-ink);
}

.feature-list strong {
  display: block;
  font-size: 14px;
  font-weight: 600;
  color: var(--cm-ink);
}

.feature-list small {
  display: block;
  font-size: 12.8px;
  color: var(--cm-muted);
  margin-top: 2px;
}

.intro-foot {
  margin-top: 28px;
}

.status-entry {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  color: var(--cm-muted);
  padding: 5px 10px;
  border-radius: 8px;
  transition: background 0.15s ease, color 0.15s ease;
}

.status-entry:hover {
  background: rgba(226, 232, 240, 0.6);
  color: var(--cm-ink);
}

.auth-card {
  width: 100%;
  background: #ffffff;
  border: 1px solid rgba(226, 232, 240, 0.9);
  border-radius: 18px;
  padding: 32px 30px;
  box-shadow: 0 20px 48px -12px rgba(15, 23, 42, 0.08);
}

.kicker {
  display: inline-block;
  font-size: 12px;
  font-weight: 600;
  color: var(--cm-primary);
  margin-bottom: 6px;
}

.auth-head h2 {
  margin: 0 0 6px;
  font-size: 22px;
  font-weight: 700;
  letter-spacing: -0.02em;
  color: var(--cm-ink);
}

.auth-head p {
  margin: 0 0 18px;
  font-size: 13.5px;
  color: var(--cm-muted);
}

.mode-tabs {
  display: flex;
  gap: 20px;
  border-bottom: 1px solid var(--cm-border-light);
  margin-bottom: 18px;
}

.mode-tab {
  border: 0;
  background: transparent;
  padding: 0 2px 10px;
  font-size: 13.5px;
  font-weight: 500;
  color: var(--cm-muted);
  cursor: pointer;
  border-bottom: 2px solid transparent;
  margin-bottom: -1px;
  transition: color 0.14s ease, border-color 0.14s ease;
}

.mode-tab:hover {
  color: var(--cm-ink);
}

.mode-tab.active {
  color: var(--cm-ink);
  font-weight: 600;
  border-bottom-color: var(--cm-ink);
}

.auth-form {
  display: grid;
  gap: 15px;
}

.field {
  display: grid;
  gap: 6px;
}

.field label {
  font-size: 13px;
  font-weight: 600;
  color: var(--cm-ink-2);
}

.code-row {
  display: flex;
  gap: 8px;
}

.code-row .el-input {
  flex: 1;
}

.submit-btn {
  width: 100%;
  margin-top: 4px;
  font-weight: 600;
}

.account-links {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin-top: 20px;
  padding-top: 16px;
  border-top: 1px solid #f1f5f9;
  font-size: 13px;
}

@media (max-width: 900px) {
  .auth-container {
    grid-template-columns: 1fr;
    gap: 28px;
  }

  .feature-list {
    display: none;
  }
}
</style>
