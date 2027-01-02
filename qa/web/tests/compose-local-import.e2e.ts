import { expect, test, type Locator, type Page } from "@playwright/test";
import { clickStableComposeTarget, stableComposeBounds, typeIntoComposeInput } from "./compose-fixtures";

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
    data: { email: `account-import-${crypto.randomUUID()}@example.invalid`, password: "Synthetic account password" },
  });
  expect(authentication.ok()).toBe(true);
  const { token } = await authentication.json();
  const headers = { Authorization: `Bearer ${token}` };
  const createdWorkspace = await page.request.post(`/api/v1/auth/workspaces`, { headers, data: { name: "导入账户验证" } });
  expect(createdWorkspace.ok()).toBe(true);
  const { active_workspace_id: workspace } = await createdWorkspace.json();
  await page.addInitScript(value => localStorage.setItem("finance-tracker:session-token", value), token);
  return { workspace, headers: { ...headers, "X-FT-Workspace-ID": workspace } };
}

async function prepareRelationReview(page: Page, accountName = "日常信用卡") {
  await page.setViewportSize({ width: 1440, height: 1180 });
  const { workspace, headers } = await prepareWorkspace(page);
  const account = await page.request.post("/api/v1/accounts", {
    headers: { ...headers, "Idempotency-Key": crypto.randomUUID() },
    data: { name: accountName, type: "cash", currencies: ["CNY"] },
  });
  expect(account.ok()).toBe(true);
  const errors: string[] = [];
  page.on("console", msg => {
    if (msg.type() === "error" && !msg.text().startsWith("Accessing `memory` via `wasmExports` is deprecated."))
      errors.push(msg.text().slice(0, 100));
  });
  page.on("pageerror", error => errors.push(error.message.slice(0, 100)));
  page.on("response", r => { if (r.status() >= 400) errors.push(new URL(r.url()).pathname); });
  const platform = [
    "微信支付账单明细", "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注",
    "2026-08-12 12:00:00,商户消费,云杉书店,书籍,支出,100,工商银行信用卡(5678),已支付,WX101,ORDER101,书店消费",
    "2026-08-12 12:30:00,退款,云杉书店,退货,收入,100,工商银行信用卡(5678),退款成功,WX102,ORDER101,书店退款",
    "2026-08-11 09:00:00,商户消费,春日茶社,茶叶,支出,68,工商银行信用卡(5678),已支付,WX103,ORDER103,茶社消费",
  ].join("\n");
  const bank = [
    "入账日期,交易卡号,收支,入账币种,入账金额,账户余额,对方户名,摘要",
    "2026-08-12 12:00:03,6222020012345678,借,人民币,100,100,财付通-云杉书店,消费",
    "2026-08-11 09:00:03,6222020012345678,借,人民币,68,132,财付通-春日茶社,消费",
    "2026-08-11 10:00:03,6222020012345678,贷,人民币,68,200,财付通-春日茶社,退货",
  ].join("\n");
  const tagged = (id: string) => page.locator(`[id="${id}"]:visible`).last();
  const click = (id: string) => clickStableComposeTarget(page, tagged(id));
  async function upload(files: Record<string, string>, targetAccount = accountName, unmappedSource?: string) {
    await page.goto(`/w/${workspace}/cash-import`);
    const chooser = page.waitForEvent("filechooser");
    await click("cash.import.add-files");
    await (await chooser).setFiles(Object.entries(files).map(([name, data]) => ({
      name, mimeType: "text/csv", buffer: Buffer.from(data),
    })));
    const review = await openImportAccountStep(page, tagged("cash.import.to-accounts"));
    const groups = page.locator('[id^="cash.import.account-group-"]:visible');
    await expect(groups.first()).toBeVisible();
    for (const group of await groups.all()) {
      if (unmappedSource && (await group.innerText()).includes(unmappedSource)) continue;
      const picker = group.locator('[id^="cash.import.account-"]:visible').last();
      if ((await picker.textContent())?.includes(targetAccount)) continue;
      await clickStableComposeTarget(page, picker);
      const option = tagged("choice-overlay-menu").getByRole("button", { name: targetAccount, exact: true }).last();
      await clickStableComposeTarget(page, option);
      await expect(picker).toContainText(targetAccount);
    }
    const summary = page.waitForResponse(r => r.url().endsWith("/cash-import/plans/summary"));
    const pending = page.waitForResponse(r => r.url().endsWith("/cash-import/plans/items"));
    await clickStableComposeTarget(page, review);
    return { summary: await (await summary).json(), items: (await (await pending).json()).items };
  }
  async function confirm() {
    const saved = page.waitForResponse(r => r.url().endsWith("/cash-import/plans/confirm"));
    await click("cash.import.confirm");
    expect((await saved).ok()).toBe(true);
    await expect(tagged("cash.import.result")).toBeVisible();
  }
  return { platform, bank, upload, confirm, click, tagged, errors, headers };
}

