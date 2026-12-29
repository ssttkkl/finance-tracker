import { expect, test, type Page } from "@playwright/test";
import { captureBrowserDiagnostics, clickComposeTarget, clickStableComposeTarget, installComposeApiFixtures, type BrowserDiagnostics, typeIntoComposeInput } from "./compose-fixtures";

const browserDiagnostics = new WeakMap<import("@playwright/test").Page, BrowserDiagnostics>();

test.beforeEach(({ page }, testInfo) => {
  const expectedErrorStatuses = testInfo.title.startsWith("viewer 登录遇到不可访问的 URL 工作区") ? [403] :
    testInfo.title.startsWith("重复注册") ? [409] : [];
  browserDiagnostics.set(page, captureBrowserDiagnostics(page, { expectedErrorStatuses }));
});

test.afterEach(async ({ page }, testInfo) => {
  const diagnostics = browserDiagnostics.get(page);
  await diagnostics?.settle();
  if (diagnostics) {
    testInfo.annotations.push({
      type: "browser-diagnostics",
      description: JSON.stringify({
        consoleErrors: diagnostics.consoleErrors,
        diagnosticLogs: diagnostics.diagnosticLogs,
        failedRequests: diagnostics.failedRequests,
        expectedBrowserMessages: diagnostics.expectedBrowserMessages,
        expectedApiErrors: diagnostics.expectedApiErrors,
        staticHttpErrors: diagnostics.staticHttpErrors,
        wasmContentTypes: diagnostics.wasmContentTypes,
      }),
    });
  }
  if (testInfo.status === "passed" && diagnostics) {
    expect(diagnostics.consoleErrors).toEqual([]);
    expect(diagnostics.failedRequests).toEqual([]);
    expect(diagnostics.staticHttpErrors).toEqual([]);
    expect(diagnostics.wasmContentTypes.length).toBeGreaterThan(0);
    expect(diagnostics.wasmContentTypes.every((value) => value.startsWith("application/wasm"))).toBe(true);
    for (const line of diagnostics.diagnosticLogs) {
      expect(line).toMatch(/^\[Finance Tracker diagnostic\] \d+\t[A-Z_]+\t[A-Z_]+\t[a-z0-9_]+\t(?:\d+)?\t[A-Za-z0-9]+$/);
      expect(line).not.toContain("@");
    }
  }
});

const expectAuthOutlineTopRelativeTo = async (
  element: import("@playwright/test").Locator,
  container: import("@playwright/test").Locator,
  expectedTop: number,
) => {
  const elementBox = await element.boundingBox();
  const containerBox = await container.boundingBox();
  expect(elementBox).not.toBeNull();
  expect(containerBox).not.toBeNull();
  // M3's labeled field adds 8 dp above the visible 56 dp outline.
  expect(Math.abs((elementBox?.y ?? 0) + 8 - (containerBox?.y ?? 0) - expectedTop)).toBeLessThanOrEqual(2);
};

const expectRegistrationSpacing = async (page: Page) => {
  // Measure adjacent controls so font rounding in one field cannot shift every assertion below it.
  const bounds = async (id: string) => {
    const box = await page.locator(`[id="auth.${id}"]`).last().boundingBox();
    expect(box, id).not.toBeNull();
    return box!;
  };
  const email = await bounds("email.control");
  const password = await bounds("password.control");
  const confirmation = await bounds("confirm-password.control");
  const submit = await bounds("submit");
  for (const [field, next, height, gap] of [
    [email, password, 65, 15],
    [password, confirmation, 85, 11],
    [confirmation, submit, 65, 27],
  ] as const) {
    expect(Math.abs(field.height - height)).toBeLessThanOrEqual(2);
    expect(Math.abs(next.y - field.y - field.height - gap)).toBeLessThanOrEqual(2);
  }
};

