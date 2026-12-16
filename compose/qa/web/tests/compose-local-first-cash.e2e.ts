import { test, expect } from "@playwright/test";
import { buildLedgerSnapshot, captureBrowserDiagnostics, clickStableComposeTarget, composeTargetBounds, installComposeApiFixtures, stableComposeBounds, typeIntoComposeInput } from "./compose-fixtures";

test("cash detail shows the record type next to the counterparty account", async ({ page }, info) => {
  const diagnostics = captureBrowserDiagnostics(page);
  const snapshot = buildLedgerSnapshot("workspace-1", [
    { transactionId: "11", entryId: "1101", occurredAt: "2026-10-01T02:00:00Z", amount: "-20", currency: "CNY",
      counterparty: "示例交易对方", note: "", counterpartyAccount: "wzh***@qq.com", counterpartyAccountAttrs: ["masked"] },
    { transactionId: "12", entryId: "1201", occurredAt: "2026-10-01T03:00:00Z", amount: "-10", currency: "CNY",
      counterparty: "无对方账户", note: "" },
  ]);
  await installComposeApiFixtures(page, { snapshot });
  await page.goto("/w/workspace-1/");
  await clickStableComposeTarget(page, page.locator('[id="ledger.record-cash-entry:1101"]:visible').last());
  const detail = page.locator('[id="cash.current.detail"]:visible').last();
  const panel = page.locator('[id="ledger.record-panel"]:visible').last();
  await expect(detail.getByText("对方账户", { exact: true })).toBeVisible();
  expect((await composeTargetBounds(page, panel)).y).toBeCloseTo(0, 0);
  await expect(detail.getByText("wzh***@qq.com（已隐藏部分信息）", { exact: true })).toBeVisible();
  await expect(detail.getByText("账号信息", { exact: true })).toHaveCount(0);
  await expect(detail.getByText("账号记录类型", { exact: true })).toHaveCount(0);
  await page.screenshot({ path: info.outputPath("counterparty-account.png") });
  await clickStableComposeTarget(page, page.locator('[id="cash.current.edit"]:visible').last());
  await expect(detail.getByRole("textbox", { name: "账号记录类型", exact: true })).toBeVisible();
  expect((await composeTargetBounds(page, panel)).y).toBeCloseTo(0, 0);
  await page.screenshot({ path: info.outputPath("cash-detail-editor-compact.png") });
  await clickStableComposeTarget(page, page.locator('[id="cash.entry.cancel"]:visible').last());
  await expect(detail.getByText("wzh***@qq.com（已隐藏部分信息）", { exact: true })).toBeVisible();
  await clickStableComposeTarget(page, page.locator('[id="ledger.record-panel.close"]:visible').last());
  await clickStableComposeTarget(page, page.locator('[id="ledger.record-cash-entry:1201"]:visible').last());
  await expect(detail).toContainText("无对方账户");
  await expect(detail.getByText("对方账户", { exact: true })).toHaveCount(0);
  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
});

test("cash creation uses one group and keeps both forms when switching", async ({ page }, info) => {
  const diagnostics = captureBrowserDiagnostics(page);
  await installComposeApiFixtures(page);
  await page.goto("/w/workspace-1/");
  const click = (id: string) => clickStableComposeTarget(page, page.locator(`[id="${id}"]:visible`).last());
  await click("ledger.actions-fab");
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
  await expect(form.getByRole("textbox", { name: "账号记录类型", exact: true })).toBeVisible();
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
  await installComposeApiFixtures(page);
  await page.goto("/w/workspace-1/");
  const toolbarTitle = page.locator('[id="destination.top-bar-title"]:visible').last();
  await expect(toolbarTitle).toBeVisible();
  const toolbarBounds = (await composeTargetBounds(page, toolbarTitle));
  await clickStableComposeTarget(page, page.locator('[id="ledger.actions-fab"]:visible').last());
  await clickStableComposeTarget(page, page.locator('[id="ledger.add"]:visible').last());
  const panel = page.locator('[id="ledger.record-panel"]:visible').last();
  await expect(panel).toBeVisible();
  expect((await composeTargetBounds(page, panel)).y).toBeCloseTo(16, 0);
  expect((await composeTargetBounds(page, page.locator('[id="cash.create.currency"]'))).width).toBeCloseTo(112, 0);
  await page.screenshot({ path: info.outputPath("cash-creation-toolbar-wide.png") });
  await page.mouse.click(toolbarBounds.x + toolbarBounds.width / 2, toolbarBounds.y + toolbarBounds.height / 2);
  await expect(panel).toHaveCount(0);
  await expect(toolbarTitle).toBeVisible();

  await clickStableComposeTarget(page, page.locator('[id="ledger.record-cash-entry:2001"]:visible').last());
  const detail = page.locator('[id="cash.current.detail"]:visible').last();
  await expect(detail).toContainText("拿铁");
  expect((await composeTargetBounds(page, panel)).y).toBeCloseTo(16, 0);
  await page.screenshot({ path: info.outputPath("cash-detail-toolbar-wide.png") });
  await clickStableComposeTarget(page, page.locator('[id="cash.current.edit"]:visible').last());
  await expect(page.getByRole("textbox", { name: "账号记录类型", exact: true })).toBeVisible();
  expect((await composeTargetBounds(page, panel)).y).toBeCloseTo(16, 0);
  await clickStableComposeTarget(page, page.locator('[id="cash.entry.cancel"]:visible').last());
  await expect(detail).toContainText("拿铁");
  await page.mouse.click(toolbarBounds.x + toolbarBounds.width / 2, toolbarBounds.y + toolbarBounds.height / 2);
  await expect(panel).toHaveCount(0);
  await expect(toolbarTitle).toBeVisible();
});

