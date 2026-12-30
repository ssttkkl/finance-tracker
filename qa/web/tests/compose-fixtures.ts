import { expect, type Page, type Locator } from "@playwright/test";

export type ComposeSession = {
  system_admin?: boolean;
  user: { id: string; email: string };
  active_workspace_id: string | null;
  workspaces: Array<{ id: string; name: string; role: "admin" | "editor" | "viewer" }>;
};

type FixtureOptions = {
  seedToken?: boolean;
  cashAccounts?: (typeof cashAccount)[];
  initialSession?: ComposeSession | null;
  loginSession?: ComposeSession;
  loginError?: boolean;
  inaccessibleWorkspaceIds?: string[];
  workspaceSelectDelayMs?: number;
};

export type ComposeApiFixtures = {
  calls: Array<{ method: string; path: string; body: string | null }>;
  state: {
    session: ComposeSession | null;
    categoryItems: FixtureCategory[];
    workspaceName: string;
  };
};

export type BrowserDiagnostics = {
  consoleErrors: string[];
  diagnosticLogs: string[];
  failedRequests: string[];
  expectedBrowserMessages: string[];
  expectedApiErrors: string[];
  staticHttpErrors: string[];
  wasmContentTypes: string[];
  settle(): Promise<void>;
};

export function captureBrowserDiagnostics(page: Page, options: { expectedErrorStatuses?: number[] } = {}): BrowserDiagnostics {
  const consoleErrors: string[] = [];
  const diagnosticLogs: string[] = [];
  const failedRequests: string[] = [];
  const expectedBrowserMessages: string[] = [];
  const expectedApiErrors: string[] = [];
  const staticHttpErrors: string[] = [];
  const wasmContentTypes: string[] = [];
  const pendingChecks: Promise<void>[] = [];
  const expectedErrorStatuses = new Set([401, 503, ...(options.expectedErrorStatuses ?? [])]);
  const wasmMemoryDeprecation = "Accessing `memory` via `wasmExports` is deprecated. Use `kotlin.wasm.unsafe.wasmMemory` or update dependencies. Read more: https://kotl.in/vr3szr";
  const recordMessage = (message: string) => {
    if (message.startsWith("[Finance Tracker diagnostic] ")) {
      diagnosticLogs.push(message);
      return;
    }
    const failedResourceStatus = /Failed to load resource: the server responded with a status of (\d+) \(/.exec(message);
    if (/WebGL: INVALID_ENUM: getParameter: invalid parameter name, WEBGL_debug_renderer_info not enabled/.test(message)
      || message === wasmMemoryDeprecation) {
      expectedBrowserMessages.push(message);
    } else if (failedResourceStatus && expectedErrorStatuses.has(Number(failedResourceStatus[1]))) {
      expectedBrowserMessages.push(message);
    } else {
      consoleErrors.push(message);
    }
  };

  page.on("console", (message) => {
    if (message.type() === "error") recordMessage(message.text());
  });
  page.on("pageerror", (error) => recordMessage(error.message));
  page.on("requestfailed", (request) => {
    const error = request.failure()?.errorText ?? "unknown request failure";
    if (/aborted|cancelled|canceled/i.test(error)) return;
    const failure = `${request.url()}: ${error}`;
    failedRequests.push(failure);
  });
  page.on("response", (response) => {
    const pathname = new URL(response.url()).pathname;
    if (pathname.startsWith("/api/")) {
      if (response.status() >= 400) expectedApiErrors.push(`${response.status()} ${pathname}`);
      return;
    }
    if (pathname.endsWith(".wasm")) {
      pendingChecks.push(response.headerValue("content-type").then((value) => {
        wasmContentTypes.push(value ?? "missing");
      }));
    } else if (response.status() >= 400) {
      staticHttpErrors.push(`${response.status()} ${response.url()}`);
    }
  });

  return {
    consoleErrors,
    diagnosticLogs,
    failedRequests,
    expectedBrowserMessages,
    expectedApiErrors,
    staticHttpErrors,
    wasmContentTypes,
    settle: async () => { await Promise.all(pendingChecks); },
  };
}

export const activeSession: ComposeSession = {
  user: { id: "user-1", email: "owner@example.com" },
  active_workspace_id: "workspace-1",
  workspaces: [{ id: "workspace-1", name: "家庭账本", role: "admin" }],
};

export const noWorkspaceSession: ComposeSession = {
  user: { id: "user-1", email: "owner@example.com" },
  active_workspace_id: null,
  workspaces: [],
};

export const cashAccount = { id: 1, name: "日常账户", type: "cash", active: true, currencies: ["CNY"] };
export const investmentAccount = { id: 9, name: "证券账户", type: "investment", active: true, currencies: ["USD"] };

/** Wait until Web fonts have loaded and Compose has painted the resulting layout. */
export async function settleComposeLayout(page: Page): Promise<void> {
  await page.evaluate(async () => {
    await document.fonts.ready;
    await new Promise<void>(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve())));
  });
}

