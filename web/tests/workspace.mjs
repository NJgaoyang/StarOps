import { navigate } from "./navigate.mjs";
import { chromium } from "playwright";
import { origin, labHost } from "../../tests/api.mjs";
import assert from "node:assert/strict";
let b = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await b.newPage({ viewport: { width: 1440, height: 900 } });
let errors = [];
p.setDefaultTimeout(8000);
p.on("pageerror", (e) => errors.push(e.message));
p.on("response", (r) => {
  if (r.status() >= 400 && !r.url().endsWith("/me"))
    errors.push(r.status() + " " + r.url().split("?")[0]);
});
const menu = async (n) => {
  await navigate(p, n);
  if (n === "SQL 编辑器") return p.locator(".cm-content").waitFor();
  await p
    .locator("h1")
    .getByText(n, { exact: true })
    .or(p.getByRole("heading", { name: n, exact: true, level: 1 }))
    .first()
    .waitFor();
  await p.waitForTimeout(220);
};
const click = async (n) => p.getByText(n, { exact: true }).first().click();
const wait = async (t) => p.getByText(t, { exact: false }).first().waitFor();
try {
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill("[autocomplete=current-password]", "123456");
  await p.click("button.primary");
  await p.locator(".kpi").first().waitFor();
  const labels = await p
    .locator("nav button")
    .evaluateAll((a) => a.map((x) => x.title));
  assert.equal(labels.length, 26);
  for (const n of [
    "关于平台",
    "采集管理",
    "维护窗口",
    "数据导入",
    "SQL 模板分析",
  ])
    assert(!labels.includes(n));
  assert.equal(await p.locator("aside input").count(), 0);
  for (const n of labels) {
    try {
      await menu(n);
      await p
        .locator(".workspace .panel, .workbench")
        .first()
        .waitFor({ timeout: 3500 });
      assert.equal(await p.title(), n + " · StarOps");
      assert.equal(
        await p.locator("nav [aria-current=page]").getAttribute("title"),
        n,
      );
      const title = p.locator(".workspace h1");
      assert.equal(await title.innerText(), n);
      assert.ok(
        await title.evaluate(
          (e) =>
            getComputedStyle(e).position === "absolute" &&
            getComputedStyle(e).clipPath !== "none",
        ),
      );
      if (n === "主机监控") {
        const filter = p.getByRole("searchbox", { name: "筛选当前结果" });
        const table = p.locator(".workspace table");
        await table.locator("tbody tr").first().waitFor();
        assert.ok((await table.boundingBox()).y < 125);
        assert.equal(await p.locator(".workspace .note").count(), 0);
        await filter.fill("无对应主机-99999");
        await wait("暂无匹配数据");
        await filter.clear();
        await table.locator("tbody tr").first().waitFor();
      }
      let width = await p.evaluate(() => document.body.scrollWidth);
      if (width > 1440) errors.push(n + " body width " + width);
      console.log(
        n,
        width,
        await p.locator(".workspace .panel, .workbench").count(),
        errors.length,
      );
    } catch (e) {
      console.log(n, "failed", e.message.slice(0, 140));
      errors.push(n);
    }
  }
  console.log(errors);
  if (!process.argv.includes("smoke")) {
    await menu("自定义看板");
    await click("配置看板");
    await click("应用并保存");
    await wait("已按账号");
    await menu("参数管理");
    await p.locator("[aria-label=基准节点]").selectOption({ index: 1 });
    await wait("be_port");
    await menu("集群管理");
    await click("集群节点");
    await click("刷新节点");
    await p.locator(".inventory .disk meter").first().waitFor();
    await click("连通记录");
    await wait("FE JDBC");
    await menu("用户与权限");
    await click("数据库身份");
    await wait("可见角色");
    await click("核对引擎授权");
    await wait("可见角色");
    await menu("告警策略");
    await p.locator("button.edit-rule[data-instant=false]").first().click();
    await click("历史试算");
    await wait("预计恢复");
    await p.keyboard.press("Escape");
    await menu("健康巡检");
    await click("自定义检查");
    await click("试跑");
    await wait("试跑项");
    await p.keyboard.press("Escape");
    await menu("诊断中心");
    await p.getByRole("button", { name: "选择节点" }).click();
    await wait("BE-10001");
    await p.getByRole("button", { name: "选择节点" }).click();
    await click("生成预览");
    await wait("本机预览");
    const bundle = p.waitForEvent("download");
    await click("下载 JSON");
    await bundle;
    await menu("SQL 编辑器");
    await click("示例查询");
    await p.locator(".query-tools button.primary").click();
    await wait("执行完成");
    const down = p.waitForEvent("download");
    await click("导出本次结果");
    await down;
    await menu("查询历史");
    await wait("activity");
    await menu("日志中心");
    await click("业务日志表");
    await click("检索");
    await wait("分钟分布");
    await menu("SQL 分析");
    await p
      .locator(".tabs")
      .getByRole("button", { name: /^运行中/ })
      .click();
    await p.getByRole("columnheader", { name: "当前内存" }).waitFor();
    await click("自选列与视图");
    await p.locator(".dialog").getByLabel("保存当前视图").fill("测试视图");
    await click("保存");
    await click("自选列与视图");
    await click("测试视图");
    await menu("集群管理");
    await click("接入集群");
    await p.getByLabel("集群名称", { exact: true }).fill("接入预览");
    await p.locator("summary").getByText("高级选项").click();
    await p.getByLabel("集群标识", { exact: true }).fill("preview_lab");
    await p
      .locator('.dialog input[placeholder="host:9030"]')
      .fill(`${labHost()}:9030`);
    await p.getByLabel("接入方式").selectOption("alias");
    await p
      .locator(".dialog label")
      .filter({ hasText: "监控凭据别名" })
      .locator("input")
      .fill("lab");
    await click("测试连接");
    await wait("连接成功");
    await p.keyboard.press("Escape");
    await p
      .locator(".el-message-box")
      .getByRole("button", { name: "确认", exact: true })
      .click();
    console.log(
      "PASS boards parameters inventory identity rules inspection diagnostic SQL export history business log views discovery",
    );
  }
  assert.deepEqual(errors, []);
  await p.locator(".account-trigger").click();
  await p.click('[title="退出登录"]');
} finally {
  if (errors.length) console.log(errors.slice(-12));
  if (process.env.CAPTURE) await p.screenshot({ path: process.env.CAPTURE });
  await b.close();
}