test("导入核对提现到账尾号的更正与稍后处理", async ({ page }, info) => {
  const { upload, confirm, click, tagged, errors, headers } = await prepareRelationReview(page, "微信零钱");
  const account = await page.request.post("/api/v1/accounts", {
    headers: { ...headers, "Idempotency-Key": crypto.randomUUID() },
    data: { name: "到账储蓄卡", type: "cash", currencies: ["CNY"] },
  });
  expect(account.ok()).toBe(true);
  const registered = await page.request.post("/api/v1/relations/aliases", {
    headers, data: { account_id: Number((await account.json()).account_id), alias_type: "card_tail", alias_value: "0123" },
  });
  expect(registered.ok()).toBe(true);
  const withdrawal = (method: string) => ({
    "微信零钱提现.csv": [
      "微信支付账单明细",
      "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号",
      "2026-08-12 09:30:00,零钱提现,本人,提现到银行卡,支出,200," + method + ",提现已到账,SYNTHETIC-CASH-OUT",
    ].join("\n"),
  });
  await upload(withdrawal("工商银行储蓄卡(0123)"));
  await confirm();
  await click("cash.import.return");
  await expect(tagged("cash.import.close")).toHaveCount(0);
  const deposit = [
    "卡号：1234567812340123",
    "序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名",
    "1,转账,人民币,钞,2026-08-18,200,888,网银,提现到账",
  ].join("\n");
  await upload({ "提现到账.csv": deposit }, "到账储蓄卡");
  await confirm();
  await click("cash.import.return");
  await expect(tagged("cash.import.close")).toHaveCount(0);
  const updated = await upload(withdrawal("工商银行储蓄卡(4290)"));
  expect(updated.summary).toMatchObject({ updated_count: 1, posted_count: 0 });
  const row = page.locator('[id^="ledger.record-import-"]:visible').first();
  await clickStableComposeTarget(page, row);
  const changes = tagged("cash.import.changes");
  await expect(changes).toContainText("对方账户");
  await expect(changes).not.toContainText("支付方式");
  await expect(changes).toContainText("0123");
  await expect(changes).toContainText("4290");
  await expect(tagged("cash.import.update-choice")).toContainText("稍后处理");
  await waitForCanvasToSettle(page);
  await page.screenshot({ path: info.outputPath("account-change.png") });
  const plan = page.waitForResponse(r => r.url().endsWith("/cash-import/plans"));
  await click("cash.import.update-choice");
  expect((await plan).ok()).toBe(true);
  await click("cash.import.filter-deferred");
  await expect(row).toContainText("稍后处理");
  await clickStableComposeTarget(page, row);
  await expect(tagged("cash.import.update-choice")).toContainText("随导入更新");
  await waitForCanvasToSettle(page);
  await page.screenshot({ path: info.outputPath("account-later.png") });
  await click("ledger.record-panel.close");
  const receipt = page.waitForResponse(r => r.url().endsWith("/cash-import/plans/confirm"));
  await confirm();
  expect(await (await receipt).json()).toMatchObject({ posted_count: 0, updated_count: 0, deferred_count: 1 });
  const pending = page.waitForResponse(r => r.url().endsWith("/cash-ledger/page") &&
    !r.request().postDataJSON().filters.import_receipt_id && r.request().postDataJSON().filters.confirmation_status === "pending");
  await click("cash.import.return");
  await click("ledger.filter.pending");
  expect((await pending).ok()).toBe(true);
  const saved = page.getByRole("button", { name: /微信零钱.*-200 CNY/ });
  await expect(saved).toHaveCount(1);
  await clickStableComposeTarget(page, saved);
  const process = page.locator('[id^="cash.current.process-"]:visible').first();
  await clickStableComposeTarget(page, process);
  const statement = tagged("cash.statement.changes");
  await expect(statement).toContainText("撤下");
  await expect(statement).toContainText("提现到账");
  await expect(statement).toContainText("到账储蓄卡");
  async function buttonOrder() {
    const update = await tagged("cash.statement.update").boundingBox();
    const keep = await tagged("cash.statement.keep").boundingBox();
    expect(update).not.toBeNull();
    expect(keep).not.toBeNull();
    return update!.x - keep!.x;
  }
  expect(await buttonOrder()).toBeLessThan(0);
  await expect(statement).toContainText("4290");
  await waitForCanvasToSettle(page);
  await page.screenshot({ path: info.outputPath("account-adopt.png") });
  await page.setViewportSize({ width: 412, height: 860 });
  await expect(tagged("cash.statement.update")).toBeVisible();
  await waitForCanvasToSettle(page);
  await expect(statement).toContainText("到账储蓄卡");
  expect(await buttonOrder()).toBeGreaterThan(0);
  await page.screenshot({ path: info.outputPath("account-compact.png") });
  const commit = page.waitForResponse(r => r.url().endsWith("/commit"));
  await click("cash.statement.update");
  expect(await (await commit).json()).toMatchObject({ committed: true, needs_attention_count: 0, summary: { relations_removed: 1 } });
  await expect(tagged("cash.statement.update")).toHaveCount(0);
  expect(errors).toEqual([]);
});

