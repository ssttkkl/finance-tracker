import { expect, test, type Locator, type Page } from "@playwright/test";
import { composeTargetBounds, clickStableComposeTarget, stableComposeBounds } from "./compose-fixtures";

test("共享 Worker 支持取消并重建，不提供本地现金导入", async ({ page }) => {
  await page.goto("/");
  const result = await page.evaluate(async () => {
    const url = "/cash-import-worker/client.mjs";
    const client = await import(url);
    const first = client.packJsonRequest("first");
    first.cancel();
    const cancelled = await first.result.then(() => false, () => true);
    const response = await client.packJsonRequest("second").result;
    return { cancelled, body: await response.blob.text(), ledgerMethods: ["startPreview", "createSnapshotReader", "inspectSnapshot", "prepareSnapshot", "createCashLedgerClient"].filter(k => k in client) };
  });
  expect(result).toEqual({ cancelled: true, body: "second", ledgerMethods: [] });
});

async function waitForCanvasToSettle(page: import("@playwright/test").Page) {
  let previousFrame: Buffer | undefined;
  let stableFrames = 0;
  await expect.poll(async () => {
    const frame = await page.screenshot();
    stableFrames = previousFrame?.equals(frame) ? stableFrames + 1 : 0;
    previousFrame = frame;
    return stableFrames >= 3;
  }, { intervals: [100] }).toBe(true);
}

/**
 * Compose Web can drop the first canvas click while the file step is still settling.
 * Click "next" until the account step actually renders instead of assuming one click lands.
 */
async function openImportAccountStep(page: Page, next: Locator): Promise<Locator> {
  const review = page.locator('[id="cash.import.review"]:visible').last();
  await expect(next).toBeEnabled();
  for (let attempt = 0; attempt < 3 && !(await review.isVisible()); attempt++) {
    if (!(await next.isVisible())) break;
    await clickStableComposeTarget(page, next);
    await expect(review).toBeVisible({ timeout: 3_000 }).catch(() => {});
  }
  await expect(review).toBeVisible();
  return review;
}

const feedbackCsv = [
    "支付宝交易记录明细查询", "支付宝账户：[synthetic@example.test]",
    "起始时间：[2026-08-01 00:00:00] 终止时间：[2026-08-31 23:59:59]", "交易类型：[全部]", "共1笔记录",
    "交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号",
    "2026-08-15 10:00:00,日用百货,合成商户,account,合成商品,支出,20.00,支付宝余额,交易成功,0000123,merchant-1",
  ].join("\n");

async function prepareWorkspace(page: Page) {
  const authentication = await page.request.post(`/api/v1/auth/register`, {
    data: { email: `account-compensation-${crypto.randomUUID()}@example.invalid`, password: "Synthetic account password" },
  });
  expect(authentication.ok()).toBe(true);
  const { token } = await authentication.json();
  const headers = { Authorization: `Bearer ${token}` };
  const createdWorkspace = await page.request.post(`/api/v1/auth/workspaces`, { headers, data: { name: "账户撤销验证" } });
  expect(createdWorkspace.ok()).toBe(true);
  const { active_workspace_id: workspace } = await createdWorkspace.json();
  await page.addInitScript(value => localStorage.setItem("finance-tracker:session-token", value), token);
  return { workspace, headers: { ...headers, "X-FT-Workspace-ID": workspace } };
}

