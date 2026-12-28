import { navigate } from "./navigate.mjs";
import { chromium } from "playwright";
import assert from "node:assert/strict";
import { origin } from "../../tests/api.mjs";
import { readFile } from "node:fs/promises";
assert.equal(origin, "http://127.0.0.1:18181");
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
try {
  const page = await browser.newPage({
    viewport: { width: 1500, height: 980 },
  });
  page.setDefaultTimeout(6500);
  const el = (s) => page.locator(s),
    wait = (s) => el(s).first().waitFor(),
    click = (s) => el(s).first().click();
  await page.goto(origin);
  await page.fill("input[autocomplete=username]", "admin");
  await page.fill("input[autocomplete=current-password]", "123456");
  await click(".primary");
  await wait(".kpi");
  const nav = async (name) => {
    await navigate(page, name);
    await page.waitForTimeout(500);
  };
  for (const [name, domain] of Object.entries({
    集群总览: "OVERVIEW",
    节点管理: "NODE",
    性能监控: "PERFORMANCE",
    存储分析: "STORAGE",
    "SQL 分析": "SQL",
    健康巡检: "INSPECTION",
    操作审计: "AUDIT",
  })) {
    await nav(name);
    if (domain === "NODE") {
      await page.getByRole("button", { name: "FE", exact: true }).click();
      await page.waitForFunction(
        () => document.querySelectorAll(".workspace tbody tr").length === 3,
      );
    }
    if (domain === "SQL") {
      await page.selectOption("select[aria-label=时间范围]", "86400");
      await wait(".workspace tbody tr");
    }
    if (domain === "AUDIT") {
      await page.fill('[placeholder="精确账号"]', "admin");
      await click(".filter .primary");
      await page.waitForTimeout(400);
    }
    const [file, post] = await Promise.all([
      page.waitForEvent("download"),
      page.waitForRequest((req) => req.url().endsWith("/exports")),
      page.getByRole("button", { name: "导出", exact: true }).first().click(),
    ]);
    const body = post.postDataJSON(),
      text = await readFile(await file.path(), "utf8");
    const rows = text.trim().split("\n").slice(1);
    assert.equal(body.domain, domain);
    assert(rows.length > 0);
    if (["NODE", "STORAGE", "SQL", "AUDIT"].includes(domain))
      assert(body.filters.snapshot);
    if (domain === "NODE") {
      assert.equal(rows.length, 3);
      assert(!text.includes("BE-"));
    }
    if (domain === "AUDIT")
      assert(rows.length > 20 && rows.every((r) => r.includes('"admin"')));
    if (domain === "PERFORMANCE") {
      assert.equal(body.filters.metrics.length, 11);
      for (const k of body.filters.metrics)
        assert(text.includes('"' + k + '"'));
    }
    if (domain === "INSPECTION") assert(body.filters.inspectionId);
    console.log(
      "PASS T57",
      domain,
      rows.length,
      "rows",
      body.filters.snapshot
        ? "frozen snapshot"
        : body.filters.inspectionId
          ? "inspection"
          : "specified range",
    );
  }
  for (const name of ["数据导入", "物化视图"]) {
    await nav(name);
    await wait(".workspace tbody tr");
    assert.equal(await el(".workspace .cards > .panel").count(), 2);
    await click(".workspace .actions button");
    await wait(".dialog");
    await page.keyboard.press("Escape");
    await page.fill('[placeholder="状态，如 FAILED"]', "FINISHED_INVALID");
    await click(".filter .primary");
    await page.waitForFunction(
      () => !document.querySelector(".workspace tbody tr"),
    );
    console.log(
      "PASS T52",
      name,
      "total and status cards, details, unmatched state filtered",
    );
  }
} finally {
  await browser.close();
}
