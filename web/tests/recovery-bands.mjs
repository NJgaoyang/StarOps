// Standalone chart test. No cluster credentials or live requests.
import assert from "node:assert/strict";
import { chromium } from "playwright";
import { createServer } from "vite";
import { fileURLToPath } from "node:url";
const server = await createServer({
  plugins: [
    {
      name: "chart-fixture",
      resolveId(id) {
        if (id === "/chart-vue.js") return id;
      },
      load(id) {
        if (id === "/chart-vue.js") return 'export * from "vue";';
      },
    },
  ],
  root: fileURLToPath(new URL("../", import.meta.url)),
  server: { host: "127.0.0.1", port: 0 },
});
await server.listen();
let browser;
try {
  browser = await chromium.launch({
    executablePath: process.env.CHROME_BIN,
    args: ["--no-sandbox"],
  });
  const p = await browser.newPage({ viewport: { width: 900, height: 360 } });
  const errors = [];
  p.on("pageerror", (e) => errors.push(e.message));
  await p.route("**/chart-test", (r) =>
    r.fulfill({
      contentType: "text/html",
      body: '<!doctype html><meta charset="UTF-8"><style>.chart{height:270px} body{background:white}</style><div id="app"></div>',
    }),
  );
  await p.goto(server.resolvedUrls.local[0] + "chart-test");
  await p.evaluate(async () => {
    const { createApp, h, shallowRef } = await import("/chart-vue.js");
    const { default: Chart } = await import("/src/Chart.vue");
    const data = shallowRef();
    window.paintBands = (clear = false) => {
      data.value = {
        metric: "read_qps",
        unit: "query/s",
        stepSec: 15,
        points: [0, 1, 2, 3, 4, 5, 6].map((i) => ({
          at: new Date(1767225600000 + 15000 * i).toISOString(),
          ...(!clear && i === 1
            ? { interrupted: true, reason: "采集请求超时" }
            : !clear && i === 3
              ? { recoveredGap: true, reason: "采集连接异常" }
              : { value: 0 }),
        })),
      };
    };
    window.paintBands();
    createApp({
      render: () => h(Chart, { data: data.value, color: "#1765ce" }),
    }).mount("#app");
  });
  await p.waitForSelector("canvas", { timeout: 10000 });
  const sample = () =>
    p.evaluate(() => {
      const c = document.querySelector("canvas"),
        ctx = c.getContext("2d");
      return [1, 3, 5].map((i) =>
        Array.from(
          ctx.getImageData(55 + ((c.width - 77) * i) / 6, 48, 1, 1).data,
        ),
      );
    });
  const [red, orange, plain] = await sample();
  assert(red[0] > red[1] + 90 && red[3] > 20, JSON.stringify(red));
  assert(orange[1] > orange[2] + 60 && orange[3] > 20, JSON.stringify(orange));
  assert.equal(plain[3], 0);
  assert.equal(await p.locator(".trend-key strong").count(), 2);
  await p.evaluate(() => window.paintBands(true));
  await p.waitForSelector(".trend-key", { state: "detached", timeout: 3000 });
  assert((await sample()).every((rgba) => rgba[3] === 0));
  assert.deepEqual(errors, []);
  console.log(
    "通过：中断红色、恢复缺失橙色、完整零值无底色，补齐后自动清除色带和图例",
  );
} finally {
  await browser?.close();
  await server.close();
}
