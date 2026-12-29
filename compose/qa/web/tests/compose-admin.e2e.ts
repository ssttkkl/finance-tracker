import { test, expect } from "@playwright/test";
import { activeSession, installComposeApiFixtures, typeIntoComposeInput } from "./compose-fixtures";

test("工作区管理员无实例权限时从运维面板回到账本", async ({ page }) => {
  await installComposeApiFixtures(page, { initialSession: { ...activeSession, system_admin: false } });
  const requests: string[] = [];
  page.on("request", request => { if (request.url().includes("/api/v1/admin/")) requests.push(request.method()); });
  await page.goto("/admin");
  await expect(page).toHaveURL(/\/w\/workspace-1\/$/);
  await expect(page.locator('[id="ledger.screen"]').last()).toBeVisible();
  expect(requests).toEqual([]);
});

for (const hasWorkspace of [false, true]) {
  test(`系统管理员${hasWorkspace ? "有" : "没有"}工作区时在独立地址修改服务地址`, async ({ page }, info) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    const session = { ...activeSession, system_admin: true,
      ...(!hasWorkspace && { active_workspace_id: null, workspaces: [] }) };
    await installComposeApiFixtures(page, { initialSession: session });
    let address = { key: "assistant.address", type: "text", value: "", revision: 0, updated_by: "", updated_at_ms: 0 };
    const writes: unknown[] = [];
    await page.route("**/api/v1/admin/system-settings**", async route => {
      const req = route.request();
      if (req.method() === "GET") {
        return route.fulfill({ json: { group: "assistant", settings: [address], secret_writable: true } });
      }
      const body = req.postDataJSON();
      writes.push(body);
      address = { ...address, value: body.value, revision: address.revision + 1 };
      return route.fulfill({ json: address });
    });
    await page.goto("/admin");
    const field = '[id="admin-config.field.assistant.address"]';
    await typeIntoComposeInput(page, field, "https://model.invalid/v1");
    await expect.poll(() => writes).toEqual([expect.objectContaining({ expected_revision: 0, value: "https://model.invalid/v1" })]);
    await page.reload();
    await expect(page.locator(field).last()).toHaveText("https://model.invalid/v1");
    await expect(page).toHaveURL(/\/admin$/);
    await page.screenshot({path:info.outputPath("admin.png")});
  });
}
