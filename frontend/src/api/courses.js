import http from './http'

export const courseStates = {
  DRAFT: { label: '草稿', tone: 'info' },
  PUBLISHED: { label: '已发布', tone: 'success' },
  UNPUBLISHED: { label: '已下架', tone: 'warning' }
}

/** 调用对应角色的课程列表接口并解包分页数据。 */
export async function getCourses(base, params) {
  const { data } = await http.get(base, { params })
  return data.data
}

/** 分页查询学生本人已收藏或有学习记录的课程列表（支持状态与关键词过滤）。 */
export async function getLearningCourses(params) {
  const { data } = await http.get('/me/learning-courses', { params })
  return data.data
}

/** 幂等收藏指定已发布课程到「我的课程」。 */
export async function bookmarkCourse(courseId) {
  const { data } = await http.put(`/me/courses/${courseId}/bookmark`)
  return data.data
}

/** 幂等移出本人收藏的课程（不影响历史学习记录）。 */
export async function unbookmarkCourse(courseId) {
  await http.delete(`/me/courses/${courseId}/bookmark`)
}

/** 将接口问题详情和资源依赖数量整理成可展示的提示。 */
export function courseError(error) {
  const problem = error.response?.data
  if (!problem?.dependencies) return problem?.detail || '请求未完成，请检查服务连接后重试。'
  const { documents, chunks, questions } = problem.dependencies
  return `${problem.detail}（资料 ${documents} 份、切片 ${chunks} 条、题目 ${questions} 道）`
}
