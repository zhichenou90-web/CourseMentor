<script setup>
import { computed, ref, watch } from 'vue'

const props = defineProps({
  avatarUrl: { type: String, default: '' },
  avatarPreset: { type: String, default: '' },
  displayName: { type: String, default: '' },
  size: { type: [Number, String], default: 32 },
  rounded: { type: [Number, String], default: 9 }
})

const imgFailed = ref(false)

watch(() => props.avatarUrl, () => {
  imgFailed.value = false
})

const presetThemes = {
  'preset:slate': { bg: '#f1f5f9', fg: '#1e293b', border: '#cbd5e1' },
  'preset:teal': { bg: '#ecfdf5', fg: '#065f46', border: '#a7f3d0' },
  'preset:indigo': { bg: '#eef2ff', fg: '#3730a3', border: '#c7d2fe' },
  'preset:moss': { bg: '#f4f7f2', fg: '#3f6212', border: '#d9e5ce' },
  'preset:amber': { bg: '#fffbeb', fg: '#92400e', border: '#fde68a' },
  'preset:plum': { bg: '#faf5ff', fg: '#6b21a8', border: '#e9d5ff' }
}

const initialChar = computed(() => {
  const clean = (props.displayName || '').trim()
  return (clean ? clean.slice(0, 1) : '学').toUpperCase()
})

const boxStyle = computed(() => {
  const px = Number(props.size) || 32
  const radius = Number(props.rounded) || 9
  const theme = presetThemes[props.avatarPreset]
  const base = {
    width: `${px}px`,
    height: `${px}px`,
    borderRadius: `${radius}px`,
    fontSize: `${Math.max(11, Math.round(px * 0.42))}px`
  }
  if (!props.avatarUrl && theme) {
    return {
      ...base,
      backgroundColor: theme.bg,
      color: theme.fg,
      borderColor: theme.border
    }
  }
  return base
})

/** 当自定义头像图片加载异常时自动回退到预设或首字头像。 */
function onImgError() {
  imgFailed.value = true
}
</script>

<template>
  <span class="cm-user-avatar" :style="boxStyle" :title="displayName || '用户头像'">
    <img
      v-if="avatarUrl && !imgFailed"
      :src="avatarUrl"
      :alt="displayName || '头像'"
      class="cm-user-avatar-img"
      @error="onImgError"
    />
    <span v-else class="cm-user-avatar-char">{{ initialChar }}</span>
  </span>
</template>

<style scoped>
.cm-user-avatar {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  overflow: hidden;
  background: var(--cm-primary-soft, #eef2ff);
  color: var(--cm-primary, #18181b);
  border: 1px solid var(--cm-border, #e4e4e7);
  font-weight: 700;
  user-select: none;
}

.cm-user-avatar-img {
  width: 100%;
  height: 100%;
  object-fit: cover;
  display: block;
}

.cm-user-avatar-char {
  line-height: 1;
}
</style>
