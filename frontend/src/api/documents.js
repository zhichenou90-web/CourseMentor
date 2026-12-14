import http from './http'

export const jobLabels = {
  QUEUED: '待处理',
  RUNNING: '解析中',
  SUCCEEDED: '解析完成',
  FAILED: '解析失败'
}

export const availabilityLabels = {
  UNPUBLISHED: '未发布',
  PUBLISHED: '已发布',
  DISABLED: '已停用'
}

export const formatLabels = {
  PDF: { label: 'PDF 讲义', short: 'PDF', tone: 'info' },
  PPTX: { label: 'PPTX 课件', short: 'PPTX', tone: 'warning' },
  DOCX: { label: 'DOCX 文档', short: 'DOCX', tone: 'primary' },
  MD: { label: 'Markdown 笔记', short: 'MD', tone: 'success' },
  TXT: { label: '纯文本讲义', short: 'TXT', tone: 'info' },
  IMAGE: { label: '课程配图', short: '图片', tone: '' }
}

/** 根据原始文件格式返回可展示的中文徽标文案与样式。 */
export function resolveFormatMeta(sourceFormat) {
  const key = String(sourceFormat || 'PDF').toUpperCase()
  return formatLabels[key] || formatLabels.PDF
}

/** 结合服务端字段推断网页内阅读器类型（PDF / MARKDOWN / TEXT / IMAGE）。 */
export function resolvePreviewType(entry) {
  if (entry?.previewType) return entry.previewType
  const fmt = String(entry?.sourceFormat || 'PDF').toUpperCase()
  if (fmt === 'MD') return 'MARKDOWN'
  if (fmt === 'TXT') return 'TEXT'
  if (fmt === 'IMAGE') return 'IMAGE'
  return 'PDF'
}

/** 生成指定课程的管理员 API 路径。 */
export function documentBase(courseId) {
  return `/admin/courses/${courseId}`
}

/** 读取资料模块的数据载荷，并统一处理 Axios 响应包装。 */
export async function documentData(path, params) {
  const { data } = await http.get(path, { params })
  return data.data
}

/** 返回适合在资料页面显示的服务端错误。 */
export function documentError(error) {
  return error.response?.data?.detail || '操作未完成，请检查连接后重试。'
}
