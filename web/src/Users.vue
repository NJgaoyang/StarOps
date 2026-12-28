<script setup lang="ts">
import Segments from "./Segments.vue";
import { inject, ref, computed } from "vue";
import {
  Plus,
  ShieldCheck,
  Database,
  Users,
  Search,
  KeyRound,
} from "lucide-vue-next";
import { api, session, cid, confirm, ok, date } from "./api";
import Table from "./Table.vue";
const { tab, data, filters, load, open, go, clusters } = inject<any>("app");
const engine = computed({
    get: () => tab.value === "ENGINE",
    set: (v) => (tab.value = v ? "ENGINE" : "HISTORY"),
  }),
  identity = ref<any>(),
  pending = ref(false),
  term = ref(filters.value.q || "");
function filter(clear = false) {
  if (clear) {
    term.value = "";
    filters.value = {};
  }
  filters.value.q = term.value.trim();
  load(true);
}
async function toggle(r: any) {
  const next = r.enabled ? "停用" : "启用";
  if (
    !(await confirm(
      next +
        "账号「" +
        r.username +
        "」？" +
        (r.enabled ? "当前会话将立即失效。" : "将恢复该账号已有的授权。"),
      next + "账号",
    ))
  )
    return;
  const { username, role, displayName, version } = r;
  await api(
    "/users/" + r.id,
    { username, role, displayName, version, enabled: !r.enabled },
    "PUT",
  );
  ok("账号已" + next);
  await load(true);
}
async function check() {
  engine.value = true;
  pending.value = true;
  identity.value = undefined;
  try {
    identity.value = await api("desk/identity");
  } finally {
    pending.value = false;
  }
}
</script>
<template>
  <section class="panel users">
    <div class="list-tools">
      <Segments label="账号类型">
        <button
          :aria-pressed="!engine"
          :class="{ active: !engine }"
          @click="engine = false"
        >
          <Users />平台用户
        </button>
        <button
          v-if="cid"
          :aria-pressed="engine"
          :class="{ active: engine }"
          @click="check"
          :disabled="pending"
        >
          <Database />数据库身份
        </button>
      </Segments>
      <form
        v-if="!engine"
        class="tool-set user-search"
        @submit.prevent="filter()"
      >
        <input
          type="search"
          aria-label="搜索用户"
          placeholder="账号或姓名"
          v-model="term"
          maxlength="128"
          @search="filter()"
        />
        <select v-model="filters.role" aria-label="筛选角色" @change="filter()">
          <option :value="undefined">全部角色</option>
          <option value="ADMIN">管理员</option>
          <option value="USER">普通用户</option>
        </select>
        <select
          v-model="filters.status"
          aria-label="筛选状态"
          @change="filter()"
        >
          <option :value="undefined">全部状态</option>
          <option value="enabled">已启用</option>
          <option value="disabled">已停用</option>
          <option value="pending">待改密</option>
          <option value="unassigned">未授权</option>
        </select>
        <button class="primary"><Search />查询</button
        ><button class="btn" type="button" @click="filter(true)">重置</button>
      </form>
      <div class="tool-end">
        <button v-if="!engine" class="primary" @click="open('person')">
          <Plus />新增用户
        </button>
        <button
          v-else
          class="primary"
          @click="go('changes', cid, { action: 'GRANT' })"
        >
          <KeyRound />数据库授权
        </button>
      </div>
    </div>
    <template v-if="!engine">
      <div class="scroll">
        <table>
          <thead>
            <tr>
              <th>姓名 / 登录账号</th>
              <th>平台角色</th>
              <th>授权范围</th>
              <th>账号状态</th>
              <th>最近登录</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="u in data.items" :key="u.id">
              <td>
                <div class="row">
                  <span class="avatar">{{ u.displayName.slice(0, 1) }}</span>
                  <div class="person">
                    <b :title="u.displayName">{{ u.displayName }}</b><small
                      :title="u.username"
                      >{{ u.username }}</small
                    >
                  </div>
                </div>
              </td>
              <td>
                <span :class="{ blue: u.role === 'ADMIN' }">{{
                  u.role === "ADMIN" ? "管理员" : "普通用户"
                }}</span>
              </td>
              <td>
                {{
                  u.role === "ADMIN"
                    ? "全部集群"
                    : u.authorizedClusters
                      ? u.authorizedClusters + " 个集群"
                      : "未授权"
                }}
              </td>
              <td>
                <span class="badge" :class="u.enabled ? 'green' : 'gray'">{{
                  u.enabled ? "已启用" : "已停用"
                }}</span>
                <small v-if="u.mustChange">待改密</small>
              </td>
              <td>{{ date(u.lastLogin) }}</td>
              <td class="actions">
                <span v-if="u.id === session?.user.id" class="muted"
                  >当前账号</span
                >
                <template v-else>
                  <button
                    v-if="u.role === 'USER' && clusters.length"
                    class="link"
                    @click="open('grant', u)"
                  >
                    <ShieldCheck />权限设置
                  </button>
                  <button class="link" @click="open('person', u)">编辑</button>
                  <button class="link" @click="toggle(u)">
                    {{ u.enabled ? "停用" : "启用" }}
                  </button>
                  <button class="link" @click="open('resetUser', u)">
                    重置密码
                  </button>
                  <button class="red" @click="open('deleteUser', u)">
                    删除
                  </button>
                </template>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div class="empty" v-if="!data.items.length">暂无匹配用户</div>
    </template>
    <template v-else>
      <div class="between">
        <b>{{ identity?.identity || "采集账号" }}</b>
        <button class="btn" :disabled="pending" @click="check">
          {{ pending ? "核对中…" : "核对引擎授权" }}
        </button>
      </div>
      <Table
        v-if="identity"
        :rows="identity.items"
        :cols="{
          type: '类别',
          name: '角色或账号',
          source: '来源',
          permission: '授权',
        }"
      />
    </template>
  </section>
</template>
<style scoped>
.person {
  min-width: 0;
  line-height: 1.6;
}
.person b,
.person small {
  display: block;
  max-width: 155px;
  overflow: hidden;
  text-overflow: ellipsis;
}
.users .green {
  background: var(--success-bg);
  color: var(--success);
}
.users .gray {
  background: var(--container);
  color: var(--secondary);
}
@media (max-width: 900px) {
  .users .actions {
    position: static;
  }
  .users .user-search input {
    width: 100%;
  }
}
</style>
