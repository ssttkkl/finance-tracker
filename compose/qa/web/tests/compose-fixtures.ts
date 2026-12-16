import { expect, type Page, type Locator } from "@playwright/test";

export type ComposeSession = {
  user: { email: string };
  active_workspace_id: string | null;
  workspaces: Array<{ id: string; name: string; role: "admin" | "editor" | "viewer" }>;
};

type FixtureOptions = {
  seedToken?: boolean;
  initialSession?: ComposeSession | null;
  loginSession?: ComposeSession;
  loginError?: boolean;
  inaccessibleWorkspaceIds?: string[];
  workspaceSelectDelayMs?: number;
  cashPageFailures?: number;
  cashPageEmpty?: boolean;
  cashPaginatedPageCount?: number;
  cashPageDelayMs?: number;
  cashCrossMonthBoundary?: boolean;
  cashAppendFailures?: number;
  cashBusinessLabels?: string[];
  cashEconomicTypes?: string[];
  cashProjectionOverrides?: Record<string, unknown>;
  cashSummaryCurrencies?: Array<{ currency: string; income: string; expense: string }>;
  snapshot?: ReturnType<typeof buildLedgerSnapshot>;
};

export type ComposeApiFixtures = {
  calls: Array<{ method: string; path: string; body: string | null }>;
  state: {
    session: ComposeSession | null;
    categoryItems: Array<Record<string, unknown>>;
    workspaceName: string;
    cashProjectionPageIds: string[][];
    recordWrites: Array<Record<string, unknown>>;
    classificationWrites: Array<Record<string, unknown>>;
    projectionDeletes: Array<Record<string, unknown>>;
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
  user: { email: "owner@example.com" },
  active_workspace_id: "workspace-1",
  workspaces: [{ id: "workspace-1", name: "家庭账本", role: "admin" }],
};

export const noWorkspaceSession: ComposeSession = {
  user: { email: "owner@example.com" },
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
  await expect(input).toBeVisible();
  await settleComposeLayout(page);
  let box = await input.boundingBox();
  let stable = 0;
  await expect.poll(async () => {
    const next = await input.boundingBox();
    const viewport = page.viewportSize();
    const visible = next && viewport && next.width > 0 && next.height > 0
      && next.x >= 0 && next.y >= 0 && next.x + next.width <= viewport.width + 1 && next.y + next.height <= viewport.height + 1;
    const unchanged = next && box && (["x", "y", "width", "height"] as const).every(key => Math.abs(next[key] - box![key]) <= 1);
    stable = visible && unchanged ? stable + 1 : 0;
    box = next;
    return stable >= 3;
  }, { intervals: [100] }).toBe(true);
  if (!box) throw new Error(`Missing Compose input bounds: ${selector}`);
  await page.mouse.click(box.x + box.width / 2, box.y + box.height / 2);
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
  if (options.replace) {
    await page.keyboard.press("ControlOrMeta+A");
    await page.keyboard.press("Backspace");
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

const categoryItems: Array<Record<string, unknown>> = [
  { id: "food", parent_id: null, name: "餐饮", description: null, path: ["餐饮"], depth: 1, sort_order: 0, revision: 1 },
  {
    id: "coffee",
    parent_id: "food",
    name: "咖啡",
    description: null,
    path: ["餐饮", "咖啡"],
    depth: 2,
    sort_order: 0,
    revision: 1,
  },
];
const projectionCategory = {
  id: "coffee",
  parent_id: "food",
  name: "咖啡",
  description: null,
  path: [{ id: "food", name: "餐饮" }],
  depth: 2,
  sort_order: 0,
  revision: 1,
};

type SnapshotEntry = {
  transactionId: string;
  entryId: string;
  occurredAt: string | null;
  amount: string | null;
  currency: string | null;
  accountId?: string;
  counterparty: string;
  counterpartyAccount?: string;
  counterpartyAccountAttrs?: string[];
  note: string;
  categoryId?: string | null;
  state?: string;
  recordType?: string;
  recordSubtype?: string;
  issues?: Array<Record<string, unknown>>;
  members?: Array<{ transactionId: string; amount?: string | null; currency?: string | null; accountId?: string; categoryId?: string | null; note?: string; counterparty?: string }>;
};

export function buildLedgerSnapshot(workspaceId: string, entries: SnapshotEntry[]) {
  const now = "2026-09-24T02:30:00Z";
  const accountIds = new Set(entries.flatMap((entry) => [entry.accountId ?? "1", ...(entry.members ?? []).map((member) => member.accountId ?? entry.accountId ?? "1")]));
  const currenciesByAccount = new Map<string, Set<string>>();
  for (const entry of entries) for (const member of (entry.members?.length ? entry.members : [{ transactionId: entry.transactionId }])) {
    const accountId = member.accountId ?? entry.accountId ?? "1";
    const currency = member.currency ?? entry.currency;
    if (currency) { const set = currenciesByAccount.get(accountId) ?? new Set<string>(); set.add(currency); currenciesByAccount.set(accountId, set); }
  }
  const categoryIds = new Set(entries.flatMap((entry) => [entry.categoryId, ...(entry.members ?? []).map((member) => member.categoryId)]).filter((id): id is string => Boolean(id)));
  return {
    workspace_id: workspaceId,
    ledger_seq: "1",
    rules_version: "1",
    facts: {
      accounts: Array.from(accountIds).map((id) => ({ id, name: id === "1" ? "日常账户" : "账户" + id, type: "cash", active: true, currencies: Array.from(currenciesByAccount.get(id) ?? ["CNY"]), revision: "1" })),
      account_aliases: [],
      statement_account_mappings: [],
      cash_categories: [
        ...(categoryIds.has("coffee") ? [
          { id: "food", parent_id: null, parent_scope_key: "__root__", name: "餐饮", normalized_name: "餐饮", description: null, category_path: "/餐饮/", depth: 1, sort_order: "0", revision: "1", created_at: now, updated_at: now },
          { id: "coffee", parent_id: "food", parent_scope_key: "food", name: "咖啡", normalized_name: "咖啡", description: null, category_path: "/餐饮/咖啡/", depth: 2, sort_order: "0", revision: "1", created_at: now, updated_at: now },
        ] : []),
      ],
      cash_transactions: entries.flatMap((entry) => {
        const members = entry.members?.length ? entry.members : [{ transactionId: entry.transactionId }];
        return members.map((member, index) => ({
          id: member.transactionId, account_id: member.accountId ?? entry.accountId ?? "1", state: entry.state ?? "posted",
          record_origin: "legacy", manual_transfer_id: null, row_revision: "1", cash_granularity: (entry.members?.length ?? 0) > 1 ? "split" : "atomic",
          source_type: null, record_id: member.transactionId, source_payload: null, relation_metadata: null, source_fingerprint: null,
          manual_overrides: [], occurred_at: entry.occurredAt, amount: member.amount ?? entry.amount, currency: member.currency ?? entry.currency,
          counterparty: member.counterparty ?? entry.counterparty, counterparty_account: entry.counterpartyAccount ?? "",
          counterparty_account_attrs: entry.counterpartyAccountAttrs ?? [],
          note: member.note ?? entry.note, category_id: member.categoryId ?? entry.categoryId ?? null,
          record_type: entry.recordType ?? "consumption", record_subtype: entry.recordSubtype ?? "not_applicable",
          created_at: now, deleted_at: null, deleted_by: "", delete_reason: "",
        }));
      }),
      cash_transaction_components: entries.flatMap((entry) => {
        const members = entry.members?.length ? entry.members : [{ transactionId: entry.transactionId }];
        return members.map((member, index) => ({
          id: "component-" + (index + 1) + "-" + member.transactionId, cash_transaction_id: member.transactionId,
          account_id: member.accountId ?? entry.accountId ?? "1", amount: member.amount ?? entry.amount, currency: member.currency ?? entry.currency,
          ordinal: "1", label: "", source_key: "", metadata_json: {}, created_at: now,
        }));
      }),
      cash_source_bindings: [],
      cash_source_empty_pages: [],
      transaction_relations: [],
      cash_relation_candidates: [],
      cash_transaction_issues: entries.flatMap((entry) => (entry.issues ?? []).map((issue, index) => ({
        id: "issue-" + (index + 1) + "-" + entry.transactionId, transaction_id: entry.transactionId,
        issue_key: "issue-" + (index + 1), code: String(issue.code ?? "amount_unreadable"), field_path: issue.field_path ?? null,
        pending_source_payload: {}, pending_fields: {}, origin: {}, revision: "1", created_at: now, updated_at: now,
      }))),
      cash_issue_candidates: [],
      cash_entries: entries.map((entry) => ({
        id: entry.entryId, root_transaction_id: entry.transactionId, identity_transaction_id: entry.transactionId,
        revision: "1", category_id: entry.categoryId ?? null, note: entry.note, counterparty: entry.counterparty,
        counterparty_account: entry.counterpartyAccount ?? "", counterparty_account_attrs: entry.counterpartyAccountAttrs ?? [],
        manual_fields: [], split_inherit: null,
      })),
      cash_entry_members: entries.flatMap((entry) => {
        const members = entry.members?.length ? entry.members : [{ transactionId: entry.transactionId }];
        return members.map((member) => ({
          transaction_id: member.transactionId, entry_id: entry.entryId,
          standalone_values: {}, standalone_manual_fields: [],
        }));
      }),
      cash_investment_funding_relations: [],
      category_directory_revision: "1",
    },
  };
}

const defaultSnapshot = buildLedgerSnapshot("workspace-1", [{
  transactionId: "1001", entryId: "2001", occurredAt: "2026-09-24T02:30:00Z", amount: "-28.50", currency: "CNY",
  accountId: "1", counterparty: "咖啡店", note: "拿铁", categoryId: "coffee",
}]);

const cashProjection = {
  projection_id: "projection-1",
  occurred_at: "2026-09-24T10:30:00+08:00",
  account: cashAccount,
  counterparty: "咖啡店",
  category: projectionCategory,
  note: "拿铁",
  amount: "-28.50",
  currency: "CNY",
  economic_type: "expense",
  member_count: 1,
  accepted_relation_summary: [],
  source_types: [],
  record_id: "record-1",
  transaction_id: "record-1",
  visible: true,
};

const cashRecord = {
  id: "record-1",
  occurred_at: "2026-09-24T10:30:00+08:00",
  amount: "28.50",
  currency: "CNY",
  counterparty: "咖啡店",
  counterparty_account: "",
  note: "拿铁",
  category: projectionCategory,
  category_id: "coffee",
  record_type: "consumption",
  record_subtype: "not_applicable",
  account_name: "日常账户",
  account_id: 1,
  account_type: "cash",
};

const investmentEvent = {
  event_id: "event-1",
  occurred_at: "2026-09-24T10:30:00+08:00",
  account: investmentAccount,
  record_type: "trade",
  record_subtype: "buy",
  currency: "USD",
  note: "买入苹果",
  from_asset: { ticker: "USD", amount: "220" },
  to_asset: { ticker: "AAPL", amount: "2" },
  commission: { amount: "1", asset: "USD" },
  record_id: "investment-record-1",
  relations: [],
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

const workspaceMembers = (name: string) => ({
  workspace: { id: "workspace-1", name },
  members: [
    { user_id: "owner-id", email: "owner@example.com", role: "admin", is_self: true },
    { user_id: "member-id", email: "member@example.com", role: "editor", is_self: false },
  ],
});

export async function installComposeApiFixtures(
  page: Page,
  options: FixtureOptions = {},
): Promise<ComposeApiFixtures> {
  const initialSession = options.initialSession === undefined ? activeSession : options.initialSession;
  const seedToken = options.seedToken ?? initialSession !== null;
  const calls: ComposeApiFixtures["calls"] = [];
  const writes: Array<Record<string, unknown>> = [];
  const classificationWrites: Array<Record<string, unknown>> = [];
  const projectionDeletes: Array<Record<string, unknown>> = [];
  let cashPageRequests = 0;
  let cashAppendFailuresRemaining = 0;
  let categoryRevision = 2;
  const cashProjectionPageIds: string[][] = [];
  const state = {
    session: initialSession,
    categoryItems: categoryItems.map((item) => ({ ...item })),
    workspaceName: initialSession?.workspaces.find((item) => item.id === initialSession.active_workspace_id)?.name ?? "家庭账本",
    cashProjectionPageIds,
    recordWrites: writes,
    classificationWrites,
    projectionDeletes,
  };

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
    if (pathname === "/api/v1/ledger/snapshot" && method === "GET") {
      const workspaceId = searchParams.get("workspace_id") ?? state.session?.active_workspace_id ?? "workspace-1";
      return json({ ...(options.snapshot ?? defaultSnapshot), workspace_id: workspaceId });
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
      return json({ access_token: "compose-e2e-token", ...session });
    }
    if (pathname === "/api/v1/auth/workspaces" && method === "POST") {
      const workspaceName = String(JSON.parse(body ?? "{}").name ?? "新工作区");
      state.workspaceName = workspaceName;
      state.session = {
        user: { email: "owner@example.com" },
        active_workspace_id: "workspace-created",
        workspaces: [{ id: "workspace-created", name: workspaceName, role: "admin" }],
      };
      return json(state.session);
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
    if ((pathname === "/api/v1/auth/workspace" || pathname === "/api/v1/auth/members") && method === "GET") return json(workspaceMembers(state.workspaceName));
    if (pathname === "/api/v1/auth/workspace" && method === "PUT") {
      state.workspaceName = String(JSON.parse(body ?? "{}").name ?? state.workspaceName);
      if (state.session) state.session = { ...state.session, workspaces: state.session.workspaces.map((item) => ({ ...item, name: state.workspaceName })) };
      return json(state.session ?? activeSession);
    }
    if (pathname === "/api/v1/auth/workspace" && method === "DELETE") {
      state.session = noWorkspaceSession;
      return json(noWorkspaceSession);
    }
    if (pathname === "/api/v1/auth/invitations" && method === "POST") return json({ token: "invite-e2e-token", role: JSON.parse(body ?? "{}").role, expires_in_days: 7 });
    if (/^\/api\/v1\/auth\/invitations\/[^/]+$/.test(pathname) && method === "GET") {
      return json({ workspace: { name: "共享账本" }, role: "editor", valid: true });
    }
    if (/^\/api\/v1\/auth\/invitations\/[^/]+\/accept$/.test(pathname) && method === "POST") {
      state.session = activeSession;
      return json(activeSession);
    }
    if (/^\/api\/v1\/auth\/members\/[^/]+$/.test(pathname) && method === "PUT") return json(workspaceMembers(state.workspaceName));
    if (/^\/api\/v1\/auth\/members\/[^/]+$/.test(pathname) && method === "DELETE") return json({ ok: true });

    if (pathname === "/api/v1/accounts" && method === "GET") {
      return json({ items: searchParams.get("view") === "investment" ? [investmentAccount] : [cashAccount] });
    }
    if (pathname === "/api/v1/cash-ledger/options" && method === "GET") {
      return json({
        record_types: [
          { value: "consumption", label: "支出", subtypes: [{ value: "not_applicable", label: "普通支出" }] },
          { value: "income", label: "收入", subtypes: [] },
        ],
        relation_types: [
          { value: "payment_mirror", label: "同笔支付" },
          { value: "refund_offset", label: "退款冲销" },
        ],
      });
    }
    if (pathname === "/api/v1/cash-categories" && method === "GET") return json({ revision: categoryRevision, items: state.categoryItems });
    if (pathname === "/api/v1/cash-categories" && method === "POST") {
      const values = JSON.parse(body ?? "{}");
      const parent = state.categoryItems.find((item) => item.id === values.parent_id);
      const item = {
        id: "category-created",
        parent_id: values.parent_id ?? null,
        name: values.name,
        description: values.description,
        path: parent ? [...((parent.path as string[]) ?? []), String(values.name)] : [String(values.name)],
        depth: parent ? Number(parent.depth) + 1 : 1,
        sort_order: 2,
        revision: ++categoryRevision,
      };
      state.categoryItems = [...state.categoryItems, item];
      return json(item);
    }
    if (/^\/api\/v1\/cash-categories\/[^/]+\/deletion-impact$/.test(pathname) && method === "GET") {
      return json({ category_id: pathname.split("/").at(-2), revision: 3, category_revision: 2, child_count: 0, direct_usage_count: 0 });
    }
    if (/^\/api\/v1\/cash-categories\/[^/]+$/.test(pathname) && method === "PATCH") {
      const values = JSON.parse(body ?? "{}");
      const id = pathname.split("/").at(-1);
      const previous = state.categoryItems.find((item) => item.id === id);
      const item = { ...previous, ...values, id, revision: ++categoryRevision };
      state.categoryItems = state.categoryItems.map((category) => category.id === id ? item : category);
      const pathFor = (category: Record<string, unknown>): string[] => {
        const parent = state.categoryItems.find((candidate) => candidate.id === category.parent_id);
        return [...(parent ? pathFor(parent) : []), String(category.name)];
      };
      state.categoryItems = state.categoryItems.map((category) => {
        const path = pathFor(category);
        return { ...category, path, depth: path.length };
      });
      return json(state.categoryItems.find((category) => category.id === id));
    }
    if (/^\/api\/v1\/cash-categories\/[^/]+\/reorder$/.test(pathname) && method === "POST") return json({});
    if (/^\/api\/v1\/cash-categories\/[^/]+$/.test(pathname) && method === "DELETE") {
      return json({ category_id: pathname.split("/").at(-1), cleared_transaction_count: 0, revision: 4 });
    }

    if (pathname === "/api/v1/cash-projections" && method === "GET") {
      cashPageRequests++;
      if (cashPageRequests <= (options.cashPageFailures ?? 0)) {
        return json({ error: { code: "temporarily_unavailable" } }, 503);
      }
      const startIndex = Math.max(0, Number(searchParams.get("start_index") ?? "0"));
      const pageSize = Math.max(1, Number(searchParams.get("limit") ?? "20"));
      const versionedPage = searchParams.has("projection_version");
      if (options.cashPaginatedPageCount) {
        if (startIndex === 0) cashAppendFailuresRemaining = options.cashAppendFailures ?? 0;
        if (startIndex > 0 && cashAppendFailuresRemaining > 0) {
          cashAppendFailuresRemaining--;
          return json({ error: { code: "temporarily_unavailable" } }, 503);
        }
        const economicType = searchParams.get("economic_type") === "income" ? "income" : "expense";
        const totalCount = options.cashPageEmpty ? 0 : options.cashPaginatedPageCount * 24;
        const items = Array.from({ length: Math.min(pageSize, Math.max(0, totalCount - startIndex)) }, (_, offset) => {
          const absoluteIndex = startIndex + offset;
          const pageNumber = Math.floor(absoluteIndex / 24) + 1;
          const index = absoluteIndex % 24;
          return {
          ...cashProjection,
          projection_id: `cash-scroll-${pageNumber}-${index + 1}`,
          occurred_at: options.cashCrossMonthBoundary && pageNumber === 1
            ? index === 0
              ? "2026-10-24T10:30:00+08:00"
              : `2026-09-${String(24 - index).padStart(2, "0")}T10:30:00+08:00`
            : options.cashCrossMonthBoundary && pageNumber > 1
              ? `2026-09-${String(24 - index).padStart(2, "0")}T10:30:00+08:00`
              : `2026-09-${String(24 - index).padStart(2, "0")}T10:30:00+08:00`,
          counterparty: `第${pageNumber}页流水${String(index + 1).padStart(2, "0")}`,
          amount: economicType === "income" ? "28.50" : "-28.50",
          economic_type: economicType,
          };
        });
        cashProjectionPageIds.push(items.map((item) => item.projection_id));
        if (startIndex > 0 && options.cashPageDelayMs) {
          await new Promise((resolve) => setTimeout(resolve, options.cashPageDelayMs));
        }
        const monthPositions = options.cashPageEmpty || versionedPage
          ? []
          : options.cashCrossMonthBoundary
            ? [{ month: "2026-10", start_index: 0, end_index: 1 }, { month: "2026-09", start_index: 1, end_index: totalCount }]
            : [{ month: "2026-09", start_index: 0, end_index: totalCount }];
        return json({
          projection_version: 1,
          items: options.cashPageEmpty ? [] : items,
          next_cursor: null,
          page_size: pageSize,
          start_index: startIndex,
          total_count: totalCount,
          items_before: startIndex,
          items_after: Math.max(0, totalCount - startIndex - items.length),
          month_positions: monthPositions,
          filter_options: {
            categories: [projectionCategory],
            currencies: ["CNY"],
            economic_types: [
              { economic_type: "expense", business_labels: [] },
              { economic_type: "income", business_labels: [] },
              { economic_type: "internal_transfer", business_labels: options.cashBusinessLabels ?? [] },
            ],
          },
          monthly_summaries: options.cashPageEmpty
            ? []
            : options.cashCrossMonthBoundary
              ? ["2026-10", "2026-09"].map((month) => ({
                month,
                currencies: [{ currency: "CNY", income: economicType === "income" ? "28.50" : "0", expense: economicType === "expense" ? "28.50" : "0" }],
              }))
              : [{
                month: "2026-09",
                currencies: [{ currency: "CNY", income: economicType === "income" ? "28.50" : "0", expense: economicType === "expense" ? "28.50" : "0" }],
              }],
        });
      }
      const totalItems = options.cashPageEmpty ? [] : [{ ...cashProjection, ...options.cashProjectionOverrides }];
      const items = totalItems.slice(startIndex, startIndex + pageSize);
      return json({
        projection_version: 1,
        items,
        next_cursor: null,
        page_size: pageSize,
        start_index: startIndex,
        total_count: totalItems.length,
        items_before: startIndex,
        items_after: Math.max(0, totalItems.length - startIndex - items.length),
        month_positions: versionedPage || totalItems.length === 0
          ? []
          : [{ month: "2026-09", start_index: 0, end_index: totalItems.length }],
        filter_options: {
          categories: [projectionCategory],
          currencies: ["CNY"],
          economic_types: (options.cashEconomicTypes ?? ["expense", "internal_transfer"]).map((economic_type) => ({
            economic_type,
            business_labels: economic_type === "internal_transfer" ? options.cashBusinessLabels ?? [] : [],
          })),
        },
        monthly_summaries: options.cashPageEmpty ? [] : [{ month: "2026-09", currencies: options.cashSummaryCurrencies ?? [{ currency: "CNY", income: "0", expense: "28.50" }] }],
      });
    }
    if (pathname === "/api/v1/cash-projections/categories" && method === "PUT") {
      const values = JSON.parse(body ?? "{}") as Record<string, unknown>;
      classificationWrites.push(values);
      return json({
        projection_version: 1,
        projection_count: Array.isArray(values.projection_ids) ? values.projection_ids.length : 0,
        updated_transaction_count: Array.isArray(values.projection_ids) ? values.projection_ids.length : 0,
        category_id: values.category_id ?? null,
      });
    }
    if (pathname === "/api/v1/cash-projections/delete-impact" && method === "POST") {
      return json({ projection_count: 1, transaction_count: 1, relation_group_count: 0 });
    }
    if (pathname === "/api/v1/cash-projections" && method === "DELETE") {
      const values = JSON.parse(body ?? "{}") as Record<string, unknown>;
      projectionDeletes.push(values);
      return json({ projection_count: 1, transaction_count: 1, relation_group_count: 0, deleted: true, projection_version: 2 });
    }
    if (pathname === "/api/v1/cash-records" && method === "POST") {
      const values = JSON.parse(body ?? "{}");
      writes.push(values);
      return json({ record: { ...cashRecord, ...values, id: "record-created" } });
    }
    if (["/api/v1/cash-records/commands", "/api/v1/cashflow/transfer/commands"].includes(pathname) && method === "POST") {
      writes.push(JSON.parse(body ?? "{}"));
      return json({
        receipt_id: "00000000-0000-4000-8000-000000000001", committed: true,
        operation_kind: pathname.includes("transfer") ? "cash_create_transfer" : "cash_create_manual",
        ledger_seq: "0", created_at: "2026-11-19T00:00:00Z",
      }, 201);
    }
    if (pathname === "/api/v1/cash-records/record-1" && method === "GET") {
      return json({ transaction_id: "record-1", state: "posted", row_revision: 1, record_origin: "import",
        confirmation_status: "confirmed", fields: cashRecord, editable_fields: [], issues: [], relations: [],
        entry: { entry_id: "entry-1", revision: 1, fields: { note: cashRecord.note, counterparty: cashRecord.counterparty,
          category_id: cashRecord.category_id, counterparty_account: "", counterparty_account_attrs: [] },
          manual_fields: [], editable_fields: ["note", "counterparty", "category_id", "counterparty_account", "counterparty_account_attrs"],
          supports_transfer_edit: false, original_note: "账单原始备注", original_note_token: "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" } });
    }
    if (pathname === "/api/v1/evidence/cash-projections/projection-1" && method === "GET") {
      return json({
        projection_version: 1,
        projection: cashProjection,
        root_record: { ...cashRecord, id: String(cashRecord.id) },
        members: [],
        accepted_relations: [],
        inactive_relation_hints: [],
        refund_timeline: [],
      });
    }

    if (pathname === "/api/v1/investment-portfolio" && method === "GET") return json(portfolio);
    if (pathname === "/api/v1/investment-portfolio/stream" && method === "GET") return route.fulfill({ status: 204 });
    if (pathname === "/api/v1/investment-portfolio/refresh" && method === "POST") return json({ ok: true });
    if (pathname === "/api/v1/investment-events" && method === "GET") {
      const isSecondPage = searchParams.get("cursor") === "event-page-2";
      const event = { ...investmentEvent, event_id: isSecondPage ? "event-2" : investmentEvent.event_id, note: isSecondPage ? "第二条投资事件" : investmentEvent.note };
      return json({ data_version: 1, items: [event], next_cursor: isSecondPage ? null : "event-page-2", page_size: 1, filters: {} });
    }
    if (/^\/api\/v1\/evidence\/investment-events\/[^/]+$/.test(pathname) && method === "GET") {
      return json({ data_version: 1, event: investmentEvent, source_snapshot: {}, relations: [] });
    }

    return json({ error: { code: "not_found" } }, 404);
  });

  return { calls, state };
}
