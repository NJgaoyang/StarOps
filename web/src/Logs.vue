<script setup lang="ts">
import { beijingIso } from "./time.mjs";
import Segments from "./Segments.vue";
import { computed, inject, onMounted, ref, watch } from "vue";
import { label, api, can, query, date, bytes } from "./api";
import { ElPopover } from "element-plus";
import { Server } from "lucide-vue-next";
import Table from "./Table.vue";
import { download } from "./work";
const { page, filters, windowTime, data } = inject<any>("app");
const diagnostic = page.value === "diagnostic";
const source = ref(can("node.logs") || diagnostic ? "nodes" : "business");
const nodes = ref<any[]>([]),
  ids = ref<string[]>([]),
  f = ref({ source: "INFO", side: "tail", keyword: "", level: "", context: 1 }),
  busy = ref(false),
  r = ref<any>(),
  bundle = ref<any>(),
  error = ref("");
const rows = computed(
  () =>
    r.value?.items?.filter(
      (v: any) =>
        !f.value.level || source.value === "nodes" || v.level === f.value.level,
    ) || [],
);
const minutes = computed(() => {
  const byTime: any = {};
  for (let v of rows.value) {
    let t = date(v.at).slice(0, -3);
    byTime[t] = (byTime[t] || 0) + 1;
  }
  return Object.entries(byTime).slice(0, 60) as any;
});
const period = computed(() =>
  filters.value.at
    ? {
        from: beijingIso(Date.parse(filters.value.at) - 900000),
        to: beijingIso(Date.parse(filters.value.at) + 900000),
      }
    : windowTime.value,
);
onMounted(async () => {
  if (can("node.view")) {
    nodes.value = (await api("nodes?limit=200")).items;
    ids.value = filters.value.nodeId
      ? [filters.value.nodeId]
      : nodes.value.slice(0, diagnostic ? 6 : 1).map((n) => n.id);
  }
});
watch(
  [data, source, ids, f],
  () => {
    bundle.value = r.value = null;
    error.value = "";
  },
  { deep: true },
);
async function exportBundle() {
  const b = bundle.value;
  await api("desk/download", {
    previewId: b.previewId,
    logs: !!b.logs,
    metrics: b.nodes.some((n: any) => !!n.metrics),
    nodes: b.nodes.length > 0,
  });
  download("diagnostic", b);
}
async function run() {
  busy.value = true;
  error.value = "";
  r.value = bundle.value = null;
  const span = { ...period.value };
  try {
    const parts: any = {
      previewId: Array.from(crypto.getRandomValues(new Uint8Array(16)), (x) =>
        x.toString(16).padStart(2, "0"),
      ).join(""),
      window: span,
      createdAt: beijingIso(Date.now()),
      missing: [],
      nodes: [],
    };
    if (source.value === "business")
      r.value = await api(
        "desk/business" + query({ ...span, keyword: f.value.keyword }),
      );
    else {
      if (can("node.logs") && ids.value.length) {
        const log = await api(
          "desk/logs" +
            query({ ...span, ...f.value, nodes: ids.value.join(",") }),
        );
        r.value = log;
        parts.missing.push(...log.warnings);
        parts.truncated = log.partial;
      } else parts.missing.push("缺少节点日志授权或无可选节点");
      if (diagnostic) {
        for (let id of ids.value) {
          let n = nodes.value.find((n) => n.id === id),
            v: any = {
              id,
              role: n?.role,
              observedAt: n?.observedAt,
              currentState: n?.state,
            };
          if (can("performance.view")) {
            try {
              const metrics = await api(
                "metrics" +
                  query({
                    ...span,
                    nodeId: id,
                    metrics: "cpu_pct,mem_pct,disk_pct,connections,fe_p95_ms",
                  }),
              );
              v.metrics = metrics.map((a: any) => ({
                metric: a.metric,
                coverage: a.summary.coverage,
                source: a.source,
                points: a.points
                  .filter((p: any) => p.value != null)
                  .map((p: any) => [p.at, p.value]),
              }));
              if (!v.metrics.some((a: any) => a.points.length))
                parts.missing.push("节点 " + id + " 所选时间无指标");
            } catch {
              parts.missing.push("节点 " + id + " 无法读取指标");
            }
          } else parts.missing.push("无指标权限");
          parts.nodes.push(v);
        }
        if (!ids.value.length) parts.missing.push("缺节点授权或清单");
        parts.logs = r.value?.items.map(
          ({ at, nodeId, level, message }: any) => ({
            at,
            nodeId,
            level,
            message: message
              .replace(
                /(?:\d{1,3}\.){3}\d{1,3}|[\w.-]+@[\w.-]+|(?:\/[\w.-]+){2,}/g,
                "***",
              )
              .replace(/(user|host|account|用户)[=: ]+\S+/gi, "$1=***"),
          }),
        );
        parts.missing = parts.missing.map((m: string) =>
          nodes.value.reduce(
            (text, n) => text.replaceAll(n.name, "节点 " + n.id),
            m,
          ),
        );
        bundle.value = parts;
      }
    }
  } catch (e: any) {
    error.value = e.message;
  } finally {
    busy.value = false;
  }
}
</script>
<template>
  <section class="panel">
    <div v-if="filters.at" class="note">
      已定位告警前后 15 分钟
      <button
        class="link"
        @click="
          delete filters.at;
          bundle = null;
        "
      >
        使用顶部时间范围
      </button>
    </div>
    <fieldset :disabled="busy" class="naked">
      <div class="list-tools log-toolbar">
        <Segments label="日志来源" v-if="!diagnostic">
          <button
            v-if="can('node.logs')"
            :aria-pressed="source === 'nodes'"
            :class="{ active: source === 'nodes' }"
            @click="source = 'nodes'"
          >
            节点运行日志</button
          ><button
            v-if="can('sql.editor')"
            :aria-pressed="source === 'business'"
            :class="{ active: source === 'business' }"
            @click="source = 'business'"
          >
            业务日志表
          </button>
        </Segments>
        <ElPopover
          v-if="source === 'nodes'"
          trigger="click"
          placement="bottom-start"
          :width="330"
          popper-class="view-picker"
        >
          <template #reference
            ><button
              type="button"
              class="btn"
              title="选择节点"
              :aria-description="
                '已选 ' + ids.length + ' 个，共 ' + nodes.length + ' 个'
              "
            >
              <Server />选择节点<span aria-hidden="true"
                >{{ ids.length }} / {{ nodes.length }}</span
              >
            </button></template
          >
          <div class="log-nodes">
            <label v-for="n of nodes"
              ><input
                type="checkbox"
                v-model="ids"
                :value="n.id"
                :disabled="!ids.includes(n.id) && ids.length >= 6"
              />
              {{ n.kind }} · {{ n.displayAddress || n.host }}
              <small v-if="n.host !== n.name">{{ n.name }}</small></label
            >
          </div>
        </ElPopover>
        <form class="tool-set" @submit.prevent="run">
          <template v-if="source === 'nodes' && can('node.logs')">
            <select v-model="f.source" aria-label="日志文件">
              <option value="INFO">{{ label("INFO") }}</option>
              <option value="WARN">{{ label("WARN") }}</option>
            </select>
            <select v-model="f.side" aria-label="读取位置">
              <option value="head">文件头</option>
              <option value="tail">文件尾</option>
            </select>
            <select aria-label="上下文" v-model.number="f.context">
              <option v-for="n of [0, 1, 2, 3, 5]" :value="n">
                上下 {{ n }} 条
              </option>
            </select>
          </template>
          <select v-model="f.level" aria-label="级别">
            <option value="">全部级别</option>
            <option value="INFO">{{ label("INFO") }}</option>
            <option value="WARN">{{ label("WARN") }}</option>
            <option value="ERROR">{{ label("ERROR") }}</option>
          </select>
          <input
            type="search"
            v-model="f.keyword"
            maxlength="120"
            placeholder="消息关键词"
          />
          <button
            class="primary"
            :disabled="
              busy || (!diagnostic && source === 'nodes' && !ids.length)
            "
          >
            {{ busy ? "读取中…" : diagnostic ? "生成预览" : "检索" }}
          </button>
        </form>
      </div>
    </fieldset>
    <p v-if="error" class="note warn">{{ error }}</p>
    <template v-if="r"
      ><p v-if="r.partial" class="note warn">部分结果</p>
      <p v-for="w in r.warnings" class="note warn">{{ w }}</p>
      <div v-for="n in r.nodes">
        {{ n.name }} · 读取 {{ bytes(n.usedBytes) }} / {{ bytes(n.total) }} ·
        {{ n.status }} · {{ n.count }} 条命中
      </div>
      <template v-if="source === 'business'"
        ><h2>分钟分布</h2>
        <div class="minute" v-for="m in minutes">
          {{ m[0] }}
          <meter
            min="0"
            :max="Math.max(...minutes.map((a: any) => a[1]))"
            :value="m[1]"
          />
          {{ m[1] }}
        </div></template
      >
      <Table
        v-if="!diagnostic"
        :rows="rows"
        :cols="
          source === 'nodes'
            ? {
                name: '节点',
                sequence: '序号',
                at: '时间',
                level: '级别',
                type: '匹配',
                message: '内容',
              }
            : { at: '事件时间', level: '级别', message: '内容' }
        "
      />
    </template>
  </section>
  <section class="panel" v-if="bundle">
    <div class="head">
      <h2>本机预览</h2>
      <button
        v-if="can('inspection.export')"
        class="btn"
        @click="exportBundle()"
      >
        下载 JSON
      </button>
    </div>
    <p class="note warn" v-for="m of bundle.missing">{{ m }}</p>
    <pre class="console">{{ JSON.stringify(bundle, null, 2) }}</pre>
  </section>
</template>

<style scoped>
.log-nodes {
  display: grid;
  gap: 12px;
  max-height: 42vh;
  overflow: auto;
}
.log-nodes label {
  cursor: pointer;
  overflow-wrap: anywhere;
}
.log-nodes small {
  display: block;
  margin-left: 22px;
}
.log-toolbar .tool-set {
  flex: 1 1 604px;
}
.log-toolbar input[type="search"] {
  flex: 1 1 140px;
  min-width: 120px;
  max-width: 280px;
}
.log-toolbar select {
  padding-inline: 9px;
}
@container (max-width: 960px) {
  .log-toolbar:has(.segments) .tool-set {
    flex-basis: 100%;
  }
}
</style>
