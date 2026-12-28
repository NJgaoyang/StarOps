<script setup lang="ts">
import { computed, inject, ref, watch } from "vue";
import { api, confirm, ok } from "./api";
import Dialog from "./Dialog.vue";
const { row, drawer, clusters, open, close, dirty, load, filters } =
  inject<any>("app");
const user = row.value,
  reset = drawer.value === "resetUser",
  deleting = drawer.value === "deleteUser",
  creating = !user.id;
const title = deleting
  ? "删除用户"
  : reset
    ? "重置密码"
    : creating
      ? "新增用户"
      : "编辑用户";
const form = ref({
  username: user.username || "",
  displayName: user.displayName || "",
  role: user.role || "USER",
  enabled: user.enabled ?? true,
  version: user.version,
});
const pass = ref(""),
  repeat = ref(""),
  typed = ref(""),
  busy = ref(false),
  failure = ref("");
const next = computed(
  () => creating && form.value.role === "USER" && clusters.value.length,
);
const invalid = computed(() =>
  deleting
    ? typed.value !== user.username
    : (creating || reset) &&
      (pass.value.trim().length < (creating ? 1 : 12) ||
        pass.value !== repeat.value),
);
watch(
  [form, pass, repeat, typed],
  () => {
    dirty.value = true;
    failure.value = "";
  },
  { deep: true },
);
async function exit() {
  if (
    busy.value ||
    (dirty.value && !deleting && !(await confirm("确认放弃尚未保存的修改？")))
  )
    return;
  dirty.value = false;
  close();
}
async function save() {
  if (busy.value || invalid.value) return;
  busy.value = true;
  try {
    const f = form.value;
    const path = "/users" + (user.id ? "/" + user.id : "");
    let saved;
    if (deleting)
      await api(path + "?version=" + user.version, undefined, "DELETE", true);
    else if (reset)
      await api(
        path + "/reset",
        { initialPassword: pass.value, version: user.version },
        "POST",
        true,
      );
    else {
      if (
        f.role !== user.role &&
        (f.role === "ADMIN" || !creating) &&
        !(await confirm(
          f.role === "ADMIN"
            ? "该账号将获得全部集群和平台管理权限。"
            : "切换为普通用户后，需要重新分配集群权限。",
          "确认角色变更",
        ))
      )
        return;
      saved = await api(
        path,
        { ...f, initialPassword: creating ? pass.value : undefined },
        creating ? "POST" : "PUT",
        true,
      );
    }
    dirty.value = false;
    ok(
      deleting
        ? "账号已删除，授权和登录会话已撤销"
        : reset
          ? "密码已重置，原会话已失效"
          : creating
            ? "用户已创建"
            : "用户已更新",
    );
    if (creating) filters.value = {};
    if (next.value) open("grant", saved);
    else close();
    await load(true);
  } catch (e: any) {
    failure.value = e.message;
  } finally {
    busy.value = false;
  }
}
</script>
<template>
  <Dialog
    configuration
    :busy="busy"
    :title="title + (creating ? '' : ' · ' + user.username)"
    @close="exit"
  >
    <form class="field-stack" id="account-form" @submit.prevent="save">
      <template v-if="deleting">
        <p class="note warn">
          将撤销「{{ user.displayName }}」的{{
            user.role === "ADMIN"
              ? "全部平台权限"
              : (user.authorizedClusters || 0) + " 个集群的授权"
          }}并结束所有会话。审计记录保留，登录账号不能重复使用。
        </p>
        <label
          >输入登录账号 {{ user.username }} 确认删除<input
            v-model.trim="typed"
            autocomplete="off"
            required
        /></label>
      </template>
      <template v-else>
        <template v-if="!reset">
          <div class="pair">
            <label
              >登录账号<input
                v-model.trim="form.username"
                :disabled="!creating"
                autocomplete="off"
                required
                pattern="[A-Za-z0-9_.\-]{2,64}"
                maxlength="64"
                placeholder="字母、数字、点、下划线或短横线"
            /></label>
            <label
              >显示名称<input
                v-model.trim="form.displayName"
                maxlength="128"
                required
                placeholder="请输入姓名"
            /></label>
          </div>
          <div class="pair">
            <label
              >平台角色<select v-model="form.role">
                <option value="USER">普通用户</option>
                <option value="ADMIN">管理员</option>
              </select></label
            >
            <label
              >账号状态<select v-model="form.enabled">
                <option :value="true">启用</option>
                <option :value="false">停用</option>
              </select></label
            >
          </div>
          <p class="note warn" v-if="form.role === 'ADMIN'">
            管理员可管理所有集群和用户。
          </p>
        </template>
        <template v-if="creating || reset">
          <label
            >{{ creating ? "初始密码" : "临时密码"
            }}<input
              v-model="pass"
              required
              type="password"
              autocomplete="new-password"
              :minlength="creating ? 1 : 12"
              maxlength="128"
              :placeholder="
                creating
                  ? '首次登录时需更换密码'
                  : '12 至 128 位，首次登录后更换'
              "
          /></label>
          <label
            >确认密码<input
              v-model="repeat"
              required
              type="password"
              autocomplete="new-password"
              maxlength="128"
              :placeholder="creating ? '再次输入初始密码' : '再次输入临时密码'"
          /></label>
          <small v-if="repeat && pass !== repeat" class="red"
            >两次输入的密码不一致</small
          >
          <small v-else-if="reset"
            >重置后将立即结束该用户的所有登录会话。</small
          >
        </template>
      </template>
      <p v-if="failure" role="alert" class="red">{{ failure }}</p>
    </form>
    <template #footer>
      <button class="btn" :disabled="busy" @click="exit">取消</button>
      <button
        class="primary"
        :class="{ destructive: deleting }"
        form="account-form"
        :disabled="busy || invalid"
      >
        {{
          deleting
            ? "确认删除"
            : reset
              ? "确认重置"
              : next
                ? "创建并设置权限"
                : creating
                  ? "创建用户"
                  : "保存修改"
        }}
      </button>
    </template>
  </Dialog>
</template>
<style scoped>
.pair {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 16px;
}
.pair input,
.pair select {
  width: 100%;
  display: block;
  margin-top: 6px;
  height: var(--field);
}
.destructive {
  background: var(--error);
  border-color: var(--error);
}
@media (max-width: 600px) {
  .pair {
    grid-template-columns: 1fr;
    gap: 0;
  }
}
</style>
