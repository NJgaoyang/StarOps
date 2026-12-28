import { call, origin, range } from "./api.mjs";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
assert.equal(origin, "http://127.0.0.1:18184");
await call.login("123456");
const api = (p, ...a) => call("/clusters/1/" + p, ...a);
const where = "from query_exec where query_id like 'v4audit%'";
const sql = (s) =>
  execFileSync(
    "mysql",
    ["-h127.0.0.1", "-P13384", "-uroot", "-N", "starops", "-e", s],
    { encoding: "utf8" },
  ).trim();
const stats = () =>
  sql(
    "select count(*),count(distinct query_id),count(distinct started_at),sum(scope_verified) " +
      where,
  )
    .split("\t")
    .map(Number);
assert.deepEqual(stats(), [1002, 1002, 1, 1002]);
await api("probe", {});
assert.deepEqual(stats(), [1002, 1002, 1, 1002]);
const q = "account=sample_reader&" + range;
const first = await api("queries?" + q + "&limit=200");
assert.equal(first.total, 1002);
let seen = new Set(first.items.map((x) => x.queryId)),
  cursor = first.cursor;
while (cursor) {
  const next = await api(
    "queries?" + q + "&limit=200&cursor=" + encodeURIComponent(cursor),
  );
  for (const row of next.items) seen.add(row.queryId);
  cursor = next.cursor;
}
assert.equal(seen.size, 1002);
const sum = await api(
  "queries/summary?slowThresholdMs=5000&snapshot=" + first.snapshot + "&" + q,
);
assert.deepEqual(
  [sum.slow, sum.history, sum.slowMaxMs, sum.slowSumMs],
  [668, 1002, 5001, 334 * 10001],
);
const to = first.items[0].startedAt;
assert.equal(
  (
    await api(
      "queries?account=sample_reader&from=" +
        new Date(Date.parse(to) - 60000).toISOString() +
        "&to=" +
        to,
    )
  ).total,
  0,
);
const csv = await api("exports", {
  domain: "SQL",
  filters: { snapshot: first.snapshot },
});
assert.equal(csv.trim().split("\n").length, 1003);
console.log(
  "T15 T16 T45 T57 SR11 SR12 StarRocks audit table: 1002 records with same timestamp and verified scope. Six UI pages, 1002 unique IDs, 1002 exported rows, none at right boundary.",
);
console.log(
  "334 each of 4999/5000/5001ms, slow >=5000 count",
  sum.slow,
  "sum",
  sum.slowSumMs,
);
