import { chromium, test, expect, type APIRequestContext, type Page } from "@playwright/test";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { activeSession, cashAccount, clickStableComposeTarget, installComposeApiFixtures, openCashLedger, stableComposeBounds, typeIntoComposeInput } from "./compose-fixtures";

const byId = (page: Page, id: string) => page.locator(`[id="${id}"]:visible`).last();
const click = (page: Page, id: string) => clickStableComposeTarget(page, byId(page, id));

async function setupTransfer(request: APIRequestContext, baseURL: string | undefined, currency = "CNY") {
  const email = `cash-recovery-${crypto.randomUUID()}@example.invalid`;
  const authentication = await request.post(`${baseURL}/api/v1/auth/register`, {
    data: { email, password: "Synthetic recovery password" },
  });
  expect(authentication.ok()).toBe(true);
  const { token } = await authentication.json();
  const headers = { Authorization: `Bearer ${token}` };
  const created = await request.post(`${baseURL}/api/v1/auth/workspaces`, {
    headers, data: { name: "原转账恢复验证" },
  });
  expect(created.ok()).toBe(true);
  const { active_workspace_id: workspace } = await created.json();
  const accounts = [];
  for (const name of ["转出账户", "转入账户"]) {
    const account = await request.post(`${baseURL}/api/v1/accounts`, {
      headers: { ...headers, "X-FT-Workspace-ID": workspace, "Idempotency-Key": crypto.randomUUID() },
      data: { name, type: "cash", currencies: [currency] },
    });
    expect(account.ok()).toBe(true);
    accounts.push(await account.json());
  }

  return { token, headers, workspace, accounts };
}

test("助手取消草稿后可另记一笔，确认期间和刷新后都只写一次", async ({ page, request, baseURL }, info) => {
  await page.setViewportSize({ width: 1440, height: 1600 });
  const { token, workspace, accounts } = await setupTransfer(request, baseURL);
  let calls = 0;
  await page.route("**/api/v1/ledger-assistant/inference", async route => {
    if (route.request().method() === "GET") {
      return route.fulfill({ json: { version: 1, maxHistoryBytes: 491520, skillCapability: "assistant-skills-v3" } });
    }
    const { messages, capabilities } = route.request().postDataJSON();
    expect(capabilities).toEqual(["assistant-skills-v3"]);
    const last = messages.at(-1);
    const result = last.role === "tool"
      ? { role: "assistant", content: "已收到记账结果" }
      : { role: "assistant", content: null, tool_calls: [{
          id: `draft-${++calls}`, type: "function",
          function: { name: "run_script", arguments: JSON.stringify({
            skill_id: "ledger-record", resource: "draft.js",
            input: { account_id: String(accounts[0].account_id), amount: "36.50", currency: "CNY",
              occurred_at: "2026-12-05T12:00:00+08:00", record_type: "consumption", counterparty: "午餐" },
          }) },
        }] };
    const frames = result.content ? [{ type: "text", value: result.content }] : [];
    await route.fulfill({ contentType: "text/event-stream",
      body: [...frames, { type: "complete", value: result }].map(frame => `data: ${JSON.stringify(frame)}\n\n`).join("") });
  });

  let writes = 0;
  let release!: () => void;
  const finish = new Promise<void>(resolve => { release = resolve; });
  await page.route("**/api/v1/cash-records/commands", async route => {
    writes++;
    const response = await route.fetch();
    await finish;
    await route.fulfill({ response });
  });
  await page.addInitScript(value => localStorage.setItem("finance-tracker:session-token", value), token);
  await page.goto(`/w/${workspace}/assistant`);
  const scrollToDraftActions = async (target: string) => {
    const bounds = await stableComposeBounds(page, byId(page, target));
    await page.mouse.move(bounds.x + bounds.width / 2, bounds.y + bounds.height / 2);
    await page.mouse.wheel(0, 500);
  };
  const ask = async (text: string) => {
    await typeIntoComposeInput(page, '[id="assistant.input"]', text);
    await click(page, "assistant.send");
    await expect(byId(page, "assistant.draft.confirm")).toHaveAttribute("aria-disabled", "false");
    await scrollToDraftActions("assistant.draft.confirm");
  };
  await ask("记午餐支出");
  await click(page, "assistant.draft.cancel");
  await expect(byId(page, "assistant.draft.confirm")).toContainText("已取消");
  await expect(byId(page, "assistant.draft.confirm")).toBeDisabled();
  await ask("重新记午餐支出");
  expect(writes).toBe(0);
  await click(page, "assistant.draft.confirm");
  try {
    await expect.poll(() => writes).toBe(1);
    await expect(byId(page, "assistant.draft.status")).toHaveText("正在提交");
    await scrollToDraftActions("assistant.draft.status");
    await expect(byId(page, "assistant.draft.cancel")).toBeDisabled();
    await expect(byId(page, "assistant.draft.confirm")).toBeDisabled();
  } finally {
    release();
  }
  await expect(page.getByText("已收到记账结果", { exact: true })).toBeVisible();
  await expect(page.locator('[id^="assistant.draft."][id$=".status"]:visible').last()).toHaveText("已写入");
  await page.screenshot({ path: info.outputPath("assistant-saved.png") });
  await page.reload();
  await expect(page.locator('[id^="assistant.draft."][id$=".status"]:visible').last()).toHaveText("已写入");
  expect(writes).toBe(1);
});

test("金额筛选拒绝超限输入，重置只改草稿", async ({ page, request, baseURL }, info) => {
  await page.setViewportSize({ width: 1440, height: 1050 });
  const { token, workspace } = await setupTransfer(request, baseURL);
  await page.addInitScript(value => localStorage.setItem("finance-tracker:session-token", value), token);
  const queries: unknown[] = [];
  page.on("request", req => {
    if (req.url().endsWith("/cash-ledger/page")) queries.push(req.postDataJSON().filters);
  });
  await page.goto(`/w/${workspace}/`);
  await expect.poll(() => queries.length).toBeGreaterThan(0);
  const openFilters = () => clickStableComposeTarget(page, byId(page, "ledger.more-filters"));
  await openFilters();
  const before = queries.length;
  const field = '[id="ledger.filter.amount-minimum"]';
  await typeIntoComposeInput(page, field, "9".repeat(21));
  await expect(byId(page, "ledger.filter.apply")).toBeEnabled();
  await click(page, "ledger.filter.apply");
  await expect(byId(page, "ledger.filter.reset")).toBeVisible();
  await page.screenshot({ path: info.outputPath("filter-too-long.png") });
  await click(page, "ledger.filter.reset");
  await expect(byId(page, "ledger.filter.apply")).toBeEnabled();
  await typeIntoComposeInput(page, field, "9".repeat(20));
  expect(queries).toHaveLength(before);
  const applied = page.waitForResponse(r => r.url().endsWith("/cash-ledger/page"));
  await click(page, "ledger.filter.apply");
  expect((await applied).status()).toBe(200);
  expect(queries.at(-1)).toMatchObject({ amount_min: "9".repeat(20) });
  const count = queries.length;
  await expect(byId(page, "ledger.filter.details")).toHaveCount(0);
  await openFilters();
  await expect(byId(page, "ledger.filter.amount-minimum")).toContainText("9".repeat(20));
  await click(page, "ledger.filter.reset");
  await expect(byId(page, "ledger.filter.amount-minimum")).toHaveText("");
  await click(page, "ledger.filter.close");
  await expect(byId(page, "ledger.filter.details")).toHaveCount(0);
  await openFilters();
  expect(queries).toHaveLength(count);
  await expect(byId(page, "ledger.filter.amount-minimum")).toContainText("9".repeat(20));
});

test("工作区改名后会话刷新仍显示保存反馈", async ({ page, request, baseURL }, info) => {
  await page.setViewportSize({ width: 1440, height: 1050 });
  const { token, workspace } = await setupTransfer(request, baseURL);
  await page.addInitScript(value => localStorage.setItem("finance-tracker:session-token", value), token);
  await page.goto(`/w/${workspace}/workspace-management`);
  await expect(byId(page, "workspace-management.name")).toBeVisible();
  await typeIntoComposeInput(page, '[id="workspace-management.name"]', "日常账本", { replace: true });
  const saved = page.waitForResponse(r => r.request().method() === "PUT" &&
    new URL(r.url()).searchParams.get("workspace_id") === workspace);
  await click(page, "management.save-name");
  expect((await saved).status()).toBe(200);
  const message = byId(page, "workspace-management.snackbar").getByText("已保存。");
  await expect(message).toBeVisible();
  await expect(byId(page, "workspace-management.name")).toHaveText("日常账本");
  await page.screenshot({ path: info.outputPath("workspace-renamed.png") });
  await expect(message).toHaveCount(0, { timeout: 8000 });
  await page.reload();
  await expect(byId(page, "workspace-management.name")).toHaveText("日常账本");
  await expect(message).toHaveCount(0);
});

test("修改手工转账金额一次保存两端", async ({ page, request, baseURL }, info) => {
  await page.setViewportSize({ width: 1440, height: 1050 });
  const { token, workspace, accounts, headers } = await setupTransfer(request, baseURL);
  const scoped = { ...headers, "X-FT-Workspace-ID": workspace };
  const created = await request.post(`${baseURL}/api/v1/cashflow/transfer/commands`, {
    headers: { ...scoped, "Idempotency-Key": crypto.randomUUID(),
      "X-FT-Account-IDs": accounts.map(a => a.account_id).join(",") },
    data: { from_account: "转出账户", to_account: "转入账户", from_currency: "CNY", to_currency: "CNY",
      amount: "5.8", date: "2026-11-18", time: "11:12:13", note: "小额转账" },
  });
  expect(created.ok()).toBe(true);
  const ledger = async () => {
    const response = await request.post(`${baseURL}/api/v1/cash-ledger/page`, {
      headers: scoped,
      data: { timezone: "Asia/Shanghai", filters: { hide_zero_amount: "false" }, start_index: 0, limit: 2 },
    });
    expect(response.ok()).toBe(true);
    return response.json();
  };
  const before = await ledger();
  await page.addInitScript(value => localStorage.setItem("finance-tracker:session-token", value), token);
  // 初始页显示净额为零的转账。筛选弹层关闭后，Wasm 的无障碍树仍停在弹层。
  await page.route("**/api/v1/cash-ledger/page", route => {
    const data = route.request().postDataJSON();
    data.filters.hide_zero_amount = "false";
    return route.continue({ postData: JSON.stringify(data) });
  }, { times: 1 });
  await page.goto(`/w/${workspace}/`);
  await click(page, `ledger.record-${before.items[0].projection_id}`);
  await click(page, "cash.current.edit");
  await expect(byId(page, "cash.entry.transfer")).toBeVisible();
  await typeIntoComposeInput(page, '[id="cash.entry.outgoing-amount"]', "12.34", { replace: true });
  await expect(byId(page, "cash.entry.incoming-linked-amount")).toContainText("12.34");
  await page.screenshot({ path: info.outputPath("pair-amounts.png") });
  const [plan, commit] = await Promise.all([
    page.waitForResponse(r => r.url().endsWith("/cash-mutations/plans")),
    page.waitForResponse(r => r.url().endsWith("/commit")),
    click(page, "cash.entry.save"),
  ]);
  expect(plan.request().postDataJSON().member_patches).toHaveLength(2);
  expect(plan.ok()).toBe(true);
  expect((await commit.json()).summary.updated_posted).toBe(2);
  await expect(byId(page, "cash.entry.transfer")).toHaveCount(0);
  expect(await ledger()).toMatchObject({
    total_count: 1, projection_version: before.projection_version + 1,
    items: [{ projection_id: before.items[0].projection_id, transfer: { from_amount: "-12.34", to_amount: "12.34" } }],
  });
  await page.screenshot({ path: info.outputPath("pair-saved.png") });
});

