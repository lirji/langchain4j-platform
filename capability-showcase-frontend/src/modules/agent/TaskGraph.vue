<script setup lang="ts">
import { computed } from 'vue'
import { graph, type Task } from './taskGraph'

const text = defineModel<string>({required: true})
const current = computed(() => graph(text.value))
const items = computed(() => current.value.tasks)
function save(rows: Task[]) {
  text.value = rows.length ? JSON.stringify(rows, null, 2) : ''
}
function add() {
  let n = 1
  while (items.value.some(t => t.id === 't' + n)) n++
  save([...items.value, { id: 't' + n, description: '', dependsOn: [] }])
}
function update(task: Task, patch: Partial<Task>) {
  save(items.value.map(t => t.id === task.id ? {...t,...patch} : t))
}
function allowed(task: Task, dep: Task) {
  if (task.dependsOn.includes(dep.id)) return true
  const rows = items.value.map(t => t !== task ? t : {...t, dependsOn: [...t.dependsOn,dep.id]})
  return graph(JSON.stringify(rows)).tasks.length > 0
}
function toggle(task: Task, id: string) {
  update(task, {dependsOn: task.dependsOn.includes(id)
    ? task.dependsOn.filter(d => d !== id) : [...task.dependsOn,id]})
}
</script>

<template>
  <section v-if="!text.trim() || items.length" class="dag" aria-label="任务编排">
    <div class="bar">
      <strong>任务编排 · {{ items.length }}/6</strong>
      <button type="button" class="btn btn-secondary" :disabled="items.length >= 6" @click="add">添加任务</button>
    </div>
    <small>同一层可并行执行。勾选前置任务后，当前任务会等待它们完成。</small>
    <div v-for="(level,i) in current.levels" :key="i" class="level">
      <b>第 {{i+1}} 层</b>
      <div class="nodes">
        <div v-for="task in level" :key="task.id" class="node">
          <div class="bar">
            <strong>{{task.id}}</strong>
            <button type="button" class="btn" :disabled="items.some(t => t.dependsOn.includes(task.id))"
              :aria-label="'删除 '+task.id" @click="save(items.filter(t=>t.id!==task.id))">删除</button>
          </div>
          <textarea :value="task.description" :aria-label="task.id+' 任务说明'" rows="2" class="form-control"
            placeholder="输入子任务说明" @input="update(task,{description:($event.target as HTMLTextAreaElement).value})" />
          <div v-if="items.length>1" class="links">
            前置
            <label v-for="dep in items.filter(t=>t.id!==task.id)" :key="dep.id">
              <input type="checkbox" :checked="task.dependsOn.includes(dep.id)" :disabled="!allowed(task,dep)"
                :aria-label="task.id+' 依赖 '+dep.id" @change="toggle(task,dep.id)" /> {{dep.id}}
            </label>
          </div>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.dag { display:grid; gap:var(--space-2); min-width:0; overflow-wrap:anywhere }
.bar, .links { display:flex; align-items:center; gap:var(--space-2); flex-wrap:wrap }
.bar { justify-content:space-between }
.level, .node { min-width:0; padding:var(--space-2); border-inline-start:3px solid var(--primary, #3978c6) }
.nodes { display:grid; grid-template-columns:repeat(auto-fit,minmax(min(100%,220px),1fr)); gap:var(--space-2) }
.node { border:1px solid var(--border, #cbd5e1); border-radius:8px }
.node textarea { width:100%; box-sizing:border-box; margin-block:var(--space-2) }
.links, small { color:var(--text-muted); font-size:var(--fs-sm) }
</style>
