<script setup lang="ts">
import { beijingIso } from "./time.mjs";
import ConfigDialog from "./ConfigDialog.vue";
import { inject, ref, watch } from "vue";
import { api, keys, can, colors, query, num, date, ok } from "./api";
import { stored, save, unitNotes } from "./work";
import { metrics as catalog } from "../../contracts/monitoring.json";
import { format, unit } from "./trend.mjs";
import { Chart } from "./lazy";
const { data } = inject<any>("app");
const preset = ref(
    stored("board", { metrics: keys.slice(0, 4), seconds: 3600, nodeId: "" }),
  ),
  charts = ref<any[]>([]),
  nodes = ref<any[]>([]);
const metrics: any = {
  read_qps: "业务 QPS",
  read_Bps: "读取速率",
  stream_load_handled_qps: "导入请求",
  stream_load_received_Bps: "接收字节",
  online_pct: "在线率",
  topology_down: "离线节点",
  connections: "连接",
  latency_p95_ms: "P95",
  cpu_pct: "CPU",
  mem_pct: "内存",
  disk_pct: "磁盘",
  compaction_score: "Compaction",
  fe_p95_ms: "FE P95",
  write_qps: "写入尝试",
  write_Bps: "成功载荷",
  successful_batches: "成功批次",
};
for (const [key, spec] of Object.entries(catalog)) metrics[key] = spec.title;
const draft = ref<any>(),
  busy = ref(false);
const choices = (id: string) => {
  if (!id)
    return keys.concat([
      "write_qps",
      "write_Bps",
      "successful_batches",
      "online_pct",
      "topology_down",
    ]);
  const kind = nodes.value.find((n) => n.id === id)?.kind;
  return Object.entries(catalog)
    .filter(([, s]) => s.kind === kind)
    .map(([k]) => k)
    .concat(
      kind === "FE"
        ? ["connections"]
        : ["read_Bps", "stream_load_handled_qps", "stream_load_received_Bps"],
    );
};
let seq = 0;
async function draw(persist = false) {
  const s = ++seq;
  if (!nodes.value.length && can("node.view"))
    nodes.value = (await api("nodes?limit=200")).items;
  const p = persist ? draft.value : preset.value;
  if (p.nodeId && !nodes.value.some((n) => n.id === p.nodeId)) {
    p.nodeId = "";
    p.metrics = keys.slice(0, 4);
  }
  p.metrics = p.metrics
    .filter((k: string) => choices(p.nodeId).includes(k))
    .slice(0, 16);
  if (!p.metrics.length) {
    charts.value = [];
    return;
  }
  let a = await api(
    "metrics" +
      query({
        nodeId: p.nodeId,
        metrics: p.metrics.join(","),
        from: beijingIso(Date.now() - 1000 * p.seconds),
        to: beijingIso(Date.now()),
      }),
  );
  if (seq !== s) return;
  charts.value = a.map((s: any) => ({
    ...s,
    last: s.summary.samples
      ? s.points.findLast((p: any) => p.value != null)
      : undefined,
  }));
  if (persist) {
    save("board", p);
    preset.value = p;
    draft.value = null;
    ok("已按账号和集群保存至本机");
  }
}
async function apply() {
  if (busy.value) return;
  busy.value = true;
  try {
    await draw(true);
  } finally {
    busy.value = false;
  }
}
watch(data, () => !draft.value && draw(), { immediate: true });
</script>
<template>
  <section class="panel">
    <div class="list-tools">
      <h2>自定义看板</h2>
      <span class="badge">{{ preset.metrics.length }} 项指标</span>
      <span
        >{{
          preset.nodeId
            ? nodes.find((n) => n.id === preset.nodeId)?.displayAddress ||
              "节点指标"
            : "全局指标"
        }}
        · 最近 {{ preset.seconds / 3600 }} 小时</span
      >
      <button
        class="btn tool-end"
        @click="draft = { ...preset, metrics: [...preset.metrics] }"
      >
        配置看板
      </button>
      <ConfigDialog
        v-if="draft"
        title="配置看板"
        :model="draft"
        :busy="busy"
        :disabled="!draft.metrics.length"
        @close="draft = null"
        @submit="apply"
        submit-label="应用并保存"
      >
        <label
          >采集范围<select
            v-model="draft.nodeId"
            @change="draft.metrics = choices(draft.nodeId).slice(0, 4)"
          >
            <option value="">全局指标</option>
            <option v-for="n of nodes" :value="n.id">
              {{ n.kind }} · {{ n.displayAddress || n.host }}
            </option>
          </select></label
        >
        <label
          >时间窗<select v-model="draft.seconds" required>
            <option v-for="n in [1, 6, 24, 168]" :value="n * 3600">
              最近 {{ n }} 小时
            </option>
          </select></label
        >
        <strong class="full config-required"
          >选择指标（{{ draft.metrics.length }} / 16）</strong
        >
        <div class="full choices-grid">
          <label v-for="k in choices(draft.nodeId)" :key="k"
            ><input
              type="checkbox"
              :disabled="
                draft.metrics.length >= 16 && !draft.metrics.includes(k)
              "
              :value="k"
              v-model="draft.metrics"
            />{{ metrics[k] || k }}</label
          >
        </div>
      </ConfigDialog>
    </div>
  </section>
  <div class="boardgrid">
    <section v-for="(s, i) of charts" class="panel">
      <div class="head">
        <h2 :title="unitNotes[s.metric] || s.source">
          {{ s.semantics }}
          <small>{{ unit(s) }}</small>
        </h2>
        <b>{{ format(s, s.last?.value ?? s.summary.current) }}</b>
      </div>
      <Chart
        v-if="s.points.some((v: any) => v.value != null)"
        :data="s"
        :color="colors[i % 8]"
      />
      <p class="empty" v-else>{{ s.source }}</p>
      <small v-if="s.last"
        >最近 {{ date(s.last.at) }} · {{ num(s.summary.samples) }} 条查询</small
      >
      <small v-else :title="unitNotes[s.metric] || s.source"
        >覆盖 {{ num(100 * s.summary.coverage) }}% · {{ date(s.asOf) }}</small
      >
    </section>
  </div>
</template>
