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
  await low.login(pass(""), user.username);
  await low("/auth/password", { oldPassword: pass(""), newPassword: pass(2) });
  const actions = ["START", "STOP", "RESTART"];
  for (const permitted of actions) {
    await grant("node.view task.view node." + permitted.toLowerCase());
    for (const action of actions) {
      const r = await a(
        "preflights",
        { action, scope: "SINGLE", nodeIds: ["4"], reason: "边界测试" },
        "POST",
        permitted === action ? 0 : 403,
      );
      if (permitted === action) assert.equal(r.verdict, "PASS");
    }
  }
  console.log(
    "PASS T62 three single-node grants x three actions. 3 permitted, 6 denied.",
  );
  await grant("sql.view task.view sql.cancel", "ALL");
  const preflights = () =>
    Number(
      db(
        "select count(*) from audit_record where action_code like '%Preflights%'",
      ),
    );
  const prior = preflights(),
    count = db("select count(*) from op_task");
  for (const get of [api, a]) {
    for (const rid of ["16", "1", "999999"]) {
      const p = await get("preflights", {
        action: "CANCEL_QUERY",
        scope: "WORKLOAD",
        resourceId: rid,
        reason: "取消禁用验证",
      });
      assert.equal(p.verdict, "BLOCK");
      assert.equal(p.steps.length, 0);
      await get(
        "tasks",
        { preflightId: p.preflightId, planHash: p.planHash, acknowledged: [] },
        "POST",
        422,
      );
    }
  }
  assert.equal(preflights() - prior, 6);
  assert.equal(db("select count(*) from op_task"), count);
  console.log(
    "PASS T20 T71 T73 SR15 admin and ordinary with sql.cancel, live/ended/absent: 6 BLOCK, 0 steps, 6 audits, no tasks",
  );
  const start = (await api("tasks/5")).steps;
  assert.deepEqual(
    start
      .slice(0, 3)
      .map((r) => Number(r.nodeId))
      .sort(),
    [1, 2, 3],
  );
  assert(
    start
      .slice(0, 3)
      .every((r) => r.phase === "START" && r.state === "VERIFIED"),
  );
  assert(start.slice(3, 12).every((r) => r.phase === "VERIFY"));
  assert.equal(start.filter((r) => r.phase === "START").length, 9);
  console.log(
    "PASS T32 cold-start record: 3 voter starts, 9 verifications then remaining BEs.",
  );
} finally {
  await call("/users/" + id, null, "DELETE");
}
