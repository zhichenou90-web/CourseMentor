import http from './http'

/** 难度枚举的中文文案与标签色调。 */
export const difficultyLabels = {
  EASY: { label: '基础', tone: 'success' },
  MEDIUM: { label: '中等', tone: 'warning' },
  HARD: { label: '较难', tone: 'danger' }
}

/** 题目审核状态枚举的中文文案与标签色调。 */
export const reviewLabels = {
  DRAFT: { label: '草稿', tone: 'info' },
  PENDING_REVIEW: { label: '待审核', tone: 'warning' },
  APPROVED: { label: '审核通过', tone: 'success' },
  RETURNED: { label: '已退回', tone: 'danger' }
}

/** 题目发布状态枚举的中文文案与标签色调。 */
export const availabilityLabels = {
  UNPUBLISHED: { label: '未发布', tone: 'info' },
  PUBLISHED: { label: '已发布', tone: 'success' },
  DISABLED: { label: '已下架', tone: 'danger' }
}

/** 将后端返回的 RFC 9457 问题详情整理为可读的中文提示。 */
export function questionError(error, fallback = '操作未完成，请稍后重试。') {
  const problem = error?.response?.data
  if (problem?.fieldErrors?.length) {
    return problem.fieldErrors.map(item => `${item.field}: ${item.message}`).join('；')
  }
  return problem?.detail || fallback
}

/** 构造管理端题库图片预览地址。 */
export function adminAssetUrl(courseId, assetId) {
  return `/api/v1/admin/courses/${courseId}/question-assets/${assetId}`
}

/** 构造学生端受权题库图片预览地址。 */
export function studentAssetUrl(courseId, assetId) {
  return `/api/v1/courses/${courseId}/question-assets/${assetId}`
}

/** 上传一张题库静态配图（支持文件选择或剪贴板粘贴截图），返回资产信息。 */
export async function uploadQuestionAsset(courseId, file, altText = '') {
  const form = new FormData()
  form.append('file', file)
  if (altText && altText.trim()) form.append('altText', altText.trim())
  const { data } = await http.post(`/admin/courses/${courseId}/question-assets`, form)
  return data.data
}

/** 格式化 ISO 时间为本地可读日期时间字符串。 */
export function formatDateTime(value) {
  if (!value) return '—'
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return String(value)
  return d.toLocaleString('zh-CN', { hour12: false })
}
