<script setup lang="ts">
import { beijingIso } from "./time.mjs";
import { ref, inject, onMounted } from "vue";
import { api, date, can, query, cid } from "./api";
import { Chart } from "./lazy";
import Table from "./Table.vue";
const { row, open, go } = inject<any>("app");
const site = ref<any>(),
  logs = ref<any>(),
  series = ref<any>(),
  errors = ref<string[]>([]);
onMounted(async () => {
  const a = await api("desk/scene?incident=" + row.value.id);
  site.value = a;
  const t = Date.parse(a.at);
  const par = {
    from: beijingIso(t - 900000),
    to: beijingIso(t + 900000),
  };
  const k = (
    {
      clusterCpuPct: "cpu_pct",
      clusterMemPct: "mem_pct",
      cpuPct: "cpu_pct",
      memPct: "mem_pct",
      diskPct: "disk_pct",
      latencyP95Ms: "latency_p95_ms",
    } as any
  )[a.key];
  if (
    k &&
    can("performance.view") &&
    (a.nodeId ||
      ["latencyP95Ms", "clusterCpuPct", "clusterMemPct"].includes(a.key))
  ) {
    try {
      series.value = (
        await api("metrics" + query({ ...par, nodeId: a.nodeId, metrics: k }))
      )[0];
    } catch (e: any) {
      errors.value.push(e.message);
    }
  }
  if (a.nodeId && can("node.logs")) {
    try {
      logs.value = await api(
        "desk/logs" + query({ ...par, nodes: a.nodeId, source: "INFO" }),
      );
    } catch (e: any) {
      errors.value.push(e.message);
    }
  }
});
</script>
<template>
  <template v-if="site">
    <h2>告警现场 · {{ date(site.at) }} 前后 15 分钟</h2>
    <p class="note">
      {{ site.nodeId ? "节点 #" + site.nodeId : "未核实节点身份或无访问权限" }}
      <button
        class="link"
        v-if="can('inspection.view')"
        @click="go('diagnostic', cid, { at: site.at, nodeId: site.nodeId })"
      >
        诊断包
      </button>
    </p>
    <template v-if="series"
      ><h2>{{ series.semantics }} · {{ series.unit }}</h2>
      <Chart :data="series" color="#2868f5"
    /></template>
    <p v-for="m in errors" class="note warn">{{ m }}</p>
    <h2>节点日志</h2>
    <template v-if="logs"
      ><p class="note">
        {{ logs.message }} {{ logs.partial ? "部分结果" : "" }}
        {{ logs.warnings?.join(" · ") }}
      </p>
      <Table
        :rows="logs.items"
        :cols="{ at: '时间', level: '级别', message: '内容' }"
    /></template>
    <small v-else>暂无可读日志</small>
    <template v-if="site.tasks"
      ><h2>同期运维</h2>
      <Table
        :rows="site.tasks"
        :cols="{
          taskId: '任务',
          kind: '类型',
          nodeId: '节点',
          state: '状态',
          startedAt: '时间',
        }"
        ><template #default="{ row: t }"
          ><button class="link" @click="open('tasks', { id: t.taskId })">
            对账
          </button></template
        ></Table
      ></template
    >
    <template v-if="site.queries"
      ><h2>同期启动的查询 · 最多 200 条</h2>
      <Table
        :rows="site.queries"
        :cols="{
          linkBasis: '关联依据',
          queryId: '查询 ID',
          account: '账号',
          state: '状态',
          startedAt: '开始',
        }"
        ><template #default="{ row: q }"
          ><button class="link" @click="open('query', q)">
            详情
          </button></template
        ></Table
      ></template
    >
  </template>
</template>
