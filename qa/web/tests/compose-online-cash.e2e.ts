import { test, expect, type Page, type Locator } from "@playwright/test";
import { composeTargetBounds, captureBrowserDiagnostics, clickStableComposeTarget, openCashLedger, stableComposeBounds, typeIntoComposeInput } from "./compose-fixtures";

const coffee = {
  occurred_at: "2026-10-01T02:00:00Z", amount: "-28.50", currency: "CNY",
  counterparty: "咖啡店", note: "拿铁", record_type: "consumption" as const,
};

async function expectAccountTypeEditor(page: Page, panel: Locator) {
  const bounds = await stableComposeBounds(page, panel);
  await page.mouse.move(bounds.x + bounds.width / 2, bounds.y + bounds.height / 2);
  await page.mouse.wheel(0, 900);
  await expect(panel.getByRole("textbox", { name: "对方账号完整程度", exact: true })).toBeVisible();
}

test("cash detail shows the record type next to the counterparty account", async ({ page }, info) => {
  const diagnostics = captureBrowserDiagnostics(page);
  await openCashLedger(page, [
    { occurred_at: "2026-10-01T02:00:00Z", amount: "-20", currency: "CNY", record_type: "consumption",
      counterparty: "示例交易对方", note: "", counterparty_account: "wzh***@qq.com", counterparty_account_attrs: ["masked"] },
    { occurred_at: "2026-10-01T03:00:00Z", amount: "-10", currency: "CNY", record_type: "consumption",
      counterparty: "无对方账户", note: "" },
  ]);
  const row = (name: string) => page.locator('[id^="ledger.record-"]:visible').filter({ hasText: name }).last();
  await clickStableComposeTarget(page, row("示例交易对方"));
  const detail = page.locator('[id="cash.current.detail"]:visible').last();
  const panel = page.locator('[id="ledger.record-panel"]:visible').last();
  await expect(detail.getByText("对方账户", { exact: true })).toBeVisible();
  expect((await composeTargetBounds(page, panel)).y).toBeCloseTo(0, 0);
  await expect(detail.getByText("wzh***@qq.com（已隐藏部分信息）", { exact: true })).toBeVisible();
  await expect(detail.getByText("账号信息", { exact: true })).toHaveCount(0);
  await expect(detail.getByText("对方账号完整程度", { exact: true })).toHaveCount(0);
  await page.screenshot({ path: info.outputPath("counterparty-account.png") });
  await clickStableComposeTarget(page, page.locator('[id="cash.current.edit"]:visible').last());
  await expectAccountTypeEditor(page, panel);
  expect((await panel.boundingBox())!.y).toBeCloseTo(0, 0);
  await page.screenshot({ path: info.outputPath("cash-detail-editor-compact.png") });
  await clickStableComposeTarget(page, page.locator('[id="cash.entry.cancel"]:visible').last());
  await expect(detail.getByText("wzh***@qq.com（已隐藏部分信息）", { exact: true })).toBeVisible();
  await clickStableComposeTarget(page, page.locator('[id="ledger.record-panel.close"]:visible').last());
  await clickStableComposeTarget(page, row("无对方账户"));
  await expect(detail).toContainText("无对方账户");
  await expect(detail.getByText("对方账户", { exact: true })).toHaveCount(0);
  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
});