const expectCenteredAuthCard = async (page: import("@playwright/test").Page, width: number) => {
  const cards = page.locator('[id="auth.card"]');
  await expect(cards).toHaveCount(1);
  const card = cards.last();
  const expectedWidth = Math.min(width - 32, 440);
  await expect.poll(async () => (await card.boundingBox())?.width ?? 0).toBeCloseTo(expectedWidth, 0);
  await expect.poll(async () => {
    const box = await card.boundingBox();
    return box ? Math.abs(box.x - (width - box.width) / 2) : Number.POSITIVE_INFINITY;
  }).toBeLessThanOrEqual(2);
  const box = await card.boundingBox();
  const viewport = await page.evaluate(() => ({ width: innerWidth, clientWidth: document.documentElement.clientWidth }));
  expect(box).not.toBeNull();
  expect(Math.abs((box?.width ?? 0) - expectedWidth), `card=${JSON.stringify(box)} viewport=${JSON.stringify(viewport)} expectedWidth=${expectedWidth}`).toBeLessThanOrEqual(2);
  expect(Math.abs((box?.x ?? 0) - (width - (box?.width ?? 0)) / 2), `card=${JSON.stringify(box)} viewport=${JSON.stringify(viewport)}`).toBeLessThanOrEqual(2);
};

test("Compose 登录输入框向辅助技术公开邮箱和密码标签", async ({ page }) => {
  await installComposeApiFixtures(page, { seedToken: false, initialSession: null });
  await page.goto("/");
  await expect(page.getByRole("textbox", { name: "邮箱" })).toBeVisible();
  await expect(page.getByRole("textbox", { name: "密码" })).toBeVisible();
});

