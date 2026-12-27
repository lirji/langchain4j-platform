<script setup lang="ts">
import PageHeading from '../_shared/PageHeading.vue'
import { scopeNames } from './permissions'
import { useAuthStore } from '../../stores/auth'

defineProps<{ scope: string; title: string }>()
const auth = useAuthStore()
</script>

<template>
  <div class="work">
    <PageHeading icon="workflow" :title="title" hint="当前账号没有访问此页面的权限。" />
    <section class="box stack" role="status">
      <h2>需要{{ scopeNames[scope] }}权限</h2>
      <p>
        请联系组织管理员，为租户「{{ auth.user?.tenant }}」下的账号「{{ auth.username }}」核对
        <code>{{ scope }}</code> 授权。
      </p>
      <p class="muted">如果授权刚刚更新，请重新登录后再试。</p>
      <div class="row">
        <RouterLink class="btn btn--primary" to="/work/access">查看本人权限</RouterLink>
        <RouterLink to="/">返回工作台</RouterLink>
      </div>
    </section>
  </div>
</template>
