import { chromium, expect, test, type BrowserContext, type Locator, type Page } from "@playwright/test";
import { createHash } from "node:crypto";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { captureBrowserDiagnostics, clickStableComposeTarget, installComposeApiFixtures, stableComposeBounds, typeIntoComposeInput } from "./compose-fixtures";

// Each persistent context belongs to a separate browser process and has its own trace.
test.use({ trace: "off" });

function isCashImportPreviewWorker(worker: { url(): string }) {
  const url = new URL(worker.url());
  return !url.hash && /^\/cash-import-worker\/assets\/[a-f0-9]{64}\/entry\.mjs$/.test(url.pathname);
}

test("现金导入 Worker 在浏览器断网后可取消并重建", async ({ page, context }) => {
  await page.goto("/health");
  const clientUrl = "/cash-import-worker/client.mjs";
  const warming = page.waitForEvent("worker", { predicate: isCashImportPreviewWorker });
  await page.evaluate(async (url) => { await import(url); }, clientUrl);
  const original = await warming;
  await expect.poll(() => original.evaluate(() => typeof self.onmessage)).toBe("function");
  const count = 1_000;
  const ledgerSeq = "9007199254740993";
  const payload = syntheticPreviewPayload(count, ledgerSeq);
  await context.setOffline(true);
  const restarting = page.waitForEvent("worker", { predicate: isCashImportPreviewWorker });
  const result = await page.evaluate(async ({ clientUrl, payload }) => {
    const { openPreview, readPreview, freezeConfirmation, inspectBatch } = await import(clientUrl);
    const cancelled = openPreview(payload);
    cancelled.cancel();
    await cancelled.result.catch(() => {});
    let frames = 0;
    let clicks = 0;
    let complete = false;
    const countFrame = () => {
      if (complete) return;
      frames++;
      requestAnimationFrame(countFrame);
    };
    requestAnimationFrame(countFrame);
    document.body.addEventListener("click", () => clicks++, { once: true });
    setTimeout(() => document.body.click(), 20);
    const response = await openPreview(payload).result;
    complete = true;
    const header = JSON.parse(response.header);
    const page = JSON.parse((await readPreview(JSON.stringify({ mode: "items", start: 50, limit: 50 }), response.items).result).payload);
    const detail = JSON.parse((await readPreview(JSON.stringify({ mode: "detail", id: header.items[0].preview_item_id }),
      response.detail).result).payload);
    const frozen = await freezeConfirmation(response.confirmation).result;
    const writeSet = JSON.parse(frozen.body);
    if (JSON.parse(frozen.resultInput).version !== 1) throw new Error("Missing frozen result material");
    const legacyBatch = await inspectBatch(JSON.stringify(["preserved UTF-16: \uD800"])).result;
    const invalidBatch = await inspectBatch('{"version":1,"files":[],"attempt":"2"}').result;
    return { legacyBatch, invalidBatch, frames, clicks, ledgerSeq: writeSet.base_ledger_seq, rows: writeSet.changes.transactions.length,
      exactAmount: writeSet.changes.transactions.every((row: { values: { amount: string } }) => row.values.amount === "-10.0001"),
      headerChars: response.header.length, firstPage: header.items.length, secondPage: page.items.length, total: page.total_count,
      detailMatches: detail.preview_item_id === header.items[0].preview_item_id,
      shared: response.confirmation.metadata instanceof SharedArrayBuffer && response.confirmation.body instanceof SharedArrayBuffer
        && JSON.parse(new TextDecoder().decode(new Uint8Array(response.confirmation.body).slice())) === frozen.body && response.items instanceof SharedArrayBuffer };
  }, { clientUrl, payload });
  expect(await restarting).not.toBe(original);
  expect(result).toMatchObject({ ledgerSeq, rows: count, clicks: 1, exactAmount: true, firstPage: 50, secondPage: 50,
    total: count, detailMatches: true, shared: true,
    legacyBatch: { files: ["preserved UTF-16: \uD800"], attempt: 0 },
    invalidBatch: { code: "internal_error", phase: "inspectBatch" } });
  expect(result.headerChars).toBeLessThan(100_000);
  expect(result.frames).toBeGreaterThan(1);
});

function syntheticPreviewPayload(count: number, ledgerSeq: string) {
  const method = "支付宝余额";
  const owner = "synthetic";
  const source = "alipay";
  const sourceAccountRef = createHash("sha256")
    .update(JSON.stringify(["funding-group-v1", source, "payment_method", owner, method])).digest("hex");
  const rows = Array.from({ length: count }, (_, i) => {
    const id = `TEST-${i}`;
    return {
      position: i + 1,
      fields: {
        amount: "-10.0001", currency: "CNY", occurred_at: "2026-08-15T02:00:00Z",
        record_type: "consumption", record_subtype: "not_applicable", counterparty: `合成商户 ${i}`,
        note: "合成账单", source_payload: { 交易订单号: id, "收/付款方式": method, "收/支": "支出", 交易状态: "交易成功" },
      },
      payment_method: method, provider_id: id, issue_codes: [], error_code: null, disposition: "normalized",
      source_account_identifier: null, document_position: null,
      source_explanation: { txn_id: id, payment_method: method, platform_status: "交易成功", _alipay_direction: "支出" },
    };
  });
  const facts = {
    accounts: [{ id: "10", name: "合成账户", type: "cash", active: true, currencies: ["CNY"], revision: ledgerSeq }],
    account_aliases: [], statement_account_mappings: [], cash_categories: [], cash_transactions: [],
    cash_transaction_components: [], cash_source_bindings: [], cash_source_empty_pages: [], transaction_relations: [],
    cash_relation_candidates: [], cash_transaction_issues: [], cash_issue_candidates: [], cash_entries: [],
    cash_entry_members: [], cash_investment_funding_relations: [], category_directory_revision: "0",
  };
  return JSON.stringify({
    files: [{
      fileRef: "f", digest: "f".repeat(64), status: "parsed", filename: "synthetic.csv", size: count, sourceType: source,
      document: {
        source_type: source, table_key: "csv", parser_version: "p", rows, source_account_identifier: owner,
        source_account_label: null, coverage: { start: null, end: null, complete: false, evidence: "", filters: {}, strategyVersion: "v" },
        declared_count: count, observed_count: count, source_nickname: null,
      },
    }],
    snapshot: { workspace_id: "w", ledger_seq: ledgerSeq, rules_version: "cash-rules-v1", facts },
    planId: "synthetic", batchId: "batch", revision: 2, timezone: "Asia/Shanghai",
    choices: {
      account_selections: [{ source_account_ref: sourceAccountRef, account_id: "10", expected_account_revision: "$EXACT_REVISION" }],
      row_choices: [], relation_choices: [], entry_choices: [],
    },
  }).replace('"$EXACT_REVISION"', ledgerSeq);
}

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