/** Read bounds only after fonts load and three consecutive samples agree. */
export async function stableComposeBounds(
  page: Page,
  target: Locator,
): Promise<{ x: number; y: number; width: number; height: number }> {
  await expect(target).toBeVisible();
  await settleComposeLayout(page);
  let bounds = await target.boundingBox();
  let stableSamples = 0;
  await expect.poll(async () => {
    const next = await target.boundingBox();
    const viewport = page.viewportSize();
    const inViewport = next && viewport && next.width > 0 && next.height > 0
      && next.x >= 0 && next.y >= 0 && next.x + next.width <= viewport.width + 1 && next.y + next.height <= viewport.height + 1;
    const unchanged = next && bounds && (["x", "y", "width", "height"] as const)
      .every(key => Math.abs(next[key] - bounds![key]) <= 1);
    stableSamples = inViewport && unchanged ? stableSamples + 1 : 0;
    bounds = next;
    return stableSamples >= 3;
  }, { intervals: [100], message: "Compose target did not settle inside the viewport" }).toBe(true);
  if (!bounds) throw new Error("Missing stable Compose target bounds");
  return bounds;
}

export async function clickStableComposeTarget(page: Page, target: Locator): Promise<void> {
  const bounds = await stableComposeBounds(page, target);
  await page.mouse.click(bounds.x + bounds.width / 2, bounds.y + bounds.height / 2);
}

/**
 * Read a Compose target's box without racing the canvas: the semantics DOM node can be
 * replaced between two Playwright calls, so wait until three consecutive samples agree.
 * Unlike [stableComposeBounds] this tolerates partially off-screen targets, matching what a
 * forced click used to allow.
 */
export async function composeTargetBounds(
  page: Page,
  target: Locator,
): Promise<{ x: number; y: number; width: number; height: number }> {
  await expect(target).toBeVisible();
  await settleComposeLayout(page);
  let bounds = await target.boundingBox();
  let stableSamples = 0;
  await expect.poll(async () => {
    const next = await target.boundingBox();
    const unchanged = next && bounds && (["x", "y", "width", "height"] as const)
      .every(key => Math.abs(next[key] - bounds![key]) <= 1);
    stableSamples = next && next.width > 0 && next.height > 0 && (bounds === null || unchanged)
      ? stableSamples + 1
      : 0;
    bounds = next;
    return stableSamples >= 3;
  }, { intervals: [100], message: "Compose target box did not settle" }).toBe(true);
  if (!bounds) throw new Error("Missing Compose target bounds");
  return bounds;
}

/** Click a Compose target through its settled bounds instead of a force click on the node. */
export async function clickComposeTarget(page: Page, target: Locator): Promise<void> {
  await target.scrollIntoViewIfNeeded().catch(() => {});
  const bounds = await composeTargetBounds(page, target);
  await page.mouse.click(bounds.x + bounds.width / 2, bounds.y + bounds.height / 2);
}

