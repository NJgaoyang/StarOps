import { call } from "./api.mjs";
import assert from "node:assert/strict";
await call.login("123456");
const api = (k, ...args) => call("/clusters/1/" + k, ...args);
const pause = (t) => new Promise((r) => setTimeout(r, t));
const sort = async (order) =>
  api("queries/live?sort=DURATION_" + order + "&limit=1");
let first;
for (let t = 0; t < 14; t++) {
  first = await sort("DESC");
  if (first.total >= 2 && first.items[0].connectionId) break;
  await pause(850);
}
assert(first.total >= 2);
let second = await api(
  "queries/live?sort=DURATION_DESC&limit=1&cursor=" +
    encodeURIComponent(first.cursor),
);
const a = first.items[0],
  b = second.items[0];
assert(a.elapsedMs > b.elapsedMs);
assert(a.connectionId && a.resourceGroup && a.memoryBytes != null);
const asc = await sort("ASC");
assert.equal(asc.items[0].id, b.id);
let sessions = await api("desk/sessions");
assert(sessions.items.some((r) => r.connectionId === a.connectionId));
const csv = await api("exports", {
  domain: "SQL",
  filters: { view: "LIVE", snapshot: first.snapshot },
});
const [cols, ...rows] = csv
  .replace(/^\uFEFF/, "")
  .trim()
  .split("\r\n");
const elapsed = cols.split(",").indexOf("elapsedMs");
assert(elapsed >= 0);
const times = rows.map((v) =>
  Number(v.split(",")[elapsed].replaceAll('"', "")),
);
assert.equal(times[0], a.elapsedMs);
assert.equal(times[1], b.elapsedMs);
console.log(
  "PASS live ASC/DESC across pages, connections, FE, memory, group, CSV frozen ms",
  times,
);
await pause(28000);
assert(!(await api("queries/live")).items.some((q) => q.id === a.id));
assert.equal(
  csv,
  await api("exports", {
    domain: "SQL",
    filters: { view: "LIVE", snapshot: first.snapshot },
  }),
);
console.log("PASS inactive after source expiry, previous CSV identical");
