<script setup lang="ts">
import { inject, ref, computed, onMounted } from "vue";
import { api, cid, clean, confirm, ok } from "./api";
import permissions from "../../contracts/permissions.json";
const { row, clusters, dirty, close, load } = inject<any>("app");
const groups: any = {
  overview: "集群总览",
  node: "节点管理",
  performance: "性能监控",
  storage: "存储分析",
  sql: "SQL 分析",

  mv: "物化视图",
  alert: "告警中心",
  inspection: "健康巡检",
  audit: "操作审计",
  settings: "集群管理",
  task: "运维任务",
  cluster: "集群操作",
};
const names: any = {
  view: "查看",
  connect: "当前连接",
  catalog: "对象元数据",
  editor: "SQL 编辑器与业务日志",
  clusterQuery: "使用集群账号查询",
  groups: "资源组",
  export: "导出",
  config: "配置",
  logs: "日志",
  start: "启动",
  stop: "停止",
  restart: "重启",
  rolling: "滚动重启",
  batch: "批量操作",
  partition: "分区",
  analyze: "分析",
  plan: "计划",
  raw: "查看原文",
  cancel: "停止查询",
  disconnect: "断开连接",
  error: "错误",
  retry: "重试",
  definition: "定义",
  refresh: "刷新",
  ack: "确认",
  close: "关闭",
  rule: "规则",
  ding: "钉钉",
  run: "执行",
  all: "全员记录",
  control: "控制",
  lifecycle: "整群启停与重启",
};
const presets: Record<string, string[]> = {
  只读监控: [
    "overview.view",
    "node.view",
    "performance.view",
    "storage.view",
    "alert.view",
    "inspection.view",
    "mv.view",
  ],
  "SQL 排障": [
    "overview.view",
    "node.view",
    "performance.view",
    "alert.view",
    "sql.view",
    "sql.analyze",
    "sql.plan",
    "sql.connect",
  ],
  数据开发: [
    "sql.view",
    "sql.catalog",
    "sql.editor",
    "storage.view",
    "mv.view",
  ],
  值班运维: [
    "overview.view",
    "node.view",
    "node.logs",
    "performance.view",
    "storage.view",
    "alert.view",
    "alert.ack",
    "alert.close",
    "task.view",
    "inspection.view",
    "inspection.run",
  ],
  清空: [],
};
const scopes: Record<string, string> = {
  NONE: "不可见",
  DB: "指定数据库",
  ACCOUNT: "指定执行账号",
  ALL: "全部数据",
};
const target = ref(cid.value || clusters.value[0]?.id),
  source = ref(""),
  grant = ref<any>(),
  values = ref(""),
  busy = ref(false),
  error = ref(""),
  review = ref<any>(),
  mode = ref("");
const path = (c: string) =>
  "/clusters/" + c + "/users/" + row.value.id + "/grant";
const selected = computed(() =>
  clusters.value.find((a: any) => a.id === target.value),
);
const deps = permissions.requires as Record<string, string[]>;
const visibleActions = permissions.actions.filter(
  (k) => !k.startsWith("load."),
);
const risky = (k: string) =>
  /\.(raw|cancel|disconnect|start|stop|restart|batch|rolling|lifecycle|control|ding|rule|all|refresh|editor|clusterQuery|export)$/.test(
    k,
  );
const labelFor = (k: string) => {
  const [g, a] = k.split(".");
  return (groups[g] || "历史授权") + " · " + names[a];
};
const scopeLabel = (v: any) =>
  scopes[v.scopeMode] +
  (v.values.length ? "（" + v.values.join("、") + "）" : "");
