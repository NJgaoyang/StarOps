import { call } from "./api.mjs";
import assert from "node:assert/strict";
assert.equal(process.argv[2], "mock");
await call.login("123456");
const api = (path, ...a) => call("/clusters/1/" + path, ...a);
assert.equal((await api("nav")).cluster.environment, "MOCK");
const reason = "恢复时排空复核",
  b = {
    action: "RESTART",
    scope: "SINGLE",
    nodeIds: ["4"],
    graceful: true,
    drainTimeoutSec: 30,
    reason,
  };
async function pre(x) {
  const r = await api("preflights", x);
  assert.equal(r.verdict, "PASS", JSON.stringify(r.checks));
  assert.equal(r.steps[0].phase, "DRAIN");
  return { preflightId: r.preflightId, planHash: r.planHash, acknowledged: [] };
}
const t = await api("tasks", await pre(b));
const path = "tasks/" + t.id;
async function until(fn) {
  for (let i = 0; i < 240; i++) {
    const task = await api(path);
    if (fn(task)) return task;
    await new Promise((r) => setTimeout(r, 55));
  }
  throw Error("task timeout");
}
const d = await until((a) => a.completedSteps === 1);
await api(path + "/control", { action: "PAUSE", version: d.version, reason });
const p = await until((a) => a.state === "PAUSED");
assert.equal(p.completedSteps, 1);
await api(path + "/control", {
  ...(await pre({ ...b, resumeTaskId: t.id })),
  action: "RESUME",
  reason,
  version: p.version,
});
const done = await until((a) => a.state === "SUCCEEDED");
assert.equal(done.completedSteps, 6);
assert.equal(done.steps.filter((s) => s.phase === "DRAIN").length, 2);
assert.equal(done.steps.filter((s) => s.phase === "STOP").length, 1);
console.log(
  "T33 T64 T66 Pause immediately after drain, renewed preflight, two drain checks, one STOP, 6/6 verified",
);
