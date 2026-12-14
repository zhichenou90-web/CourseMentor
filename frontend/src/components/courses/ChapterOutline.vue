<script setup>
import { ref, watch } from 'vue'

const props = defineProps({ chapters: { type: Array, required: true }, admin: Boolean })
defineEmits(['edit-chapter', 'add-point', 'edit-point'])

const expandedNames = ref([])

/** 默认展开前两章，方便管理端快速核验同时避免长页过度展开。 */
function resetDefaultExpanded() {
  expandedNames.value = (props.chapters || []).slice(0, 2).map(ch => String(ch.chapterId))
}

/** 一键展开全部章节或全部收起。 */
function toggleAll() {
  if (expandedNames.value.length >= (props.chapters || []).length) {
    expandedNames.value = []
  } else {
    expandedNames.value = (props.chapters || []).map(ch => String(ch.chapterId))
  }
}

watch(() => props.chapters, resetDefaultExpanded, { immediate: true })
</script>

<template>
  <el-empty v-if="!chapters.length" description="暂无章节" />
  <div v-else class="outline-wrap">
    <div class="outline-toolbar">
      <span class="outline-count">共 {{ chapters.length }} 章</span>
      <el-button size="small" text type="primary" @click="toggleAll">
        {{ expandedNames.length >= chapters.length ? '全部收起' : '全部展开' }}
      </el-button>
    </div>

    <el-collapse v-model="expandedNames" class="outline-collapse">
      <el-collapse-item v-for="chapter in chapters" :key="chapter.chapterId" :name="String(chapter.chapterId)">
        <template #title>
          <div class="chapter-title-row">
            <span class="chapter-name">{{ chapter.title }}</span>
            <span class="chapter-meta">
              {{ chapter.knowledgePoints?.length || 0 }} 个知识点
              <template v-if="admin"> · 排序 {{ chapter.sortOrder }} · {{ chapter.enabled ? '启用' : '停用' }}</template>
            </span>
          </div>
        </template>

        <div v-if="admin" class="chapter-actions">
          <el-button size="small" @click="$emit('edit-chapter', chapter)">编辑章节</el-button>
          <el-button size="small" type="primary" plain @click="$emit('add-point', chapter)">+ 新增知识点</el-button>
        </div>

        <ul v-if="chapter.knowledgePoints.length" class="point-list">
          <li v-for="point in chapter.knowledgePoints" :key="point.knowledgePointId" class="point-item">
            <span class="point-name">{{ point.title }}</span>
            <span v-if="admin" class="point-actions">
              <el-tag v-if="!point.enabled" size="small" type="info">停用</el-tag>
              <el-button class="edit-point-btn" link type="primary" size="small" @click="$emit('edit-point', chapter, point)">
                编辑知识点
              </el-button>
            </span>
          </li>
        </ul>
        <p v-else class="empty-points">暂无知识点</p>
      </el-collapse-item>
    </el-collapse>
  </div>
</template>

<style scoped>
.outline-wrap {
  display: grid;
  gap: 10px;
}

.outline-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 2px 4px;
}

.outline-count {
  font-size: 12.5px;
  color: var(--cm-muted);
  font-weight: 600;
}

.outline-collapse {
  border: 1px solid var(--cm-border);
  border-radius: 10px;
  overflow: hidden;
  background: var(--cm-surface);
}

.outline-collapse :deep(.el-collapse-item__header) {
  padding: 10px 14px;
  min-height: 48px;
  height: auto;
  background: #faf7f2;
  border-bottom: 1px solid var(--cm-border);
}

.outline-collapse :deep(.el-collapse-item__content) {
  padding: 12px 16px;
}

.chapter-title-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex: 1;
  min-width: 0;
  padding-right: 10px;
  flex-wrap: wrap;
}

.chapter-name {
  font-family: var(--cm-font-serif);
  font-size: 15px;
  font-weight: 700;
  color: var(--cm-ink);
}

.chapter-meta {
  font-size: 12px;
  color: var(--cm-muted);
}

.chapter-actions {
  display: flex;
  gap: 8px;
  margin-bottom: 10px;
}

.point-list {
  list-style: none;
  margin: 0;
  padding: 0;
}

.point-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 8px 6px;
  border-top: 1px dashed var(--cm-border);
  border-radius: 6px;
}

.point-item:first-child {
  border-top: 0;
}

.point-item:hover {
  background: var(--cm-primary-soft);
}

.point-name {
  color: var(--cm-ink-2);
  font-size: 13.5px;
}

.point-actions {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

@media (hover: hover) {
  .edit-point-btn {
    opacity: 0.15;
    transition: opacity 0.15s ease;
  }

  .point-item:hover .edit-point-btn,
  .point-item:focus-within .edit-point-btn {
    opacity: 1;
  }
}

.empty-points {
  margin: 0;
  color: var(--cm-muted);
  font-size: 13px;
}
</style>
