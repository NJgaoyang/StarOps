import { preview } from "./preview.mjs";
import { navigate } from "./navigate.mjs";
import { chromium } from "playwright";
import { origin } from "../../tests/api.mjs";
import assert from "node:assert/strict";
const b = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await b.newPage({ viewport: { width: 1366, height: 768 } });
p.setDefaultTimeout(7000);
const issues = [];
p.on("pageerror", (e) => issues.push(e.message));
const L = (s) => p.locator(s),
  click = (t) => p.getByTitle(t, { exact: true }).click();
const sql = () => L(".cm-content").innerText();
const confirmClose = async (n, accept = true) => {
  await click("关闭查询 " + n);
  const box = L(".el-message-box");
  await box.waitFor();
  assert((await box.innerText()).includes("查询 " + n + "」"));
  await box
    .getByRole("button", { name: accept ? "确认" : "取消", exact: true })
    .click();
  await box.waitFor({ state: "hidden" });
};
try {
  await preview(p);
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill("[autocomplete=current-password]", "123456");
  await p.click("button.primary");
  await navigate(p, "SQL 编辑器");
  const tree = L(".schema"),
    field = tree.locator(".field").filter({ hasText: "event_time" });
  const find = tree.getByRole("searchbox");
  await tree.getByText("activity", { exact: true }).waitFor();
  await tree.getByText("ods", { exact: true }).waitFor();
  assert(
    (await tree.locator(".database.current").innerText()).includes(
      "starops_workspace",
    ),
  );
  const tip = p.locator("#schema-tip");
  const object = (name) =>
    tree
      .locator(".table-name")
      .filter({ has: p.getByText(name, { exact: true }) });
  const column = (name) =>
    tree.locator(".field").filter({ has: p.getByText(name, { exact: true }) });
  const hover = async (el, ...parts) => {
    await el.hover();
    await tip.waitFor();
    for (const part of parts)
      assert(
        (await tip.innerText()).includes(part),
        part + " missing from " + (await tip.innerText()),
      );
    const box = await tip.boundingBox();
    assert(
      box.x >= 0 &&
        box.y >= 0 &&
        box.x + box.width <= p.viewportSize().width &&
        box.y + box.height <= p.viewportSize().height,
    );
  };
  await hover(object("activity"), "starops_workspace.activity");
  await find.fill("事件时间");
  await hover(field.first(), "事件时间", "event_time", "datetime");
  await find.clear();
  const fixture = process.env.TIP_FIXTURE;
  if (fixture) {
    await hover(object(fixture), "订单明细测试表");
    await object(fixture).click();
    await hover(column("tip_owner"), "下单客户名称", "tip_owner");
    assert.equal(await tip.locator("small").count(), 0);
    await object(fixture).click();
    await find.fill("订单编号");
    await hover(column("tip_key"), "订单编号");
    await find.clear();
    const read = async (args) =>
      p.evaluate(
        async (par) => {
          const url =
            "/api/v1/clusters/" +
            location.hash.split("/")[2] +
            "/desk/catalog?" +
            new URLSearchParams(par);
          return (await (await fetch(url)).json()).items;
        },
        { catalog: "default_catalog", db: "starops_workspace", ...args },
      );
    assert(
      (await read({})).some(
        (t) => t.name === fixture && t.tableComment === "订单明细测试表",
      ),
    );
    assert(
      (await read({ table: fixture })).some(
        (t) => t.name === "tip_owner" && t.columnComment === "下单客户名称",
      ),
    );
    console.log("PASS 真实中文表注释和列注释，补全和库表目录两条路径");
  }
  await click("sys");
  const memory = object("fe_memory_usage");
  await hover(memory, "sys.fe_memory_usage", "前端节点内存使用情况");
  await memory.click();
  for (const [name, desc] of Object.entries({
    module_name: "模块名称",
    class_name: "类名",
    current_consumption: "当前内存占用",
    peak_consumption: "峰值内存占用",
    counter_info: "计数器信息",
  })) {
    await hover(column(name), name, desc, "释义");
  }
  await column("module_name").focus();
  await tip.getByText("模块名称", { exact: false }).first().waitFor();
  await p.keyboard.press("Escape");
  await tip.waitFor({ state: "hidden" });
  await column("module_name").blur();
  await hover(column("peak_consumption"), "峰值内存占用");
  if (process.env.SHOTS) {
    const rect = await memory.boundingBox();
    await p.screenshot({
      path: process.env.SHOTS + "/memory-tip.png",
      clip: { x: rect.x - 23, y: rect.y - 40, width: 530, height: 260 },
    });
  }
  await click("sys");
  await tip.waitFor({ state: "hidden" });
  console.log("PASS 完整表名、5 个系统字段中文释义、键盘焦点与中文检索");
  await find.fill("EVENT_TIME");
  await field.first().waitFor();
  await find.fill("missing_column_987");
  await tree.getByText("已加载的库表中无匹配项").waitFor();
  await find.clear();
  await tree.getByRole("button", { name: "activity", exact: true }).click();
  await click("新建查询");
  assert.equal(await L(".query-file .close-tab").count(), 2);
  await L(".cm-content").click();
  await p.keyboard.insertText("SELECT ");
  await field.first().click();
  await p.keyboard.insertText("\nFROM ");
  await click("插入表名 activity");
  const query = await sql();
  assert(query.includes("SELECT `event_time`\nFROM `activity`"));
  await p.keyboard.press("Control+Enter");
  await L(".query-result td").first().waitFor();
  const rows = await L(".query-result tbody").innerText();
  await p.mouse.move(0, 0);
  if (process.env.SHOTS)
    await L(".workbench").screenshot({
      path: process.env.SHOTS + "/editor-schema.png",
    });
  await click("ods");
  await p.waitForFunction(
    () =>
      ![...document.querySelectorAll(".schema .status")].some((e) =>
        e.textContent.includes("读取中"),
      ),
  );
  const other = tree
    .locator(".branches > div")
    .filter({ has: p.getByText("ods", { exact: true }) });
  assert.equal(await other.locator(".insert").count(), 0);
  assert(!(await other.innerText()).includes("失败"));
  await click("刷新库表");
  await tree.getByText("activity", { exact: true }).waitFor();
  await click("收起库表");
  await click("展开库表");
  await click("全屏");
  await tree.waitFor();
  await click("退出全屏");
  assert.equal(await sql(), query);
  console.log("PASS 库树搜索、字段与表名插入、执行、只浏览、刷新、折叠、全屏");
  await confirmClose(1, false);
  assert.equal(await L(".query-file").count(), 2);
  await confirmClose(1);
  assert.equal(await sql(), query);
  assert.equal(await L(".query-result tbody").innerText(), rows);
  assert.equal((await L(".chosen").innerText()).trim(), "查询 2");
  await click("新建查询");
  await p.keyboard.insertText("SELECT 3");
  await click("新建查询");
  await confirmClose(4);
  assert((await sql()).includes("SELECT 3"));
  await L(".query-file button").first().click();
  await confirmClose(3);
  assert.equal(await sql(), query);
  await confirmClose(2);
  for (const reload of [false, true]) {
    if (reload) await p.reload();
    await L(".schema .database.current").waitFor();
    await p.getByTitle("新建查询").waitFor();
    assert.equal(
      await L(
        ".query-file,.query-result,.cm-editor,.query-main .query-tools,.schema .insert",
      ).count(),
      0,
    );
  }
  if (process.env.SHOTS)
    await p.screenshot({ path: process.env.SHOTS + "/empty.png" });
  await click("新建查询");
  await L(".cm-placeholder").waitFor();
  assert.equal(await L(".query-file").count(), 1);
  assert.equal(await L(".query-result td").count(), 0);
  console.log(
    "PASS 取消关闭、关闭左右后台标签、当前标签、最后一个标签、草稿与结果对应",
  );
  await p.setViewportSize({ width: 390, height: 844 });
  await L(".schema-open").waitFor();
  for (let n = 0; n < 8; n++) await click("新建查询");
  await p.waitForFunction(
    () =>
      document.querySelector(".chosen").getBoundingClientRect().right <=
      document.querySelector("[title=新建查询]").getBoundingClientRect().left +
        1,
  );
  await click("展开库表");
  await click("插入表名 activity");
  await L(".schema-open").waitFor();
  assert((await sql()).includes("`activity`"));
  assert(await p.evaluate(() => document.body.scrollWidth <= innerWidth));
  await click("新建查询");
  assert.equal(await L(".query-file").count(), 10);
  assert.equal(await p.getByTitle("新建查询").count(), 0);
  await p.reload();
  await L(".cm-content").waitFor();
  assert.equal(await L(".query-file").count(), 10);
  await L(".query-file").nth(8).locator("button").first().click();
  assert((await sql()).includes("`activity`"));
  console.log("PASS 手机侧栏、横向滚动、10 标签上限、重载恢复");
  assert.deepEqual(issues, []);
  await p.locator(".account-trigger").click();
  await click("退出登录");
} catch (e) {
  if (process.env.SHOTS)
    await p.screenshot({ path: process.env.SHOTS + "/check-failed.png" });
  console.error(issues);
  throw e;
} finally {
  await b.close();
}