for (const { source, initial, input } of [
  { source: "微信", initial: "USD", input: feedbackCsv },
  {
    source: "工行信用卡",
    initial: "CNY",
    input: "入账日期,交易卡号,收支,交易币种,交易金额,入账币种,入账金额,账户余额,对方户名,对方账号,摘要,交易场所\n2025-01-04 10:00:01,0000000000000202,借,人民币,70.07,美元,10.01,-10.01,,,消费,测试甲\n",
  },
  {
    source: "建行",
    initial: "CNY",
    input: "卡号：6222123456781234\n序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名\n1,消费,美元,汇,20260103,-28,,茶馆,99000001/原币\n",
  },
]) {
  test(source + "导入补币种后按原修订撤销账户改动", async ({ page, baseURL }, info) => {
    await page.setViewportSize({ width: 1440, height: 1100 });
    const { workspace, headers } = await prepareWorkspace(page);
    const seeded = await page.request.post(`${baseURL}/api/v1/accounts`, {
      headers: { ...headers, "Idempotency-Key": crypto.randomUUID() },
      data: { name: "本地外币账户", type: "cash", currencies: [initial] },
    });
    expect(seeded.ok()).toBe(true);
    const account = await seeded.json();
    await page.goto(`/w/${workspace}/cash-import`);
    const tagged = (id: string) => page.locator(`[id="${id}"]:visible`).last();
    const click = (id: string) => clickStableComposeTarget(page, tagged(id));
    const chooser = page.waitForEvent("filechooser");
    await click("cash.import.add-files");
    await (await chooser).setFiles({ name: "account-undo.csv", mimeType: "text/csv", buffer: Buffer.from(input) });
    const review = await openImportAccountStep(page, tagged("cash.import.to-accounts"));
    const group = page.locator('[id^="cash.import.account-group-"]:visible').last();
    const bounds = await stableComposeBounds(page, review);
    const closeBounds = (await tagged("cash.import.close").boundingBox())!;
    await clickStableComposeTarget(page, group.locator('[id^="cash.import.account-"]:visible').last());
    const menu = page.locator('[id="choice-overlay-menu"]:visible').last();
    await clickStableComposeTarget(page, menu.getByRole("button", { name: "本地外币账户", exact: true }).last());
    await waitForCanvasToSettle(page);
    const ensure = page.waitForResponse(response => new URL(response.url()).pathname === "/api/v1/cash-import/accounts/currency-requirements");
    await page.mouse.click(bounds.x + bounds.width / 2, bounds.y + bounds.height / 2);
    const expanded = await ensure;
    expect(expanded.ok()).toBe(true);
    const updated = (await expanded.json()).results[0].account;
    expect(updated.currencies.slice().sort()).toEqual(["CNY", "USD"]);

    const writes: Array<{ method: string; revision: number; patch: unknown }> = [];
    const path = `/api/v1/accounts/by-id/${account.account_id}`;
    page.on("request", request => {
      if (new URL(request.url()).pathname !== path || !["PATCH", "DELETE"].includes(request.method())) return;
      const body = request.postDataJSON();
      writes.push({ method: request.method(), revision: body.expected_revision, patch: body.patch });
    });
    await waitForCanvasToSettle(page);
    await page.screenshot({ path: info.outputPath("currency-requirement-completed.png") });
    await page.mouse.click(closeBounds.x + closeBounds.width / 2, closeBounds.y + closeBounds.height / 2);
    await waitForCanvasToSettle(page);
    await page.screenshot({ path: info.outputPath("currency-requirement-exit.png") });
    // The disposed picker can remain in the accessibility overlay. Use the
    // rendered dialog controls in the fixed 1440 × 1100 viewport.
    expect(writes).toHaveLength(0);
    await page.mouse.click(500, 539);
    await waitForCanvasToSettle(page);
    const update = page.waitForResponse(response => new URL(response.url()).pathname === path && response.request().method() === "PATCH");
    await page.mouse.click(910, 615);
    expect((await update).ok()).toBe(true);
    expect(writes).toEqual([{ method: "PATCH", revision: updated.account_revision, patch: { currencies: [initial] } }]);
    const restored = await page.request.get(`${baseURL}${path}?view=cash`, { headers });
    expect(restored.ok()).toBe(true);
    expect((await restored.json()).currencies).toEqual([initial]);

  });
}

