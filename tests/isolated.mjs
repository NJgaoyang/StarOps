import { call, range, pass } from "./api.mjs";
import assert from "node:assert/strict";
await call.login(process.env.STAROPS_TEST_PASSWORD ?? "123456");
const api = (p, ...a) => call("/clusters/1/" + p, ...a);
const caps = await api("probe", {});
console.log(
  "Capabilities",
  caps
    .map((r) =>
      [r.target, r.key, r.state, r.reasonCode].filter(Boolean).join(" "),
    )
    .join("\n"),
);
const cluster = (await api("nav")).cluster;
console.log("Build", cluster.engineVersion);
assert(cluster.engineVersion.startsWith("3.3.22"));
const nodes = await api("nodes");
assert.equal(nodes.items.length, 2);
const tables = await api("storage");
console.log(
  "Tables, partitions",
  tables.items.length,
  (await api("storage/" + tables.items[0].id + "/partitions")).total,
);
const rows = (await api("queries?limit=200&" + range)).items;
console.log(
  "Queries",
  rows.length,
  rows
    .filter((r) => r.profileState)
    .map((r) => [r.state, r.durationMs, r.profileState, r.origin]),
);
const prof = rows.find(
  (q) => q.state === "SUCCESS" && q.profileState === "PROFILE",
);
assert(prof);
let plan = await api("queries/" + prof.id + "/plan");
console.log(
  "Profile",
  plan.nodes.map((n) => [n.type, n.actualRows]),
  plan.edges.length,
);
assert(plan.nodes.length >= 3 && plan.edges.length >= 2);
console.log(
  "Analysis",
  (await api("queries/" + prof.id + "/analysis", {})).findings.map(
    (i) => i.ruleKey,
  ),
);
let loads = (await api("loads?" + range)).items;
console.log(
  "Loads",
  loads.map((l) => [l.type, l.state, l.loadedRows, l.progressPct]),
);
assert(loads.some((l) => l.type === "INSERT"));
let metrics = await api(
  "metrics?" +
    range +
    "&metrics=read_qps,read_Bps,stream_load_handled_qps,stream_load_received_Bps,write_qps,write_Bps,successful_batches,connections,latency_p95_ms",
);
console.log(
  metrics.map((s) => [s.metric, s.summary.current, s.summary.total, s.source]),
);
assert.equal(
  metrics.find((s) => s.metric === "write_Bps").summary.total,
  undefined,
);
assert.equal(
  metrics.find((s) => s.metric === "successful_batches").summary.total,
  1,
);
assert.equal(
  metrics.find((s) => s.metric === "latency_p95_ms").summary.current,
  undefined,
);
for (let a of [
  { scope: "WORKLOAD", resourceId: prof.id, action: "CANCEL_QUERY" },
  { scope: "SINGLE", nodeIds: [nodes.items.at(-1).id], action: "RESTART" },
]) {
  const r = await api("preflights", { ...a, reason: "版本安全门" });
  console.log(a.action, r.verdict);
  assert.equal(r.verdict, "BLOCK");
  await api(
    "tasks",
    { preflightId: r.preflightId, planHash: r.planHash, acknowledged: [] },
    "POST",
    422,
  );
}
console.log("SR3322 read-only verification passed");