test("导入预览同时提示草稿和关系建议，筛选不改变整批提示", async ({ page }, info) => {
  const { platform, bank, upload, click, tagged, errors } = await prepareRelationReview(page);
  await upload({ "微信.csv": platform, "信用卡.csv": bank, "支付宝.csv": feedbackCsv }, "日常信用卡", "支付宝");
  const draft = tagged("cash.import.hint-draft");
  const relation = tagged("cash.import.hint-relation");
  await expect(draft).toHaveText("存在草稿流水，导入后在账本打开流水补齐信息");
  await expect(relation).toHaveText("存在关系建议流水，导入后在账本打开流水处理关系建议");
  const draftBox = tagged("cash.import.hint-draft-box");
  const relationBox = tagged("cash.import.hint-relation-box");
  await expect(draftBox).toBeVisible();
  await expect(relationBox).toBeVisible();
  const top = await draftBox.boundingBox();
  const bottom = await relationBox.boundingBox();
  expect(top!.y + top!.height).toBeLessThan(bottom!.y);
  await click("cash.import.filter-draft");
  await expect(relation).toBeVisible();
  await waitForCanvasToSettle(page);
  await page.screenshot({ path: info.outputPath("both-wide.png") });
  await page.setViewportSize({ width: 390, height: 844 });
  await expect(draft).toBeVisible();
  await expect(relation).toBeVisible();
  await waitForCanvasToSettle(page);
  await page.screenshot({ path: info.outputPath("both-phone.png") });
  await click("cash.import.filter-relation");
  await expect(draft).toBeVisible();
  await clickStableComposeTarget(page, page.locator('[id^="ledger.record-import-"]:visible').first());
  await expect(tagged("cash.import.associations")).toContainText("关联流水");
  await expect(tagged("cash.import.associations").getByRole("button", { name: "关联其他流水" })).toHaveCount(0);
  await expect(tagged("cash.import.detail")).toContainText("自动识别出 1 笔可能的对侧流水");
  await expect(tagged("cash.import.detail")).not.toContainText("待确认合并，可回主页处理");
  await waitForCanvasToSettle(page);
  await page.screenshot({ path: info.outputPath("import-associations.png") });
  expect(errors).toEqual([]);
});

test("导入核对保留已合并的原文和独立待确认的关联", async ({ page }, info) => {
  const { platform, bank, upload, confirm, click, tagged, errors } = await prepareRelationReview(page);
  const { summary, items } = await upload({"微信.csv":platform, "信用卡.csv":bank});
  expect(summary).toMatchObject({
    posted_count: 6, folded_count: 2, all: {count: 4}, pending: {count: 4}, confirmed: {count: 0},
  });
  const rows = page.locator('[id^="ledger.record-import-"]:visible');
  await expect(rows).toHaveCount(4);
  await waitForCanvasToSettle(page);
  await page.screenshot({ path: info.outputPath("pending.png") });
  const relationHint = page.locator('[id="cash.import.hint-relation"]:visible').last();
  await expect(relationHint).toBeVisible();
  await expect(page.locator('[id="cash.import.hint-draft"]')).toHaveCount(0);
  await click("cash.import.filter-relation");
  await expect(relationHint).toBeVisible();
  await expect(rows).toHaveCount(4);
  await click("cash.import.filter-all");
  await expect(rows).toHaveCount(4);
  for (const [amount, kind] of [["0", "refund_offset"], ["-68", "payment_mirror"]]) {
    const index = items.findIndex((item: {net_amount: string}) => item.net_amount === amount);
    expect(index).toBeGreaterThanOrEqual(0);
    const response = page.waitForResponse(r => r.url().endsWith("/cash-import/plans/detail"));
    await clickStableComposeTarget(page, rows.nth(index));
    const { relations } = await (await response).json();
    expect(relations).toHaveLength(2);
    expect(relations.find((r: {action: string}) => r.action === "accept")).toMatchObject({
      kind, peer: { folded_source: {source_payload: expect.any(Object)} },
    });
    await expect(tagged("cash.import.amount")).toContainText(amount + " CNY");
    const detail = tagged("cash.import.detail");
    await expect(detail).toContainText("预计建立关联");
    await expect(detail).toContainText("尚未合并");
    await waitForCanvasToSettle(page);
    await page.screenshot({ path: info.outputPath(kind + ".png") });
    await expect(page.locator('[id="cash.import.associations-toggle"]')).toHaveCount(0);
    await expect(detail).toContainText(kind === "refund_offset" ? "WX102" : "WX103");
    await page.mouse.move(1180, 730);
    await page.mouse.wheel(0, 800);
    await waitForCanvasToSettle(page);
    await page.screenshot({ path: info.outputPath(kind + "-sources.png") });
    await click("ledger.record-panel.close");
  }
  await confirm();
  expect(errors).toEqual([]);
});

test("导入核对保留上一批已全额退款的消费", async ({ page }, info) => {
  const { platform, bank, upload, confirm, click, tagged, errors } = await prepareRelationReview(page);
  const first = await upload({"微信.csv":platform.split("\n").slice(0, 4).join("\n")});
  expect(first.summary).toMatchObject({ posted_count: 2, folded_count: 1, confirmed: {count: 1} });
  await confirm();
  await click("cash.import.return");
  await expect(tagged("cash.import.close")).toHaveCount(0);
  const later = await upload({"信用卡.csv":bank.split("\n").slice(0, 2).join("\n")});
  expect(later.summary).toMatchObject({ posted_count: 1, folded_count: 0, pending: {count: 1} });
  await clickStableComposeTarget(page, page.locator('[id^="ledger.record-import-"]:visible').first());
  await expect(tagged("cash.import.amount")).toContainText("-100 CNY");
  const detail = tagged("cash.import.detail");
  await expect(detail).toContainText("账本中的这笔消费已全额退款");
  await expect(detail).toContainText("尚未合并");
  await waitForCanvasToSettle(page);
  await page.screenshot({ path: info.outputPath("later.png") });
  expect(errors).toEqual([]);
});