export async function typeIntoComposeInput(
  page: Page,
  selector: string,
  value: string,
  options: { replace?: boolean; masked?: boolean } = {},
): Promise<void> {
  const input = page.locator(`${selector}:visible`).last();
  await clickStableComposeTarget(page, input);
  await settleComposeLayout(page);
  const backing = () => page.evaluate(() => {
    let active = document.activeElement;
    while (active?.shadowRoot?.activeElement) active = active.shadowRoot.activeElement;
    if (!(active instanceof HTMLInputElement || active instanceof HTMLTextAreaElement)
      || !active.classList.contains("compose-backing-field")) return null;
    return { value: active.value, start: active.selectionStart, end: active.selectionEnd, masked: active.getAttribute("inputmode") === "password" };
  });
  await expect.poll(async () => (await backing()) !== null).toBe(true);
  const initial = await backing();
  if (!initial) throw new Error(`Compose input lost focus before typing: ${selector}`);
  const expectedValue = options.replace ? value : initial.value.slice(0, initial.start ?? initial.value.length)
    + value + initial.value.slice(initial.end ?? initial.value.length);
  if (options.replace && initial.value.length) {
    await page.keyboard.press("ControlOrMeta+A");
    await expect.poll(async () => {
      const current = await backing();
      return current && current.start === 0 && current.end === initial.value.length;
    }, { message: `等待全选输入内容 ${selector}` }).toBe(true);
    await page.keyboard.press("Backspace");
    await expect.poll(async () => (await backing())?.value.length).toBe(0);
  }
  if (value) await page.keyboard.insertText(value);
  // A keystroke can be dropped when Compose rebuilds the backing field mid-typing; verify the
  // value, and on mismatch refocus and write the whole expected value once before asserting.
  const matches = () => expect.poll(async () => (await backing())?.value ?? null, { intervals: [100], timeout: 3_000 })
    .toBe(expectedValue)
    .then(() => true, () => false);
  if (!(await matches())) {
    const retryBox = await composeTargetBounds(page, input);
    await page.mouse.click(retryBox.x + retryBox.width / 2, retryBox.y + retryBox.height / 2);
    await page.keyboard.press("ControlOrMeta+A");
    await page.keyboard.press("Backspace");
    if (expectedValue) await page.keyboard.insertText(expectedValue);
    await matches();
  }
  const nativeValue = await backing();
  if (!nativeValue) throw new Error(`Compose input lost focus while typing: ${selector}`);
  expect(nativeValue.value).toBe(expectedValue);
  const expected = options.masked || nativeValue.masked ? "•".repeat(expectedValue.length) : expectedValue;
  await expect.poll(() => input.textContent()).toBe(expected);
}

type FixtureCategory = {
  id: string;
  parent_id: string | null;
  name: string;
  description: string | null;
  sort_order: number;
  revision: number;
};

const categoryItems: FixtureCategory[] = [
  { id: "food", parent_id: null, name: "餐饮", description: null, sort_order: 0, revision: 1 },
  { id: "coffee", parent_id: "food", name: "咖啡", description: null, sort_order: 0, revision: 1 },
];

type CashEntry = {
  occurred_at: string;
  amount: string;
  currency: string;
  record_type: "income" | "consumption";
  counterparty: string;
  counterparty_account?: string;
  counterparty_account_attrs?: string[];
  note: string;
};

export async function openCashLedger(page: Page, entries: CashEntry[]) {
  const auth = await page.request.post("/api/v1/auth/register", {
    data: { email: `cash-${crypto.randomUUID()}@example.invalid`, password: "Synthetic ledger password" },
  });
  expect(auth.ok()).toBe(true);
  const { token } = await auth.json();
  const headers = { Authorization: `Bearer ${token}` };
  const created = await page.request.post("/api/v1/auth/workspaces", { headers, data: { name: "收支展示" } });
  expect(created.ok()).toBe(true);
  const { active_workspace_id: workspace } = await created.json();
  const scoped = { ...headers, "X-FT-Workspace-ID": workspace };
  const name = "日常账户";
  const account = await page.request.post("/api/v1/accounts", {
    headers: { ...scoped, "Idempotency-Key": crypto.randomUUID() },
    data: { name, type: "cash", currencies: [...new Set(entries.map(entry => entry.currency))] },
  });
  expect(account.ok()).toBe(true);
  const { account_id } = await account.json();
  for (const entry of entries) {
    const response = await page.request.post("/api/v1/cash-records/commands", {
      headers: { ...scoped, "Idempotency-Key": crypto.randomUUID(), "X-FT-Account-IDs": String(account_id) },
      data: { account_name: name, ...entry },
    });
    expect(response.ok(), await response.text()).toBe(true);
  }
  await page.addInitScript(value => localStorage.setItem("finance-tracker:session-token", value), token);
  const loaded = page.waitForResponse(r => r.url().endsWith("/cash-ledger/page") && r.request().method() === "POST");
  await page.goto(`/w/${workspace}/`);
  const response = await loaded;
  expect(response.ok()).toBe(true);
  return response;
}

