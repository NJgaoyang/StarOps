import { call, origin } from "./api.mjs";
import { readFileSync, writeFileSync, renameSync } from "node:fs";
import assert from "node:assert/strict";
assert.equal(origin, "http://127.0.0.1:18184");
const path = "build/v5/secrets/isolated";
const config = readFileSync(path, "utf8");
assert(config.includes("replicaProbeTable=starops_check.orders"));
function apply(value) {
  writeFileSync(path + ".tmp", value, { mode: 0o600 });
  renameSync(path + ".tmp", path);
}
await call.login("123456");
const probe = () => call("/clusters/1/probe", {});
try {
  for (const [user, expected] of [
    ["sr134_node", ["SUPPORTED", "DENIED", "DENIED"]],
    ["sr134_op", ["SUPPORTED", "SUPPORTED", "SUPPORTED"]],
    ["sr134_none", ["DENIED", null, "UNSUPPORTED"]],
  ]) {
    apply(
      config
        .replace(/^user=.*$/m, "user=" + user)
        .replace(/^password=.*$/m, "password="),
    );
    let states;
    for (let i = 0; i < 5; i++) {
      const caps = await probe();
      states = ["topology", "current_queries", "replica_status"].map(
        (k) => caps.find((c) => c.key === k)?.state,
      );
      if (states.every((v, n) => expected[n] === null || v === expected[n]))
        break;
      await new Promise((r) => setTimeout(r, 1150));
    }
    console.log(
      user,
      "topology, PROC, replica_status",
      states.map((v, i) => (expected[i] === null ? "not evaluated" : v)),
    );
    for (let i = 0; i < 3; i++)
      if (expected[i]) assert.equal(states[i], expected[i]);
  }
  console.log(
    "PASS SR02 T60 3.3.22 cluster_admin (NODE), OPERATE, no permission. No privilege changes by application.",
  );
} finally {
  apply(config);
  await probe();
}