test("cash creation opens one picker for the date and time", async ({ page }, info) => {
  const diagnostics = captureBrowserDiagnostics(page);
  await page.clock.setFixedTime(new Date("2026-10-01T16:42:00Z"));
  await installComposeApiFixtures(page);
  await page.goto("/w/workspace-1/");
  const byId = (id: string) => page.locator(`[id="${id}"]:visible`).last();
  const click = (id: string) => clickStableComposeTarget(page, byId(id));
  await click("ledger.actions-fab");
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
  await expect(timePicker).toBeVisible();
  await page.screenshot({ path: info.outputPath("cash-creation-date-time-picker.png") });
  const selectDateAndTime = async () => {
    await clickStableComposeTarget(page, datePicker.getByRole("button", { name: new RegExp(`月${day}日`) }));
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

test("local ledger renders the committed snapshot expense and opens its detail", async ({ page }) => {
  const diagnostics = captureBrowserDiagnostics(page);
  const workerQueries: string[] = [];
  await page.exposeFunction("observeLedgerQuery", (mode: string) => workerQueries.push(mode));
  await page.addInitScript(() => {
    const post = Worker.prototype.postMessage;
    Worker.prototype.postMessage = function (message, transfer) {
      if (message.operation === "readLedgerPage") void (window as any).observeLedgerQuery(JSON.parse(message.payload.query).mode ?? "page");
      return post.call(this, message, transfer ?? []);
    };
  });
  await installComposeApiFixtures(page);
  await page.goto("/w/workspace-1/");
  await expect(page.locator('[id="ledger.screen"]:visible').last()).toBeVisible();
  const row = page.locator('[id="ledger.record-cash-entry:2001"]:visible').last();
  await expect(row).toBeVisible();
  await expect(row).toContainText("咖啡店");
  await expect(row).toContainText("-28.5 CNY");
  await clickStableComposeTarget(page, row);
  const detail = page.locator('[id="cash.current.detail"]:visible').last();
  await expect(detail).toBeVisible();
  await expect(detail).toContainText("拿铁");
  expect(workerQueries).toEqual(expect.arrayContaining(["page", "record"]));
  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
});

test("local ledger retains rows when a Worker fails and retries the filter without the API", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 1100 });
  const snapshot = buildLedgerSnapshot("workspace-1", [
    { transactionId: "11", entryId: "1101", occurredAt: null, amount: null, currency: null,
      counterparty: "待补充的账单", note: "待核对金额与日期", state: "draft",
      issues: [{ code: "amount_unreadable", field_path: "amount" }] },
    { transactionId: "13", entryId: "1301", occurredAt: "2026-10-01T02:00:00Z", amount: "-20.00", currency: "CNY",
      counterparty: "已确认消费", note: "已核对的消费" },
  ]);
  await installComposeApiFixtures(page, { snapshot });
  await page.goto("/w/workspace-1/");
  await expect(page.locator('[id="ledger.screen"]:visible').last()).toBeVisible();
  const pending = page.locator('[id="ledger.record-cash-entry:1101"]:visible').last();
  await expect(pending).toBeVisible();
  const confirmed = page.locator('[id="ledger.record-cash-entry:1301"]:visible').last();
  await expect(confirmed).toBeVisible();
  const selection = page.locator('[id="ledger.record-checkbox-cash-entry:1301"]:visible').last();
  await expect(selection).toBeEnabled();
  const ledgerWorker = page.workers().find(worker => new URL(worker.url()).hash === "#cash-ledger");
  expect(ledgerWorker).toBeDefined();
  await ledgerWorker!.evaluate(() => { self.onmessage = () => undefined; });
  const requests: string[] = [];
  await page.route("**/api/**", route => {
    requests.push(new URL(route.request().url()).pathname);
    return route.abort("failed");
  });
  await clickStableComposeTarget(page, page.locator('[id="ledger.filter.pending"]:visible').last());
  const retry = page.locator('[id="ledger.retry"]:visible').last();
  await clickStableComposeTarget(page, selection);
  await expect(page.locator('[id="ledger.selected-count"]:visible')).toHaveCount(0);
  await expect(retry).toHaveCount(0);
  await ledgerWorker!.evaluate(() => {
    setTimeout(() => { throw new Error("synthetic ledger Worker crash"); }, 0);
  });
  await expect(retry).toBeVisible();
  await expect(confirmed).toBeVisible();
  await expect(pending).toBeVisible();
  await clickStableComposeTarget(page, retry);
  await expect(retry).toHaveCount(0);
  await expect(confirmed).toHaveCount(0);
  await expect(pending).toBeVisible();
  expect(requests).toEqual([]);
});

