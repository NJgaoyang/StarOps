import { navigate } from "./navigate.mjs";
import { chromium } from "playwright";
import { origin } from "../../tests/api.mjs";
import assert from "node:assert/strict";
assert.equal(origin, "http://127.0.0.1:18181");
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await browser.newPage({ viewport: { width: 1440, height: 900 } });
const errors = [];
p.on("pageerror", (e) => errors.push(e.message));
p.on("response", (r) => {
  if (r.status() >= 400 && !r.url().endsWith("/me"))
    errors.push(r.status() + " " + r.url());
});
p.setDefaultTimeout(6000);
const click = (n) => p.getByText(n, { exact: true }).first().click();
const menu = (n) => navigate(p, n);
const wait = (n) => p.getByText(n).first().waitFor();
const close = () => p.locator("button[aria-label=关闭]").last().click();
try {
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill("[autocomplete=current-password]", "123456");
  await p.click("button.primary");
  await menu("告警中心");
  await click("查看现场");
  await wait("告警现场");
  await wait("同期运维");
  await close();
  await menu("健康巡检");
  await click("详情");
  await wait("打印 / PDF");
  await close();
  await menu("运维任务");
  await click("详情");
  await wait("复制任务链接");
  assert.match(p.url(), /tasks\/\d+$/);
  const url = p.url();
  await click("只读对账与审计");
  await wait("互斥");
  await close();
  assert(p.url().endsWith("/tasks"));
  await p.goto(url);
  await p.reload();
  await wait("提交时预检报告");
  await close();
  await menu("日志中心");
  await wait("节点运行日志");
  await menu("节点管理");
  await click("自选列");
  await close();
  assert.equal(await p.locator('nav button[title="SQL 模板分析"]').count(), 0);
  await menu("慢 SQL");
  await wait("最长耗时");
  console.log(
    "PASS alert scene, report, task evidence and deep link reload, logs, node columns, templates, slow queries",
  );
  assert.deepEqual(errors, []);
} finally {
  if (errors.length) console.log(errors);
  await browser.close();
}
