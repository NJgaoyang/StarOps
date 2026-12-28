<script setup lang="ts">
import { beijingIso, parseTime } from "./time.mjs";
import { metrics as catalog } from "../../contracts/monitoring.json";
import ConfigDialog from "./ConfigDialog.vue";
import { computed, inject, ref, watch } from "vue";
import { deliveryRow, api, date, can, ok, query, confirm, label } from "./api";
import Table from "./Table.vue";
import { Plus, BellOff } from "lucide-vue-next";
const { page, data, windowTime, open } = inject<any>("app");
const ruleTerm = ref("");
const status = ref("");
const severity = ref("");
const readings = ref<Record<string, number>>({});
const missing = (key: string) =>
  key.endsWith("Pct") && readings.value[key] == null;
const immediate = new Set([
  "clusterCpuPct",
  "clusterMemPct",
  "clusterOffline",
  "clusterPartial",
  "nodeOffline",
]);
const conditions: Record<string, string> = {
  clusterOffline: "全部节点离线或拓扑不可读",
  clusterPartial: "部分节点离线",
  nodeOffline: "FE 或 BE 心跳离线",
};
const metricTitle = (row: any) =>
  ["cpuPct", "memPct"].includes(row.key) ? "节点 " + row.title : row.title;
const metrics = computed(() =>
  rules.value
    .filter((r) => r.key === r.rule.expressionKey)
    .map((r) => ({ key: r.key, title: metricTitle(r) }))
    .sort(
      (a, b) => Number(immediate.has(b.key)) - Number(immediate.has(a.key)),
    ),
);
const metricName = (key: string) =>
  metrics.value.find((m) => m.key === key)?.title;
const rows = computed(() => {
  const q = ruleTerm.value.trim().toLowerCase();
  return rules.value
    .map((v) => {
      const {
        expressionKey: key,
        threshold,
        enabled,
        severity,
        durationSec,
      } = v.rule;
      const custom = key !== v.key;
      const condition =
        conditions[key] || "≥ " + threshold + " " + ruleUnit(key);
      return {
        ...v,
        custom,
        metric: key,
        name: custom ? v.title : metricTitle(v),
        condition:
          custom && !conditions[key]
            ? metricName(key) + " " + condition
            : condition,
        trigger: durationSec ? "持续 " + durationSec + " 秒" : "立即触发",
        severity,
        status: enabled ? "ENABLED" : "DISABLED",
      };
    })
    .filter(
      (v) =>
        (!status.value || status.value === v.status) &&
        (!severity.value || severity.value === v.severity) &&
        (v.name + " " + v.condition).toLowerCase().includes(q),
    )
    .sort(
      (a, b) =>
        Number(b.custom) - Number(a.custom) ||
        (a.custom
          ? Number(b.id) - Number(a.id)
          : Number(immediate.has(b.metric)) - Number(immediate.has(a.metric))),
    );
});
function resetFilters() {
  ruleTerm.value = status.value = severity.value = "";
}
const config = ref<any>({}),
  rules = ref<any[]>([]),
  draft = ref<any>(),
  tests = ref<any[]>([]),
  muted = ref<any>({}),
  begin = ref(""),
  end = ref(""),
  topic = ref(""),
  id = ref(""),
  trace = ref<any>(),
  busy = ref(false);
const templates: any = {
  cpuPct: [85, 95],
  memPct: [85, 95],
  diskPct: [80, 90],
  latencyP95Ms: [1000, 5000],
};
const engine: Record<string, typeof catalog.fe_down> = catalog;
const muting = ref(false),
  muteVersion = ref(0),
  muteError = ref("");
const localTime = (value: string) => beijingIso(value).slice(0, 16);
function editSilence() {
  const v = muted.value;
  const available = v.to && new Date(v.to).getTime() > Date.now();
  begin.value = available ? localTime(v.from) : "";
  end.value = available ? localTime(v.to) : "";
  muteVersion.value = v.revision;
  muteError.value = "";
  muting.value = true;
}
watch([begin, end], () => (muteError.value = ""));

