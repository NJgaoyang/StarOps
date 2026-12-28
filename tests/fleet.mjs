import { call, client, origin } from "./api.mjs";
import assert from "node:assert/strict";
assert.equal(origin, "http://127.0.0.1:18184");
await call.login("123456");
const body = { site: "trial", action: "CREATE_ROLE", role: "demo_race" };
const plan = (data, code = 0) => call("/fleet/plan", data, "POST", code);
await client()("/fleet", undefined, "GET", 401);
await plan({ ...body, site: "unknown" }, 403);
await plan({ ...body, role: "root" }, 422);
await plan(
  { site: "trial", action: "REMOVE_BE", address: "172.29.87.22" },
  422,
);
await plan({ site: "trial", action: "ADD_BE", address: "172.29.86.22" }, 422);
await plan({ site: "trial", action: "UPGRADE", version: "3.3.5" }, 422);
await plan(
  { site: "trial", action: "GRANT", user: "demo_reader", privilege: "INSERT" },
  400,
);
await plan({ ...body, version: "3.3.5" }, 400);
await plan({ ...body, command: "ignored" }, 400);
const j = await plan(body);
const confirm = ({ id, confirmation }) => ({ id, confirmation });
await call(
  "/fleet/execute",
  { ...confirm(j), confirmation: "错误" },
  "POST",
  422,
);
const execute = () => call("/fleet/execute", confirm(j));
const res = await Promise.allSettled([execute(), execute()]);
assert.equal(
  res.filter((r) => r.status === "fulfilled" && r.value.id === j.id).length,
  1,
);
assert.equal(
  res.filter((r) => r.status === "rejected" && r.reason.message.includes("409"))
    .length,
  1,
);
await call("/fleet/reconcile", confirm(j), "POST", 409);
let job;
for (let i = 0; i < 100; i++) {
  job = (await call("/fleet")).jobs.find((k) => k.id === j.id);
  if (!["RUNNING", "QUEUED"].includes(job.state)) break;
  await new Promise((r) => setTimeout(r, 1500));
}
assert.equal(job.state, "SUCCESS");
assert(!JSON.stringify(job).includes("password"));
await plan(body, 409);
console.log(
  "PASS denied scope, protected role, last BE, cross-site IP, downgrade, privilege, extra fields, confirmation, double submit and no duplicate DDL",
);