test("新建账户重试沿用原保存，返回时刷新账户列表", async ({ page }, info) => {
  await page.setViewportSize({ width: 960, height: 900 });
  const { workspace } = await prepareWorkspace(page);
  let finishSave!: () => void;
  const waiting = new Promise<void>(resolve => { finishSave = resolve; });
  let directoryReads = 0;
  const writes: Array<{ key: string | undefined; body: string | null }> = [];
  await page.route(url => url.pathname === "/api/v1/cash-mutations/receipts/by-key", route =>
    route.fulfill({ status: 404, json: { error: { code: "receipt_not_found" } } }));
  await page.route(url => url.pathname === "/api/v1/cash-ledger/catalog", route => {
    directoryReads++;
    return route.fallback();
  });
  await page.route(url => url.pathname === "/api/v1/accounts", async route => {
    if (route.request().method() !== "POST") return route.fallback();
    writes.push({ key: route.request().headers()["idempotency-key"], body: route.request().postData() });
    await waiting;
    await route.fulfill({ status: 503, json: { error: { code: "account_result_unknown" } } });
  });
  try {
    const tagged = (id: string) => page.locator(`[id="${id}"]:visible`).last();
    await page.goto(`/w/${workspace}/cash-import`);
    const chooser = page.waitForEvent("filechooser");
    await clickStableComposeTarget(page, tagged("cash.import.add-files"));
    await (await chooser).setFiles({ name: "account-feedback.csv", mimeType: "text/csv", buffer: Buffer.from(feedbackCsv) });
    const next = tagged("cash.import.to-accounts");
    await openImportAccountStep(page, next);
    const group = page.locator('[id^="cash.import.account-group-"]:visible').first();
    await expect(group).toBeVisible();
    const picker = group.locator('[id^="cash.import.account-"]:visible').first();
    await expect(picker).toBeVisible();
    const pickerBounds = (await composeTargetBounds(page, picker));
    await clickStableComposeTarget(page, picker);
    const create = page.getByText("＋新建账户", { exact: true }).last();
    await expect(create).toBeVisible();
    const createBounds = (await composeTargetBounds(page, create));
    await clickStableComposeTarget(page, create);
    await clickStableComposeTarget(page, tagged("cash.import.account-form.save"));
    await expect.poll(() => writes.length).toBe(1);
    await expect(tagged("cash.import.account-form.progress")).toBeVisible();
    await expect(page.getByText(/账户操作结果待核实/)).toHaveCount(0);
    await expect(tagged("cash.import.account-form.resolve")).toHaveCount(0);
    await page.screenshot({ path: info.outputPath("progress-account.png") });
    finishSave();
    await expect(tagged("cash.import.account-form.progress")).toHaveCount(0);
    await expect(page.getByText("保存遇到问题，请重试。")).toBeVisible();
    await expect(tagged("cash.import.account-form.resolve")).toHaveCount(0);
    await clickStableComposeTarget(page, tagged("cash.import.account-form.save"));
    await expect.poll(() => writes.length).toBe(2);
    expect(writes[0].key).toBeTruthy();
    expect(writes[1]).toEqual(writes[0]);
    await expect(page.getByText("保存遇到问题，请重试。")).toBeVisible();
    await page.screenshot({ path: info.outputPath("account-retry.png") });
    const priorReads = directoryReads;
    const refreshed = page.waitForResponse(response => new URL(response.url()).pathname === "/api/v1/cash-ledger/catalog");
    await clickStableComposeTarget(page, tagged("cash.import.account-form.close"));
    const catalog = await refreshed;
    expect(catalog.ok()).toBe(true);
    await catalog.finished();
    await expect.poll(() => directoryReads).toBeGreaterThan(priorReads);
    expect(writes).toHaveLength(2);
    await expect(page.locator('[id="cash.import.resolve-accounts"]')).toHaveCount(0);
    // Compose may keep the detached overlay in the exported DOM. Reopen on the rendered page.
    await page.waitForTimeout(350);
    await page.mouse.click(pickerBounds.x + pickerBounds.width / 2, pickerBounds.y + pickerBounds.height / 2);
    await page.waitForTimeout(250);
    await page.mouse.click(createBounds.x + createBounds.width / 2, createBounds.y + createBounds.height / 2);
    await page.waitForTimeout(250);
    await clickStableComposeTarget(page, tagged("cash.import.account-form.save"));
    await expect.poll(() => writes.length).toBe(3);
    expect(writes[2]).toEqual(writes[0]);
  } finally {
    finishSave();
  }
});
