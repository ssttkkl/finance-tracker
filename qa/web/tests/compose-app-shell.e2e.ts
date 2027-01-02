import { expect, test, type Locator, type Page } from "@playwright/test";
import { clickComposeTarget, cashAccount, captureBrowserDiagnostics, clickStableComposeTarget, installComposeApiFixtures, typeIntoComposeInput } from "./compose-fixtures";

async function countNavigationFocusRingPixels(page: Page, target: Locator): Promise<number> {
  const bounds = await target.boundingBox();
  if (!bounds) return 0;
  const screenshot = await page.screenshot();
  return page.evaluate(async ({ pngBase64, bounds }) => {
    const binary = atob(pngBase64);
    const bytes = Uint8Array.from(binary, (character) => character.charCodeAt(0));
    const bitmap = await createImageBitmap(new Blob([bytes], { type: "image/png" }));
    const canvas = document.createElement("canvas");
    canvas.width = bitmap.width;
    canvas.height = bitmap.height;
    const context = canvas.getContext("2d");
    if (!context) throw new Error("Canvas 2D is unavailable for screenshot inspection");
    context.drawImage(bitmap, 0, 0);

    const { data, width, height } = context.getImageData(0, 0, bitmap.width, bitmap.height);
    const { x, y, width: targetWidth, height: targetHeight } = bounds;
    const left = Math.max(0, Math.floor(x - 6));
    const right = Math.min(width, Math.ceil(x + targetWidth + 6));
    const top = Math.max(0, Math.floor(y - 6));
    const bottom = Math.min(height, Math.ceil(y + targetHeight + 6));
    let count = 0;
    for (let py = top; py < bottom; py += 1) {
      for (let px = left; px < right; px += 1) {
        const outsideTargetBounds = px < x || px >= x + targetWidth || py < y || py >= y + targetHeight;
        if (!outsideTargetBounds) continue;
        const offset = (py * width + px) * 4;
        const [red, green, blue] = data.subarray(offset, offset + 3);
        if (red < 48 && green > 72 && green < 190 && blue > 175) count += 1;
      }
    }
    bitmap.close();
    return count;
  }, { pngBase64: screenshot.toString("base64"), bounds });
}

test("desktop rail and account panel follow pointer entry and exit", async ({ page }) => {
  const diagnostics = captureBrowserDiagnostics(page);
  await installComposeApiFixtures(page);

  for (const width of [600, 768, 1440]) {
    await page.setViewportSize({ width, height: 900 });
    await page.goto("/");

    const content = page.locator('[id="ledger.screen"]');
    const accountPanel = page.locator('[id="account.menu"]');
    await expect(content).toBeVisible();
    const collapsedContentX = (await content.boundingBox())?.x;
    expect(collapsedContentX).toBeDefined();

    // The pointer is over empty rail space, away from the toggle and destination buttons.
    await page.mouse.move(32, 500);
    await expect.poll(async () => (await content.boundingBox())?.x ?? 0).toBeGreaterThan((collapsedContentX ?? 0) + 100);

    await page.mouse.move(width - 80, 500);
    await expect.poll(async () => (await content.boundingBox())?.x ?? 0).toBeCloseTo(collapsedContentX ?? 0, 0);

    // Use viewport pixels: Compose's accessibility mirror bounding boxes are logical dp at WIDE.
    await page.mouse.move(32, 860);
    await expect(accountPanel).toBeVisible();
    await page.waitForTimeout(700);
    await page.screenshot({ path: `/tmp/compose-app-shell-account-trigger-${width}.png` });
    await page.mouse.move(20, 520);
    await expect(accountPanel).toBeVisible();
    await page.waitForTimeout(250);
    const menuHoverScreenshot = await page.screenshot({ path: `/tmp/compose-app-shell-account-hover-${width}.png` });

    await page.mouse.move(width - 4, 4);
    await page.waitForTimeout(300);
    const afterExitScreenshot = await page.screenshot({ path: `/tmp/compose-app-shell-after-exit-${width}.png` });
    expect(menuHoverScreenshot.equals(afterExitScreenshot)).toBe(false);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
  }

  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
  expect(diagnostics.staticHttpErrors).toEqual([]);
});