test("手工转账写入时退出浏览器，冷启动核实原收据", async ({ request, baseURL }) => {
  const { token, headers, workspace, accounts } = await setupTransfer(request, baseURL);
  const directory = await mkdtemp(join(tmpdir(), "ft-cold-transfer-"));
  const launch = () => chromium.launchPersistentContext(directory, {
    headless: true, viewport: { width: 1100, height: 950 }, locale: "zh-CN", timezoneId: "Asia/Shanghai",
    ...(process.env.PLAYWRIGHT_CHROME_PATH ? { executablePath: process.env.PLAYWRIGHT_CHROME_PATH } : {}),
  });
  let context = await launch();
  try {
    let page = context.pages()[0] ?? await context.newPage();
    await page.addInitScript(value => localStorage.setItem("finance-tracker:session-token", value), token);
    await page.goto(`${baseURL}/w/${workspace}/`);
    await click(page, "ledger.empty-create");
    await expect.poll(async () => {
      if (await byId(page, "cash.create.from-amount").isVisible()) return true;
      await click(page, "cash.create.mode-transfer");
      return byId(page, "cash.create.from-amount").isVisible();
    }).toBe(true);
    await click(page, "cash.create.save");
    await expect(byId(page, "cash.create.from-amount")).toHaveAccessibleName(/转出金额.*请输入金额/);
    await typeIntoComposeInput(page, '[id="cash.create.from-amount"]', "5.80");
    await expect(byId(page, "cash.create.from-amount")).toHaveAccessibleName("转出金额");
    let wrote!: (value: { key: string; receiptId: string }) => void;
    const stored = new Promise<{ key: string; receiptId: string }>(resolve => { wrote = resolve; });
    await page.route("**/api/v1/cashflow/transfer/commands", async route => {
      const response = await route.fetch();
      expect(response.ok(), await response.text()).toBe(true);
      const { receipt_id } = await response.json();
      wrote({ key: route.request().headers()["idempotency-key"], receiptId: receipt_id });
      await route.abort("failed").catch(() => {});
    });
    await click(page, "cash.create.save");
    const original = await stored;
    await context.close();
    const from = accounts[0];
    const disabled = await request.patch(`${baseURL}/api/v1/accounts/by-id/${from.account_id}?workspace_id=${workspace}`, {
      headers: { ...headers, "X-FT-Workspace-ID": workspace, "Idempotency-Key": crypto.randomUUID() },
      data: { expected_revision: from.account_revision, patch: { active: false } },
    });
    expect(disabled.ok()).toBe(true);

    context = await launch();
    page = context.pages()[0] ?? await context.newPage();
    const replays: string[] = [];
    page.on("request", pending => {
      if (pending.method() === "POST" && new URL(pending.url()).pathname === "/api/v1/cashflow/transfer/commands")
        replays.push(pending.headers()["idempotency-key"]);
    });
    await page.goto(`${baseURL}/w/${workspace}/`);
    await expect(byId(page, "ledger.add")).toBeVisible();
    await click(page, "ledger.add");
    await expect(byId(page, "cash.create.from-amount")).toHaveText("5.80");
    const verified = page.waitForResponse(response => {
      const url = new URL(response.url());
      return url.pathname === "/api/v1/cash-mutations/receipts/by-key" && url.searchParams.get("key") === original.key;
    });
    await click(page, "cash.create.save");
    const recovery = await verified;
    expect((await recovery.json()).receipt_id).toBe(original.receiptId);
    await expect(byId(page, "cash.create.from-amount")).toHaveCount(0);
    const ledger = await request.post(`${baseURL}/api/v1/cash-ledger/page`, {
      headers: { ...headers, "X-FT-Workspace-ID": workspace },
      data: { timezone: "Asia/Shanghai", filters: { hide_zero_amount: "false" }, start_index: 0, limit: 2 },
    });
    expect(ledger.ok()).toBe(true);
    expect(await ledger.json()).toMatchObject({
      total_count: 1,
      items: [{ composition: ["transfer_pair"], transfer: {
        from_amount: "-5.8", to_amount: "5.8",
        from_account: { id: Number(from.account_id) }, to_account: { id: Number(accounts[1].account_id) },
      } }],
    });
    expect(replays).toEqual([]);
  } finally {
    await context.close();
    await rm(directory, { recursive: true, force: true });
  }
});

test("首笔记账内创建账户后保留金额并选中新账户", async ({ page, baseURL }, info) => {
  const email = `first-booking-${crypto.randomUUID()}@example.invalid`;
  const authentication = await page.request.post(`${baseURL}/api/v1/auth/register`, {
    data: { email, password: "Synthetic test password" },
  });
  expect(authentication.status()).toBe(200);
  const { token } = await authentication.json();
  const workspaceResponse = await page.request.post(`${baseURL}/api/v1/auth/workspaces`, {
    headers: { Authorization: `Bearer ${token}` }, data: { name: "首笔记账测试" },
  });
  expect(workspaceResponse.status()).toBe(200);
  const { active_workspace_id: workspace } = await workspaceResponse.json();
  await page.addInitScript(value => localStorage.setItem("finance-tracker:session-token", value), token);
  await page.goto(`/w/${workspace}/`);
  await click(page, "ledger.empty-create");
  await expect(byId(page, "cash.create.new-account")).toBeEnabled();
  await typeIntoComposeInput(page, '[id="cash.create.amount"]', "15.80");
  await click(page, "cash.create.new-account");
  await typeIntoComposeInput(page, '[id="cash.import.account-form.name"]', "日常现金");
  await click(page, "cash.import.account-form.save");
  await expect(byId(page, "cash.create.amount")).toHaveText("15.80");
  await expect(byId(page, "cash.create.account_id")).toHaveText("日常现金");
  await page.screenshot({ path: info.outputPath("first-booking-account.png") });
  const write = page.waitForResponse(response => response.request().method() === "POST" &&
    response.url().includes("/api/v1/cash-records"));
  await click(page, "cash.create.save");
  const saved = await write;
  expect(saved.ok(), await saved.text()).toBe(true);
  const ledger = await page.request.post(`${baseURL}/api/v1/cash-ledger/page`, {
    headers: { Authorization: `Bearer ${token}`, "X-FT-Workspace-ID": workspace },
    data: { timezone: "Asia/Shanghai", filters: {}, start_index: 0, limit: 1 },
  });
  expect(ledger.ok()).toBe(true);
  const { total_count, items } = await ledger.json();
  expect(total_count).toBe(1);
  expect(items[0].amount).toMatch(/^-15\.80*$/);
  await click(page, `ledger.record-${items[0].projection_id}`);
  await click(page, "cash.current.edit");
  await expect(byId(page, "cash.entry.amount")).toHaveText(/^15\.80*$/);
  await typeIntoComposeInput(page, '[id="cash.entry.amount"]', "16.25", { replace: true });
  await page.mouse.move(190, 680);
  await page.mouse.wheel(0, 510);
  await typeIntoComposeInput(page, '[id="cash.entry.note"]', "交通费");
  const submitted: Array<{ key: string; plan: string; receiptId: string }> = [];
  await page.route(/\/api\/v1\/cash-mutations\/plans\/[^/]+\/commit$/, async route => {
    const response = await route.fetch();
    expect(response.ok()).toBe(true);
    const receipt = await response.json();
    submitted.push({ key: route.request().headers()["idempotency-key"], plan: receipt.plan_id, receiptId: receipt.receipt_id });
    await route.fulfill({ status: 503, json: { error: { code: "storage.connect" } } });
  });
  await click(page, "cash.entry.save");
  const resolve = page.waitForResponse(response => response.request().method() === "POST" &&
    new URL(response.url()).pathname === "/api/v1/cash-mutations/resolve");
  await click(page, "cash.current.resolve");
  const resolved = await resolve;
  expect(resolved.ok()).toBe(true);
  expect(submitted).toHaveLength(1);
  expect(resolved.request().postDataJSON()).toEqual({ plan_id: submitted[0].plan, idempotency_key: submitted[0].key });
  expect((await resolved.json()).receipt.receipt_id).toBe(submitted[0].receiptId);
  await expect(byId(page, "cash.current.detail")).toContainText("交通费");
  const updated = await page.request.post(`${baseURL}/api/v1/cash-ledger/record`, {
    headers: { Authorization: `Bearer ${token}`, "X-FT-Workspace-ID": workspace },
    data: { transaction_id: items[0].transaction_id },
  });
  expect(await updated.json()).toMatchObject({
    state: "posted", fields: { amount: "-16.25", components: [{ amount: "-16.25" }] },
    entry: { fields: { note: "交通费" } },
  });
  await page.screenshot({ path: info.outputPath("updated-entry.png") });
});