test("cash creation uses one group and keeps both forms when switching", async ({ page }, info) => {
  const diagnostics = captureBrowserDiagnostics(page);
  await openCashLedger(page, [coffee]);
  const click = (id: string) => clickStableComposeTarget(page, page.locator(`[id="${id}"]:visible`).last());
  await expect(page.locator('[id="ledger.add"]:visible').last()).toBeVisible();
  await click("ledger.add");
  await click("cash.create.direction-income");
  await click("cash.create.mode-transfer");
  await click("cash.create.cancel");
  await expect(page.locator('[id="cash.create.form"]:visible')).toHaveCount(0);
  await click("ledger.add");
  const panel = page.locator('[id="ledger.record-panel"]:visible').last();
  await expect(panel).toBeVisible();
  expect((await composeTargetBounds(page, panel)).y).toBeCloseTo(0, 0);
  const form = page.locator('[id="cash.create.form"]:visible').last();
  const group = form.locator('[id="cash.create.type-group"]');
  const expense = group.getByRole("radio", { name: "支出" });
  const income = group.getByRole("radio", { name: "收入" });
  const internalTransfer = group.getByRole("radio", { name: "内部转账" });
  const choices = group.getByRole("radio");
  await expect(choices).toHaveCount(3);
  await expect(expense).toBeChecked();
  await stableComposeBounds(page, group);
  const buttons = await choices.evaluateAll(elements => elements.map(element => {
    const { x, y, width } = element.getBoundingClientRect();
    return { id: element.id, x, y, width };
  }));
  const formBounds = (await composeTargetBounds(page, form));
  expect(buttons.map(button => button.id)).toEqual([
    "cash.create.direction-consumption",
    "cash.create.direction-income",
    "cash.create.mode-transfer",
  ]);
  const [first, middle, last] = buttons;
  expect(first.x).toBeCloseTo(formBounds.x, 0);
  expect(last.x + last.width).toBeCloseTo(formBounds.x + formBounds.width, 0);
  expect(Math.abs(first.width - middle.width)).toBeLessThanOrEqual(1);
  expect(Math.abs(middle.width - last.width)).toBeLessThanOrEqual(1);
  expect(first.y).toBe(middle.y);
  expect(middle.y).toBe(last.y);
  await expect(form.getByText("普通记账", { exact: true })).toHaveCount(0);
  for (const label of ["收支分类", "备注"]) {
    await expect(form.getByRole("textbox", { name: `${label}（可选）`, exact: true })).toBeVisible();
  }
  await page.mouse.move(180, 640);
  await page.mouse.wheel(0, 620);
  for (const label of ["交易对方", "对方账户"]) {
    await expect(form.getByRole("textbox", { name: `${label}（可选）`, exact: true })).toBeVisible();
  }
  await expect(form.getByRole("textbox", { name: "对方账号完整程度", exact: true })).toBeVisible();
  await page.mouse.wheel(0, -620);
  const ordinaryAmount = form.locator('[id="cash.create.amount"]');
  const transferAmount = form.locator('[id="cash.create.from-amount"]');
  expect((await composeTargetBounds(page, form.locator('[id="cash.create.currency"]'))).width).toBeCloseTo(112, 0);
  await typeIntoComposeInput(page, '[id="cash.create.amount"]', "15.80");
  await click("cash.create.direction-consumption");
  await page.keyboard.press("Tab");
  await page.keyboard.press("Space");
  await expect(income).toBeChecked();
  await expect(expense).not.toBeChecked();
  await expect(ordinaryAmount).toHaveText("15.80");
  await page.keyboard.press("ArrowRight");
  await expect(income).toBeChecked();
  await page.keyboard.press("Space");
  await expect(internalTransfer).toBeChecked();
  await expect(ordinaryAmount).toHaveCount(0);
  for (const id of ["from-currency", "to-currency"]) {
    expect((await composeTargetBounds(page, form.locator(`[id="cash.create.${id}"]`))).width).toBeCloseTo(112, 0);
  }
  await typeIntoComposeInput(page, '[id="cash.create.from-amount"]', "5.60");
  await page.mouse.move(180, 640);
  await page.mouse.wheel(0, 620);
  await expect(form.getByRole("textbox", { name: "备注（可选）", exact: true })).toBeVisible();
  await page.mouse.wheel(0, -620);
  await click("cash.create.direction-consumption");
  await expect(expense).toBeChecked();
  await expect(ordinaryAmount).toHaveText("15.80");
  await expect(transferAmount).toHaveCount(0);
  await page.screenshot({ path: info.outputPath("cash-creation-type-group.png") });
  await click("cash.create.mode-transfer");
  await expect(transferAmount).toHaveText("5.60");
  await page.keyboard.press("Escape");
  const continueEditing = page.getByRole("button", { name: "继续编辑", exact: true });
  await expect(continueEditing).toBeVisible();
  await clickStableComposeTarget(page, continueEditing);
  await expect(transferAmount).toHaveText("5.60");
  await page.keyboard.press("Escape");
  await clickStableComposeTarget(page, page.getByRole("button", { name: "放弃修改", exact: true }));
  await expect(panel).toHaveCount(0);
  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
});

