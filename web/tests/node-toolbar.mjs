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
page.on("pageerror", (e) => errors.push(e.message));
const panel = page
  .locator(".panel")
  .filter({ has: page.locator(".node-toolbar") });
const bar = page.locator(".node-toolbar");
const button = (name) => bar.getByRole("button", { name, exact: true });
const search = bar.getByRole("searchbox");
const snapshot = async (name) => {
  if (process.env.SHOTS)
    await panel.screenshot({ path: process.env.SHOTS + "/" + name + ".png" });
};
const query = async (action) => {
  const resp = page.waitForResponse((res) =>
    new URL(res.url()).pathname.endsWith("/nodes"),
  );
  await action();
  const r = await resp;
  assert(r.ok());
  const result = await r.json();
  await page.waitForFunction(
    (n) => document.querySelectorAll(".workspace tbody tr").length === n,
    result.items.length,
  );
  return { params: new URL(r.url()).searchParams, items: result.items };
};
try {
  await page.goto(origin);
  await page.fill("[autocomplete=username]", "admin");
  await page.fill("[autocomplete=current-password]", "123456");
  await page.click("button.primary");
  await page.locator('nav button[title="节点管理"]').waitFor();
  const initial = await query(() => navigate(page, "节点管理"));
  await bar.waitFor();
  for (const width of [1920, 1440, 1366, 1280, 1180, 1024, 768, 390]) {
    await page.setViewportSize({ width, height: 911 });
    const pos = await bar.evaluate((b) => {
      const rect = b.getBoundingClientRect();
      const boxes = Array.from(b.querySelectorAll("button,input")).map((el) =>
        el.getBoundingClientRect(),
      );
      return {
        overflow: boxes.some(
          (el) => el.right > rect.right + 1 || el.left < rect.left - 1,
        ),
        centers: boxes.map((el) => Math.round(el.y + el.height / 2)),
        height: rect.height,
      };
    });
    console.log(width, pos.height, pos.centers.join(","));
    if ([1920, 1280, 390].includes(width)) await snapshot("node-" + width);
    assert(!pos.overflow);
    if (width >= 1180)
      assert(Math.max(...pos.centers) - Math.min(...pos.centers) <= 1);
  }
  await page.setViewportSize({ width: 1920, height: 911 });
  assert.doesNotMatch(await panel.innerText(), /cpuPct|memPct|diskPct/);
  const cells = await panel.locator("tbody tr").evaluateAll((rows) =>
    rows.map((row) =>
      Array.from(row.querySelectorAll("td"))
        .slice(1, 3)
        .map((cell) => cell.innerText.trim()),
    ),
  );
  for (const [i, n] of initial.items.entries()) {
    assert(n.displayAddress);
    assert.deepEqual(cells[i], [n.kind, n.displayAddress]);
    if (/^([0-9]+[.]){3}[0-9]+$/.test(n.host))
      assert.equal(n.host, n.displayAddress);
  }
  console.log("节点类型及地址", cells);
  await search.fill(initial.items[0].displayAddress);
  const ips = await query(() => search.press("Enter"));
  assert(ips.items.some((n) => n.id === initial.items[0].id));
  await query(() => button("重置").click());
  const fe = await query(() => button("FE").click());
  assert(fe.items.length && fe.items.every((n) => n.kind === "FE"));
  const be = await query(() => button("BE").click());
  assert(be.items.length && be.items.every((n) => n.kind === "BE"));
  await search.fill(be.items[0].host);
  const found = await query(() => search.press("Enter"));
  assert.equal(found.params.get("q"), be.items[0].host);
  assert.equal(found.params.get("kind"), "BE");
  await search.fill("toolbar-no-match");
  assert.equal((await query(() => button("查询").click())).items.length, 0);
  await query(() => button("预警").click());
  const reset = await query(() => button("重置").click());
  for (const name of ["q", "kind", "resourceWarning"])
    assert(!reset.params.has(name));
  assert.equal(await search.inputValue(), "");
  assert.equal(await button("全部节点").getAttribute("aria-pressed"), "true");
  assert.equal(reset.items.length, initial.items.length);
  await query(() => button("预警").click());
  await snapshot("warning");
  await query(() => button("重置").click());
  await panel.locator("tbody input").first().check();
  assert(await button("批量 SSH").isEnabled());
  await query(() => button("重置").click());
  assert(await button("批量 SSH").isDisabled());
  await button("自选列").click();
  const columns = page.locator(".dialog");
  await columns.getByLabel("磁盘", { exact: true }).uncheck();
  assert.equal(
    await panel.getByRole("columnheader", { name: "磁盘" }).count(),
    1,
  );
  await columns.getByText("保存", { exact: true }).click();
  assert.equal(
    await panel.getByRole("columnheader", { name: "磁盘" }).count(),
    0,
  );
  await button("自选列").click();
  await columns.getByText("恢复默认").click();
  await columns.getByText("保存", { exact: true }).click();
  await panel.getByRole("columnheader", { name: "磁盘" }).waitFor();
  await search.click();
  await columns.waitFor({ state: "hidden" });
  assert.deepEqual(errors, []);
  console.log("PASS 搜索、回车、FE/BE、预警、重置、清除勾选、批量按钮和自选列");
} finally {
  await browser.close();
}
