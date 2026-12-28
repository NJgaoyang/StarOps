import { navigate } from "./navigate.mjs";
import { chromium } from "playwright";
import { pass, origin } from "../../tests/api.mjs";
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
try {
  let errors = [];
  const page = await browser.newPage({
    viewport: { width: 1440, height: 920 },
  });
  page.setDefaultTimeout(6000);
  page.on("pageerror", (e) => errors.push(e.message));
  page.on("response", (r) => {
    if (r.status() >= 400 && !r.url().endsWith("/me"))
      errors.push(r.status() + " " + r.url().split("?")[0]);
  });
  page.on("pageerror", (e) => console.log("ERROR", e.message.slice(0, 180)));
  page.on("response", (r) => {
    if (r.status() >= 400)
      console.log("HTTP", r.status(), r.url().split("?")[0]);
  });
  page.on("console", (m) => {
    if (m.type() === "warning") console.log("WARN", m.text().slice(0, 150));
  });
  await page.goto(origin);
  await page.waitForSelector("input[autocomplete=username]");
  const shot = async (name) =>
    page.screenshot({ path: "../build/" + name + ".png" });
  await shot("login");
  await page.fill("input[autocomplete=username]", "admin");
  await page.fill(
    "input[autocomplete=current-password]",
    process.env.STAROPS_TEST_PASSWORD ?? "123456",
  );
  await page.click(".primary");
  await page.waitForSelector(".workspace .kpi");
  await page.waitForTimeout(750);
  await shot("overview");
  let pages = await page.locator("nav button span").allTextContents();
  for (let name of pages.slice(1)) {
    await navigate(page, name);
    await page.waitForTimeout(420);
    let text = await page.locator(".workspace").innerText();
    console.log(name, text.length, text.substring(0, 60).replaceAll("\n", "|"));
    if (["节点管理", "SQL 分析", "性能监控", "集群管理"].includes(name))
      await shot(name);
    if (
      process.argv[2] === "mock" &&
      [
        "节点管理",
        "SQL 分析",
        "运维任务",
        "告警中心",
        "健康巡检",
        "操作审计",
        "数据导入",
        "物化视图",
      ].includes(name)
    ) {
      let el = page.locator(".actions button").first();
      if (await el.count()) {
        await el.click();
        await page.waitForSelector(".dialog");
        await page.waitForTimeout(300);
        console.log(
          "modal",
          (await page.locator(".dialog").innerText())
            .slice(0, 65)
            .replaceAll("\n", "|"),
        );
        if (name === "SQL 分析") {
          await page.getByText("执行分析", { exact: true }).click();
          await page.waitForTimeout(300);
          await shot("sql");
        }
        await page.keyboard.press("Escape");
      }
    }
  }
  if (errors.length) throw Error(errors.join(","));
  console.log("UI passed", pages.length);
} finally {
  await browser.close();
}
