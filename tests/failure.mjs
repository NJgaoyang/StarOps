import { call, pass } from "./api.mjs";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
assert.equal(process.argv[2], "mock");
const admin = await call.login(process.env.STAROPS_TEST_PASSWORD ?? "123456");
const api = (p, ...a) => call("/clusters/1/" + p, ...a);
assert.equal((await api("nav")).cluster.environment, "MOCK");
const set = (obj) =>
  execFileSync("mysql", [
    "-h",
    process.env.LAB_HOST,
    "-P",
    process.env.LAB_PORT ?? "3306",
    "-u",
    process.env.LAB_USER,
    "starops_fixture",
    "-e",
    "replace into platform_document values(1,'injection','" +
      JSON.stringify(obj) +
      "',now(3))",
  ]);
const wait = (ms) => new Promise((r) => setTimeout(r, ms));
async function until(id, state, limit = 30) {
  for (let i = 0; i < limit; i++) {
    let a = await api("tasks/" + id);
    if (a.state === state) return a;
    await wait(700);
  }
  throw Error(state + " timeout");
}
const reason = "边界回归";
const single = {
  action: "RESTART",
  scope: "SINGLE",
  nodeIds: ["4"],
  reason,
  graceful: true,
  drainTimeoutSec: 30,
};
async function pre(body) {
  let r = await api("preflights", body);
  assert.equal(r.verdict, "PASS", JSON.stringify(r.checks));
  return { preflightId: r.preflightId, planHash: r.planHash, acknowledged: [] };
}
try {
  set({ disconnect: true });
  const [a, b] = await Promise.all([
    pre(single),
    pre({ ...single, nodeIds: ["5"] }),
  ]);
  const settled = await Promise.allSettled([api("tasks", a), api("tasks", b)]);
  assert.equal(settled.filter((a) => a.status === "fulfilled").length, 1);
  const task = settled.find((a) => a.status === "fulfilled").value;
  let state = await until(task.id, "NEEDS_REVIEW");
  assert.equal(state.steps[1].state, "UNKNOWN");
  assert.equal((await api("preflights", single)).verdict, "BLOCK");
  console.log("concurrent guard and lost ack blocked");
  set({});
  state = await api("tasks/" + task.id + "/control", {
    action: "RECONCILE",
    reason,
    version: state.version,
  });
  assert.equal(state.state, "PAUSED");
  let retry = await pre({
    ...single,
    nodeIds: [state.steps[1].nodeId],
    resumeTaskId: task.id,
  });
  await api("tasks/" + task.id + "/control", {
    ...retry,
    action: "RETRY",
    reason,
    version: state.version,
  });
  state = await until(task.id, "SUCCEEDED");
  assert.equal(state.steps.filter((s) => s.action === "STOP").length, 1);
  console.log("reconcile and resume without replay ok");
  const start = await pre(single);
  const paused = await api("tasks", start);
  await api("tasks/" + paused.id + "/control", {
    action: "PAUSE",
    reason,
    version: paused.version,
  });
  state = await until(paused.id, "PAUSED");
  await api("tasks/" + paused.id + "/control", {
    action: "CANCEL_REMAINING",
    reason,
    version: state.version,
  });
  await until(paused.id, state.completedSteps ? "PARTIAL" : "CANCELLED");
  console.log("pause/cancel ok");
  const window = (await api("maintenance-windows?action=STOP"))[0];
  const stop = await pre({
    scope: "CLUSTER",
    action: "STOP",
    reason,
    maintenanceWindowId: window.id,
  });
  await api("tasks", stop, "POST", 422);
  const off = await api("tasks", { ...stop, confirmClusterKey: "demo1" });
  await until(off.id, "SUCCEEDED", 60);
  assert.equal((await api("nodes/summary")).online, 0);
  assert.equal((await api("nav")).cluster.status, "OFFLINE");
  const cold = await api(
    "tasks",
    await pre({ scope: "CLUSTER", action: "START", reason }),
  );
  await until(cold.id, "SUCCEEDED", 80);
  assert.equal((await api("nodes/summary")).online, 9);
  assert.equal(
    (await api("tasks/" + cold.id + "/history?after=8")).items[0].eventNo,
    9,
  );
  console.log("stop and cold start 9/9 + event cursor ok");
} finally {
  set({});
}
