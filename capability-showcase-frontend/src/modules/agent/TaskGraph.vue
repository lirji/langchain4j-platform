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
  if (task.dependsOn.includes(dep.id)) return !task.whenOutcome
  const rows = items.value.map(t => t !== task ? t : {...t, dependsOn: [...t.dependsOn,dep.id]})
  return graph(JSON.stringify(rows)).tasks.length > 0
}
function toggle(task: Task, id: string) {
  update(task, {whenOutcome: undefined, dependsOn: task.dependsOn.includes(id)
    ? task.dependsOn.filter(d => d !== id) : [...task.dependsOn,id]})
}
function condition(task: Task, event: Event) {
  const value = (event.target as HTMLSelectElement).value
  update(task, {whenOutcome: value === 'SUCCESS' || value === 'NO_DATA' ? value : undefined})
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
          <label v-if="task.dependsOn.length === 1" class="gate">
            执行条件
            <select class="form-control" :aria-label="task.id+' 执行条件'" :value="task.whenOutcome || ''"
              @change="condition(task,$event)">
              <option value="">前置任务完成</option>
              <option value="SUCCESS">工具查询成功</option>
              <option value="NO_DATA">工具未查到数据</option>
            </select>
            <small v-if="task.whenOutcome">需要 AgentScope 优化模式。工具状态不明确时跳过，修改依赖前请先清除条件。</small>
          </label>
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
.nodes { display:grid; grid-template-columns:repeat(auto-fit,minmax(min(100%,var(--field-long)),1fr)); gap:var(--space-2) }
.node { border:1px solid var(--border, #cbd5e1); border-radius:var(--radius) }
.gate { display:grid; gap:var(--space-1); margin-top:var(--space-2) }
.gate select { max-width:100%; min-width:0 }
.node textarea { width:100%; box-sizing:border-box; margin-block:var(--space-2) }
.links, small { color:var(--text-muted); font-size:var(--fs-sm) }
</style>
