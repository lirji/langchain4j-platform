<script setup lang="ts">
import { computed } from 'vue'
import { useWorkspacePermissions } from './permissions'
const { available: menus } = useWorkspacePermissions()
import { usePreferences, toggle } from './preferences'
import SizeSelect from './SizeSelect.vue'
import Drawer from './Drawer.vue'
defineEmits<{ close: [] }>()
const prefs = usePreferences()
const ordered = computed(() =>
  [...menus.value].sort(
    (a, b) =>
      (prefs.pins.includes(a.path) ? prefs.pins.indexOf(a.path) : 999) -
      (prefs.pins.includes(b.path) ? prefs.pins.indexOf(b.path) : 999),
  ),
)
function move(i: number) {
  const [path] = prefs.pins.splice(i, 1)
  prefs.pins.splice(i - 1, 0, path)
}
</script>
<template>
  <Drawer title="工作台偏好" @close="$emit('close')">
    <div class="stack">
      <p class="muted">登录账号的偏好保存在当前浏览器。使用密钥时仅在当前会话生效。</p>
      <label class="line"
        >页面密度<select v-model="prefs.density">
          <option value="compact">紧凑</option>
          <option value="standard">标准</option>
          <option value="roomy">舒适</option>
        </select></label
      >
      <label class="line"
        >登录后默认入口<select v-model="prefs.start">
          <option value="/">工作台</option>
          <option v-for="m in menus" :key="m.path" :value="m.path">{{ m.label }}</option>
        </select></label
      >
      <div class="line">常用列表默认条数<SizeSelect v-model="prefs.size" /></div>
      <label><input type="checkbox" v-model="prefs.guide" /> 显示新手引导</label>
      <h2>常用入口 · 已选 {{ prefs.pins.length }}</h2>
      <div class="line divider" v-for="m in ordered" :key="m.path">
        <label
          ><input
            type="checkbox"
            :checked="prefs.pins.includes(m.path)"
            @change="toggle(prefs.pins, m.path)"
          />
          {{ m.label }}</label
        >
        <button class="link" v-if="prefs.pins.indexOf(m.path) > 0" @click="move(prefs.pins.indexOf(m.path))">
          上移
        </button>
      </div>
    </div></Drawer
  >
</template>