test("desktop account panel remains open while the pointer rests on the avatar", async ({ page }) => {
  const diagnostics = captureBrowserDiagnostics(page);
  await installComposeApiFixtures(page);

  const width = 1045;
  await page.setViewportSize({ width, height: 1000 });
  await page.goto("/");

  const accountPanel = page.locator('[id="account.menu"]');
  const expandControl = page.getByRole("button", { name: "展开导航" });
  await page.mouse.move(width - 40, 500);
  await expect(expandControl).toBeVisible();
  await page.mouse.move(32, 500);
  await expect(page.getByRole("button", { name: "收起导航" })).toBeVisible();
  await page.waitForTimeout(220);

  const panelRegion = { x: 10, y: 600, width: 320, height: 350 };
  const expandedRailScreenshot = await page.screenshot({ clip: panelRegion });
  await page.mouse.move(32, 960);
  await expect(accountPanel).toBeVisible();
  await page.waitForTimeout(220);
  const openedPanelScreenshot = await page.screenshot({ clip: panelRegion });
  expect(openedPanelScreenshot.equals(expandedRailScreenshot)).toBe(false);
  await page.screenshot({ path: "/tmp/compose-app-shell-account-hover-stable-1045.png" });

  for (let sample = 0; sample < 20; sample += 1) {
    await page.waitForTimeout(75);
    const screenshot = await page.screenshot({ clip: panelRegion });
    expect(screenshot.equals(openedPanelScreenshot)).toBe(true);
  }

  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
  expect(diagnostics.staticHttpErrors).toEqual([]);
});

test("desktop rail collapses after mouse navigation leaves focus behind", async ({ page }) => {
  const diagnostics = captureBrowserDiagnostics(page);
  await installComposeApiFixtures(page);

  for (const width of [768, 1440]) {
    await page.setViewportSize({ width, height: 900 });
    await page.goto("/");

    const collapseControl = page.getByRole("button", { name: "收起导航" });

    const holdingsItem = page.locator('[id="navigation-item-investment-holdings"]');
    await expect(holdingsItem).toBeVisible();
    await clickStableComposeTarget(page, holdingsItem);
    await expect(page).toHaveURL(/\/w\/workspace-1\/investment-holdings$/);
    await expect(collapseControl).toBeVisible();
    await page.mouse.move(width - 40, 500);
    await expect(page.getByRole("button", { name: "展开导航" })).toBeVisible();
    await page.screenshot({ path: `/tmp/compose-app-shell-after-mouse-navigation-${width}.png` });
  }

  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
  expect(diagnostics.staticHttpErrors).toEqual([]);
});

test("desktop hover-expanded rail control collapses then resumes hover after exit", async ({ page }) => {
  const diagnostics = captureBrowserDiagnostics(page);
  await installComposeApiFixtures(page);

  for (const width of [768, 1440]) {
    await page.setViewportSize({ width, height: 900 });
    await page.goto("/");

    const collapseControl = page.getByRole("button", { name: "收起导航" });
    const expandControl = page.getByRole("button", { name: "展开导航" });

    await page.mouse.move(32, 500);
    await expect(collapseControl).toBeVisible();

    await clickComposeTarget(page, collapseControl);
    await expect(expandControl).toBeVisible();
    await page.screenshot({ path: `/tmp/compose-app-shell-toggle-collapsed-${width}.png` });
    await page.mouse.move(width - 40, 500);
    await expect(expandControl).toBeVisible();
    await page.mouse.move(32, 500);
    await expect(collapseControl).toBeVisible();
    await page.mouse.move(width - 40, 500);
    await expect(expandControl).toBeVisible();
  }

  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
  expect(diagnostics.staticHttpErrors).toEqual([]);
});