function bookshopCard(bank: string) {
  return bank.split("\n").slice(0, 2).concat(
    "2026-08-12 12:30:03,6222020012345678,贷,人民币,100,200,财付通-云杉书店,退货",
  ).join("\n");
}

test("导入核对保留四笔组合中的原订单抵扣，提示整组确认", async ({ page }, info) => {
  const { platform, bank, upload, confirm, tagged, click, errors } = await prepareRelationReview(page);
  const payment = platform.split("\n").slice(0, 4).join("\n");
  const credit = bookshopCard(bank);
  const { summary, items } = await upload({ "微信.csv": payment, "信用卡.csv": credit });
  expect(summary).toMatchObject({ posted_count: 4, folded_count: 1, pending: { count: 3 }, confirmed: { count: 0 } });
  const rows = page.locator('[id^="ledger.record-import-"]:visible');
  await expect(rows).toHaveCount(3);
  const paid = items.findIndex((item: {net_amount: string}) => item.net_amount === "0");
  expect(paid).toBeGreaterThanOrEqual(0);
  await clickStableComposeTarget(page, rows.nth(paid));
  const detail = tagged("cash.import.detail");
  await expect(tagged("cash.import.amount")).toContainText("0 CNY");
  await expect(detail).toContainText("预计建立关联");
  await expect(detail).toContainText("导入后请一起核对消费和退款");
  await waitForCanvasToSettle(page);
  await page.screenshot({ path: info.outputPath("group.png") });
  await expect(page.locator('[id="cash.import.associations-toggle"]')).toHaveCount(0);
  await expect(detail).toContainText("WX102");
  await click("ledger.record-panel.close");
  await confirm();
  expect(errors).toEqual([]);
});

test("导入核对保留先消费后补三笔时的退款待确认提示", async ({ page }, info) => {
  const { platform, bank, upload, confirm, click, tagged, errors } = await prepareRelationReview(page);
  const [source, header, purchase, returned] = platform.split("\n");
  await upload({ "消费.csv": [source, header, purchase].join("\n") });
  await confirm();
  await click("cash.import.return");
  await expect(tagged("cash.import.close")).toHaveCount(0);
  const { summary, items } = await upload({
    "微信退款.csv": [source, header, returned].join("\n"),
    "信用卡.csv": bookshopCard(bank),
  });
  expect(summary).toMatchObject({ posted_count: 3, folded_count: 0, pending: { count: 3 }, confirmed: { count: 0 } });
  const rows = page.locator('[id^="ledger.record-import-"]:visible');
  await expect(rows).toHaveCount(3);
  for (const [i, row] of items.entries()) {
    await clickStableComposeTarget(page, rows.nth(i));
    const detail = tagged("cash.import.detail");
    await expect(detail).toContainText("导入后请一起核对消费和退款");
    if (row.record_type === "refund") await expect(detail).toContainText("同笔退款");
    if (row.net_amount === "0") {
      await expect(detail).toContainText("预计建立关联");
      await waitForCanvasToSettle(page);
      await page.screenshot({ path: info.outputPath("later-refund.png") });
    }
    await click("ledger.record-panel.close");
  }
  await confirm();
  expect(errors).toEqual([]);
});

