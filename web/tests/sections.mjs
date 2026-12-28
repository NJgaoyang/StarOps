import assert from "node:assert/strict";
import { chromium } from "playwright";
import { origin } from "../../tests/api.mjs";
import { preview } from "./preview.mjs";
import { navigate } from "./navigate.mjs";
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const page = await browser.newPage({ viewport: { width: 1280, height: 800 } });
page.setDefaultTimeout(12000);
const errors = [];
page.on("pageerror", (e) => errors.push(e.message));
try {
  await preview(page);
  await page.goto(origin);
  await page.fill("[autocomplete=username]", "admin");
  await page.fill(
    "[autocomplete=current-password]",
    process.env.LAB_PASS || "123456",
  );
  await page.click("button.primary");
  await page.locator(".kpi").first().waitFor();
  const clusterId = await page.locator(".cluster").inputValue();
  const visible = () =>
    page
      .locator("aside nav button:visible")
      .evaluateAll((items) => items.map((item) => item.title));
  await navigate(page, "SQL 编辑器");
  await page.locator(".cm-content").waitFor();
  await page.getByTitle("新建查询").click();
  await page.locator(".close-tab").last().click();
  await page
    .locator(".el-message-box")
    .getByRole("button", { name: "确认", exact: true })
    .click();
  await page.locator(".el-message-box").waitFor({ state: "hidden" });
  assert.equal(await page.locator(".query-file").count(), 1);
  assert.equal(await page.getByText("数据管理", { exact: true }).count(), 0);
  assert.deepEqual(
    await page.locator('nav [data-section="数据开发"]').allTextContents(),
    ["SQL 编辑器", "查询历史"],
  );
  assert.equal(
    await page
      .locator("aside .side-footer, aside > button[title=系统管理]")
      .count(),
    0,
  );
  assert.equal(
    await page.locator("aside").getByText("系统管理", { exact: true }).count(),
    1,
  );
  await navigate(page, "用户与权限");
  await page.locator(".workspace .panel").first().waitFor();
  assert.deepEqual((await visible()).slice(-3), [
    "集群管理",
    "用户与权限",
    "操作审计",
  ]);
  console.log("通过 编辑器页签、系统管理分组");
  // 仅对当前浏览器返回精简的授权清单，不修改服务端账号。
  await page.route("**/api/v1/me", async (route) => {
    const res = await route.fetch(),
      me = await res.json();
    me.user.role = "USER";
    me.grants = [{ clusterId, actions: ["node.view", "sql.catalog"] }];
    await route.fulfill({ response: res, json: me });
  });
  await page.reload();
  await page.locator(".node-toolbar").waitFor();
  assert.deepEqual(await visible(), ["节点管理", "主机监控"]);
  assert.deepEqual(await page.locator("aside nav p").allTextContents(), [
    "集群监控",
  ]);
  assert.equal(await page.locator("[title=系统管理]").count(), 0);
  await page.setViewportSize({ width: 390, height: 844 });
  await page.getByRole("button", { name: "菜单", exact: true }).click();
  assert.deepEqual(await visible(), ["节点管理", "主机监控"]);
  await page.keyboard.press("Escape");
  assert.deepEqual(errors, []);
  console.log("通过 浏览器模拟受限权限、无权链接回退、分组首项及移动端菜单");
} finally {
  await browser.close();
}