test("desktop rail expands on keyboard focus and Escape closes the account panel", async ({ page }) => {
  const diagnostics = captureBrowserDiagnostics(page);
  await installComposeApiFixtures(page);
  await page.setViewportSize({ width: 768, height: 900 });
  await page.goto("/");
  await page.mouse.move(700, 500);

  const content = page.locator('[id="ledger.screen"]');
  const collapsedContentX = (await content.boundingBox())?.x;
  expect(collapsedContentX).toBeDefined();
  const accountPanel = page.locator('[id="account.menu"]');
  await page.keyboard.press("Tab");
  await page.keyboard.press("Tab");
  await expect.poll(async () => (await content.boundingBox())?.x ?? 0)
    .toBeGreaterThan((collapsedContentX ?? 0) + 100);

  await page.mouse.move(32, 860);
  await expect(accountPanel).toBeVisible();
  const openMenuScreenshot = await page.screenshot();
  await page.keyboard.press("Escape");
  await page.waitForTimeout(200);
  const closedAfterHoverEscape = await page.screenshot();
  expect(closedAfterHoverEscape.equals(openMenuScreenshot)).toBe(false);
  await page.mouse.move(700, 500);
  await page.waitForTimeout(200);
  const closedMenuScreenshot = await page.screenshot();
  await page.keyboard.press("Space");
  await expect.poll(async () => !(await page.screenshot()).equals(closedMenuScreenshot)).toBe(true);
  const reopenedMenuScreenshot = await page.screenshot();
  expect(reopenedMenuScreenshot.equals(closedMenuScreenshot)).toBe(false);
  await page.keyboard.press("Escape");
  await expect.poll(async () => (await page.screenshot()).equals(closedMenuScreenshot)).toBe(true);
  await page.keyboard.press("Enter");
  await expect.poll(async () => !(await page.screenshot()).equals(closedMenuScreenshot)).toBe(true);
  await page.screenshot({ path: "/tmp/compose-app-shell-account-escape-768.png" });
});

test("desktop navigation focus ring follows keyboard focus, not pointer clicks", async ({ page }) => {
  const diagnostics = captureBrowserDiagnostics(page);
  await installComposeApiFixtures(page);

  for (const width of [768, 1440]) {
    await page.setViewportSize({ width, height: 900 });
    await page.goto("/");

    const selectedItem = page.locator('[id="navigation-item-cash-ledger"]');
    await page.mouse.move(width - 32, 500);
    let keyboardFocusPixels = 0;
    for (let tabCount = 0; tabCount < 24; tabCount += 1) {
      await page.keyboard.press("Tab");
      keyboardFocusPixels = await countNavigationFocusRingPixels(page, selectedItem);
      if (keyboardFocusPixels > 20) break;
    }
    expect(keyboardFocusPixels).toBeGreaterThan(20);
    await page.screenshot({ path: `/tmp/compose-navigation-keyboard-focus-${width}.png` });

    const holdingsItem = page.locator('[id="navigation-item-investment-holdings"]');
    await page.keyboard.press("Tab");
    await expect.poll(async () => countNavigationFocusRingPixels(page, holdingsItem)).toBeGreaterThan(20);
    await page.keyboard.press("Enter");
    await expect(page).toHaveURL(/\/investment-holdings$/);

    const eventsItem = page.locator('[id="navigation-item-investment-events"]');
    await page.keyboard.press("Tab");
    await expect.poll(async () => countNavigationFocusRingPixels(page, eventsItem)).toBeGreaterThan(20);
    await page.keyboard.press("Space");
    await expect(page).toHaveURL(/\/investment-events$/);

    await clickComposeTarget(page, eventsItem);
    await expect.poll(async () => countNavigationFocusRingPixels(page, eventsItem)).toBe(0);
    await page.mouse.move(32, 500);
    await expect(page.getByRole("button", { name: "收起导航" })).toBeVisible();
    await expect.poll(async () => countNavigationFocusRingPixels(page, selectedItem)).toBe(0);
    await page.screenshot({ path: `/tmp/compose-navigation-pointer-focus-expanded-${width}.png` });

    await page.mouse.move(width - 32, 500);
    await expect(page.getByRole("button", { name: "展开导航" })).toBeVisible();
    await expect.poll(async () => countNavigationFocusRingPixels(page, selectedItem)).toBe(0);
    await page.screenshot({ path: `/tmp/compose-navigation-pointer-focus-collapsed-${width}.png` });
  }

  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
  expect(diagnostics.staticHttpErrors).toEqual([]);
});

