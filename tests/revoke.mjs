import { call, client, pass } from "./api.mjs";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
assert.equal(process.argv[2], "mock");
await call.login("123456");
const api = (p, ...a) => call("/clusters/1/" + p, ...a);
assert.equal((await api("nav")).cluster.environment, "MOCK");
const user = {
  username: "observer" + Date.now(),
  displayName: "任务订阅",
  role: "USER",
  enabled: true,
};
const u = await call("/users", user);
const uid = u.id;
const low = client();
try {
  await api(
    "users/" + uid + "/grant",
    { actions: ["task.view"], scopeMode: "NONE", values: [], version: 0 },
    "PUT",
  );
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
  const me = await low.login(pass(2), user.username);
  const p = await api("preflights", {
    scope: "SINGLE",
    nodeIds: ["4"],
    action: "RESTART",
    reason: "账号禁用期间任务继续",
  });
  const task = await api("tasks", {
    preflightId: p.preflightId,
    planHash: p.planHash,
    acknowledged: [],
  });
  const route = "/clusters/1/tasks/" + task.id;
  const stream = await low.stream(route + "/events", 0);
  assert.equal(stream.status, 200);
  await call(
    "/users/" + uid,
    { ...user, version: me.user.version, enabled: false },
    "PUT",
  );
  const events = await stream.text();
  assert.match(events, /event:revoked/);
  await low(route, null, "GET", 401);
  for (let i = 0; i < 15; i++) {
    if ((await call(route)).state === "SUCCEEDED") break;
    await new Promise((r) => setTimeout(r, 600));
  }
  assert.equal((await call(route)).state, "SUCCEEDED");
  console.log(
    "T03 T35 disabled observer: stream revoked, read denied, task continued to SUCCEEDED",
  );
} finally {
  await call("/users/" + uid, null, "DELETE");
}