test("ledger Worker rebuilds the same large capture while the browser is offline", async ({ page, context }) => {
  const count = 3_000;
  const workspace = "worker-ledger";
  const ledgerSeq = "9007199254740993";
  const snapshot = buildLedgerSnapshot(workspace, Array.from({ length: count }, (_, index) => ({
    transactionId: String(index + 1), entryId: String(index + 10001), occurredAt: "2026-09-30T18:30:00Z",
    amount: "-10.0001", currency: "CNY", counterparty: "合成商户", note: "合成流水",
  })));
  snapshot.ledger_seq = ledgerSeq;
  await page.goto("/health");
  const moduleUrl = "/cash-import-worker/client.mjs";
  await page.evaluate(async ({ moduleUrl, workspace, snapshot }) => {
    const { createCashLedgerClient } = await import(moduleUrl);
    const client = createCashLedgerClient();
    const query = JSON.stringify({ workspace, filters: {}, zone: "Asia/Shanghai", start: 0, limit: 20 });
    try {
      const response = await client.page(query, JSON.stringify(snapshot)).result;
      if (!response.payload.includes('"total_count":3000')) throw new Error("Missing the complete local ledger count");
    } finally { client.close(); }
  }, { moduleUrl, workspace, snapshot });
  await context.setOffline(true);
  const result = await page.evaluate(async ({ moduleUrl, workspace, snapshot, ledgerSeq }) => {
    const { createCashLedgerClient } = await import(moduleUrl);
    const client = createCashLedgerClient();
    const filters = { counterparty: "合成商户" };
    const query = (start: number, version?: string) =>
      JSON.stringify({ workspace, filters, zone: "Asia/Shanghai", start, expectedSeq: version, limit: 20 });
    const snapshotText = JSON.stringify(snapshot);
    let frames = 0;
    let active = true;
    const recordFrame = () => {
      if (!active) return;
      frames++;
      requestAnimationFrame(recordFrame);
    };
    requestAnimationFrame(recordFrame);
    try {
      const started = performance.now();
      const first = (await client.page(query(0), snapshotText).result).payload;
      const firstPageMs = performance.now() - started;
      const firstPageFrames = frames;
      const paging = performance.now();
      const second = (await client.page(query(20, ledgerSeq)).result).payload;
      const nextPageMs = performance.now() - paging;
      const stale = (await client.page(query(20, "9007199254740992")).result).payload;
      const parsed = JSON.parse(first);
      return { exactVersion: first.includes(ledgerSeq), count: parsed.total_count, month: parsed.monthly_summaries[0]?.month,
        rows: JSON.parse(second).items.length, stale: JSON.parse(stale).code, firstPageMs, nextPageMs, firstPageFrames };
    } finally { active = false; client.close(); }
  }, { moduleUrl, workspace, snapshot, ledgerSeq });
  expect(result).toMatchObject({ exactVersion: true, count, month: "2026-10", rows: 20, stale: "read_snapshot_changed" });
  expect(result.firstPageFrames).toBeGreaterThan(0);
  console.log("Offline ledger Worker timing", result.firstPageMs, result.nextPageMs, result.firstPageFrames);
});

test("the first ledger Worker failure offers a local retry instead of an empty ledger", async ({ page }, info) => {
  await page.addInitScript(() => {
    const BrowserWorker = globalThis.Worker;
    let failFirstLedger = true;
    globalThis.Worker = class extends BrowserWorker {
      constructor(url, options) {
        super(url, options);
        if (!failFirstLedger || new URL(url, location.href).hash !== "#cash-ledger") return;
        const post = this.postMessage.bind(this);
        this.postMessage = (message, transfer) => {
          const query = JSON.parse(message.payload.query);
          if (failFirstLedger && !query.mode) {
            failFirstLedger = false;
            this.dispatchEvent(new ErrorEvent("error"));
          } else {
            post(message, transfer ?? []);
          }
        };
      }
    };
  });
  await installComposeApiFixtures(page);
  await page.goto("/w/workspace-1/");
  const retry = page.locator('[id="ledger.retry"]:visible').last();
  await expect(retry).toBeVisible();
  await expect(page.locator('[id="ledger.empty"]:visible')).toHaveCount(0);
  await page.screenshot({ path: info.outputPath("ledger-first-worker-failure.png") });
  await clickStableComposeTarget(page, retry);
  await expect(page.locator('[id="ledger.record-cash-entry:2001"]:visible').last()).toBeVisible();
  await expect(retry).toHaveCount(0);
});