test("移除成员在确认前不写入，邀请防重复且显示生成角色", async ({ page }, info) => {
  await page.setViewportSize({ width: 1440, height: 950 });
  const fixtures = await installComposeApiFixtures(page);
  let invitations = 0;
  await page.route(/\/api\/v1\/auth\/invitations(?:\?.*)?$/, async route => {
    invitations++;
    expect(route.request().postDataJSON().role).toBe("editor");
    await new Promise(resolve => setTimeout(resolve, 900));
    expect(new URL(route.request().url()).searchParams.get("workspace_id")).toBe("workspace-1");
    await route.fulfill({ json: { id: "i", expires_at: "2027-01-01T00:00:00Z", token: "synthetic-invitation", role: "editor", expires_in_days: 7 } });
  });
  await page.goto("/w/workspace-1/workspace-management");
  await click(page, "management.directory.item.members");
  const removeMember = page.getByRole("button", { name: "移除 · member@example.com", exact: true });
  await clickStableComposeTarget(page, removeMember);
  const modal = byId(page, "workspace-management.member-confirmation.dialog");
  await expect(modal.getByRole("button", { name: "移除", exact: true })).toBeVisible();
  expect(fixtures.calls.filter(call => call.method === "DELETE" && call.path.includes("/auth/members/"))).toHaveLength(0);
  await page.screenshot({ path: info.outputPath("member-removal-confirmation.png") });
  await page.keyboard.press("Escape");
  expect(fixtures.calls.filter(call => call.method === "DELETE" && call.path.includes("/auth/members/"))).toHaveLength(0);

  await expect(modal).toHaveCount(0);
  await clickStableComposeTarget(page, removeMember);
  const removed = page.waitForResponse(response => response.request().method() === "DELETE" &&
    new URL(response.url()).pathname === "/api/v1/auth/members/member-id");
  await clickStableComposeTarget(page, modal.getByRole("button", { name: "移除", exact: true }));
  const removal = await removed;
  expect(removal.ok()).toBe(true);
  expect(new URL(removal.url()).searchParams.get("workspace_id")).toBe("workspace-1");
  await expect(modal).toHaveCount(0);
  await expect(removeMember).toHaveCount(0);
  await page.goto("/w/workspace-1/workspace-management");
  await click(page, "management.directory.item.invitations");
  const create = byId(page, "workspace.management.invite");
  await clickStableComposeTarget(page, create);
  await expect(create).toBeDisabled();
  await expect(byId(page, "workspace-management.generated-invitation-role")).toHaveText("此链接授予「可编辑」权限");
  expect(invitations).toBe(1);
  await page.screenshot({ path: info.outputPath("invitation-actual-role.png") });
});

test("已使用的邀请在预览和接受时都提示索取新链接", async ({ page }) => {
  await installComposeApiFixtures(page, { initialSession: activeSession });
  const used = { status: 409, json: { error: { code: "invitation_already_accepted" } } };
  await page.route("**/api/v1/auth/invitations/used-at-preview", route => route.fulfill(used));
  await page.route("**/api/v1/auth/invitations/used-at-accept/accept", route => route.fulfill(used));
  for (const invitation of ["used-at-preview", "used-at-accept"]) {
    await page.goto("/?invite=" + invitation);
    if (invitation === "used-at-accept") await click(page, "invitation.accept");
    await expect(page.getByText("请邀请人发一条新链接。", { exact: true })).toBeVisible();
    await expect(byId(page, "invitation.accept")).toHaveCount(0);
  }
});

test("已登录的非成员从邀请链接进入，失效时引导索取新链接", async ({ page }) => {
  const fixtures = await installComposeApiFixtures(page, { initialSession: activeSession, inaccessibleWorkspaceIds: ["inviting-workspace"] });
  await page.route("**/api/v1/auth/invitations/expired-at-accept/accept", route => route.fulfill({
    status: 410, json: { error: { code: "invitation_expired" } },
  }));
  await page.goto("/w/inviting-workspace/workspace-management?invite=expired-at-accept");
  const identity = byId(page, "invitation.current-email");
  await expect(identity).toHaveText("使用 owner@example.com 加入");
  expect(fixtures.calls.some(call => call.path.includes("/inviting-workspace/select"))).toBe(false);
  await click(page, "invitation.accept");
  await expect(page.getByText("请邀请人发一条新链接。", { exact: true })).toBeVisible();
  await expect(byId(page, "invitation.accept")).toHaveCount(0);
});

test("投资详情按来源编号读取原工作区事件", async ({ page }) => {
  await installComposeApiFixtures(page);
  await page.goto("/w/workspace-1/investment-events");
  const response = page.waitForResponse(r => new URL(r.url()).pathname.startsWith("/api/v1/evidence/investment-events/"));
  await click(page, "investment.event.detail.open");
  const detail = await response;
  expect(new URL(detail.url()).pathname).toBe("/api/v1/evidence/investment-events/fixture%3Aorder%3A01%2F02");
  expect(detail.request().headers()["x-ft-workspace-id"]).toBe("workspace-1");
  await expect(byId(page, "investment.event.detail.content")).toContainText("买入苹果");
  await stableComposeBounds(page, byId(page, "investment.event.detail.content"));
  await click(page, "investment.event.detail.close");
  await expect(byId(page, "investment.event.detail.content")).toHaveCount(0);
});

test("投资流水区分空账本与筛选无结果，并能清除条件", async ({ page }) => {
  await installComposeApiFixtures(page);
  await page.route("**/api/v1/investment-events?*", route => route.fulfill({
    json: { data_version: 1, items: [], next_cursor: null, page_size: 50, filters: {} },
  }));
  await page.goto("/w/workspace-1/investment-events");
  await expect(page.getByText("暂无投资流水。", { exact: true })).toBeVisible();
  const search = page.getByRole("textbox", { name: "标的代码" }).last();
  await clickStableComposeTarget(page, search);
  await page.keyboard.type("AAPL");
  await expect(page.getByText("没有符合筛选条件的流水。", { exact: true })).toBeVisible();
  await click(page, "investment-events.clear-filters");
  await expect(page.getByText("暂无投资流水。", { exact: true })).toBeVisible();
});

test("接受邀请时可换账号并继续原链接", async ({ page }) => {
  const fixtures = await installComposeApiFixtures(page, {
    loginSession: { user: { id: "user-1", email: "new-member@example.invalid" }, active_workspace_id: null, workspaces: [] },
  });
  await page.goto("/w/inviting-workspace/workspace-management?invite=change-account");
  await expect(byId(page, "invitation.current-email")).toHaveText("使用 owner@example.com 加入");
  await click(page, "invitation.switch-account");
  await typeIntoComposeInput(page, '[id="auth.email"]', "new-member@example.invalid");
  await typeIntoComposeInput(page, '[id="auth.password"]', "Synthetic test password", { masked: true });
  await click(page, "auth.submit");
  await expect(byId(page, "invitation.current-email")).toHaveText("使用 new-member@example.invalid 加入");
  expect(fixtures.calls.some(call => call.path.endsWith("/invitations/change-account/accept"))).toBe(false);
  await click(page, "invitation.accept");
  await expect.poll(() => fixtures.calls.some(call => call.path.endsWith("/invitations/change-account/accept"))).toBe(true);
});

test("从分类更多操作可以一次移到指定同级分类前", async ({ page, baseURL }, info) => {
  await page.setViewportSize({ width: 1440, height: 950 });
  const email = `category-position-${crypto.randomUUID()}@example.invalid`;
  const authentication = await page.request.post(`${baseURL}/api/v1/auth/register`, {
    data: { email, password: "Synthetic test password" },
  });
  expect(authentication.ok()).toBe(true);
  const { token } = await authentication.json();
  const headers = { Authorization: `Bearer ${token}` };
  const workspaceResponse = await page.request.post(`${baseURL}/api/v1/auth/workspaces`, {
    headers, data: { name: "分类顺序测试" },
  });
  expect(workspaceResponse.ok()).toBe(true);
  const { active_workspace_id: workspace } = await workspaceResponse.json();
  const scopedHeaders = { ...headers, "X-FT-Workspace-ID": workspace };
  const ids: string[] = [];
  let revision = 0;
  for (const name of ["餐饮", "购物", "交通"]) {
    const response = await page.request.post(`${baseURL}/api/v1/cash-categories`, {
      headers: scopedHeaders, data: { name, expected_revision: revision },
    });
    expect(response.ok(), await response.text()).toBe(true);
    const created = await response.json();
    ids.push(created.id);
    revision = created.revision;
  }
  const child = await page.request.post(`${baseURL}/api/v1/cash-categories`, {
    headers: scopedHeaders, data: { name: "早餐", expected_revision: revision, parent_id: ids[0] },
  });
  expect(child.ok()).toBe(true);
  const breakfast = await child.json();
  const openCategories = async () => {
    await expect(page.locator(`[id="cash-category.more.${breakfast.id}"]`)).toBeAttached();
    await click(page, "management.directory.item.categories");
  };
  revision = breakfast.revision;
  const fullDownloads: string[] = [];
  page.on("request", request => {
    const path = new URL(request.url()).pathname;
    if (path === "/api/v1/ledger/pages" || path === "/api/v1/ledger/snapshot") fullDownloads.push(path);
  });
  await page.addInitScript(value => localStorage.setItem("finance-tracker:session-token", value), token);
  await page.goto(`/w/${workspace}/workspace-management`);
  await openCategories();
  await click(page, `cash-category.edit.${ids[0]}`);
  await typeIntoComposeInput(page, '[id="cash-category.name"]', '吃饭', { replace: true });
  await page.route("**/api/v1/cash-ledger/catalog", route => route.abort("failed"), { times: 1 });
  const rename = page.waitForResponse(response => response.request().method() === "PATCH" && response.url().endsWith(`/cash-categories/${ids[0]}`));
  await click(page, "cash-category.save");
  const renamed = await rename;
  expect(renamed.ok()).toBe(true);
  expect(renamed.request().postDataJSON().expected_revision).toBe(revision);
  revision = (await renamed.json()).revision;
  await page.waitForTimeout(850);
  await page.screenshot({ path: info.outputPath("category-refresh.png") });
  const refreshed = page.waitForResponse(response => response.url().endsWith("/cash-ledger/catalog"));
  // Web 独立对话框关闭后可能暂留旧语义节点，固定视口下回退到分类提示内的刷新按钮。
  if (await byId(page, "cash-category.refresh").isVisible()) await click(page, "cash-category.refresh");
  else await page.mouse.click(140, 177);
  const reloaded = (await (await refreshed).json()).categories;
  expect(reloaded.revision).toBe(revision);
  expect(reloaded.items[0]).toMatchObject({ id: ids[0], name: "吃饭" });
  await page.waitForTimeout(500);
  await page.screenshot({ path: info.outputPath("category-reloaded.png") });
  if (!(await byId(page, `cash-category.more.${ids[2]}`).isVisible())) {
    await page.reload();
    await openCategories();
  }
  await click(page, `cash-category.more.${ids[2]}`);
  await click(page, `cash-category.order.${ids[2]}`);
  await click(page, `cash-category.order-position.before:${ids[0]}`);
  const move = page.waitForResponse(response => response.request().method() === "POST" && response.url().endsWith("/reorder"));
  await click(page, "cash-category.order.confirm");
  const saved = await move;
  expect(saved.ok(), await saved.text()).toBe(true);
  expect(saved.request().postDataJSON()).toMatchObject({ direction: "before_target", target_id: ids[0], expected_revision: revision });
  const directory = await page.request.get(`${baseURL}/api/v1/cash-categories`, { headers: scopedHeaders });
  const { items } = await directory.json();
  expect(items.map((item: { name: string }) => item.name)).toEqual(["交通", "吃饭", "早餐", "购物"]);
  expect(items[2]).toMatchObject({ id: breakfast.id, path: ["吃饭", "早餐"] });
  expect(fullDownloads).toEqual([]);
  await page.screenshot({ path: info.outputPath("category-new-order.png") });
  await page.reload();
  await openCategories();
  const more = await stableComposeBounds(page, byId(page, `cash-category.more.${breakfast.id}`));
  const openBreakfastMenu = () => page.mouse.click(more.x + more.width / 2, more.y + more.height / 2);
  await openBreakfastMenu();
  const impactRequest = page.waitForResponse(response => response.url().endsWith(`/cash-categories/${breakfast.id}/deletion-impact`));
  await click(page, `cash-category.remove.${breakfast.id}`);
  const impact = await (await impactRequest).json();
  expect(impact).toMatchObject({ category_id: breakfast.id, direct_usage_count: 0, child_count: 0 });
  await expect(byId(page, "cash-category.delete.confirm")).toBeVisible();
  await page.waitForTimeout(400);
  await page.screenshot({ path: info.outputPath("category-delete.png") });
  // 确认前有另一笔流水采用了这个分类。旧确认不能清空它。
  const createAccount = await page.request.post(`${baseURL}/api/v1/accounts`, {
    headers: { ...scopedHeaders, "Idempotency-Key": crypto.randomUUID() }, data: { name: "工资卡", type: "cash", currencies: ["CNY"] },
  });
  expect(createAccount.ok(), await createAccount.text()).toBe(true);
  const account = await createAccount.json();
  const record = await page.request.post(`${baseURL}/api/v1/cash-records/commands`, {
    headers: { ...scopedHeaders, "Idempotency-Key": crypto.randomUUID(), "X-FT-Account-IDs": account.account_id },
    data: { account_name: "工资卡", amount: "-28", currency: "CNY", occurred_at: "2026-11-19T12:00:00Z",
      record_type: "consumption", category_id: breakfast.id, note: "门店" },
  });
  expect(record.ok(), await record.text()).toBe(true);
  const stale = page.waitForResponse(response => response.request().method() === "DELETE" && response.url().endsWith(`/cash-categories/${breakfast.id}`));
  const retryDirectory = page.waitForResponse(response => response.url().endsWith("/cash-ledger/catalog"));
  await click(page, "cash-category.delete.confirm");
  expect((await stale).status()).toBe(409);
  expect((await retryDirectory).ok()).toBe(true);
  await page.waitForTimeout(650);
  await page.screenshot({ path: info.outputPath("category-changed.png") });
  // 弹窗关闭后语义节点可能尚未恢复。笔数变化不移动原行。
  await openBreakfastMenu();
  const revised = page.waitForResponse(response => response.url().endsWith(`/cash-categories/${breakfast.id}/deletion-impact`));
  await click(page, `cash-category.remove.${breakfast.id}`);
  expect(await (await revised).json()).toMatchObject({ category_id: breakfast.id, direct_usage_count: 1, child_count: 0 });
  await page.waitForTimeout(500);
  await page.screenshot({ path: info.outputPath("category-in-use.png") });
  const deletion = page.waitForResponse(response => response.request().method() === "DELETE" && response.url().endsWith(`/cash-categories/${breakfast.id}`));
  const updated = page.waitForResponse(response => response.url().endsWith("/cash-ledger/catalog"));
  await click(page, "cash-category.delete.confirm");
  const receipt = await deletion;
  expect(receipt.ok(), await receipt.text()).toBe(true);
  expect(receipt.request().postDataJSON()).toEqual({
    confirmed: true, expected_revision: impact.revision, expected_category_revision: impact.category_revision, expected_usage_count: 1,
  });
  expect((await (await updated).json()).categories.items.map((item: { name: string }) => item.name)).toEqual(["交通", "吃饭", "购物"]);
  expect(fullDownloads).toEqual([]);
  await page.waitForTimeout(500);
  await page.screenshot({ path: info.outputPath("category-deleted.png") });
});

