<script setup lang="ts">
import { computed, ref, inject, onMounted, onBeforeUnmount, watch } from "vue";
import ConfigDialog from "./ConfigDialog.vue";
import { label, api, cid, date } from "./api";
import { CheckCircle2, RefreshCw } from "lucide-vue-next";
const { refreshClusters, filters, clusters } = inject<any>("app");
const labels: Record<string, string> = {
  UPGRADE: "引擎升级",
  ADD_BE: "扩容后端节点",
  REMOVE_BE: "缩容后端节点",
  ADD_OBSERVER: "扩容观察节点",
  REMOVE_OBSERVER: "缩容观察节点",
  CREATE_USER: "创建用户",
  DROP_USER: "删除用户",
  CREATE_ROLE: "创建角色",
  DROP_ROLE: "删除角色",
  GRANT: "授予权限",
  REVOKE: "撤销权限",
  ASSIGN: "分配角色",
  UNASSIGN: "取消角色",
};
const states: Record<string, string> = {
  SUCCESS: "已验证",
  REVIEW: "待核对",
  RESTORED: "已恢复",
  BLOCKED: "已拦截",
  CANCELLED: "已取消",
  QUEUED: "排队中",
  RUNNING: "执行中",
};
const sites = ref<any[]>([]),
  jobs = ref<any[]>([]),
  site = ref(""),
  action = ref(""),
  form = ref<any>({}),
  plan = ref<any>(),
  confirm = ref(""),
  failure = ref(""),
  busy = ref(false),
  selected = ref(""),
  ready = ref(false);
const editing = ref(false);
const registered = (id: string) => clusters.value.some((c: any) => c.id === id);
function start() {
  principal.value = "user";
  reset();
  editing.value = true;
}
function leave() {
  editing.value = false;
  reset();
}
function submitPlan() {
  if (busy.value) return;
  if (!plan.value) {
    if (action.value && !lock.value) send("plan");
  } else if (confirm.value === plan.value.confirmation) {
    send(plan.value.state === "REVIEW" ? "reconcile" : "execute");
  }
}
const target = computed(() => sites.value.find((s) => s.site === site.value));
const requested = filters.value.action;
const options = (s: any): string[] =>
  (s?.actions || []).filter((a: string) => labels[a] && !!s.clusterId);
const eligible = computed(() =>
  sites.value.filter(
    (s) =>
      !requested ||
      (options(s).includes(requested) && s.clusterId === cid.value),
  ),
);
const actions = computed(() =>
  requested
    ? options(target.value).filter((a) => a === requested)
    : options(target.value),
);
const lock = computed(() =>
  jobs.value.find(
    (j) =>
      j.site === site.value &&
      ["RUNNING", "QUEUED", "REVIEW"].includes(j.state),
  ),
);
const grant = computed(() => ["GRANT", "REVOKE"].includes(action.value));
const assign = computed(() => ["ASSIGN", "UNASSIGN"].includes(action.value));
const scale = computed(() => /^(ADD|REMOVE)_/.test(action.value));
const principal = ref("user");
const addressBase = computed(() =>
  target.value?.seed?.split(".").slice(0, 3).join("."),
);
function clear() {
  plan.value = null;
  confirm.value = "";
  failure.value = "";
}
function reset() {
  form.value = {};
  if (action.value === "UPGRADE")
    form.value.version = target.value?.versions.at(-1);
  if (grant.value) form.value.privilege = "SELECT";
  clear();
}
watch([action, principal], reset);
watch(form, clear, { deep: true });
watch(site, () => {
  action.value = actions.value.includes(filters.value.action)
    ? filters.value.action
    : actions.value[0] || "";
  reset();
});
let timer: number,
  epoch = 0,
  alive = true;
