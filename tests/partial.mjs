import { call } from "./api.mjs";
import assert from "node:assert/strict";
assert.equal(process.argv[2], "mock");
await call.login("123456");
const api = (p, ...args) => call("/clusters/1/" + p, ...args);
assert.equal((await api("nav")).cluster.environment, "MOCK");
const w = (await api("maintenance-windows?action=STOP"))[0];
async function run(scope, action) {
  const stop = scope === "CLUSTER" && action === "STOP";
  const plan = await api("preflights", {
    scope,
    action,
    reason: "部分离线测试",
    nodeIds: scope === "SINGLE" ? ["4"] : undefined,
    maintenanceWindowId: stop ? w.id : undefined,
  });
  assert.equal(plan.verdict, "PASS", JSON.stringify(plan.checks));
  const t = await api("tasks", {
    preflightId: plan.preflightId,
    planHash: plan.planHash,
    acknowledged: [],
    confirmClusterKey: stop ? "demo1" : undefined,
  });
  for (let i = 0; i < 85; i++) {
    const r = await api("tasks/" + t.id);
    if (r.state === "SUCCEEDED") return r;
    await new Promise((r) => setTimeout(r, 650));
  }
  throw Error(action + " incomplete");
}
await run("SINGLE", "STOP");
assert.equal((await api("nodes/summary")).online, 8);
const off = await run("CLUSTER", "STOP");
assert(off.steps.some((x) => x.nodeId === "4" && x.state === "NOOP"));
assert.equal((await api("nodes/summary")).online, 0);
const cold = await run("CLUSTER", "START");
assert(!cold.steps.some((x) => x.nodeId === "4" && x.phase === "START"));
assert.equal((await api("nodes/summary")).online, 8);
console.log(
  "T31 T61 SR23 pre-existing offline BE, cluster stop NOOP then cold start excludes BE, 8/9",
);
await run("SINGLE", "START");
assert.equal((await api("nodes/summary")).online, 9);
console.log("T62 explicit start restores 9/9");
for (const scope of ["FE", "BE"]) {
  const roll = await run(scope, "ROLLING_RESTART");
  const expected = scope === "FE" ? 3 : 6;
  assert.equal(roll.steps.length, 6 * expected);
  for (let i = 0; i < expected; i++) {
    const group = roll.steps.slice(6 * i, 6 * i + 6);
    assert.equal(new Set(group.map((x) => x.nodeId)).size, 1);
    assert.deepEqual(
      group.map((x) => x.phase),
      ["DRAIN", "STOP", "START", "VERIFY", "VERIFY", "VERIFY"],
    );
  }
  console.log(
    "T64 SR22",
    scope,
    "rolling restart",
    expected,
    "nodes serial, drain and three health checks per node",
  );
}
