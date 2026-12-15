<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import Drawer from './Drawer.vue'
const route = useRoute(),
  shown = ref(false)
const guides: Record<string, string[]> = {
  chat: [
    '找回会话与核对资料',
    '在会话记录中搜索、分组或置顶。记录随本次浏览器会话保存，刷新前可在右上角更多菜单导出。',
    '单独向智能体提问可查看本次检索参考。模型对比会分别请求两条路由。',
  ],
  operations: [
    '从失败次数追查调用',
    '选定时间范围，按模型查看排行。点击有失败记录的模型，再打开记录详情追踪请求。',
    '近 24 小时是滚动窗口，今日按北京时间分日。账本有保留上限，计价覆盖不足时不要将估算用于结算。',
  ],
  tasks: [
    '定位失败任务',
    '按状态筛选失败，打开查原因，检查失败提示和事件流。',
    '重试会生成新任务。提交结果不确定时先刷新确认，避免重复派发。',
  ],
  libraries: [
    '创建可用的知识集合',
    '例如建立售后政策集合，选择文档后批量加入，再用退款时限等业务问题对比检索。',
    '找不到文档时，请核对租户、文档权限和入库任务状态。切换检索条件会清空文档勾选。',
  ],
  studio: [
    '配置第一个智能体',
    '从模板创建售后客服，选择已发布的模型，绑定知识集合后保存草稿，再调试并发布。',
    '调试会调用模型。共享前请删除凭据和隐私信息，核对依赖的可见范围。',
  ],
  applications: [
    '把智能体发布为应用',
    '绑定已发布的智能体，先个人发布验证，再按需要共享。',
    '修改上游配置后请核对依赖版本。轮换密钥将使旧密钥失效。',
  ],
  access: [
    '检查权限来源',
    '在本人权限中查看租户与有效权限。目录管理员可查看成员的角色和用户组来源。',
    '本地目录与单点登录组织分开管理。保存遇到冲突时先重读并再次核对差异。',
  ],
  approvals: [
    '办理审批',
    '先核对申请摘要、流程编号和认领人，再填写意见并复核决定。',
    '认领用于协作分工。任务消失时可到流程记录确认办理结果。',
  ],
  notifications: [
    '区分已读与办结',
    '需关注显示还需跟进的审批、失败或告警。用标题或摘要搜索，再从对应入口处理。',
    '已读只改变通知显示。已办结来自已结束的业务记录。',
  ],
}
const guide = computed(
  () =>
    guides[route.path.split('/')[2]] ?? [
      '使用工作台',
      '通过顶部搜索查找菜单、文档或具体任务。点击菜单旁的星号可加入常用入口。',
      '找不到入口时请核对登录身份、租户及当前权限。',
    ],
)
watch(
  () => route.path,
  () => (shown.value = false),
)
</script>
<template>
  <button type="button" class="help" @click="shown = true">使用帮助</button>
  <Drawer v-if="shown" title="使用帮助" @close="shown = false"
    ><div class="stack">
      <h2>{{ guide[0] }}</h2>
      <p>使用 Alt + [ 或 ] 切换工作标签。表格的「我的视图」可暂存筛选和列设置。工作台偏好可调整页面密度。</p>
      <p>{{ guide[1] }}</p>
      <h2>操作提示</h2>
      <p>{{ guide[2] }}</p>
      <RouterLink to="/work/access" @click="shown = false">检查当前权限 →</RouterLink
      ><RouterLink to="/" @click="shown = false">返回首页与快速引导 →</RouterLink>
    </div></Drawer
  >
</template>
<style scoped>
.help {
  border: none;
  background: none;
  color: var(--text-muted);
  font: inherit;
  cursor: pointer;
  padding: 12px;
}
.help:hover {
  color: var(--primary);
}
</style>
