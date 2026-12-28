import { navigate } from "./navigate.mjs";
import { preview } from "./preview.mjs";
import { chromium } from "playwright";
import assert from "node:assert/strict";
import { origin } from "../../tests/api.mjs";
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const page = await browser.newPage({ viewport: { width: 1920, height: 911 } });
page.setDefaultTimeout(9000);
await preview(page);
const errors = [];
page.on("pageerror", (e) => {
  console.log("pageerror", page.url(), e.name, e.message, e.stack);
  errors.push(e.message);
});
page.on("response", (r) => {
  if (r.status() >= 400 && !r.url().endsWith("/me"))
    errors.push(r.status() + " " + new URL(r.url()).pathname);
});
const nav = async (n) => {
  await navigate(page, n);
  await page
    .locator('.workspace[aria-label="' + n + '"] .panel')
    .first()
    .waitFor();
  await page.waitForTimeout(230);
};
const button = (name) =>
  page.locator(".workspace").getByRole("button", { name, exact: true });
const input = page.locator(".workspace .list-tools input[type=search]").first();
const reset = async () => {
  await button("重置").click();
  await page.waitForTimeout(220);
  assert.equal(await input.inputValue(), "");
};
try {
  await page.goto(origin);
  await page.fill("[autocomplete=username]", "admin");
  await page.fill("[autocomplete=current-password]", "123456");
  await page.click("button.primary");
  await page.locator(".kpi").first().waitFor();
  for (const n of [
    "SQL 分析",
    "慢 SQL",
    "物化视图",
    "操作审计",
    "告警中心",
    "用户与权限",
  ]) {
    await nav(n);
    await input.fill("ui184");
    if (n === "SQL 分析") {
      await button("更多筛选").click();
      await page
        .locator(".advanced select[aria-label=来源]")
        .selectOption("AUDIT");
      await button("更多筛选 (1)").click();
    }
    if (n === "慢 SQL") {
      await page.locator(".query-fields input[type=number]").fill("2");
      await page.locator(".query-fields select[aria-label=执行结果]").selectOption("ALL");
    }
    if (n === "用户与权限")
      await page.getByLabel("筛选角色").selectOption("ADMIN");
    const req = page.waitForResponse(
      (r) =>
        new URL(r.url()).searchParams.get("q") === "ui184" ||
        new URL(r.url()).searchParams.get("keyword") === "ui184",
    );
    await input.press("Enter");
    const r = await req;
    assert(r.ok());
    if (n === "SQL 分析")
      assert.equal(new URL(r.url()).searchParams.get("origin"), "AUDIT");
    await reset();
    if (n === "SQL 分析") await button("更多筛选").waitFor();
    if (n === "慢 SQL") {
      assert.equal(
        await page.locator(".query-fields input[type=number]").inputValue(),
        "5",
      );
      assert.equal(
        await page.locator(".query-fields select[aria-label=执行结果]").inputValue(),
        "SUCCESS",
      );
    }
    console.log("PASS", n);
  }
  for (const n of ["日志中心", "诊断中心"]) {
    await nav(n);
    const toggle = button("选择节点");
    const old = await toggle.innerText();
    await toggle.click();
    const box = page.locator(".log-nodes:visible input").first();
    await box.click();
    assert.notEqual(await toggle.innerText(), old);
    await box.click();
    assert.equal(await toggle.innerText(), old);
    await toggle.click();
    console.log("PASS", n);
  }
  await nav("告警策略");
  const rows = page.locator(".workspace tbody tr");
  const nr = await rows.count();
  await input.fill("JVM");
  assert((await rows.count()) > 0 && (await rows.count()) < nr);
  await input.clear();
  assert.equal(await rows.count(), nr);
  console.log("PASS 告警策略");
  await nav("通知记录");
  const topic = page.getByLabel("投递主题");
  await topic.selectOption("RESOURCE");
  await page.getByPlaceholder("来源编号").fill("1");
  await button("筛选").click();
  await page.waitForTimeout(200);
  // 强制重置响应晚于页面跳转。
  const pending = page.waitForRequest(
    (r) =>
      r.url().includes("/deliveries?") &&
      !new URL(r.url()).searchParams.has("topic"),
  );
  await page.route(
    "**/deliveries?*",
    async (route) => {
      await new Promise((resolve) => setTimeout(resolve, 1200));
      await route.continue();
    },
    { times: 1 },
  );
  await button("重置").click();
  await pending;
  assert.equal(await topic.inputValue(), "");
  assert.equal(await page.getByPlaceholder("来源编号").inputValue(), "");
  console.log("PASS 通知记录");
  await nav("集群管理");
  const before = await rows.count();
  await input.fill("ui184");
  assert((await rows.count()) < before);
  await input.clear();
  assert.equal(await rows.count(), before);
  console.log("PASS 集群接入");
  assert.deepEqual(errors, []);
} finally {
  await browser.close();
}