test("compact shell keeps drawer and account sheet click-driven", async ({ page }) => {
  const diagnostics = captureBrowserDiagnostics(page);
  await installComposeApiFixtures(page);
  for (const width of [320, 375, 390, 414]) {
    await page.setViewportSize({ width, height: 844 });
    await page.goto("/");

    await clickComposeTarget(page, page.locator('[id="navigation-open"]'));
    await expect(page.locator('[id="navigation-item-workspace-management"]')).toContainText("管理");
    const drawerScreenshot = await page.screenshot();
    await page.mouse.click(152, 804);
    await page.waitForTimeout(300);
    const accountSheetScreenshot = await page.screenshot();
    expect(accountSheetScreenshot.equals(drawerScreenshot)).toBe(false);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
    if (width === 390) await page.screenshot({ path: "/tmp/compose-app-shell-compact-390.png" });
  }

  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
  expect(diagnostics.staticHttpErrors).toEqual([]);
});

test("account workspace access errors keep retry available", async ({ page }) => {
  const diagnostics = captureBrowserDiagnostics(page, { expectedErrorStatuses: [403] });
  const api = await installComposeApiFixtures(page, {
    initialSession: {
      user: { id: "user-1", email: "owner@example.com" },
      active_workspace_id: "workspace-1",
      workspaces: [
        { id: "workspace-1", name: "家庭账本", role: "admin" },
        { id: "workspace-2", name: "共享账本", role: "editor" },
      ],
    },
    inaccessibleWorkspaceIds: ["workspace-2"],
  });
  let releaseSelection!: () => void;
  let selectionStarts = 0;
  const selectionGate = new Promise<void>((resolve) => { releaseSelection = resolve; });
  await page.route('**/auth/workspaces/workspace-2/select', async (route) => {
    selectionStarts++;
    await selectionGate;
    await route.fallback();
  });
  try {
  await page.setViewportSize({ width: 768, height: 900 });
  await page.goto("/");
  await clickStableComposeTarget(page, page.locator('[id="workspace.switcher"]:visible').last());
  await expect(page.locator('[id="account.menu"]')).toBeVisible();
  await page.waitForTimeout(250);

  const targetWorkspace = page.getByRole("button", { name: /共享账本/ });
  await clickStableComposeTarget(page, targetWorkspace);
  await expect.poll(() => selectionStarts).toBe(1);
  await expect(page.getByText("正在切换工作区")).toHaveCount(0);
  await expect(page.locator('[id="account.workspace.selection-progress"]')).toBeVisible();
  await page.screenshot({ path: "/tmp/compose-app-shell-workspace-loading-768.png" });
  await clickStableComposeTarget(page, targetWorkspace);
  expect(selectionStarts).toBe(1);
  const selectionRequests = () => api.calls.filter((call) =>
    call.method === "POST" && call.path.endsWith("/auth/workspaces/workspace-2/select"),
  );
  releaseSelection();
  await expect.poll(() => selectionRequests().length).toBe(1);

  await expect(page.getByText("无法打开该工作区，请检查权限后重试。")).toBeVisible();
  await expect(page.locator('[id="account.workspace.retry"]')).toBeVisible();
  await clickStableComposeTarget(page, page.locator('[id="account.workspace.retry"]').last());
  await expect.poll(() => selectionRequests().length).toBe(2);
  await expect(page.getByText("无法打开该工作区，请检查权限后重试。")).toBeVisible();

  await page.screenshot({ path: "/tmp/compose-app-shell-workspace-error-768.png" });
  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
  expect(diagnostics.staticHttpErrors).toEqual([]);
  } finally { releaseSelection(); }
});

