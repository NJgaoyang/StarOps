import { call, origin, range, labHost } from "./api.mjs";
import assert from "node:assert/strict";
const api = (p, ...a) => call("/clusters/1/" + p, ...a);
const desk = (p, ...a) => api("desk/" + p, ...a);
const me = await call.login("123456");
assert.equal(me.user.mustChange, false);
assert.equal((await desk("runtime")).migration, "9");
const nodes = (await api("nodes")).items;
for (const r of nodes) assert(r.id);
console.log("PASS login, session, schema V9, nodes", nodes.length);
if (origin.endsWith(":18181")) {
  const alerts = await api("alerts");
  for (let r of alerts.items) {
    let a = await desk("scene?incident=" + r.id);
    assert(a.at);
    assert(a.queries && a.tasks);
  }
  const tasks = await api("tasks");
  assert(tasks.total > 0);
  for (let t of tasks.items.slice(0, 4)) {
    let r = await desk("activity?taskId=" + t.id);
    assert.equal(r.items[0].taskId, t.id);
    assert((await desk("traces?taskId=" + t.id)).items);
    assert((await api("tasks/" + t.id + "/report")).preflightId);
    assert((await api("tasks/" + t.id + "/history")).items);
  }
  const l = await desk(
    "logs?nodes=1,2&side=head&context=2&from=" +
      new Date(Date.now() - 86400000).toISOString() +
      "&to=" +
      new Date(Date.now() + 60000).toISOString(),
  );
  assert.equal(l.nodes.length, 2);
  assert.equal(l.items.length, 4);
  console.log(
    "PASS alerts",
    alerts.total,
    "tasks",
    tasks.total,
    "logs",
    l.items.length,
    l.warnings,
  );
  process.exit(0);
}
const discovery = await call("/desk/discovery", {
  seed: `${labHost()}:9030`,
  alias: "lab",
});
assert.equal(discovery.ready, true);
assert(discovery.nodes.length >= 2);
assert(!JSON.stringify(discovery).includes("123456"));
console.log(
  "PASS discovery",
  discovery.items.map((x) => x.name + "=" + x.status).join(" "),
);
for (let r of nodes) {
  let a = await desk("parameters?nodeId=" + r.id);
  assert(
    a.items.length && a.items.every((v) => !/(pass|token|secret)/i.test(v.key)),
  );
  console.log("PASS", r.kind, "parameter keys", a.items.length);
}
assert(
  (await desk("inventory")).items.filter((r) => r.change === "一致").length >=
    2,
);
assert((await desk("hosts")).items.some((x) => x.cores > 0));
assert((await desk("groups")).items.some((x) => x.name === "default_wg"));
assert((await desk("identity")).items.some((x) => x.type === "可见角色"));
const base = "catalog?catalog=default_catalog&db=starops_workspace";
assert((await desk(base)).items.some((x) => x.type === "VIEW"));
assert(
  (await desk(base + "&table=activity")).items.some((x) => x.name === "amount"),
);
console.log(
  "PASS topology comparison, host resources, groups, roles, tables and views",
);
const q = await desk("run", { sql: "SELECT * FROM activity", limit: 2 });
assert(q.partial && q.items.length === 2 && q.identity !== "root" && q.queryId);
await desk("result", { queryId: q.queryId });
assert((await desk("history")).items.some((x) => x.queryId === q.queryId));
assert(
  (
    await desk(
      "business?from=" +
        new Date(Date.now() - 86400000).toISOString() +
        "&to=" +
        new Date().toISOString(),
    )
  ).items.length >= 3,
);
for (let sql of [
  "drop table activity",
  "select 1;select 2",
  "select * from ods.x",
  "select sleep(3)",
])
  await desk("run", { sql, limit: 1 }, "POST", 422);
await desk("run", { sql: "SELECT 1", limit: 501 }, "POST", 400);
console.log(
  "PASS isolated SELECT, row limit, download receipt, history, business logs, SQL scope and denial cases",
);
const collectors = await api("collectors");
for (const c of collectors.filter((v) => v.status === "UNSUPPORTED"))
  assert.equal(c.lostWindows, 0);
const series = await api(
  "metrics?metrics=latency_p95_ms,connections,read_qps&from=" +
    new Date(Date.now() - 90000).toISOString() +
    "&to=" +
    new Date().toISOString(),
);
assert.match(series[0].source, /单 FE|全 FE|分布|审计|FE 最大值|暂无有效样本/);
assert.match(series[1].source, /用户分项|直报总数|无有效连接/);
console.log(
  "PASS latency and connection provenance, optional collectors",
  collectors.filter((v) => v.status === "UNSUPPORTED").length,
);
const log = await desk(
  "logs?nodes=" + nodes.map((n) => n.id).join(",") + "&" + range,
);
assert(log.partial && log.warnings.length);
await desk("download", {
  previewId: crypto.randomUUID(),
  metrics: true,
  nodes: true,
  logs: true,
});
console.log("PASS missing SSH reported, diagnostic export audit");
if (origin.endsWith(":18184")) {
  let a = await desk("silence");
  let config = {
    from: Date.now() - 5000,
    to: Date.now() + 60000,
    revision: a.revision,
  };
  let r = await desk("silence", config, "PUT");
  assert.equal(r.enabled, true);
  await desk("silence", config, "PUT", 409);
  assert.equal(
    (await desk("silence", { from: 0, to: 0, revision: r.revision }, "PUT"))
      .enabled,
    false,
  );
  let rules = await api("rules/thresholds"),
    rule = rules.rules[0];
  await api("rules/" + rule.id, rule.rule, "PUT");
  await api("rules/" + rule.id, rule.rule, "PUT", 409);
  console.log("PASS version protection, silence and cancel, rule update");
}
