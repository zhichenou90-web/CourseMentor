<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import http from '../../api/http'
import { adminAssetUrl, questionError, uploadQuestionAsset } from '../../api/questions'

const props = defineProps({
  courseId: { type: String, required: true },
  chapters: { type: Array, default: () => [] },
  editing: { type: Object, default: null },
  mode: { type: String, default: 'create' } // 'create' | 'edit' | 'new-version'
})
const emit = defineEmits(['close', 'saved'])

const saving = ref(false)
const uploadingTarget = ref('')
const previewUrl = ref('')
const altDraft = ref('')

const form = reactive({
  chapterId: '',
  knowledgePointId: '',
  stem: '',
  stemImages: [],
  options: [
    { key: 'A', text: '', imageAssetId: null, imageAltText: '' },
    { key: 'B', text: '', imageAssetId: null, imageAltText: '' },
    { key: 'C', text: '', imageAssetId: null, imageAltText: '' },
    { key: 'D', text: '', imageAssetId: null, imageAltText: '' }
  ],
  correctOptionKey: 'A',
  explanation: '',
  explanationImages: [],
  difficulty: 'MEDIUM',
  sourceNote: '课程自编练习题',
  licenseNote: '本地教学与答辩演示使用'
})

const dialogTitle = computed(() => {
  if (props.mode === 'edit') return `编辑题目草稿 #${props.editing?.questionId}（v${props.editing?.versionNo}）`
  if (props.mode === 'new-version') return `基于 v${props.editing?.versionNo} 新建修订草稿`
  return '新增正式单选题（支持贴图）'
})

const activeChapters = computed(() => props.chapters.filter(c => c.enabled !== false))
const availablePoints = computed(() => {
  const ch = activeChapters.value.find(c => String(c.chapterId) === String(form.chapterId))
  return (ch?.knowledgePoints || []).filter(p => p.enabled !== false)
})

/** 按当前打开模式初始化表单字段，编辑或修订时回填原题目数据。 */
function initForm() {
  const src = props.editing
  if (src) {
    form.chapterId = String(src.chapterId || '')
    form.knowledgePointId = String(src.knowledgePointId || '')
    form.stem = src.stem || ''
    form.stemImages = (src.stemImages || []).map(i => ({ assetId: i.assetId, altText: i.altText || '' }))
    form.options = (src.options || []).map(o => ({
      key: o.key, text: o.text, imageAssetId: o.imageAssetId || null, imageAltText: o.imageAltText || ''
    }))
    form.correctOptionKey = src.correctOptionKey || 'A'
    form.explanation = src.explanation || ''
    form.explanationImages = (src.explanationImages || []).map(i => ({ assetId: i.assetId, altText: i.altText || '' }))
    form.difficulty = src.difficulty || 'MEDIUM'
    form.sourceNote = src.sourceNote || ''
    form.licenseNote = src.licenseNote || ''
    return
  }
  const firstCh = activeChapters.value[0]
  form.chapterId = firstCh ? String(firstCh.chapterId) : ''
  const firstPt = firstCh?.knowledgePoints?.find(p => p.enabled !== false)
  form.knowledgePointId = firstPt ? String(firstPt.knowledgePointId) : ''
}

watch(() => [props.editing, props.mode], initForm, { immediate: true })

/** 切换章节时自动校验并重置所属知识点选择。 */
function onChapterChange() {
  if (!availablePoints.value.some(p => String(p.knowledgePointId) === String(form.knowledgePointId))) {
    form.knowledgePointId = availablePoints.value[0] ? String(availablePoints.value[0].knowledgePointId) : ''
  }
}

/** 为单选题追加一个新的选项（上限 6 个）。 */
function addOption() {
  if (form.options.length >= 6) return
  const nextKey = String.fromCharCode(65 + form.options.length)
  form.options.push({ key: nextKey, text: '', imageAssetId: null, imageAltText: '' })
}

/** 移除多余选项并保证至少保留 2 个选项。 */
function removeOption(idx) {
  if (form.options.length <= 2) return
  const removed = form.options.splice(idx, 1)[0]
  if (form.correctOptionKey === removed.key) {
    form.correctOptionKey = form.options[0].key
  }
}