test("在线导入从目录请求失败恢复并切换工作区", async ({ page, baseURL }, info) => {
  await page.setViewportSize({ width: 1440, height: 1050 });
  const auth = await page.request.post(`${baseURL}/api/v1/auth/register`, {
    data: { email: `switch-${crypto.randomUUID()}@example.invalid`, password: "Synthetic test password" },
  });
  expect(auth.ok()).toBe(true);
  const { token } = await auth.json();
  const headers = { Authorization: `Bearer ${token}` };
  const create = async (name: string) => {
    const response = await page.request.post(`${baseURL}/api/v1/auth/workspaces`, { headers, data: { name } });
    expect(response.ok()).toBe(true);
    return (await response.json()).active_workspace_id;
  };
  const second = await create("另一本账");
  const first = await create("当前账本");
  const account = await page.request.post(`${baseURL}/api/v1/accounts`, {
    headers: { ...headers, "X-FT-Workspace-ID": first, "Idempotency-Key": crypto.randomUUID() }, data: { name: "仅原账本可见", type: "cash", currencies: ["CNY"] },
  });
  expect(account.ok()).toBe(true);
  await page.addInitScript(value => localStorage.setItem("finance-tracker:session-token", value), token);
  await page.goto(`/w/${first}/`);
  await expect(byId(page, "ledger.empty-import")).toBeVisible();
  let reads = 0;
  await page.route("**/api/v1/cash-ledger/catalog", route => ++reads === 1 ? route.abort("failed") : route.continue());
  await click(page, "ledger.empty-import");
  await expect(page.getByText("网络异常", { exact: true }).last()).toBeVisible();
  await page.screenshot({ path: info.outputPath("import-offline.png") });
  expect(reads).toBe(1);
  await click(page, "cash.import.load-retry");
  const addFiles = await stableComposeBounds(page, byId(page, "cash.import.add-files"));
  const chooser = page.waitForEvent("filechooser");
  await click(page, "cash.import.add-files");
  const uploaded = page.waitForResponse(r => r.url().endsWith("/cash-import/files"));
  await (await chooser).setFiles({ name: "原账本.csv", mimeType: "text/csv", buffer: Buffer.from([
    "支付宝账号：switch@example.invalid",
    "交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注",
    "2025-01-02 12:00:00,购物,商户,午餐,支出,28,余额,交易成功,single01,,",
  ].join("\n")) });
  expect((await uploaded).ok()).toBe(true);
  await expect(byId(page, "cash.import.to-accounts")).toBeEnabled();
  expect(reads).toBe(2);
  await click(page, "workspace.switcher");
  const next = page.waitForResponse(r => r.url().endsWith("/cash-ledger/catalog") &&
    r.request().headers()["x-ft-workspace-id"] === second);
  await clickStableComposeTarget(page, page.getByRole("button", { name: /另一本账/ }).last());
  expect((await (await next).json()).accounts).toEqual([]);
  await expect(page).toHaveURL(`/w/${second}/cash-import`);
  await page.mouse.move(720, 460);
  await page.keyboard.press("Escape");
  await page.waitForTimeout(650);
  await page.screenshot({ path: info.outputPath("import-switched.png") });
  // 工作区菜单关闭后，浏览器的无障碍树可能仍停留在菜单层。用切换前的按钮位置选文件。
  const fresh = page.waitForEvent("filechooser", { timeout: 8000 });
  await page.mouse.click(addFiles.x + addFiles.width / 2, addFiles.y + addFiles.height / 2);
  const newUpload = page.waitForResponse(r => r.url().endsWith("/cash-import/files"), { timeout: 10000 });
  await (await fresh).setFiles({ name: "新账本.csv", mimeType: "text/csv", buffer: Buffer.from([
    "支付宝账号：switch@example.invalid",
    "交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注",
    "2025-01-02 12:00:00,购物,商户,午餐,支出,10,余额,交易成功,single02,,",
  ].join("\n")) });
  const response = await newUpload;
  expect(response.request().headers()["x-ft-workspace-id"]).toBe(second);
  expect(response.ok()).toBe(true);
  const current = await response.json();
  expect(current.session_id).not.toBe((await (await uploaded).json()).session_id);
  expect(current.files).toHaveLength(1);
  expect(current.files[0].recognized_row_count).toBe(1);
  await page.reload();
  await click(page, "cash.import.to-accounts");
  const group = page.locator('[id^="cash.import.account-group-"]:visible');
  await expect(group).toHaveCount(1);
  await clickStableComposeTarget(page, group.locator('[id^="cash.import.account-"]:visible').last());
  await expect(byId(page, "choice-overlay-menu")).toBeVisible();
  await expect(page.getByText(/原账本.csv|仅原账本可见/)).toHaveCount(0);
});

