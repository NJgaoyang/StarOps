import { chromium } from "playwright";
import { origin } from "../../tests/api.mjs";
import { navigate } from "./navigate.mjs";
import { preview } from "./preview.mjs";
import assert from "node:assert/strict";
const b = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await b.newPage({ viewport: { width: 1440, height: 900 } });
p.setDefaultTimeout(9000);
const errors = [];
p.on("pageerror", (e) => errors.push(e.message));
const L = (s) => p.locator(s),
  press = (s) => p.keyboard.press(s);
const editor = L(".cm-content"),
  run = L(".query-tools button.primary");
const db = p.getByLabel("当前数据库", { exact: true });
const highlighted = () => L(".cm-content .cm-currentSql").allTextContents();
async function replace(text) {
  await editor.click();
  await press("Control+a");
  await p.keyboard.insertText(text);
}
async function execute(expected, button = false, status = 200) {
  const response = p.waitForResponse((r) => r.url().endsWith("/desk/run"));
  if (button) await run.click();
  else await press("Control+Enter");
  const res = await response;
  assert.equal(res.request().postDataJSON().sql, expected);
  const data = await res.json();
  assert.equal(res.status(), status, data.message);
  if (status === 200) {
    assert.equal(data.status, "SUCCESS", data.message);
    assert.equal(data.identity, "root");
    await L(".query-result")
      .getByText(/执行完成/)
      .waitFor();
  } else
    await L(".query-empty")
      .getByText(/仅允许/)
      .waitFor();
  return data;
}
try {
  await preview(p);
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill(
    "[autocomplete=current-password]",
    process.env.LAB_PASS || "123456",
  );
  await p.click("button.primary");
  await navigate(p, "SQL 编辑器");
  await L(".schema .database.current").waitFor();
  assert.equal(await db.inputValue(), "starops_workspace");
  assert.equal(await p.getByText("只读连接", { exact: true }).count(), 0);
  assert.doesNotMatch(
    await L(".query-footer").innerText(),
    /集群账号|仅 SELECT/,
  );
  const one = "SELECT COUNT(1) FROM activity;",
    two = "SELECT * FROM activity LIMIT 2;";
  await replace(one + "\n" + two);
  await press("Shift+Home");
  await run.getByText(/运行选中/).waitFor();
  assert.deepEqual(await highlighted(), []);
  const style = await editor.evaluate((el) => {
    const s = getComputedStyle(el.querySelector("span"), "::selection");
    return [s.backgroundColor, s.color];
  });
  assert.deepEqual(style, ["rgb(36, 75, 168)", "rgb(255, 255, 255)"]);
  const r = await execute(two);
  assert.equal(r.items.length, 2);
  if (process.env.SHOTS)
    await p.screenshot({
      path: process.env.SHOTS + "/selection.png",
      animations: "disabled",
    });
  await press("Control+Home");
  await press("Shift+End");
  const c = await execute(one, true);
  assert(Number(c.items[0].cells[0]) >= 2);
  console.log(
    "通过 接入账号、深色选区、选中快捷键和按钮、显式 LIMIT，activity 总行数",
    c.items[0].cells[0],
  );
  const middle = "SELECT 'a;b' AS sample;";
  const last = "SELECT 3";
  await replace([one, middle, last].join("\n"));
  assert.equal((await execute(last)).items[0].cells[0], "3");
  await press("ArrowUp");
  assert.deepEqual(await highlighted(), [middle]);
  assert.equal((await execute(middle, true)).items[0].cells[0], "a;b");
  await editor.focus();
  await press("Control+Home");
  await press("End");
  assert.equal((await execute(one)).items[0].cells[0], c.items[0].cells[0]);
  await replace("select 1; select 2");
  await press("Home");
  await press("ArrowRight");
  assert.deepEqual(await highlighted(), ["select 1;"]);
  await execute("select 1;");
  await press("End");
  assert.deepEqual(await highlighted(), ["select 2"]);
  await execute("select 2");
  await replace(one + "\n\n" + last);
  await press("ArrowUp");
  assert(await run.isDisabled());
  assert.deepEqual(await highlighted(), []);
  await replace(one + "\nSELECT *\nFROM activity\nLIMIT 2;");
  await press("ArrowUp");
  assert.deepEqual(await highlighted(), [
    "SELECT *",
    "FROM activity",
    "LIMIT 2;",
  ]);
  const multi = await execute("SELECT *\nFROM activity\nLIMIT 2;", true);
  assert.equal(multi.items.length, 2);
  if (process.env.SHOTS)
    await p.screenshot({
      path: process.env.SHOTS + "/cursor.png",
      animations: "disabled",
    });
  await L(".cm-line").first().click();
  assert.deepEqual(await highlighted(), [one]);
  await execute(one);
  await replace("select 1; select 2");
  await press("Control+a");
  await execute("select 1; select 2", false, 422);
  console.log(
    "通过 首、中、末条光标执行，行尾、同一行、引号内分号、空白行、多行 SQL 和跨语句选区",
  );
  if (origin === "http://127.0.0.1:18181") {
    const create = "CREATE TABLE ui_missing_1924.invalid_table (i INT)";
    const del = "DELETE FROM ui_missing_1924.invalid_table WHERE i=0";
    await replace(create);
    await execute(create, false, 422);
    await replace(one + "\n" + del);
    await press("Shift+Home");
    await execute(del, true, 422);
    console.log("通过 整段 CREATE 和选中 DELETE 均被后端拒绝");
  }
  const hints = p.waitForResponse((r) => r.url().includes("desk/hints?db=sys"));
  await db.selectOption("sys");
  assert.equal((await hints).status(), 200);
  await L(".schema .database.current")
    .getByText("sys", { exact: true })
    .waitFor();
  const sql = "select * from fe_locks limit 1";
  await replace(sql);
  assert((await execute(sql)).columns.includes("lock_object"));
  await p.reload();
  await L(".schema .database.current")
    .getByText("sys", { exact: true })
    .waitFor();
  await L(".schema .table-name").filter({ hasText: "fe_locks" }).waitFor();
  assert.equal(await db.inputValue(), "sys");
  console.log("通过 多语句拦截、切库、未限定表名查询及重载恢复");
  assert.deepEqual(errors, []);
  await L(".account-trigger").click();
  await p.getByTitle("退出登录").click();
} catch (e) {
  console.log(
    await L(".query-footer").allInnerTexts(),
    await editor.allInnerTexts(),
  );
  if (process.env.SHOTS)
    await p.screenshot({ path: process.env.SHOTS + "/selection-fail.png" });
  throw e;
} finally {
  await b.close();
}
