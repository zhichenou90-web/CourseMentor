<script setup>
import { ref } from 'vue'
import { ElMessage } from 'element-plus'
import http from '../../api/http'
import { questionError } from '../../api/questions'

const props = defineProps({
  courseId: { type: String, required: true }
})
const emit = defineEmits(['close', 'imported'])

const preview = ref(null)
const acceptWarnings = ref(false)
const loading = ref(false)
const confirming = ref(false)
let confirmKey = ''

/** 下载包含标准表头的 UTF-8 CSV 示例模板，便于管理员填写后上传。 */
function downloadTemplate() {
  const header = 'chapterId,knowledgePointId,stem,optionA,optionB,optionC,optionD,correctOptionKey,explanation,difficulty,sourceNote,licenseNote\n'
  const sample = '1,1,"顺序表按位序查找的时间复杂度是？","O(1)","O(n)","O(log n)","O(n^2)","A","顺序表底层为连续数组，可直接通过下标计算地址。",EASY,"自编题","本地演示授权"\n'
  const blob = new Blob(['\uFEFF' + header + sample], { type: 'text/csv;charset=utf-8;' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `course-${props.courseId}-questions-template.csv`
  a.click()
  URL.revokeObjectURL(url)
}

/** 上传 UTF-8 CSV 文件至后端执行逐行格式与归属预检。 */
async function onCsvFile(event) {
  const file = event.target.files?.[0]
  event.target.value = ''
  if (!file) return
  loading.value = true
  preview.value = null
  acceptWarnings.value = false
  confirmKey = crypto.randomUUID()
  try {
    const form = new FormData()
    form.append('file', file)
    const { data } = await http.post(`/admin/courses/${props.courseId}/question-imports/preview`, form)
    preview.value = data.data
  } catch (err) {
    ElMessage.error(questionError(err, 'CSV 预检失败'))
  } finally {
    loading.value = false
  }
}

/** 确认将通过预检的批次整批写入课程草稿题库。 */
async function confirmImport() {
  if (!preview.value?.previewId) return
  confirming.value = true
  try {
    const { data } = await http.post(
      `/admin/courses/${props.courseId}/question-imports/confirm`,
      { previewId: preview.value.previewId, acceptDuplicateWarnings: acceptWarnings.value },
      { headers: { 'Idempotency-Key': confirmKey } }
    )
    ElMessage.success(`已成功导入 ${data.data.importedCount} 道草稿题目`)
    emit('imported')
    emit('close')
  } catch (err) {
    ElMessage.error(questionError(err, '批量写入失败'))
  } finally {
    confirming.value = false
  }
}
</script>

<template>
  <el-dialog :model-value="true" title="纯文本单选题 CSV 批量导入预检" width="min(94vw, 720px)"
             :close-on-click-modal="false" @close="emit('close')">
    <div class="csv-top">
      <el-button size="small" @click="downloadTemplate">下载 UTF-8 CSV 模板</el-button>
      <label class="pick-btn">
        <input type="file" accept=".csv,text/csv" hidden @change="onCsvFile" />
        <span>{{ loading ? '预检中…' : '选择 CSV 文件并预检' }}</span>
      </label>
    </div>
    <p class="hint">
      表头须为：<code>chapterId,knowledgePointId,stem,optionA,optionB,optionC,optionD,correctOptionKey,explanation,difficulty,sourceNote,licenseNote</code>。带图题目请使用单题表单录入并粘贴截图。
    </p>

    <div v-if="preview" class="preview-box">
      <div class="summary">
        <el-tag type="success">有效行：{{ preview.validCount }}</el-tag>
        <el-tag :type="preview.invalidCount > 0 ? 'danger' : 'info'">错误行：{{ preview.invalidCount }}</el-tag>
        <el-tag :type="preview.warnings.length > 0 ? 'warning' : 'info'">疑似重复：{{ preview.warnings.length }}</el-tag>
      </div>

      <div v-if="preview.rowErrors.length" class="err-box">
        <h4>校验失败明细（修正后请重新上传）</h4>
        <el-table :data="preview.rowErrors" size="small" max-height="220">
          <el-table-column prop="rowNo" label="行号" width="70" />
          <el-table-column prop="field" label="字段" width="140" />
          <el-table-column prop="message" label="原因" />
        </el-table>
      </div>

      <div v-if="preview.warnings.length" class="warn-box">
        <h4>疑似重复预警</h4>
        <ul>
          <li v-for="(w, i) in preview.warnings" :key="i">第 {{ w.rowNo }} 行：{{ w.message }}</li>
        </ul>
        <el-checkbox v-model="acceptWarnings">我已确认上述重复提示，仍继续导入草稿</el-checkbox>
      </div>
    </div>

    <template #footer>
      <el-button :disabled="confirming" @click="emit('close')">关闭</el-button>
      <el-button type="primary" :loading="confirming"
                 :disabled="!preview?.previewId || (preview.warnings.length > 0 && !acceptWarnings)"
                 @click="confirmImport">
        确认写入草稿（{{ preview?.validCount || 0 }} 道）
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.csv-top { display: flex; gap: 12px; align-items: center; margin-bottom: 10px; }
.pick-btn { display: inline-flex; align-items: center; padding: 6px 14px; background: var(--cm-primary); color: #fff; border-radius: 6px; cursor: pointer; font-size: 13px; }
.pick-btn:hover { background: var(--cm-primary-hover); }
.hint { font-size: 12px; color: var(--cm-muted); word-break: break-all; }
.preview-box { display: grid; gap: 12px; margin-top: 12px; }
.summary { display: flex; gap: 10px; }
.err-box h4, .warn-box h4 { margin: 0 0 6px; font-size: 14px; }
.warn-box ul { margin: 0 0 8px; padding-left: 18px; color: var(--cm-warning); font-size: 13px; }
</style>