for (const { mixed, bank, credit } of [
  { mixed: false, bank: false, credit: false },
  { mixed: true, bank: false, credit: false },
  { mixed: false, bank: true, credit: false },
  { mixed: false, bank: false, credit: true },
]) {
  test(`在线导入从${credit ? "工行信用卡显示异常行原因" : bank ? "建行账单跳过未知币种" : "微信账单跳过缺少方向的转账"}（${mixed ? "同单号有效消费" : "只有非法行"}）`, async ({ page, baseURL }, info) => {
    await page.setViewportSize({ width: 1440, height: 1050 });
    const { token, workspace } = await setupTransfer(page.request, baseURL, "USD");
    await page.addInitScript(value => localStorage.setItem("finance-tracker:session-token", value), token);
    await page.goto(`/w/${workspace}/cash-import`);
    const chooser = page.waitForEvent("filechooser");
    await click(page, "cash.import.add-files");
    const upload = page.waitForResponse(r => r.url().endsWith("/cash-import/files"));
    await (await chooser).setFiles({ name: "statement.csv", mimeType: "text/csv", buffer: Buffer.from(credit ? [
      "入账日期,交易卡号,收支,交易币种,交易金额,入账币种,入账金额,账户余额,对方户名,对方账号,摘要,交易场所",
      "2025-01-03 10:00:00,0000000000000101,贷,美元,1.00,人民币,1$2,0,,,退货,甲",
      "2025-01-03 10:xx:01,0000000000000101,贷,美元,1.00,人民币,7.00,0,,,退货,甲",
      "2025-01-03 10:00:01,0000000000000101,,美元,1.00,人民币,7.00,-7.00,,,消费,甲",
      "2025-01-03 10:00:02,0000000000000101,贷,美元,2.00,人民币,-14.00,-21.00,,,退货,乙",
    ].join("\n") : bank ? [
      "卡号：6222123456781234",
      "序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名",
      "1,消费,,汇,20260103,-28,,茶馆,99000001/原币",
    ].join("\n") : [
      "微信支付账单明细",
      "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注",
      "2023-01-31 18:47:09,转账,朋友,午饭,,7.40,银行卡,转账成功,WX01,M01,",
      ...(mixed ? ["2023-02-01 12:00:00,商户消费,商户,午餐,支出,18,零钱,已支付,WX01,M02,"] : []),
    ].join("\n")) });
    expect((await upload).ok()).toBe(true);
    await click(page, "cash.import.to-accounts");
    const group = page.locator('[id^="cash.import.account-group-"]:visible');
    await expect(group).toHaveCount(mixed ? 1 : 0);
    const review = await stableComposeBounds(page, byId(page, "cash.import.review"));
    if (mixed) {
      await clickStableComposeTarget(page, group.locator('[id^="cash.import.account-"]:visible').last());
      await page.waitForTimeout(450);
      await clickStableComposeTarget(page, byId(page, "choice-overlay-menu").getByRole("button", { name: "转出账户", exact: true }).last());
    }
    const currencies = mixed ? page.waitForResponse(r => r.url().includes("/accounts/currency-requirements"), {timeout: 10000}) : null;
    if (mixed) {
      await page.waitForTimeout(600);
      await page.screenshot({ path: info.outputPath("automatic-currency.png") });
    }
    // 真实服务生成预览，模拟已经占满计算名额的传输过程。
    if (mixed) {
      const job = { job_id: "04cdb04e-967a-4fc6-96f7-752e119b823c" };
      let result: unknown;
      await page.route("**/cash-import/plans", async route => {
        const response = await route.fetch();
        expect(response.status()).toBe(200);
        result = await response.json();
        await route.fulfill({ status: 202, json: job });
      });
      await page.route("**/cash-import/preview-jobs", async route => {
        expect(route.request().postDataJSON()).toEqual(job);
        expect(route.request().headers()["x-ft-workspace-id"]).toBe(workspace);
        await page.screenshot({ path: info.outputPath("preview-queued.png") });
        await route.fulfill({ status: 200, json: result });
      });
    }
    const planned = page.waitForResponse(r => r.url().endsWith(mixed ? "/cash-import/preview-jobs" : "/cash-import/plans"));
    await page.waitForTimeout(450);
    await page.mouse.click(review.x + review.width / 2, review.y + review.height / 2);
    if (currencies) expect((await (await currencies).json()).results[0].account.currencies).toEqual(["USD","CNY"]);
    expect(await (await planned).json()).toMatchObject({ posted_count: mixed ? 1 : 0, draft_count: 0 });
    // 重新打开同一预览，验证跳过原因也能恢复。
    await page.reload();
    await click(page, "cash.import.filter-skip");
    const details = byId(page, "cash.import.items");
    await expect(details).toContainText(bank ? "账单币种缺失或无法识别，已跳过" : "收支方向缺失或无法识别，已跳过");
    if (credit) {
      await expect(details).toContainText("金额缺失或无效，已跳过");
      await expect(details).toContainText("交易时间缺失或无效，已跳过");
      await expect(details).toContainText("收支方向与金额符号矛盾，已跳过");
    } else {
      await expect(details).toContainText(bank ? "建设银行" : "微信支付");
    }
    await page.waitForTimeout(550);
    await page.screenshot({ path: info.outputPath(credit ? "credit-errors.png" : bank ? "bank-unknown.png" : mixed ? "wechat-skipped.png" : "wechat-empty.png") });
  });
}

test("再次导入预览已入账订单的变化并切换处理方式", async ({ page, baseURL }, info) => {
  await page.setViewportSize({ width: 1440, height: 1050 });
  const auth = await page.request.post(`${baseURL}/api/v1/auth/register`, {
    data: { email: `import-${crypto.randomUUID()}@example.invalid`, password: "Synthetic test password" },
  });
  expect(auth.ok()).toBe(true);
  const { token } = await auth.json();
  const headers = { Authorization: `Bearer ${token}` };
  const ws = await page.request.post(`${baseURL}/api/v1/auth/workspaces`, { headers, data: { name: "账单测试" } });
  expect(ws.ok()).toBe(true);
  const { active_workspace_id: workspace } = await ws.json();
  const accounts = [];
  for (const name of ["余额"]) {
    const account = await page.request.post(`${baseURL}/api/v1/accounts`, {
      headers: { ...headers, "X-FT-Workspace-ID": workspace, "Idempotency-Key": crypto.randomUUID() },
      data: { name, type: "cash", currencies: ["CNY"] },
    });
    expect(account.ok()).toBe(true);
    accounts.push(await account.json());
  }
  await page.addInitScript(value => localStorage.setItem("finance-tracker:session-token", value), token);
  const preview = async (party: string) => {
    await page.goto(`/w/${workspace}/cash-import`);
    const chooser = page.waitForEvent("filechooser");
    await click(page, "cash.import.add-files");
    const upload = page.waitForResponse(r => r.url().endsWith("/cash-import/files"));
    await (await chooser).setFiles({ name: "支付宝.csv", mimeType: "text/csv", buffer: Buffer.from([
      "支付宝账号：test@example.invalid",
      "交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注",
      `2025-01-02 12:00:00,购物,${party},咖啡两杯,支出,30,余额,交易成功,coffee01,,`,
    ].join("\n")) });
    expect((await upload).ok()).toBe(true);
    await click(page, "cash.import.to-accounts");
    const review = byId(page, "cash.import.review");
    const bounds = await stableComposeBounds(page, review);
    const picker = page.locator('[id^="cash.import.account-group-"]:visible [id^="cash.import.account-"]:visible').last();
    await clickStableComposeTarget(page, picker);
    const menu = byId(page, "choice-overlay-menu");
    await clickStableComposeTarget(page, menu.getByRole("button", { name: "余额", exact: true }).last());
    await page.waitForTimeout(450);
    const items = page.waitForResponse(r => r.url().endsWith("/cash-import/plans/items"));
    await page.mouse.click(bounds.x + bounds.width / 2, bounds.y + bounds.height / 2);
    expect((await items).ok()).toBe(true);
    await page.reload();
    await expect(byId(page, "cash.import.confirm")).toBeEnabled();
  };
  const confirm = async () => {
    const saved = page.waitForResponse(r => r.url().endsWith("/plans/confirm"));
    await click(page, "cash.import.confirm");
    await expect(byId(page, "cash.import.return")).toBeVisible();
    const result = await (await saved).json();
    await click(page, "cash.import.return");
    await page.waitForURL(url => !url.pathname.includes("cash-import"));
    return result;
  };
  await preview("");
  expect(await confirm()).toMatchObject({ posted_count: 1 });
  await preview("咖啡店");
  const open = async (label: string) => {
    const row = page.locator('[id^="ledger.record-import-"]:visible').first();
    await expect(row).toContainText(label);
    await clickStableComposeTarget(page, row);
    await expect(byId(page, "cash.import.update-choice")).toBeEnabled();
  };
  await open("随导入更新");
  await expect(byId(page, "cash.import.changes")).toContainText("咖啡店");
  await expect(byId(page, "cash.import.changes")).not.toContainText("咖啡两杯");
  await page.waitForTimeout(450);
  await page.screenshot({ path: info.outputPath("update-preview.png") });
  await click(page, "cash.import.update-choice");
  await open("稍后处理");
  await click(page, "cash.import.update-choice");
  await expect(byId(page, "cash.import.confirm")).toBeEnabled();
  expect(await confirm()).toMatchObject({ posted_count: 0, updated_count: 1, deferred_count: 0 });
});