test("account panel switches workspace, opens management, and signs out", async ({ page }) => {
  const diagnostics = captureBrowserDiagnostics(page);
  const api = await installComposeApiFixtures(page, {
    initialSession: {
      user: { id: "user-1", email: "owner@example.com" },
      active_workspace_id: "workspace-1",
      workspaces: [
        { id: "workspace-1", name: "家庭账本", role: "admin" },
        { id: "workspace-2", name: "共享账本", role: "editor" },
      ],
    },
  });
  await page.setViewportSize({ width: 768, height: 900 });
  await page.goto("/");

  const accountTrigger = page.locator('[id="workspace.switcher"]:visible').last();
  await clickStableComposeTarget(page, accountTrigger);
  await expect(page.locator('[id="account.menu"]')).toBeVisible();
  await page.waitForTimeout(250);
  await expect(page.getByRole("button", { name: /家庭账本.*管理员.*当前/ })).toBeVisible();
  await expect(page.getByRole("button", { name: /共享账本.*可编辑/ })).toBeVisible();

  await clickComposeTarget(page, page.getByRole("button", { name: /共享账本.*可编辑/ }));
  await expect(page.getByText("工作区已切换")).toHaveCount(0);
  await expect(page.getByRole("button", { name: /共享账本.*可编辑.*当前/ })).toBeVisible();

  const beforeManagementScreenshot = await page.screenshot();
  await clickComposeTarget(page, page.locator('[id="account.workspace.manage"]'));
  await expect(page).toHaveURL(/\/w\/workspace-2\/workspace-management$/);
  await page.waitForTimeout(600);
  const managementScreenshot = await page.screenshot();
  expect(managementScreenshot.equals(beforeManagementScreenshot)).toBe(false);
  await page.screenshot({ path: "/tmp/compose-app-shell-workspace-management-768.png" });

  await page.mouse.move(38, 860);
  await expect(page.locator('[id="account.menu"]')).toBeVisible();
  await clickStableComposeTarget(page, page.getByRole("button", { name: "退出登录", exact: true }));
  await expect.poll(() => api.calls.some((call) => call.method === "POST" && call.path === "/api/v1/auth/logout")).toBe(true);
  const signedOutScreenshot = await page.screenshot();
  expect(signedOutScreenshot.equals(managementScreenshot)).toBe(false);
  await page.screenshot({ path: "/tmp/compose-app-shell-signed-out-768.png" });

  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
  expect(diagnostics.staticHttpErrors).toEqual([]);
});

for (const scenario of ["missing", "committed", "session-changed"] as const) {
const name = scenario === "committed" ? "手工记账回包丢失后从原按钮恢复收据" :
  scenario === "session-changed" ? "手工记账核实期间更换令牌后不再提交" : "手工记账保存失败后从原按钮继续保存";
test(name, async ({ page }) => {
  await page.setViewportSize({ width: 960, height: 900 });
  await installComposeApiFixtures(page, { cashAccounts: [cashAccount] });
  const commands: Array<{ key?: string; workspace?: string; accounts?: string; body: string | null }> = [];
  const receipt = {
    receipt_id: "00000000-0000-4000-8000-000000000001", committed: true,
    operation_kind: "cash_create_manual", created_at: "2026-11-19T00:00:00Z", ledger_seq: "1",
    status: "success", retained_transaction_id: "42",
  };
  const askedKeys: Array<string | null> = [];
  await page.route("**/api/v1/cash-mutations/receipts/by-key?**", async route => {
    askedKeys.push(new URL(route.request().url()).searchParams.get("key"));
    if (scenario === "committed") return route.fulfill({ json: receipt });
    if (scenario === "session-changed") {
      await page.evaluate(() => localStorage.setItem("finance-tracker:session-token", "new-test-session"));
    }
    return route.fulfill({ status: 404, json: { error: { code: "receipt_not_found" } } });
  });
  await page.route("**/api/v1/cash-records/commands", async route => {
    const request = route.request();
    const headers = request.headers();
    commands.push({ key: headers["idempotency-key"], workspace: headers["x-ft-workspace-id"],
      accounts: headers["x-ft-account-ids"], body: request.postData() });
    if (commands.length === 1) return route.fulfill({ status: 503, json: { error: { code: "storage.connect" } } });
    return route.fulfill({ status: 201, json: receipt });
  });
  await page.goto("/w/workspace-1");
  const press = (id: string) => clickStableComposeTarget(page, page.locator(`[id="${id}"]:visible`).last());
  await expect(page.locator('[id="ledger.add"]:visible').last()).toBeVisible();
  await press("ledger.add");
  await typeIntoComposeInput(page, '[id="cash.create.amount"]', "12.50");
  await press("cash.create.save");
  await expect(page.getByText("保存遇到问题，请重试。")).toBeVisible();
  await page.screenshot({ path: "/tmp/compose-manual-save-retry.png" });
  await press("cash.create.save");
  if (scenario === "session-changed") {
    await expect.poll(() => askedKeys).toEqual([commands[0].key]);
    await expect(page.locator('[id="cash.create.save"]:visible').last()).toBeEnabled();
    expect(commands).toHaveLength(1);
    return;
  }
  await expect(page.locator('[id="cash.create.form"]:visible')).toHaveCount(0);
  expect(askedKeys).toEqual([commands[0].key]);
  expect(commands).toHaveLength(scenario === "committed" ? 1 : 2);
  expect(commands[0].key).toBeTruthy();
  expect(commands[0].workspace).toBe("workspace-1");
  expect(commands[0].accounts).toBe("1");
  if (scenario === "missing") expect(commands[1]).toEqual(commands[0]);
});
}