const investmentEvent = {
  event_id: "fixture:order:01/02",
  source_type: "fixture",
  occurred_at: "2026-09-24T10:30:00+08:00",
  account: investmentAccount,
  record_type: "trade",
  record_subtype: "security",
  currency: "USD",
  note: "买入苹果",
  from_asset: { ticker: "USD", amount: "220" },
  to_asset: { ticker: "AAPL", amount: "2" },
  commission: { amount: "1", asset: "USD" },
  record_id: "order:01/02",
  relations: [],
};

const secondInvestmentEvent = {
  ...investmentEvent,
  event_id: "ledger:2",
  source_type: null,
  record_id: "",
  note: "第二条投资事件",
};

const portfolio = {
  accounts: [{
    name: investmentAccount.name,
    currency: "USD",
    positions: [{
      ticker: "AAPL",
      display_name: "Apple",
      shares: "2",
      total_cost: "200",
      cost_currency: "USD",
      current_price: "110",
      market_value: "220",
      profit: "20",
      quote_status: "complete",
      quote_currency: "USD",
      quote_observed_at: "2026-09-24T10:30:00+08:00",
      quote_session: "regular",
      usd_market_value: "220",
      period_profit: "8",
      period_profit_rate: "0.04",
    }],
  }],
  total_market_value: "220",
  total_profit: "20",
  total_profit_rate: "0.10",
  period_profit: "8",
  period_profit_rate: "0.04",
};

