// 默认只读。--fixture 仅允许在独立、空白的 1.9.32 验证库中运行。
import { chromium } from "playwright";
import assert from "node:assert/strict";
import { origin, client, labHost } from "../../tests/api.mjs";
import { navigate } from "./navigate.mjs";
import { execFileSync } from "node:child_process";

const fixture = process.argv.includes("--fixture");
const api = client();
const sql = (q) =>
  execFileSync(
    "bash",
    ["build/time196/mysql", fixture ? "starops_ui1931" : "starops_lab"],
    { input: "set time_zone='+08:00';" + q, encoding: "utf8" },
  ).trim();
if (fixture) assert.equal(origin, "http://127.0.0.1:18181");
else assert.equal(origin, `http://${labHost()}:18180`);
await api.login(process.env.LAB_PASS || "123456");
const end = Math.floor(Date.now() / 60000) * 60000 - 120000;
const start = end - 3600000;
const timestamp = (t) => "from_unixtime(" + t + "/1000)";
let cluster;
if (fixture) {
  assert.equal(sql("select count(*) from sr_cluster;"), "0");
  cluster = await api("/clusters", {
    name: "三节点验证",
    clusterKey: "three_fe",
    seedAddresses: ["example.invalid:9030"],
    environment: "TEST",
    timezone: "Asia/Shanghai",
    deployment: "LINUX",
    registerOnly: true,
    policy: { opsEnabled: false, minHealthyReplicas: 2 },
  });
  assert.equal(cluster.id, "1");
  let queries = [];
  for (let n = 1; n <= 3; n++) {
    queries.push(`insert into sr_node(id,cluster_id,node_key,node_kind,engine_id,host_name,http_port,service_port,role_code,alive_state,observed_at,facts_json,version_no)
    values(${n},1,'node${n}','FE','fe${n}','192.0.2.${n}',8030,9010,'FOLLOWER','ONLINE',now(3),json_object('httpPort',8030),1)`);
    for (let i = 0; i < 20; i++) {
      const qps = n * 2;
      queries.push(
        `insert ignore into metric_series values(${n},1,'${n}','fe_queries',unhex(sha2('{}',256)),'{}','query/s','STARROCKS',2)`,
      );
      queries.push(
        `insert into metric_point values(${n},0,${timestamp(end - 300000 + i * 15000)},${qps},${qps},${qps},${qps},${qps * 15},15000,1,'OK',null)`,
      );
    }
  }
  let id = 0;
  function event(
    node,
    ms,
    at,
    state = "SUCCESS",
    kind = "BUSINESS",
    flags = '{"isQuery":true}',
    origin = "AUDIT",
    text = "select count(?) from activity",
  ) {
    queries.push(`insert into query_exec(cluster_id,exec_key,fe_node_id,duration_ms,started_at,scope_verified,origin_label,state_code,source_flags,time_basis,last_seen,sql_class,sql_masked)
   values(1,unhex(sha2('event${++id}',256)),${node},${ms},${timestamp(at)},0,'${origin}','${state}','${flags}','{}',now(3),'${kind}','${text}')`);
  }
  for (let i = 0; i < 20; i++) {
    const t = end - 300000 + i * 15000;
    for (let j = 1; j <= 10; j++) event(1, j + i, t + j);
    for (let j = 1; j <= 10; j++) event(2, (j <= 8 ? 100 : 200) + i, t + j);
    event(3, i === 0 ? 0 : 310 + i, t, "SUCCESS", "BUSINESS", "{}");
  }
  event(1, 500, end);
  event(1, 500, start - 1);
  event(1, null, end - 4000);
  event(1, -1, end - 4000);
  event(null, 800, end - 4000);
  event(1, 800, end - 4000, "FAILED");
  event(1, 800, end - 4000, "SUCCESS", "COLLECTOR");
  event(1, 800, end - 4000, "SUCCESS", "BUSINESS", '{"isQuery":false}');
  event(
    1,
    800,
    end - 4000,
    "SUCCESS",
    "BUSINESS",
    "{}",
    "AUDIT",
    "delete from t",
  );
  event(1, 800, end - 4000, "SUCCESS", "BUSINESS", "{}", "PROFILE");
  event(1, 2, end - 450000, "SUCCESS", "COLLECTOR");
  event(1, 3, end - 450000, "SUCCESS", "INFERRED");
  for (const stmt of [
    "select ?",
    "select @@session.auto_increment_increment as auto_increment_increment",
    "select connection_id() as cid",
    "select last_query_id() as qid",
    "select table_name, table_comment from information_schema.tables where table_schema=?",
  ]) {
    event(
      1,
      null,
      end - 450000,
      "SUCCESS",
      "BUSINESS",
      '{"isQuery":true}',
      "AUDIT",
      stmt,
    );
  }
  sql(queries.join(";") + ";");
} else {
  cluster = (await api("/clusters")).items.find(
    (c) => c.clusterKey === "test1",
  );
  assert(cluster);
}
const get = (path) => api("/clusters/" + cluster.id + "/" + path);
const nodes = (await get("nodes?limit=200")).items.filter(
  (n) => n.kind === "FE",
);
assert.equal(nodes.length, fixture ? 3 : 1);
const metrics = (node, step) =>
  get(
    "metrics?" +
      new URLSearchParams({
        nodeId: node.id,
        from: new Date(start).toISOString(),
        to: new Date(end).toISOString(),
        stepSec: step,
        metrics: "fe_p50_ms,fe_p90_ms,fe_queries",
      }),
  );