test("导入补币种后按原修订撤销账户改动", async ({ page, baseURL }, info) => {
  await page.setViewportSize({ width: 1440, height: 1100 });
  const authentication = await page.request.post(`${baseURL}/api/v1/auth/register`, {
    data: { email: `account-compensation-${crypto.randomUUID()}@example.invalid`, password: "Synthetic account password" },
  });
  expect(authentication.ok()).toBe(true);
  const { access_token: token } = await authentication.json();
  const headers = { Authorization: `Bearer ${token}` };
  const createdWorkspace = await page.request.post(`${baseURL}/api/v1/auth/workspaces`, { headers, data: { name: "账户撤销验证" } });
  expect(createdWorkspace.ok()).toBe(true);
  const { active_workspace_id: workspace } = await createdWorkspace.json();
  const seeded = await page.request.post(`${baseURL}/api/v1/accounts?workspace_id=${workspace}`, {
    headers: { ...headers, "Idempotency-Key": crypto.randomUUID() },
    data: { name: "本地外币账户", type: "cash", currencies: ["USD"] },
  });
  expect(seeded.ok()).toBe(true);
  const account = await seeded.json();
  await page.addInitScript(value => localStorage.setItem("finance-tracker:session-token", value), token);
  await page.goto(`/w/${workspace}/cash-import`);
  const tagged = (id: string) => page.locator(`[id="${id}"]:visible`).last();
  const click = (id: string) => clickStableComposeTarget(page, tagged(id));
  const chooser = page.waitForEvent("filechooser");
  await click("cash.import.add-files");
  await (await chooser).setFiles({ name: "account-undo.csv", mimeType: "text/csv", buffer: Buffer.from(feedbackCsv) });
  const review = await openImportAccountStep(page, tagged("cash.import.to-accounts"));
  const group = page.locator('[id^="cash.import.account-group-"]:visible').last();
  await expect(review).toBeEnabled();
  const bounds = (await review.boundingBox())!;
  const closeBounds = (await tagged("cash.import.close").boundingBox())!;
  await clickStableComposeTarget(page, group.locator('[id^="cash.import.account-"]:visible').last());
  const menu = page.locator('[id="choice-overlay-menu"]:visible').last();
  await clickStableComposeTarget(page, menu.getByText("本地外币账户", { exact: true }).last());
  await waitForCanvasToSettle(page);
  const ensure = page.waitForResponse(response => new URL(response.url()).pathname === "/api/v1/cash-import/accounts/currency-requirements");
  await page.mouse.click(bounds.x + bounds.width - 16, bounds.y + bounds.height / 2);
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
  expect(writes).toEqual([{ method: "PATCH", revision: updated.account_revision, patch: { currencies: ["USD"] } }]);
  const restored = await page.request.get(`${baseURL}${path}?workspace_id=${workspace}`, { headers });
  expect(restored.ok()).toBe(true);
  expect((await restored.json()).currencies).toEqual(["USD"]);

});

test("读取账单期间点击关闭在当前导入任务提示一次，原读取继续", async ({ page }) => {
  await installComposeApiFixtures(page);
  await page.addInitScript(() => {
    const post = Worker.prototype.postMessage;
    Worker.prototype.postMessage = function (message, transfer) {
      if (message.operation === "captureFile" && message.payload.file.name === "snackbar-import.csv") {
        Object.assign(window, { releaseImportRead: () => post.call(this, message, transfer ?? []) });
        return;
      }
      return post.call(this, message, transfer ?? []);
    };
  });
  await page.goto("/w/workspace-1/cash-import");
  const diagnostics = captureBrowserDiagnostics(page);
  const chooser = page.waitForEvent("filechooser");
  await clickStableComposeTarget(page, page.locator('[id="cash.import.add-files"]').last());
  await (await chooser).setFiles({ name: "snackbar-import.csv", mimeType: "text/csv", buffer: Buffer.from(feedbackCsv) });
  await page.waitForFunction(() => "releaseImportRead" in window);

  await clickStableComposeTarget(page, page.locator('[id="cash.import.close"]').last());
  const notice = page.locator('[id="cash.import.file-notice"]').last();
  await expect(notice.getByText("请等待当前操作完成。")).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(notice.getByText("请等待当前操作完成。")).toHaveCount(1);
  await page.screenshot({ path: "/tmp/compose-snackbar-import-busy-390.png" });

  await page.evaluate(() => (window as Window & { releaseImportRead: () => void }).releaseImportRead());
  await expect(page.locator('[id="cash.import.to-accounts"]').last()).toBeEnabled();
  await expect(notice.getByText("请等待当前操作完成。")).toHaveCount(0);
  await expect(page.locator('[id="cash.import.task"]').last()).toBeVisible();
  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
});

