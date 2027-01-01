import { expect, test } from "@playwright/test";
import { captureBrowserDiagnostics, clickStableComposeTarget, typeIntoComposeInput } from "./compose-fixtures";

test("Compose 登录、创建工作区、恢复收支页与请求失败重试直接访问 Rust", async ({ page, baseURL }) => {
  if (!baseURL) throw new Error("Playwright baseURL is required for the live demo check");
  const diagnostics = captureBrowserDiagnostics(page);
  const rawLedgerRequests: string[] = [];
  page.on("request", request => {
    const path = new URL(request.url()).pathname;
    if (path === "/api/v1/ledger/snapshot" || path === "/api/v1/ledger/pages") rawLedgerRequests.push(path);
  });
  const email = `compose-kmp-qa-${Date.now()}@example.com`;
  const password = `Compose-QA-${Date.now()}-Password`;
  await page.goto(new URL("/", baseURL).toString());
  await expect(page.locator('[id="auth.email"]')).toHaveCount(1);

  const registrationResponse = page.waitForResponse((response) => {
    const url = new URL(response.url());
    return url.pathname === "/api/v1/auth/register" && response.request().method() === "POST";
  });
  await clickStableComposeTarget(page, page.locator('[id="auth.toggle-mode"]').last());
  await typeIntoComposeInput(page, '[id="auth.email"]', email);
  await typeIntoComposeInput(page, '[id="auth.password"]', password);
  await typeIntoComposeInput(page, '[id="auth.confirm-password"]', password);
  await clickStableComposeTarget(page, page.locator('[id="auth.submit"]').last());

  const response = await registrationResponse;
  expect(new URL(response.url()).origin).toBe(new URL(baseURL).origin);
  expect(response.status()).toBe(200);
  await expect(page.locator('[id="workspace.screen"], [id="ledger.screen"]').last()).toBeVisible({ timeout: 10_000 });

  const sessionResponse = page.waitForResponse((result) =>
    new URL(result.url()).pathname === "/api/v1/auth/session" && result.request().method() === "GET");
  await page.reload();
  expect((await sessionResponse).status()).toBe(200);
  await expect(page.locator('[id="workspace.screen"]').last()).toBeVisible();
  const logout = page.waitForResponse((result) => new URL(result.url()).pathname === "/api/v1/auth/logout");
  await clickStableComposeTarget(page, page.locator('[id="workspace.logout"]').last());
  expect((await logout).status()).toBe(200);
  await expect(page.locator('[id="auth.email"]').last()).toBeVisible();
  await typeIntoComposeInput(page, '[id="auth.email"]', email);
  await typeIntoComposeInput(page, '[id="auth.password"]', password);
  const login = page.waitForResponse((result) => new URL(result.url()).pathname === "/api/v1/auth/login");
  await clickStableComposeTarget(page, page.locator('[id="auth.submit"]').last());
  const signedIn = await login;
  expect(signedIn.status()).toBe(200);
  const { token } = await signedIn.json();
  await expect(page.locator('[id="workspace.screen"]').last()).toBeVisible();
  const online = (name: string) => page.waitForResponse(response =>
    new URL(response.url()).pathname === "/api/v1/cash-ledger/" + name);
  const directory = online("catalog");
  const listing = online("page");
  await clickStableComposeTarget(page, page.locator('[id="workspace.create"]:visible').last());
  await expect(page.locator('[id="ledger.screen"]:visible').last()).toBeVisible({ timeout: 20_000 });
  expect((await directory).status()).toBe(200);
  const firstPage = await listing;
  expect(firstPage.status()).toBe(200);
  const restored = online("page");
  await page.reload();
  await expect(page.locator('[id="ledger.screen"]:visible').last()).toBeVisible({ timeout: 20_000 });
  expect((await restored).status()).toBe(200);
  await diagnostics.settle();
  expect(rawLedgerRequests).toEqual([]);
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
  expect(diagnostics.staticHttpErrors).toEqual([]);
  expect(diagnostics.wasmContentTypes.length).toBeGreaterThan(0);
  expect(diagnostics.wasmContentTypes.every((value) => value.startsWith("application/wasm"))).toBe(true);

  await page.route("**/api/v1/cash-ledger/page", route => route.abort("internetdisconnected"), { times: 1 });
  await page.reload();
  const retry = page.locator('[id="ledger.retry"]:visible').last();
  await expect(retry).toBeVisible();
  const retried = online("page");
  await clickStableComposeTarget(page, retry);
  expect((await retried).status()).toBe(200);
  await expect(retry).toBeHidden();

  // 从同一临时工作区写入一笔收支，再验证正式页面使用在线详情。
  const headers = {
    authorization: "Bearer " + token,
    "x-ft-workspace-id": firstPage.request().headers()["x-ft-workspace-id"],
  };
  const click = (id: string) => clickStableComposeTarget(page, page.locator(`[id="${id}"]:visible`).last());
  await click("ledger.empty-create");
  await expect(page.locator('[id="cash.create.new-account"]:visible')).toBeEnabled();
  await typeIntoComposeInput(page, '[id="cash.create.amount"]', "15.80");
  await click("cash.create.new-account");
  await expect(page.locator('[id="cash.import.account-form.name"]:visible')).toBeVisible();
  await expect(page.locator('[id="cash.import.account-form.progress"]:visible')).toHaveCount(0);
  await typeIntoComposeInput(page, '[id="cash.import.account-form.name"]', "零钱");
  const accountResponse = page.waitForResponse(r => new URL(r.url()).pathname === "/api/v1/accounts" &&
    r.request().method() === "POST");
  const reread = page.waitForResponse(r => new URL(r.url()).pathname.startsWith("/api/v1/accounts/by-id/"));
  await click("cash.import.account-form.save");
  const account = await accountResponse;
  expect(account.status()).toBe(200);
  const { account_id: accountId } = await account.json();
  const reloaded = await reread;
  expect(reloaded.status()).toBe(200);
  expect(new URL(reloaded.url()).pathname).toBe(`/api/v1/accounts/by-id/${accountId}`);
  await expect(page.locator('[id="cash.create.account_id"]:visible')).toHaveText("零钱");
  await expect(page.locator('[id="cash.create.amount"]:visible')).toHaveText("15.80");
  const savings = await page.request.post("/api/v1/accounts", { headers: { ...headers, "Idempotency-Key": crypto.randomUUID() }, data: { type: "cash", currencies: ["CNY"], name: "储蓄" } });
  expect(savings.status()).toBe(200);
  const { account_id: savingsId } = await savings.json();
  const created = await page.request.post("/api/v1/cash-records/commands", {
    headers: { ...headers, "idempotency-key": "online-detail", "X-FT-Account-IDs": accountId },
    data: { account_name: "零钱", amount: "-28", currency: "CNY",
      occurred_at: "2026-12-10T10:45:00Z", record_type: "consumption", note: "早餐" },
  });
  expect(created.status()).toBe(200);
  await page.reload();
  const row = page.locator('[id^="ledger.record-"]:visible').first();
  await expect(row).toContainText("早餐");
  let requestedSources = 0;
  page.on("request", request => {
    if (new URL(request.url()).pathname === "/api/v1/cash-ledger/sources") requestedSources++;
  });
  await page.route("**/api/v1/cash-ledger/sources", route => route.abort("internetdisconnected"), { times: 1 });
  const current = online("record");
  const members = online("members");
  await clickStableComposeTarget(page, row);
  expect((await current).status()).toBe(200);
  expect((await members).status()).toBe(200);
  const detail = page.locator('[id="cash.current.detail"]:visible').last();
  await expect(detail).toContainText("网络异常");
  expect(requestedSources).toBe(1);
  const sources = online("sources");
  await clickStableComposeTarget(page, detail.locator('[id="cash.current.sources-retry"]'));
  expect((await sources).status()).toBe(200);
  await expect(detail).not.toContainText("网络异常");
  expect(requestedSources).toBe(2);
  await expect(detail).toContainText("早餐");
  await page.reload();
  await expect(row).toContainText("早餐");
  await expect(page.locator('[id="ledger.add"]:visible').last()).toBeVisible();
  await click("ledger.add");
  await expect(page.locator('[id="cash.create.amount"]:visible')).toBeVisible();
  await click("cash.create.mode-transfer");
  await expect(page.locator('[id="cash.create.from-amount"]:visible')).toBeVisible();
  await click("cash.create.direction-consumption");
  await typeIntoComposeInput(page, '[id="cash.create.amount"]', "15.80");
  let submissions = 0;
  page.on("request", request => {
    if (new URL(request.url()).pathname === "/api/v1/cash-records/commands") submissions++;
  });
  let savedId: string | undefined;
  let operationKey: string | undefined;
  await page.route("**/api/v1/cash-records/commands", async route => {
    operationKey = route.request().headers()["idempotency-key"];
    const submitted = await route.fetch();
    expect(submitted.status()).toBe(200);
    savedId = (await submitted.json()).receipt_id;
    await route.abort("internetdisconnected");
  }, { times: 1 });
  await click("cash.create.save");
  const pending = page.locator('[id="cash.create.unknown"]:visible');
  await expect(pending).toBeVisible();
  await page.reload();
  await expect(page.locator('[id="ledger.add"]:visible').last()).toBeVisible();
  await click("ledger.add");
  await expect(pending).toBeVisible();
  expect(operationKey).toBeTruthy();
  const lookup = page.waitForResponse(response => {
    const url = new URL(response.url());
    return url.pathname === "/api/v1/cash-mutations/receipts/by-key" && url.searchParams.get("key") === operationKey;
  });
  await click("cash.create.save");
  expect(savedId).toBeTruthy();
  expect((await (await lookup).json()).receipt_id).toBe(savedId);
  await expect(page.locator('[id="cash.create.form"]:visible')).toHaveCount(0);
  expect(submissions).toBe(1);
  const ledger = await page.request.post("/api/v1/cash-ledger/page", {
    headers,
    data: { timezone: "Asia/Shanghai", start_index: 0, limit: 10, filters: {} },
  });
  expect(ledger.status()).toBe(200);
  const { total_count, items } = await ledger.json();
  expect(total_count).toBe(2);
  expect(items.map((item: { amount: string }) => item.amount)).toEqual(expect.arrayContaining([
    expect.stringMatching(/^-15\.80*$/), expect.stringMatching(/^-28(?:\.0+)?$/),
  ]));

  await page.reload();
  await expect(page.locator('[id="ledger.add"]:visible').last()).toBeVisible();
  await click("ledger.add");
  await click("cash.create.mode-transfer");
  await typeIntoComposeInput(page, '[id="cash.create.from-amount"]', "8.13");
  const transfer = page.waitForResponse(r => new URL(r.url()).pathname === "/api/v1/cashflow/transfer/commands");
  await click("cash.create.save");
  const result = await transfer;
  expect(result.status()).toBe(200);
  expect(await result.json()).toMatchObject({ operation_kind: "cash_create_transfer", status: "success" });
  await expect(page.locator('[id="cash.create.form"]:visible')).toHaveCount(0);
  const transfers = await page.request.post("/api/v1/cash-ledger/page", { headers,
    data: { timezone: "Asia/Shanghai", start_index: 0, limit: 10,
      filters: { economic_type: "internal_transfer", hide_zero_amount: "false" } },
  });
  expect(transfers.status()).toBe(200);
  expect(await transfers.json()).toMatchObject({
    total_count: 1,
    items: [{ transfer: {
      from_amount: "-8.13", to_amount: "8.13",
      from_account: { id: Number(accountId) }, to_account: { id: Number(savingsId) },
    } }],
  });
  expect(rawLedgerRequests).toEqual([]);
});
