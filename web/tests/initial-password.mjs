import { navigate } from "./navigate.mjs";
import { chromium } from "playwright";
import { randomInt, randomUUID } from "node:crypto";
import assert from "node:assert/strict";
import { origin, client } from "../../tests/api.mjs";
const name = "qa_init_" + randomUUID().slice(0, 12);
const first = String(randomInt(100000, 1000000)),
  changed = randomUUID().slice(0, 12);
const admin = client(),
  reader = client();
assert.equal(
  (await admin.login(process.env.STAROPS_TEST_PASSWORD ?? "123456")).user
    .mustChange,
  false,
);
const find = async () =>
  (await admin("/users?q=" + name)).items.find((v) => v.username === name);
const b = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const errors = [];
async function login(username, password) {
  const page = await b.newPage({ viewport: { width: 1366, height: 768 } });
  page.setDefaultTimeout(10000);
  page.on("pageerror", (e) => errors.push(e.message));
  await page.goto(origin);
  await page.fill("[autocomplete=username]", username);
  await page.fill("[autocomplete=current-password]", password);
  await page.click("button.primary");
  return page;
}
try {
  const p = await login("admin", process.env.STAROPS_TEST_PASSWORD ?? "123456");
  await navigate(p, "用户与权限");
  await p.getByRole("button", { name: "新增用户" }).click();
  const form = p.locator("#account-form");
  await form.getByLabel("登录账号").fill(name);
  await form.getByLabel("显示名称").fill("初始密码验证");
  const submit = p.locator("button[form=account-form]");
  const pass = form.locator("input[type=password]").first();
  const repeat = form.locator("input[type=password]").last();
  for (const [a, c, allowed] of [
    ["", "", false],
    [" ", " ", false],
    ["1", "2", false],
    ["1", "1", true],
    [first, first, true],
  ]) {
    await pass.fill(a);
    await repeat.fill(c);
    assert.equal(await submit.isEnabled(), allowed);
    if (allowed) assert(await form.evaluate((f) => f.checkValidity()));
  }
  const result = p.waitForResponse(
    (r) => r.request().method() === "POST" && r.url().endsWith("/users"),
  );
  await submit.click();
  assert((await result).ok());
  await form.waitFor({ state: "detached" });
  const u = await find();
  assert(u.mustChange && u.authorizedClusters === 0);
  console.log("通过 新增用户空白与重复输入校验、单字符表单、六位初始密码创建");
  assert((await reader.login(first, name)).user.mustChange);
  await reader("/clusters", undefined, "GET", 403);
  await reader(
    "/auth/password",
    { oldPassword: first, newPassword: "a".repeat(11) },
    "POST",
    400,
  );
  await admin(
    "/users/" + u.id + "/reset",
    { initialPassword: first, version: u.version },
    "POST",
    400,
  );
  const q = await login(name, first);
  const next = q.locator("[autocomplete=new-password]");
  await next.waitFor();
  assert.equal(await next.getAttribute("minlength"), "12");
  await q.locator("[autocomplete=current-password]").fill(first);
  await next.fill(changed);
  await q.getByRole("button", { name: "确认修改" }).click();
  await q.locator("[autocomplete=username]").waitFor();
  await reader("/me", undefined, "GET", 401);
  const session = client();
  assert.equal((await session.login(changed, name)).user.mustChange, false);
  await session(
    "/auth/password",
    { oldPassword: changed, newPassword: "short" },
    "POST",
    400,
  );
  await session(
    "/auth/password",
    { oldPassword: changed, newPassword: changed },
    "POST",
    400,
  );
  await session(
    "/auth/password",
    { oldPassword: changed, newPassword: "z".repeat(129) },
    "POST",
    400,
  );
  assert.deepEqual(errors, []);
  console.log(
    "通过 首次改密前访问拦截、12 位改密、会话撤销、重新登录、拒绝短密码及重复密码、管理员重置限制",
  );
} finally {
  await b.close();
  const u = await find();
  if (u) await admin("/users/" + u.id, undefined, "DELETE");
  assert.equal(await find(), undefined);
  console.log("临时账号已清理");
}