test("新建账户重试沿用原保存，返回时刷新账户列表", async ({ page }) => {
  await page.setViewportSize({ width: 960, height: 900 });
  await installComposeApiFixtures(page);
  let finishSave!: () => void;
  const waiting = new Promise<void>(resolve => { finishSave = resolve; });
  let directoryReads = 0;
  const writes: Array<{ key: string | undefined; body: string | null }> = [];
  await page.route(url => url.pathname === "/api/v1/cash-mutations/receipts/by-key", route =>
    route.fulfill({ status: 404, json: { error: { code: "receipt_not_found" } } }));
  await page.route(url => url.pathname === "/api/v1/ledger/version", route => {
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
    await page.goto("/w/workspace-1/cash-import");
    const chooser = page.waitForEvent("filechooser");
    await clickStableComposeTarget(page, tagged("cash.import.add-files"));
    await (await chooser).setFiles({ name: "account-feedback.csv", mimeType: "text/csv", buffer: Buffer.from(feedbackCsv) });
    const next = tagged("cash.import.to-accounts");
    await openImportAccountStep(page, next);
    const group = page.locator('[id^="cash.import.account-group-"]:visible').first();
    await expect(group).toBeVisible();
    const picker = group.locator('[id^="cash.import.account-"]:visible').first();
    await expect(picker).toBeVisible();
    const pickerBounds = (await picker.boundingBox())!;
    await clickStableComposeTarget(page, picker);
    const create = page.getByText("＋新建账户", { exact: true }).last();
    await expect(create).toBeVisible();
    const createBounds = (await create.boundingBox())!;
    await clickStableComposeTarget(page, create);
    await clickStableComposeTarget(page, tagged("cash.import.account-form.save"));
    await expect.poll(() => writes.length).toBe(1);
    await expect(tagged("cash.import.account-form.progress")).toBeVisible();
    await expect(page.getByText(/账户操作结果待核实/)).toHaveCount(0);
    await expect(tagged("cash.import.account-form.resolve")).toHaveCount(0);
    await page.screenshot({ path: "/tmp/compose-progress-account-960.png" });
    finishSave();
    await expect(tagged("cash.import.account-form.progress")).toHaveCount(0);
    await expect(page.getByText("保存遇到问题，请重试。")).toBeVisible();
    await expect(tagged("cash.import.account-form.resolve")).toHaveCount(0);
    await clickStableComposeTarget(page, tagged("cash.import.account-form.save"));
    await expect.poll(() => writes.length).toBe(2);
    expect(writes[0].key).toBeTruthy();
    expect(writes[1]).toEqual(writes[0]);
    await expect(page.getByText("保存遇到问题，请重试。")).toBeVisible();
    await page.screenshot({ path: "/tmp/compose-account-network-retry.png" });
    const priorReads = directoryReads;
    const refreshed = page.waitForResponse(response => new URL(response.url()).pathname === "/api/v1/ledger/version");
    await clickStableComposeTarget(page, tagged("cash.import.account-form.close"));
    await (await refreshed).finished();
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

async function holdImportTable(table: "cash_transactions" | "cash_import_confirmations") {
  const database = new URL(process.env.FT_TEST_POSTGRES_URL ?? "");
  if (database.protocol !== "postgresql:" || database.hostname !== "127.0.0.1" || !database.pathname.endsWith("_test"))
    throw new Error("An explicit loopback PostgreSQL _test database is required");
  const child = spawn("psql", ["-XqAt", "-v", "ON_ERROR_STOP=1", database.href], { stdio: ["pipe", "pipe", "pipe"] });
  const exited = once(child, "exit");
  try {
    const acquired = new Promise<void>((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error("PostgreSQL test lock was not acquired")), 5_000);
      child.stdout.on("data", (data) => { if (data.toString().includes("ft-lock-acquired")) { clearTimeout(timer); resolve(); } });
      child.once("error", (error) => { clearTimeout(timer); reject(error); });
    });
    child.stdin.write(`BEGIN; LOCK TABLE ${table} IN SHARE MODE;\n\\echo ft-lock-acquired\n`);
    await acquired;
    return { release: async () => {
      if (child.exitCode !== null) return;
      child.stdin.end("ROLLBACK;\n\\q\n");
      expect((await exited)[0]).toBe(0);
    } };
  } catch (error) {
    child.kill();
    await exited;
    throw error;
  }
}

for (const scenario of ["normal", "conflict", "completion", "size-refusal", "cancel-confirmation", "commit-during-dialog", "result-mixed", "result-duplicate", "result-skipped", "archive-worker", "snapshot-worker"]) {
const recheckAfterConflict = scenario === "conflict";
const unchangedAfterConflict = scenario === "rebase" || scenario === "rebase-worker";
const interruptCompletion = scenario === "completion";
const interruptArchive = scenario === "archive-worker";
const interruptSnapshot = scenario === "snapshot-worker";
const resultFixture = scenario === "result-mixed"
  ? { created_posted: 0, updated_posted: 0, duplicate: 42, saved_draft: 0, finalized_draft: 1, skipped: 3 }
  : scenario === "result-duplicate"
    ? { created_posted: 0, updated_posted: 0, duplicate: 1170, saved_draft: 0, finalized_draft: 0, skipped: 0 }
    : null;
const finishWhileDialog = scenario === "commit-during-dialog" || scenario === "result-skipped" || resultFixture !== null;
test(scenario === "result-skipped" ? "导入结果按实际原因解释跳过并可重开" : scenario === "result-mixed" ? "导入结果显示非零提示卡" : scenario === "result-duplicate" ? "纯重复导入结果显示数量和短横线" : scenario === "commit-during-dialog" ? "打开取消弹窗时已入账会自动显示导入结果" : scenario === "cancel-confirmation" ? "异步现金导入确认取消后可重开查看结果" : scenario === "size-refusal" ? "确认明确超限后回到原批次调整文件" : `新登录后离线解析和核对 CSV${recheckAfterConflict ? "，冲突后重新核对" : unchangedAfterConflict ? (scenario === "rebase-worker" ? "，重算 Worker 崩溃后继续保存" : "，无关账本变更后后台重算") : interruptCompletion ? "，已保存后恢复结果整理" : interruptArchive ? "，归档 Worker 崩溃后恢复结果" : interruptSnapshot ? "，快照 Worker 崩溃后重新打开继续整理" : scenario === "pack-fence" ? "，封装写集时会话代次变化停止写入" : ""}，联网保存原写集并离线冷启动账本与结果`, async ({ baseURL }, info) => {
  test.skip(!!process.env.CI, "Canvas import account-picker timing differs on CI runners; covered by local runs and shared import tests");
  test.setTimeout(180_000);
  if (!baseURL) throw new Error("A real Kotlin backend preview is required");
  const profile = await mkdtemp(join(tmpdir(), "ft-local-import-"));
  const launch = () => chromium.launchPersistentContext(profile, {
    headless: true, viewport: { width: 1440, height: 1100 }, locale: "zh-CN", timezoneId: "Asia/Shanghai",
    ...(process.env.PLAYWRIGHT_CHROME_PATH ? { executablePath: process.env.PLAYWRIGHT_CHROME_PATH } : {}),
  });
  let context: BrowserContext | undefined;
  let tracePart = 0;
  let tracing = false;
  const stopTrace = async () => {
    if (!context || !tracing) return;
    const name = `application-trace-${tracePart++}`;
    const path = info.outputPath(`${name}.zip`);
    await context.tracing.stop({ path });
    tracing = false;
    await info.attach(name, { path, contentType: "application/zip" });
  };
  try {
  context = await launch();
  await context.tracing.start({ screenshots: true, snapshots: true, sources: true });
  tracing = true;
  let page = context.pages()[0] ?? await context.newPage();
  await page.setViewportSize({ width: 1440, height: 1100 });
  const email = `local-import-${crypto.randomUUID()}@example.invalid`;
  const password = `Import-${crypto.randomUUID()}`;
  const authentication = await page.request.post(`${baseURL}/api/v1/auth/register`, { data: { email, password } });
  expect(authentication.status()).toBe(200);
  const { access_token: setupToken } = await authentication.json();
  const setupHeaders = { Authorization: `Bearer ${setupToken}` };
  const createdWorkspace = await page.request.post(`${baseURL}/api/v1/auth/workspaces`, {
    headers: setupHeaders, data: { name: "本地导入验证" },
  });
  expect(createdWorkspace.status()).toBe(200);
  const workspaceSession = await createdWorkspace.json();
  const workspace = workspaceSession.active_workspace_id;
  expect(workspace).toBeTruthy();
  const account = await page.request.post(`${baseURL}/api/v1/accounts`, {
    headers: { ...setupHeaders, "Idempotency-Key": crypto.randomUUID() },
    data: { name: "本地导入现金", type: "cash", currencies: ["CNY"] },
  });
  expect(account.status()).toBe(201);
  const accountId = (await account.json()).account_id;
  let diagnostics = captureBrowserDiagnostics(page, { expectedErrorStatuses: [404] });
  const oldImportRequests: string[] = [];
  const writeKeys: string[] = [];
  const receiptLookupKeys: string[] = [];
  const statusLookupKeys: string[] = [];
  const observeRequests = (target: Page) => target.on("request", (request) => {
    const path = new URL(request.url()).pathname;
    if (/\/cash-import\/(sessions|plans)(?:\/|$)/.test(path)) oldImportRequests.push(path);
    if (path === "/api/v1/cash-import/write-set/receipt/pages") receiptLookupKeys.push(request.headers()["idempotency-key"] ?? "");
    if (path === "/api/v1/cash-import/write-set/status") statusLookupKeys.push(request.headers()["idempotency-key"] ?? "");
    if (request.method() === "POST" && path === "/api/v1/cash-import/write-set") {
      writeKeys.push(request.headers()["idempotency-key"] ?? "");
    }
  });
  observeRequests(page);
  await page.goto(`${baseURL}/w/${workspace}/cash-import`);
  await expect(page.locator('[id="auth.email"]')).toHaveCount(1);
  await typeIntoComposeInput(page, '[id="auth.email"]', email);
  await typeIntoComposeInput(page, '[id="auth.password"]', password);
  await clickStableComposeTarget(page, page.locator('[id="auth.submit"]:visible').last());
  await expect(page.locator('[id="cash.import.task"]:visible')).toHaveCount(1, { timeout: 30_000 });

  // Catalogs already use the verified local snapshot while online list/detail migration continues.
  const onlineCatalogRequests: string[] = [];
  const blockRemoteCatalogs = async (route: import("@playwright/test").Route) => {
    const url = new URL(route.request().url());
    if (route.request().method() === "GET" && (url.pathname === "/api/v1/cash-categories"
      || url.pathname === "/api/v1/cash-ledger/options"
      || url.pathname === "/api/v1/accounts" && url.searchParams.get("view") === "cash")) {
      onlineCatalogRequests.push(url.pathname);
      return route.abort("failed");
    }
    return route.continue();
  };
  await context.route("**/api/**", blockRemoteCatalogs);
  await page.goto(`${baseURL}/w/${workspace}/`);
  await expect(page.locator('[id="ledger.empty"]:visible')).toHaveCount(1);
  await clickStableComposeTarget(page, page.locator('[id="ledger.more-filters"]:visible').last());
  const details = page.locator('[id="ledger.filter.details"]:visible').last();
  await expect(details).toBeVisible();
  const onlineAccount = details.locator('[id="ledger.filter.account"]:visible').last();
  await expect(onlineAccount).toBeInViewport();
  await clickStableComposeTarget(page, onlineAccount);
  await expect(page.locator('[id="choice-overlay-menu"]:visible').last()
    .getByText("本地导入现金", { exact: true })).toBeVisible();
  await page.screenshot({ path: info.outputPath("local-csv-online-local-accounts.png") });
  expect(onlineCatalogRequests).toEqual([]);
  await context.unroute("**/api/**", blockRemoteCatalogs);
  await page.goto(`${baseURL}/w/${workspace}/cash-import`);
  await expect(page.locator('[id="cash.import.task"]:visible')).toHaveCount(1);
  diagnostics = captureBrowserDiagnostics(page, { expectedErrorStatuses: [404] });

  const offlineRequests: string[] = [];
  const completionFailures: string[] = [];
  let blockCompletionRefresh = false;
  await page.route("**/api/**", (route) => {
    offlineRequests.push(new URL(route.request().url()).pathname);
    return route.abort("failed");
  });
  const skippedRows = scenario === "result-skipped" ? [
    "2026-08-15 11:00:00,日用百货,合成商户,account,未付款账单,不计收支,20.00,,交易关闭,0000130,merchant-2",
    "2026-08-15 12:00:00,日用百货,合成商户,account,未付款账单,不计收支,30.00,,已关闭,0000131,merchant-3",
    "2026-08-15 13:00:00,信用借还,合成商户,account,还款,不计收支,10.00,,还款失败,0000132,merchant-4",
  ] : [];
  const paidRow = "2026-08-15 10:00:00,日用百货,合成商户,account,合成商品,支出,20.00,支付宝余额,交易成功,0000123,merchant-1";
  const duplicateRows = scenario === "result-skipped" ? [paidRow] : [];
  const csv = [
    "支付宝交易记录明细查询", "支付宝账户：[synthetic@example.test]",
    "起始时间：[2026-08-01 00:00:00] 终止时间：[2026-08-31 23:59:59]", "交易类型：[全部]", `共${1 + duplicateRows.length + skippedRows.length}笔记录`,
    "交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号",
    paidRow,
    ...duplicateRows,
    ...skippedRows,
  ].join("\n");
  const previewWorker = () => page.workers().find(isCashImportPreviewWorker);
  await expect.poll(() => previewWorker()?.evaluate(() => typeof self.onmessage)).toBe("function");
  if (scenario === "normal") {
    await previewWorker()!.evaluate(() => {
      const handle = self.onmessage!;
      self.onmessage = function (event) {
        if (event.data?.operation === "captureFile" && event.data.payload.file.name === "retry.csv") {
          throw new Error("synthetic file Worker crash");
        }
        return handle.call(this, event);
      };
    });
  }
  const chooser = page.waitForEvent("filechooser");
  await clickStableComposeTarget(page, page.locator('[id="cash.import.add-files"]:visible').last());
  const files = [{ name: "synthetic.csv", mimeType: "text/csv", buffer: Buffer.from(csv) }];
  if (scenario === "normal") files.push({ name: "retry.csv", mimeType: "text/csv",
    buffer: Buffer.from(csv.replace("0000123,merchant-1", "0000124,merchant-2")) });
  await (await chooser).setFiles(files);
  if (scenario === "normal") {
    const readyFile = (name: string) => page.locator('[id^="cash.import.file-"]:visible')
      .filter({ hasText: name });
    const retryFile = page.locator('[id^="cash.import.local-file-"]:visible')
      .filter({ hasText: "retry.csv" }).locator('[id^="cash.import.retry-local-"]:visible');
    await expect(retryFile).toBeVisible();
    await expect(readyFile("synthetic.csv")).toBeVisible();
    expect(writeKeys).toEqual([]);
    await page.screenshot({ path: info.outputPath("local-csv-file-worker-failed.png") });
    await clickStableComposeTarget(page, retryFile);
    await expect(readyFile("retry.csv")).toBeVisible();
    await expect(readyFile("synthetic.csv")).toBeVisible();
    await clickStableComposeTarget(page, readyFile("retry.csv").locator('[id^="cash.import.remove-file-"]:visible'));
  }
  await expect(page.locator('[id^="cash.import.remove-file-"]:visible')).toHaveCount(1);
  const next = page.locator('[id="cash.import.to-accounts"]:visible').last();
  await expect(next).toBeEnabled();
  await clickStableComposeTarget(page, next);
  const group = page.locator('[id^="cash.import.account-group-"]:visible');
  await expect(group).toHaveCount(1, { timeout: 30_000 });
  const review = page.locator('[id="cash.import.review"]:visible').last();
  await expect(review).toBeVisible({ timeout: 30_000 });
  const reviewBounds = await review.boundingBox();
  if (!reviewBounds) throw new Error("Missing review action bounds before opening the account popup");
  if (scenario !== "result-skipped") {
    const picker = group.locator('[id^="cash.import.account-"]:visible').last();
    await clickStableComposeTarget(page, picker);
    const menu = page.locator('[id="choice-overlay-menu"]:visible').last();
    await clickStableComposeTarget(page, menu.getByText("本地导入现金", { exact: true }).last());
  }
  // CMP-10623 can leave the disposed popup in the exported semantics mirror.
  // Click the previously measured real canvas action after the popup finishes closing.
  await waitForCanvasToSettle(page);
  await expect.poll(() => previewWorker()?.evaluate(() => typeof self.onmessage)).toBe("function");
  const crashWorker = scenario === "normal" ? previewWorker() : undefined;
  const crashed = crashWorker && new Promise<void>((resolve) => crashWorker.once("close", () => resolve()));
  await crashWorker?.evaluate(() => {
    self.onmessage = () => { throw new Error("synthetic preview Worker crash"); };
  });
  const clickReviewAction = () => page.mouse.click(reviewBounds.x + reviewBounds.width - 16, reviewBounds.y + reviewBounds.height / 2);
  await clickReviewAction();
  if (crashed) {
    await crashed;
    await waitForCanvasToSettle(page);
    expect(writeKeys).toEqual([]);
    await page.screenshot({ path: info.outputPath("local-csv-worker-failed.png") });
    // The retry occupies the same trailing action slot. The stale popup semantics
    // can still hide that slot from locators after the canvas has closed the popup.
    const restarted = page.waitForEvent("worker", { predicate: (worker) => worker.url() === crashWorker?.url() });
    await clickReviewAction();
    await restarted;
  }
  await waitForCanvasToSettle(page);
  expect(offlineRequests.filter((path) => path !== "/api/v1/auth/session")).toEqual([]);
  expect(writeKeys).toEqual([]);
  await page.screenshot({ path: info.outputPath("local-csv-offline-review.png") });

  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
  await page.reload();
  const restoredNext = page.locator('[id="cash.import.to-accounts"]:visible').last();
  await expect(restoredNext).toBeEnabled({ timeout: 30_000 });
  await clickStableComposeTarget(page, restoredNext);
  await expect(page.locator('[id^="cash.import.account-group-"]:visible')).toHaveCount(1);
  const restoredReview = page.locator('[id="cash.import.review"]:visible').last();
  await expect(restoredReview).toBeEnabled();
  // Startup deliberately verifies the session while disconnected. Account preparation
  // and a new local preview must issue no requests after the cached task is restored.
  const restoredRequestCount = offlineRequests.length;
  await expect.poll(() => previewWorker()?.evaluate(() => typeof self.onmessage)).toBe("function");
  await context.setOffline(true);
  try {
    await clickStableComposeTarget(page, restoredReview);
    await expect(page.locator('[id="cash.import.confirm"]:visible').last()).toBeDisabled();
  } finally {
    await context.setOffline(false);
  }
  await expect(page.getByText("当前断网，只能浏览本地数据；联网后将重新同步", { exact: true }).last()).toBeVisible();
  const blockedConfirm = await page.locator('[id="cash.import.confirm"]:visible').last().boundingBox();
  if (!blockedConfirm) throw new Error("Missing disabled confirmation bounds");
  await page.mouse.click(blockedConfirm.x + blockedConfirm.width / 2, blockedConfirm.y + blockedConfirm.height / 2);
  await waitForCanvasToSettle(page);
  expect(offlineRequests.slice(restoredRequestCount).filter((path) => path !== "/api/v1/auth/session")).toEqual([]);
  expect(writeKeys).toEqual([]);
  await page.screenshot({ path: info.outputPath("local-csv-offline-restored-review.png") });
  diagnostics = captureBrowserDiagnostics(page, { expectedErrorStatuses: [404] });

  if (scenario === "normal") {
    // HTTP authentication can succeed while restoration of the new local owner fails.
    const unavailableFacts = "**/api/v1/ledger/version**";
    await page.route(unavailableFacts, (route) => route.fulfill({ status: 503,
      json: { error: { code: "snapshot_unavailable" } } }));
    await page.unroute("**/api/**");
    await expect(page.getByText("连接尚未就绪，请重试", { exact: true }).last()).toBeVisible({ timeout: 20_000 });
    await expect(page.locator('[id="cash.import.confirm"]:visible').last()).toBeDisabled();
    await expect(page.locator('[id="cash.import.close"]:visible').last()).toBeEnabled();
    expect(writeKeys).toEqual([]);
    await page.screenshot({ path: info.outputPath("local-csv-reconnect-local-unavailable.png") });
    await page.unroute(unavailableFacts);
    diagnostics = captureBrowserDiagnostics(page, { expectedErrorStatuses: [404] });
  } else {
    await page.unroute("**/api/**");
  }
  await page.reload();
  // Reconnection verifies the session and restores preparation; it cannot send the old runtime plan.
  await expect(page.locator('[id="cash.import.to-accounts"]:visible').last()).toBeEnabled();
  expect(writeKeys).toEqual([]);
  await clickStableComposeTarget(page, page.locator('[id="cash.import.to-accounts"]:visible').last());
  const accountContent = finishWhileDialog || scenario === "cancel-confirmation"
    ? await stableComposeBounds(page, page.locator('[id="cash.import.mapping-step"]:visible').last())
    : null;
  await clickStableComposeTarget(page, page.locator('[id="cash.import.review"]:visible').last());
  await expect(page.locator('[id="cash.import.confirm"]:visible').last()).toBeEnabled();
  if (scenario === "result-skipped") {
    await expect(page.getByRole("button", { name: "处理明细", exact: true })).toHaveCount(0);
    const reviewRow = page.locator('[id^="ledger.record-import-"]:visible').last();
    const completeDetails = page.locator('[id^="ledger.record-action-import-"]:visible');
    await expect(reviewRow).toContainText("草稿待补充");
    await expect(completeDetails).toHaveCount(0);
    await page.screenshot({ path: info.outputPath("cash-import-review-wide.png") });
    await clickStableComposeTarget(page, reviewRow);
    const detail = page.locator('[id="cash.import.detail"]:visible').last();
    await expect(detail.locator('[id="cash.import.sources"]:visible')).toBeVisible();
    await expect(detail.getByRole("textbox")).toHaveCount(0);
    await expect(detail.getByRole("button", { name: "保存", exact: true })).toHaveCount(0);
    await page.keyboard.press("Escape");
    await expect(detail).toHaveCount(0);
    await page.setViewportSize({ width: 390, height: 844 });
    await stableComposeBounds(page, reviewRow);
    await expect(reviewRow).toContainText("草稿待补充");
    await expect(completeDetails).toHaveCount(0);
    await page.screenshot({ path: info.outputPath("cash-import-review-compact.png") });
    await page.setViewportSize({ width: 1440, height: 1100 });
    await stableComposeBounds(page, reviewRow);
  }
  expect(writeKeys).toEqual([]);
  if (scenario === "size-refusal") {
    diagnostics = captureBrowserDiagnostics(page, { expectedErrorStatuses: [404, 413] });
    await page.route("**/api/v1/cash-import/write-set?*", (route) => route.request().method() === "POST"
      ? route.fulfill({ status: 413, json: { error: { code: "payload_too_large", retryable: false }, commit_state: "not_committed" } })
      : route.continue());
    await clickStableComposeTarget(page, page.locator('[id="cash.import.confirm"]:visible').last());
    await expect(page.locator('[id="cash.import.preview-too-large"]:visible').last())
      .toHaveText("本次导入内容过多，请减少文件后重试。", { timeout: 30_000 });
    expect(writeKeys).toHaveLength(1);
    expect(statusLookupKeys).toEqual(writeKeys);
    expect(receiptLookupKeys).toEqual(writeKeys);
    await expect(page.getByText("synthetic.csv", { exact: true }).last()).toBeAttached();
    await expect(page.locator('[id="cash.import.resolve"]:visible')).toHaveCount(0);
    await page.screenshot({ path: info.outputPath("local-csv-size-refusal.png") });
    return;
  }
  const crashConfirmation = scenario === "normal";
  if (crashConfirmation) {
    await expect.poll(() => previewWorker()?.evaluate(() => typeof self.onmessage)).toBe("function");
    const worker = previewWorker()!;
    await worker.evaluate((failOn) => {
      const handle = self.onmessage!;
      self.onmessage = function (event) {
        if (event.data?.operation === failOn) throw new Error("synthetic confirmation Worker crash");
        return handle.call(this, event);
      };
    }, "freezeConfirmation");
  }
  if (interruptArchive) await page.evaluate(() => {
    const send = Worker.prototype.postMessage;
    let intercepted = false;
    Worker.prototype.postMessage = function (message, transfer) {
      if (!intercepted && message?.operation === "appendArchivePage") {
        intercepted = true;
        queueMicrotask(() => this.dispatchEvent(new ErrorEvent("error", { message: "synthetic result worker crash" })));
        return;
      }
      return send.call(this, message, transfer ?? []);
    };
  });
  if (interruptSnapshot) await page.evaluate(() => {
    const postMessage = Worker.prototype.postMessage;
    Worker.prototype.postMessage = function (message, transfer) {
      if (message?.operation === "appendSnapshotPage") {
        Object.assign(window, { interruptedSnapshot: true });
        queueMicrotask(() => this.dispatchEvent(new ErrorEvent("error", { message: "synthetic snapshot Worker crash" })));
        return;
      }
      return postMessage.call(this, message, transfer ?? []);
    };
  });
  if (interruptCompletion) await page.route("**/api/**", async (route) => {
    const request = route.request();
    const path = new URL(request.url()).pathname;
    if (request.method() === "GET" && path === "/api/v1/cash-import/write-set/receipt/pages") {
      const response = await route.fetch();
      if (response.status() === 200) blockCompletionRefresh = true;
      return route.fulfill({ response });
    }
    if (blockCompletionRefresh && request.method() === "GET" && path === "/api/v1/ledger/snapshot/pages") {
      completionFailures.push(path);
      return route.fulfill({ status: 503, contentType: "application/json",
        body: JSON.stringify({ error: { code: "snapshot_unavailable", retryable: true } }) });
    }
    return route.continue();
  });
  if (recheckAfterConflict) {
    diagnostics = captureBrowserDiagnostics(page, { expectedErrorStatuses: [404, 409] });
    const changed = await page.request.patch(`${baseURL}/api/v1/accounts/by-id/${accountId}?workspace_id=${workspace}`, {
      headers: { ...setupHeaders, "Idempotency-Key": crypto.randomUUID() },
      data: { expected_revision: 1, patch: { name: "本地导入现金已更名" } },
    });
    expect(changed.status()).toBe(200);
    const rejected = page.waitForResponse(async (response) => response.request().method() === "GET"
      && new URL(response.url()).pathname === "/api/v1/cash-import/write-set/status" && response.status() === 200
      && (await response.json()).rejection?.code === "ledger_base_changed");
    await page.mouse.click(1350, 1072);
    expect((await (await rejected).json()).status).toBe("rejected");
    const updatedReview = page.locator('[id="cash.import.review"]:visible').last();
    await expect(updatedReview).toBeEnabled({ timeout: 30_000 });
    await expect(page.locator('[id^="cash.import.account-group-"]:visible')).toHaveCount(1);
    await expect(page.getByText("数据已变化，请返回后重新核对。", { exact: true }).last()).toBeVisible();
    expect(writeKeys).toHaveLength(1);
    await page.screenshot({ path: info.outputPath("local-csv-conflict-recheck.png") });
    const updatedBounds = await updatedReview.boundingBox();
    if (!updatedBounds) throw new Error("Missing review action after a retired request");
    await clickStableComposeTarget(page, page.locator('[id^="cash.import.account-group-"]:visible')
      .locator('[id^="cash.import.account-"]:visible').last());
    await clickStableComposeTarget(page, page.locator('[id="choice-overlay-menu"]:visible').last()
      .getByText(/^本地导入现金(?:已更名)?$/).last());
    await waitForCanvasToSettle(page);
    await page.mouse.click(updatedBounds.x + updatedBounds.width / 2, updatedBounds.y + updatedBounds.height / 2);
    await waitForCanvasToSettle(page);
    expect(writeKeys).toHaveLength(1);
    await page.screenshot({ path: info.outputPath("local-csv-conflict-reviewed.png") });
  }
  if (unchangedAfterConflict) {
    diagnostics = captureBrowserDiagnostics(page, { expectedErrorStatuses: [404, 409] });
    const other = await page.request.post(`${baseURL}/api/v1/accounts`, {
      headers: { ...setupHeaders, "Idempotency-Key": crypto.randomUUID() },
      data: { name: "无关的现金账户", type: "cash", currencies: ["CNY"] },
    });
    expect(other.ok()).toBe(true);
    await page.evaluate((crash) => {
      const rebaseAttempts: string[] = [];
      Object.assign(window, { rebaseAttempts });
      const postMessage = Worker.prototype.postMessage;
      Worker.prototype.postMessage = function (message, transfer) {
        if (message?.operation === "rebaseImport") {
          rebaseAttempts.push(message.payload.base);
          if (crash && rebaseAttempts.length === 1) {
            queueMicrotask(() => this.dispatchEvent(new ErrorEvent("error", { message: "synthetic rebase Worker crash" })));
            return;
          }
        }
        return postMessage.call(this, message, transfer ?? []);
      };
    }, scenario === "rebase-worker");
    if (scenario === "rebase-worker") {
      const rejected = page.waitForResponse(async (response) => response.request().method() === "GET"
        && new URL(response.url()).pathname === "/api/v1/cash-import/write-set/status" && response.status() === 200
        && (await response.json()).rejection?.code === "ledger_base_changed");
      await page.mouse.click(1350, 1072);
      expect((await (await rejected).json()).status).toBe("rejected");
      const resume = page.locator('[id="cash.import.resolve"]:visible').last();
      await expect(resume).toBeEnabled({ timeout: 30_000 });
      expect(writeKeys).toHaveLength(1);
      await page.screenshot({ path: info.outputPath("local-csv-rebase-worker-retry.png") });
    }
  }
  if (scenario === "pack-fence") {
    await page.evaluate(() => {
      const hooks = window as Window & { releasePackedWrite?: () => void; packedWriteReady?: boolean };
      const post = Worker.prototype.postMessage;
      Worker.prototype.postMessage = function (message, transfer) {
        if (message.operation === "packJsonRequest") {
          this.addEventListener("message", event => {
            if (event.data?.requestId === message.requestId && event.data.result?.blob) hooks.packedWriteReady = true;
          }, { once: true });
          hooks.releasePackedWrite = () => post.call(this, message, transfer ?? []);
          return;
        }
        return post.call(this, message, transfer ?? []);
      };
    });
    await page.mouse.click(1350, 1072);
    await page.waitForFunction(() => Boolean((window as Window & { releasePackedWrite?: () => void }).releasePackedWrite));
    await page.evaluate(() => {
      localStorage.setItem("finance-tracker:session-token", "superseded-synthetic-session");
      (window as Window & { releasePackedWrite: () => void }).releasePackedWrite();
    });
    await page.waitForFunction(() => (window as Window & { packedWriteReady?: boolean }).packedWriteReady === true);
    await page.waitForTimeout(750);
    expect(writeKeys).toEqual([]);
    return;
  }
  if (scenario === "cancel-confirmation" || finishWhileDialog) {
    const transactions = await holdImportTable("cash_transactions");
    try {
      const running = page.waitForResponse(async (response) => new URL(response.url()).pathname === "/api/v1/cash-import/write-set/status"
        && response.status() === 200 && (await response.json()).status === "running");
      await page.mouse.click(1350, 1072);
      await running;
      const cancel = page.locator('[id="cash.import.cancel-confirmation"]:visible').last();
      await expect(cancel).toBeEnabled();
      const close = page.locator('[id="cash.import.close"]:visible').last();
      const waitingContent = await stableComposeBounds(page, page.locator('[id="cash.import.waiting"]:visible').last());
      expect(accountContent).not.toBeNull();
      expect(Math.abs(waitingContent.x - accountContent!.x)).toBeLessThan(2);
      expect(Math.abs(waitingContent.width - accountContent!.width)).toBeLessThan(2);
      await expect(page.getByText("正在保存收支记录……", { exact: true }).last()).toBeVisible();
      await page.screenshot({ path: info.outputPath("cash-import-running-wide.png") });
      if (finishWhileDialog) {
        await page.emulateMedia({ colorScheme: "dark" });
        await page.setViewportSize({ width: 390, height: 844 });
        await stableComposeBounds(page, cancel);
      }
      await expect(page.getByText("正在导入", { exact: true }).last()).toBeVisible();
      await expect(page.getByText("正在保存收支记录……", { exact: true }).last()).toBeVisible();
      await expect(page.getByText("停止等待", { exact: true })).toHaveCount(0);
      await page.screenshot({ path: info.outputPath("cash-import-running.png") });
      await clickStableComposeTarget(page, close);
      const keepImporting = page.getByRole("button", { name: "继续导入", exact: true }).last();
      await expect(keepImporting).toBeVisible();
      await page.screenshot({ path: info.outputPath("cash-import-cancel-dialog.png") });
      if (finishWhileDialog) {
        const cancellations: string[] = [];
        page.on("request", request => {
          if (new URL(request.url()).pathname.endsWith("/write-set/cancel")) cancellations.push(request.method());
        });
        if (resultFixture) {
          // Present representative aggregate counts on a synthetic QA ledger.
          await page.route(url => url.pathname.endsWith("/write-set/receipt/pages"), async route => {
            const response = await route.fetch();
            if (!response.ok()) return route.fulfill({ response });
            const body = await response.json();
            const head = body.chunk?.items?.[0]?.receipt;
            if (head) {
              Object.assign(head.summary, resultFixture);
              if (scenario === "result-duplicate") head.status = "no_changes";
            }
            return route.fulfill({ response, json: body });
          });
        }
        await transactions.release();
        await expect(page.getByText("导入结果", { exact: true }).last()).toBeVisible({ timeout: 30_000 });
        const result = page.locator('[id="cash.import.result"]:visible').last();
        const counts = resultFixture ?? { created_posted: 1, updated_posted: 0, finalized_draft: 0, duplicate: duplicateRows.length, skipped: skippedRows.length };
        const metric = (field: string) => result.locator(`[id="cash.import.result.metric.${field}"]`);
        await expect(metric("created_posted")).toContainText(new RegExp(`${counts.created_posted || "-"}\\s*新增记录`));
        await expect(metric("updated_posted")).toContainText(new RegExp(`${scenario === "result-mixed" ? "1" : "-"}\\s*更新记录`));
        const finalized = result.locator('[id="cash.import.result.notice.finalized_draft"]');
        if (scenario === "result-mixed") {
          await expect(finalized).toContainText("【更新记录】补全原有草稿并正式入账");
          await expect(finalized).toContainText("共 1 笔");
        } else await expect(finalized).toHaveCount(0);
        const skippedTotal = counts.duplicate + counts.skipped;
        await expect(metric("skipped")).toContainText(new RegExp(`${skippedTotal || "-"}\\s*跳过记录`));
        const duplicates = result.locator('[id="cash.import.result.notice.duplicate"]');
        if (counts.duplicate > 0) {
          await expect(duplicates).toContainText("【跳过记录】重复记录");
          await expect(duplicates).toContainText(`共 ${counts.duplicate} 条`);
        } else await expect(duplicates).toHaveCount(0);
        const otherSkips = result.locator('[id="cash.import.result.notice.skipped"]');
        if (skippedRows.length) {
          const draft = result.locator('[id="cash.import.result.notice.created_draft"]');
          await expect(draft).toContainText("【新增记录】保存为草稿");
          await expect(draft).toContainText("共 1 笔");
          await expect(otherSkips).toContainText("交易未付款，已关闭：2 条");
          await expect(otherSkips).toContainText("还款未成功：1 条");
        } else if (counts.skipped > 0) {
          await expect(otherSkips).toContainText("未保留具体原因：3 条");
        } else await expect(otherSkips).toHaveCount(0);
        await page.screenshot({ path: info.outputPath("cash-import-result-compact.png") });
        if (skippedRows.length) {
          await page.reload();
          await expect(otherSkips).toContainText("交易未付款，已关闭：2 条", { timeout: 30_000 });
          await expect(otherSkips).toContainText("还款未成功：1 条");
          await expect(duplicates).toContainText("【跳过记录】重复记录");
          await expect(duplicates).toContainText("共 1 条");
        }
        await expect(keepImporting).toHaveCount(0);
        await expect(page.locator('[id="cash.import.cancel-confirmation"]:visible')).toHaveCount(0);
        if (scenario === "result-skipped") {
          await clickStableComposeTarget(page, page.locator('[id="cash.import.review-pending"]:visible').last());
          await expect(page.locator('[id="ledger.screen"]:visible')).toBeVisible();
          const savedDraft = page.locator('[id^="ledger.record-cash-entry:"]:visible').last();
          await expect(savedDraft).toContainText("草稿待补充");
          await clickStableComposeTarget(page, savedDraft);
          await clickStableComposeTarget(page, page.getByRole("button", { name: "核对信息", exact: true }).last());
          await expect(page.locator('[id="cash.draft.editor"]:visible').last()).toBeVisible();
        }
        expect(cancellations).toEqual([]);
        expect(writeKeys).toHaveLength(1);
        return;
      }
      await page.keyboard.press("Tab");
      await page.keyboard.press("Shift+Tab");
      await page.keyboard.press("Enter");
      await expect(keepImporting).toHaveCount(0);
      await clickStableComposeTarget(page, close);
      await expect(keepImporting).toBeVisible();
      await page.keyboard.press("Escape");
      await expect(keepImporting).toHaveCount(0);
      await expect(cancel).toBeEnabled();
      const confirmCancel = page.locator('[id="cash.import.confirm-cancel"]:visible').last();
      // Lose a cancel request before delivery. The next RUNNING poll must restore both controls.
      await page.route(url => url.pathname.endsWith("/write-set/cancel"), route => route.abort("connectionreset"), { times: 1 });
      const disconnected = page.waitForEvent("requestfailed", { predicate: request => new URL(request.url()).pathname.endsWith("/write-set/cancel"), timeout: 10_000 });
      await clickStableComposeTarget(page, cancel);
      await clickStableComposeTarget(page, confirmCancel);
      await disconnected;
      await expect(cancel).toBeEnabled();
      await expect(close).toBeEnabled();
      const journal = await holdImportTable("cash_import_confirmations");
      try {
        const unrecorded = page.waitForResponse((response) => new URL(response.url()).pathname === "/api/v1/cash-import/write-set/cancel");
        await clickStableComposeTarget(page, cancel);
        await clickStableComposeTarget(page, confirmCancel);
        expect((await unrecorded).status()).toBe(409);
        await expect(page.getByText("这次取消尚未记录，请再次取消。", { exact: true }).last()).toBeVisible();
        await expect(page.getByText("正在取消导入……", { exact: true })).toHaveCount(0);
      } finally { await journal.release(); }
      // The server records this cancellation, but the browser loses its reply.
      let recordedOperation: string | undefined;
      await page.route(url => url.pathname.endsWith("/write-set/cancel"), async route => {
        const response = await route.fetch();
        const acknowledgement = await response.json();
        if (response.ok() && acknowledgement.status === "cancel_requested") recordedOperation = acknowledgement.operation_id;
        await route.abort("connectionreset");
      }, { times: 1 });
      const observed = page.waitForResponse(async response => new URL(response.url()).pathname.endsWith("/write-set/status")
        && response.ok() && (await response.json()).status === "cancel_requested");
      await clickStableComposeTarget(page, cancel);
      await clickStableComposeTarget(page, confirmCancel);
      await observed;
      expect(recordedOperation).toBe(writeKeys[0]);
      await expect(page.getByText("正在取消导入……", { exact: true }).last()).toBeVisible();
      await page.screenshot({ path: info.outputPath("cash-import-cancellation-requested.png") });
      await expect(close).toBeDisabled();
      await expect(cancel).toBeDisabled();
      await page.reload();
    } finally { await transactions.release(); }
    await page.goto(`${baseURL}/w/${workspace}/cash-import`);
    await expect(page.getByText("导入已取消", { exact: true }).last()).toBeVisible({ timeout: 30_000 });
    await page.screenshot({ path: info.outputPath("cash-import-cancelled.png") });
    await page.context().setOffline(true);
    await clickStableComposeTarget(page, page.locator('[id="cash.import.return"]:visible').last());
    await expect(page.locator('[id="cash.import.dialog"]:visible')).toHaveCount(0);
    await page.context().setOffline(false);
    await page.goto(`${baseURL}/w/${workspace}/cash-import`);
    await expect(page.locator('[id="cash.import.task"]:visible')).toHaveCount(1);
    await expect(page.getByText("导入已取消", { exact: true })).toHaveCount(0);
    expect(writeKeys).toHaveLength(1);
    const snapshot = await page.request.get(`${baseURL}/api/v1/ledger/snapshot?workspace_id=${workspace}`, { headers: setupHeaders });
    expect((await snapshot.json()).facts.cash_transactions).toEqual([]);
    return;
  }
  const readReceipt = page.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === "/api/v1/cash-import/write-set/receipt/pages" && response.status() === 200,
    { timeout: 30_000 });
  const saved = page.waitForResponse((response) => response.request().method() === "POST"
    && new URL(response.url()).pathname === "/api/v1/cash-import/write-set"
    && (!unchangedAfterConflict || response.status() !== 409), { timeout: 30_000 });
  // The real confirm button in the captured 1440 x 1100 review canvas sits here;
  // the previous mapping footer has different bounds, and its DOM mirror is stale.
  if (scenario === "rebase-worker") {
    await clickStableComposeTarget(page, page.locator('[id="cash.import.resolve"]:visible').last());
  } else await page.mouse.click(1350, 1072);
  if (scenario === "normal") {
    const retry = page.locator('[id="cash.import.resolve"]:visible').last();
    await expect(retry).toBeEnabled();
    expect(writeKeys).toEqual([]);
    await page.screenshot({ path: info.outputPath("local-csv-confirmation-worker-failed.png") });
    await clickStableComposeTarget(page, retry);
  }
  const response = await saved;
  expect(response.status()).toBe(202);
  const accepted = await response.json();
  expect(accepted).toMatchObject({ operation_id: writeKeys.at(-1), status: "accepted" });
  const firstPage = await (await readReceipt).json();
  const fullReceipt = await page.request.get(`${baseURL}/api/v1/cash-mutations/receipts/${firstPage.receipt_id}?workspace_id=${workspace}`, { headers: setupHeaders });
  expect(fullReceipt.status()).toBe(200);
  const receipt = await fullReceipt.json();
  expect(receipt.committed).toBe(true);
  expect(receipt.summary.created_posted).toBe(1);
  if (unchangedAfterConflict) {
    const attempts = await page.evaluate(() => (window as Window & { rebaseAttempts: string[] }).rebaseAttempts);
    expect(attempts).toHaveLength(scenario === "rebase-worker" ? 2 : 1);
    expect(new Set(attempts).size).toBe(1);
    expect(writeKeys).toEqual([writeKeys[0], `${writeKeys[0]}:attempt:1`]);
  }
  if (interruptSnapshot) {
    const result = page.locator('[id="cash.import.result"]:visible').last();
    const refreshWarning = result.getByText("暂时无法显示最新流水。", { exact: true });
    await expect(refreshWarning).toBeVisible({ timeout: 30_000 });
    expect(await page.evaluate(() => (window as Window & { interruptedSnapshot?: boolean }).interruptedSnapshot)).toBe(true);
    await page.screenshot({ path: info.outputPath("local-csv-snapshot-worker-interrupted.png") });
    await page.reload();
    await expect(result.getByRole("button", { name: "查看账本" })).toBeEnabled({ timeout: 30_000 });
    await expect(refreshWarning).toHaveCount(0);
    expect(writeKeys).toHaveLength(1);
    expect(receiptLookupKeys).toHaveLength(1);
  }
  if (interruptCompletion) {
    const result = page.locator('[id="cash.import.result"]:visible').last();
    await expect(result.getByText("暂时无法显示最新流水。", { exact: true })).toBeVisible({ timeout: 30_000 });
    await expect(result.getByRole("button", { name: "返回账本" })).toBeEnabled();
    await expect(page.locator('[id="cash.import.resolve"]:visible')).toHaveCount(0);
    expect(completionFailures.length).toBeGreaterThan(0);
    expect(writeKeys).toHaveLength(1);
    await page.screenshot({ path: info.outputPath("local-csv-completion-interrupted.png") });
  }
  if (interruptArchive) {

    const result = page.locator('[id="cash.import.result"]:visible').last();
    await expect(result).toBeVisible({ timeout: 30_000 });
    const pending = result.getByText("账本已保存，结果整理尚未完成。", { exact: true });
    const resume = page.locator('[id="cash.import.resolve"]:visible').last();
    expect(writeKeys).toHaveLength(1);
    if (await pending.isVisible()) {
      await expect(resume).toHaveText("继续整理结果");
      await page.screenshot({ path: info.outputPath("local-csv-completion-interrupted.png") });
      blockCompletionRefresh = false;
      if (await resume.isEnabled()) await clickStableComposeTarget(page, resume);
    }
    await expect(pending).toHaveCount(0);
    await expect(page.locator('[id="cash.import.resolve"]:visible')).toHaveCount(0);
    expect(writeKeys).toHaveLength(1);
    await page.screenshot({ path: info.outputPath("local-csv-completion-recovered.png") });
  }
  const snapshotResponse = await page.request.get(`${baseURL}/api/v1/ledger/snapshot?workspace_id=${workspace}`, { headers: setupHeaders });
  expect(snapshotResponse.status()).toBe(200);
  const snapshot = await snapshotResponse.json();
  expect(snapshot.facts.cash_transactions).toHaveLength(1);
  expect(snapshot.facts.cash_transactions[0].account_id).toBe(accountId);
  expect(snapshot.facts.cash_transactions[0].counterparty).toBe("合成商户");
  expect(snapshot.facts.cash_transactions[0].amount).toMatch(/^(?:-20(?:\.0+)?|-2E\+1)$/);
  await waitForCanvasToSettle(page);
  expect(writeKeys).toHaveLength((recheckAfterConflict || unchangedAfterConflict) ? 2 : 1);
  if (recheckAfterConflict) expect(writeKeys[1]).toBe(`${writeKeys[0]}:attempt:1`);
  expect(writeKeys[0]).not.toBe("");
  expect(oldImportRequests).toEqual([]);
  await page.screenshot({ path: info.outputPath("local-csv-saved.png") });
  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
  expect(diagnostics.staticHttpErrors).toEqual([]);
  const expectedApiErrors = recheckAfterConflict || unchangedAfterConflict ? [
    "404 /api/v1/cash-import/write-set/status",
    "404 /api/v1/cash-import/write-set/receipt/pages", "404 /api/v1/cash-import/write-set/status",
    ...(scenario === "rebase-worker" ? ["404 /api/v1/cash-import/write-set/receipt/pages", "404 /api/v1/cash-import/write-set/receipt/pages"] : []),
  ] : ["404 /api/v1/cash-import/write-set/status",
    ...completionFailures.map((path) => "503 " + path)];
  expect(diagnostics.expectedApiErrors).toEqual(expectedApiErrors);
  if (interruptCompletion) {
    blockCompletionRefresh = false;
    await page.reload();
    const result = page.locator('[id="cash.import.result"]:visible').last();
    await expect(result.getByRole("button", { name: "查看账本" })).toBeEnabled({ timeout: 30_000 });
    await expect(result.getByText("暂时无法显示最新流水。", { exact: true })).toHaveCount(0);
    expect(writeKeys).toHaveLength(1);
    await page.screenshot({ path: info.outputPath("local-csv-completion-recovered.png") });
  }

  const previousBrowser = context.browser();
  expect(previousBrowser).not.toBeNull();
  await stopTrace();
  await context.close();
  context = undefined;
  expect(previousBrowser?.isConnected()).toBe(false);
  context = await launch();
  expect(context.browser()).not.toBe(previousBrowser);
  await context.tracing.start({ screenshots: true, snapshots: true, sources: true });
  tracing = true;
  page = context.pages()[0] ?? await context.newPage();
  observeRequests(page);
  const coldRequests: string[] = [];
  const coldPageErrors: string[] = [];
  page.on("pageerror", (error) => coldPageErrors.push(error.message));
  await context.route("**/api/**", (route) => {
    coldRequests.push(new URL(route.request().url()).pathname);
    return route.abort("failed");
  });
  await page.goto(`${baseURL}/w/${workspace}/`);
  const coldRecord = page.locator('[id^="ledger.record-cash-entry:"]:visible');
  await expect(coldRecord).toHaveCount(1, { timeout: 30_000 });
  expect(receipt.write_set_result.entries).toHaveLength(1);
  await expect(coldRecord).toHaveAttribute("id", `ledger.record-cash-entry:${receipt.write_set_result.entries[0].id}`);
  await expect(coldRecord).toContainText("合成商户");
  await expect(coldRecord).toContainText("-20 CNY");
  await page.screenshot({ path: info.outputPath("local-csv-offline-ledger-cold-start.png") });
  await page.goto(`${baseURL}/w/${workspace}/cash-import`);
  await expect(page.locator('[id="cash.import.result"]:visible')).toHaveCount(1, { timeout: 30_000 });
  await expect(page.locator('[id="cash.import.return"]:visible')).toBeEnabled();
  expect(writeKeys).toHaveLength((recheckAfterConflict || unchangedAfterConflict) ? 2 : 1);
  expect(coldRequests.length).toBeGreaterThan(0);
  expect(coldRequests.every((path) => path === "/api/v1/auth/session")).toBe(true);
  expect(coldPageErrors).toEqual([]);
  await page.screenshot({ path: info.outputPath("local-csv-offline-result.png") });
  await context.unroute("**/api/**");
  diagnostics = captureBrowserDiagnostics(page);
  await page.reload();
  await expect(page.locator('[id="cash.import.result"]:visible')).toHaveCount(1);
  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
  expect(diagnostics.staticHttpErrors).toEqual([]);
  expect(diagnostics.expectedApiErrors).toEqual([]);
  expect(writeKeys).toHaveLength((recheckAfterConflict || unchangedAfterConflict) ? 2 : 1);
  expect(oldImportRequests).toEqual([]);
  await info.attach("local-import-protocol", { body: JSON.stringify({ oldImportRequests, writeKeys, receipt,
    browserRestarted: true, completionFailures, onlineCatalogRequests, onlineWorkspace: workspace, coldRequests, coldPageErrors, reverifiedWorkspace: workspace }, null, 2), contentType: "application/json" });
  } finally {
    try { await stopTrace(); }
    finally { await context?.close(); await rm(profile, { recursive: true, force: true }); }
  }
});
}
