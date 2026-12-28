import { chromium } from "playwright";
import { origin } from "../../tests/api.mjs";
import { navigate } from "./navigate.mjs";
import assert from "node:assert/strict";
import { preview } from "./preview.mjs";

const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await browser.newPage({ viewport: { width: 1440, height: 1030 } });
p.setDefaultTimeout(12000);
const errors = [];
p.on("pageerror", (e) => errors.push(e.message));
p.on("response", (r) => {
  if (!r.url().endsWith("/me") && r.status() >= 400)
    errors.push(r.status() + " " + new URL(r.url()).pathname);
});
const main = p.locator("main"),
  button = (name) => main.getByRole("button", { name, exact: true }).first();
const dialog = p.getByRole("dialog");
const close = async () => {
  await dialog.waitFor();
  await p.keyboard.press("Escape");
  await dialog.waitFor({ state: "hidden" });
};
const shot = async (name) => {
  if (process.env.SHOTS) {
    await p.mouse.move(1, 1);
    await p.waitForTimeout(320);
    await p.screenshot({
      path: process.env.SHOTS + "/" + name + ".png",
      animations: "disabled",
    });
  }
};
try {
  await preview(p);
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill(
    "[autocomplete=current-password]",
    process.env.LAB_PASS || "123456",
  );
  const load = p.waitForResponse((r) =>
    new URL(r.url()).pathname.endsWith("/overview"),
  );
  await p.click(".login .primary");
  const data = await (await load).json();
  await main.locator(".query-metrics").waitFor();
  assert.equal(await main.locator(".query-metrics button").count(), 3);
  assert.equal(
    await main.locator(".summary-nodes tbody tr").count(),
    Math.min(data.total, 6),
  );
  for (const kind of ["fe", "be"]) {
    const role = main
      .locator(".online-roles span")
      .filter({ hasText: kind.toUpperCase() });
    assert.equal(
      (await role.textContent()).replace(/\s/g, ""),
      kind.toUpperCase() + data[kind + "Online"] + "/" + data[kind + "Total"],
    );
  }
  assert.equal(data.feOnline + data.beOnline, data.online);
  assert.equal(await main.locator(".node-health img").count(), 0);
  for (const key of ["fe", "be"]) {
    if (!data[key + "Total"]) continue;
    const meter = main.getByLabel(key.toUpperCase() + " 在线节点");
    assert.equal(
      Number(await meter.getAttribute("value")),
      data[key + "Online"],
    );
    assert.equal(Number(await meter.getAttribute("max")), data[key + "Total"]);
  }
  await shot("总览");
  for (const name of ["查询延迟", "连接数", "业务 QPS"]) {
    const choice = main
      .locator(".query-metrics button")
      .filter({ hasText: name });
    await choice.click();
    assert.equal(await choice.getAttribute("aria-pressed"), "true");
  }
  await button("接收吞吐").click();
  await button("返回查询").click();
  await button("全屏趋势").click();
  await dialog.locator("canvas").first().waitFor();
  assert((await dialog.boundingBox()).width > 900);
  await close();
  await button("指标详情").click();
  await close();
  for (const item of await main.locator(".resource").all()) {
    await item.click();
    await close();
  }
  await main
    .locator(".summary-nodes [data-field=displayAddress] button")
    .first()
    .click();
  await dialog.locator(".facts").first().waitFor();
  assert(await dialog.evaluate((el) => el.classList.contains("drawer")));
  await close();
  console.log(
    "通过 总览数据、FE/BE、4 项趋势、放大、指标详情、资源明细和节点抽屉",
  );
  await main.locator(".node-health").click();
  await main.locator(".node-toolbar").waitFor();
  await navigate(p, "SQL 分析");
  await main.locator(".record-table").waitFor();
  assert.equal(await main.locator(".cards .panel").count(), 4);
  assert.equal(
    await p.getByLabel("SQL 类型", { exact: true }).inputValue(),
    "DML",
  );
  const response = p.waitForResponse(
    (r) => r.url().includes("/queries?") && r.url().includes("sqlScope=DML"),
  );
  await p.getByLabel("时间范围", { exact: true }).selectOption("86400");
  const list = await (await response).json();
  if (list.items.length) {
    await main.locator(".record-table tbody tr").first().waitFor();
    await shot("SQL分析");
    await p.setViewportSize({ width: 390, height: 844 });
    await shot("手机SQL分析");
    assert(
      await main
        .locator(".record-table")
        .evaluate((el) => el.scrollWidth <= el.clientWidth + 1),
    );
    await main.locator("td.actions button").first().click();
    await dialog.waitFor();
    await close();
  }
  await navigate(p, "集群总览");
  await main.locator(".node-health").waitFor();
  await shot("手机总览");
  assert(
    await p.evaluate(() => document.documentElement.scrollWidth <= innerWidth),
  );
  console.log(
    "通过 SQL 汇总、数据变更、时间筛选、移动端导航，24 小时记录",
    list.total,
  );
  assert.deepEqual(errors, []);
} finally {
  await browser.close();
}