test("Compose 认证页面匹配确认稿的布局、标题与校验", async ({ page }, testInfo) => {
  const fixtures = await installComposeApiFixtures(page, { seedToken: false, initialSession: null });
  await page.goto("/");
  await page.evaluate(() => document.fonts.ready);

  for (const width of [390, 768, 1440]) {
    await page.setViewportSize({ width, height: 900 });
    const card = page.locator('[id="auth.card"]').last();
    await expect(page.locator('[id="auth.title"]').last()).toHaveText("登录");
    await expect(page.getByText("Finance Tracker", { exact: true })).toHaveCount(0);
    await expect(page.getByText("工作区访问", { exact: true })).toHaveCount(0);
    await expect(page.getByText("至少 12 个字符", { exact: true })).toHaveCount(0);
    await expect(page.getByRole("textbox", { name: "邮箱" })).toBeVisible();
    await expect(page.locator('[id="auth.email"]')).not.toHaveAttribute("placeholder", /.+/);
    const loginEmailBox = await page.locator('[id="auth.email.control"]').last().boundingBox();
    expect(loginEmailBox).not.toBeNull();

    await expectCenteredAuthCard(page, width);
    if (width === 390) {
      const titleBox = await page.locator('[id="auth.title"]').last().boundingBox();
      expect(titleBox).not.toBeNull();
      expect(titleBox?.y ?? 999).toBeLessThan(120);
    }
    await expectAuthOutlineTopRelativeTo(page.locator('[id="auth.email.control"]').last(), card, 90);
    await page.screenshot({ path: testInfo.outputPath(`login-default-${width}.png`) });
  }

  await page.setViewportSize({ width: 390, height: 900 });
  const modeToggle = page.locator('[id="auth.toggle-mode"]').last();
  await expect(page.locator('[id="auth.card"]')).toHaveCount(1);
  await expect(modeToggle).toBeInViewport();
  await modeToggle.scrollIntoViewIfNeeded();
  await clickComposeTarget(page, modeToggle);
  await expect(page.locator('[id="auth.title"]').last()).toHaveText("创建账户");
  await expect(page.getByRole("button", { name: "返回登录" })).toBeVisible();
  await expect(page.getByRole("button", { name: "注册" })).toBeVisible();
  await expect(page.locator('[id="auth.password.validation"]').last()).toHaveAttribute("aria-label", "至少 12 个字符");
  await expect(page.getByRole("textbox", { name: "确认密码" })).toBeVisible();
  await expect(page.locator('[id="auth.email.validation"]')).toHaveCount(0);
  await expect(page.locator('[id="auth.confirm-password.validation"]')).toHaveCount(0);
  await expect(page.locator('[id="auth.toggle-mode"]')).toHaveCount(0);
  for (const width of [390, 768, 1440]) {
    await page.setViewportSize({ width, height: 900 });
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
    expect(overflow, `注册默认态在 ${width}px 下不应横向溢出`).toBe(false);
    const emailBox = await page.locator('[id="auth.email.control"]').last().boundingBox();
    expect(emailBox).not.toBeNull();
    const card = page.locator('[id="auth.card"]').last();
    await expectCenteredAuthCard(page, width);
    if (width !== 390) {
      const cardBox = await card.boundingBox();
      await expectAuthOutlineTopRelativeTo(page.locator('[id="auth.email.control"]').last(), card, 90);
      await expectRegistrationSpacing(page);
      const backBox = await page.locator('[id="auth.back"]').last().boundingBox();
      expect(backBox).not.toBeNull();
      expect((backBox?.x ?? 0)).toBeGreaterThanOrEqual((cardBox?.x ?? 0) + 32);
      expect((backBox?.x ?? 0) + (backBox?.width ?? 0)).toBeLessThanOrEqual((cardBox?.x ?? 0) + (cardBox?.width ?? 0) - 32);
      await expect(page.locator('[id="auth.password.validation"]').last()).toHaveAttribute("aria-label", "至少 12 个字符");
      for (const control of [
        page.locator('[id="auth.email.control"]').last(),
        page.locator('[id="auth.password.control"]').last(),
        page.locator('[id="auth.confirm-password.control"]').last(),
        page.locator('[id="auth.submit"]').last(),
      ]) {
        const controlBox = await control.boundingBox();
        expect(Math.abs((controlBox?.width ?? 0) - 376)).toBeLessThanOrEqual(2);
        expect(Math.abs((controlBox?.x ?? 0) - ((cardBox?.x ?? 0) + 32))).toBeLessThanOrEqual(2);
        expect(Math.abs(((controlBox?.x ?? 0) + (controlBox?.width ?? 0)) - ((cardBox?.x ?? 0) + (cardBox?.width ?? 0) - 32))).toBeLessThanOrEqual(2);
      }
    } else {
      await expectAuthOutlineTopRelativeTo(page.locator('[id="auth.email.control"]').last(), card, 90);
    }
    if (width === 390) {
      const backBox = await page.locator('[id="auth.back"]').last().boundingBox();
      const cardBox = await card.boundingBox();
      expect(backBox).not.toBeNull();
      expect((backBox?.x ?? 0)).toBeGreaterThanOrEqual((cardBox?.x ?? 0) + 20);
      expect((backBox?.x ?? 0) + (backBox?.width ?? 0)).toBeLessThanOrEqual((cardBox?.x ?? 0) + (cardBox?.width ?? 0) - 20);
    }
    await page.screenshot({ path: testInfo.outputPath(`register-default-${width}.png`) });
  }
  await page.setViewportSize({ width: 390, height: 900 });
  await expectCenteredAuthCard(page, 390);
  await expect(page.locator('[id="auth.card"]')).toHaveCount(1);
  await expect(page.locator('[id="auth.email"]').last()).toBeInViewport();
  const backButton = page.getByRole("button", { name: "返回登录" });
  await typeIntoComposeInput(page, '[id="auth.email"]', "not-an-email");
  await expect(page.locator('[id="auth.email.validation"]').last()).toHaveAttribute("aria-label", "✕ 邮箱格式不正确");
  await typeIntoComposeInput(page, '[id="auth.password"]', "short", { replace: true });
  await expect(page.locator('[id="auth.password.validation"]').last()).toHaveAttribute("aria-label", "✕ 至少 12 个字符");
  await typeIntoComposeInput(page, '[id="auth.confirm-password"]', "different");
  await expect(page.locator('[id="auth.confirm-password.validation"]').last()).toHaveAttribute("aria-label", "✕ 两次密码不一致");
  await typeIntoComposeInput(page, '[id="auth.email"]', "qa@example.com", { replace: true });
  await typeIntoComposeInput(page, '[id="auth.password"]', "Sample-password-123", { replace: true });
  await clickComposeTarget(page, page.getByRole("button", { name: "注册" }));
  await expect(page.locator('[id="auth.error"]')).toContainText("请确认两次输入的密码一致。");
  await page.screenshot({ path: testInfo.outputPath("register-submit-error-390.png") });
  expect(fixtures.calls.some((call) => call.method === "POST" && call.path === "/api/v1/auth/register")).toBe(false);

  for (const width of [320, 375, 390, 414, 768, 1440]) {
    await page.setViewportSize({ width, height: 900 });
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
    expect(overflow, `注册页面在 ${width}px 下不应横向溢出`).toBe(false);
    await expectCenteredAuthCard(page, width);
    if (width === 390 || width === 768 || width === 1440) {
      await page.screenshot({ path: testInfo.outputPath(`register-validation-${width}.png`) });
    }
  }

  await page.setViewportSize({ width: 390, height: 900 });
  await expectCenteredAuthCard(page, 390);
  await expect(page.locator('[id="auth.card"]')).toHaveCount(1);
  await backButton.scrollIntoViewIfNeeded();
  await clickComposeTarget(page, backButton);
  await expect(page.locator('[id="auth.title"]').last()).toHaveText("登录");
});

