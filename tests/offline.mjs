import { call, pass, range } from "./api.mjs";
import assert from "node:assert/strict";
assert.equal(process.env.STAROPS_BASE, "http://127.0.0.1:18184");
await call.login(process.env.STAROPS_TEST_PASSWORD ?? "123456");
console.log("Admin login ok");
const api = (p, ...a) => call("/clusters/1/" + p, ...a);
let state;
for (let i = 0; i < 8; i++) {
  await api("probe", {});
  state = (await api("nav")).cluster.status;
  if (state === "OFFLINE") break;
  await new Promise((r) => setTimeout(r, 1200));
}
console.log("Cluster", state);
assert.equal(state, "OFFLINE");
const rows = (await api("queries?limit=200&" + range)).items;
console.log("Retained queries", rows.length);
assert(rows.length > 0);