for (const node of nodes) {
  assert.match(node.id, /^\d+$/);
  const records =
    sql(`select cast(unix_timestamp(started_at)*1000 as signed),duration_ms from query_exec
  where cluster_id=${cluster.id} and fe_node_id=${node.id} and started_at>=${timestamp(start)} and started_at<${timestamp(end)}
  and origin_label='AUDIT' and sql_class='BUSINESS' and state_code='SUCCESS' and duration_ms between 0 and 999999999999
  and (source_flags->>'$.isQuery'='true' or (source_flags->>'$.isQuery' is null and lower(trim(sql_masked)) regexp '^(select|with|explain)([[:space:](]|$)'));`)
      .split("\n")
      .map((r) => r.split("\t").map(Number));
  if (fixture) assert.equal(records.length, node.id === "3" ? 20 : 200);
  for (const step of [15, 60, 300]) {
    const [p50, p90, qps] = await metrics(node, step);
    assert.equal(qps.semantics, "业务 QPS");
    assert(qps.points.some((p) => p.value != null));
    assert.equal(qps.eventBasis, "AUDIT_START");
    assert.match(qps.source, /SQL 审计/);
    if (fixture) {
      const total = [0, 204, 200, 20][Number(node.id)];
      assert.equal(qps.summary.total, total);
      const points = qps.points.filter((p) => p.value != null);
      assert(
        Math.abs(points.reduce((sum, p) => sum + p.value * step, 0) - total) <
          1e-6,
      );
      if (node.id === "1" && step === 15) {
        assert.equal(points[0].value, 0);
        assert.equal(points.at(-1).value, 14 / 15);
      }
    }
    const buckets = new Map();
    for (const [at, ms] of records) {
      const i = Math.floor((at - start) / (step * 1000));
      if (!buckets.has(i)) buckets.set(i, []);
      buckets.get(i).push(ms);
    }
    for (const [s, pct] of [
      [p50, 50],
      [p90, 90],
    ]) {
      assert.equal(s.nodeId, node.id);
      assert.equal(s.summary.samples, records.length);
      assert.match(s.source, /审计/);
      assert.equal(s.points.length, 3600 / step);
      for (const [i, point] of s.points.entries()) {
        const values = buckets.get(i);
        const expect = values?.sort((a, b) => a - b)[
          Math.ceil((values.length * pct) / 100) - 1
        ];
        assert.equal(
          point.value,
          expect,
          JSON.stringify({ step, pct, i, point, expect }),
        );
      }
    }
    console.log(
      "通过",
      node.host,
      step,
      "秒",
      records.length,
      "条查询",
      buckets.size,
      "个时段，逐点核对 P50 和 P90",
    );
  }
}
if (fixture) {
  const range = (a, b) =>
    "metrics?" +
    new URLSearchParams({
      from: new Date(a).toISOString(),
      to: new Date(b).toISOString(),
      metrics: "read_qps",
      stepSec: 15,
    });
  const [all] = await get(range(start, end));
  assert.equal(all.summary.total, 425);
  assert.equal(all.points.at(-1).value, 26 / 15);
  assert.equal(all.points.at(-30).value, 0);
  assert.equal(all.points.at(-29).quality, "GAP");
  const [none] = await get(range(start, start + 60000));
  assert.equal(none.points.length, 0);
  assert.equal(none.summary.current, undefined);
  console.log(
    "通过 三 FE 业务 QPS 共 425 条，含变更、失败与未定位 FE 的审计，采集和探测为零，无审计留空",
  );
}
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await browser.newPage({ viewport: { width: 1440, height: 900 } });
p.setDefaultTimeout(15000);
const errors = [];
p.on("pageerror", (e) => errors.push(e.message));
const click = (name) =>
  p.getByRole("button", { name, exact: true }).first().click();
