import { call, pass, range } from "./api.mjs";
import assert from "node:assert/strict";
let session = await call.login(process.env.STAROPS_TEST_PASSWORD ?? "123456");
const api = (path, ...p) => call("/clusters/1/" + path, ...p);
for (let u of [
  "nodes/summary",
  "nodes/1",
  "queries/summary?slowThresholdMs=5000&" + range,
  "templates?" + range,
  "queries/1",
  "queries/1/plan",
  "compare?left=1&right=2",
  "loads?" + range,
  "mvs",
  "audit?" + range,
  "alerts",
  "tasks",
  "maintenance-windows?action=STOP",
  "dingtalk",
  "inspections",
]) {
  const r = await api(u);
  console.log(
    u.split("?")[0],
    r.total ?? r.id ?? JSON.stringify(r).slice(0, 140),
  );
}
console.log("analysis", (await api("queries/1/analysis", {})).findings);
console.log("inspection", (await api("inspections", {})).passed);
const cancel = await api("preflights", {
  action: "CANCEL_QUERY",
  scope: "WORKLOAD",
  resourceId: "1",
  reason: "取消测试",
});
assert.equal(cancel.verdict, "BLOCK");
const pre = await api("preflights", {
  action: "RESTART",
  scope: "SINGLE",
  nodeIds: ["4"],
  reason: "演练",
  graceful: true,
  drainTimeoutSec: 60,
});
console.log(pre.verdict, pre.checks);
if (pre.verdict != "PASS") process.exit(1);
const body = {
  preflightId: pre.preflightId,
  planHash: pre.planHash,
  acknowledged: [],
};
const key = crypto.randomUUID();
const task = await api("tasks", body, "POST", 202, key);
assert.equal((await api("tasks", body, "POST", 202, key)).id, task.id);
await api("tasks", { ...body, planHash: "other" }, "POST", 409, key);
console.log("task id", task.id);
for (let n = 0; n < 15; n++) {
  await new Promise((r) => setTimeout(r, 1000));
  let a = await api("tasks/" + task.id);
  console.log(a.state, a.completedSteps);
  if (a.state == "SUCCEEDED") break;
}
assert.equal((await api("tasks/" + task.id)).state, "SUCCEEDED");
console.log(
  "events",
  (await api("tasks/" + task.id + "/history?after=2")).items.length,
);