const body = computed(() => {
  const g = grant.value;
  if (!g) return;
  const include = ["ACCOUNT", "DB"].includes(g.scopeMode);
  return {
    ...g,
    values: include
      ? [
          ...new Set(
            values.value
              .split(/[,，\n]/)
              .map((v) => v.trim())
              .filter(Boolean),
          ),
        ]
      : [],
  };
});
const warning = computed(() => {
  const b = body.value;
  if (!b) return "";
  if (["ACCOUNT", "DB"].includes(b.scopeMode) && !b.values.length)
    return "请填写" + scopes[b.scopeMode];
  if (b.values.some((v: string) => v.length > 240))
    return "每个范围值最多 240 个字符";
  if (b.actions.includes("sql.catalog") && !["ALL", "DB"].includes(b.scopeMode))
    return "查看对象元数据需要选择指定数据库或全部数据";
  if (b.actions.includes("sql.clusterQuery") && b.scopeMode !== "ALL")
    return "使用集群账号查询需要选择全部数据范围";
  if (b.actions.includes("sql.editor") && b.scopeMode === "NONE")
    return "请为 SQL 编辑器选择数据范围";
  return "";
});
async function read(c: string) {
  if (!c || busy.value) return;
  if (dirty.value && !(await confirm("丢弃当前集群未保存的授权？"))) return;
  busy.value = true;
  error.value = "";
  review.value = undefined;
  try {
    const v = await api(path(c), undefined, "GET", true);
    target.value = c;
    source.value = "";
    mode.value = "";
    grant.value = v;
    values.value = v.values.join("，");
    dirty.value = false;
  } catch (e: any) {
    error.value = e.message;
  } finally {
    busy.value = false;
  }
}
function changed() {
  dirty.value = true;
  mode.value = "";
  error.value = "";
}
function preset(name: string) {
  const g = grant.value;
  delete g.sourceVersion;
  delete g.sourceClusterId;
  source.value = "";
  g.actions = [...presets[name]];
  g.scopeMode = g.actions.includes("sql.view") ? "DB" : "NONE";
  values.value = "";
  changed();
  mode.value = name;
}
function toggle(k: string) {
  const set = new Set<string>(grant.value.actions);
  function include(a: string) {
    if (set.has(a)) return;
    set.add(a);
    for (const d of deps[a] || []) include(d);
  }
  if (set.delete(k)) {
    let removed;
    do {
      removed = false;
      for (const a of set)
        if (deps[a]?.some((d) => !set.has(d))) {
          set.delete(a);
          removed = true;
        }
    } while (removed);
  } else include(k);
  grant.value.actions = [...set];
  if (!set.has("sql.view")) {
    grant.value.scopeMode = "NONE";
    values.value = "";
  }
  changed();
}
async function copy() {
  busy.value = true;
  try {
    const v = await api(path(source.value));
    grant.value = {
      actions: v.actions.filter((k: string) => visibleActions.includes(k)),
      version: grant.value.version,
      sourceClusterId: source.value,
      sourceVersion: v.version,
      scopeMode: "NONE",
      values: [],
    };
    values.value = "";
    changed();
    ok("已复制操作权限，请重新选择目标集群的数据范围");
  } finally {
    busy.value = false;
  }
}
async function save() {
  if (busy.value || warning.value) return;
  busy.value = true;
  error.value = "";
  try {
    if (!review.value) {
      review.value = await api(
        path(target.value) + "/preview",
        body.value,
        "POST",
        true,
      );
    } else {
      await api(path(target.value), body.value, "PUT", true);
      dirty.value = false;
      ok("授权已更新");
      close();
      await load(true);
    }
  } catch (e: any) {
    error.value = e.message;
    review.value = undefined;
  } finally {
    busy.value = false;
  }
}
onMounted(() => read(target.value));
</script>
<template>
  <section class="access">
    <div class="between">
      <div>
        <b>{{ row.displayName }}</b> <small>{{ row.username }}</small>
      </div>
      <select
        aria-label="授权集群"
        :value="target"
        :disabled="busy || !!review"
        @change="
          (e) => {
            const el = e.target as HTMLSelectElement;
            const c = el.value;
            el.value = target;
            read(c);
          }
        "
      >
        <option v-for="c in clusters" :value="c.id">{{ c.name }}</option>
      </select>
    </div>
    <template v-if="grant && !review">
      <fieldset :disabled="busy">
        <div class="choices row">
          <button
            v-for="(_, n) in presets"
            :class="['btn', { picked: mode === n }]"
            @click="preset(String(n))"
          >
            {{ n }}
          </button>
          <template v-if="clusters.length > 1">
            <select v-model="source" aria-label="来源集群">
              <option value="">从其他集群复制</option>
              <option
                v-for="c in clusters.filter((v: any) => v.id !== target)"
                :value="c.id"
              >
                {{ c.name }}
              </option></select
            ><button class="link" :disabled="!source" @click="copy">
              复制
            </button>
          </template>
        </div>
        <div v-if="grant.actions.includes('sql.view')" class="scope row">
          SQL 数据范围<select
            aria-label="SQL 数据范围"
            v-model="grant.scopeMode"
            @change="
              values = '';
              changed();
            "
          >
            <option v-for="(v, k) in scopes" :value="k">{{ v }}</option>
          </select>
          <input
            v-if="['DB', 'ACCOUNT'].includes(grant.scopeMode)"
            aria-label="范围值"
            v-model="values"
            @input="changed"
            :placeholder="
              grant.scopeMode === 'DB'
                ? '数据库名，多个用逗号分隔'
                : '执行账号，多个用逗号分隔'
            "
          />
        </div>
        <div class="matrix">
          <div v-for="(v, k) in groups" :key="k" class="group">
            <b>{{ v }}</b>
            <div>
              <label
                v-for="a in visibleActions.filter((a) => a.startsWith(k + '.'))"
                :key="a"
                :class="{ sensitive: risky(a) }"
              >
                <input
                  type="checkbox"
                  :aria-label="labelFor(a)"
                  :checked="grant.actions.includes(a)"
                  @change="toggle(a)"
                />{{ names[a.split(".")[1]] }}</label
              >
            </div>
          </div>
        </div>
      </fieldset>
    </template>
    <template v-else-if="review">
      <h2>确认授权变更</h2>
      <p>{{ selected?.name }} · {{ row.username }}</p>
      <div
        class="diff"
        v-for="(name, k) in { added: '新增权限', removed: '撤销权限' }"
      >
        <b>{{ name }} · {{ review[k].length }}</b>
        <div class="choices row">
          <span
            v-for="a in review[k]"
            :class="[
              'badge',
              k === 'removed' ? 'red' : risky(a) ? 'orange' : 'green',
            ]"
            >{{ labelFor(a) }}</span
          >
        </div>
      </div>
      <div class="diff">
        <b>SQL 数据范围</b>
        <p>{{ scopeLabel(review.before) }} → {{ scopeLabel(review.after) }}</p>
      </div>
      <p class="note warn">
        保存后该用户的现有会话将失效。<template
          v-if="!review.after.actions.length"
          >该用户将无法访问此集群。</template
        ><template v-else-if="review.after.scopeMode === 'ALL'"
          >已选择全部数据范围。</template
        >
      </p>
    </template>
    <p v-else-if="busy">读取授权中…</p>
    <p class="red" v-if="warning || error" role="alert">
      {{ error || warning }}
    </p>
    <Teleport defer to="#access-footer"
      ><div class="bottom row">
        <small v-if="grant">已选 {{ grant.actions.length }} 项</small>
        <button
          class="btn"
          :disabled="busy"
          @click="review ? (review = null) : read(target)"
        >
          {{ review ? "返回修改" : "还原" }}
        </button>
        <button
          class="primary"
          :disabled="busy || !dirty || !!warning || !grant"
          @click="save"
        >
          {{ review ? "确认保存" : "预览变更" }}
        </button>
      </div></Teleport
    >
  </section>
