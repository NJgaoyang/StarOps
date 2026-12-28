import { call, client } from "./api.mjs";
import { execFileSync } from "node:child_process";
import assert from "node:assert/strict";
assert.equal(process.argv[2], "mock");
const pwd = process.env.STAROPS_TEST_PASSWORD ?? "123456";
await call.login(pwd);
const api = (path, ...args) => call("/clusters/1/" + path, ...args);
assert.equal((await api("nav")).cluster.environment, "MOCK");
const sql = (s) =>
  execFileSync(
    "mysql",
    [
      "-h",
      process.env.LAB_HOST,
      "-P",
      process.env.LAB_PORT,
      "-u",
      process.env.LAB_USER,
      "-N",
      "starops_fixture",
      "-e",
      s,
    ],
    { encoding: "utf8" },
  ).trim();
const fault = (f) =>
  sql(
    "replace into platform_document values(1,'injection','" +
      JSON.stringify(f) +
      "',now(3))",
  );
const reason = "受控异常回归",
  body = {
    action: "RESTART",
    scope: "SINGLE",
    nodeIds: ["4"],
    reason,
    graceful: true,
    drainTimeoutSec: 30,
  };
async function pre(b = body, c = 1) {
  const p = await call("/clusters/" + c + "/preflights", b);
  assert.equal(p.verdict, "PASS", JSON.stringify(p.checks));
  return { preflightId: p.preflightId, planHash: p.planHash, acknowledged: [] };
}
async function wait(id, state) {
  for (let i = 0; i < 95; i++) {
    let t = await api("tasks/" + id);
    if (t.state === state) return t;
    await new Promise((r) => setTimeout(r, 450));
  }
  throw Error("timeout " + state);
}
async function cancel(t) {
  await api("tasks/" + t.id + "/control", {
    action: "CANCEL_REMAINING",
    reason,
    version: t.version,
  });
  await wait(t.id, "CANCELLED");
}
const cold = sql(
  "select max(id) from op_task where cluster_id=1 and last_event_no>15 and state_code='SUCCEEDED'",
);
const s = await call.stream("/clusters/1/tasks/" + cold + "/events?after=3", 8);
assert.equal(s.status, 200);
const text = await s.text();
assert.match(text, /^id:9\n/);
assert(!text.includes("id:8\n"));
console.log("T35 Last-Event-ID=8 resumes at 9");
const [a, b] = await Promise.all([
  pre(),
  pre({ ...body, action: "START", nodeIds: ["11"] }, 2),
]);
sql("update op_preflight set expires_at=now(3) where id=" + a.preflightId);
await api("tasks", a, "POST", 422);
const task2 = await call("/clusters/2/tasks", b);
console.log("T02 T30 concurrent distinct clusters and expired plan");
const w = (await api("maintenance-windows?action=STOP"))[0];
const expiry = sql(
  "select expires_at from maintenance_window where id=" + w.id,
);
const restore = () =>
  sql(
    "update maintenance_window set expires_at='" +
      expiry +
      "' where id=" +
      w.id,
  );
try {
  fault({ busy: true });
  const t = await api("tasks", {
    ...(await pre({
      action: "STOP",
      scope: "CLUSTER",
      reason,
      maintenanceWindowId: w.id,
    })),
    confirmClusterKey: "demo1",
  });
  sql("update maintenance_window set expires_at=now(3) where id=" + w.id);
  let paused = await wait(t.id, "PAUSED");
  assert.equal(paused.completedSteps, 0);
  restore();
  await cancel(paused);
  console.log(
    "T71 window expires after submit, no signal, lock released on cancel",
  );
  for (const key of ["trafficUnknown", "mountMissing", "busy"]) {
    fault({ [key]: true });
    let t = await api("tasks", await pre());
    if (key === "busy") {
      const monitor = client();
      await monitor.login(pwd);
      const stream = await monitor.stream(
        "/clusters/1/tasks/" + t.id + "/events",
        0,
      );
      assert.equal(stream.status, 200);
      await monitor("/auth/logout", {});
      assert.match(await stream.text(), /event:revoked/);
      console.log("T35 in-flight stream revoked after session logout");
    }
    const p = await wait(t.id, "PAUSED");
    assert.equal(p.completedSteps, 0);
    await cancel(p);
    console.log("T28 T31", key, "paused before STOP");
  }
  for (const key of ["journalLag", "replicaLoss", "noLeader"]) {
    fault({ [key]: true });
    const t = await api("tasks", await pre());
    const p = await wait(t.id, "PAUSED");
    assert.equal(p.completedSteps, 3);
    fault({});
    await api("tasks/" + p.id + "/control", {
      ...(await pre({ ...body, resumeTaskId: t.id })),
      action: "RETRY",
      reason,
      version: p.version,
    });
    let done = await wait(t.id, "SUCCEEDED");
    assert.equal(done.steps.filter((a) => a.action === "STOP").length, 1);
    assert(done.steps.some((a) => a.attempt === 2));
    console.log("T33 T66", key, "halted at VERIFY, retry attempt=2 only");
  }
} finally {
  restore();
  fault({});
}
