<script setup>
import { computed, ref, watch } from 'vue'
import { documentData, documentError } from '../../api/documents'

const props = defineProps({ versionPath: { type: String, required: true } })
const page = ref()
const count = ref(0)
const loading = ref(false)
const errorMessage = ref('')
let requestNumber = 0
const link = computed(() => `/api/v1${props.versionPath}/original#page=${page.value?.pdfPage || 1}`)

/** 按物理页序读取解析正文，忽略被后续翻页替换的请求。 */
async function load(number = 1) {
  const request = ++requestNumber
  errorMessage.value = ''
  loading.value = true
  try {
    const result = await documentData(props.versionPath + '/parsed-pages', { page: number, pageSize: 1 })
    if (request === requestNumber) {
      count.value = result.total
      page.value = result.items[0]
    }
  } catch (error) {
    if (request === requestNumber) errorMessage.value = documentError(error)
  } finally {
    if (request === requestNumber) loading.value = false
  }
}

watch(() => props.versionPath, () => void load(), { immediate: true })
</script>

<template>
  <section class="preview">
    <h2>按页预览</h2>
    <p v-if="errorMessage" role="alert" class="error">
      {{ errorMessage }} <el-button link type="primary" @click="load(page?.pdfPage || 1)">重试</el-button>
    </p>
    <div v-else v-loading="loading" class="page">
      <div v-if="page" class="toolbar">
        <strong>PDF 第 {{ page.pdfPage }} 页</strong>
        <span v-if="page.printedPageLabel">页签 {{ page.printedPageLabel }}</span>
        <a :href="link" target="_blank" rel="noopener">打开该页原件</a>
      </div>
      <p v-for="warning in page?.warnings || []" :key="warning" class="warning">{{ warning }}</p>
      <pre v-if="page?.text">{{ page.text }}</pre>
    </div>
    <el-pagination v-if="count > 1" background layout="total, prev, pager, next, jumper" :total="count" :page-size="1"
                   :current-page="page?.pdfPage || 1" @current-change="load" />
  </section>
</template>

<style scoped>
.preview { display: grid; gap: 10px; }
h2 { margin: 0; font-size: 21px; font-family: var(--cm-font-serif); color: var(--cm-ink); }
.page { min-height: 92px; padding: 16px; border: 1px solid var(--cm-border); border-radius: 10px; background: var(--cm-surface); }
.toolbar { display: flex; flex-wrap: wrap; align-items: center; gap: 14px; }
.toolbar a { color: var(--cm-primary); }
.warning { color: var(--cm-warning); }
pre { white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.65; margin: 12px 0 0; }
.error { color: var(--cm-danger); }
</style>