test("wide cash panels overlay the toolbar and dismiss from their backdrop", async ({ page }, info) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await openCashLedger(page, [coffee]);
  const toolbarTitle = page.locator('[id="destination.top-bar-title"]:visible').last();
  await expect(toolbarTitle).toBeVisible();
  const toolbarBounds = (await composeTargetBounds(page, toolbarTitle));
  await expect(page.locator('[id="ledger.add"]:visible').last()).toBeVisible();
  await clickStableComposeTarget(page, page.locator('[id="ledger.add"]:visible').last());
  const panel = page.locator('[id="ledger.record-panel"]:visible').last();
  await expect(panel).toBeVisible();
  expect((await composeTargetBounds(page, panel)).y).toBeCloseTo(16, 0);
  expect((await composeTargetBounds(page, page.locator('[id="cash.create.currency"]'))).width).toBeCloseTo(112, 0);
  await page.screenshot({ path: info.outputPath("cash-creation-toolbar-wide.png") });
  await stableComposeBounds(page, panel);
  await page.mouse.click(toolbarBounds.x + toolbarBounds.width / 2, toolbarBounds.y + toolbarBounds.height / 2);
  await expect(panel).toHaveCount(0);
  await expect(toolbarTitle).toBeVisible();

  await clickStableComposeTarget(page, page.locator('[id^="ledger.record-"]:visible').filter({ hasText: "拿铁" }).last());
  const detail = page.locator('[id="cash.current.detail"]:visible').last();
  await expect(detail).toContainText("拿铁");
  expect((await composeTargetBounds(page, panel)).y).toBeCloseTo(16, 0);
  await page.screenshot({ path: info.outputPath("cash-detail-toolbar-wide.png") });
  await clickStableComposeTarget(page, page.locator('[id="cash.current.edit"]:visible').last());
  await expectAccountTypeEditor(page, panel);
  expect((await panel.boundingBox())!.y).toBeCloseTo(16, 0);
  await clickStableComposeTarget(page, page.locator('[id="cash.entry.cancel"]:visible').last());
  await expect(detail).toContainText("拿铁");
  await stableComposeBounds(page, panel);
  await page.mouse.click(toolbarBounds.x + toolbarBounds.width / 2, toolbarBounds.y + toolbarBounds.height / 2);
  await expect(panel).toHaveCount(0);
  await expect(toolbarTitle).toBeVisible();
});

test("cash creation opens one picker for the date and time", async ({ page }, info) => {
  const diagnostics = captureBrowserDiagnostics(page);
  await page.clock.setFixedTime(new Date("2026-10-01T16:42:00Z"));
  await openCashLedger(page, [coffee]);
  const byId = (id: string) => page.locator(`[id="${id}"]:visible`).last();
  const click = (id: string) => clickStableComposeTarget(page, byId(id));
  await expect(page.locator('[id="ledger.add"]:visible').last()).toBeVisible();
  await click("ledger.add");
  const field = byId("cash.create.occurred_at");
  await expect(field).toHaveAccessibleName("发生时间");
  await expect(byId("cash.create.form").getByRole("button", { name: "清除", exact: true })).toHaveCount(0);
  const original = await field.textContent();
  const day = original?.includes("15日") ? 16 : 15;
  await click("cash.create.occurred_at-open");
  const datePicker = byId("cash.create.occurred_at-date");
  const timePicker = byId("cash.create.occurred_at-time");
  await expect(datePicker).toBeVisible();
  await expect(timePicker).toHaveCount(0);
  await expect(byId("cash.create.occurred_at-edit-time")).toBeVisible();
  await page.screenshot({ path: info.outputPath("cash-creation-date-time-picker.png") });
  const selectDateAndTime = async () => {
    await clickStableComposeTarget(page, datePicker.getByRole("button", { name: new RegExp(`月${day}日`) }));
    await click("cash.create.occurred_at-edit-time");
    await expect(timePicker).toBeVisible();
    await typeIntoComposeInput(page, '[id="cash.create.occurred_at-time"] [aria-label="输入小时"]', "16", { replace: true });
  };
  await selectDateAndTime();
  await click("cash.create.occurred_at-cancel");
  await expect(datePicker).toHaveCount(0);
  await expect(field).toHaveText(original ?? "");
  await click("cash.create.occurred_at-open");
  await selectDateAndTime();
  await click("cash.create.occurred_at-confirm");
  await expect(datePicker).toHaveCount(0);
  await expect(field).toContainText(`${day}日 16:00`);
  await click("cash.create.occurred_at-open");
  const now = byId("cash.create.occurred_at-now");
  const cancel = byId("cash.create.occurred_at-cancel");
  await expect(now).toHaveText("现在");
  expect((await composeTargetBounds(page, now)).x).toBeLessThan((await composeTargetBounds(page, cancel)).x);
  await click("cash.create.occurred_at-now");
  await expect(datePicker).toContainText("2026年10月2日");
  await page.screenshot({ path: info.outputPath("cash-creation-date-time-now.png") });
  await click("cash.create.occurred_at-cancel");
  await expect(field).toContainText(`${day}日 16:00`);
  await click("cash.create.occurred_at-open");
  await click("cash.create.occurred_at-now");
  await click("cash.create.occurred_at-confirm");
  await expect(field).toContainText("2026年10月2日 00:42");
  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
});
