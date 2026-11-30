<script setup lang="ts">
import { reactive, ref } from 'vue'
import { api } from '../api/client'

type Kind = 'BRAND' | 'CATEGORY' | 'SCREEN'
type Settings = {
  preferences: { kind: Kind; value: string }[]
  interests: { brand: string; category: string; views: number }[]
  brands: string[]
  categories: string[]
}

const kinds: { kind: Kind; label: string }[] = [
  { kind: 'BRAND', label: '品牌' },
  { kind: 'CATEGORY', label: '品类' },
  { kind: 'SCREEN', label: '屏幕' },
]
const labels: Record<string, string> = {
  phone: '手机',
  laptop: '笔记本',
  headphone: '耳机',
  SMALL: '小屏',
  LARGE: '大屏',
}
const visible = ref(false)
const busy = ref(false)
const error = ref('')
const settings = ref<Settings>()
const draft = reactive<Record<Kind, string>>({ BRAND: '', CATEGORY: '', SCREEN: '' })

function options(kind: Kind) {
  if (kind === 'SCREEN') return ['SMALL', 'LARGE']
  return (kind === 'BRAND' ? settings.value?.brands : settings.value?.categories) ?? []
}

async function refresh() {
  settings.value = await api<Settings>('/me/preferences')
  for (const { kind } of kinds) {
    draft[kind] = settings.value.preferences.find((item) => item.kind === kind)?.value ?? ''
  }
}

async function update(change?: () => Promise<unknown>) {
  busy.value = true
  error.value = ''
  try {
    if (change) await change()
    await refresh()
  } catch (failure) {
    error.value = failure instanceof Error ? failure.message : '偏好记录暂时不可用'
  } finally {
    busy.value = false
  }
}

function open() {
  visible.value = true
  void update()
}

function save(kind: Kind) {
  return update(() =>
    api('/me/preferences/' + kind, {
      method: 'PUT',
      body: JSON.stringify({ value: draft[kind] }),
    }),
  )
}

function remove(kind: Kind) {
  return update(() => api('/me/preferences/' + kind, { method: 'DELETE' }))
}

function clearViews() {
  return update(() => api('/me/preferences/views', { method: 'DELETE' }))
}
</script>

<template>
  <el-button text @click="open">偏好记忆</el-button>
  <el-dialog v-model="visible" title="偏好记忆" width="min(540px, calc(100vw - 32px))">
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <div v-loading="busy">
      <div v-for="{ kind, label } in kinds" :key="kind" class="preference-row">
        <span>{{ label }}</span>
        <el-select
          v-model="draft[kind]"
          :aria-label="label + '偏好'"
          placeholder="无偏好"
          :disabled="busy"
        >
          <el-option
            v-for="value in options(kind)"
            :key="value"
            :label="labels[value] ?? value"
            :value="value"
          />
        </el-select>
        <el-button
          :aria-label="'保存' + label + '偏好'"
          :disabled="busy || !draft[kind]"
          @click="save(kind)"
          >保存</el-button
        >
        <el-button
          :aria-label="'删除' + label + '偏好'"
          :disabled="busy || !settings?.preferences.some((item) => item.kind === kind)"
          @click="remove(kind)"
          >删除</el-button
        >
      </div>
      <h3>近 30 天浏览</h3>
      <ul v-if="settings?.interests.length">
        <li v-for="interest in settings.interests" :key="interest.brand + ':' + interest.category">
          {{ interest.brand }} {{ labels[interest.category] ?? interest.category }} ·
          {{ interest.views }} 次
        </li>
      </ul>
      <p v-else>暂无浏览记录</p>
      <el-button :disabled="busy || !settings?.interests.length" @click="clearViews"
        >清除浏览记录</el-button
      >
    </div>
  </el-dialog>
</template>

<style scoped>
.preference-row {
  display: grid;
  grid-template-columns: 2.5em minmax(90px, 1fr) auto auto;
  align-items: center;
  gap: 8px;
  margin-block: 12px;
}
.preference-row .el-button + .el-button {
  margin-left: 0;
}
</style>
