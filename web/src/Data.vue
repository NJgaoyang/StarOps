<script setup lang="ts">
import Segments from "./Segments.vue";
import { inject, ref, computed, watch } from "vue";
import {
  Search,
  Plus,
  SlidersHorizontal,
  Columns3,
  ShieldCheck,
  RotateCw,
  Settings,
  Mail,
} from "lucide-vue-next";
import {
  api,
  can,
  num,
  admin,
  label,
  ok,
  confirm,
  requestText,
  query,
  date,
} from "./api";
import ConfigDialog from "./ConfigDialog.vue";
import "element-plus/es/components/popover/style/css";
import { stored, save } from "./work";
import { cid } from "./api";
import Checks from "./Checks.vue";
import Planning from "./Planning.vue";
import Table from "./Table.vue";
const {
  page,
  go,
  alertLive,
  nav,
  filters: f,
  tab,
  data,
  summary: s,
  load,
  open,
  selected,
  reset,
  range,
  custom,
} = inject<any>("app");
const opts = ref<any>({}),
  sql = computed(() => ["sql", "slow"].includes(page.value)),
  inspecting = ref(false);
const tabs: any = {
  HISTORY: "执行历史",
  LIVE: "运行中",
  SLOW: "慢 SQL",
  FAILURES: "失败与取消",
};
const counts: any = {
  HISTORY: "history",
  LIVE: "running",
  SLOW: "slow",
  FAILURES: "failedOrCancelled",
};
const columns: any = {
  nodes: {
    kind: "节点名称",
    displayAddress: "主机地址",
    role: "角色",
    state: "状态",
    cpuPct: "CPU",
    memPct: "内存",
    diskPct: "磁盘",
    warnings: "资源预警",
  },
  mvs: {
    name: "视图名称",
    database: "数据库",
    baseTables: "基表",
    schedule: "调度方式",
    lastRunAt: "最近刷新",
    state: "状态",
  },
  tasks: {
    id: "编号",
    title: "任务说明",
    action: "动作",
    actor: "发起人",
    createdAt: "创建时间",
    state: "状态",
    completedSteps: "已完成",
    totalSteps: "总步骤",
  },
  alerts: {
    title: "告警名称",
    object: "对象",
    reason: "触发原因",
    severity: "级别",
    firstAt: "首次触发",
    lastAt: "最近更新",
    state: "状态",
  },
  inspection: {
    id: "报告编号",
    startedAt: "巡检时间",
    manual: "手动触发",
    passed: "通过",
    attention: "需关注",
    unknown: "未知",
    state: "状态",
  },
  audit: {
    at: "操作时间",
    actor: "账号",
    action: "动作",
    target: "操作对象",
    outcome: "结果",
    mode: "环境",
  },
};
const complete = computed(() =>
  !sql.value
    ? columns[page.value]
    : {
        startedAt: "开始时间",
        maskedSql: "SQL 摘要",
        sqlClass: "SQL 类型",
        account: "账号",
        database: "数据库",
        state: "状态",
        [tab.value === "LIVE" ? "elapsedMs" : "durationMs"]: "耗时",
        scanBytes: "扫描量",
        origin: "来源",
        ...(tab.value === "LIVE"
          ? {
              connectionId: "连接",
              feNodeId: "FE",
              queryId: "查询 ID",
              liveCpuMs: "累计 CPU",
              memoryBytes: "当前内存",
              observedRows: "扫描行",
              spillBytes: "落盘",
              resourceGroup: "资源组",
              lastSeen: "最近观测",
            }
          : { queryId: "Query ID", feNodeId: "FE", profileState: "Profile" }),
      },
);
const pref = page.value === "nodes" ? "nodeHidden" : "sqlHidden";
const defaultHidden = sql.value
  ? ["origin", "queryId", "feNodeId", "profileState", "scanBytes"]
  : [];
