import { client, call, origin } from "./api.mjs";
import { execFileSync } from "node:child_process";
import assert from "node:assert/strict";
assert.equal(origin, "http://127.0.0.1:18184");
await call.login("123456");
const cluster = "/clusters/1/",
  desk = cluster + "desk/";
const reader = client(),
  name = "w" + Date.now(),
  user = await call("/users", {
    username: name,
    displayName: "工作台测试",
    role: "USER",
    enabled: true,
  });
const grant = cluster + "users/" + user.id + "/grant";
const fields = {
  actions: [
    "sql.view",
    "sql.catalog",
    "sql.connect",
    "inspection.view",
    "inspection.run",
  ],
  scopeMode: "DB",
  values: ["starops_workspace"],
  version: 0,
};
try {
  await call(grant, fields, "PUT");
  execFileSync("mysql", [
    "-h127.0.0.1",
    "-P13384",
    "-uroot",
    "starops",
    "-e",
    "update app_user a join app_user b on b.id=1 set a.password_hash=b.password_hash,a.must_change=0 where a.id=" +
      user.id,
  ]);
  await reader.login("123456", name);
  let list = await reader(desk + "catalog?catalog=default_catalog");
  assert.deepEqual(
    list.items.map((v) => v.name),
    ["starops_workspace"],
  );
  for (let k of [
    "catalog?catalog=default_catalog&db=sys",
    "sessions",
    "history",
    "identity",
    "parameters",
    "logs?nodes=1",
    "inventory",
    "groups",
  ])
    await reader(desk + k, null, "GET", 403);
  await reader(
    desk + "download",
    { previewId: crypto.randomUUID(), metrics: true, nodes: true, logs: true },
    "POST",
    403,
  );
  let s = await reader(desk + "check");
  let submitted = await reader(desk + "check", {
    action: "submit",
    key: "memPct",
    threshold: 90,
    revision: s.revision,
  });
  await reader(
    desk + "check",
    { action: "approve", revision: submitted.revision },
    "POST",
    403,
  );
  let approval = await call(desk + "check", {
    action: "approve",
    revision: submitted.revision,
  });
  assert.equal(approval.approved, true);
  let report = await call(cluster + "inspections", {});
  assert(report.items.some((r) => r.key.startsWith("custom.")));
  await call(desk + "check", {
    action: "disable",
    revision: approval.revision,
  });
  await call(
    grant,
    {
      ...fields,
      version: 1,
      scopeMode: "ACCOUNT",
      values: ["nonexistent_user"],
    },
    "PUT",
  );
  await reader("/me", null, "GET", 401);
  await reader.login("123456", name);
  assert.equal((await reader(desk + "sessions")).items.length, 0);
  await reader(desk + "catalog", null, "GET", 403);
  console.log(
    "PASS limited DB catalog, ACCOUNT connection isolation, revocation, forbidden export, two-person approval, manual inspection",
    report.id,
  );
} finally {
  await call("/users/" + user.id, null, "DELETE");
}