test("assistant conversations sit below the existing business navigation", async ({ page }) => {
  await installComposeApiFixtures(page);
  const heading = page.locator('[id="assistant.navigation.heading"]');
  const newConversation = page.locator('[id="assistant.new"]');

  for (const width of [1440, 390]) {
    await page.setViewportSize({ width, height: width === 390 ? 844 : 900 });
    await page.goto("/");
    await expect(page.locator('[id="ledger.screen"]')).toBeVisible();
    if (width === 390) {
      await clickStableComposeTarget(page, page.locator('[id="navigation-open"]'));
    } else {
      await expect(heading).toHaveCount(0);
      await expect(page.locator('[id="assistant.navigation.compact"]')).toHaveText("助手");
      await page.mouse.move(32, 500);
    }
    await expect(heading).toHaveAttribute("role", "heading");
    await expect(heading).toContainText("账本助手");
    await expect(page.locator('[id^="navigation-item-"]')).toHaveCount(4);
    await expect(page.getByRole("button", { name: "账本助手", exact: true })).toHaveCount(0);
    await clickStableComposeTarget(page, newConversation);
    await expect(page).toHaveURL(/\/assistant$/);
    await expect(page.locator('[id="page.ledger-assistant"]')).toBeVisible();
    if (width === 390) {
      await clickStableComposeTarget(page, page.locator('[id="navigation-open"]'));
      await expect(newConversation).toBeVisible();
      await expect(page.getByRole("button", { name: "账本助手", exact: true })).toHaveCount(0);
    }
  }
});

test("restored ledger session shows local conversation history before opening the assistant", async ({ page }) => {
  const { calls } = await installComposeApiFixtures(page);
  const catalogRequests = () => calls.filter(call => call.path === "/api/v1/cash-ledger/catalog");
  let turns = 0;
  await page.route("**/api/v1/ledger-assistant/inference", async route => {
    if (route.request().method() === "GET") {
      return route.fulfill({ json: { version: 1, maxHistoryBytes: 491520, skillCapability: "assistant-skills-v3" } });
    }
    turns++;
    await route.fulfill({ json: { role: "assistant", content: "可以一起核对。" } });
  });
  await page.goto("/w/workspace-1/assistant");
  await typeIntoComposeInput(page, '[id="assistant.input"]', "核对午餐支出");
  await clickStableComposeTarget(page, page.locator('[id="assistant.send"]'));
  const reply = page.getByText("可以一起核对。", { exact: true });
  await expect(reply).toBeVisible();
  const conversationUrl = page.url();
  calls.length = 0;

  await page.goto("/");
  await expect(page.locator('[id="ledger.screen"]')).toBeVisible();
  await clickStableComposeTarget(page, page.locator('[id="navigation-open"]'));
  const history = page.locator('[id="assistant.history"]').filter({ hasText: "核对午餐支出" });
  await expect(history).toBeVisible();
  await expect.poll(() => catalogRequests().length).toBe(1);
  await clickStableComposeTarget(page, history);
  await expect(page).toHaveURL(conversationUrl);
  await expect(reply).toBeVisible();
  await expect.poll(() => catalogRequests().length).toBe(2);
  expect(turns).toBe(1);
});

