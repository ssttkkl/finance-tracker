import { expect, test } from "@playwright/test";
import { captureBrowserDiagnostics, clickStableComposeTarget, typeIntoComposeInput } from "./compose-fixtures";

test("Compose 注册、刷新会话、退出和登录通过同源代理访问 Rust 服务", async ({ page, baseURL }) => {
  if (!baseURL) throw new Error("Playwright baseURL is required for the live demo check");
  const diagnostics = captureBrowserDiagnostics(page);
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
  expect((await login).status()).toBe(200);
  await expect(page.locator('[id="workspace.screen"]').last()).toBeVisible();
  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
  expect(diagnostics.staticHttpErrors).toEqual([]);
  expect(diagnostics.wasmContentTypes.length).toBeGreaterThan(0);
  expect(diagnostics.wasmContentTypes.every((value) => value.startsWith("application/wasm"))).toBe(true);
});
