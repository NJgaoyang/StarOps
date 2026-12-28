import { call } from "./api.mjs";
import assert from "node:assert/strict";
assert.equal(process.env.STAROPS_BASE, "http://127.0.0.1:18184");
await call.login("123456");
if (!(await call("/clusters")).items.length) {
  const c = await call("/clusters", {
    name: "隔离联调",
    clusterKey: "lab",
    environment: "TEST",
    deployment: "DOCKER",
    timezone: "UTC",
    seedAddresses: ["127.0.0.1:19030"],
    metricMode: "DIRECT",
    policy: { opsEnabled: false, minHealthyReplicas: 2 },
  });
  await call("/clusters/" + c.id + "/bindings", {
    purpose: "MONITOR",
    name: "monitor",
    providerRef: "isolated",
  });
}
console.log(
  (await call("/clusters/1/probe", {})).map((r) => [
    r.key,
    r.state,
    r.reasonCode,
  ]),
);
