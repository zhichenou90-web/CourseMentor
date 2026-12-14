<script setup>
import { computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { homeFor, useAuthStore } from '../stores/auth'

const router = useRouter()
const auth = useAuthStore()

const homeRoute = computed(() => (auth.user ? { name: homeFor(auth.user.role) } : { name: 'login' }))
const homeLabel = computed(() => (auth.user ? '返回我的工作台' : '返回登录页'))

onMounted(() => {
  if (!auth.user) {
    void auth.restore().catch(() => {})
  }
})

/** 返回上一条浏览记录，不存在前置历史时退回主页。 */
function goBack() {
  if (window.history.length > 1) {
    router.back()
  } else {
    void router.replace(homeRoute.value)
  }
}
</script>

<template>
  <div class="nf-stage">
    <div class="nf-card">
      <span class="nf-code">404</span>
      <h1>页面不存在或链接已失效</h1>
      <p>你访问的页面地址无效、已调整位置，或者当前账号无权访问对应入口。</p>
      <div class="nf-actions">
        <el-button type="primary" @click="router.replace(homeRoute)">{{ homeLabel }}</el-button>
        <el-button @click="goBack">返回上一页</el-button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.nf-stage {
  min-height: 100vh;
  background-color: #fafafa;
  background-image: radial-gradient(#e4e4e7 1px, transparent 1px);
  background-size: 24px 24px;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
}

.nf-card {
  width: 100%;
  max-width: 440px;
  background: #ffffff;
  border: 1px solid var(--cm-border);
  border-radius: 14px;
  padding: 36px 30px;
  text-align: center;
  box-shadow: var(--cm-shadow-md);
}

.nf-code {
  display: inline-block;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 13px;
  font-weight: 700;
  color: var(--cm-primary);
  background: var(--cm-surface-soft);
  border: 1px solid var(--cm-border);
  border-radius: 6px;
  padding: 3px 10px;
  margin-bottom: 12px;
}

.nf-card h1 {
  margin: 0 0 8px;
  font-size: 20px;
  font-weight: 700;
  color: var(--cm-ink);
}

.nf-card p {
  margin: 0 0 22px;
  font-size: 13.5px;
  line-height: 1.65;
  color: var(--cm-muted);
}

.nf-actions {
  display: flex;
  justify-content: center;
  gap: 10px;
  flex-wrap: wrap;
}
</style>