/** 上传单张图片并挂载到题干、解析或指定选项槽位。 */
async function handleUploadFile(target, file) {
  if (!file) return
  uploadingTarget.value = target
  try {
    const asset = await uploadQuestionAsset(props.courseId, file, altDraft.value)
    altDraft.value = ''
    if (target === 'stem') {
      if (form.stemImages.length >= 4) {
        ElMessage.warning('题干最多附带 4 张配图')
        return
      }
      form.stemImages.push({ assetId: asset.assetId, altText: asset.altText || '' })
    } else if (target === 'explanation') {
      if (form.explanationImages.length >= 4) {
        ElMessage.warning('解析最多附带 4 张配图')
        return
      }
      form.explanationImages.push({ assetId: asset.assetId, altText: asset.altText || '' })
    } else if (target.startsWith('opt-')) {
      const idx = Number(target.slice(4))
      if (form.options[idx]) {
        form.options[idx].imageAssetId = asset.assetId
        form.options[idx].imageAltText = asset.altText || ''
      }
    }
    ElMessage.success('图片已上传（仅作为题库静态媒体保存，不进入向量库）')
  } catch (err) {
    ElMessage.error(questionError(err, '图片上传失败'))
  } finally {
    uploadingTarget.value = ''
  }
}

/** 处理文件选择器变更并触发上传。 */
function onFileInput(target, event) {
  const file = event.target.files?.[0]
  event.target.value = ''
  if (file) void handleUploadFile(target, file)
}

/** 拦截题干/解析/选项输入区的 Ctrl+V 剪贴板图片事件并直接上传。 */
function onPasteImage(target, event) {
  const items = event.clipboardData?.items || []
  for (const item of items) {
    if (item.type?.startsWith('image/')) {
      const file = item.getAsFile()
      if (file) {
        event.preventDefault()
        void handleUploadFile(target, file)
        return
      }
    }
  }
}