test("在线导入从选择文件返回默认账本后可反复查看待确认", async ({ page, baseURL }, info) => {
  await page.setViewportSize({ width: 1440, height: 1050 });
  const auth = await page.request.post(`${baseURL}/api/v1/auth/register`, {
    data: { email: `import-${crypto.randomUUID()}@example.invalid`, password: "Synthetic test password" },
  });
  expect(auth.ok()).toBe(true);
  const { token } = await auth.json();
  const headers = { Authorization: `Bearer ${token}` };
  const ws = await page.request.post(`${baseURL}/api/v1/auth/workspaces`, { headers, data: { name: "账单测试" } });
  expect(ws.ok()).toBe(true);
  const { active_workspace_id: workspace } = await ws.json();
  const accounts = [];
  for (const name of ["余额", "花呗"]) {
    const account = await page.request.post(`${baseURL}/api/v1/accounts`, {
      headers: { ...headers, "X-FT-Workspace-ID": workspace, "Idempotency-Key": crypto.randomUUID() },
      data: { name, type: "cash", currencies: ["CNY"] },
    });
    expect(account.ok()).toBe(true);
    accounts.push(await account.json());
  }
  const legacy: string[] = [];
  const writes: string[] = [];
  let expectedPageDisconnect = false;
  const errors: string[] = [];
  page.on("console", msg => {
    if (msg.type() !== "error" || msg.text().startsWith("Accessing `memory` via `wasmExports` is deprecated.")) return;
    if (expectedPageDisconnect && msg.location().url.endsWith("/cash-ledger/page") && msg.text().includes("net::ERR_FAILED")) {
      expectedPageDisconnect = false;
      return;
    }
    if (msg.location().url.endsWith("/cash-import/plans/confirm") && msg.text().includes("net::ERR_CONNECTION_RESET")) return;
    if (!msg.text().includes("status of 409") || !msg.location().url.endsWith("/cash-import/plans/confirm"))
      errors.push(msg.text().slice(0, 100));
  });
  page.on("request", r => {
    const path = new URL(r.url()).pathname;
    if (path.endsWith("/plans/confirm") || path.endsWith("/cash-import/files")) writes.push(path);
    if (/\/ledger\/(pages|snapshot)|\/write-set|\/cash-import-worker\//.test(path)) legacy.push(path);
  });
  await page.addInitScript(value => localStorage.setItem("finance-tracker:session-token", value), token);
  await page.goto(`/w/${workspace}/cash-import`);
  const chooser = page.waitForEvent("filechooser");
  await click(page, "cash.import.add-files");
  let release!: () => void;
  const uploadGate = new Promise<void>(resolve => { release = resolve; });
  await page.route("**/cash-import/files", async route => {
    await uploadGate;
    await route.continue();
  }, { times: 1 });
  const started = page.waitForRequest(r => r.url().endsWith("/cash-import/files"));
  const upload = page.waitForResponse(r => r.url().endsWith("/cash-import/files"));
  try {
    await (await chooser).setFiles({ name: "支付宝.csv", mimeType: "text/csv", buffer: Buffer.from([
      "支付宝账号：test@example.invalid",
      "交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注",
      "2025-01-01 00:01:00,购物,商户,组合,支出,100,余额&花呗,交易成功,mixed01,,",
      "2025-01-02 12:00:00,购物,商户,午餐,支出,28,余额,交易成功,single01,,",
    ].join("\n")) });
    await started;
    await click(page, "cash.import.close");
    const notice = byId(page, "cash.import.file-notice").getByText("请等待当前操作完成。");
    await expect(notice).toBeVisible();
    await page.keyboard.press("Escape");
    await expect(notice).toHaveCount(1);
  } finally {
    release();
  }
  expect((await upload).ok()).toBe(true);
  await click(page, "cash.import.to-accounts");
  await expect(byId(page,"cash.import.review")).toBeVisible();
  const groups = page.locator('[id^="cash.import.account-group-"]:visible');
  await expect(groups).toHaveCount(2);
  for (const [index, name] of ["余额", "花呗"].entries()) {
    const picker = groups.nth(index).locator('[id^="cash.import.account-"]:visible').last();
    await clickStableComposeTarget(page, picker);
    const menu = byId(page, "choice-overlay-menu");
    await clickStableComposeTarget(page, menu.getByRole("button", { name, exact: true }).last());
    await expect(menu).toHaveCount(0);
    await expect(picker).toContainText(name);
  }
  await page.screenshot({ path: info.outputPath("accounts.png") });
  const planned = page.waitForResponse(r => r.url().endsWith("/cash-import/plans"));
  const items = page.waitForResponse(r => r.url().endsWith("/cash-import/plans/items") &&
    r.request().postDataJSON().confirmation_status === "all");
  await click(page, "cash.import.review");
  expect((await planned).request().postDataJSON().account_selections).toHaveLength(2);
  expect(await (await planned).json()).toMatchObject({ posted_count: 1, draft_count: 1 });
  const preview = (await (await items).json()).items;
  expect(preview).toHaveLength(2);
  expect(preview).toContainEqual(expect.objectContaining({ occurred_at: "2024-12-31T16:01:00+00:00", amount: "-100" }));
  await expect(page.getByRole("button", { name: "全部 2", exact: true })).toBeVisible();
  await clickStableComposeTarget(page, page.getByRole("button", { name: "草稿 1", exact: true }));
  await expect(page.locator('[id^="ledger.record-import-"]:visible')).toHaveCount(1);
  await page.waitForTimeout(650);
  await page.screenshot({path:info.outputPath("preview.png")});
  // 恢复预览期间让目录请求保持挂起，避免遗漏尚未读取的账户操作。
  let releaseCatalog!: () => void;
  const gate = new Promise<void>(resolve => { releaseCatalog = resolve; });
  const catalogUrl = "**/api/v1/cash-ledger/catalog";
  await page.route(catalogUrl, async route => {
    await gate;
    await route.continue();
  });
  const reopened = page.waitForResponse(r => r.url().endsWith("/cash-import/plans/items"));
  await page.reload();
  try {
    expect((await reopened).ok()).toBe(true);
    await expect(byId(page, "cash.import.confirm")).toBeVisible();
    await page.waitForTimeout(450);
    await expect(byId(page, "cash.import.confirm")).toBeDisabled({ timeout: 1500 });
  } finally {
    releaseCatalog();
  }
  await expect(byId(page, "cash.import.confirm")).toBeEnabled();
  const reviewRow = page.locator('[id^="ledger.record-import-"]:visible').filter({ hasText: "草稿" });
  await expect(reviewRow).toContainText("缺少各账户金额");
  await expect(page.getByText("补齐信息", {exact: true})).toHaveCount(0);
  await clickStableComposeTarget(page, reviewRow);
  await expect(byId(page, "cash.import.status")).toContainText("缺少各账户金额");
  await expect(byId(page, "cash.import.amount")).toContainText("-100 CNY");
  await expect(byId(page, "cash.import.components")).toContainText(/余额.*待补金额.*花呗.*待补金额/);
  await expect(byId(page, "cash.draft.editor")).toHaveCount(0);
  await page.waitForTimeout(450);
  await page.screenshot({path:info.outputPath("review-detail.png")});
  await click(page, "ledger.record-panel.close");
  const [balance] = accounts;
  const renamed = await page.request.patch(`${baseURL}/api/v1/accounts/by-id/${balance.account_id}?workspace_id=${workspace}`, {
    headers: { ...headers, "X-FT-Workspace-ID": workspace, "Idempotency-Key": crypto.randomUUID() },
    data: { expected_revision: balance.account_revision, patch: { name: "日常余额" } },
  });
  expect(renamed.ok(), await renamed.text()).toBe(true);
  const rejected = page.waitForResponse(r => r.url().endsWith("/cash-import/plans/confirm"));
  await click(page, "cash.import.confirm");
  expect((await rejected).status()).toBe(409);
  expect(await (await rejected).json()).toMatchObject({ error: { code: "ledger_version_mismatch" } });
  await expect(byId(page, "cash.import.resolve")).toContainText("重新生成预览");
  await expect(page.getByText("数据已变化，请重新生成预览。")).toBeVisible();
  await page.waitForTimeout(650);
  await page.screenshot({ path: info.outputPath("changed.png") });
  const resolved = page.waitForResponse(r => r.url().endsWith("/cash-import/plans/resolve"));
  const fresh = page.waitForResponse(r => r.url().endsWith("/cash-import/plans"));
  await click(page, "cash.import.resolve");
  expect(await (await resolved).json()).toMatchObject({ status: "not_committed" });
  expect((await fresh).ok()).toBe(true);
  expect((await (await fresh).json()).plan_id).not.toBe((await (await planned).json()).plan_id);
  await expect(byId(page, "cash.import.confirm")).toBeEnabled();
  await page.waitForTimeout(450);
  await page.screenshot({ path: info.outputPath("replanned.png") });
  await click(page, "cash.import.back-accounts");
  await expect(groups).toHaveCount(2);
  await expect(groups.first()).toContainText("日常余额");
  await page.waitForTimeout(450);
  await page.screenshot({ path: info.outputPath("renamed.png") });
  await click(page, "cash.import.review");
  await expect(byId(page, "cash.import.confirm")).toBeEnabled();
  // 服务端完成入账后丢弃响应，客户端只能按原操作读取结果。
  let releaseConfirmation!: () => void;
  const confirmationGate = new Promise<void>(resolve => { releaseConfirmation = resolve; });
  let committedReceipt: { receipt_id: string, posted_count: number, draft_count: number } | undefined;
  await page.route("**/cash-import/plans/confirm", async route => {
    const saved = await route.fetch();
    expect(saved.ok()).toBe(true);
    committedReceipt = await saved.json();
    await confirmationGate;
    await route.abort("connectionreset");
  }, { times: 1 });
  try {
    await click(page, "cash.import.confirm");
    await expect(byId(page, "cash.import.waiting")).toBeVisible();
    await expect(byId(page, "cash.import.close")).toBeDisabled();
    await expect(byId(page, "cash.import.cancel-confirmation")).toHaveCount(0);
    await expect(page.getByText("取消导入", { exact: true })).toHaveCount(0);
    await page.keyboard.press("Escape");
    await expect(byId(page, "cash.import.waiting")).toBeVisible();
    await expect.poll(() => committedReceipt?.receipt_id).toBeTruthy();
    await page.waitForTimeout(450);
    await page.screenshot({ path: info.outputPath("waiting.png") });
  } finally {
    releaseConfirmation();
  }
  await expect(byId(page, "cash.import.resolve")).toBeEnabled();
  const lookup = page.waitForResponse(r => r.url().endsWith("/cash-import/plans/resolve"));
  await click(page, "cash.import.resolve");
  const recovered = await (await lookup).json();
  expect(recovered.status).toBe("committed");
  const receipt = committedReceipt!;
  expect(recovered.receipt.receipt_id).toBe(receipt.receipt_id);
  await expect(byId(page, "cash.import.review-pending")).toHaveCount(0);
  await expect(byId(page, "cash.import.pending-guide")).toBeVisible();
  expect(receipt.posted_count).toBe(1);
  expect(receipt.draft_count).toBe(1);
  await page.waitForTimeout(650);
  await page.screenshot({ path: info.outputPath("confirmed.png") });
  // 重新打开结果时只读取同一张收据，不能再次提交。
  const fetches: string[] = [];
  page.on("request", request => {
    const path = new URL(request.url()).pathname;
    if (path.endsWith("/cash-import/plans/confirm") || path.endsWith("/cash-import/receipt") ||
        (path.endsWith("/cash-ledger/page") && request.postDataJSON().filters.import_receipt_id === receipt.receipt_id)) {
      fetches.push(path.split("/").pop()!);
    }
  });
  let failPending = true;
  await page.route("**/api/v1/cash-ledger/page", async route => {
    if (failPending && route.request().postDataJSON().filters.import_receipt_id === receipt.receipt_id) {
      failPending = false;
      expectedPageDisconnect = true;
      await route.abort();
    } else await route.continue();
  });
  const restored = page.waitForResponse(r => r.url().endsWith("/cash-import/receipt"), { timeout: 12000 });
  await page.reload();
  expect((await (await restored).json()).receipt_id).toBe(receipt.receipt_id);
  await expect(byId(page, "cash.import.result")).toContainText("导入结果已保存，未能读取本次待处理的收支");
  await expect(byId(page, "cash.import.resolve")).toHaveCount(0);
  await page.screenshot({path:info.outputPath("receipt-retry.png")});
  await click(page, "cash.import.result.retry");
  await expect(byId(page,"cash.import.pending-guide")).toBeVisible();
  expect(fetches).toEqual(["receipt", "page", "page"]);
  await page.unroute("**/api/v1/cash-ledger/page");
  await page.screenshot({path:info.outputPath("receipt.png")});
  const pending = page.waitForResponse(r => r.url().endsWith("/cash-ledger/page") &&
      !r.request().postDataJSON().filters.import_receipt_id && !r.request().postDataJSON().filters.confirmation_status);
  await click(page,"cash.import.return");
  expect((await pending).ok()).toBe(true);
  await expect(page.getByRole("button", { name: /2025年1月2日 12:00 日常余额.*-28 CNY/ })).toBeVisible();
  await click(page,"ledger.filter.pending");
  await page.waitForTimeout(450);
  await expect(page.getByRole("button", { name: /2025年1月1日 00:01 日常余额、花呗.*草稿\s+.*-100 CNY/ })).toBeVisible();
  await expect(page.getByRole("button", { name: /2025年1月2日 12:00 日常余额.*-28 CNY/ })).toHaveCount(0);
  await page.screenshot({ path: info.outputPath("pending.png") });
  const all = page.waitForResponse(r => r.url().endsWith("/cash-ledger/page") &&
    !r.request().postDataJSON().filters.import_receipt_id);
  await click(page,"ledger.filter.pending");
  expect((await all).ok()).toBe(true);
  await expect(page.getByRole("button", { name: /2025年1月2日 12:00 日常余额.*-28 CNY/ })).toBeVisible();
  const draft = page.getByRole("button", { name: /2025年1月1日 00:01 日常余额、花呗.*草稿\s+.*-100 CNY/ });
  const pageErrors: string[] = [];
  page.on("pageerror", () => pageErrors.push("pageerror"));
  page.on("response", response => {
    if (response.status() >= 400 && response.url().includes("/api/")) pageErrors.push(String(response.status()));
  });
  const current = page.waitForResponse(r => r.url().endsWith("/cash-ledger/record"));
  await clickStableComposeTarget(page, draft);
  expect((await current).ok()).toBe(true);
  await expect(byId(page, "cash.current.pending-draft")).toContainText("请补充各账户金额");
  await expect(page.getByText("补充信息", {exact: true})).toHaveCount(0);
  await page.waitForTimeout(450);
  await expect(byId(page, "cash.draft.editor")).toBeVisible();
  await page.waitForTimeout(500);
  const revealDraftControl = async (id: string, direction: 1 | -1 = 1) => {
    const panel = await stableComposeBounds(page, byId(page, "cash.current.detail"));
    await page.mouse.move(panel.x + panel.width / 2, panel.y + panel.height / 2);
    await expect.poll(async () => {
      const target = await byId(page, id).boundingBox({ timeout: 500 }).catch(() => null);
      if (target && target.y > panel.y + 8 && target.y + target.height <= panel.y + panel.height - 8) return true;
      await page.mouse.wheel(0, target ? target.y - panel.y - panel.height / 2 : direction * 340);
      return false;
    }, { intervals: [400], message: id }).toBe(true);
  };
  const amounts = page.locator('[id^="cash.draft.allocation-"][id$="-amount"]');
  await expect(amounts).toHaveCount(2);
  await revealDraftControl("cash.draft.finalize");
  await click(page, "cash.draft.finalize");
  await expect(byId(page, "cash.draft.allocation-0-amount.warning")).toContainText("请输入金额");
  await expect(amounts.first()).toBeInViewport();
  await revealDraftControl("cash.draft.allocation-1-amount");
  await page.screenshot({ path: info.outputPath("editing.png") });
  const secondAmount = "cash.draft.allocation-1-amount";
  await typeIntoComposeInput(page, `[id="${secondAmount}"]`, "-0.1234567890123456789", {replace:true});
  await revealDraftControl("cash.draft.save");
  await click(page, "cash.draft.save");
  await expect(byId(page, secondAmount)).toHaveAccessibleName(/金额整数最多 20 位，小数最多 18 位/);
  const focusedAmount = () => page.evaluate(() => {
    let active = document.activeElement;
    while (active?.shadowRoot?.activeElement) active = active.shadowRoot.activeElement;
    return active instanceof HTMLInputElement && active.classList.contains("compose-backing-field") ? active.value : null;
  });
  await expect.poll(focusedAmount).toBe("-0.1234567890123456789");
  await page.screenshot({ path: info.outputPath("split-limit.png") });
  const firstAmount = "cash.draft.allocation-0-amount";
  await revealDraftControl(firstAmount, -1);
  await typeIntoComposeInput(page, `[id="${firstAmount}"]`, "-", { replace: true });
  await revealDraftControl("cash.draft.save");
  await click(page, "cash.draft.save");
  await expect.poll(focusedAmount).toBe("-");
  // 两行都填错时，改正首行的过程中不能将后续数字写进另一个账户。
  await page.keyboard.press("End");
  await page.keyboard.insertText("4");
  await expect(byId(page, firstAmount)).toHaveAccessibleName("金额");
  await page.keyboard.insertText("0");
  await expect.poll(focusedAmount, { timeout: 3000 }).toBe("-40");
  await revealDraftControl(secondAmount);
  await typeIntoComposeInput(page, `[id="${secondAmount}"]`, "-60", { replace: true });
  await expect(page.locator('[id="cash.current.pending-draft"]')).toContainText("修改尚未保存");
  await revealDraftControl("cash.draft.save");
  await page.screenshot({ path: info.outputPath("filled.png") });
  const saveDraft = page.waitForResponse(r => r.url().endsWith("/commit"), {timeout: 10000});
  await click(page, "cash.draft.save");
  expect((await (await saveDraft).json()).summary.saved_draft).toBe(1);
  await page.waitForTimeout(900);
  await page.screenshot({ path: info.outputPath("saved-draft.png") });
  await expect(byId(page, "cash.current.pending-draft")).toContainText("待确认", {timeout:2500});
  await expect(byId(page, "cash.current.pending-draft")).not.toContainText("请补充");
  await click(page, "ledger.record-panel.close");
  await expect(draft).toBeVisible();
  await clickStableComposeTarget(page, draft);
  await expect(byId(page, "cash.current.pending-draft")).toContainText("待确认");
  await expect(byId(page, "cash.draft.editor")).toBeVisible();
  await page.waitForTimeout(500);
  await revealDraftControl("cash.draft.allocation-1-amount");
  await typeIntoComposeInput(page, '[id="cash.draft.allocation-1-amount"]', "", {replace: true});
  await expect(page.locator('[id="cash.current.pending-draft"]')).toContainText("请补充各账户金额");
  await revealDraftControl("cash.draft.save");
  const extra = page.waitForResponse(r => r.url().includes("/items/") && r.url().includes("cash-mutations"));
  await click(page, "cash.draft.save");
  expect((await extra).ok()).toBe(true);
  await page.waitForTimeout(650);
  await page.mouse.move(1200, 780);
  await page.mouse.wheel(0, -2600);
  await page.waitForTimeout(650);
  await page.screenshot({ path: info.outputPath("attention.png") });
  const restore = page.waitForResponse(r => r.url().endsWith("/commit"), {timeout: 10000});
  await click(page, "cash.maintenance.confirm");
  expect((await (await restore).json()).summary.saved_draft).toBe(1);
  await expect(byId(page, "cash.current.pending-draft")).toContainText("请补充各账户金额");
  await page.waitForTimeout(550);
  await revealDraftControl("cash.draft.allocation-1-amount");
  await typeIntoComposeInput(page, '[id="cash.draft.allocation-1-amount"]', "-60");
  await revealDraftControl("cash.draft.finalize");
  const finalized = page.waitForResponse(r => r.url().endsWith("/commit"), {timeout: 10000});
  await click(page, "cash.draft.finalize");
  expect((await (await finalized).json()).summary.finalized_draft).toBe(1);
  await page.waitForTimeout(900);
  await page.screenshot({ path: info.outputPath("finalized.png") });
  await expect(byId(page, "cash.current.pending-draft")).toHaveCount(0);
  expect(pageErrors).toEqual([]);
  expect(writes).toEqual(["/api/v1/cash-import/files", "/api/v1/cash-import/plans/confirm", "/api/v1/cash-import/plans/confirm"]);
  expect(errors).toEqual([]);
  expect(legacy).toEqual([]);
});

test("批量设置分类只刷新在线收支列表", async ({ page, baseURL }, info) => {
  await page.setViewportSize({ width: 1440, height: 950 });
  const email = `classification-${crypto.randomUUID()}@example.invalid`;
  const authentication = await page.request.post(`${baseURL}/api/v1/auth/register`, {
    data: { email, password: "Synthetic test password" },
  });
  expect(authentication.ok()).toBe(true);
  const { token } = await authentication.json();
  const headers = { Authorization: `Bearer ${token}` };
  const workspaceResponse = await page.request.post(`${baseURL}/api/v1/auth/workspaces`, {
    headers, data: { name: "给收支设置分类" },
  });
  expect(workspaceResponse.ok()).toBe(true);
  const { active_workspace_id: workspace } = await workspaceResponse.json();
  const scopedHeaders = { ...headers, "X-FT-Workspace-ID": workspace };
  const created = await page.request.post(`${baseURL}/api/v1/cash-categories`, {
    headers: scopedHeaders, data: { name: "吃饭", expected_revision: 0 },
  });
  expect(created.ok()).toBe(true);
  const category = await created.json();
  const fullDownloads: string[] = [];
  page.on("request", request => {
    const path = new URL(request.url()).pathname;
    if (path === "/api/v1/ledger/pages" || path === "/api/v1/ledger/snapshot") fullDownloads.push(path);
  });
  await page.addInitScript(value => localStorage.setItem("finance-tracker:session-token", value), token);
  const createAccount = await page.request.post(`${baseURL}/api/v1/accounts`, {
    headers: { ...scopedHeaders, "Idempotency-Key": crypto.randomUUID() }, data: { name: "工资卡", type: "cash", currencies: ["CNY"] },
  });
  expect(createAccount.ok(), await createAccount.text()).toBe(true);
  const account = await createAccount.json();
  const record = await page.request.post(`${baseURL}/api/v1/cash-records/commands`, {
    headers: { ...scopedHeaders, "Idempotency-Key": crypto.randomUUID(), "X-FT-Account-IDs": account.account_id },
    data: { account_name: "工资卡", amount: "-28", currency: "CNY", occurred_at: "2026-11-19T12:00:00Z",
      record_type: "consumption", note: "门店" },
  });
  expect(record.ok(), await record.text()).toBe(true);
  const income = await page.request.post(`${baseURL}/api/v1/cash-records/commands`, {
    headers: { ...scopedHeaders, "Idempotency-Key": crypto.randomUUID(), "X-FT-Account-IDs": account.account_id },
    data: { account_name: "工资卡", amount: "7", currency: "CNY", occurred_at: "2026-11-19T13:00:00Z",
      record_type: "income", note: "入账" },
  });
  expect(income.ok(), await income.text()).toBe(true);
  const ledgerPage = () => page.waitForResponse(response => response.url().endsWith("/cash-ledger/page"));
  for (const clear of [false, true]) {
    const opening = ledgerPage();
    await page.goto(`/w/${workspace}/`);
    const ledger = await (await opening).json();
    const targets: string[] = ledger.items.map((row: { projection_id: string }) => row.projection_id);
    expect(targets).toHaveLength(2);
    for (const target of targets) await click(page, `ledger.record-checkbox-${target}`);
    // 进入多选状态后操作菜单自动展开。
    await expect(byId(page, "ledger.selected-count")).toBeVisible();
    await click(page, "ledger.batch-category");
    const apply = await stableComposeBounds(page, byId(page, "ledger.category.apply"));
    await click(page, "ledger.category-picker");
    await click(page, `choice-option-${clear ? "__uncategorized__" : category.id}`);
    await page.waitForTimeout(400);
    await page.screenshot({ path: info.outputPath(clear ? "clear.png" : "classify.png") });
    const applied = page.waitForResponse(response => response.url().endsWith("/cash-projections/categories"));
    const refreshedLedger = ledgerPage();
    // 下拉菜单关闭后复用当前对话框中应用按钮的位置。
    await page.mouse.click(apply.x + apply.width / 2, apply.y + apply.height / 2);
    const classification = await applied;
    expect(classification.ok(), await classification.text()).toBe(true);
    expect(classification.request().postDataJSON()).toEqual({
      projection_version: ledger.projection_version, category_id: clear ? null : category.id, projection_ids: targets,
    });
    const after = await (await refreshedLedger).json();
    expect(after.items.map((row: { category?: { name: string } }) => row.category?.name ?? null))
      .toEqual(clear ? [null, null] : ["吃饭", "吃饭"]);
    expect(after.projection_version).toBe(ledger.projection_version + 1);
    expect(fullDownloads).toEqual([]);
    await page.waitForTimeout(500);
    await page.screenshot({ path: info.outputPath(clear ? "cleared.png" : "classified.png") });
  }
  const ready = ledgerPage();
  await page.goto(`/w/${workspace}/`);
  const initial = await (await ready).json();
  const targets = initial.items.map((row: { projection_id: string }) => row.projection_id);
  expect(targets).toHaveLength(2);
  for (const id of targets) await click(page, `ledger.record-checkbox-${id}`);
  const preview = async () => {
    const response = page.waitForResponse(r => r.url().endsWith("/cash-projections/delete-impact"));
    await click(page, "ledger.batch-delete");
    expect(await (await response).json()).toEqual({ projection_count: 2, transaction_count: 2, relation_group_count: 0 });
    await expect(byId(page, "ledger.delete-projection.confirm")).toBeVisible();
  };
  await preview();
  await page.screenshot({ path: info.outputPath("delete-impact.png") });
  await click(page, "ledger.delete-projection.cancel");
  await expect(byId(page, "ledger.selected-count")).toBeVisible();
  await expect(byId(page, "ledger.batch-delete")).toBeVisible();
  await preview();
  const deleted = page.waitForResponse(r => r.url().endsWith("/cash-projections") && r.request().method() === "DELETE");
  await page.route("**/cash-ledger/page", route => route.abort("failed"));
  await click(page, "ledger.delete-projection.confirm");
  const response = await deleted;
  expect(response.ok(), await response.text()).toBe(true);
  const body = response.request().postDataJSON();
  expect(body.confirmed).toBe(true);
  expect(body.projection_version).toBe(initial.projection_version);
  expect(body.projection_ids.sort()).toEqual(targets.sort());
  await expect(byId(page, "ledger.retry")).toBeVisible();
  for (const id of targets) await expect(byId(page, `ledger.record-${id}`)).not.toBeVisible();
  await page.screenshot({ path: info.outputPath("deleted-offline.png") });
  await page.unroute("**/cash-ledger/page");
  const refreshed = ledgerPage();
  await click(page, "ledger.retry");
  expect((await (await refreshed).json()).total_count).toBe(0);
  await expect(byId(page, "ledger.empty")).toBeVisible();
  await expect(byId(page, "ledger.selected-count")).not.toBeVisible();
  expect(fullDownloads).toEqual([]);
  await page.waitForTimeout(500);
  await page.screenshot({ path: info.outputPath("deleted.png") });
});

test("关闭 Web 详情、导入和分类弹窗后主画布保持可交互", async ({ page }, info) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  const ledger = await openCashLedger(page, [{
    occurred_at: "2026-10-01T02:00:00Z", amount: "-28.50", currency: "CNY",
    counterparty: "咖啡店", note: "拿铁", record_type: "consumption",
  }]);
  const { items } = await ledger.json();
  expect(items).toHaveLength(1);
  const id = items[0].projection_id;
  await expect(byId(page, "ledger.screen")).toBeVisible();
  await click(page, `ledger.record-${id}`);
  await click(page, "ledger.record-panel.close");
  await expect(byId(page, "ledger.screen")).toBeVisible();

  await expect(byId(page, "ledger.import")).toBeVisible();
  await click(page, "ledger.import");
  const dialog = byId(page, "cash.import.dialog");
  await expect(dialog).toBeVisible();
  await expect.poll(() => dialog.boundingBox()).toEqual({ x: 0, y: 0, ...page.viewportSize() });
  await expect(byId(page, "navigation.rail.toggle")).toHaveCount(0);
  await click(page, "cash.import.close");
  await expect(byId(page, "navigation.rail.toggle")).toBeVisible();
  await expect(byId(page, "ledger.screen")).toBeVisible();

  await click(page, `ledger.record-checkbox-${id}`);
  await click(page, "ledger.batch-category");
  await expect(byId(page, "ledger.category-dialog")).toBeVisible();
  await click(page, "ledger.category.cancel");
  await expect(byId(page, "ledger.screen")).toBeVisible();

  await page.setViewportSize({ width: 390, height: 844 });
  await click(page, "ledger.more-filters");
  await click(page, "ledger.filter.apply");
  await expect(byId(page, "ledger.screen")).toBeVisible();
  await page.screenshot({ path: info.outputPath("web-modal-close-ledger.png") });
});