export async function installComposeApiFixtures(
  page: Page,
  options: FixtureOptions = {},
): Promise<ComposeApiFixtures> {
  const initialSession = options.initialSession === undefined ? activeSession : options.initialSession;
  const seedToken = options.seedToken ?? initialSession !== null;
  const calls: ComposeApiFixtures["calls"] = [];
  let categoryRevision = 2;
  const state = {
    session: initialSession,
    categoryItems: categoryItems.map((item) => ({ ...item })),
    workspaceName: initialSession?.workspaces.find((item) => item.id === initialSession.active_workspace_id)?.name ?? "家庭账本",
  };

  function catalogItem(item: FixtureCategory) {
    const ancestors: Array<{ id: string; name: string }> = [];
    let parent = item.parent_id;
    while (parent !== null) {
      const row = state.categoryItems.find(category => category.id === parent);
      if (!row || ancestors.length >= state.categoryItems.length) throw new Error("Invalid category hierarchy");
      ancestors.unshift({ id: row.id, name: row.name });
      parent = row.parent_id;
    }
    return { ...item, ancestors, depth: ancestors.length + 1, revision: categoryRevision };
  }

  function directoryItem(item: FixtureCategory) {
    const { ancestors, ...category } = catalogItem(item);
    return { ...category, path: [...ancestors.map(row => row.name), item.name] };
  }

  const pairing = new Map<string, { enabled: boolean; revision: number }>();
  let members = [
    { user_id: "owner-id", email: "owner@example.com", role: "admin", is_self: true, created_at: "2026-12-01T12:00:00" },
    { user_id: "member-id", email: "member@example.com", role: "editor", is_self: false, created_at: "2026-12-01T12:00:01" },
  ];
  const workspaceMembers = () => ({
    workspace: { id: "workspace-1", name: state.workspaceName }, members,
  });

  await page.addInitScript((hasToken) => {
    if (hasToken) window.localStorage.setItem("finance-tracker:session-token", "compose-e2e-token");
  }, seedToken);

  await page.route(/\/api\/v1\//, async (route) => {
    const request = route.request();
    const requestUrl = new URL(request.url());
    const { pathname, searchParams } = requestUrl;
    const method = request.method();
    const body = request.postData();
    calls.push({ method, path: `${pathname}${requestUrl.search}`, body });
    const json = (value: unknown, status = 200) => route.fulfill({ status, contentType: "application/json", body: JSON.stringify(value) });

    if (pathname === "/api/v1/ledger/version" && method === "GET") {
      return json({ ledger_seq: "0" });
    }
    if (pathname === "/api/v1/auth/session" && method === "GET") {
      return state.session ? json(state.session) : json({ error: { code: "authentication_required" } }, 401);
    }
    if (pathname === "/api/v1/auth/logout" && method === "POST") {
      state.session = null;
      return json({ ok: true });
    }
    if (["/api/v1/auth/login", "/api/v1/auth/register"].includes(pathname) && method === "POST") {
      if (options.loginError) return json({ error: { code: "invalid_credentials" } }, 401);
      const session = options.loginSession ?? activeSession;
      state.session = session;
      return json({ token: "compose-e2e-token", ...session });
    }
    if (pathname === "/api/v1/auth/workspaces" && method === "POST") {
      const workspaceName = String(JSON.parse(body ?? "{}").name ?? "新工作区");
      state.workspaceName = workspaceName;
      state.session = {
        user: { id: "user-1", email: "owner@example.com" },
        active_workspace_id: "workspace-created",
        workspaces: [{ id: "workspace-created", name: workspaceName, role: "admin" }],
      };
      return json({ ...state.session, ...state.session.workspaces[0] });
    }
    if (state.session?.active_workspace_id &&
        request.headers()["x-ft-workspace-id"] === state.session.active_workspace_id) {
      if (pathname === "/api/v1/cash-ledger/catalog" && method === "GET") {
        return json({ accounts: options.cashAccounts ?? [], categories: { revision: categoryRevision, items: state.categoryItems.map(catalogItem) }, options: { record_types: [], relation_types: [] } });
      }
      if (pathname === "/api/v1/cash-ledger/page" && method === "POST") {
        const { limit, start_index } = JSON.parse(body ?? "{}");
        return json({
          projection_version: 0, items: [], next_cursor: null, page_size: limit, filters: {},
          filter_options: { categories: [], currencies: [], economic_types: [] },
          monthly_summaries: [], pending_item_count: 0, month_positions: [],
          start_index: start_index ?? null, total_count: 0, items_before: 0, items_after: 0, snapshot: "empty-workspace",
        });
      }
    }
    if (pathname.endsWith("/select") && method === "POST") {
      const workspaceId = pathname.split("/").at(-2) ?? "workspace-1";
      if (options.workspaceSelectDelayMs) {
        await new Promise((resolve) => setTimeout(resolve, options.workspaceSelectDelayMs));
      }
      if (options.inaccessibleWorkspaceIds?.includes(workspaceId)) {
        return json({ error: { code: "workspace_access_denied" } }, 403);
      }
      const currentSession = state.session ?? activeSession;
      const selectedWorkspace = currentSession.workspaces.some((workspace) => workspace.id === workspaceId);
      state.session = {
        ...currentSession,
        active_workspace_id: workspaceId,
        workspaces: selectedWorkspace
          ? currentSession.workspaces
          : [...currentSession.workspaces, {
            id: workspaceId,
            name: state.workspaceName,
            role: currentSession.user.email.startsWith("viewer") ? "viewer" : "admin",
          }],
      };
      return json(state.session);
    }
    if (pathname === "/api/v1/auth/import-pairing") {
      const workspace = searchParams.get("workspace_id");
      if (!workspace || workspace !== state.session?.active_workspace_id) return json({ error: { code: "workspace_access_denied" } }, 403);
      const current = pairing.get(workspace) ?? { enabled: true, revision: 1 };
      if (method === "PUT") {
        const input = JSON.parse(body ?? "{}");
        if (input.revision !== current.revision) return json({ error: { code: "workspace_conflict" } }, 409);
        if (input.enabled !== current.enabled) pairing.set(workspace, { enabled: input.enabled, revision: current.revision + 1 });
      }
      return json(pairing.get(workspace) ?? current);
    }
    if (pathname === "/api/v1/auth/members" && method === "GET") return json(workspaceMembers());
    if (pathname === "/api/v1/auth/workspace" && method === "PUT") {
      state.workspaceName = String(JSON.parse(body ?? "{}").name ?? state.workspaceName);
      const session = state.session ?? activeSession;
      state.session = { ...session, workspaces: session.workspaces.map((item) =>
        item.id === session.active_workspace_id ? { ...item, name: state.workspaceName } : item) };
      return json({ ...state.session, id: session.active_workspace_id, name: state.workspaceName });
    }
    if (pathname === "/api/v1/auth/workspace" && method === "DELETE") {
      const deleted = state.session?.active_workspace_id;
      state.session = noWorkspaceSession;
      return json({ ...noWorkspaceSession, deleted });
    }
    if (pathname === "/api/v1/auth/invitations" && method === "POST") return json({ id: "i", expires_at: "2027-01-01T00:00:00Z", token: "invite-e2e-token", role: JSON.parse(body ?? "{}").role, expires_in_days: 7 });
    if (/^\/api\/v1\/auth\/invitations\/[^/]+$/.test(pathname) && method === "GET") {
      return json({ workspace: { name: "共享账本" }, role: "editor", valid: true });
    }
    if (/^\/api\/v1\/auth\/invitations\/[^/]+\/accept$/.test(pathname) && method === "POST") {
      state.session = activeSession;
      return json(activeSession);
    }
    if (/^\/api\/v1\/auth\/members\/[^/]+$/.test(pathname)) {
      const userId = decodeURIComponent(pathname.split("/").pop()!);
      if (method === "PUT") {
        const role = JSON.parse(body ?? "{}").role;
        members = members.map(member => member.user_id === userId ? { ...member, role } : member);
        return json({ ...workspaceMembers(), user_id: userId, role });
      }
      if (method === "DELETE") {
        members = members.filter(member => member.user_id !== userId);
        return json({ ok: true, removed: userId });
      }
    }

    if (pathname === "/api/v1/accounts" && method === "GET") {
      return json({ items: searchParams.get("view") === "investment" ? [investmentAccount] : [cashAccount] });
    }
    if (pathname === "/api/v1/cash-categories" && method === "GET") return json({ revision: categoryRevision, items: state.categoryItems.map(directoryItem) });
    if (pathname === "/api/v1/cash-categories" && method === "POST") {
      const values = JSON.parse(body ?? "{}");
      const item = {
        id: "category-created",
        parent_id: values.parent_id ?? null,
        name: values.name,
        description: values.description ?? null,
        sort_order: 2,
        revision: 1,
      };
      categoryRevision++;
      state.categoryItems = [...state.categoryItems, item];
      return json(directoryItem(item));
    }
    if (/^\/api\/v1\/cash-categories\/[^/]+\/deletion-impact$/.test(pathname) && method === "GET") {
      const id = pathname.split("/").at(-2);
      const item = state.categoryItems.find(category => category.id === id);
      if (!item) return json({ error: { code: "not_found" } }, 404);
      return json({
        category_id: id, revision: categoryRevision, category_revision: item.revision,
        child_count: state.categoryItems.filter(category => category.parent_id === id).length, direct_usage_count: 0,
      });
    }
    if (/^\/api\/v1\/cash-categories\/[^/]+$/.test(pathname) && method === "PATCH") {
      const values = JSON.parse(body ?? "{}");
      const id = pathname.split("/").at(-1);
      const previous = state.categoryItems.find((item) => item.id === id);
      if (!previous) return json({ error: { code: "not_found" } }, 404);
      categoryRevision++;
      const item = { ...previous, ...values, id, revision: previous.revision + 1 };
      state.categoryItems = state.categoryItems.map((category) => category.id === id ? item : category);
      return json(directoryItem(item));
    }
    if (pathname === "/api/v1/investment-portfolio" && method === "GET") return json(portfolio);
    if (pathname === "/api/v1/investment-portfolio/stream" && method === "GET") return route.fulfill({ status: 204 });
    if (pathname === "/api/v1/investment-portfolio/refresh" && method === "POST") return json({ ok: true });
    if (pathname === "/api/v1/investment-events" && method === "GET") {
      const isSecondPage = searchParams.get("cursor") === "event-page-2";
      const event = isSecondPage ? secondInvestmentEvent : investmentEvent;
      return json({ data_version: 1, items: [event], next_cursor: isSecondPage ? null : "event-page-2", page_size: 1, filters: {} });
    }
    if (/^\/api\/v1\/evidence\/investment-events\/[^/]+$/.test(pathname) && method === "GET") {
      const id = decodeURIComponent(pathname.slice(pathname.lastIndexOf("/") + 1));
      const event = [investmentEvent, secondInvestmentEvent].find(row => row.event_id === id);
      if (!event) return json({ error: { code: "not_found" } }, 404);
      return json({ data_version: 1, event, source_snapshot: {}, relations: [] });
    }

    return json({ error: { code: "not_found" } }, 404);
  });

  return { calls, state };
}
