import { readdirSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { origin } from "../../tests/api.mjs";

// 保留测试站点的原始导航响应。动态模块也会引用入口，必须只实例化一次。
export async function preview(page) {
  if (!process.env.PREVIEW && !process.env.LOCAL_STATIC) return;
  const dist = fileURLToPath(new URL("../dist/assets/", import.meta.url));
  const assets = readdirSync(dist);
  await page.route(origin + "/assets/*", (route) => {
    const name = new URL(route.request().url()).pathname.split("/").at(-1);
    if (assets.includes(name)) return route.fulfill({ path: dist + name });
    if (name.startsWith("index-")) {
      if (name.endsWith(".css"))
        return route.fulfill({
          path:
            dist +
            assets.find((n) => n.startsWith("index-") && n.endsWith(".css")),
        });
      const entry = assets.find(
        (n) => n.startsWith("index-") && n.endsWith(".js"),
      );
      return route.fulfill({
        contentType: "text/javascript",
        body: 'import "/assets/' + entry + '";',
      });
    }
    return route.continue();
  });
}
