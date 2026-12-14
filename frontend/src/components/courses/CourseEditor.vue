<script setup>
import { ref } from 'vue'
import { courseError } from '../../api/courses'

const props = defineProps({
  title: { type: String, required: true },
  kind: { type: String, required: true },
  entry: Object,
  save: { type: Function, required: true }
})
const emit = defineEmits(['close'])
const name = ref(props.entry?.title ?? '')
const description = ref(props.entry?.description ?? '')
const sortOrder = ref(props.entry?.sortOrder ?? 0)
const enabled = ref(props.entry?.enabled ?? true)
const errorMessage = ref('')
const busy = ref(false)

/** 校验目录表单，提交编辑所基于的修订号并处理保存结果。 */
async function submit() {
  if (busy.value) return
  if (!name.value.trim()) {
    errorMessage.value = '请输入名称。'
    return
  }
  if (props.kind === 'chapter' && !Number.isInteger(sortOrder.value)) {
    errorMessage.value = '请输入有效的排序值。'
    return
  }
  const body = { title: name.value.trim() }
  if (props.kind === 'course') body.description = description.value.trim() || null
  if (props.kind === 'chapter') body.sortOrder = sortOrder.value
  if (props.entry) {
    body.expectedRevision = props.entry.revision
    if (props.kind !== 'course') body.enabled = enabled.value
  }
  errorMessage.value = ''
  busy.value = true
  try {
    await props.save(body)
    emit('close')
  } catch (error) {
    errorMessage.value = courseError(error)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <el-dialog :model-value="true" :title="title" width="min(92vw, 480px)"
             :close-on-click-modal="false" :close-on-press-escape="!busy" :show-close="!busy" @close="emit('close')">
    <form class="editor" @submit.prevent="submit">
      <label for="course-editor-name">名称</label>
      <el-input id="course-editor-name" v-model="name" maxlength="128" required />
      <template v-if="kind === 'course'">
        <label for="course-editor-description">简介</label>
        <el-input id="course-editor-description" v-model="description" type="textarea" :rows="4" maxlength="4000" />
      </template>
      <template v-if="kind === 'chapter'">
        <label for="course-editor-order">排序值</label>
        <el-input-number id="course-editor-order" v-model="sortOrder" :min="0" :max="2147483647" :precision="0" />
      </template>
      <el-checkbox v-if="entry && kind !== 'course'" v-model="enabled">启用</el-checkbox>
      <p v-if="errorMessage" class="error" role="alert">{{ errorMessage }}</p>
      <div class="actions">
        <el-button :disabled="busy" @click="emit('close')">取消</el-button>
        <el-button type="primary" native-type="submit" :loading="busy">保存</el-button>
      </div>
    </form>
  </el-dialog>
</template>

<style scoped>
.editor { display: grid; gap: 10px; }
.actions { display: flex; justify-content: flex-end; margin-top: 12px; }
.error { color: var(--cm-danger); margin: 0; }
</style>