test("重复注册提示直接登录，超长密码不提交", async ({ page }, info) => {
  await installComposeApiFixtures(page, { seedToken: false, initialSession: null });
  let submissions = 0;
  await page.route("**/api/v1/auth/register", async route => {
    submissions++;
    await route.fulfill({ status: 409, json: { error: { code: "auth_email_unavailable" } } });
  });
  await page.setViewportSize({ width: 390, height: 900 });
  await page.goto("/");
  await clickStableComposeTarget(page, page.locator('[id="auth.toggle-mode"]:visible').last());
  await typeIntoComposeInput(page, '[id="auth.email"]', "qa@example.com");
  const fill = async (value: string) => {
    for (const id of ["auth.password", "auth.confirm-password"]) {
      await typeIntoComposeInput(page, `[id="${id}"]`, value, { replace: true, masked: true });
    }
  };
  const submit = page.getByRole("button", { name: "注册", exact: true });
  await fill("x".repeat(257));
  await expect(page.locator('[id="auth.password.validation"]').last()).toHaveAttribute("aria-label", "✕ 最多 256 个字符");
  await clickStableComposeTarget(page, submit);
  expect(submissions).toBe(0);
  await fill("Sample-password-123");
  await typeIntoComposeInput(page, '[id="auth.password"]', "Sample-password-456", { replace: true, masked: true });
  await clickStableComposeTarget(page, submit);
  await expect(page.locator('[id="auth.error"]').last()).toContainText("请确认两次输入的密码一致。");
  expect(submissions).toBe(0);
  await page.screenshot({ path: info.outputPath("confirmation-focus.png") });
  await page.keyboard.press("ControlOrMeta+A");
  await page.keyboard.insertText("Sample-password-456");
  await expect(page.locator('[id="auth.confirm-password.validation"]').last()).toHaveAttribute("aria-label", "✓ 两次密码一致");
  await clickStableComposeTarget(page, submit);
  await expect(page.locator('[id="auth.error"]').last()).toContainText("该邮箱已注册，请直接登录。");
  expect(submissions).toBe(1);
  await page.screenshot({ path: info.outputPath("already-registered.png") });
  await typeIntoComposeInput(page, '[id="auth.email"]', "another@example.com", { replace: true });
  await expect(page.locator('[id="auth.error"]:visible')).toHaveCount(0);
});

test("Compose 注册成功并且请求不包含确认密码", async ({ page }) => {
  const fixtures = await installComposeApiFixtures(page, { seedToken: false, initialSession: null });
  await page.setViewportSize({ width: 390, height: 900 });
  await page.goto("/");
  await clickStableComposeTarget(page, page.locator('[id="auth.toggle-mode"]:visible').last());
  await typeIntoComposeInput(page, '[id="auth.email"]', "qa@example.com", { replace: true });
  await typeIntoComposeInput(page, '[id="auth.password"]', "Sample-password-123", { replace: true });
  await typeIntoComposeInput(page, '[id="auth.confirm-password"]', "Sample-password-123", { replace: true });
  await expect(page.locator('[id="auth.confirm-password.validation"]').last()).toHaveAttribute("aria-label", "✓ 两次密码一致");
  await clickStableComposeTarget(page, page.getByRole("button", { name: "注册", exact: true }));
  await expect(page.locator('[id="ledger.screen"]')).toBeVisible();
  const registrationRequest = fixtures.calls.find((call) => call.method === "POST" && call.path === "/api/v1/auth/register");
  expect(registrationRequest).toBeDefined();
  expect(JSON.parse(registrationRequest?.body ?? "{}")).not.toHaveProperty("confirm_password");
  expect(JSON.parse(registrationRequest?.body ?? "{}")).not.toHaveProperty("confirmPassword");
});

