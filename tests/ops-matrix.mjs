import { call, origin } from "./api.mjs";
import { execFileSync } from "node:child_process";
import assert from "node:assert/strict";
assert.equal(origin, "http://127.0.0.1:18181");
const db = (s) =>
  execFileSync(
    "mysql",
    ["-h127.0.0.1", "-P13384", "-uroot", "-N", "starops_fixture", "-e", s],
    { encoding: "utf8" },
  ).trim();
const api = (c, p, ...args) => call("/clusters/" + c + "/" + p, ...args),
  sleep = (ms) => new Promise((r) => setTimeout(r, ms));
await call.login("123456");
for (const c of [1, 2])
  assert.equal((await api(c, "nav")).cluster.environment, "MOCK");
const base = {
  action: "RESTART",
  scope: "SINGLE",
  nodeIds: ["4"],
  reason: "串行执行复核",
  graceful: true,
  drainTimeoutSec: 30,
};
const proposal = async (c, b) => api(c, "preflights", b);
async function pre(c, b) {
  const p = await proposal(c, b);
  assert.equal(p.verdict, "PASS", JSON.stringify(p.checks));
  return { preflightId: p.preflightId, planHash: p.planHash, acknowledged: [] };
}
async function wait(c, t, ok) {
  for (let i = 0; i < 250; i++) {
    const r = await api(c, "tasks/" + t.id);
    if (ok(r)) return r;
    await sleep(90);
  }
  throw Error("timeout");
}
const all = {
  action: "ROLLING_RESTART",
  scope: "CLUSTER",
  reason: "滚动测试",
  graceful: true,
  drainTimeoutSec: 60,
};
const bad = {
  ...base,
  action: "STOP",
  scope: "BATCH",
  nodeIds: Array.from({ length: 9 }, (_, i) => String(i + 1)),
};
assert.equal((await proposal(1, bad)).verdict, "BLOCK");
const old = await pre(1, base);
db("update sr_node set last_start=last_start+interval 1 second where id=4");
await api(1, "tasks", old, "POST", 409);
assert.equal(
  (await proposal(1, { ...base, action: "START" })).steps[0].phase,
  "NOOP",
);
const block = await proposal(1, {
  scope: "WORKLOAD",
  action: "CANCEL_QUERY",
  resourceId: "16",
  reason: "禁止取消",
});
assert.equal(block.verdict, "BLOCK");
assert(block.checks.some((x) => x.key === "CANCEL_UNSUPPORTED"));
const cfg = await api(1, "settings");
for (let i = 0; i < 5; i++) await api(1, "nav");
assert.deepEqual((await api(1, "settings")).scrapeSec, cfg.scrapeSec);
assert((await api(1, "collectors")) !== null);
console.log(
  "PASS T60 T62 T63 T73 approval, collection config vs nav, generation change, NOOP, forged batch and cancel block",
);
for (const n of [30, 60, 120]) {
  const p = await proposal(1, { ...all, drainTimeoutSec: n });
  assert.equal(p.verdict, "PASS");
  assert.equal(p.steps.length, 54);
  for (let i = 0; i < 9; i++)
    assert.deepEqual(
      p.steps.slice(i * 6, i * 6 + 6).map((s) => s.phase),
      ["DRAIN", "STOP", "START", "VERIFY", "VERIFY", "VERIFY"],
    );
}
const [left, right] = await Promise.all([
  pre(1, all),
  pre(2, { ...base, nodeIds: ["11"] }),
]);
const [t, u] = await Promise.all([
  api(1, "tasks", left),
  api(2, "tasks", right),
]);
assert.equal(
  db("select count(*) from cluster_guard where task_id is not null"),
  "2",
);
console.log(
  "PASS T02 T64 separate clusters hold two independent locks at once; all 9 ordered, 30/60/120",
);
const path = "tasks/" + t.id;
const stream = await call.stream("/clusters/1/" + path + "/events", 0);
assert.equal(stream.status, 200);
await stream.body.cancel();
let running = await wait(1, t, (x) => x.completedSteps === 2);
await api(1, path + "/control", {
  version: running.version,
  action: "PAUSE",
  reason: "暂停",
});
let paused = await wait(1, t, (x) => x.state === "PAUSED");
assert.equal(paused.completedSteps, 6);
assert((await api(1, "tasks?group=OPEN")).items.some((x) => x.id === t.id));
const newer = await pre(1, { ...all, resumeTaskId: t.id });
await api(1, path + "/control", {
  ...newer,
  version: paused.version,
  action: "RESUME",
  reason: "继续",
});
running = await wait(1, t, (x) => x.completedSteps === 8);
await api(1, path + "/control", {
  action: "CANCEL_REMAINING",
  reason: "取消",
  version: running.version,
});
const done = await wait(1, t, (x) => x.state === "PARTIAL");
assert.equal(done.completedSteps, 12);
assert.equal(
  done.steps.filter((x) => x.phase === "STOP" && x.state === "VERIFIED").length,
  2,
);
assert.equal((await api(1, "nodes/summary")).online, 9);
await wait(2, u, (x) => x.state === "SUCCEEDED");
for (const key of ["FAILED", "ENDED"])
  assert((await api(1, "tasks?group=" + key)).items.some((r) => r.id === t.id));
assert(!(await api(1, "tasks?group=OPEN")).items.some((r) => r.id === t.id));
assert.equal((await api(1, path + "/report")).planHash, left.planHash);
assert(
  done.startedAt &&
    done.endedAt &&
    done.durationMs > 0 &&
    done.deliveries.length === 0,
);
const events = await api(1, path + "/history?after=8");
assert.equal(events.items[0].eventNo, 9);
const csv = await api(1, path + "/logs?through=8");
assert.equal(csv.trim().split("\n").length, 9);
console.log(
  "PASS T33 T35 T65 T66 T67 browser stream closed, rolling paused at 6, resume then cancelled at 12, two unique stops; groups, report, timestamps, notifications, log cutoff",
);
