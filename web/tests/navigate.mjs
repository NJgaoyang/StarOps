// 通过实际的分组导航跳转，窄屏先打开菜单。
export async function navigate(page, title) {
  const item = page.locator('nav button[title="' + title + '"]');
  await item.waitFor({ state: "attached" });
  if (!(await item.isVisible()))
    await page.getByRole("button", { name: "菜单", exact: true }).click();
  await item.click();
}
