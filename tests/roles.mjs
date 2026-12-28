import { call, client, pass, origin, range } from "./api.mjs";
import { execFileSync } from "node:child_process";
import assert from "node:assert/strict";
assert.equal(origin, "http://127.0.0.1:18181");
await call.login("123456");
const api = (p, ...a) => call("/clusters/1/" + p, ...a);
assert.equal((await api("nav")).cluster.environment, "MOCK");
const db = (s) =>
  execFileSync(
    "mysql",
    ["-h127.0.0.1", "-P13384", "-uroot", "-N", "starops_fixture", "-e", s],
    { encoding: "utf8" },
  ).trim();
const user = {
  username: "role" + Date.now(),
  displayName: "授权测试",
  role: "USER",
  enabled: true,
};
const u = await call("/users", user),
  id = u.id,
  low = client(),
  a = (p, ...args) => low("/clusters/1/" + p, ...args);
const path = "users/" + id + "/grant";
let version = 0;
async function grant(actions, scopeMode = "NONE", values = []) {
  const body = { actions: actions.split(" "), scopeMode, values, version };
  const preview = await api(path + "/preview", body);
  assert.equal((await api(path)).version, version);
  const saved = await api(path, body, "PUT");
  assert.equal(saved.version, ++version);
  if (version > 1) {
    await low("/me", null, "GET", 401);
    await low.login(pass(2), user.username);
  }
}
try {
  await grant("node.view node.logs");
  execFileSync(
    "java",
    ["-jar", "build/v5/mock.jar", "password", user.username],
    {
      input: pass("") + "\n",
      env: {
        ...process.env,
        STAROPS_MODE: "MOCK",
        STAROPS_MYSQL_URL:
          "jdbc:mysql://127.0.0.1:13384/starops_fixture?connectionTimeZone=Asia/Shanghai&allowPublicKeyRetrieval=true&sslMode=DISABLED",
      },
    },
  );
  const invalid = async (name) => {
    let c = client();
    await c("/auth/csrf");
    return (
      await c("/auth/login", { username: name, password: "wrong" }, "POST", 401)
    ).message;
  };
  assert.equal(
    await invalid(user.username),
    await invalid("absent" + Date.now()),
  );
  assert((await low.login(pass(""), user.username)).user.mustChange);
  await a("nodes", null, "GET", 403);
  await low("/auth/password", { oldPassword: pass(""), newPassword: pass(2) });
  await low("/me", null, "GET", 401);
  await low.login(pass(2), user.username);
  await a("nodes/1/logs?source=INFO");
  await low("/users", null, "GET", 403);
  await a("nodes/1/ssh", null, "GET", 403);
  await a("exports", { domain: "NODE", filters: {} }, "POST", 403);
  const body = {
    scope: "SINGLE",
    action: "RESTART",
    nodeIds: ["4"],
    reason: "scope",
  };
  await a("preflights", body, "POST", 403);
  assert(
    Number(
      db(
        "select count(*) from audit_record where actor_id=" +
          id +
          " and outcome like 'REJECT%'",
      ),
    ) >= 3,
  );
  console.log(
    "PASS T04 T37 T58 indistinguishable login errors, first-change, scoped logs, SSH/tasks/exports/users denied and audited",
  );
  await grant("overview.view");
  const over = await a("overview?" + range);
  assert(!over.topNodes && !over.activeAlerts && !over.trend && !over.capacity);
  assert.equal(over.kpis.length, 4);
  await grant(
    "sql.view sql.analyze sql.export storage.view audit.view audit.export load.view mv.view",
    "DB",
    ["dwd"],
  );
  const q = await a("queries?" + range);
  assert.equal(q.total, 14);
  assert(!q.items.some((r) => r.id === "8"));
  assert.equal((await a("templates?" + range)).items[0].executions, 14);
  assert.equal(
    (await a("queries/summary?slowThresholdMs=5000&" + range)).history,
    14,
  );
  const csv = await a("exports", {
    domain: "SQL",
    filters: { snapshot: q.snapshot },
  });
  assert.equal(csv.trim().split("\n").length, 15);
  const hidden = (await api("queries/8")).queryId;
  assert(!csv.includes(hidden));
  await a("queries/8", null, "GET", 404);
  await a("queries/1/reveal", {}, "POST", 403);
  await a("queries/1/plan", null, "GET", 403);
  await a("alerts", null, "GET", 403);
  const diagnosis = await a("queries/1/analysis", {});
  assert(
    diagnosis.findings.length && !diagnosis.findings.some((f) => f.operatorKey),
  );
  assert(!JSON.stringify(diagnosis).includes("OLAP_SCAN"));
  await a("storage/1/partitions", null, "GET", 403);
  const load = (await a("loads?" + range)).items[0],
    mv = (await a("mvs")).items[0];
  assert(!load.errorMasked && !load.advice && !mv.definitionMasked);
  const current =
    "from=" +
    new Date(Date.now() - 3600000).toISOString() +
    "&to=" +
    new Date(Date.now() + 500).toISOString();
  const audit = await a("audit?" + current);
  assert(
    audit.items.length > 0 &&
      audit.items.every((r) => r.actor === user.username),
  );
  const own = await a("exports", {
    domain: "AUDIT",
    filters: { snapshot: audit.snapshot },
  });
  assert(!own.includes('"admin"'));
  console.log(
    "PASS T06 T14 T24 T40 T48 T49 T52 T57 hidden cross DB, same counts for SQL, summary, template and CSV; no raw/plan/operator/load error/MV definition, only own audit",
  );
  await grant(
    "sql.view sql.plan sql.analyze node.view node.restart task.view",
    "DB",
    ["dwd"],
  );
  await a("queries/8/plan", null, "GET", 404);
  await a("compare?left=1&right=8", null, "GET", 404);
  const samples = await a("templates/1/samples");
  assert.deepEqual(samples.items.map((t) => t.executionId).sort(), ["1", "2"]);
  const pre = await a("preflights", body);
  assert.equal(pre.verdict, "PASS");
  const copy = {
    actions: ["sql.view"],
    scopeMode: "NONE",
    values: [],
    sourceClusterId: "1",
    sourceVersion: version,
    version: 0,
  };
  const dest = "/clusters/2/" + path;
  const preview = await call(dest + "/preview", copy);
  assert.equal(preview.after.scopeMode, "NONE");
  assert.equal((await call(dest)).version, 0);
  await grant("node.view");
  await call(dest, copy, "PUT", 409);
  await a(
    "tasks",
    { planHash: pre.planHash, preflightId: pre.preflightId, acknowledged: [] },
    "POST",
    422,
  );
  const update = async (enabled) => {
    const users = await call("/users");
    const v = users.items.find((r) => r.id === id);
    return call(
      "/users/" + id,
      { ...user, displayName: "已编辑", version: v.version, enabled },
      "PUT",
    );
  };
  assert(!(await update(false)).enabled);
  await low("/me", null, "GET", 401);
  assert((await update(true)).enabled);
  await low.login(pass(2), user.username);
  console.log(
    "PASS T19 T30 T51 T58 T59 filtered plan samples, denied comparison, grant preview read-only, source revision conflict, stale plan rejected after revocation, disable and reenable",
  );
} finally {
  await call("/users/" + id, null, "DELETE");
}
await low("/me", null, "GET", 401);
