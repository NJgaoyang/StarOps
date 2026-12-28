import { call, client, range, origin, pass } from "./api.mjs";
import { execFileSync } from "node:child_process";
import assert from "node:assert/strict";
assert.equal(origin, "http://127.0.0.1:18181");
const db = (s) =>
  execFileSync(
    "mysql",
    ["-h127.0.0.1", "-P13384", "-uroot", "-N", "starops_fixture", "-e", s],
    { encoding: "utf8" },
  ).trim();
const api = (p, ...args) => call("/clusters/1/" + p, ...args),
  sleep = (ms) => new Promise((r) => setTimeout(r, ms));
await call.login("123456");
assert.equal((await api("nav")).cluster.environment, "MOCK");
const proposal = (action, extra = {}) =>
  api("preflights", { action, scope: "CLUSTER", reason: "边界校验", ...extra });
try {
  db("update sr_node set approval_state='PENDING' where id=4");
  for (const p of [
    await proposal("START"),
    await proposal("RESTART", { scope: "SINGLE", nodeIds: ["4"] }),
  ]) {
    assert.equal(p.verdict, "BLOCK");
    assert(p.checks.some((c) => c.key === "TARGET" && c.verdict === "BLOCK"));
  }
} finally {
  db("update sr_node set approval_state='APPROVED' where id=4");
}
console.log(
  "PASS T07 T32 T60 pending node blocks cluster start and single restart",
);
for (const action of ["STOP", "RESTART"]) {
  const w = (await api("maintenance-windows?action=" + action))[0];
  assert.equal((await proposal(action)).verdict, "BLOCK");
  const p = await proposal(action, { maintenanceWindowId: w.id });
  assert.equal(p.verdict, "PASS");
  await api(
    "tasks",
    {
      preflightId: p.preflightId,
      planHash: p.planHash,
      acknowledged: [],
      confirmClusterKey: "wrong",
    },
    "POST",
    422,
  );
}
console.log(
  "PASS T31 T61 STOP and RESTART require window and correct cluster key",
);
const logCount = () =>
  Number(
    db("select count(*) from audit_record where action_code like '%TidLogs'"),
  );
const a = logCount();
const data = await api("tasks/5/logs?through=8");
assert.equal(data.trim().split("\n").length, 9);
assert.equal(logCount(), a + 1);
console.log("PASS T67 cutoff 8 and log export auditor record");
