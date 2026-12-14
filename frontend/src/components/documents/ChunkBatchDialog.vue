<script setup>
import { computed, ref } from 'vue'
import http from '../../api/http'
import { documentError } from '../../api/documents'

const props = defineProps({
  batch: { type: Object, required: true },
  chapters: { type: Array, required: true }
})
const emit = defineEmits(['close', 'saved'])
const approving = computed(() => props.batch.decision === 'APPROVE')
const activeChapters = computed(() => props.chapters.filter(chapter => chapter.enabled))
const needsAssignment = computed(() => props.batch.chunks.some(item =>
  !activeChapters.value.find(chapter => chapter.chapterId === item.chapterId)
    ?.knowledgePoints.some(point => point.enabled && point.knowledgePointId === item.knowledgePointId)))
const assign = ref(needsAssignment.value)
const firstChapterId = props.batch.chunks[0].chapterId
const chapterId = ref(props.batch.chunks.every(item => item.chapterId === firstChapterId)
  && activeChapters.value.some(chapter => chapter.chapterId === firstChapterId) ? firstChapterId : '')
const pointId = ref('')
const points = computed(() => activeChapters.value.find(chapter => chapter.chapterId === chapterId.value)
  ?.knowledgePoints.filter(point => point.enabled) || [])
const canSave = computed(() => !approving.value || !assign.value || (chapterId.value && pointId.value))
const busy = ref(false)
const errorMessage = ref('')
let lastPayload
let requestKey

/** 提交所选候选的修订号，相同请求重试时使用原幂等键。 */
async function save() {
  if (busy.value || !canSave.value) return
  const payload = {
    decision: props.batch.decision,
    items: props.batch.chunks.map(({ chunkId, revision }) => ({ chunkId, expectedRevision: revision }))
  }
  if (approving.value && assign.value) {
    payload.chapterId = chapterId.value
    payload.knowledgePointId = pointId.value
  }
  const signature = JSON.stringify(payload)
  if (signature !== lastPayload) {
    lastPayload = signature
    requestKey = crypto.randomUUID()
  }
  busy.value = true
  errorMessage.value = ''
  try {
    const response = await http.post(props.batch.path + '/knowledge-chunks/batch-review', payload,
      { headers: { 'Idempotency-Key': requestKey } })
    emit('saved', response.data.data.updatedCount, props.batch.decision)
  } catch (error) {
    errorMessage.value = documentError(error)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <el-dialog :model-value="true" :title="approving ? '批量通过' : '批量停用'" width="min(94vw, 550px)"
             :show-close="!busy" :close-on-press-escape="!busy" :close-on-click-modal="false" @close="emit('close')">
    <form id="chunk-batch-form" class="batch-form" @submit.prevent="save">
      <p v-if="approving">确认已核对所选 {{ batch.chunks.length }} 条切片的内容和归属。</p>
      <p v-else>所选 {{ batch.chunks.length }} 条切片将退出待发布范围。</p>
      <template v-if="approving">
        <el-checkbox v-model="assign" :disabled="needsAssignment || busy">统一指定章节和知识点</el-checkbox>
        <p v-if="needsAssignment">有切片缺少有效归属，请为同一知识点下的切片分批通过。</p>
        <p v-else-if="!assign">将沿用各切片已有的归属。</p>
        <div v-if="assign" class="assignment">
          <label>所属章节
            <el-select v-model="chapterId" aria-label="批量所属章节" placeholder="选择章节" :disabled="busy"
                       @change="pointId = ''">
              <el-option v-for="chapter in activeChapters" :key="chapter.chapterId"
                         :value="chapter.chapterId" :label="chapter.title" />
            </el-select>
          </label>
          <label>所属知识点
            <el-select v-model="pointId" aria-label="批量所属知识点" placeholder="选择知识点"
                       :disabled="busy || !chapterId">
              <el-option v-for="point in points" :key="point.knowledgePointId"
                         :value="point.knowledgePointId" :label="point.title" />
            </el-select>
          </label>
        </div>
      </template>
      <p v-if="errorMessage" role="alert" class="error">{{ errorMessage }}</p>
    </form>
    <template #footer>
      <el-button :disabled="busy" @click="emit('close')">取消</el-button>
      <el-button :type="approving ? 'primary' : 'danger'" :disabled="!canSave" :loading="busy"
                 native-type="submit" form="chunk-batch-form">{{ approving ? '确认通过' : '确认停用' }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.batch-form,.assignment label { display: grid; gap: 8px; }
.batch-form p { margin: 0; }
.assignment { display: grid; grid-template-columns: repeat(auto-fit, minmax(160px, 1fr)); gap: 12px; }
.error { color: var(--cm-danger); }
</style>