test.describe("英文页面显示中文账单", () => {
  test.use({ locale: "en-US" });

  test("字体迟到后保留输入，常用汉字直接使用随包字体", async ({ page }) => {
    await installComposeApiFixtures(page, { seedToken: false, initialSession: null });
    let release!: () => void;
    const gate = new Promise<void>(resolve => { release = resolve; });
    await page.route("**/font/noto_sans_sc.woff2", async route => {
      await gate;
      await route.continue();
    });
    const loaded = page.waitForResponse(response => response.url().endsWith("/font/noto_sans_sc.woff2"));
    try {
      await page.goto("/", { waitUntil: "domcontentloaded" });
      await typeIntoComposeInput(page, '[id="auth.email"]', "qa");
    } finally {
      release();
    }
    expect((await loaded).ok()).toBe(true);
    await page.waitForLoadState("networkidle");
    const fallback: string[] = [];
    page.on("request", request => {
      if (request.url().includes("/notosanssc/")) fallback.push(request.url());
    });
    await page.keyboard.insertText("交易时间交易类型交易对方图书馆");
    await expect(page.locator(".compose-backing-field:focus")).toHaveValue("qa交易时间交易类型交易对方图书馆");
    await page.keyboard.press("Tab");
    await expect(page.getByText(/qa交易时间交易类型交易对方图书馆/).first()).toBeVisible();
    await page.evaluate(() => new Promise<void>(resolve => {
      requestAnimationFrame(() => requestAnimationFrame(() => resolve()));
    }));
    expect(fallback).toEqual([]);
  });
});

test("Compose Web 中文字体从同源资源加载", async ({ page }) => {
  const fontResponses: Array<{ url: string; status: number }> = [];
  const mirroredFallbackResponses: Array<{ url: string; status: number }> = [];
  const externalFallbackRequests: string[] = [];
  page.on("response", (response) => {
    if (/\/font\/noto_sans_sc\.woff2(?:\?|$)/.test(response.url())) {
      fontResponses.push({ url: response.url(), status: response.status() });
    }
    if (/\/fonts\/notosanssc\/v40\/[^/]+\.woff2(?:\?|$)/.test(response.url())) {
      mirroredFallbackResponses.push({ url: response.url(), status: response.status() });
    }
  });
  page.on("request", (request) => {
    if (/fonts\.gstatic\.com\/s\/notosanssc\//.test(request.url())) {
      externalFallbackRequests.push(request.url());
    }
  });

  await installComposeApiFixtures(page, { seedToken: false, initialSession: null });
  await page.goto("/");
  await expect(page.getByRole("textbox", { name: "邮箱" })).toBeVisible();
  await expect.poll(() => fontResponses.length).toBeGreaterThan(0);
  expect(fontResponses.every((response) => response.status === 200)).toBe(true);
  await page.waitForLoadState("networkidle");
  const initialFallbackCount = mirroredFallbackResponses.length;
  await typeIntoComposeInput(page, '[id="auth.email"]', "龘");
  await expect.poll(() => mirroredFallbackResponses.length).toBeGreaterThan(initialFallbackCount);
  expect(mirroredFallbackResponses.every((response) => response.status === 200)).toBe(true);
  expect(externalFallbackRequests).toEqual([]);
});

test("Compose 登录显示提交错误并可切换注册", async ({ page }, testInfo) => {
  await installComposeApiFixtures(page, { seedToken: false, initialSession: null, loginError: true });
  await page.setViewportSize({ width: 390, height: 900 });
  await page.goto("/");
  await expect(page.locator('[id="auth.email"]')).toHaveCount(1);

  await typeIntoComposeInput(page, '[id="auth.email"]', "owner@example.com");
  await typeIntoComposeInput(page, '[id="auth.password"]', "Sample-password-123");
  await clickComposeTarget(page, page.locator('[id="auth.submit"]').last());
  await expect(page.locator('[id="auth.error"]')).toContainText("邮箱或密码不正确。请检查后重试。", { timeout: 10_000 });
  await expect.poll(() => page.evaluate(() => window.localStorage.getItem("finance-tracker:diagnostics") ?? ""))
    .toContain("AUTHENTICATION\tAUTHENTICATE\tinvalid_credentials\t401\tDomainFailure");
  const diagnosticLog = await page.evaluate(() => window.localStorage.getItem("finance-tracker:diagnostics") ?? "");
  expect(diagnosticLog).not.toContain("owner@example.com");
  expect(diagnosticLog).not.toContain("Sample-password-123");
  expect(diagnosticLog).not.toContain("access-token");
  expect(browserDiagnostics.get(page)?.diagnosticLogs.join("\n")).toContain("AUTHENTICATION\tAUTHENTICATE\tinvalid_credentials\t401\tDomainFailure");
  await page.screenshot({ path: testInfo.outputPath("login-request-error-390.png") });
  await clickComposeTarget(page, page.locator('[id="auth.toggle-mode"]').last());
  await expect(page.locator('[id="auth.title"]').last()).toHaveText("创建账户");
  await expect(page.getByRole("button", { name: "返回登录" })).toBeVisible();
  await expect(page.locator('[id="auth.toggle-mode"]')).toHaveCount(0);
});