/** 构造后端要求的草稿载荷并执行提交。 */
async function submit() {
  if (!form.chapterId || !form.knowledgePointId) {
    ElMessage.warning('请选择有效的章节与知识点')
    return
  }
  const cleanOptions = form.options
    .map(o => ({ key: o.key.trim().toUpperCase(), text: o.text.trim(), imageAssetId: o.imageAssetId || null }))
    .filter(o => o.key && o.text)
  if (cleanOptions.length < 2) {
    ElMessage.warning('请至少填写两个有效选项')
    return
  }
  if (!cleanOptions.some(o => o.key === form.correctOptionKey)) {
    ElMessage.warning('标准答案必须指向一个已填写内容的选项')
    return
  }
  const draft = {
    chapterId: String(form.chapterId),
    knowledgePointId: String(form.knowledgePointId),
    questionType: 'SINGLE_CHOICE',
    stem: form.stem.trim(),
    stemImageAssetIds: form.stemImages.map(i => i.assetId),
    options: cleanOptions,
    correctOptionKey: form.correctOptionKey,
    explanation: form.explanation.trim(),
    explanationImageAssetIds: form.explanationImages.map(i => i.assetId),
    difficulty: form.difficulty,
    sourceNote: form.sourceNote.trim(),
    licenseNote: form.licenseNote.trim()
  }

  saving.value = true
  try {
    if (props.mode === 'create') {
      await http.post(`/admin/courses/${props.courseId}/questions`, draft)
      ElMessage.success('已创建题目草稿')
    } else if (props.mode === 'edit') {
      await http.patch(
        `/admin/courses/${props.courseId}/questions/${props.editing.questionId}/versions/${props.editing.versionId}`,
        { expectedRevision: props.editing.revision, ...draft }
      )
      ElMessage.success('已保存草稿修改')
    } else {
      await http.post(
        `/admin/courses/${props.courseId}/questions/${props.editing.questionId}/versions`,
        { baseVersionId: props.editing.versionId, draft },
        { headers: { 'Idempotency-Key': crypto.randomUUID() } }
      )
      ElMessage.success('已创建新修订草稿版本')
    }
    emit('saved')
    emit('close')
  } catch (err) {
    ElMessage.error(questionError(err, '题目保存失败'))
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <el-drawer
    :model-value="true"
    :title="dialogTitle"
    size="min(96vw, 780px)"
    :close-on-click-modal="false"
    @close="emit('close')"
  >
    <div class="drawer-scroll-body">
      <el-alert type="info" :closable="false" class="tip"
                title="提示：在题干、选项或解析输入框中可直接按 Ctrl+V 粘贴习题截图，自动上传并挂载配图（题库图片仅静态存储，不向量化）。" />

      <el-form label-position="top" class="q-form">
      <div class="grid-3">
        <el-form-item label="所属章节" required>
          <el-select v-model="form.chapterId" placeholder="选择章节" @change="onChapterChange">
            <el-option v-for="ch in activeChapters" :key="ch.chapterId" :label="ch.title" :value="String(ch.chapterId)" />
          </el-select>
        </el-form-item>
        <el-form-item label="所属知识点" required>
          <el-select v-model="form.knowledgePointId" placeholder="选择知识点">
            <el-option v-for="pt in availablePoints" :key="pt.knowledgePointId" :label="pt.title" :value="String(pt.knowledgePointId)" />
          </el-select>
        </el-form-item>
        <el-form-item label="难度" required>
          <el-select v-model="form.difficulty">
            <el-option label="基础（EASY）" value="EASY" />
            <el-option label="中等（MEDIUM）" value="MEDIUM" />
            <el-option label="较难（HARD）" value="HARD" />
          </el-select>
        </el-form-item>
      </div>

      <el-form-item label="题干内容（支持在此区域 Ctrl+V 粘贴题干截图）" required>
        <el-input v-model="form.stem" type="textarea" :rows="3" maxlength="8000"
                  placeholder="请输入单选题题干，支持直接粘贴截图" @paste="onPasteImage('stem', $event)" />
        <div class="asset-bar">
          <el-input v-model="altDraft" size="small" placeholder="可选：下次上传图片的简述 altText（供错题分析参考）" style="max-width: 340px;" />
          <label class="upload-btn">
            <input type="file" accept="image/png,image/jpeg,image/webp" hidden @change="onFileInput('stem', $event)" />
            <span>{{ uploadingTarget === 'stem' ? '上传中…' : '+ 上传题干配图' }}</span>
          </label>
        </div>
        <div v-if="form.stemImages.length" class="thumb-list">
          <div v-for="(img, idx) in form.stemImages" :key="img.assetId" class="thumb-card">
            <img :src="adminAssetUrl(courseId, img.assetId)" :alt="img.altText || '题干配图'"
                 @click="previewUrl = adminAssetUrl(courseId, img.assetId)" />
            <el-button link type="danger" size="small" @click="form.stemImages.splice(idx, 1)">移除</el-button>
          </div>
        </div>
      </el-form-item>

      <el-form-item label="选项列表与标准答案" required>
        <div class="option-list">
          <div v-for="(opt, idx) in form.options" :key="opt.key" class="option-row">
            <el-radio v-model="form.correctOptionKey" :value="opt.key">{{ opt.key }}</el-radio>
            <el-input v-model="opt.text" placeholder="选项内容（支持 Ctrl+V 粘贴选项配图）"
                      @paste="onPasteImage(`opt-${idx}`, $event)" />
            <label class="upload-btn small">
              <input type="file" accept="image/png,image/jpeg,image/webp" hidden @change="onFileInput(`opt-${idx}`, $event)" />
              <span>{{ uploadingTarget === `opt-${idx}` ? '…' : (opt.imageAssetId ? '换图' : '配图') }}</span>
            </label>
            <img v-if="opt.imageAssetId" class="opt-thumb" :src="adminAssetUrl(courseId, opt.imageAssetId)"
                 @click="previewUrl = adminAssetUrl(courseId, opt.imageAssetId)" />
            <el-button v-if="opt.imageAssetId" link type="danger" size="small" @click="opt.imageAssetId = null">删图</el-button>
            <el-button v-if="form.options.length > 2" link type="info" size="small" @click="removeOption(idx)">删项</el-button>
          </div>
        </div>
        <el-button v-if="form.options.length < 6" size="small" style="margin-top: 8px;" @click="addOption">+ 添加选项</el-button>
      </el-form-item>

      <el-form-item label="答案解析（支持 Ctrl+V 粘贴解析配图）" required>
        <el-input v-model="form.explanation" type="textarea" :rows="3" maxlength="8000"
                  placeholder="请输入标准答案解析与解题思路" @paste="onPasteImage('explanation', $event)" />
        <div class="asset-bar">
          <label class="upload-btn">
            <input type="file" accept="image/png,image/jpeg,image/webp" hidden @change="onFileInput('explanation', $event)" />
            <span>{{ uploadingTarget === 'explanation' ? '上传中…' : '+ 上传解析配图' }}</span>
          </label>
        </div>
        <div v-if="form.explanationImages.length" class="thumb-list">
          <div v-for="(img, idx) in form.explanationImages" :key="img.assetId" class="thumb-card">
            <img :src="adminAssetUrl(courseId, img.assetId)" :alt="img.altText || '解析配图'"
                 @click="previewUrl = adminAssetUrl(courseId, img.assetId)" />
            <el-button link type="danger" size="small" @click="form.explanationImages.splice(idx, 1)">移除</el-button>
          </div>
        </div>
      </el-form-item>

      <div class="grid-2">
        <el-form-item label="题目来源说明" required>
          <el-input v-model="form.sourceNote" maxlength="512" placeholder="如：自编题 / 配套习题册第 2 章" />
        </el-form-item>
        <el-form-item label="使用授权说明" required>
          <el-input v-model="form.licenseNote" maxlength="512" placeholder="如：自编原创 / 本地答辩演示使用" />
        </el-form-item>
      </div>
    </el-form>
    </div>

    <template #footer>
      <div class="drawer-footer">
        <el-button :disabled="saving" @click="emit('close')">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submit">保存草稿</el-button>
      </div>
    </template>
  </el-drawer>

  <el-dialog v-if="previewUrl" :model-value="true" title="题库图片原图预览" width="min(92vw, 760px)" @close="previewUrl = ''">
    <img :src="previewUrl" alt="题库原图" style="max-width: 100%; display: block; margin: 0 auto;" />
  </el-dialog>
</template>

<style scoped>
.drawer-scroll-body { padding-right: 4px; }
.drawer-footer { display: flex; justify-content: flex-end; gap: 10px; width: 100%; }
.tip { margin-bottom: 14px; }
.grid-3 { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 12px; }
.grid-2 { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.asset-bar { display: flex; gap: 10px; align-items: center; margin-top: 8px; flex-wrap: wrap; }
.upload-btn { display: inline-flex; align-items: center; padding: 5px 12px; border: 1px dashed var(--cm-primary-border); border-radius: 6px; color: var(--cm-primary); cursor: pointer; font-size: 13px; background: var(--cm-primary-soft); }
.upload-btn.small { padding: 4px 8px; font-size: 12px; white-space: nowrap; }
.thumb-list { display: flex; gap: 10px; flex-wrap: wrap; margin-top: 8px; }
.thumb-card { display: grid; justify-items: center; gap: 4px; padding: 6px; border: 1px solid var(--cm-border); border-radius: 8px; background: var(--cm-surface); }
.thumb-card img { width: 112px; height: 76px; object-fit: contain; cursor: zoom-in; }
.option-list { display: grid; gap: 8px; width: 100%; }
.option-row { display: flex; align-items: center; gap: 8px; }
.opt-thumb { width: 48px; height: 36px; object-fit: contain; border: 1px solid var(--cm-border); border-radius: 4px; cursor: zoom-in; }
@media (max-width: 720px) {
  .grid-3, .grid-2 { grid-template-columns: minmax(0, 1fr); }
}
</style>
