<script setup>
import { computed, reactive, ref } from 'vue'
import http from '../../api/http'
import { documentBase, documentError } from '../../api/documents'

const props = defineProps({
  courseId: { type: String, required: true },
  path: { type: String, required: true },
  chapters: { type: Array, required: true },
  maxPage: { type: Number, required: true },
  chunk: Object,
  sourceChapter: String,
  suggestedPage: { type: Number, default: 1 }
})
const emit = defineEmits(['close', 'saved'])
const form = reactive({
  title: props.chunk?.title || '',
  kind: props.chunk?.kind || 'FIGURE',
  content: props.chunk?.content || '',
  pdfPageFrom: props.chunk?.pdfPageFrom ?? props.suggestedPage,
  pdfPageTo: props.chunk?.pdfPageTo ?? props.suggestedPage,
  chapterId: props.chunk ? props.chunk.chapterId || '' : props.sourceChapter || '',
  knowledgePointId: props.chunk?.knowledgePointId || ''
})
const points = computed(() => props.chapters.find(chapter => chapter.chapterId === form.chapterId)
  ?.knowledgePoints.filter(point => point.enabled) || [])
const visibleChapters = computed(() => props.chapters.filter(chapter => chapter.enabled))
const busy = ref(false)
const errorMessage = ref('')

/** 只提交当前章节的知识点，编辑时同时传入切片修订号。 */
async function save() {
  if (busy.value) return
  if (!form.title.trim() || !form.content.trim()) {
    errorMessage.value = '请填写切片标题和正文。'
    return
  }
  if (!props.chunk && (!Number.isInteger(form.pdfPageFrom) || !Number.isInteger(form.pdfPageTo)
      || form.pdfPageFrom > form.pdfPageTo || form.pdfPageTo > props.maxPage)) {
    errorMessage.value = '请按 PDF 页序填写有效页范围。'
    return
  }
  busy.value = true
  errorMessage.value = ''
  const common = { title: form.title.trim(), content: form.content.trim(),
    chapterId: form.chapterId || null, knowledgePointId: form.knowledgePointId || null }
  try {
    if (props.chunk) {
      await http.patch(documentBase(props.courseId) + '/knowledge-chunks/' + props.chunk.chunkId,
        { ...common, expectedRevision: props.chunk.revision })
    } else {
      await http.post(props.path + '/knowledge-chunks', { ...common, kind: form.kind,
        pdfPageFrom: form.pdfPageFrom, pdfPageTo: form.pdfPageTo })
    }
    emit('saved')
  } catch (error) {
    errorMessage.value = documentError(error)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <el-dialog :model-value="true" :title="chunk ? '编辑切片' : '手工新增切片'" width="min(94vw, 620px)"
             :show-close="!busy" :close-on-press-escape="!busy" :close-on-click-modal="false" @close="emit('close')">
    <form class="editor" @submit.prevent="save">
      <label for="chunk-title">标题或图表编号</label>
      <el-input id="chunk-title" v-model="form.title" maxlength="180" required />
      <template v-if="!chunk">
        <label for="chunk-kind">类型</label>
        <el-select id="chunk-kind" v-model="form.kind">
          <el-option label="图示说明" value="FIGURE" /><el-option label="表格说明" value="TABLE" />
          <el-option label="正文" value="TEXT" />
        </el-select>
        <div class="pair">
          <label>起始 PDF 页 <el-input-number v-model="form.pdfPageFrom" :min="1" :max="maxPage" :precision="0" /></label>
          <label>结束 PDF 页 <el-input-number v-model="form.pdfPageTo" :min="1" :max="maxPage" :precision="0" /></label>
        </div>
      </template>
      <label for="chunk-content">正文或图表说明</label>
      <el-input id="chunk-content" v-model="form.content" type="textarea" :rows="6" maxlength="4000" required />
      <div class="pair">
        <label>所属章节
          <el-select v-model="form.chapterId" clearable placeholder="待归类" aria-label="所属章节"
                     @change="form.knowledgePointId = ''">
            <el-option v-for="chapter in visibleChapters" :key="chapter.chapterId" :value="chapter.chapterId" :label="chapter.title" />
          </el-select>
        </label>
        <label>所属知识点
          <el-select v-model="form.knowledgePointId" :disabled="!form.chapterId" clearable placeholder="待归类" aria-label="所属知识点">
            <el-option v-for="point in points" :key="point.knowledgePointId" :value="point.knowledgePointId" :label="point.title" />
          </el-select>
        </label>
      </div>
      <p v-if="errorMessage" role="alert" class="error">{{ errorMessage }}</p>
      <div class="actions">
        <el-button :disabled="busy" @click="emit('close')">取消</el-button>
        <el-button type="primary" native-type="submit" :loading="busy">保存</el-button>
      </div>
    </form>
  </el-dialog>
</template>

<style scoped>
.editor { display: grid; gap: 10px; }
.pair { display: grid; grid-template-columns: repeat(auto-fit,minmax(min(180px, 100%),1fr)); gap: 12px; }
.pair label { display: grid; gap: 4px; }
.error { color: var(--cm-danger); margin: 0; }
.actions { display: flex; justify-content: flex-end; }
</style>