test("Compose 登录请求错误适配三类宽度", async ({ page }, testInfo) => {
  await installComposeApiFixtures(page, { seedToken: false, initialSession: null, loginError: true });
  await page.setViewportSize({ width: 390, height: 900 });
  await page.goto("/");
  await typeIntoComposeInput(page, '[id="auth.email"]', "owner@example.com");
  await typeIntoComposeInput(page, '[id="auth.password"]', "Sample-password-123");
  await clickComposeTarget(page, page.locator('[id="auth.submit"]').last());
  await expect(page.locator('[id="auth.error"]')).toContainText("邮箱或密码不正确。请检查后重试。", { timeout: 10_000 });
  for (const width of [390, 768, 1440]) {
    await page.setViewportSize({ width, height: 900 });
    await page.screenshot({ path: testInfo.outputPath(`login-request-error-${width}.png`) });
  }
});

test("Compose 登录忙碌态禁止重复提交并锁定输入", async ({ page }, testInfo) => {
  await installComposeApiFixtures(page, { seedToken: false, initialSession: null });
  let releaseLogin!: () => void;
  const loginGate = new Promise<void>(resolve => { releaseLogin = resolve; });
  await page.route("**/api/v1/auth/login", async (route) => {
    await loginGate;
    await route.fulfill({ status: 401, contentType: "application/json", body: JSON.stringify({ error: { code: "invalid_credentials" } }) });
  });
  await page.goto("/");
  await typeIntoComposeInput(page, '[id="auth.email"]', "owner@example.com");
  await typeIntoComposeInput(page, '[id="auth.password"]', "Sample-password-123");
  let loginRequests = 0;
  page.on("request", (request) => {
    if (new URL(request.url()).pathname === "/api/v1/auth/login") loginRequests += 1;
  });
  const request = page.waitForRequest(value => new URL(value.url()).pathname === "/api/v1/auth/login");
  const response = page.waitForResponse(value => new URL(value.url()).pathname === "/api/v1/auth/login");
  const submitBox = await page.locator('[id="auth.submit"]').last().boundingBox();
  if (!submitBox) throw new Error("Missing login submit bounds");
  try {
    await page.mouse.click(submitBox.x + submitBox.width / 2, submitBox.y + submitBox.height / 2);
    await request;
    await page.screenshot({ path: testInfo.outputPath("login-busy-390.png") });
    await page.mouse.click(submitBox.x + submitBox.width / 2, submitBox.y + submitBox.height / 2);
    const email = page.locator('[id="auth.email"]').last();
    const password = page.locator('[id="auth.password"]').last();
    const passwordText = await password.innerText();
    expect(passwordText.length).toBeGreaterThan(0);
    for (const field of [email, password]) {
      const box = await field.boundingBox();
      if (!box) throw new Error("Missing locked field bounds");
      // Exercise the actual disabled Canvas control, not its editable DOM mirror.
      await page.mouse.click(box.x + box.width / 2, box.y + box.height / 2);
      await page.keyboard.press("ControlOrMeta+A");
      await page.keyboard.press("Backspace");
      await page.keyboard.type("x");
    }
    await expect(email).toHaveText("owner@example.com");
    await expect(password).toHaveText(passwordText);
    expect(loginRequests).toBe(1);
    await page.screenshot({ path: testInfo.outputPath("login-busy-locked-inputs.png") });
    releaseLogin();
    await response;
    await expect(page.locator('[id="auth.error"]')).toContainText("邮箱或密码不正确。请检查后重试。");
    await expect(email).toHaveText("owner@example.com");
    await expect(password).toHaveText(passwordText);
  } finally { releaseLogin(); }
});

test("Compose 登录键盘操作从邮箱进入密码", async ({ page }, testInfo) => {
  await installComposeApiFixtures(page, { seedToken: false, initialSession: null });
  await page.setViewportSize({ width: 390, height: 900 });
  await page.goto("/");
  await typeIntoComposeInput(page, '[id="auth.email"]', "qa@example.com");
  await page.keyboard.press("Enter");
  await page.waitForTimeout(250);
  await expect(page.locator('[id="auth.error"]')).toHaveCount(0);
  await expect(page.locator('[id="auth.password"]')).toBeVisible();
  await page.screenshot({ path: testInfo.outputPath("login-keyboard-next-password-390.png") });
});