for (const { source, initial, input } of [
  { source: "支付宝", initial: "USD", input: feedbackCsv },
  {
    source: "微信",
    initial: "USD",
    input: [
      "微信支付账单明细",
      "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注",
      "2025-02-12 08:00:00,商户消费,合成商户,图书,支出,18.00,零钱,已支付,WX01,P01,书",
    ].join("\n"),
  },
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
  test(source + "取消导入后保留已补入的币种", async ({ page, baseURL }, info) => {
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
    await (await chooser).setFiles({ name: "account-currencies.csv", mimeType: "text/csv", buffer: Buffer.from(input) });
    const review = await openImportAccountStep(page, tagged("cash.import.to-accounts"));
    const group = page.locator('[id^="cash.import.account-group-"]:visible').last();
    await clickStableComposeTarget(page, group.locator('[id^="cash.import.account-"]:visible').last());
    const menu = page.locator('[id="choice-overlay-menu"]:visible').last();
    await clickStableComposeTarget(page, menu.getByRole("button", { name: "本地外币账户", exact: true }).last());
    await waitForCanvasToSettle(page);
    const ensure = page.waitForResponse(response => new URL(response.url()).pathname === "/api/v1/cash-import/accounts/currency-requirements");
    await clickStableComposeTarget(page, review);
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
    await click("cash.import.close");
    await waitForCanvasToSettle(page);
    await page.screenshot({ path: info.outputPath("currency-requirement-exit.png") });
    await expect(tagged("cash.import.close")).toHaveCount(0);
    expect(writes).toHaveLength(0);
    const kept = await page.request.get(`${baseURL}${path}?view=cash`, { headers });
    expect(kept.ok()).toBe(true);
    const current = await kept.json();
    expect(current.currencies.slice().sort()).toEqual(["CNY", "USD"]);
    expect(current.account_revision).toEqual(updated.account_revision);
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
    await clickStableComposeTarget(page, picker);
    const create = page.getByText("＋新建账户", { exact: true }).last();
    await expect(create).toBeVisible();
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
    await clickStableComposeTarget(page, tagged("cash.import.account-form.type"));
    await waitForCanvasToSettle(page);
    await expect(tagged("choice-overlay-menu")).toHaveCount(0);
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
    await clickStableComposeTarget(page, picker);
    await clickStableComposeTarget(page, create);
    await clickStableComposeTarget(page, tagged("cash.import.account-form.save"));
    await expect.poll(() => writes.length).toBe(3);
    expect(writes[2]).toEqual(writes[0]);
  } finally {
    finishSave();
  }
});

test("重选文件在服务恢复后使用新内容，取消导入后保留新账户", async ({ page }, info) => {
  await page.setViewportSize({ width: 960, height: 900 });
  const { workspace, headers } = await prepareWorkspace(page);
  const tagged = (id: string) => page.locator(`[id="${id}"]:visible`).last();
  const retry = page.locator('[id^="cash.import.retry-"]:visible').first();
  const uploads: boolean[] = [];
  const errors: string[] = [];
  const diagnostic = "0123456789abcdef0123456789abcdef";
  page.on("pageerror", e => errors.push(e.message));
  page.on("request", r => {
    if (r.method() === "PATCH" || r.method() === "DELETE") errors.push(r.method());
  });
  await page.route("**/cash-import/files", async route => {
    uploads.push(route.request().postDataBuffer()!.includes(Buffer.from(feedbackCsv)));
    if (uploads.length !== 2) return route.continue();
    await route.fulfill({ status: 503, json: { error: { code: "import_internal_error", diagnostic: {
      error_id: diagnostic, stage: "file_read", scope: "request", locations: [], total_locations: 0,
    } } } });
  });
  await page.goto(`/w/${workspace}/cash-import`);
  async function select(button: Locator, text: string) {
    const chooser = page.waitForEvent("filechooser");
    await clickStableComposeTarget(page, button);
    const response = page.waitForResponse(r => r.url().endsWith("/cash-import/files"));
    await (await chooser).setFiles({ name: "statement.csv", mimeType: "text/csv", buffer: Buffer.from(text) });
    return response;
  }
  const original = await select(tagged("cash.import.add-files"), "无法解析的账单\n无标题,无数据\n");
  expect(original.ok()).toBe(true);
  const [slot] = (await original.json()).files;
  expect(slot.status).toBe("failed");
  await expect(retry).toContainText("重新选择");
  const failed = await select(retry, feedbackCsv);
  expect(failed.status()).toBe(503);
  const refresh = tagged("cash.import.refresh-files");
  await expect(refresh).toBeVisible();
  await expect(page.getByText(new RegExp(diagnostic)).first()).toBeVisible();
  await waitForCanvasToSettle(page);
  await page.screenshot({ path: info.outputPath("file-interrupted.png") });
  const read = page.waitForResponse(r => r.url().endsWith("/cash-import/context"));
  await clickStableComposeTarget(page, refresh);
  expect((await read).ok()).toBe(true);
  await expect(refresh).toHaveCount(0);
  expect(uploads).toEqual([false, true]);
  await expect(retry).toContainText("重试");
  const fixed = page.waitForResponse(r => r.url().endsWith("/cash-import/files"));
  await clickStableComposeTarget(page, retry);
  const files = (await (await fixed).json()).files;
  expect(files).toHaveLength(1);
  expect(files[0]).toMatchObject({ client_file_ref: slot.client_file_ref, status: "ready" });
  expect(uploads).toEqual([false, true, true]);
  await expect(page.getByText(new RegExp(diagnostic))).toHaveCount(0);
  await openImportAccountStep(page, tagged("cash.import.to-accounts"));
  const group = page.locator('[id^="cash.import.account-group-"]:visible').first();
  await clickStableComposeTarget(page, group.locator('[id^="cash.import.account-"]:visible').first());
  await clickStableComposeTarget(page, page.getByText("＋新建账户", { exact: true }).last());
  const created = page.waitForResponse(r => new URL(r.url()).pathname === "/api/v1/accounts" && r.request().method() === "POST");
  await clickStableComposeTarget(page, tagged("cash.import.account-form.save"));
  const res = await created;
  expect(res.ok()).toBe(true);
  const account = await res.json();
  await expect(tagged("cash.import.account-form.save")).toHaveCount(0);
  await expect(group).toContainText(account.name);
  await waitForCanvasToSettle(page);
  await page.screenshot({ path: info.outputPath("new-account.png") });
  await clickStableComposeTarget(page, tagged("cash.import.close"));
  await expect(tagged("cash.import.close")).toHaveCount(0);
  const saved = await page.request.get(`/api/v1/accounts/by-id/${account.account_id}?view=cash`, { headers });
  expect(saved.ok()).toBe(true);
  expect(await saved.json()).toMatchObject({ name: account.name, account_revision: account.account_revision });
  expect(errors).toEqual([]);
});

test("新建账户被拒绝时保留已编辑的名称、类型和币种", async ({ page }, info) => {
  await page.setViewportSize({ width: 960, height: 900 });
  const { workspace, headers } = await prepareWorkspace(page);
  const initial = await page.request.post("/api/v1/accounts", {
    headers: { ...headers, "Idempotency-Key": crypto.randomUUID() },
    data: { name: "已有账户", type: "cash", currencies: ["CNY"] },
  });
  expect(initial.ok()).toBe(true);
  await page.goto(`/w/${workspace}/cash-import`);
  const tagged = (id: string) => page.locator(`[id="${id}"]:visible`).last();
  const click = (id: string) => clickStableComposeTarget(page, tagged(id));
  const chooser = page.waitForEvent("filechooser");
  await click("cash.import.add-files");
  await (await chooser).setFiles({ name: "account.csv", mimeType: "text/csv", buffer: Buffer.from(feedbackCsv) });
  await openImportAccountStep(page, tagged("cash.import.to-accounts"));
  const group = page.locator('[id^="cash.import.account-group-"]:visible').first();
  await clickStableComposeTarget(page, group.locator('[id^="cash.import.account-"]:visible').first());
  await clickStableComposeTarget(page, page.getByText("＋新建账户", { exact: true }).last());
  await typeIntoComposeInput(page, '[id="cash.import.account-form.name"]', "已有账户", { replace: true });
  await expect(tagged("cash.import.account-form.required-currencies")).toContainText("CNY");
  await expect(tagged("cash.import.account-form.currencies")).toHaveCount(0);
  const menu = tagged("choice-overlay-menu");
  await click("cash.import.account-form.type");
  await expect(menu).toBeVisible();
  await page.keyboard.press("Tab");
  await expect(menu).toHaveCount(0);
  await click("cash.import.account-form.type");
  await expect(menu).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(menu).toHaveCount(0);
  await expect(tagged("cash.import.account-form.name")).toBeVisible();
  await page.keyboard.press("Enter");
  await expect(menu).toBeVisible();
  await page.keyboard.press("ArrowDown");
  await page.keyboard.press("Enter");
  await expect(menu).toHaveCount(0);
  await expect(tagged("cash.import.account-form.type")).toContainText("贷款账户");
  const attempts: string[] = [];
  page.on("request", request => {
    if (new URL(request.url()).pathname === "/api/v1/accounts" && request.method() === "POST") attempts.push(request.url());
  });
  await click("cash.import.account-form.save");
  await expect(tagged("cash.import.account-form.name")).toHaveAccessibleName(/账户名称.*同名账户/);
  expect(attempts).toEqual([]);

  // 模拟编辑期间其他成员占用了新名称。
  await typeIntoComposeInput(page, '[id="cash.import.account-form.name"]', "刚创建的账户", { replace: true });
  const concurrent = await page.request.post("/api/v1/accounts", {
    headers: { ...headers, "Idempotency-Key": crypto.randomUUID() },
    data: { name: "刚创建的账户", type: "cash", currencies: ["CNY"] },
  });
  expect(concurrent.ok()).toBe(true);
  const response = page.waitForResponse(r => new URL(r.url()).pathname === "/api/v1/accounts" && r.request().method() === "POST");
  await click("cash.import.account-form.save");
  const refusal = await response;
  expect(refusal.request().postDataJSON()).toMatchObject({ name: "刚创建的账户", type: "loan", currencies: ["CNY"] });
  expect(refusal.status()).toBe(409);
  expect((await refusal.json()).error.code).toBe("account_name_unavailable");
  const name = tagged("cash.import.account-form.name");
  await expect(name).toHaveAccessibleName(/账户名称.*已被使用/);
  await expect(tagged("cash.import.account-form.type")).toHaveAccessibleName(/账户类型/);
  await expect(tagged("cash.import.account-form.required-currencies")).toContainText("CNY");
  await waitForCanvasToSettle(page);
  await page.screenshot({ path: info.outputPath("account-conflict.png") });
  await expect(tagged("cash.import.account-form.type")).toContainText("贷款账户");
  await click("cash.import.account-form.close");
  await expect(page.getByText("放弃本次修改？")).toBeVisible();
  await expect(page.getByText("放弃修改", { exact: true })).toBeVisible();
  await clickStableComposeTarget(page, page.getByText("继续编辑", { exact: true }));
  await typeIntoComposeInput(page, '[id="cash.import.account-form.name"]', "保留币种", { replace: true });
  await expect(name).toHaveAccessibleName("账户名称");
  const retry = page.waitForRequest(r => new URL(r.url()).pathname === "/api/v1/accounts" && r.method() === "POST");
  await click("cash.import.account-form.save");
  expect((await retry).postDataJSON()).toMatchObject({ name: "保留币种", type: "loan", currencies: ["CNY"] });
});

async function previewUnmappedFile(page: Page, workspace: string, records: string[]) {
  await page.goto(`/w/${workspace}/cash-import`);
  const tagged = (id: string) => page.locator(`[id="${id}"]:visible`).last();
  const chooser = page.waitForEvent("filechooser");
  await clickStableComposeTarget(page, tagged("cash.import.add-files"));
  const input = ["交易时间,交易分类,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号", ...records].join("\n");
  const upload = page.waitForResponse(r => r.url().endsWith("/cash-import/files"));
  await (await chooser).setFiles({ name: "payment.csv", mimeType: "text/csv", buffer: Buffer.from(input) });
  expect((await upload).ok()).toBe(true);
  const review = await openImportAccountStep(page, tagged("cash.import.to-accounts"));
  await waitForCanvasToSettle(page);
  const planned = page.waitForResponse(r => r.url().endsWith("/cash-import/plans"));
  await clickStableComposeTarget(page, review);
  const plan = await planned;
  expect(plan.ok()).toBe(true);
  expect(plan.request().postDataJSON().account_selections).toEqual([]);
  return plan.json();
}

test.describe("窄屏触控", () => {
  test.use({ hasTouch: true });

  test("组合支付草稿在每个缺项下方提示，填写一项保留其他提示", async ({ page }, info) => {
    await page.setViewportSize({ width: 1440, height: 1050 });
    const { workspace } = await prepareWorkspace(page);
    const plan = await previewUnmappedFile(page, workspace, [
      "2026-03-05 11:01:00,购物,组合付款,支出,100,余额&花呗,交易成功,split-missing",
    ]);
    expect(plan.draft_count).toBe(1);
    const tagged = (id: string) => page.locator(`[id="${id}"]:visible`).last();
    await clickStableComposeTarget(page, tagged("cash.import.confirm"));
    await clickStableComposeTarget(page, tagged("cash.import.return"));
    await clickStableComposeTarget(page, tagged("ledger.filter.pending"));
    await clickStableComposeTarget(page, page.getByRole("button", { name: /草稿(?:\s|$)/ }).first());
    await expect(tagged("cash.draft.editor")).toBeVisible();
    await waitForCanvasToSettle(page);
    await page.screenshot({ path: info.outputPath("split-hints.png") });
    const part = "cash.draft.allocation-0";
    await expect(tagged(`${part}-account.warning`)).toContainText("账户");
    await expect(tagged(`${part}-amount.warning`)).toContainText("金额");
    await typeIntoComposeInput(page, `[id="${part}-amount"]`, "-40");
    await expect(tagged(`${part}-amount.warning`)).toHaveCount(0);
    await expect(tagged(`${part}-account.warning`)).toBeVisible();
    await expect(tagged("cash.draft.allocation-1-amount.warning")).toBeVisible();
  });

  test("未映射草稿显示所缺的字段，付款金额异常只跳过对应行", async ({ page }, info) => {
    await page.setViewportSize({ width: 1440, height: 1050 });
    const { workspace, headers } = await prepareWorkspace(page);
    const created = await page.request.post("/api/v1/accounts", {
      headers: { ...headers, "Idempotency-Key": crypto.randomUUID() },
      data: { name: "日用钱包", type: "cash", currencies: ["CNY"] },
    });
    expect(created.ok()).toBe(true);
    const plan = await previewUnmappedFile(page, workspace, [
      "2026-03-05 11:01:00,其他,未分类的付款,不计收支,-20,余额,交易成功,need-fields",
      "2026-03-05 11:02:00,购物,付款金额不符,支出,20,余额(3元),交易成功,bad-total",
      '2026-03-05 11:03:00,购物,付款格式有误,支出,20,"余额¥1,2",交易成功,bad-value',
    ]);
    expect(plan).toMatchObject({ draft_count: 1, posted_count: 0 });
    const tagged = (id: string) => page.locator(`[id="${id}"]:visible`).last();
    const click = (id: string) => clickStableComposeTarget(page, tagged(id));
    const row = page.locator('[id^="ledger.record-import-"]:visible').first();
    await expect(row).toHaveAccessibleName(/草稿(?:\s|$)/);
    await waitForCanvasToSettle(page);
    await page.screenshot({ path: info.outputPath("missing-fields.png") });
    const draftHint = tagged("cash.import.hint-draft");
    await expect(draftHint).toHaveText("存在草稿流水，导入后在账本打开流水补齐信息");
    await expect(tagged("cash.import.hint-relation")).toHaveCount(0);
    await click("cash.import.filter-draft");
    await expect(row).toHaveAccessibleName(/草稿/);
    await click("cash.import.filter-skip");
    await expect(draftHint).toBeVisible();
    const details = tagged("cash.import.items");
    await expect(details).toContainText("payment.csv · 第 3 条记录");
    await expect(details).toContainText("payment.csv · 第 4 条记录");
    await expect(details).not.toContainText("bad-total");
    await expect(details).toContainText("付款金额与账单总额不符，已跳过");
    await expect(details).toContainText("付款方式中的金额无效，已跳过");
    await waitForCanvasToSettle(page);
    await page.screenshot({ path: info.outputPath("payment-errors.png") });
    await clickStableComposeTarget(page, row);
    await expect(tagged("cash.import.sources")).toBeVisible();
    await waitForCanvasToSettle(page);
    await page.screenshot({ path: info.outputPath("skipped-detail.png") });
    await expect(tagged("cash.import.detail")).toContainText("付款金额与账单总额不符");
    await click("ledger.record-panel.close");
    await click("cash.import.filter-all");
    await click("cash.import.confirm");
    await click("cash.import.return");
    await click("ledger.filter.pending");
    const draft = page.getByRole("button", { name: /草稿(?:\s|$)/ }).first();
    await expect(draft).toBeVisible();
    await page.setViewportSize({ width: 390, height: 844 });
    await waitForCanvasToSettle(page);
    const tap = async (target: Locator) => {
      const box = await stableComposeBounds(page, target);
      await page.touchscreen.tap(box.x + box.width / 2, box.y + box.height / 2);
    };
    await tap(draft);
    const notice = tagged("cash.current.pending-draft");
    const accountHint = tagged("cash.draft.account_id.warning");
    const typeHint = tagged("cash.draft.record_type.warning");
    await expect(notice).toContainText("草稿");
    await expect(accountHint).toContainText("账户");
    await expect(typeHint).toContainText("类型");
    await expect(notice).toContainText("流水类型");
    await expect(notice).toContainText("账户");
    await waitForCanvasToSettle(page);
    await page.screenshot({ path: info.outputPath("draft-compact.png") });
    const type = tagged("cash.draft.record_type");
    const menu = tagged("choice-overlay-menu");
    for (const open of [() => tap(type), () => clickStableComposeTarget(page, type)]) {
      await open();
      await expect(menu).toBeVisible();
      await waitForCanvasToSettle(page);
      const outside = await stableComposeBounds(page, notice);
      await page.touchscreen.tap(outside.x + outside.width / 2, outside.y + outside.height / 2);
      await expect(menu).toHaveCount(0);
      await expect(notice).toBeVisible();
    }
    await tap(type);
    await expect(menu).toBeVisible();
    await waitForCanvasToSettle(page);
    await page.screenshot({ path: info.outputPath("draft-menu.png") });
    await tap(page.getByRole("button", { name: "消费", exact: true }).last());
    await waitForCanvasToSettle(page);
    await expect(tagged("cash.draft.record_type")).toHaveAccessibleName("流水类型");
    await expect(tagged("cash.draft.record_type")).toContainText("消费");
    await expect(tagged("cash.draft.record_subtype")).toHaveCount(0);
    await expect(typeHint).toHaveCount(0);
    await expect(accountHint).toBeVisible();
    await expect(notice).toContainText("请补充账户");
    await expect(notice).not.toContainText("流水类型");
    await waitForCanvasToSettle(page);
    await page.screenshot({ path: info.outputPath("draft-type-compact.png") });
    await tap(tagged("cash.draft.account_id"));
    await tap(tagged("choice-overlay-menu").getByRole("button", { name: "日用钱包" }));
    await expect(accountHint).toHaveCount(0);
    await expect(notice).toContainText("修改尚未保存");
    await waitForCanvasToSettle(page);
    await page.screenshot({ path: info.outputPath("draft-complete-compact.png") });
    for (const width of [960, 390]) {
      await page.setViewportSize({ width, height: 844 });
      await waitForCanvasToSettle(page);
      await expect(tagged("cash.draft.record_type")).toContainText("消费");
      await expect(tagged("cash.draft.account_id")).toContainText("日用钱包");
      await expect(notice).toContainText("修改尚未保存");
    }
    await tap(tagged("cash.draft.record_type"));
    await clickStableComposeTarget(page, tagged("choice-overlay-menu").getByRole("button", { name: "未提供" }));
    await expect(notice).toContainText("请补充流水类型");
    await expect(notice).not.toContainText("账户");
    await click("ledger.record-panel.close");
    await expect(page.getByText("放弃修改", { exact: true }).last()).toBeVisible();
  });
});

test("本机保存恢复信息失败时保留导入结果，重试不重新提交", async ({ page }, info) => {
  await page.setViewportSize({ width: 960, height: 900 });
  const { workspace } = await prepareWorkspace(page);
  await previewUnmappedFile(page, workspace, [
    "2026-03-05 11:02:00,购物,日用品,支出,20,余额,交易成功,receipt-save",
  ]);
  const tagged = (id: string) => page.locator(`[id="${id}"]:visible`).last();
  let writes = 0;
  page.on("request", request => {
    if (request.url().endsWith("/cash-import/plans/confirm")) writes++;
  });
  await page.evaluate(() => {
    const save = Storage.prototype.setItem;
    Storage.prototype.setItem = function (key, value) {
      if (key.endsWith(":online") && value.startsWith("{") && JSON.parse(value).kind === "receipt") {
        Storage.prototype.setItem = save;
        throw new DOMException("Synthetic quota failure", "QuotaExceededError");
      }
      save.call(this, key, value);
    };
  });
  await clickStableComposeTarget(page, tagged("cash.import.confirm"));
  const error = page.getByText("导入已完成，本机未能保存恢复信息。请重试。");
  await expect(error).toBeVisible();
  await expect(page.getByText(/未能读取本次待处理/)).toHaveCount(0);
  const kind = () => page.evaluate(() => {
    const key = Object.keys(localStorage).find(k => k.endsWith(":online"));
    return key && JSON.parse(localStorage.getItem(key)!).kind;
  });
  expect(await kind()).toBe("submission");
  await waitForCanvasToSettle(page);
  await page.screenshot({ path: info.outputPath("receipt-storage.png") });
  await clickStableComposeTarget(page, tagged("cash.import.result.retry"));
  await expect(tagged("cash.import.pending-guide")).toBeVisible();
  await expect(error).toHaveCount(0);
  expect(await kind()).toBe("receipt");
  expect(writes).toBe(1);
});

test("预览会话过期后停用确认并允许关闭", async ({ page }) => {
  await page.setViewportSize({ width: 960, height: 900 });
  const { workspace } = await prepareWorkspace(page);
  await page.route("**/cash-import/plans/items", route =>
    route.fulfill({ status: 410, json: { error: { code: "import_batch_expired" } } }));
  await previewUnmappedFile(page, workspace, [
    "2026-03-05 11:02:00,购物,日用品,支出,20,余额,交易成功,expired",
  ]);
  const ended = page.locator('[id="cash.import.ended"]:visible');
  await expect(ended).toContainText("预览已过期");
  await expect(page.locator('[id="cash.import.confirm"]:visible, [id="cash.import.restart"]:visible')).toHaveCount(0);
  await clickStableComposeTarget(page, ended.getByText("关闭", { exact: true }));
  await expect(page.locator('[id="cash.import.close"]:visible')).toHaveCount(0);
});
