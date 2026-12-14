<script setup>
import { computed, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { CircleCheck, CircleClose } from '@element-plus/icons-vue'
import http from '../api/http'
import { homeFor, useAuthStore } from '../stores/auth'

const props = defineProps({ reset: Boolean })
const router = useRouter()
const auth = useAuthStore()
const email = ref('')
const displayName = ref('')
const code = ref('')
const password = ref('')
const confirmation = ref('')
const errorMessage = ref('')
const announcement = ref('')
const sending = ref(false)
const submitting = ref(false)
const remaining = ref(0)
const lastEmail = ref('')
const title = computed(() => (props.reset ? '重置登录密码' : '邮箱注册学生账号'))
const throttled = computed(() => email.value.trim().toLowerCase() === lastEmail.value && remaining.value > 0)
const policyOk = computed(() => /^(?=.*[A-Za-z])(?=.*\d).{8,128}$/.test(password.value))
const matchOk = computed(() => Boolean(confirmation.value) && password.value === confirmation.value)
let timer

/** 记录本次发送地址与 60 秒重发倒计时，更换邮箱地址后允许重新请求。 */
function cooldown(address) {
  clearInterval(timer)
  lastEmail.value = address.toLowerCase()
  const expires = Date.now() + 60_000
  remaining.value = 60
  timer = setInterval(() => {
    remaining.value = Math.max(0, Math.ceil((expires - Date.now()) / 1000))
    if (remaining.value === 0) clearInterval(timer)
  }, 500)
}

onUnmounted(() => clearInterval(timer))

/** 申请与当前页面用途匹配的 6 位邮箱验证码。 */
async function sendCode() {
  if (sending.value || throttled.value) return
  const address = email.value.trim()
  if (!/^[^\s@]+@[^\s@]+$/.test(address)) {
    errorMessage.value = '请输入有效邮箱。'
    return
  }
  errorMessage.value = ''
  announcement.value = ''
  sending.value = true
  try {
    await auth.sendEmailCode(address, props.reset ? 'RESET_PASSWORD' : 'REGISTER')
    cooldown(address)
    announcement.value = '如果该邮箱可用于此操作，将收到 6 位验证码。请查看收件箱。'
  } catch (error) {
    errorMessage.value = error.response?.data?.detail || '验证码发送请求失败，请重试。'
  } finally {
    sending.value = false
  }
}

/** 校验验证码与密码策略后提交注册（自动登录）或重置密码。 */
async function submit() {
  if (submitting.value || sending.value) return
  if (password.value !== confirmation.value) {
    errorMessage.value = '两次输入的密码不一致。'
    return
  }
  if (!/^[0-9]{6}$/.test(code.value.trim()) || !policyOk.value) {
    errorMessage.value = '请输入 6 位验证码，并设置 8 至 128 位且同时包含字母与数字的密码。'
    return
  }
  errorMessage.value = ''
  submitting.value = true
  try {
    const cleanEmail = email.value.trim()
    const cleanCode = code.value.trim()
    if (props.reset) {
      await http.post('/auth/password/reset', {
        email: cleanEmail,
        code: cleanCode,
        password: password.value
      })
      password.value = ''
      confirmation.value = ''
      code.value = ''
      ElMessage.success('密码已重置，请重新登录')
      await router.replace({ name: 'login' })
      return
    }
    const profile = await auth.registerAccount({
      email: cleanEmail,
      code: cleanCode,
      displayName: displayName.value.trim(),
      password: password.value
    })
    password.value = ''
    confirmation.value = ''
    code.value = ''
    ElMessage.success(`欢迎加入 CourseMentor，${profile.displayName}`)
    await router.replace({ name: homeFor(profile.role) })
  } catch (error) {
    errorMessage.value = error.response?.data?.detail || '操作未完成，请检查连接并重试。'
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
          <span class="brand-sub">· 自学者账号服务</span>
        </div>

        <h1>{{ reset ? '凭邮箱核验重设密码' : '无需校内身份，开启计算机研习' }}</h1>
        <p class="intro-sub">
          {{ reset
            ? '向你注册时绑定的邮箱发送 6 位一次性验证码，完成后可立即使用新密码登录。'
            : '面向高校学生与校外自学者开放。注册完成将自动进入个人工作台，也可在个人中心随时更换头像、昵称与 AI 讲解偏好。' }}
        </p>

        <ol class="guide-steps">
          <li>
            <span class="step-idx">01</span>
            <div>
              <strong>验证常用邮箱</strong>
              <small>输入可用邮箱并获取 6 位一次性数字验证码（10 分钟内有效）</small>
            </div>
          </li>
          <li>
            <span class="step-idx">02</span>
            <div>
              <strong>设置安全密码与昵称</strong>
              <small>密码需包含字母与数字且不少于 8 位，服务端采用不可逆散列保存</small>
            </div>
          </li>
          <li>
            <span class="step-idx">03</span>
            <div>
              <strong>自动进入学习空间</strong>
              <small>注册成功即自动登录，可马上浏览课程原件、刷题并与 AI 伴学互动</small>
            </div>
          </li>
        </ol>
      </section>

      <section class="auth-card-wrap">
        <div class="auth-card" aria-labelledby="account-title">
          <div class="auth-head">
            <span class="kicker">{{ reset ? '账号安全' : '新用户注册' }}</span>
            <h2 id="account-title">{{ title }}</h2>
            <p>{{ reset ? '请输入邮箱并验证 6 位验证码' : '验证邮箱后设置你的昵称与登录密码' }}</p>
          </div>

          <form class="auth-form" @submit.prevent="submit">
            <div class="field">
              <label for="account-email">邮箱地址</label>
              <div class="code-row">
                <el-input id="account-email" v-model="email" type="email" autocomplete="email" maxlength="254" placeholder="name@example.com" required />
                <el-button :loading="sending" :disabled="throttled || submitting" @click="sendCode">
                  {{ throttled ? `${remaining} 秒后重发` : '发送验证码' }}
                </el-button>
              </div>
            </div>

            <el-alert v-if="announcement" type="info" :title="announcement" :closable="false" show-icon />

            <div class="field">
              <label for="account-code">6 位邮箱验证码</label>
              <el-input id="account-code" v-model="code" inputmode="numeric" autocomplete="one-time-code" maxlength="6" placeholder="请输入 6 位数字验证码" required />
            </div>

            <div v-if="!reset" class="field">
              <label for="account-name">个人昵称</label>
              <el-input id="account-name" v-model="displayName" autocomplete="nickname" maxlength="32" placeholder="如：林星宇" required />
            </div>

            <div class="field">
              <label for="account-password">{{ reset ? '新密码' : '登录密码' }}（8–128 位含字母与数字）</label>
              <el-input
                id="account-password"
                v-model="password"
                type="password"
                autocomplete="new-password"
                minlength="8"
                maxlength="128"
                show-password
                required
              />
            </div>

            <div class="field">
              <label for="account-confirmation">确认密码</label>
              <el-input
                id="account-confirmation"
                v-model="confirmation"
                type="password"
                autocomplete="new-password"
                maxlength="128"
                show-password
                required
              />
            </div>

            <div class="rule-checks" aria-live="polite">
              <span :class="['rule-item', { ok: policyOk }]">
                <el-icon><CircleCheck v-if="policyOk" /><CircleClose v-else /></el-icon>
                8–128 位且同时包含英文字母与数字
              </span>
              <span :class="['rule-item', { ok: matchOk }]">
                <el-icon><CircleCheck v-if="matchOk" /><CircleClose v-else /></el-icon>
                两次输入的密码保持一致
              </span>
            </div>

            <el-alert v-if="errorMessage" type="error" :title="errorMessage" :closable="false" show-icon />

            <el-button native-type="submit" type="primary" size="large" :loading="submitting" :disabled="sending" class="submit-btn">
              {{ reset ? '确认重置密码' : '完成注册并进入工作台' }}
            </el-button>
          </form>

          <div class="return-row">
            <router-link :to="{ name: 'login' }">← 返回登录页</router-link>
          </div>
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
  grid-template-columns: 1.04fr minmax(360px, 440px);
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
  font-size: clamp(28px, 3.2vw, 38px);
  font-weight: 800;
  line-height: 1.24;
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

.guide-steps {
  list-style: none;
  margin: 28px 0 0;
  padding: 0;
  display: grid;
  gap: 16px;
}

.guide-steps li {
  display: flex;
  align-items: flex-start;
  gap: 12px;
}

.step-idx {
  width: 34px;
  height: 34px;
  border-radius: 8px;
  background: #ffffff;
  border: 1px solid var(--cm-border);
  color: var(--cm-ink);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  font-weight: 700;
  flex-shrink: 0;
}

.guide-steps strong {
  display: block;
  font-size: 14px;
  font-weight: 600;
  color: var(--cm-ink);
}

.guide-steps small {
  display: block;
  font-size: 12.8px;
  color: var(--cm-muted);
  margin-top: 2px;
}

.auth-card {
  width: 100%;
  background: #ffffff;
  border: 1px solid var(--cm-border);
  border-radius: 16px;
  padding: 30px 28px;
  box-shadow: var(--cm-shadow-md);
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
  margin: 0 0 20px;
  font-size: 13.5px;
  color: var(--cm-muted);
}

.auth-form {
  display: grid;
  gap: 14px;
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

.rule-checks {
  display: grid;
  gap: 6px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--cm-surface-soft);
  border: 1px solid var(--cm-border);
}

.rule-item {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--cm-muted);
}

.rule-item.ok {
  color: var(--cm-success);
  font-weight: 600;
}

.submit-btn {
  width: 100%;
  margin-top: 4px;
  font-weight: 600;
}

.return-row {
  margin-top: 18px;
  padding-top: 14px;
  border-top: 1px solid var(--cm-border-light);
  font-size: 13px;
}

@media (max-width: 900px) {
  .auth-container {
    grid-template-columns: 1fr;
    gap: 28px;
  }

  .guide-steps {
    display: none;
  }
}
</style>