test("现金金额错误显示、聚焦并在修正后清除", async ({ page }, info) => {
  await installComposeApiFixtures(page, { cashAccounts: [cashAccount] });
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.goto("/w/workspace-1/");
  await expect(page.locator('[id="session.connection"]:visible')).toHaveCount(0);
  await expect(byId(page, "ledger.add")).toBeVisible();
  await click(page, "ledger.add");
  await typeIntoComposeInput(page, '[id="cash.create.amount"]', "abc");
  await page.evaluate(() => (document.activeElement as HTMLElement | null)?.blur());
  const save = byId(page, "cash.create.save");
  await expect(save).toBeEnabled();
  await clickStableComposeTarget(page, save);

  const summary = byId(page, "cash.create.amount");
  await expect(summary).toBeVisible();
  await expect(summary).toHaveAccessibleName(/金额格式无效/);
  await expect.poll(() => page.evaluate(() => {
    let active = document.activeElement;
    while (active?.shadowRoot?.activeElement) active = active.shadowRoot.activeElement;
    return active instanceof HTMLInputElement && active.classList.contains("compose-backing-field") ? active.value : null;
  })).toBe("abc");

  await typeIntoComposeInput(page, '[id="cash.create.note"]', "只改备注");
  await expect(summary).toHaveAccessibleName(/金额格式无效/);

  await clickStableComposeTarget(page, byId(page, "cash.create.amount"));
  await page.keyboard.press("ControlOrMeta+A");
  await page.keyboard.press("Backspace");
  await page.keyboard.insertText("12");
  await expect(byId(page, "cash.create.amount")).toHaveText("12");
  await expect(summary).not.toHaveAccessibleName(/金额格式无效/);
  await page.screenshot({ path: info.outputPath("cash-field-error-focus-clear.png") });
});

