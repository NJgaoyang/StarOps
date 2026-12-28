import { call, client, origin, range } from "./api.mjs";
import assert from "node:assert/strict";
import {
  readFileSync,
  renameSync,
  writeFileSync,
  appendFileSync,
} from "node:fs";
import { execFileSync } from "node:child_process";
assert.equal(origin, "http://127.0.0.1:18184");
const db = (sql) =>
  execFileSync(
    "mysql",
    ["-h127.0.0.1", "-P13384", "-uroot", "-N", "starops", "-e", sql],
    { encoding: "utf8" },
  ).trim();
const api = (p, ...a) => call("/clusters/1/" + p, ...a);
await call.login("123456");
const start = Number(readFileSync("build/v4/start", "utf8"));
const series = async (step) =>
  (
    await api(
      "metrics?from=" +
        new Date(start).toISOString() +
        "&to=" +
        new Date(start + 30000).toISOString() +
        "&stepSec=" +
        step +
        "&metrics=latency_p95_ms",
    )
  )[0];
assert.deepEqual(
  (await series(15)).points.map((p) => p.value),
  [10, 700],
);
assert.deepEqual(
  (await series(30)).points.map((p) => p.value),
  [700],
);
console.log(
  "T12 SR05 Ranked merged 2 x 20 distributions, P95 10/700 => 700, no averaging",
);
const row = (await api("queries?" + range)).items.find((q) => q.profileState);
assert(row);
const raw = await api("queries/" + row.id + "/reveal", {});
assert(raw.text.includes("sleep(14)") && !row.maskedSql.includes("14"));
assert.equal(
  db("select count(*) from sql_archive where instr(ciphertext,'sleep(14)')>0"),
  "0",
);
assert.equal(
  db(
    "select count(*) from audit_record where action_code like '%Reveal%' and instr(detail_json,'sleep(14)')>0",
  ),
  "0",
);
console.log("T48 Raw reveal, ciphertext only and audited access OK");
const path = "build/v4/audit/1/1/fe.audit.log";
const id = crypto.randomUUID();
const entry = (id) =>
  "[query] |Timestamp=" +
  (Date.now() - 720000) +
  "|IsQuery=true|State=EOF|QueryId=" +
  id +
  "|User=delayed|Db=dwd|Time=5000|Stmt=select 912|Digest=abc";
const poll = async () => {
  await api("probe", {});
  await new Promise((r) => setTimeout(r, 500));
};
const size = () =>
  Number(db("select count(*) from query_exec where query_id='" + id + "'"));
let line = entry(id);
appendFileSync(path, line.slice(0, 47));
await poll();
assert.equal(size(), 0);
renameSync(path, path + ".1");
appendFileSync(path + ".1", line.slice(47) + "\n");
writeFileSync(path, "");
for (let i = 0; i < 6 && size() == 0; i++) await poll();
assert.equal(size(), 1);
appendFileSync(path, line + "\n");
await poll();
assert.equal(size(), 1);
console.log(
  "T15 SR12 Half line, rename, late 12min and duplicate: exactly one execution",
);
const snap = await api("queries?account=delayed&limit=1&" + range);
const sum = await api(
  "queries/summary?slowThresholdMs=5000&snapshot=" +
    snap.snapshot +
    "&" +
    range,
);
assert.equal(sum.history, snap.total);
const csv = await api("exports", {
  domain: "SQL",
  filters: { snapshot: snap.snapshot },
});
assert.equal(csv.trim().split("\n").length, snap.total + 1);
assert(!csv.includes("912"));
assert(csv.includes(id));
console.log("T45 T57 Same SQL list, summary and export snapshot OK");
assert.equal(db("select count(*) from io_event where kind='ATTEMPT'"), "45");
assert.equal(
  db("select count(*) from io_event where kind='FINISH' and outcome='SUCCESS'"),
  "2",
);
assert.equal(
  (await api("loads?" + range)).items.find((l) => l.label === "failed_test")
    .canRetry,
  false,
);
console.log(
  "T21 SR06 SR07 45 unique attempts, two successes, repeated replay disabled",
);