</template>
<style scoped>
.access {
  font-size: 13px;
}
fieldset {
  padding: 0;
  margin: 0;
  border: none;
  min-width: 0;
}
.choices,
.scope {
  flex-wrap: wrap;
  gap: 8px;
  margin: 12px 0;
}
.choices .picked {
  background: var(--primary-soft);
  border-color: var(--blue);
  color: var(--blue);
}
.choices select {
  margin-left: auto;
  max-width: 200px;
}
.scope {
  padding: 10px 13px;
  background: var(--bg);
  border-radius: var(--field-radius);
}
.scope input {
  flex: 1;
  min-width: 150px;
}
.matrix {
  overflow: hidden;
  border: 1px solid var(--line);
  border-radius: 8px;
}
.group {
  display: grid;
  grid-template-columns: 106px 1fr;
  border-bottom: 1px solid var(--container);
}
.group b {
  display: flex;
  align-items: center;
  padding: 9px 14px;
  background: var(--bg);
}
.group > div {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 16px;
  padding: 9px 14px;
}
.group label {
  display: flex;
  align-items: center;
  gap: 5px;
}
.sensitive {
  color: var(--warning);
}
.bottom {
  justify-content: flex-end;
  width: 100%;
  flex-wrap: wrap;
}
.bottom small {
  margin-right: auto;
}
.diff {
  border-top: 1px solid var(--line);
  padding-top: 13px;
  overflow-wrap: anywhere;
}
@media (max-width: 620px) {
  .group {
    grid-template-columns: 1fr;
  }
  .between {
    flex-wrap: wrap;
  }
  .between select {
    max-width: 100%;
  }
}
</style>