const hidden = ref<string[]>(
    stored(pref, defaultHidden).map((k: string) =>
      page.value !== "nodes"
        ? k
        : k === "name"
          ? "kind"
          : k === "host"
            ? "displayAddress"
            : k,
    ),
  ),
  saved = ref<any>(stored("sqlViews", {})),
  customName = ref("");
const cols = computed(() =>
  !sql.value && page.value !== "nodes"
    ? complete.value
    : Object.fromEntries(
        Object.entries(complete.value).filter(
          ([k]) => !hidden.value.includes(k),
        ),
      ),
);
const activity = ref<any[]>([]);
watch(
  data,
  async () => {
    if (page.value === "nodes" && can("task.view"))
      activity.value = (await api("desk/activity")).items;
  },
  { immediate: true },
);
const columnsDraft = ref<string[]>(),
  viewsDraft = ref<Record<string, any>>({});
const visibleCount = computed(
  () =>
    Object.keys(complete.value).filter((k) => !columnsDraft.value?.includes(k))
      .length,
);
function editColumns() {
  columnsDraft.value = [...hidden.value];
  viewsDraft.value = { ...saved.value };
  customName.value = "";
}
async function applyColumns() {
  const name = customName.value.trim();
  const hiding = columnsDraft.value!;
  if (!visibleCount.value) return;
  if (sql.value && name) {
    if (
      Object.hasOwn(viewsDraft.value, name) &&
      !(await confirm("该名称已存在，确认覆盖视图？"))
    )
      return;
    viewsDraft.value = {
      ...viewsDraft.value,
      [name]: {
        tab: tab.value,
        filters: { ...f.value },
        hidden: hiding,
        range: range.value,
        custom: custom.value,
      },
    };
  }
  if (sql.value) {
    saved.value = viewsDraft.value;
    save("sqlViews", saved.value);
  }
  save(pref, hiding);
  hidden.value = hiding;
  columnsDraft.value = undefined;
  ok("已按账号和集群保存至本机");
}
async function useView(v: any) {
  if (
    (customName.value ||
      JSON.stringify(viewsDraft.value) !== JSON.stringify(saved.value) ||
      JSON.stringify(columnsDraft.value) !== JSON.stringify(hidden.value)) &&
    !(await confirm("放弃未保存的修改并切换视图？"))
  )
    return;
  columnsDraft.value = undefined;
  reset(Object.hasOwn(tabs, v.tab) ? v.tab : "HISTORY");
  // 旧版保存的业务视图可能省略默认类型。
  Object.assign(f.value, { sqlScope: "BUSINESS" }, v.filters);
  delete f.value.templateId;
  range.value = v.range;
  custom.value = v.custom;
  hidden.value = [...v.hidden];
  load(true);
}
function hide(k: string) {
  const list = columnsDraft.value!;
  columnsDraft.value = list.includes(k)
    ? list.filter((x) => x !== k)
    : [...list, k];
}
const cards = computed(() => {
  let a = s.value,
    first = data.value.items?.[0];
  if (page.value === "nodes")
    return [
      ["节点总数", a.total],
      ["在线节点", a.online],
      ["在线 FE", a.feOnline],
      ["在线 BE", a.beOnline],
    ];
  if (page.value === "sql")
    return [
      ["执行记录", a.history],
      ["运行中", a.running],
      ["样本 P95", a.p95Ms, "毫秒"],
      ["慢 SQL", a.slow],
    ];
  if (page.value === "slow")
    return [
      ["慢查询", a.slow],
      ["平均耗时", a.slowAvgMs, "ms"],
      ["最长耗时", a.slowMaxMs, "ms"],
      ["累计耗时", a.slowSumMs, "ms"],
    ];
  if (page.value === "inspection" && first)
    return [
      ["检查项", first.total],
      ["通过", first.passed],
      ["需关注", first.attention],
      ["未知", first.unknown],
    ];
  if (["mvs", "alerts", "tasks"].includes(page.value))
    return [
      ["筛选结果", data.value.total],
      ...Object.entries(
        data.value.counts?.length
          ? Object.fromEntries(
              data.value.counts
                .slice(0, 3)
                .map((a: any) => [label(a.key), a.count]),
            )
          : data.value.items.reduce((v: any, r: any) => {
              let k = label(r.state) + " · 本页";
              v[k] = (v[k] ?? 0) + 1;
              return v;
            }, {}),
      ).slice(0, 3),
    ];
  return [];
});
function change(t: string) {
  const shared = { ...f.value };
  delete shared.slowThresholdMs;
  delete shared.outcome;
  reset(t);
  Object.assign(f.value, shared);
  load(true);
}
const expanded = ref(false);
const advancedCount = computed(
  () =>
    [
      "queryId",
      "digest",
      "feNodeId",
      "account",
      "db",
      "origin",
      "sort",
      "minDurationMs",
    ].filter((key) => f.value[key] !== undefined && f.value[key] !== "").length,
);
function resetFilters() {
  reset(tab.value);
  expanded.value = false;
  load(true);
}
function filter(o: any) {
  Object.assign(f.value, o);
  load(true);
}
function details(r: any) {
  open(sql.value ? "query" : page.value, r);
}
async function scan() {
  inspecting.value = true;
  try {
    const r = await api("inspections", {});
    await load(true);
    open("inspection", r);
  } finally {
    inspecting.value = false;
  }
}
async function transition(row: any, action: string) {
  let reason =
    action === "CLOSE"
      ? await requestText(
          "关闭告警",
          "处理说明",
          (v) => v.length >= 1 && v.length <= 240,
          "请输入 1 至 240 个字符",
        )
      : undefined;
  if (action === "CLOSE" && !reason) return;
  if (await confirm(label(action) + "告警「" + row.title + "」？")) {
    await api("alerts/" + row.id + "/transition", {
      action,
      reason,
      version: row.version,
    });
    ok("告警状态已更新");
    load();
  }
}
watch(
  () => (sql.value ? f.value.sqlScope : undefined),
  async (sqlScope, _, onCleanup) => {
    if (!sql.value) return;
    let current = true;
    onCleanup(() => (current = false));
    const result = await api("queries/options" + query({ sqlScope }));
    if (current) opts.value = result;
  },
  { immediate: true },
);
</script>
<template>
  <ConfigDialog
    v-if="columnsDraft"
    :title="sql ? '自选列与视图' : '自选列'"
    :model="[columnsDraft, viewsDraft, customName]"
    :disabled="!visibleCount"
    @close="columnsDraft = undefined"
    @submit="applyColumns"
  >
    <div class="between full">
      <strong>显示列 · 已选 {{ visibleCount }} 项</strong
      ><button
        type="button"
        class="link"
        @click="columnsDraft = [...defaultHidden]"
      >
        恢复默认
      </button>
    </div>
    <div
      class="full choices-grid"
      :class="sql ? 'view-columns' : 'node-columns'"
    >
      <label v-for="(title, k) in complete" :key="k"
        ><input
          type="checkbox"
          :checked="!columnsDraft.includes(String(k))"
          :disabled="!columnsDraft.includes(String(k)) && visibleCount === 1"
          @change="hide(String(k))"
        />{{ title }}</label
      >
    </div>
    <template v-if="sql">
      <label class="full"
        >保存当前视图<input
          v-model="customName"
          maxlength="32"
          placeholder="输入本机视图名称，留空仅保存列设置"
      /></label>
      <div class="full saved-views" v-if="Object.keys(viewsDraft).length">
        <div class="between" v-for="(v, k) in viewsDraft" :key="k">
          <button type="button" class="link" @click="useView(v)">
            {{ k }}
          </button>
          <button
            type="button"
            class="link red"
            :aria-label="'删除视图 ' + k"
            @click="delete viewsDraft[k]"
          >
            删除
          </button>
        </div>
      </div>
    </template>
  </ConfigDialog>
  <Checks v-if="page === 'inspection'" />
  <div
    class="cards"
    :class="{ sqlcards: cards.length === 5 }"
    v-if="cards.length > 1"
    :style="{ '--card-count': cards.length }"
  >
    <div class="panel" v-for="a in cards">
      <small>{{ a[0] }}</small>
      <div class="value">
        {{ num(a[1]) }} <small>{{ a[2] }}</small>
      </div>
    </div>
  </div>
  <section class="panel">
    <div class="node-toolbar" v-if="page === 'nodes'">
      <Segments label="节点筛选">
        <button
          v-for="kind of ['', 'FE', 'BE', '预警']"
          :key="kind"
          :aria-pressed="(f.resourceWarning ? '预警' : f.kind || '') === kind"
          :class="{
            active: (f.resourceWarning ? '预警' : f.kind || '') === kind,
          }"
          @click="
            filter({
              kind: kind === '预警' ? '' : kind,
              resourceWarning: kind === '预警',
            })
          "
        >
          {{ kind || "全部节点" }}
        </button>
      </Segments>
      <form
        class="filter node-search"
        role="search"
        @submit.prevent="load(true)"
      >
        <input
          type="search"
          aria-label="搜索 IP / 节点名称"
          placeholder="搜索 IP / 节点名称"
          v-model.trim="f.q"
          @input="selected = []"
        />
        <button class="primary" type="submit"><Search />查询</button>
        <button class="btn" type="button" @click="resetFilters">重置</button>
      </form>
      <div class="node-actions">
        <button class="btn" type="button" @click="editColumns">
          <Columns3 />自选列
        </button>
        <button
          v-if="can('node.rolling')"
          class="btn"
          @click="
            open(
              'operation',
              {},
              { action: 'ROLLING_RESTART', scope: 'CLUSTER' },
            )
          "
        >
          <RotateCw />滚动重启
        </button>
        <button
          v-if="admin()"
          class="btn"
          :disabled="!selected.length"
          @click="
            open(
              'ssh',
              data.items.find((a: any) => a.id === selected[0]),
              { nodes: data.items.filter((a: any) => selected.includes(a.id)) },
            )
          "
        >
          批量 SSH
        </button>
      </div>
    </div>
    <div class="list-tools" v-if="page === 'alerts'">
      <Segments label="告警状态">
        <button
          v-for="state in ['', 'OPEN', 'ACKED', 'CLOSED']"
          :aria-pressed="(f.state || '') === state"
          :class="{ active: (f.state || '') === state }"
          @click="filter({ state })"
        >
          {{ state ? label(state) : "全部告警" }}
        </button>
      </Segments>
      <form class="filter tool-set" role="search" @submit.prevent="load(true)">
        <input
          v-model.trim="f.q"
          type="search"
          aria-label="搜索告警"
          placeholder="搜索告警名称或对象"
        />
        <button class="primary"><Search />查询</button>
        <button class="btn" type="button" @click="resetFilters">重置</button>
      </form>
      <div class="tool-set tool-end">
        <span
          :class="['live-indicator', { connected: alertLive }]"
          :title="alertLive ? '正在接收实时告警' : '事件连接未就绪，请刷新检查'"
          >{{ alertLive ? "实时" : "未连接" }}</span
        >
        <button v-if="can('alert.rule')" class="btn" @click="go('rules')">
          <SlidersHorizontal />告警策略</button
        ><button v-if="can('alert.ding')" class="btn" @click="go('channels')">
          <Mail />钉钉机器人
        </button>
      </div>
    </div>
    <div class="list-tools" v-if="page === 'tasks'">
      <Segments label="任务状态">
        <button
          v-for="(v, k) in {
            ALL: '全部',
            OPEN: '未结束',
            FAILED: '失败',
            ENDED: '已结束',
          }"
          :aria-pressed="(f.group || 'ALL') === k"
          :class="{ active: (f.group || 'ALL') === k }"
          @click="filter({ group: k })"
        >
          {{ v }}
        </button>
      </Segments>
      <div class="tool-set tool-end">
        <Planning />
        <button
          v-if="can('node.rolling')"
          class="btn"
          @click="
            open(
              'operation',
              {},
              { action: 'ROLLING_RESTART', scope: 'CLUSTER' },
            )
          "
        >
          滚动重启</button
        ><button
          v-if="can('cluster.lifecycle')"
          class="primary"
          @click="open('operation', {}, { action: 'START', scope: 'CLUSTER' })"
        >
          <Plus />集群操作
        </button>
      </div>
    </div>
    <div class="between" v-if="page === 'inspection'">
      <h2>巡检报告</h2>
      <small
        >上次人工巡检　{{
          s.items?.[0]?.startedAt ? date(s.items[0].startedAt) : "暂无"
        }}</small
      >
      <button
        v-if="can('inspection.run')"
        class="primary"
        :disabled="inspecting"
        @click="scan"
      >
        <ShieldCheck />立即巡检
      </button>
    </div>
    <form
      class="filter"
      v-if="sql || ['audit', 'mvs'].includes(page)"
      @submit.prevent="load(true)"
    >
      <div class="list-tools">
        <Segments label="查询类型" class="tabs" v-if="page === 'sql'">
          <button
            type="button"
            v-for="(name, k) in tabs"
            :aria-pressed="k === tab"
            :class="{ active: k === tab }"
            @click="change(String(k))"
          >
            {{ name }} <small>{{ s[counts[k]] }}</small>
          </button>
        </Segments>

        <div class="tool-set query-fields">
          <select
            v-if="sql"
            aria-label="SQL 类型"
            :value="f.sqlScope"
            @change="
              filter({ sqlScope: ($event.target as HTMLSelectElement).value })
            "
          >
            <option value="BUSINESS">业务 SQL</option>
            <option value="DML">数据变更</option>
            <option value="PROBE">疑似探活</option>
            <option value="COLLECTOR">采集 SQL</option>
            <option value="ALL">全部 SQL</option>
          </select>
          <input
            v-model.trim="f.q"
            type="search"
            :placeholder="
              sql
                ? '搜索 SQL / 查询 ID'
                : page === 'audit'
                  ? '搜索账号或动作'
                  : '搜索名称或对象'
            "
          />
          <input
            v-if="page === 'audit'"
            v-model.trim="f.actor"
            placeholder="精确账号"
          />
          <input
            v-if="page === 'mvs'"
            v-model.trim="f.state"
            placeholder="视图状态"
          />
          <template v-if="tab === 'SLOW'"
            ><label
              >耗时 ≥
              <input
                type="number"
                step=".001"
                min=".001"
                :value="(f.slowThresholdMs || 5000) / 1000"
                @input="
                  f.slowThresholdMs = Math.round(
                    Number(($event.target as HTMLInputElement).value) * 1000,
                  )
                "
              />
              秒</label
            >
            <select v-model="f.outcome" aria-label="执行结果">
              <option
                v-for="v of [
                  'SUCCESS',
                  'ALL',
                  'FAILED',
                  'CANCELLED',
                  'TIMEOUT',
                ]"
                :value="v"
              >
                {{ v === "ALL" ? "全部结果" : label(v) }}
              </option>
            </select></template
          >
        </div>
        <div class="tool-set">
          <button type="submit" class="primary"><Search />查询</button>
          <button class="btn" type="button" @click="resetFilters">重置</button>
          <button
            type="button"
            v-if="sql"
            class="btn"
            @click="expanded = !expanded"
            :aria-expanded="expanded"
            :class="{ blue: advancedCount }"
          >
            <SlidersHorizontal />更多筛选{{
              advancedCount ? " (" + advancedCount + ")" : ""
            }}
          </button>
        </div>
        <div class="tool-end" v-if="sql">
          <button
            class="btn view-toggle"
            type="button"
            aria-label="自选列与视图"
            title="自选列与视图"
            @click="editColumns"
          >
            <Columns3 /><span>自选列与视图</span>
          </button>
        </div>
      </div>
      <div class="advanced" v-if="sql && expanded">
        <input
          type="search"
          v-model.trim="f.queryId"
          placeholder="精确 Query ID"
        />
        <input type="search" v-model.trim="f.digest" placeholder="Digest" />
        <input
          v-model.trim="f.feNodeId"
          placeholder="FE 节点编号"
          size="10"
          pattern="[1-9][0-9]*"
        />
        <select v-model="f.account" aria-label="账号">
          <option :value="undefined">全部账号</option>
          <option v-for="u of opts.accounts">{{ u }}</option>
        </select>
        <select v-model="f.db" aria-label="数据库">
          <option :value="undefined">全部数据库</option>
          <option v-for="d of opts.databases">{{ d }}</option>
        </select>
        <select v-model="f.origin" aria-label="来源">
          <option :value="undefined">全部来源</option>
          <option value="PROC">{{ label("PROC") }}</option>
          <option value="DETAIL">{{ label("DETAIL") }}</option>
          <option value="AUDIT">{{ label("AUDIT") }}</option>
        </select>
        <input
          v-if="tab !== 'SLOW'"
          v-model.number="f.minDurationMs"
          type="number"
          placeholder="最短耗时 ms"
          min="0"
        />
        <select v-model="f.sort" aria-label="排序">
          <option :value="undefined">最新执行</option>
          <option value="START_ASC">最早执行</option>
          <option value="DURATION_DESC">耗时最长</option>
          <option value="DURATION_ASC">耗时最短</option>
        </select>
      </div>
    </form>
    <div
      class="row tools"
      v-if="page === 'nodes' && selected.length && can('node.batch')"
    >
      已选 {{ selected.length }} 项
      <button class="link" @click="selected = []">清空</button>
      <template v-for="a of ['START', 'STOP', 'RESTART']"
        ><button
          class="btn"
          :disabled="!selected.length"
          v-if="can('node.' + a.toLowerCase())"
          @click="
            open(
              'operation',
              {},
              { action: a, scope: 'BATCH', nodeIds: selected },
            )
          "
        >
          批量{{ label(a) }}
        </button></template
      >
    </div>
    <Table
      class="record-table"
      :rows="data.items"
      :cols="cols"
      :pick="page === 'nodes' && (can('node.batch') || admin())"
      v-model="selected"
    >
      <template #empty>{{
        page === "nodes" && f.q
          ? "未找到匹配的节点"
          : page === "nodes" && f.resourceWarning
            ? "当前没有预警节点"
            : page === "nodes" && f.kind
              ? "暂无 " + f.kind + " 节点"
              : page !== "nodes" && Object.keys(f).length
                ? "暂无匹配记录"
                : nav.partial || !nav.lastSuccessAt
                  ? "采集尚未完成"
                  : tab === "LIVE"
                    ? "暂无运行中查询"
                    : "暂无记录"
      }}</template>
      <template #default="{ row }">
        <button class="link" @click="details(row)">详情</button>
        <template v-if="page === 'nodes'">
          <button
            v-for="a of activity.filter((v: any) => v.nodeId === row.id)"
            class="link"
            @click="open('tasks', { id: a.taskId })"
          >
            #{{ a.taskId }} {{ label(a.state) }} · 步骤 {{ a.sequence }}
          </button>
          <button
            v-if="can('node.config')"
            class="link"
            @click="go('parameters', cid, { nodeId: row.id })"
          >
            参数</button
          ><button
            class="link"
            v-if="can('node.logs')"
            @click="open('logs', row)"
          >
            日志</button
          ><button class="link" v-if="admin()" @click="open('ssh', row)">
            SSH
          </button>
          <button
            v-if="can('node.restart') || can('node.start') || can('node.stop')"
            class="link"
            @click="
              open('operation', row, {
                action: row.alive ? 'RESTART' : 'START',
                scope: 'SINGLE',
                nodeIds: [row.id],
              })
            "
          >
            运维
          </button></template
        >
        <template v-if="page === 'alerts'"
          ><button class="link" @click="open('alerts', row)">查看现场</button
          ><button
            v-if="row.state === 'OPEN' && can('alert.ack')"
            class="link"
            @click="transition(row, 'ACK')"
          >
            确认</button
          ><button
            v-if="row.state !== 'OPEN' && can('alert.close')"
            class="link"
            @click="
              transition(row, row.state === 'CLOSED' ? 'REOPEN' : 'CLOSE')
            "
          >
            {{ row.state === "CLOSED" ? "重开" : "关闭" }}
          </button></template
        >
        <button
          v-if="row.canRefresh && can('mv.refresh')"
          class="link"
          @click="
            open('operation', row, {
              action: 'REFRESH_MV',
              scope: 'WORKLOAD',
              resourceId: row.id,
            })
          "
        >
          刷新
        </button>
        <button
          v-if="page === 'inspection' && can('inspection.export')"
          class="link"
          @click="
            api('exports', {
              domain: 'INSPECTION',
              filters: { inspectionId: row.id },
            })
          "
        >
          导出
        </button>
      </template>
    </Table>
    <small v-if="sql" class="table-meta">
      <template v-if="tab === 'LIVE'">实时快照 {{ date(data.asOf) }}</template>
      <template v-else
        >{{ opts.coverage
        }}<template v-if="opts.earliestAvailable">
          · 最早可查 {{ date(opts.earliestAvailable) }}</template
        >
        <template v-if="s.coverage && s.coverage !== opts.coverage">
          · {{ s.coverage }}</template
        >
        <template v-if="page === 'slow' && s.p95Ms != null">
          · 样本 P95 {{ num(s.p95Ms) }} 毫秒</template
        ></template
      >
    </small>
  </section>
