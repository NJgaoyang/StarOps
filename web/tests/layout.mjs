import { navigate } from "./navigate.mjs";
import { preview } from "./preview.mjs";
import { chromium } from "playwright";
import { origin } from "../../tests/api.mjs";
import assert from "node:assert/strict";
import { mkdirSync, writeFileSync } from "node:fs";
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const widths = (process.env.WIDTHS || "1920,1440,1280,1024,768,390")
  .split(",")
  .map(Number);
const dir = process.env.SHOTS,
  results = [],
  errors = [];
const page = await browser.newPage({
  hasTouch: !!process.env.TOUCH,
  viewport: { width: 1440, height: 900 },
});
await preview(page);
page.setDefaultTimeout(10000);
page.on("pageerror", (e) => errors.push(e.message));
page.on("response", (r) => {
  if (r.status() >= 400 && !r.url().endsWith("/me"))
    errors.push(r.status() + " " + new URL(r.url()).pathname);
});
async function inspect(i, n) {
  if (process.env.AXE_PATH) {
    if (!i) await page.addScriptTag({ path: process.env.AXE_PATH });
    const violations = await page.evaluate(async () => {
      const { violations } = await window.axe.run(document, {
        runOnly: {
          type: "tag",
          values: ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"],
        },
        resultTypes: ["violations"],
      });
      return violations.map(({ id, nodes }) => [
        id,
        nodes.length,
        nodes.slice(0, 3).map((node) => node.target.join(" ")),
      ]);
    });
    if (violations.length) errors.push([n, ...violations]);
  }
  for (const width of widths) {
    await page.setViewportSize({ width, height: width === 390 ? 844 : 900 });
    await page.waitForTimeout(90);
    const info = await page.evaluate(() => {
      const rect = (e) => e.getBoundingClientRect();
      const controls = Array.from(
        document.querySelectorAll(
          ".login input,.login button,.toolbar input,.toolbar select,.toolbar button,.workspace input,.workspace select,.workspace button,.workspace summary",
        ),
      ).filter(
        (e) =>
          rect(e).height &&
          rect(e).width &&
          rect(e).y < 650 &&
          !e.closest("tbody,.cards,.el-popper,.suggester,.schema-tree"),
      );
      const name = (e) =>
        (
          e.getAttribute("aria-label") ||
          e.getAttribute("title") ||
          e.placeholder ||
          e.innerText ||
          e.value ||
          e.className ||
          e.tagName
        )
          .trim()
          .slice(0, 9);
      const lines = {};
      const clipped = [],
        outside = [];
      for (const e of controls) {
        const r = rect(e);
        if (r.right > innerWidth + 1 || r.left < -1) outside.push(name(e));
        if (e.scrollWidth > e.clientWidth + 3 && !e.matches("input,summary"))
          clipped.push(name(e));
        if (e.matches("input[type=checkbox]")) continue;
        const key = Math.round((r.y + r.height / 2) / 5) * 5;
        (lines[key] ??= []).push(name(e));
      }
      const overflow = [
        ...document.querySelectorAll(
          ".panel,.workspace,.toolbar,.appbar,.workbench,.login",
        ),
      ]
        .filter((e) => e.scrollWidth > e.clientWidth + 3)
        .map((e) => e.className);
      const wrapped = Array.from(
        document.querySelectorAll(
          ".workspace .list-tools,.workspace .node-toolbar,.page-head .toolbar",
        ),
      )
        .filter((bar) => {
          const midpoints = [...bar.querySelectorAll("button,input,select")]
            .map(rect)
            .filter((r) => r.width > 0 && r.height > 0)
            .map((r) => r.y + r.height / 2);
          return (
            midpoints.length &&
            Math.max(...midpoints) - Math.min(...midpoints) > 8
          );
        })
        .map((e) => e.className);
      return {
        wrapped,
        lines,
        clipped,
        outside,
        overflow,
        body: document.documentElement.scrollWidth,
        header: document.querySelector(".appbar")?.offsetHeight,
        table: Math.round(
          document.querySelector(".workspace table")?.getBoundingClientRect()
            .y || 0,
        ),
      };
    });
    results.push({ i, n, width, ...info });
    if (info.body > width + 1)
      errors.push(n + " " + width + " body " + info.body);
    for (const key of [
      "overflow",
      "clipped",
      "outside",
      ...(width >= 1280 ? ["wrapped"] : []),
    ])
      if (info[key].length)
        errors.push(n + " " + width + " " + key + " " + info[key].join(","));
    if (
      dir &&
      (!process.env.CAPTURE ||
        process.env.CAPTURE.split(",").includes(String(width)))
    ) {
      mkdirSync(dir + "/" + width, { recursive: true });
      await page.screenshot({
        path: dir + "/" + width + "/" + i + ".png",
        animations: "disabled",
      });
    }
  }
  console.log(i, n, results.at(-widths.length).table);
  await page.setViewportSize({ width: 1440, height: 900 });
}
try {
  await page.goto(origin);
  await page.waitForSelector(".login input");
  await inspect(0, "登录");
  await page.fill("[autocomplete=username]", "admin");
  await page.fill(
    "[autocomplete=current-password]",
    process.env.LAB_PASS || "123456",
  );
  await page.click("button.primary");
  await page.locator(".kpi").first().waitFor();
  const names = await page
    .locator("nav button")
    .evaluateAll((a) => a.map((x) => x.title));
  assert.equal(names.length, 26);
  for (const [idx, n] of names.entries()) {
    if (
      process.env.PAGES &&
      !process.env.PAGES.split(",").includes(String(idx + 1))
    )
      continue;
    try {
      await navigate(page, n);
      await page
        .locator(
          '.workspace[aria-label="' +
            n +
            '"] .panel,.workspace[aria-label="' +
            n +
            '"] .workbench',
        )
        .first()
        .waitFor();
      await page.waitForTimeout(340);
      assert.equal(await page.title(), n + " · StarOps");
      assert.equal(
        await page.locator("nav [aria-current=page]").getAttribute("title"),
        n,
      );
      await inspect(idx + 1, n);
    } catch (e) {
      errors.push(n + " " + e.message.slice(0, 130));
      console.log("FAIL", n, e.message.slice(0, 130));
    }
  }
} finally {
  if (dir) mkdirSync(dir, { recursive: true });
  if (dir)
    writeFileSync(
      dir + "/results.json",
      JSON.stringify({ results, errors }, null, 2),
    );
  await browser.close();
}
assert.deepEqual(errors, []);