const snap = async (name) => {
  await p.mouse.move(2, 2);
  await p.waitForTimeout(260);
  if (process.env.SHOTS)
    await p.screenshot({ path: process.env.SHOTS + "/" + name + ".png" });
};
try {
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill(
    "[autocomplete=current-password]",
    process.env.LAB_PASS || "123456",
  );
  await p.click("button.primary");
  await navigate(p, "性能监控");
  await p
    .locator('[data-indicator="read_qps"] h2')
    .filter({ hasText: "业务 QPS" })
    .waitFor();
  await click("前端节点 FE");
  for (const node of nodes) {
    await p.getByLabel("监控节点").selectOption(node.id);
    for (const k of ["fe_p50_ms", "fe_p90_ms", "fe_queries"]) {
      const item = p.locator('[data-indicator="' + k + '"]');
      await item.locator("canvas").waitFor();
      assert.match(
        await item.innerText(),
        k === "fe_queries" ? /业务 QPS/ : /审计/,
      );
    }
  }
  await snap("FE节点");
  await click("FE 指标对比");
  for (const metric of ["P50", "P90", "QPS"]) {
    await click(metric);
    await p.locator(".compare-fe canvas").waitFor();
    const legend = p.locator(".fe-legend span");
    assert.equal(await legend.count(), nodes.length);
    for (const row of await legend.allInnerTexts())
      assert.match(row, metric === "QPS" ? /次\/秒/ : /审计/);
    await snap("FE对比" + metric);
  }
  await p.setViewportSize({ width: 390, height: 844 });
  await click("P50");
  await p.locator(".compare-fe canvas").waitFor();
  await snap("手机FE对比");
  assert(await p.evaluate(() => document.body.scrollWidth <= innerWidth));
  assert.deepEqual(errors, []);
  console.log("通过 节点切换、分位数与 QPS 对比、手机布局");
} finally {
  await browser.close();
}
if (fixture) {
  sql(`insert into metric_series values(100,1,'1','fe_p50_ms',unhex(sha2('{}',256)),'{}','ms','STARROCKS',2);
 insert into metric_point values(100,0,${timestamp(end - 5000)},777,777,777,777,null,15000,1,'OK',null);`);
  const [direct, fallback] = await metrics(nodes[0], 15);
  assert.equal(direct.summary.max, 777);
  assert.equal(direct.points.filter((p) => p.value != null).length, 1);
  assert.equal(fallback.summary.samples, 200);
  console.log("通过 FE 直报优先，P50 和 P90 独立选择来源，空档不拼接");
}
