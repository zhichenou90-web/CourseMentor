<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import http from '../api/http'
import { homeFor, useAuthStore } from '../stores/auth'

const router = useRouter()
const auth = useAuthStore()
const loading = ref(false)
const health = ref(null)
const errorMessage = ref('')

const isAdmin = computed(() => auth.user?.role === 'ADMIN')
const backLabel = computed(() => (auth.user ? '← 返回工作台' : '← 返回登录页'))
const hasDetailedDb = computed(() => isAdmin.value && Boolean(health.value?.data?.database?.schema))

/** 刷新三端健康检查状态。 */
async function fetchHealth() {
  loading.value = true
  errorMessage.value = ''
  try {
    const response = await http.get('/health')
    health.value = response.data
  } catch (err) {
    errorMessage.value = err?.response?.data?.detail || err.message || '无法连接后端健康检查接口'
  } finally {
    loading.value = false
  }
}

/** 返回当前登录角色主页或登录页。 */
function goBack() {
  if (auth.user) void router.push({ name: homeFor(auth.user.role) })
  else void router.push({ name: 'login' })
}

onMounted(fetchHealth)
</script>

<template>
  <div class="status-page">
    <header class="cm-topbar">
      <div class="cm-topbar-left">
        <el-button @click="goBack">{{ backLabel }}</el-button>
        <div>
          <h1 class="cm-topbar-title">系统服务连通性诊断</h1>
        </div>
      </div>
      <el-button type="primary" :loading="loading" @click="fetchHealth">重新检测</el-button>
    </header>

    <div class="cm-page-body">
      <div class="cm-card">
        <el-alert v-if="errorMessage" type="error" :title="errorMessage" show-icon :closable="false" style="margin-bottom: 16px;" />

        <el-descriptions v-if="health" :column="2" border>
          <el-descriptions-item label="整体状态">
            <el-tag :type="health.data?.status === 'UP' ? 'success' : 'warning'">
              {{ health.data?.status === 'UP' ? '正常在线（UP）' : (health.data?.status || 'UNKNOWN') }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="追踪标识 (requestId)">
            {{ health.requestId }}
          </el-descriptions-item>
          <el-descriptions-item label="业务数据库">
            {{ health.data?.database?.status || '-' }}
            <template v-if="hasDetailedDb && health.data?.database?.version">
              ({{ health.data.database.version }})
            </template>
          </el-descriptions-item>
          <el-descriptions-item label="智能伴学服务">
            {{ health.data?.aiService?.status || '-' }}
            <template v-if="isAdmin && health.data?.aiService?.pythonVersion">
              (Python {{ health.data.aiService.pythonVersion }})
            </template>
          </el-descriptions-item>
          <template v-if="hasDetailedDb">
            <el-descriptions-item label="数据库与表数">
              {{ health.data.database.schema }} / {{ health.data.database.tableCount ?? '-' }} 张表
            </el-descriptions-item>
            <el-descriptions-item label="本地存储目录">
              raw={{ health.data?.storage?.rawExists }} / parsed={{ health.data?.storage?.parsedExists }} / chroma={{ health.data?.storage?.chromaExists }}
            </el-descriptions-item>
          </template>
        </el-descriptions>
      </div>
    </div>
  </div>
</template>

<style scoped>
.status-page {
  min-height: 100vh;
  background: var(--cm-canvas-bg);
}
</style>