test("手机长按切换顶栏，取消后保留位置并可打开二级详情", async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 780 });
  const response = await openCashLedger(page, [{
    occurred_at: "2026-10-24T02:30:00Z", amount: "-28.50", currency: "CNY",
    counterparty: "咖啡店", note: "", record_type: "consumption",
  }]);
  const id = (await response.json()).items[0].projection_id;
  const row = byId(page, `ledger.record-${id}`);
  await expect(byId(page, "ledger.actions-fab")).toHaveCount(0);
  await expect(byId(page, `ledger.record-checkbox-${id}`)).toHaveCount(0);
  expect((await stableComposeBounds(page, byId(page, "ledger.add"))).y).toBeLessThan(64);
  await click(page, "ledger.more-actions");
  await click(page, "ledger.import");
  await expect(byId(page, "cash.import.close")).toBeVisible();
  await click(page, "cash.import.close");
  await click(page, "ledger.more-actions");
  const refresh = page.waitForResponse(r => r.url().endsWith("/cash-ledger/page"));
  await click(page, "ledger.refresh");
  await refresh;
  const before = await stableComposeBounds(page, row);
  await page.mouse.click(before.x + before.width / 2, before.y + before.height / 2, { delay: 700 });
  await expect(byId(page, "ledger.selected-count")).toContainText("1");
  await expect(byId(page, "ledger.add")).toHaveCount(0);
  for (const action of ["ledger.batch-category", "ledger.batch-delete", "ledger.cancel-selection"]) {
    expect((await stableComposeBounds(page, byId(page, action))).y).toBeLessThan(64);
  }
  await click(page, "ledger.cancel-selection");
  await expect(byId(page, "ledger.add")).toBeVisible();
  expect((await stableComposeBounds(page, row)).y).toBeCloseTo(before.y, 0);
  await clickStableComposeTarget(page, row);
  await expect(byId(page, "cash.current.detail")).toBeVisible();
  expect((await stableComposeBounds(page, byId(page, "ledger.record-panel"))).width).toBe(390);
  await click(page, "ledger.record-panel.close");
  await expect(byId(page, "ledger.add")).toBeVisible();
});

for (const width of [390, 1280]) {
  test(`筛选覆盖页面且关闭后能反复打开 ${width}`, async ({ page }) => {
    const height = 844;
    await page.setViewportSize({ width, height });
    await installComposeApiFixtures(page);
    await page.goto("/w/workspace-1/");
    const trigger = byId(page, "ledger.more-filters");
    const sheet = byId(page, "ledger.filter.details");
    const apply = byId(page, "ledger.filter.apply");
    await clickStableComposeTarget(page, trigger);
    await expect(apply).toBeVisible();
    const bounds = await stableComposeBounds(page, sheet);
    await expect(trigger).toHaveCount(0);
    if (width < 600) {
      expect(bounds.x).toBeCloseTo(0, 0);
      expect(bounds.width).toBeCloseTo(width, 0);
      expect(Math.abs(bounds.y + bounds.height - height)).toBeLessThanOrEqual(1);
    } else {
      expect(bounds.width).toBeLessThanOrEqual(560);
      expect(bounds.x + bounds.width / 2).toBeCloseTo(width / 2, 0);
    }
    if (width < 600) {
      const handleY = bounds.y - 24;
      await page.mouse.move(width / 2, handleY);
      await page.mouse.down();
      await page.mouse.move(width / 2, height - 28, { steps: 18 });
      await page.mouse.up();
      await expect(trigger).toBeVisible();
      await clickStableComposeTarget(page, trigger);
      await stableComposeBounds(page, sheet);
      await page.mouse.click(width / 2, handleY);
      await expect(trigger).toBeVisible();
      await clickStableComposeTarget(page, trigger);
      await stableComposeBounds(page, sheet);
    }
    await page.mouse.click(24, 28);
    await expect(sheet).toHaveCount(0);
    await expect(byId(page, "ledger.screen")).toBeVisible();
    await clickStableComposeTarget(page, trigger);
    await clickStableComposeTarget(page, apply);
    await expect(sheet).toHaveCount(0);
    await clickStableComposeTarget(page, trigger);
    await expect(apply).toBeVisible();
    await page.keyboard.press("Escape");
    await expect(sheet).toHaveCount(0);
    await expect(trigger).toBeVisible();
    await page.keyboard.press("Enter");
    await expect(apply).toBeInViewport();
    await clickStableComposeTarget(page, byId(page, "ledger.filter.currency"));
    const menu = byId(page, "choice-overlay-menu");
    await expect(menu).toBeVisible();
    await page.keyboard.press("Escape");
    await expect(menu).toHaveCount(0);
    await expect(apply).toBeVisible();
  });
}