</template>

<style scoped>
.advanced {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(170px, 100%), 1fr));
  gap: 10px;
  padding: 14px;
  background: var(--bg);
  border-radius: 8px;
  margin-bottom: 14px;
}
.advanced > * {
  width: 100%;
}
.saved-views {
  border-top: 1px solid var(--line);
  padding-top: 12px;
}
.saved-views input {
  flex: 1 1 135px;
}
.saved-views .link {
  max-width: 188px;
  white-space: normal;
  overflow-wrap: anywhere;
}
.query-fields label {
  display: flex;
  align-items: center;
  gap: 5px;
  white-space: nowrap;
}
.query-fields input[type="number"] {
  width: 78px;
}
@container (max-width: 1120px) {
  .view-toggle span {
    display: none;
  }
  .filter .tabs button {
    padding-inline: 7px;
    gap: 4px;
  }
  .filter .query-fields input[type="search"] {
    width: 165px;
  }
}
@container (max-width: 600px) {
  .filter .query-fields {
    flex: 1 1 100%;
  }
  .filter .query-fields input[type="search"] {
    width: 100%;
    flex-basis: 100%;
  }
  .filter .query-fields select {
    flex: 1;
  }

  .filter .tabs {
    width: 100%;
  }
  .filter .tabs button {
    flex: 1;
  }
  .filter .tabs small {
    display: none;
  }
}

.node-toolbar,
.node-search,
.node-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}
.node-toolbar {
  flex-wrap: wrap;
  gap: 12px 16px;
  margin-bottom: 16px;
  container-type: inline-size;
}
.node-toolbar .segments {
  max-width: 100%;
}
.node-search input {
  width: clamp(184px, 16vw, 300px);
}
.node-actions {
  margin-left: auto;
}
@container (max-width: 920px) {
  .node-toolbar button.btn,
  .node-toolbar button.primary {
    padding-inline: 9px;
  }
  .node-toolbar .segments button {
    padding-inline: 9px;
  }
  .node-search input {
    width: 170px;
  }
}
@container (max-width: 740px) {
  .node-search {
    flex: 1 0 302px;
  }
  .node-search input {
    width: 0;
    flex: 1;
  }
  .node-actions {
    flex-wrap: wrap;
  }
}
@container (max-width: 510px) {
  .node-toolbar .segments {
    width: 100%;
  }
  .node-toolbar .segments button {
    flex: 1;
  }
  .node-search {
    flex-basis: 100%;
  }
  .node-actions {
    margin-left: 0;
  }
}
</style>
