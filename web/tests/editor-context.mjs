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
p.setDefaultTimeout(7500);
const errors = [];
p.on("pageerror", (e) => errors.push(e.message));
const L = (s) => p.locator(s),
  press = (s) => p.keyboard.press(s);
const editor = L(".cm-content");
async function shot(name) {
  if (process.env.SHOTS)
    await p.screenshot({
      path: process.env.SHOTS + "/" + name + ".png",
      animations: "disabled",
    });
}
async function replace(text) {
  await p.mouse.move(1, 1);
  await editor.click();
  await press("Control+a");
  await p.keyboard.insertText(text);
}
const option = (name) =>
  L(".cm-tooltip-autocomplete li").filter({
    has: p.getByText(name, { exact: true }),
  });
async function run(key = "Control+Enter") {
  const response = p.waitForResponse((r) => r.url().endsWith("/desk/run"));
  if (key) await press(key);
  else await L(".query-tools button.primary").click();
  const res = await response;
  const result = await res.json();
  assert.equal(result.status, "SUCCESS", result.message);
  await L(".query-result")
    .getByText(/执行完成/)
    .waitFor();
  return result;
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
  await L(".schema .database").first().waitFor();
  await replace("select * from sys");
  await p.keyboard.type(".");
  await option("fe_locks").waitFor();
  await option("fe_memory_usage").hover();
  await L(".cm-completionInfo .sql-fields")
    .getByText("module_name", { exact: true })
    .waitFor();
  await option("fe_locks").hover();
  await L(".cm-completionInfo .sql-fields")
    .getByText("锁类型", { exact: true })
    .waitFor();
  await shot("tables");
  await option("fe_locks").click();
  assert.equal(await editor.innerText(), "select * from sys.fe_locks");
  const locks = await run();
  assert(locks.columns.includes("lock_object"));
  console.log(
    "通过 sys. 表名补全，候选字段预览，系统锁查询，返回行数",
    locks.items.length,
  );
  await p.mouse.move(2, 2);
  const xy = await editor.evaluate((el) => {
    const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
    while (walker.nextNode()) {
      const n = walker.currentNode,
        i = n.textContent.indexOf("fe_locks");
      if (i < 0) continue;
      const r = document.createRange();
      r.setStart(n, i);
      r.setEnd(n, i + 8);
      const box = r.getBoundingClientRect();
      return [box.x + box.width / 2, box.y + box.height / 2];
    }
  });
  await p.mouse.move(...xy);
  await L(".sql-fields")
    .getByText("lock_type", { exact: true })
    .first()
    .waitFor();
  await shot("hover");
  await p.mouse.move(2, 2);
  await p.getByTitle("sys", { exact: true }).click();
  await L(".schema .table-name").filter({ hasText: "fe_locks" }).hover();
  await L("#schema-tip").getByText("lock_type", { exact: true }).waitFor();
  console.log("通过 SQL 表名与目录悬停");
  await p.mouse.move(2, 2);
  assert.equal(await p.getByText("只读连接", { exact: true }).count(), 0);
  assert.doesNotMatch(
    await L(".query-footer").innerText(),
    /集群账号|仅 SELECT/,
  );
  await L(".schema .database.current").waitFor();
  await p.getByTitle("收起库表").click();
  await replace("select count(1) from starops_workspace");
  await press(".");
  await option("activity").waitFor();
  await option("activity").click();
  const count = Number((await run(null)).items[0].cells[0]);
  assert(count > 0);
  console.log("activity 行数", count);
  await replace(
    "select a.event_time from starops_workspace.activity as a where a",
  );
  await press(".");
  await option("event_time").waitFor();
  await shot("fields");
  await option("event_time").click();
  await p.keyboard.type(" is not null");
  const r = await run();
  assert(r.items.length > 0 && r.items.length <= count);
  await shot("executed");
  console.log("通过收起目录、库表限定名、别名点号、实际查询、按钮与快捷键");
  await replace("select * from `sys`");
  await press(".");
  await option("fe_locks").waitFor();
  await press("Escape");
  await replace("select 'sys.");
  await p.waitForTimeout(350);
  assert.equal(await L(".cm-tooltip-autocomplete").count(), 0);
  await replace("select * from sys.fe_locks");
  await press(".");
  await option("lock_object").waitFor();
  assert.deepEqual(errors, []);
  console.log("通过反引号、字符串不提示、库.表.字段");
  await L(".account-trigger").click();
  await p.getByTitle("退出登录").click();
} catch (e) {
  console.log(
    errors,
    await L(".query-footer").allInnerTexts(),
    await L(".cm-content").allInnerTexts(),
  );
  if (!(await L(".config-fields").count())) await shot("fail");
  throw e;
} finally {
  await b.close();
}
