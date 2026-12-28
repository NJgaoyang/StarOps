import { call, client, range, pass } from "./api.mjs";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const [_, id, user] = readFileSync("build/features.log", "utf8")
  .trim()
  .split("\n")
  .at(-1)
  .split(" ");
const low = client(),
  api = (p, ...args) => low("/clusters/1/" + p, ...args);
await call.login(process.env.STAROPS_TEST_PASSWORD ?? "123456");
const me = await low.login(pass(""), user);
assert(me.user.mustChange);
await api("nodes", null, "GET", 403);
await low("/auth/password", { oldPassword: pass(""), newPassword: pass(2) });
await low("/me", null, "GET", 401);
await low.login(pass(2), user);
await api("nodes/1/ssh", null, "GET", 403);
await api(
  "preflights",
  { action: "START", scope: "SINGLE", reason: "越权", nodeIds: ["4"] },
  "POST",
  403,
);
await api("exports", { domain: "NODE", filters: {} }, "POST", 403);
await api("nodes/1/logs?source=INFO");
await low("/clusters/3/nav", null, "GET", 404);
let nodes = await api("nodes");
assert(!("engineId" in nodes.items[0]) && !("sshState" in nodes.items[0]));
let results = await api("queries?" + range);
assert.equal(results.total, 14);
assert(!("profileState" in results.items[0]));
await api("queries/8", null, "GET", 404);
await api("queries/1/plan", null, "GET", 403);
assert((await api("audit?" + range)).items.every((r) => r.actor === user));
await call(
  "/clusters/1/users/" + id + "/grant",
  { version: 1, actions: ["node.view"], scopeMode: "NONE", values: [] },
  "PUT",
);
await low("/me", null, "GET", 401);
await call("/users/" + id, null, "DELETE");
await call("/users/1", null, "DELETE", 409);
console.log("permissions ok");
