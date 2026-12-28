<script setup lang="ts">
import { ref, onMounted, inject, onUnmounted } from "vue";
import { api, can, date, copy, num, label, display } from "./api";
import Plan from "./Plan.vue";
const { row, go, page } = inject<any>("app");
const plan = ref<any>(),
  analysis = ref<any>(),
  samples = ref<any[]>([]),
  left = ref(""),
  right = ref(""),
  comparison = ref<any>(),
  single = ref(""),
  focus = ref(""),
  raw = ref("");
const q = row.value,
  base = "queries/" + q.id;
let timer: any,
  disposed = false;
async function reveal() {
  if (raw.value) {
    raw.value = "";
    return;
  }
  const r = await api(base + "/reveal", {});
  if (disposed) return;
  raw.value = r.text;
  clearTimeout(timer);
  timer = setTimeout(
    () => (raw.value = ""),
    Math.min(60000, Math.max(0, Date.parse(r.expiresAt) - Date.now())),
  );
}
async function analyze() {
  analysis.value = await api(base + "/analysis", {});
}
async function locate(k: string) {
  focus.value = "";
  await Promise.resolve();
  focus.value = k;
}
async function compare() {
  single.value = "";
  comparison.value = await api(
    "compare?left=" + left.value + "&right=" + right.value,
  );
}
onMounted(async () => {
  if (can("sql.plan")) plan.value = await api(base + "/plan");
  if (can("sql.plan") && can("sql.analyze") && q.templateId) {
    samples.value = (await api("templates/" + q.templateId + "/samples")).items;
    left.value =
      samples.value.find((a) => a.executionId === q.id)?.executionId ||
      samples.value[0]?.executionId;
    right.value = samples.value.find(
      (a) => a.executionId !== left.value,
    )?.executionId;
  }
});
onUnmounted(() => {
  disposed = true;
  clearTimeout(timer);
  raw.value = "";
});
</script>
<template>
  <div class="between">
    <div class="row tools">
      <span class="badge blue">{{ label(q.state) }}</span>{{ q.account }} /
      {{ q.database
      }}<small
        >{{ date(q.startedAt, true) }} · {{ label(q.origin) }} ·
        {{ label(q.sqlClass) }}</small
      >
    </div>
    <button
      v-if="q.state === 'RUNNING' && page !== 'sessions' && can('sql.connect')"
      class="btn"
      @click="
        go('sessions', undefined, {
          connectionId: q.connectionId,
          feNodeId: q.feNodeId,
        })
      "
    >
      查看会话
    </button>
  </div>
  <div class="head">
    <small>Query ID　{{ q.queryId }}</small
    ><button class="link" @click="copy(q.queryId)">复制 ID</button>
  </div>
  <pre>{{ raw || q.maskedSql || "正文未采集" }}</pre>
  <div class="row tools">
    <button v-if="q.maskedSql" class="btn" @click="copy(raw || q.maskedSql)">
      复制当前文本</button
    ><button v-if="can('sql.raw')" class="btn" @click="reveal">
      {{ raw ? "隐藏原文" : "查看原文" }}</button
    ><button class="primary" v-if="can('sql.analyze')" @click="analyze()">
      执行分析
    </button>
  </div>
  <div class="facts">
    <div
      v-for="(name, k) of {
        ...(q.elapsedMs != null
          ? {
              elapsedMs: '已运行',
              liveCpuMs: 'CPU',
              memoryBytes: '当前内存',
              spillBytes: '落盘',
              resourceGroup: '资源组',
              connectionId: '连接 ID',
              feNodeId: 'FE',
              lastSeen: '最近观测',
            }
          : { durationMs: '总耗时' }),
        queueMs: '排队',
        cpuNs: 'CPU 累计 (ns)',
        scanBytes: '扫描字节',
        scanRows: '扫描行数',
        peakMemBytes: '峰值内存',
        returnRows: '返回行数',
      }"
    >
      <small>{{ name }}</small>{{ display(k, q[k] ?? q.stats?.[k]) }}
    </div>
  </div>
  <small
    >结束时间　{{ date(q.finishedAt, true) }}
    {{ q.timeBasis.estimatedEnd ? "（推算）" : "" }}　{{
      q.profileReason
    }}</small
  >
  <div v-if="analysis" class="note">
    <p v-if="analysis.reason">{{ analysis.reason }}</p>
    <p v-for="item in analysis.findings">
      <b>{{ item.title }}</b>　{{ item.detail }}　{{ item.advice }}
      <button
        class="link"
        v-if="item.operatorKey"
        @click="locate(item.operatorKey)"
      >
        定位算子
      </button>
    </p>
  </div>
  <Plan v-if="plan && !comparison" :plan="plan" :focus="focus" />
  <div v-if="samples.length > 1">
    <h2>同模板历史对比</h2>
    <div class="row tools">
      <select v-model="left" @change="comparison = null">
        <option v-for="a in samples" :value="a.executionId">
          A #{{ a.executionId }} · {{ a.durationMs }} ms
        </option>
      </select>
      <button
        class="btn"
        @click="
          [left, right] = [right, left];
          comparison = null;
        "
      >
        交换
      </button>
      <select v-model="right" @change="comparison = null">
        <option v-for="a in samples" :value="a.executionId">
          B #{{ a.executionId }} · {{ a.durationMs }} ms
        </option>
      </select>
      <button class="primary" :disabled="left === right" @click="compare">
        比较
      </button>
      <button class="link" v-if="comparison" @click="comparison = null">
        返回详情
      </button>
    </div>
  </div>
  <div v-if="comparison">
    <p class="note">
      耗时 B / A　{{
        comparison.ratio == null
          ? "口径不一致或基数为零"
          : num(comparison.ratio) + " 倍"
      }}
    </p>
    <div class="facts" v-if="!single">
      <div v-for="delta of comparison.differences" :key="delta.key">
        <small>{{
          (
            {
              durationMs: "总耗时",
              scanBytes: "扫描量",
              queueMs: "排队",
              cpuNs: "CPU 累计",
              peakMemBytes: "峰值内存",
              returnRows: "返回行数",
              scanRows: "扫描行数",
            } as any
          )[delta.key] || delta.key
        }}</small>
        <span
          :class="{
            badge: delta.left !== delta.right,
            blue: delta.left !== delta.right,
          }"
          >{{ delta.left }} → {{ delta.right }} {{ delta.unit }}
          {{ delta.left !== delta.right ? "变化" : "" }}</span
        >
        {{ delta.comparable ? "" : "不可直接比较" }}
      </div>
    </div>
    <div class="row tools">
      <button class="btn" v-for="side in ['A', 'B']" @click="single = side">
        查看 {{ side }} 计划</button
      ><button v-if="single" class="link" @click="single = ''">返回对比</button>
    </div>
    <Plan v-if="single !== 'B'" :plan="comparison.leftPlan" /><Plan
      v-if="single !== 'A'"
      :plan="comparison.rightPlan"
    />
  </div>
</template>
