import { call, client, range, pass } from "./api.mjs";
import assert from "node:assert/strict";
const me = await call.login(process.env.STAROPS_TEST_PASSWORD ?? "123456");
const api = (p, ...args) => call("/clusters/1/" + p, ...args);
const user = {
  role: "USER",
  enabled: true,
  displayName: "监控员",
  username: "check" + Date.now(),
};
const u = await call("/users", user);
assert.equal(u.enabled, true);
const grant = {
  actions: ["sql.view", "node.view", "node.logs", "audit.view"],
  scopeMode: "DB",
  values: ["dwd"],
  version: 0,
};
const uri = "users/" + u.id + "/grant";
assert.equal((await api(uri + "/preview", grant)).added.length, 4);
let g = await api(uri, grant, "PUT");
assert.equal(g.version, 1);
await api(uri, grant, "PUT", 409);
const check = await api("queries/summary?slowThresholdMs=5000&" + range);
assert.deepEqual(
  [check.slow, check.slowAvgMs, check.slowMaxMs, check.slowSumMs],
  [2, 6000, 7000, 12000],
);
const all = await api(
  "queries/summary?outcome=ALL&slowThresholdMs=5000&" + range,
);
assert.deepEqual(
  [all.slow, all.slowAvgMs, all.slowMaxMs, all.slowSumMs],
  [3, 7000, 9000, 21000],
);
console.log("slow + grants ok");
const r = await api("rules/thresholds");
const threshold = {
  cpuPct: 88,
  diskPct: 87,
  memPct: 86,
  latencyP95Ms: 4000,
  expectedVersion: r.version,
};
await api("rules/thresholds", { ...threshold, cpuPct: 101 }, "PUT", 400);
assert.equal(
  (await api("rules/thresholds", threshold, "PUT")).version,
  r.version + 1,
);
await api("rules/thresholds", threshold, "PUT", 409);
let alert = (await api("alerts")).items.find((a) => a.state === "OPEN");
if (alert) {
  const trans = "alerts/" + alert.id + "/transition";
  alert = await api(trans, { action: "ACK", version: alert.version });
  assert.equal(alert.state, "ACKED");
  await api(trans, { action: "CLOSE", version: alert.version }, "POST", 400);
  alert = await api(trans, {
    action: "CLOSE",
    version: alert.version,
    reason: "已核实",
  });
  assert.equal(alert.state, "CLOSED");
  assert.equal(
    (await api(trans, { action: "REOPEN", version: alert.version })).state,
    "OPEN",
  );
}
const { secretConfigured, webhookConfigured, outboundEnabled, keywordMasked, ...ding } = await api("dingtalk");
assert.deepEqual(ding.topics,["NODE","RESOURCE"]);
const saved = await api("dingtalk", ding, "PUT");
assert.equal(
  (
    await api("dingtalk/test", {
      channelVersion: saved.version,
      sampleTopic: "NODE",
    })
  ).state,
  "SKIPPED",
);
console.log("thresholds + incident + notifications ok");
const pre = {
  action: "STOP",
  scope: "BATCH",
  nodeIds: ["1", "2"],
  reason: "集群模拟预检",
};
for (let nodes of [
  ["1", "2"],
  ["4", "5"],
])
  assert.equal(
    (await api("preflights", { ...pre, nodeIds: nodes })).verdict,
    "BLOCK",
  );
await api("preflights", { ...pre, command: "bad" }, "POST", 400);
await api("preflights", { ...pre, graceful: false }, "POST", 400);
const logs = await api("nodes/1/logs?source=INFO&limit=200");
assert(
  (
    await api("nodes/1/logs/export", {
      source: "INFO",
      snapshot: logs.snapshot,
    })
  ).includes("INFO"),
);
const { createHash } = await import("node:crypto");
const items = [];
for (let i of [1, 2]) {
  const info = await api("nodes/" + i + "/ssh");
  const {
    host,
    port,
    user,
    authMode,
    timeoutSec,
    template,
    installDir,
    version,
  } = info;
  let draft = {
    host,
    port,
    user,
    authMode,
    timeoutSec,
    template,
    installDir,
    version,
    hostKeySha256:
      "SHA256:" +
      createHash("sha256")
        .update("FE-" + i)
        .digest("base64")
        .slice(0, -1),
    secretId: "1",
  };
  let result = await api("nodes/" + i + "/ssh/test", draft);
  assert.equal(result.verdict, "PASS");
  items.push({ draft, ticket: result.ticket });
}
const bad = structuredClone(items);
bad[1].draft.port = 23;
await api("ssh/batch", { items: bad }, "POST", 409);
assert.equal((await api("ssh/batch", { items })).length, 2);
console.log("ssh tickets + logs ok");
for (const domain of [
  "OVERVIEW",
  "PERFORMANCE",
  "SQL",
  "NODE",
  "STORAGE",
  "AUDIT",
  "INSPECTION",
]) {
  const filters =
    domain === "INSPECTION"
      ? { inspectionId: "1" }
      : Object.fromEntries(new URLSearchParams(range));
  const out = await api("exports", { domain, filters });
  assert(out.length > 20, domain);
}
console.log("exports ok");
console.log("USER", u.id, user.username);