test("assistant tool sheet dismisses without moving the conversation or issuing commands", async ({ page }) => {
  await installComposeApiFixtures(page);
  let catalogRequests = 0;
  let snapshots = 0;
  await page.route("**/api/v1/ledger/version", route =>
    route.fulfill({ json: { ledger_seq: 1, rules_version: 1 } }));
  await page.route("**/api/v1/cash-ledger/catalog", async route => {
    expect(route.request().headers()["x-ft-workspace-id"]).toBe("workspace-1");
    if (++catalogRequests === 1) return route.abort("failed");
    await route.fulfill({ json: { accounts: [cashAccount], categories: { revision: 0, items: [] },
      options: { record_types: [], relation_types: [] } } });
  });
  page.on("request", request => {
    if (request.url().includes("/ledger/snapshot")) snapshots += 1;
  });
  let capabilityRequests = 0;
  let inferenceRequests = 0;
  let writeRequests = 0;
  page.on("request", request => {
    if (request.method() === "POST" && request.url().endsWith("/cash-records/commands")) writeRequests += 1;
  });
  await page.route("**/api/v1/ledger-assistant/inference", async route => {
    if (route.request().method() === "GET") {
      capabilityRequests += 1;
      await route.fulfill({ json: { version: 1, maxHistoryBytes: 491520, skillCapability: "assistant-skills-v3" } });
      return;
    }
    expect(route.request().method()).toBe("POST");
    inferenceRequests += 1;
    const { messages, capabilities } = route.request().postDataJSON();
    expect(capabilities).toEqual(["assistant-skills-v3"]);
    const last = messages[messages.length - 1];
    if (last.role === "tool") expect(JSON.parse(last.content).value).toEqual(
      expect.arrayContaining([expect.objectContaining({ name: "日常账户" })]),
    );
    await route.fulfill({
      json: last.role === "tool"
        ? { role: "assistant", content: "账户已查到。" }
        : {
            role: "assistant", content: null,
            tool_calls: [{
              id: "read-accounts", type: "function",
              function: { name: "run_script", arguments: JSON.stringify({ code: "return await ft.accounts.list();" }) },
            }],
          },
    });
  });

  await page.goto("/w/workspace-1/assistant");
  await expect(page.getByText("网络异常", { exact: true })).toBeVisible({ timeout: 6000 });
  await clickStableComposeTarget(page, page.getByRole("button", { name: "重试", exact: true }));
  await typeIntoComposeInput(page, '[id="assistant.input"]', "查账户");
  await clickStableComposeTarget(page, page.locator('[id="assistant.send"]'));
  const trigger = page.locator('[id="assistant.tool.toggle"]');
  const sheet = page.locator('[id="assistant.tool.sheet"]');
  await expect(page.getByText("账户已查到。", { exact: true })).toBeVisible();
  const original = await trigger.boundingBox();
  await clickStableComposeTarget(page, trigger);
  await expect(sheet).toBeVisible();
  await expect(page.getByText("run_script", { exact: true })).toBeVisible();
  await clickStableComposeTarget(page, page.locator('[id="assistant.tool.close"]'));
  await expect(sheet).toHaveCount(0);
  await expect.poll(async () => (await trigger.boundingBox())?.y).toBe(original?.y);
  await page.keyboard.press("Enter");
  await expect(sheet).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(sheet).toHaveCount(0);
  expect(snapshots).toBe(0);
  expect(catalogRequests).toBe(3);
  expect(capabilityRequests).toBe(1);
  expect(inferenceRequests).toBe(2);
  expect(writeRequests).toBe(0);
});
