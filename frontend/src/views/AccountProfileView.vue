<script setup>
import { computed, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { CircleCheck, CircleClose, Delete, Upload } from '@element-plus/icons-vue'
import UserAvatar from '../components/common/UserAvatar.vue'
import { useAuthStore } from '../stores/auth'

const auth = useAuthStore()

const isStudent = computed(() => auth.user?.role === 'STUDENT')
const activeTab = ref('basic')

const presetOptions = [
  { key: 'preset:slate', label: '石墨灰' },
  { key: 'preset:teal', label: '青瓷绿' },
  { key: 'preset:indigo', label: '深空蓝' },
  { key: 'preset:moss', label: '苔藓青' },
  { key: 'preset:amber', label: '暖砂金' },
  { key: 'preset:plum', label: '雾霭紫' }
]

const goalOptions = [
  { value: 'COURSE_STUDY', label: '课程同步研习', desc: '紧跟课程章节进度，扎实理解核心概念与推导' },
  { value: 'EXAM_408', label: '计算机考研 408', desc: '强化高频考点辨析、综合大题与易错题归因' },
  { value: 'INTERVIEW', label: '技术面试求职', desc: '突出底层原理对比、时间复杂度与工程表达' },
  { value: 'PROJECT', label: '工程与项目实践', desc: '侧重系统设计、数据结构/OS 在真实工程中的应用' }
]

const styleOptions = [
  { value: 'BALANCED', label: '均衡标准', desc: '概念清晰、结构适中，适合多数课堂知识点问答' },
  { value: 'INTUITIVE', label: '通俗类比', desc: '先用直观生活/工程类比建立直觉，再回归严格定义' },
  { value: 'RIGOROUS', label: '严谨推导', desc: '突出条件边界、步骤推导与复杂度分析' },
  { value: 'CONCISE', label: '精炼要点', desc: '先给结论再分点展开，快速提炼重点' }
]

const basicForm = reactive({
  displayName: '',
  bio: '',
  avatarPreset: ''
})

const prefForm = reactive({
  learningGoal: 'COURSE_STUDY',
  dailyTargetMinutes: 45,
  aiAnswerStyle: 'BALANCED'
})

const emailForm = reactive({
  email: '',
  code: ''
})

const passwordForm = reactive({
  currentPassword: '',
  newPassword: '',
  confirmPassword: ''
})

const fileInputRef = ref(null)
const savingBasic = ref(false)
const savingPrefs = ref(false)
const uploadingAvatar = ref(false)
const sendingEmailCode = ref(false)
const bindingEmail = ref(false)
const changingPassword = ref(false)
const emailTip = ref('')
const emailRemaining = ref(0)
const lastSentEmail = ref('')
let emailTimer

const emailThrottled = computed(
  () => emailForm.email.trim().toLowerCase() === lastSentEmail.value && emailRemaining.value > 0
)
const newPwdPolicyOk = computed(() => /^(?=.*[A-Za-z])(?=.*\d).{8,128}$/.test(passwordForm.newPassword))
const newPwdMatchOk = computed(
  () => Boolean(passwordForm.confirmPassword) && passwordForm.newPassword === passwordForm.confirmPassword
)

/** 将服务端最新用户资料同步到本地表单状态。 */
function syncFromUser(user) {
  if (!user) return
  basicForm.displayName = user.displayName || ''
  basicForm.bio = user.bio || ''
  basicForm.avatarPreset = user.avatarPreset || ''
  prefForm.learningGoal = user.learningGoal || 'COURSE_STUDY'
  prefForm.dailyTargetMinutes = user.dailyTargetMinutes || 45
  prefForm.aiAnswerStyle = user.aiAnswerStyle || 'BALANCED'
}

watch(() => auth.user, syncFromUser, { immediate: true })

onMounted(() => {
  void auth.refreshProfile().catch(() => {})
})

onUnmounted(() => clearInterval(emailTimer))

/** 开启绑定邮箱验证码 60 秒倒计时。 */
function startEmailCooldown(address) {
  clearInterval(emailTimer)
  lastSentEmail.value = address.toLowerCase()
  const expires = Date.now() + 60_000
  emailRemaining.value = 60
  emailTimer = setInterval(() => {
    emailRemaining.value = Math.max(0, Math.ceil((expires - Date.now()) / 1000))
    if (emailRemaining.value === 0) clearInterval(emailTimer)
  }, 500)
}

/** 格式化注册时间戳。 */
function formatCreatedAt(iso) {
  if (!iso) return '—'
  const date = new Date(iso)
  return Number.isNaN(date.getTime()) ? String(iso) : date.toLocaleString('zh-CN', { hour12: false })
}

/** 触发隐藏的本地头像文件选择器。 */
function pickAvatarFile() {
  fileInputRef.value?.click()
}

/** 校验大小与类型后上传自定义头像图片。 */
async function onAvatarSelected(event) {
  const file = event.target?.files?.[0]
  if (event.target) event.target.value = ''
  if (!file || uploadingAvatar.value) return
  if (!['image/png', 'image/jpeg', 'image/webp'].includes(file.type)) {
    ElMessage.error('请选择 PNG、JPEG 或 WEBP 格式的图片文件')
    return
  }
  if (file.size > 2 * 1024 * 1024) {
    ElMessage.error('头像图片大小不能超过 2 MB')
    return
  }
  uploadingAvatar.value = true
  try {
    await auth.uploadAvatar(file)
    basicForm.avatarPreset = ''
    ElMessage.success('自定义头像已上传并全站生效')
  } catch (error) {
    ElMessage.error(error.response?.data?.detail || '头像上传失败，请检查格式与大小后重试')
  } finally {
    uploadingAvatar.value = false
  }
}

/** 选择内置极简配色预设头像并立即应用。 */
async function applyPresetAvatar(presetKey) {
  if (uploadingAvatar.value || savingBasic.value) return
  savingBasic.value = true
  try {
    await auth.updateProfile({
      displayName: basicForm.displayName.trim() || auth.user?.displayName || '学习者',
      bio: basicForm.bio,
      avatarPreset: presetKey
    })
    ElMessage.success('已切换预设头像')
  } catch (error) {
    ElMessage.error(error.response?.data?.detail || '切换预设头像失败')
  } finally {
    savingBasic.value = false
  }
}

/** 清空自定义或预设头像，恢复首字默认方块。 */
async function clearAvatar() {
  if (uploadingAvatar.value) return
  uploadingAvatar.value = true
  try {
    await auth.removeAvatar()
    basicForm.avatarPreset = ''
    ElMessage.success('已恢复默认首字头像')
  } catch (error) {
    ElMessage.error(error.response?.data?.detail || '恢复默认头像失败')
  } finally {
    uploadingAvatar.value = false
  }
}

/** 保存基本资料（昵称与个人简介）。 */
async function saveBasicProfile() {
  if (savingBasic.value) return
  const cleanName = basicForm.displayName.trim()
  if (!cleanName || cleanName.length > 32) {
    ElMessage.error('昵称长度须为 1 至 32 个字符')
    return
  }
  savingBasic.value = true
  try {
    await auth.updateProfile({
      displayName: cleanName,
      bio: basicForm.bio.trim()
    })
    ElMessage.success('基本资料已保存')
  } catch (error) {
    ElMessage.error(error.response?.data?.detail || '保存基本资料失败')
  } finally {
    savingBasic.value = false
  }
}

/** 保存学生学习目标、每日目标时长与 AI 讲解风格偏好。 */
async function saveLearningPrefs() {
  if (savingPrefs.value) return
  savingPrefs.value = true
  try {
    await auth.updateProfile({
      learningGoal: prefForm.learningGoal,
      dailyTargetMinutes: prefForm.dailyTargetMinutes,
      aiAnswerStyle: prefForm.aiAnswerStyle
    })
    ElMessage.success('学习个性化设置已保存，后续 AI 伴学与计划生成将优先采用')
  } catch (error) {
    ElMessage.error(error.response?.data?.detail || '保存学习个性化设置失败')
  } finally {
    savingPrefs.value = false
  }
}

/** 向待绑定或换绑的新邮箱发送 6 位验证码。 */
async function sendBindCode() {
  if (sendingEmailCode.value || emailThrottled.value) return
  const address = emailForm.email.trim()
  if (!/^[^\s@]+@[^\s@]+$/.test(address)) {
    ElMessage.error('请输入有效的邮箱地址')
    return
  }
  emailTip.value = ''
  sendingEmailCode.value = true
  try {
    await auth.sendBindEmailCode(address)
    startEmailCooldown(address)
    emailTip.value = '如果该邮箱尚未被其他账号占用，将收到 6 位绑定验证码（10 分钟内有效）。'
  } catch (error) {
    ElMessage.error(error.response?.data?.detail || '发送绑定验证码失败')
  } finally {
    sendingEmailCode.value = false
  }
}

/** 提交绑定或更换邮箱验证。 */
async function submitBindEmail() {
  if (bindingEmail.value || sendingEmailCode.value) return
  const address = emailForm.email.trim()
  const code = emailForm.code.trim()
  if (!/^[^\s@]+@[^\s@]+$/.test(address) || !/^[0-9]{6}$/.test(code)) {
    ElMessage.error('请输入有效邮箱地址及 6 位数字验证码')
    return
  }
  bindingEmail.value = true
  try {
    await auth.bindEmail(address, code)
    emailForm.email = ''
    emailForm.code = ''
    emailTip.value = ''
    ElMessage.success('邮箱绑定成功，后续可使用该邮箱密码或验证码登录')
  } catch (error) {
    ElMessage.error(error.response?.data?.detail || '绑定邮箱未完成，请核对验证码后重试')
  } finally {
    bindingEmail.value = false
  }
}

/** 提交修改登录密码请求。 */
async function submitPasswordChange() {
  if (changingPassword.value) return
  if (!passwordForm.currentPassword) {
    ElMessage.error('请输入当前登录密码')
    return
  }
  if (!newPwdPolicyOk.value) {
    ElMessage.error('新密码须为 8 至 128 位，且同时包含字母和数字')
    return
  }
  if (!newPwdMatchOk.value) {
    ElMessage.error('两次输入的新密码不一致')
    return
  }
  changingPassword.value = true
  try {
    await auth.changePassword(passwordForm.currentPassword, passwordForm.newPassword)
    passwordForm.currentPassword = ''
    passwordForm.newPassword = ''
    passwordForm.confirmPassword = ''
    ElMessage.success('登录密码已修改，其他设备已登录会话已同步失效')
  } catch (error) {
    ElMessage.error(error.response?.data?.detail || '修改密码失败，请确认原密码是否正确')
  } finally {
    changingPassword.value = false
  }
}
</script>

<template>
  <div class="cm-page profile-page">
    <header class="profile-head">
      <div>
        <h1 class="cm-page-title">个人中心与账号设置</h1>
      </div>
    </header>

    <div class="profile-tabs" role="tablist" aria-label="个人设置分区">
      <button
        type="button"
        role="tab"
        :aria-selected="activeTab === 'basic'"
        :class="['profile-tab', { active: activeTab === 'basic' }]"
        @click="activeTab = 'basic'"
      >
        基本资料与头像
      </button>
      <button
        v-if="isStudent"
        type="button"
        role="tab"
        :aria-selected="activeTab === 'preferences'"
        :class="['profile-tab', { active: activeTab === 'preferences' }]"
        @click="activeTab = 'preferences'"
      >
        学习个性化偏好
      </button>
      <button
        type="button"
        role="tab"
        :aria-selected="activeTab === 'security'"
        :class="['profile-tab', { active: activeTab === 'security' }]"
        @click="activeTab = 'security'"
      >
        邮箱绑定与密码安全
      </button>
    </div>

    <!-- 基本资料与头像 -->
    <section v-if="activeTab === 'basic'" class="cm-card section-card">
      <div class="avatar-editor">
        <UserAvatar
          :avatar-url="auth.user?.avatarUrl"
          :avatar-preset="auth.user?.avatarPreset"
          :display-name="basicForm.displayName || auth.user?.displayName"
          :size="76"
          :rounded="16"
        />
        <div class="avatar-controls">
          <div class="avatar-actions">
            <input
              ref="fileInputRef"
              type="file"
              accept="image/png,image/jpeg,image/webp"
              class="sr-only-input"
              @change="onAvatarSelected"
            />
            <el-button type="primary" :icon="Upload" :loading="uploadingAvatar" @click="pickAvatarFile">
              上传本地图片
            </el-button>
            <el-button
              v-if="auth.user?.avatarUrl || auth.user?.avatarPreset"
              :icon="Delete"
              :disabled="uploadingAvatar"
              @click="clearAvatar"
            >
              恢复默认首字
            </el-button>
          </div>
          <p class="avatar-hint">支持 PNG、JPEG、WEBP，不超过 2 MB；或选择下方内置预设。</p>
          <div class="preset-row" aria-label="内置预设头像">
            <button
              v-for="item in presetOptions"
              :key="item.key"
              type="button"
              :title="item.label"
              :class="['preset-btn', { selected: !auth.user?.avatarUrl && auth.user?.avatarPreset === item.key }]"
              @click="applyPresetAvatar(item.key)"
            >
              <UserAvatar :avatar-preset="item.key" :display-name="basicForm.displayName || auth.user?.displayName" :size="28" :rounded="7" />
              <span>{{ item.label }}</span>
            </button>
          </div>
        </div>
      </div>

      <el-divider />

      <form class="profile-form" @submit.prevent="saveBasicProfile">
        <div class="field">
          <label for="profile-display-name">个人昵称</label>
          <el-input
            id="profile-display-name"
            v-model="basicForm.displayName"
            maxlength="32"
            show-word-limit
            placeholder="请输入 1 至 32 个字符的昵称"
            required
          />
        </div>

        <div class="field">
          <label for="profile-bio">个人简介 / 学习宣言（选填）</label>
          <el-input
            id="profile-bio"
            v-model="basicForm.bio"
            type="textarea"
            :rows="3"
            maxlength="200"
            show-word-limit
            placeholder="写下你的研习方向或座右铭，例如：专注数据结构与操作系统底层原理"
          />
        </div>

        <div class="form-foot">
          <el-button native-type="submit" type="primary" :loading="savingBasic">保存基本资料</el-button>
        </div>
      </form>
    </section>

    <!-- 学习个性化偏好（学生端） -->
    <section v-if="activeTab === 'preferences' && isStudent" class="cm-card section-card">
      <form class="profile-form" @submit.prevent="saveLearningPrefs">
        <div class="field">
          <label>当前学习目标</label>
          <div class="option-grid">
            <button
              v-for="goal in goalOptions"
              :key="goal.value"
              type="button"
              :class="['choice-card', { selected: prefForm.learningGoal === goal.value }]"
              @click="prefForm.learningGoal = goal.value"
            >
              <strong>{{ goal.label }}</strong>
              <span>{{ goal.desc }}</span>
            </button>
          </div>
        </div>

        <div class="field">
          <label for="pref-minutes">每日计划投入时长（当前设定：{{ prefForm.dailyTargetMinutes }} 分钟 / 天）</label>
          <div class="slider-wrap">
            <el-slider v-model="prefForm.dailyTargetMinutes" :min="15" :max="240" :step="15" />
            <div class="quick-mins">
              <button
                v-for="m in [30, 45, 60, 90, 120]"
                :key="m"
                type="button"
                :class="['min-btn', { selected: prefForm.dailyTargetMinutes === m }]"
                @click="prefForm.dailyTargetMinutes = m"
              >
                {{ m }} 分钟
              </button>
            </div>
          </div>
        </div>

        <div class="field">
          <label>AI 伴学讲解风格</label>
          <div class="option-grid">
            <button
              v-for="st in styleOptions"
              :key="st.value"
              type="button"
              :class="['choice-card', { selected: prefForm.aiAnswerStyle === st.value }]"
              @click="prefForm.aiAnswerStyle = st.value"
            >
              <strong>{{ st.label }}</strong>
              <span>{{ st.desc }}</span>
            </button>
          </div>
        </div>

        <div class="form-foot">
          <el-button native-type="submit" type="primary" :loading="savingPrefs">保存学习偏好</el-button>
        </div>
      </form>
    </section>

    <!-- 邮箱绑定与账号安全 -->
    <section v-if="activeTab === 'security'" class="security-grid">
      <div class="cm-card section-card">
        <h2 class="sub-title">账号身份与邮箱绑定</h2>
        <dl class="meta-list">
          <div class="meta-item">
            <dt>平台账号标识</dt>
            <dd><code>{{ auth.user?.loginName || '—' }}</code></dd>
          </div>
          <div class="meta-item">
            <dt>账号角色</dt>
            <dd>{{ auth.user?.role === 'ADMIN' ? '教研管理员' : '注册学习者' }}</dd>
          </div>
          <div class="meta-item">
            <dt>当前绑定邮箱</dt>
            <dd>
              <span v-if="auth.user?.email" class="email-status">
                <span class="cm-dot-badge success"><i />已验证</span>
                <span>{{ auth.user.email }}</span>
              </span>
              <span v-else class="cm-dot-badge warning"><i />未绑定安全邮箱</span>
            </dd>
          </div>
          <div class="meta-item">
            <dt>账号创建时间</dt>
            <dd>{{ formatCreatedAt(auth.user?.createdAt) }}</dd>
          </div>
        </dl>

        <el-divider />

        <h3 class="mini-title">{{ auth.user?.email ? '更换绑定邮箱' : '立即绑定安全邮箱' }}</h3>
        <p class="mini-desc">绑定并验证后，可使用邮箱密码或 6 位邮箱验证码快捷登录，也可通过邮箱自助重置密码。</p>
        <form class="profile-form" @submit.prevent="submitBindEmail">
          <div class="field">
            <label for="bind-email-input">新邮箱地址</label>
            <div class="code-row">
              <el-input
                id="bind-email-input"
                v-model="emailForm.email"
                type="email"
                maxlength="254"
                placeholder="name@example.com"
                required
              />
              <el-button :loading="sendingEmailCode" :disabled="emailThrottled || bindingEmail" @click="sendBindCode">
                {{ emailThrottled ? `${emailRemaining}s` : '获取验证码' }}
              </el-button>
            </div>
          </div>

          <el-alert v-if="emailTip" type="info" :title="emailTip" :closable="false" show-icon />

          <div class="field">
            <label for="bind-code-input">6 位邮箱验证码</label>
            <el-input
              id="bind-code-input"
              v-model="emailForm.code"
              inputmode="numeric"
              maxlength="6"
              placeholder="请输入收到的 6 位数字验证码"
              required
            />
          </div>

          <div class="form-foot">
            <el-button native-type="submit" type="primary" :loading="bindingEmail" :disabled="sendingEmailCode">
              确认绑定邮箱
            </el-button>
          </div>
        </form>
      </div>

      <div class="cm-card section-card">
        <h2 class="sub-title">修改登录密码</h2>
        <p class="mini-desc">修改成功后，当前浏览器会话保持登录，其他终端的旧登录会话将自动失效。</p>

        <form class="profile-form" @submit.prevent="submitPasswordChange">
          <div class="field">
            <label for="cur-pwd">当前登录密码</label>
            <el-input
              id="cur-pwd"
              v-model="passwordForm.currentPassword"
              type="password"
              autocomplete="current-password"
              maxlength="256"
              show-password
              required
            />
          </div>

          <div class="field">
            <label for="new-pwd">新密码（8–128 位含字母与数字）</label>
            <el-input
              id="new-pwd"
              v-model="passwordForm.newPassword"
              type="password"
              autocomplete="new-password"
              minlength="8"
              maxlength="128"
              show-password
              required
            />
          </div>

          <div class="field">
            <label for="confirm-new-pwd">确认新密码</label>
            <el-input
              id="confirm-new-pwd"
              v-model="passwordForm.confirmPassword"
              type="password"
              autocomplete="new-password"
              maxlength="128"
              show-password
              required
            />
          </div>

          <div class="rule-checks">
            <span :class="['rule-item', { ok: newPwdPolicyOk }]">
              <el-icon><CircleCheck v-if="newPwdPolicyOk" /><CircleClose v-else /></el-icon>
              8–128 位且同时包含英文字母与数字
            </span>
            <span :class="['rule-item', { ok: newPwdMatchOk }]">
              <el-icon><CircleCheck v-if="newPwdMatchOk" /><CircleClose v-else /></el-icon>
              两次输入的新密码保持一致
            </span>
          </div>

          <div class="form-foot">
            <el-button native-type="submit" type="primary" :loading="changingPassword">更新登录密码</el-button>
          </div>
        </form>
      </div>
    </section>
  </div>
</template>

<style scoped>
.profile-page {
  max-width: 960px;
}

.profile-head {
  margin-bottom: 18px;
}

.profile-tabs {
  display: flex;
  gap: 24px;
  border-bottom: 1px solid var(--cm-border-light);
  margin-bottom: 20px;
  flex-wrap: wrap;
}

.profile-tab {
  border: 0;
  background: transparent;
  padding: 0 2px 11px;
  font-size: 14px;
  font-weight: 500;
  color: var(--cm-muted);
  cursor: pointer;
  border-bottom: 2px solid transparent;
  margin-bottom: -1px;
  transition: color 0.14s ease, border-color 0.14s ease;
}

.profile-tab:hover {
  color: var(--cm-ink);
}

.profile-tab.active {
  color: var(--cm-ink);
  font-weight: 600;
  border-bottom-color: var(--cm-ink);
}

.section-card {
  padding: 24px;
}

.avatar-editor {
  display: flex;
  align-items: flex-start;
  gap: 20px;
  flex-wrap: wrap;
}

.avatar-controls {
  flex: 1;
  min-width: 260px;
  display: grid;
  gap: 10px;
}

.avatar-actions {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
}

.sr-only-input {
  display: none;
}

.avatar-hint {
  margin: 0;
  font-size: 12.5px;
  color: var(--cm-muted);
}

.preset-row {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.preset-btn {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 5px 10px 5px 6px;
  border-radius: 8px;
  border: 1px solid var(--cm-border);
  background: #ffffff;
  color: var(--cm-ink-2);
  font-size: 12.5px;
  cursor: pointer;
  transition: border-color 0.14s ease, background 0.14s ease;
}

.preset-btn:hover {
  border-color: var(--cm-ink-2);
  background: var(--cm-surface-soft);
}

.preset-btn.selected {
  border-color: var(--cm-ink);
  background: var(--cm-surface-soft);
  font-weight: 600;
  color: var(--cm-ink);
}

.profile-form {
  display: grid;
  gap: 18px;
}

.field {
  display: grid;
  gap: 7px;
}

.field label {
  font-size: 13px;
  font-weight: 600;
  color: var(--cm-ink-2);
}

.option-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(210px, 1fr));
  gap: 10px;
}

