import { navigate } from "./navigate.mjs";
import { preview } from "./preview.mjs";
import { chromium } from "playwright";
import { client, origin } from "../../tests/api.mjs";
import assert from "node:assert/strict";
const b = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await b.newPage({ viewport: { width: 1366, height: 768 } });
p.setDefaultTimeout(6000);
const admin = client(),
  viewer = client(),
  name = "ui_test_" + Date.now(),
  pass = crypto.randomUUID(),
  newPass = crypto.randomUUID(),
  changed = crypto.randomUUID();
const shot = async (n) => {
  if (process.env.SHOTS)
    await p.screenshot({ path: process.env.SHOTS + "/" + n + ".png" });
};
const button = (n, l = p) => l.getByRole("button", { name: n, exact: true }),
  click = (n, l = p) => button(n, l).click(),
  menu = (n) => navigate(p, n);
const wait = (t) => p.getByText(t, { exact: true }).first().waitFor();
const dialog = p.locator(".dialog"),
  row = p.locator(".users tbody tr").filter({ hasText: name }),
  errors = [];
const fillPwd = async (s) => {
  for (const input of await dialog.locator("input[type=password]").all())
    await input.fill(s);
};
const user = async () =>
  (await admin("/users?q=" + name)).items.find((u) => u.username === name);
const save = async () => {
  await click("预览变更");
  await wait("确认授权变更");
  await click("确认保存");
  await dialog.waitFor({ state: "hidden" });
};
p.on("pageerror", (e) => errors.push(e.message));
try {
  const session = await admin.login("123456");
  assert(!session.user.mustChange);
  const cluster = (await admin("/clusters")).items[0].id;
  await preview(p);
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill("[autocomplete=current-password]", "123456");
  await p.click("button.primary");
  const isolated = origin === "http://127.0.0.1:18181";
  if (isolated)
    assert.equal(
      (await admin("/clusters/" + cluster + "/nav")).cluster.environment,
      "MOCK",
    );
  else {
    await menu("集群管理");
    await button("查看节点").first().waitFor();
    await shot("onboard");
    await button("查看节点").first().click();
    await p.locator(".inventory .disk meter").first().waitFor();
    await shot("inventory");
  }
  await menu("用户与权限");
  await wait("当前账号");
  await click("新增用户");
  await dialog.getByLabel("登录账号").fill(name);
  await dialog.getByLabel("显示名称").fill("权限验证员");
  await fillPwd(pass);
  await click("创建并设置权限");
  await wait("只读监控");
  await click("清空");
  await dialog.getByLabel("节点管理 · 停止").check();
  for (const n of ["节点管理 · 查看", "运维任务 · 查看"])
    assert(await dialog.getByLabel(n).isChecked());
  await dialog.getByLabel("运维任务 · 查看").uncheck();
  assert(!(await dialog.getByLabel("节点管理 · 停止").isChecked()));
  await click("数据开发");
  assert(await button("预览变更").isDisabled());
  await dialog.getByLabel("范围值").fill("starops_workspace");
  await shot("grant");
  await click("预览变更");
  await wait("确认授权变更");
  await shot("diff");
  await click("返回修改");
  await click("只读监控");
  await save();
  await row.getByText("1 个集群").waitFor();
  const u = await user();
  assert(u.mustChange && u.authorizedClusters === 1);
  const endpoint = "/users/" + u.id,
    g = "/clusters/" + cluster + endpoint + "/grant";
  assert((await admin(g)).actions.includes("overview.view"));
  await admin("/users/" + session.user.id, null, "DELETE", 409);
  await admin(endpoint + "?version=1", null, "DELETE", 409);
  assert((await viewer.login(pass, name)).user.mustChange);
  await viewer("/auth/password", { oldPassword: pass, newPassword: newPass });
  const me = await viewer.login(newPass, name);
  assert(!me.user.mustChange);
  await viewer("/users", null, "GET", 403);
  await viewer("/clusters/" + cluster + "/settings", null, "GET", 403);
  const visible = (await viewer("/clusters")).items.find(
    (c) => c.id === cluster,
  );
  assert(
    visible &&
      !("seedAddresses" in visible) &&
      !("webMonitor" in visible) &&
      !("monitorTls" in visible),
  );
  await viewer("/desk/discovery", {}, "POST", 403);
  await viewer("/clusters/" + cluster, {}, "PUT", 403);
  console.log("PASS 只读账号无权预览或修改连接，入口与连接细节未返回");
  console.log(
    "PASS 新增、预设、权限依赖、范围、预览、首次改密、越权拒绝、自删和旧版本拦截",
  );
  await p.getByLabel("搜索用户").fill(name);
  await click("查询");
  await row.waitFor();
  await shot("users");
  await click("权限设置", row);
  await click("SQL 排障");
  await dialog.getByLabel("范围值").fill("starops_workspace");
  await save();
  await viewer("/me", null, "GET", 401);
  assert.deepEqual((await admin(g)).values, ["starops_workspace"]);
  await click("编辑", row);
  await dialog.getByLabel("显示名称").fill("测试用户");
  await click("保存修改");
  await row.getByText("测试用户", { exact: true }).waitFor();
  await click("停用", row);
  await click("确认", p.locator(".el-message-box"));
  await button("启用", row).waitFor();
  assert(!(await user()).enabled);
  await click("启用", row);
  await click("确认", p.locator(".el-message-box"));
  await button("停用", row).waitFor();
  await click("重置密码", row);
  await fillPwd(changed);
  await click("确认重置");
  await dialog.waitFor({ state: "hidden" });
  const second = client();
  assert((await second.login(changed, name)).user.mustChange);
  await click("删除", row);
  assert(await button("确认删除").isDisabled());
  await dialog.locator("input").fill(name);
  await click("确认删除");
  await row.waitFor({ state: "hidden" });
  assert(!(await user()));
  await second("/me", null, "GET", 401);
  if (!isolated) {
    await click("数据库身份");
    await wait("可见角色");
    await click("数据库授权");
    await p
      .locator(".dialog option[value=GRANT]")
      .first()
      .waitFor({ state: "attached" });
    assert.equal(
      await p.locator(".dialog select").nth(1).inputValue(),
      "GRANT",
    );
    await p.keyboard.press("Escape");
    console.log("PASS 数据库授权入口");
  }
  assert.deepEqual(errors, []);
  console.log("PASS 授权撤销会话、编辑、停用启用、重置密码、删除");
  await p.locator(".account-trigger").click();
  await p.locator("[title=退出登录]").click();
} catch (e) {
  console.log(errors);
  await shot("account-fail");
  throw e;
} finally {
  try {
    const u = await user();
    if (u) await admin("/users/" + u.id, null, "DELETE");
  } finally {
    await b.close();
  }
}