test("Compose 登录字段获得焦点后显示浮动标签", async ({ page }, testInfo) => {
  await installComposeApiFixtures(page, { seedToken: false, initialSession: null });
  await page.goto("/");
  for (const width of [390, 768, 1440]) {
    await page.setViewportSize({ width, height: 900 });
    await typeIntoComposeInput(page, '[id="auth.email"]', "");
    await page.screenshot({ path: testInfo.outputPath(`login-email-focused-${width}.png`) });
  }
});

test("Compose 认证必填校验写入不含输入值的诊断日志", async ({ page }) => {
  await installComposeApiFixtures(page, { seedToken: false, initialSession: null });
  await page.goto("/");
  const submitButton = page.locator('[id="auth.submit"]').last();
  await expect(submitButton).toBeVisible();
  await expect(submitButton).toBeEnabled();
  await clickComposeTarget(page, submitButton);
  await expect.poll(() => page.evaluate(() => window.localStorage.getItem("finance-tracker:diagnostics") ?? ""))
    .toContain("AUTHENTICATION\tVALIDATE_INPUT\tauth_input_invalid_emailrequired\t\tInputValidationFailure");
  await expect(page.locator('[id="auth.email.validation"]')).toHaveAttribute("aria-label", /请输入邮箱/);
  const diagnosticLog = await page.evaluate(() => window.localStorage.getItem("finance-tracker:diagnostics") ?? "");
  expect(diagnosticLog).not.toContain("@");
  expect(browserDiagnostics.get(page)?.diagnosticLogs.join("\n"))
    .toContain("AUTHENTICATION\tVALIDATE_INPUT\tauth_input_invalid_emailrequired\t\tInputValidationFailure");
});

for (const [locale, suggestedName] of [
  ["zh-CN", "qa 的工作区"],
  ["en-US", "qa’s workspace"],
] as const) {
  test.describe(`首次工作区名称 ${locale}`, () => {
    test.use({ locale });
    test("注册后预填名称，编辑后提交自己的名称", async ({ page }, info) => {
      const fixture = await installComposeApiFixtures(page, {
        seedToken: false,
        initialSession: null,
        loginSession: { user: { id: "user-1", email: "qa@example.com" }, active_workspace_id: null, workspaces: [] },
      });
      await page.goto("/");
      const toggle = page.locator('[id="auth.toggle-mode"]').last();
      await expect(toggle).toBeVisible();
      await clickComposeTarget(page, toggle);
      await typeIntoComposeInput(page, '[id="auth.email"]', "qa@example.com");
      await typeIntoComposeInput(page, '[id="auth.password"]', "Sample-password-123", { masked: true });
      await typeIntoComposeInput(page, '[id="auth.confirm-password"]', "Sample-password-123", { masked: true });
      await clickComposeTarget(page, page.locator('[id="auth.submit"]').last());
      const name = page.locator('[id="workspace.create-name"]:visible').last();
      await expect(name).toHaveText(suggestedName);
      await page.screenshot({ path: info.outputPath("suggested-workspace-name.png") });
      expect(fixture.calls.some(call => call.method === "POST" && call.path === "/api/v1/auth/workspaces")).toBe(false);
      await typeIntoComposeInput(page, '[id="workspace.create-name"]', "My household", { replace: true });
      await page.setViewportSize({ width: 768, height: 900 });
      await expect(name).toHaveText("My household");
      await clickStableComposeTarget(page, page.locator('[id="workspace.create"]:visible').last());
      await expect.poll(() => fixture.calls.find(call => call.method === "POST" && call.path === "/api/v1/auth/workspaces")?.body)
        .toBe(JSON.stringify({ name: "My household" }));
      await expect(page.locator('[id="ledger.screen"]:visible').last()).toBeVisible();
    });
  });
}

