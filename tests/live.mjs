import { call, range } from "./api.mjs";
import assert from "node:assert/strict";
await call.login(process.env.STAROPS_TEST_PASSWORD ?? "123456");
const api = (p, ...rest) => call("/clusters/1/" + p, ...rest);
const settings = await api("settings");
console.log(
  "Build",
  settings.cluster.engineVersion,
  settings.cluster.status,
  "execution enabled",
  settings.opsEnabled,
);
assert.equal(settings.opsEnabled, false);
assert.equal(settings.cluster.status, "ONLINE");
console.log(
  "Nodes",
  (await api("nodes")).items.map((n) => n.kind + " " + n.state),
);
for (const cap of settings.capabilities)
  console.log(cap.key, cap.state, cap.reasonCode || "");
const charts = await api(
  "metrics?" + range + "&metrics=read_qps,cpu_pct,mem_pct,latency_p95_ms",
);
for (const chart of charts) {
  console.log(chart.metric, chart.summary.current, chart.source);
  if (chart.metric === "latency_p95_ms")
    assert.equal(chart.summary.current, undefined);
  else assert(Number.isFinite(chart.summary.current));
}