const tested = ref(false);
watch(
  draft,
  () => {
    tested.value = false;
    tests.value = [];
  },
  { deep: true },
);
function ruleUnit(key: string) {
  const unit = engine[key]?.unit || (key === "latencyP95Ms" ? "ms" : "%");
  return (
    (
      { count: "个", ms: "毫秒", s: "秒", bytes: "字节" } as Record<
        string,
        string
      >
    )[unit] || unit
  );
}
for (const [key, d] of Object.entries(engine)) {
  if (d.threshold)
    templates[key] = Array.from(
      new Set([d.threshold, Math.min(d.limit, Math.ceil(d.threshold * 1.2))]),
    );
}
let revision = 0;
function resetDeliveries() {
  topic.value = "";
  id.value = "";
  return read();
}
async function read(more = false) {
  const request = ++revision;
  try {
    if (page.value === "rules") {
      const result = await api("rules/thresholds");
      if (request !== revision) return;
      rules.value = result.rules;
      readings.value = {
        clusterCpuPct: result.cpuPct,
        clusterMemPct: result.memPct,
      };
      const silence = await api("desk/silence");
      if (request === revision) muted.value = silence;
    } else {
      const r = await api(
        "deliveries" +
          query({
            topic: topic.value,
            sourceId: id.value,
            cursor: more ? config.value.cursor : "",
            limit: 50,
          }),
      );
      if (request !== revision) return;
      if (more) r.items = [...config.value.items, ...r.items];
      config.value = r;
    }
  } catch (e) {
    // 切换页面会取消原页面的在途请求。
    if (!(e instanceof DOMException && e.name === "AbortError")) throw e;
  }
}
watch(data, () => read(), { immediate: true });
function selectMetric(key: string) {
  const preset = rules.value.find((v) => v.key === key);
  draft.value.key = key;
  draft.value.rule.expressionKey = key;
  draft.value.rule.threshold = preset.rule.threshold;
  draft.value.rule.durationSec = 0;
  draft.value.rule.recoverySec = 0;
}
function createRule() {
  draft.value = {
    title: "",
    custom: true,
    rule: { enabled: true, severity: "WARNING" },
  };
  selectMetric(metrics.value[0].key);
}
function edit(v: any) {
  draft.value = {
    id: v.id,
    custom: v.custom,
    title: v.name,
    key: v.metric,
    rule: { ...v.rule },
  };
}
async function submit() {
  if (busy.value) return;
  const v = draft.value;
  busy.value = true;
  try {
    const body = { ...v.rule };
    if (v.custom) body.title = v.title.trim();
    await api(v.id ? "rules/" + v.id : "rules", body, v.id ? "PUT" : "POST");
    draft.value = null;
    if (!v.id) resetFilters();
    ok(v.id ? "告警规则已保存" : "已新增告警规则");
    await read();
  } finally {
    busy.value = false;
  }
}
async function changeRule(row: any, remove = false) {
  const enabled = !row.rule.enabled;
  const action = remove ? "删除" : enabled ? "启用" : "停用";
  if (
    busy.value ||
    !(await confirm(
      action +
        "「" +
        row.name +
        "」？" +
        (remove
          ? "历史告警记录将保留。"
          : enabled
            ? ""
            : "该规则的活动告警将关闭。"),
      action + "告警规则",
      action,
    ))
  )
    return;
  busy.value = true;
  try {
    await api(
      "rules/" + row.id,
      remove ? { version: row.rule.version } : { ...row.rule, enabled },
      remove ? "DELETE" : "PUT",
    );
    ok("已" + action + "告警规则");
    await read();
  } finally {
    busy.value = false;
  }
}
async function silence(cancel = false) {
  if (busy.value) return;
  const from = cancel ? 0 : parseTime(begin.value),
    to = cancel ? 0 : parseTime(end.value);
  if (
    !cancel &&
    (!from || !to || to <= Date.now() || to <= from || to - from > 604800000)
  ) {
    muteError.value = "结束时间须晚于当前时间和开始时间，静默最长为 7 天。";
    return;
  }
  const revision = cancel ? muted.value.revision : muteVersion.value;
  busy.value = true;
  try {
    if (
      !(await confirm(
        cancel
          ? "确认解除静默？"
          : "静默期间仍记录告警，暂停告警通知。确认设置？",
      ))
    )
      return;
    muted.value = await api("desk/silence", { from, to, revision }, "PUT");
    muting.value = false;
    ok(cancel ? "已解除静默" : "已设置静默");
  } finally {
    busy.value = false;
  }
}
async function trial() {
  if (
    busy.value ||
    !document.querySelector<HTMLFormElement>("#rule-editor")?.reportValidity()
  )
    return;
  busy.value = true;
  tested.value = false;
  tests.value = [];
  try {
    let { key, rule } = draft.value;
    let k =
      (
        {
          cpuPct: "cpu_pct",
          diskPct: "disk_pct",
          memPct: "mem_pct",
          latencyP95Ms: "latency_p95_ms",
        } as any
      )[key] || key;
    const nodes =
      key === "latencyP95Ms" || engine[key]?.kind === "集群"
        ? [{ name: "集群" }]
        : (await api("nodes?limit=200")).items.filter(
            (n: any) => n.kind === (engine[key]?.kind || "BE"),
          );
    for (let n of nodes) {
      const [s] = await api(
        "metrics" + query({ ...windowTime.value, metrics: k, nodeId: n.id }),
      );
      let count = 0,
        total = 0,
        duration = -s.stepSec,
        recovery = -s.stepSec,
        active = false,
        alerts = 0,
        recoveries = 0;
      for (let p of s.points) {
        if (p.value == null) {
          duration = recovery = -s.stepSec;
          continue;
        }
        total++;
        if (p.value >= rule.threshold) {
          count++;
          duration += s.stepSec;
          recovery = -s.stepSec;
          if (!active && duration >= rule.durationSec) {
            alerts++;
            active = true;
          }
        } else if (
          p.value <
          rule.threshold * (rule.recoverySec === 0 ? 1 : 0.95)
        ) {
          duration = -s.stepSec;
          recovery += s.stepSec;
          if (active && recovery >= rule.recoverySec) {
            recoveries++;
            active = false;
          }
        } else duration = recovery = -s.stepSec;
      }
      tests.value.push({
        name: n.name,
        count,
        total,
        alerts: total ? alerts : null,
        recoveries: total ? recoveries : null,
        source: s.source,
        step: s.stepSec,
      });
    }
    tested.value = true;
  } finally {
    busy.value = false;
  }
}
</script>
<template>
  <template v-if="page === 'rules'">
    <section class="panel rules-page">
      <div class="list-tools">
        <input
          type="search"
          v-model="ruleTerm"
          aria-label="搜索规则"
          placeholder="搜索规则名称或指标"
        />
        <select v-model="severity" aria-label="筛选告警级别">
          <option value="">全部级别</option>
          <option value="WARNING">警告</option>
          <option value="CRITICAL">严重</option>
        </select>
        <select v-model="status" aria-label="筛选规则状态">
          <option value="">全部状态</option>
          <option value="ENABLED">已启用</option>
          <option value="DISABLED">已停用</option>
        </select>
        <button class="btn" @click="resetFilters">重置</button>
        <div class="tool-set tool-end">
          <button class="btn" @click="open('rules')">基础阈值</button>
          <button
            class="btn"
            :disabled="busy || muted.revision == null"
            @click="editSilence"
          >
            <BellOff />设置静默
          </button>
          <button
            class="primary"
            :disabled="busy || !metrics.length"
            @click="createRule"
          >
            <Plus />新增告警规则
          </button>
        </div>
      </div>
      <div
        v-if="muted.to && new Date(muted.to).getTime() > Date.now()"
        class="list-tools note warn"
      >
        <b>{{ muted.enabled ? "静默中" : "静默待生效" }}</b>
        <span
          >{{ date(muted.from) }} 至 {{ date(muted.to) }} ·
          {{ muted.author }}</span
        >
        <button
          class="link red tool-end"
          :disabled="busy"
          @click="silence(true)"
        >
          解除静默
        </button>
      </div>
      <Table
        class="record-table"
        :rows="rows"
        :cols="{
          name: '规则名称',
          condition: '触发条件',
          trigger: '触发方式',
          severity: '告警级别',
          status: '状态',
        }"
      >
        <template #default="{ row }">
          <button
            class="link edit-rule"
            :data-instant="immediate.has(row.metric)"
            :title="'配置' + row.name"
            :disabled="busy"
            @click="edit(row)"
          >
            编辑
          </button>
          <button class="link" :disabled="busy" @click="changeRule(row)">
            {{ row.rule.enabled ? "停用" : "启用" }}
          </button>
          <button
            class="link red"
            v-if="row.custom && !row.rule.enabled"
            :disabled="busy"
            @click="changeRule(row, true)"
          >
            删除
          </button>
        </template>
        <template #empty>暂无匹配规则</template>
      </Table>
    </section>
    <ConfigDialog
      v-if="draft"
      :title="!draft.id ? '新增告警规则' : '编辑告警规则'"
      :model="draft"
      form-id="rule-editor"
      :busy="busy"
      @close="draft = null"
      @submit="submit"
    >
      <label class="full"
        >规则名称<input
          v-model="draft.title"
          :readonly="!draft.custom"
          required
          pattern=".*\S.*"
          maxlength="64"
          placeholder="请输入规则名称"
      /></label>
      <label class="full"
        >监控指标<select
          required
          :disabled="!!draft.id"
          :value="draft.key"
          @change="selectMetric(($event.target as HTMLSelectElement).value)"
        >
          <option v-for="m in metrics" :value="m.key" :key="m.key">
            {{ m.title }}
          </option>
        </select></label
      >
      <label v-if="conditions[draft.key]"
        >触发条件<input readonly :value="conditions[draft.key]"
      /></label>
      <label v-else
        >触发阈值（{{ ruleUnit(draft.key) }}）<input
          type="number"
          min="1"
          step="any"
          :max="
            engine[draft.key]?.limit ||
            (draft.key === 'latencyP95Ms' ? 60000 : 100)
          "
          v-model.number="draft.rule.threshold"
          required
      /></label>
      <label
        >告警级别<select required v-model="draft.rule.severity">
          <option value="WARNING">警告</option>
          <option value="CRITICAL">严重</option>
        </select></label
      >
      <template v-if="!immediate.has(draft.key)">
        <label
          v-for="(l, k) in {
            durationSec: '持续时间（秒）',
            recoverySec: '恢复时间（秒）',
          }"
          >{{ l
          }}<input
            required
            type="number"
            min="0"
            max="86400"
            v-model.number="draft.rule[k]"
        /></label>
      </template>
      <small v-else-if="draft.key.endsWith('Pct')" class="full">{{
        missing(draft.key)
          ? "暂无有效主机采样"
          : "当前 " + readings[draft.key].toFixed(2) + "%"
      }}</small>
      <label
        ><input type="checkbox" v-model="draft.rule.enabled" />启用规则</label
      >
      <div class="tool-set">
        <button
          type="button"
          class="btn"
          v-for="(v, i) in templates[draft.key]"
          @click="draft.rule.threshold = v"
        >
          {{ i ? "宽松" : "标准" }} · {{ v }}
        </button>
      </div>
      <p role="status" class="full note" v-if="tested && !tests.length">
        当前范围没有可试算的节点
      </p>
      <Table
        class="full"
        v-if="tests.length"
        :rows="tests"
        :cols="{
          name: '目标',
          total: '可用桶',
          step: '间隔秒',
          count: '超限桶',
          alerts: '预计告警',
          recoveries: '预计恢复',
          source: '依据',
        }"
      />

      <template #actions
        ><button
          v-if="
            !immediate.has(draft.key) &&
            can('performance.view') &&
            (can('node.view') ||
              draft.key === 'latencyP95Ms' ||
              engine[draft.key]?.kind === '集群')
          "
          class="btn"
          type="button"
          @click="trial"
          :disabled="busy"
        >
          历史试算
        </button></template
      >
    </ConfigDialog>
    <ConfigDialog
      v-if="muting"
      title="设置静默"
      :model="[begin, end]"
      :busy="busy"
      @close="muting = false"
      @submit="silence()"
    >
      <label
        >开始时间（北京）<input required type="datetime-local" v-model="begin"
      /></label>
      <label
        >结束时间（北京）<input required type="datetime-local" v-model="end"
      /></label>
      <p v-if="muteError" class="full red" role="alert">{{ muteError }}</p>
    </ConfigDialog>
  </template>
  <section v-else class="panel">
    <form class="list-tools" @submit.prevent="read()">
      <select aria-label="投递主题" v-model="topic">
        <option value="">全部主题</option>
        <option v-for="v of ['NODE', 'RESOURCE']" :value="v">
          {{ label(v) }}
        </option></select
      ><input v-model="id" placeholder="来源编号" /><button class="primary">
        筛选</button
      ><button type="button" class="btn" @click="resetDeliveries">重置</button>
    </form>
    <Table
      :rows="(config.items || []).map(deliveryRow)"
      :cols="{
        createdAt: '创建',
        topic: '主题',
        sourceId: '来源',
        state: '状态',
        attempts: '尝试',
        reason: '原因',
        sentAt: '送达',
      }"
      ><template #default="{ row }"
        ><button class="link" @click="trace = row">回执</button></template
      ></Table
    >
    <button class="btn" v-if="config.cursor" @click="read(true)">
      加载更多
    </button>
    <template v-if="trace"
      ><h2>#{{ trace.id }} · {{ trace.preview }}</h2>
      <Table
        :rows="(trace.history || []).map(deliveryRow)"
        :cols="{ attempt: '尝试', at: '时间', state: '状态', reason: '原因' }"
    /></template>
  </section>
</template>

<style scoped>
.rules-page :deep(td[data-field="name"]),
.rules-page :deep(td[data-field="condition"]) {
  max-width: 340px;
  overflow-wrap: anywhere;
  white-space: normal;
}
@container (max-width: 480px) {
  .rules-page .tool-set {
    width: 100%;
    gap: 6px;
  }
  .rules-page .tool-set button {
    padding-inline: 8px;
    flex: 1 0 auto;
  }
  .rules-page .tool-set .btn svg {
    display: none;
  }
  .rules-page .list-tools input[type="search"] {
    flex: 1 0 100%;
  }
  .rules-page .list-tools select {
    flex: 1 0 90px;
  }
}
</style>