test("Compose 工作区名称校验写入固定字段的诊断日志", async ({ page }) => {
  await installComposeApiFixtures(page, {
    seedToken: false,
    initialSession: null,
    loginSession: { user: { id: "user-1", email: "qa@example.com" }, active_workspace_id: null, workspaces: [] },
  });
  await page.goto("/");
  await typeIntoComposeInput(page, '[id="auth.email"]', "qa@example.com");
  await typeIntoComposeInput(page, '[id="auth.password"]', "Sample-password-123");
  await clickComposeTarget(page, page.locator('[id="auth.submit"]').last());
  await expect(page.locator('[id="workspace.screen"]')).toBeVisible();
  await typeIntoComposeInput(page, '[id="workspace.create-name"]', "", { replace: true });
  await clickComposeTarget(page, page.locator('[id="workspace.create"]').last());

  await expect(page.getByText("请输入不超过 255 个字符的名称。", { exact: true })).toBeVisible();
  await expect.poll(() => page.evaluate(() => window.localStorage.getItem("finance-tracker:diagnostics") ?? ""))
    .toContain("WORKSPACE\tVALIDATE_INPUT\tinvalid_workspace_name\t\tInputValidationFailure");
  const diagnosticLog = await page.evaluate(() => window.localStorage.getItem("finance-tracker:diagnostics") ?? "");
  expect(diagnosticLog).not.toContain("qa@example.com");
  expect(diagnosticLog).not.toContain("Sample-password-123");
});

test("viewer 登录遇到不可访问的 URL 工作区后自动返回当前工作区", async ({ page }, info) => {
  const viewerSession = {
    user: { id: "user-1", email: "viewer@example.com" },
    active_workspace_id: "workspace-1",
    workspaces: [{ id: "workspace-1", name: "家庭账本", role: "viewer" as const }],
  };
  const fixture = await installComposeApiFixtures(page, {
    seedToken: false,
    initialSession: null,
    loginSession: {
      ...viewerSession,
      active_workspace_id: "previous",
      workspaces: [{ id: "previous", name: "原账本", role: "viewer" }],
    },
    inaccessibleWorkspaceIds: ["workspace-created"],
  });
  await page.route("**/auth/workspaces/workspace-created/select", async route => {
    fixture.state.session = viewerSession;
    await route.fallback();
  });
  const ledgerWorkspaces: Array<string | undefined> = [];
  page.on("request", request => {
    if (new URL(request.url()).pathname.startsWith("/api/v1/cash-ledger/")) {
      ledgerWorkspaces.push(request.headers()["x-ft-workspace-id"]);
    }
  });
  await page.goto("/w/workspace-created/");
  await typeIntoComposeInput(page, '[id="auth.email"]', "viewer@example.com");
  await typeIntoComposeInput(page, '[id="auth.password"]', "Sample-password-123");
  await clickComposeTarget(page, page.locator('[id="auth.submit"]').last());

  await expect(page.locator('[id="ledger.screen"]').last()).toBeVisible();
  await expect(page).toHaveURL(/\/w\/workspace-1\/$/);
  await expect(page.locator('[id="ledger.add"]')).toHaveCount(0);
  await expect(page.locator('[id="record.screen"]')).toHaveCount(0);
  expect(fixture.calls.some((call) => call.method === "POST" && call.path === "/api/v1/cash-records")).toBe(false);
  await expect.poll(() => fixture.calls.map(call => call.path)).toEqual(expect.arrayContaining([
    "/api/v1/cash-ledger/catalog", "/api/v1/cash-ledger/page",
  ]));
  const paths = fixture.calls.map(call => call.path);
  const denied = paths.indexOf("/api/v1/auth/workspaces/workspace-created/select");
  const refreshed = paths.indexOf("/api/v1/auth/session", denied + 1);
  expect(denied).toBeGreaterThanOrEqual(0);
  expect(refreshed).toBeGreaterThan(denied);
  expect(paths.findIndex(path => path.startsWith("/api/v1/cash-ledger/"))).toBeGreaterThan(refreshed);
  expect([...new Set(ledgerWorkspaces)]).toEqual(["workspace-1"]);
  await page.screenshot({ path: info.outputPath("restored-workspace.png") });
  await page.goto("/w/workspace-1/cash-import");
  await expect(page.getByText("当前账户无权访问此工作区。", { exact: true }).first()).toBeVisible();
  await expect(page.locator('[id="import.choose-file"]')).toHaveCount(0);
  expect(fixture.calls.filter((call) => call.path.endsWith("/select")).map((call) => call.path)).toEqual([
    "/api/v1/auth/workspaces/workspace-created/select",
  ]);
});

test("Compose 访问页在目标窗口宽度无横向溢出", async ({ page }) => {
  await page.goto("/");
  await expect(page.locator('[id="auth.email"]')).toHaveCount(1);

  for (const width of [320, 375, 390, 414, 768, 1440]) {
    await page.setViewportSize({ width, height: width >= 1024 ? 1000 : 844 });
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  }
});