async function read() {
  const n = ++epoch;
  clearTimeout(timer);
  try {
    const r = await api("/fleet", undefined, "GET", true);
    if (!alive || n !== epoch) return;
    jobs.value = r.jobs;
    sites.value = r.sites;
    ready.value = true;
    if (!eligible.value.some((s) => s.site === site.value)) {
      site.value =
        (
          eligible.value.find((s) => s.clusterId === cid.value) ||
          (eligible.value.length === 1 ? eligible.value[0] : undefined)
        )?.site || "";
      clear();
    }
    if (action.value && !actions.value.includes(action.value)) {
      action.value = "";
      reset();
    }
  } catch (e: any) {
    failure.value = e.message;
  } finally {
    if (
      alive &&
      n === epoch &&
      jobs.value.some((j) => ["QUEUED", "RUNNING"].includes(j.state))
    )
      timer = window.setTimeout(read, 2500);
  }
}
onMounted(async () => {
  await read();
  if (requested && eligible.value.length) start();
});
onBeforeUnmount(() => {
  alive = false;
  clearTimeout(timer);
});
async function send(mode: string) {
  busy.value = true;
  failure.value = "";
  try {
    const j = await api(
      "/fleet/" + mode,
      mode === "plan"
        ? { site: site.value, action: action.value, ...form.value }
        : { id: plan.value.id, confirmation: confirm.value },
      "POST",
      true,
    );
    if (mode === "plan") {
      plan.value = j;
      confirm.value = "";
    } else {
      selected.value = j.id;
      leave();
      await read();
    }
  } catch (e: any) {
    failure.value = e.message;
  } finally {
    busy.value = false;
  }
}
</script>
<template>
  <section class="panel fleet">
    <Teleport to="#page-filters"
      ><button class="btn" @click="read">
        <RefreshCw />同步状态
      </button></Teleport
    >
    <p v-if="ready && !sites.length" class="note">暂无可用变更目标</p>
    <p v-if="ready && sites.length && !eligible.length" class="note warn">
      暂无「{{ labels[requested] }}」授权目标
    </p>
    <div class="between" v-if="eligible.length">
      <h2>
        变更执行 <small>可用目标 {{ eligible.length }} 个</small>
      </h2>
      <button class="primary" @click="start">新建变更</button>
    </div>
    <ConfigDialog
      v-if="editing"
      :title="
        plan
          ? plan.state === 'REVIEW'
            ? '核对实际结果'
            : '确认变更'
          : '新建变更'
      "
      :model="[site, action, principal, form, confirm, plan?.id]"
      :busy="busy"
      :disabled="plan ? confirm !== plan.confirmation : !action || !!lock"
      :submit-label="
        plan
          ? plan.state === 'REVIEW'
            ? '仅回读核对'
            : '确认执行'
          : '生成执行计划'
      "
      @close="leave"
      @submit="submitPlan"
    >
      <template v-if="!plan">
        <label
          >目标环境<select v-model="site" required>
            <option disabled value="">请选择目标环境</option>
            <option v-for="s in eligible" :value="s.site">
              {{ s.site }} · {{ s.seed || s.message }}
            </option>
          </select></label
        >
        <label
          >操作<select v-model="action" required>
            <option disabled value="">
              {{ labels[requested] || "请选择操作" }}
            </option>
            <option v-for="a in actions" :value="a">{{ labels[a] }}</option>
          </select></label
        >
        <label v-if="action === 'UPGRADE'"
          >目标版本<select v-model="form.version" required>
            <option v-for="v of target.versions">{{ v }}</option>
          </select></label
        >
        <label v-if="scale"
          >节点地址<input
            required
            v-model.trim="form.address"
            :placeholder="
              addressBase + (action.endsWith('BE') ? '.22' : '.11')
            "
        /></label>
        <label v-if="grant"
          >授权主体<select v-model="principal">
            <option value="user">用户</option>
            <option value="role">角色</option>
          </select></label
        >
        <label
          v-if="
            action?.endsWith('_USER') ||
            assign ||
            (grant && principal === 'user')
          "
          >数据库用户<input
            required
            v-model.trim="form.user"
            :placeholder="target.prefix + 'reader'"
        /></label>
        <label
          v-if="
            action?.endsWith('_ROLE') ||
            assign ||
            (grant && principal === 'role')
          "
          >角色名<input
            required
            v-model.trim="form.role"
            :placeholder="target.prefix + 'analyst'"
        /></label>
        <template v-if="grant">
          <label
            >权限<select v-model="form.privilege">
              <option v-for="p of target.privileges" :value="p">
                {{ label(p) }}
              </option>
            </select></label
          >
          <label
            >{{ target.database }} 下的表<input
              v-model.trim="form.table"
              placeholder="留空表示库内所有表"
          /></label>
        </template>
        <p class="full table-meta" v-if="target?.expires">
          {{ target.kind === "SQL" ? "数据库授权" : "容器部署" }} ·
          {{ target.ticket }} · 开放至
          {{ date(target.expires) }}
          <template v-if="scale">
            · {{ addressBase }}.{{
              action.endsWith("BE") ? "21–99" : "11–19"
            }}</template
          >
        </p>
        <p class="full note warn" v-if="lock">
          {{ lock.summary }} · {{ states[lock.state] }}
          <button
            type="button"
            v-if="lock.state === 'REVIEW'"
            class="link"
            @click="
              clear();
              plan = lock;
            "
          >
            核对实际结果
          </button>
        </p>
      </template>
      <div class="review full" v-else>
        <h2>{{ plan.summary }}</h2>
        <ol>
          <li v-for="s in plan.steps">{{ s }}</li>
        </ol>
        <label
          >输入 {{ plan.confirmation }} 确认<input
            @keydown.enter.prevent
            v-model="confirm"
            autocomplete="off"
            required
        /></label>
        <small v-if="plan.state === 'DRAFT'"
          >有效至 {{ date(plan.expires) }}</small
        >
      </div>
      <p v-if="failure" role="alert" class="full note warn">{{ failure }}</p>
      <template #start
        ><button
          v-if="plan"
          class="link foot-left"
          type="button"
          :disabled="busy"
          @click="clear"
        >
          返回修改
        </button></template
      >
    </ConfigDialog>
    <p v-if="!editing && failure" role="alert" class="note warn">
      {{ failure }}
    </p>
  </section>
  <section class="panel fleet">
    <h2>执行记录 <small>最近 30 条</small></h2>
    <p class="empty" v-if="!jobs.length">暂无执行记录</p>
    <details
      v-for="j of jobs"
      :key="j.id"
      :open="
        j.id === selected || ['QUEUED', 'RUNNING', 'REVIEW'].includes(j.state)
      "
    >
      <summary>
        <span :class="['badge', j.state === 'SUCCESS' ? 'green' : 'blue']">{{
          states[j.state]
        }}</span>
        #{{ j.id }}　{{ j.summary }}
        <small>{{ j.actor }} · {{ date(j.created) }}</small>
      </summary>
      <div class="receipt">
        <p v-for="e in j.events">
          <span>{{ date(e.split(" ")[0]) }}</span>
          {{ e.slice(e.indexOf(" ") + 1) }}
        </p>
        <button
          v-if="registered(j.clusterId) && j.state === 'SUCCESS'"
          class="link"
          @click="refreshClusters(j.clusterId)"
        >
          <CheckCircle2 />查看集群
        </button>
      </div>
    </details>
  </section>
</template>
<style scoped>
.review {
  background: var(--bg);
  border: 1px solid #d7e5fd;
  border-radius: 10px;
  padding: 18px;
  margin-top: 14px;
}
.fleet details {
  border-top: 1px solid var(--line);
  padding: 12px 0;
  overflow-wrap: anywhere;
}
.fleet summary {
  cursor: pointer;
}
.fleet small {
  margin-left: 10px;
}
.receipt {
  padding: 10px 20px;
  line-height: 2.1;
  font-size: 13px;
}
.receipt span {
  color: var(--muted);
  margin-right: 12px;
}
</style>
