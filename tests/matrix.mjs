import { call, client, range, origin, pass } from "./api.mjs";
import { execFileSync } from "node:child_process";
import assert from "node:assert/strict";
assert.equal(origin, "http://127.0.0.1:18181");
const db = (s) =>
  execFileSync(
    "mysql",
    ["-h127.0.0.1", "-P13384", "-uroot", "-N", "starops_fixture", "-e", s],
    { encoding: "utf8" },
  ).trim();
const api = (p, ...args) => call("/clusters/1/" + p, ...args),
  sleep = (ms) => new Promise((r) => setTimeout(r, ms));
await call.login("123456");
assert.equal((await api("nav")).cluster.environment, "MOCK");
const tests = {};
tests.query = async () => {
  const q = await api("queries/1");
  const path =
    "queries?account=analyst&db=dwd&origin=AUDIT&templateId=" +
    q.templateId +
    "&minDurationMs=5000&sort=DURATION_DESC&" +
    range;
  const first = await api(path + "&limit=1");
  assert.equal(first.total, 3);
  const second = await api(
    path + "&limit=1&cursor=" + encodeURIComponent(first.cursor),
  );
  assert.deepEqual(
    [first.items[0].durationMs, second.items[0].durationMs],
    [9000, 7000],
  );
  assert.equal((await api(path + "&queryId=" + q.queryId)).total, 1);
  assert.equal((await api("queries?view=FAILURES&" + range)).total, 1);
  assert.equal((await api("queries/live")).total, 1);
  const template = (await api("templates?" + range)).items[0];
  assert.deepEqual(
    [
      template.executions,
      template.meanMs,
      template.p95Ms,
      template.maxMs,
      template.sumMs,
      template.profileCount,
    ],
    [15, 2148, 9000, 9000, 32220, 2],
  );
  await api("compare?left=1&right=1", null, "GET", 422);
  try {
    db("update query_exec set template_id=999999 where id=2");
    await api("compare?left=1&right=2", null, "GET", 422);
    db(
      "update query_exec set template_id=1,time_basis=json_set(time_basis,'$.source','DETAIL') where id=2",
    );
    const c = await api("compare?left=1&right=2");
    assert(!c.ratio && !c.differences[0].comparable);
    db(
      "update query_exec a join query_exec b on b.id=1 set a.time_basis=b.time_basis,a.duration_ms=0 where a.id=2",
    );
    for (const ids of ["1&right=2", "2&right=1"])
      assert(!("ratio" in (await api("compare?left=" + ids))));
  } finally {
    db(
      "update query_exec a join query_exec b on b.id=1 set a.time_basis=b.time_basis,a.duration_ms=7000,a.template_id=b.template_id where a.id=2",
    );
  }
  const a = await api("queries/1/analysis", {});
  const b = await api("queries/1/analysis", {});
  assert.deepEqual(a.findings, b.findings);
  assert(a.findings.some((f) => f.operatorKey));
  assert.equal(
    a.findings.length,
    new Set(a.findings.map((f) => f.ruleKey)).size,
  );
  assert.equal((await api("queries/4/plan")).kind, "MISSING");
  console.log(
    "PASS T19 T45 T47 T49 T51 SQL common filters,cursor,five views,template stats,missing graph,repeated analysis,cross-template/timing/zero comparisons",
  );
};
tests.storage = async () => {
  const doc = db(
    "select hex(body) from platform_document where cluster_id=1 and doc_key='storage'",
  );
  try {
    const data = JSON.parse(Buffer.from(doc, "hex").toString());
    for (let k = 2; k <= 7; k++) {
      data.tables.push({
        ...data.tables[0],
        id: "" + k,
        database: "db" + k,
        dataBytes: 1000 * k,
      });
      data.parts[k] = [{ ...data.parts[1][0], name: "p" + k }];
    }
    db(
      "update platform_document set body=convert(unhex('" +
        Buffer.from(JSON.stringify(data)).toString("hex") +
        "') using utf8mb4) where cluster_id=1 and doc_key='storage'",
    );
    const r = await api("storage?q=orders");
    assert.equal(r.total, 7);
    assert.equal((await api("storage?db=db3")).items[0].id, "3");
    const v = await api("storage/summary");
    assert.equal(v.topTables.length, 5);
    assert.equal(v.disks.length, 6);
    assert.equal(v.capacity.breakdown, "未拆分");
    assert.equal((await api("storage/3/partitions")).items[0].name, "p3");
    assert.equal(r.items[0].replicaBytes, 3 * r.items[0].dataBytes);
    const exp = await api("exports", {
      domain: "STORAGE",
      filters: { snapshot: r.snapshot },
    });
    assert.equal(exp.trim().split("\n").length, 8);
    assert(exp.includes("replicaBytes"));
  } finally {
    db(
      "update platform_document set body=convert(unhex('" +
        doc +
        "') using utf8mb4) where cluster_id=1 and doc_key='storage'",
    );
  }
  console.log(
    "PASS T14 T43 seven same-name tables, namespace drill, Top5, six disks, logical/replica bytes, snapshot CSV",
  );
};
tests.ssh = async () => {
  const item = async (i) => {
    const info = await api("nodes/" + i + "/ssh");
    let d = {};
    for (let k of [
      "host",
      "port",
      "user",
      "authMode",
      "timeoutSec",
      "template",
      "installDir",
      "version",
    ])
      d[k] = info[k];
    return { ...d, hostKeySha256: info.fingerprint, secretId: "1" };
  };
  const d = await item(1),
    test = (i, b, status) => api("nodes/" + i + "/ssh/test", b, "POST", status);
  assert.equal(
    (await test(1, { ...d, hostKeySha256: "SHA256:" + "x".repeat(43) }))
      .verdict,
    "BLOCK",
  );
  await test(1, { ...d, host: "203.0.113.1" }, 422);
  await test(1, { ...d, installDir: "/tmp" }, 422);
  const get = async (i) => {
    const draft = await item(i);
    let a = await test(i, draft);
    assert.equal(a.verdict, "PASS");
    return { draft, ticket: a.ticket };
  };
  let items = await Promise.all([get(1), get(2)]);
  const bad = structuredClone(items);
  bad[1].draft.port = 23;
  await api("ssh/batch", { items: bad }, "POST", 409);
  assert.equal((await item(1)).version, d.version);
  db("update ssh_test_ticket set expires_at=now(3) where consumed_at is null");
  await api("ssh/batch", { items }, "POST", 409);
  items = await Promise.all([get(1), get(2)]);
  db("update secret_binding set version_no=version_no+1 where id=1");
  await api("ssh/batch", { items }, "POST", 409);
  items = await Promise.all([get(1), get(2)]);
  const single = await get(1);
  await api("nodes/1/ssh", single, "PUT");
  await api("ssh/batch", { items }, "POST", 409);
  items = await Promise.all([get(1), get(2)]);
  const done = await api("ssh/batch", { items });
  assert.notEqual(done[0].fingerprint, done[1].fingerprint);
  const f = { source: "INFO", level: "INFO", keyword: "心跳" };
  const r = await api("nodes/1/logs?" + new URLSearchParams(f));
  assert(r.items.length > 0);
  const csv = await api("nodes/1/logs/export", { ...f, snapshot: r.snapshot });
  assert(csv.includes("心跳") && csv.includes(r.items[0].at));
  await api("nodes/2/logs/export", { ...f, snapshot: r.snapshot }, "POST", 400);
  console.log(
    "PASS T25 T68 T69 fingerprint/host/path blocked, atomic batch incl stale draft/expiry/secret revision, two fingerprints, log preview isolated",
  );
};
tests.governance = async () => {
  const rules = await api("rules/thresholds");
  const value = {
    cpuPct: 100,
    diskPct: 1,
    memPct: 100,
    latencyP95Ms: 60000,
    expectedVersion: rules.version,
  };
  for (const [k, x] of Object.entries({
    cpuPct: 0,
    diskPct: 101,
    memPct: 0,
    latencyP95Ms: 60001,
  }))
    await api("rules/thresholds", { ...value, [k]: x }, "PUT", 400);
  assert.equal((await api("rules/thresholds")).version, rules.version);
  const saved = await api("rules/thresholds", value, "PUT");
  const reports = await Promise.allSettled([
    api("inspections", {}),
    api("inspections", {}),
  ]);
  assert.equal(reports.filter((r) => r.status === "fulfilled").length, 1);
  const r = reports.find((v) => v.status === "fulfilled").value;
  assert(r.unknown > 0 && r.attention > 0);
  assert.equal(r.total, r.unknown + r.attention + r.passed);
  assert.equal(
    (await api("inspections?manual=true&limit=1")).items[0].id,
    r.id,
  );
  assert(
    (await api("nodes?resourceWarning=true")).items.some((n) =>
      n.warnings.includes("diskPct"),
    ),
  );
  await api(
    "rules/thresholds",
    {
      cpuPct: 88,
      diskPct: 87,
      memPct: 86,
      latencyP95Ms: 4000,
      expectedVersion: saved.version,
    },
    "PUT",
  );
  assert.deepEqual((await api("inspections/" + r.id)).items, r.items);
  let alert = (await api("alerts?state=OPEN")).items[0];
  const op = "alerts/" + alert.id + "/transition",
    old = alert.version;
  const ack = await api(op, { action: "ACK", version: old });
  await api(op, { action: "ACK", version: old }, "POST", 409);
  await api(
    op,
    { action: "CLOSE", version: ack.version, reason: "x".repeat(241) },
    "POST",
    400,
  );
  const closed = await api(op, {
    action: "CLOSE",
    version: ack.version,
    reason: "已确认",
  });
  const opened = await api(op, { action: "REOPEN", version: closed.version });
  assert.equal(opened.triggerRuleVersion, alert.triggerRuleVersion);
  assert.equal(opened.state, "OPEN");
  let { secretConfigured, webhookConfigured, outboundEnabled, keywordMasked, ...d } = await api("dingtalk");
  for (const [i, mergeSec] of [0, 300, 900, 1800, 3600].entries()) {
    const settings = {
      ...d,
      name: "测试群组",
      mentionPolicy: ["NONE", "SEVERE", "ALWAYS"][i % 3],
      mergeSec,
    };
    const saved = await api("dingtalk", settings, "PUT");
    assert.equal(saved.mergeSec, 0);
    assert.equal(saved.mentionPolicy, "NONE");
    d = { ...settings, version: saved.version };
  }
  assert.equal(d.levels.length, 3);
  assert.deepEqual(d.topics, ["NODE","RESOURCE"]);
  await api(
    "dingtalk/test",
    { channelVersion: d.version - 1, sampleTopic: "NODE" },
    "POST",
    409,
  );
  const t = await api("dingtalk/test", {
    channelVersion: d.version,
    sampleTopic: "NODE",
  });
  assert.equal(t.state, "SKIPPED");
  assert((await api("deliveries?topic=NODE")).items.some((a) => a.id === t.id));
  const audit = await api("audit?actor=admin&q=thresholds&" + range);
  assert(audit.total > 0);
  assert(
    audit.items.every(
      (r) =>
        r.actor === "admin" && r.action.toLowerCase().includes("thresholds"),
    ),
  );
  const csv = await api("exports", {
    domain: "AUDIT",
    filters: { snapshot: audit.snapshot },
  });
  assert.equal(csv.trim().split("\n").length, audit.total + 1);
  console.log(
    "PASS T23 T24 T53 T54 T55 T56 T57 thresholds, concurrent inspection, immutable result, alerts and notifications, filtered audit",
  );
};
for (const name of process.argv.slice(3).length
  ? process.argv.slice(3)
  : Object.keys(tests)) {
  try {
    await tests[name]();
  } catch (e) {
    console.error(
      name,
      String(e).slice(0, 250),
      e.stack
        .split("\n")
        .filter((l) => l.includes("matrix"))
        .join(" "),
    );
    process.exitCode = 1;
  }
}
