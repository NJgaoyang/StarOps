// 用只读请求核对总览、性能监控、自定义看板共用的数据接口。
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { client } from "../../tests/api.mjs";
const api = client();
await api.login(process.env.LAB_PASS || "123456");
const catalog = JSON.parse(
  readFileSync(new URL("../../contracts/monitoring.json", import.meta.url)),
).metrics;
const { items: clusters } = await api("/clusters");
const cluster = clusters.find((c) =>
  process.env.CLUSTER_ID
    ? c.id === process.env.CLUSTER_ID
    : c.status === "ONLINE",
);
assert(cluster);
const request = (path) => api("/clusters/" + cluster.id + "/" + path);
const until = Date.now();
const range = new URLSearchParams({
  from: new Date(until - 3600000).toISOString(),
  to: new Date(until).toISOString(),
});
function validate(rows) {
  assert(rows.length > 0);
  for (const s of rows) {
    assert(!("previous" in s));
    assert(!("comparisonPct" in s.summary || "comparisonReason" in s.summary));
    assert(
      s.points.every(
        (p) => Date.parse(p.at) >= until - 3600000 && Date.parse(p.at) < until,
      ),
      s.metric,
    );
  }
}
const overview = await request("overview?" + range);
validate(overview.kpis);
validate(overview.trend);
validate([
  (await request("overview/metric?" + range + "&metric=read_qps")).trend,
]);
const keys =
  "read_qps,latency_p95_ms,connections,cpu_pct,mem_pct,online_pct,read_Bps,topology_down,stream_load_handled_qps,stream_load_received_Bps,successful_batches,write_Bps,write_qps,latency_p50_ms,latency_p90_ms,latency_p99_ms";
const charts = await request("metrics?" + range + "&metrics=" + keys);
validate(charts);
assert.equal(charts.length, 16);
console.log("通过 总览、指标详情、集群 16 项指标，仅返回所选时段");
const { items: nodes } = await request("nodes?limit=200");
for (const kind of ["FE", "BE"]) {
  const node = nodes.find((n) => n.kind === kind);
  assert(node);
  const metrics = Object.keys(catalog).filter((k) => catalog[k].kind === kind);
  let samples = 0;
  for (const group of new Set(metrics.map((k) => catalog[k].group))) {
    const groupKeys = metrics.filter((k) => catalog[k].group === group);
    const rows = await request(
      "metrics?" +
        range +
        "&nodeId=" +
        node.id +
        "&metrics=" +
        groupKeys.join(","),
    );
    validate(rows);
    for (const s of rows)
      if (!s.points.some((p) => p.value != null))
        console.log("无样本", catalog[s.metric].title, s.source);
    assert.equal(rows.length, groupKeys.length);
    samples += rows.filter((s) => s.points.some((p) => p.value != null)).length;
  }
  console.log(
    "通过",
    kind,
    metrics.length,
    "项指标，仅返回所选时段，有样本",
    samples,
    "项",
  );
}