.choice-card {
  text-align: left;
  padding: 13px 14px;
  border-radius: 10px;
  border: 1px solid var(--cm-border);
  background: #ffffff;
  cursor: pointer;
  display: grid;
  gap: 4px;
  transition: border-color 0.14s ease, background 0.14s ease;
}

.choice-card strong {
  font-size: 13.5px;
  color: var(--cm-ink);
}

.choice-card span {
  font-size: 12px;
  line-height: 1.45;
  color: var(--cm-muted);
}

.choice-card:hover {
  border-color: #a1a1aa;
}

.choice-card.selected {
  border-color: var(--cm-ink);
  background: var(--cm-surface-soft);
}

.slider-wrap {
  display: grid;
  gap: 10px;
  padding: 6px 8px 0;
}

.quick-mins {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.min-btn {
  padding: 4px 10px;
  border-radius: 6px;
  border: 1px solid var(--cm-border);
  background: #ffffff;
  font-size: 12px;
  color: var(--cm-ink-2);
  cursor: pointer;
}

.min-btn.selected {
  border-color: var(--cm-ink);
  background: var(--cm-ink);
  color: #ffffff;
}

.form-foot {
  display: flex;
  justify-content: flex-start;
  padding-top: 4px;
}

.security-grid {
  display: grid;
  grid-template-columns: 1.15fr 1fr;
  gap: 18px;
  align-items: start;
}

.sub-title {
  margin: 0 0 14px;
  font-size: 16px;
  font-weight: 700;
  color: var(--cm-ink);
}

.mini-title {
  margin: 0 0 6px;
  font-size: 14.5px;
  font-weight: 700;
  color: var(--cm-ink);
}

.mini-desc {
  margin: 0 0 14px;
  font-size: 12.8px;
  line-height: 1.55;
  color: var(--cm-muted);
}

.meta-list {
  display: grid;
  gap: 10px;
  margin: 0;
}

.meta-item {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  font-size: 13px;
}

.meta-item dt {
  color: var(--cm-muted);
}

.meta-item dd {
  margin: 0;
  color: var(--cm-ink);
  font-weight: 500;
}

.email-status {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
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

@media (max-width: 860px) {
  .security-grid {
    grid-template-columns: 1fr;
  }
}
</style>
