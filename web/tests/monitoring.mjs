import { navigate } from "./navigate.mjs";
import { preview } from "./preview.mjs";
import { chromium } from "playwright";
import { client, origin, range } from "../../tests/api.mjs";
import { readFileSync } from "node:fs";
import assert from "node:assert/strict";
const metrics = JSON.parse(
  readFileSync(new URL("../../contracts/monitoring.json", import.meta.url)),
).metrics;
// 仅在已核对 FE /metrics 的环境声明缺少的分位数，其他指标仍要求真实采样。
const missing = new Set(
  (process.env.ABSENT_FE_QUANTILES || "").split(",").filter(Boolean),
);
for (const k of missing)
  assert(metrics[k]?.kind === "FE" && metrics[k].mode.startsWith("quantile"));
const admin = client();
await admin.login("123456");
const cid = (await admin("/clusters")).items[0].id,
  prefix = "/clusters/" + cid;
const nodes = (await admin(prefix + "/nodes?limit=200")).items;
const rules = (await admin(prefix + "/rules/thresholds")).rules;
for (const [k, s] of Object.entries(metrics))
  if (s.threshold) assert(rules.some((r) => r.key === k));
console.log("已验证规则", rules.length);
const b = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await b.newPage({ viewport: { width: 1440, height: 900 } });
p.setDefaultTimeout(9000);
const errors = [];
p.on("pageerror", (e) => errors.push(e.message));
p.on("response", (r) => {
  if (r.status() >= 400 && !r.url().endsWith("/me"))
    errors.push(r.status() + " " + r.url().split("?")[0]);
});
const shot = async (n) => {
  if (process.env.SHOTS)
    await p.screenshot({ path: process.env.SHOTS + "/" + n + ".png" });
};
const click = (t) =>
  p.getByRole("button", { name: t, exact: true }).first().click();
const menu = (t) => navigate(p, t);
try {
  await preview(p);
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill("[autocomplete=current-password]", "123456");
  await p.click("button.primary");
  await menu("性能监控");
  let count = 0;
  for (const kind of ["FE", "BE"]) {
    const node = nodes.find((n) => n.kind === kind);
    await click(kind === "FE" ? "前端节点 FE" : "后端节点 BE");
    const names = Object.keys(metrics).filter((k) => metrics[k].kind === kind);
    for (const group of new Set(names.map((k) => metrics[k].group))) {
      const keys = names.filter((k) => metrics[k].group === group);
      const values = await admin(
        prefix +
          "/metrics?" +
          range +
          "&nodeId=" +
          node.id +
          "&metrics=" +
          keys.join(","),
      );
      assert.equal(values.length, keys.length);
      for (const v of values) {
        if (missing.has(v.metric)) {
          assert(v.points.every((p) => p.value == null));
          assert.equal(v.summary.max, undefined);
          assert.match(v.source, /暂无可信样本|未接入/);
          continue;
        }
        assert(
          v.points.some((p) => p.value != null),
          v.metric,
        );
        assert.notEqual(v.summary.current, null, v.metric);
        assert.equal(v.unit, metrics[v.metric].unit);
        count++;
      }
      await click(group);
      for (const k of keys) {
        const item = p.locator('[data-indicator="' + k + '"]');
        if (missing.has(k)) {
          await item.locator(".empty").waitFor();
          assert.match(await item.innerText(), /暂无可信样本|未接入/);
          console.log("通过缺数提示", k);
        } else await item.locator("canvas").waitFor();
      }
      assert.equal(
        await p.locator("[data-indicator] canvas").count(),
        keys.filter((k) => !missing.has(k)).length,
      );
      assert((await p.evaluate(() => document.body.scrollWidth)) <= 1440);
      console.log("PASS", kind, group, keys.length);
      if (group === "查询延迟" || group === "磁盘与网络") {
        await shot("performance-" + kind);
        const [file, req] = await Promise.all([
          p.waitForEvent("download"),
          p.waitForRequest((r) => r.url().endsWith("/exports")),
          click("导出"),
        ]);
        assert.equal(req.postDataJSON().filters.nodeId, node.id);
        assert.deepEqual(req.postDataJSON().filters.metrics, keys);
        const text = readFileSync(await file.path(), "utf8");
        for (const k of keys) assert(text.includes(k), k);
      }
    }
  }
  await menu("告警策略");
  await p
    .locator("tr")
    .filter({ hasText: "FE JVM 堆使用率" })
    .getByRole("button", { name: "编辑" })
    .click();
  await click("历史试算");
  await p.getByText("预计恢复").first().waitFor();
  await shot("rules");
  await p.keyboard.press("Escape");
  await menu("自定义看板");
  await click("配置看板");
  await p
    .getByLabel("采集范围")
    .selectOption(nodes.find((n) => n.kind === "BE").id);
  await p.getByLabel("网络发送速率").check();
  await click("应用并保存");
  await p
    .locator(".boardgrid h2")
    .filter({ hasText: "网络发送速率" })
    .waitFor();
  assert.deepEqual(errors, []);
  console.log("PASS", count, "项节点指标、节点导出、历史试算、自定义看板");
} catch (e) {
  console.log(errors);
  await shot("monitoring-failed");
  throw e;
} finally {
  await b.close();
}
