import { call, range } from "./api.mjs";
import assert from "node:assert/strict";
assert.equal(process.env.STAROPS_BASE, "http://127.0.0.1:18184");
await call.login(process.env.STAROPS_TEST_PASSWORD ?? "123456");
const api = (p, ...a) => call("/clusters/1/" + p, ...a);
const cl = await api("settings");
assert.equal(cl.cluster.engineVersion, "3.3.22-753696f");
const change = async (opsEnabled) =>
  api(
    "settings",
    {
      opsEnabled,
      expectedVersion: (await api("settings")).cluster.version,
      scrapeSec: cl.scrapeSec,
      retention: cl.retention,
    },
    "PUT",
  );
try {
  await change(true);
  await api("probe", {});
  const mv = (await api("loads?" + range)).items.find(
    (m) => m.label === "failed_test",
  );
  console.log("LOAD", mv.id, mv.label, mv.state, mv.canRetry);
  assert(mv.canRetry);
  const report = await api("preflights", {
    scope: "WORKLOAD",
    action: "RETRY_LOAD",
    resourceId: mv.id,
    reason: "隔离失败批次重放",
  });
  console.log(report.checks);
  assert.equal(report.verdict, "PASS");
  let t = await api("tasks", {
    preflightId: report.preflightId,
    planHash: report.planHash,
    acknowledged: [],
  });
  for (let n = 0; n < 35 && !t.endedAt; n++) {
    await new Promise((r) => setTimeout(r, 1000));
    t = await api("tasks/" + t.id);
    console.log(t.state, t.completedSteps);
    if (["PAUSED", "NEEDS_REVIEW"].includes(t.state)) break;
  }
  assert.equal(t.state, "SUCCEEDED");
  console.log(
    (await api("tasks/" + t.id + "/history")).items.map((e) => e.message),
  );
} finally {
  await change(false);
}
