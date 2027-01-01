import { expect, test } from "@playwright/test";
import { clickComposeTarget, openCashLedger, stableComposeBounds } from "./compose-fixtures";

for (const width of [320, 390, 1280]) {
  test(`单币种月汇总按收支分组显示 ${width}`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const [income, expense] = width === 320 ? ["12345678901.23", "9876543210.98"] : ["12000", "88"];
    await openCashLedger(page, [
      { occurred_at: "2026-09-24T02:30:00Z", amount: income, currency: "CNY", counterparty: "工资", note: "", record_type: "income" },
      { occurred_at: "2026-09-23T02:30:00Z", amount: "-" + expense, currency: "CNY", counterparty: "消费", note: "", record_type: "consumption" },
    ]);
    const header = page.locator('[id="ledger.summary"]:visible').first();
    const bounds = await stableComposeBounds(page, header);
    await expect(header.getByText("币种", { exact: true })).toHaveCount(0);
    const parts = await Promise.all(["CNY", "收入", "+" + income, "支出", "-" + expense].map(async value => {
      const box = (await header.getByText(value, { exact: true }).boundingBox())!;
      expect(box.x + box.width).toBeLessThanOrEqual(bounds.x + bounds.width + 1);
      expect(box.y + box.height).toBeLessThanOrEqual(bounds.y + bounds.height + 1);
      return box;
    }));
    for (let i = 1; i < parts.length; i++) {
      const a = parts[i - 1], b = parts[i];
      if (width === 320 && i === 3) {
        expect(b.y).toBeGreaterThanOrEqual(a.y + a.height);
      } else {
        expect(a.x + a.width).toBeLessThanOrEqual(b.x);
        expect(Math.abs(a.y + a.height / 2 - b.y - b.height / 2)).toBeLessThan(3);
      }
    }
  });
}

for (const width of [390, 768, 1440]) {
  test(`month summary keeps each currency horizontal at ${width}`, async ({ page }) => {
    await page.setViewportSize({ width, height: 900 });
    const currencies = [
      { currency: "CNY", income: "12000", expense: "3511.5" },
      { currency: "HKD", income: "800", expense: "88" },
      { currency: "USD", income: "1500", expense: "47.99" },
    ];
    await openCashLedger(page, currencies.flatMap(({ currency, income, expense }) => [
      { occurred_at: "2026-09-24T02:30:00Z", amount: income, currency, counterparty: "收入", note: "工资", record_type: "income" },
      { occurred_at: "2026-09-24T02:30:00Z", amount: "-" + expense, currency, counterparty: "支出", note: "消费", record_type: "consumption" },
    ]));
    const header = page.locator('[id="ledger.summary"]:visible').first();
    await expect(header).toBeVisible();
    const bounds = await header.boundingBox();
    const month = await header.getByText(/^2026年\d+月$/).boundingBox();
    if (!bounds || !month) throw new Error('Missing month header');
    for (const title of ["币种", "收入", "支出"]) {
      await expect(header.getByText(title, { exact: true })).toHaveCount(1);
    }
    const incomeTitle = await header.getByText("收入", { exact: true }).boundingBox();
    const expenseTitle = await header.getByText("支出", { exact: true }).boundingBox();
    if (!incomeTitle || !expenseTitle) throw new Error("Missing amount columns");
    let previousCurrencyBottom = -Infinity;
    for (const value of currencies) {
      const currency = await header.getByText(value.currency, { exact: true }).boundingBox();
      const income = await header.getByText(`+${value.income}`, { exact: true }).boundingBox();
      const expense = await header.getByText(`-${value.expense}`, { exact: true }).boundingBox();
      if (!currency || !income || !expense) throw new Error('Missing currency summary');
      const center = (box: { y: number; height: number }) => box.y + box.height / 2;
      expect(Math.abs(center(currency) - center(income))).toBeLessThan(3);
      expect(Math.abs(center(income) - center(expense))).toBeLessThan(3);
      expect(currency.x + currency.width).toBeLessThanOrEqual(income.x + 1);
      expect(income.x + income.width).toBeLessThanOrEqual(expense.x + 1);
      expect(income.x + income.width).toBeCloseTo(incomeTitle.x + incomeTitle.width, 0);
      expect(expense.x + expense.width).toBeCloseTo(expenseTitle.x + expenseTitle.width, 0);
      expect(Math.abs(expense.x + expense.width - (bounds.x + bounds.width))).toBeLessThan(2);
      expect(currency.y).toBeGreaterThanOrEqual(previousCurrencyBottom);
      previousCurrencyBottom = currency.y + currency.height;
      if (width === 390) expect(currency.y).toBeGreaterThanOrEqual(month.y + month.height);
      else expect(month.x + month.width).toBeLessThan(currency.x);
    }
    expect(Math.abs(month.x - bounds.x)).toBeLessThan(2);
    if (width !== 390) {
      expect(month.y).toBeGreaterThan(bounds.y);
      expect(month.y + month.height).toBeLessThan(bounds.y + bounds.height);
    }
  });
}

for (const width of [390, 1280]) {
  test(`月末滚动和回滑时固定区让出下一组标题 ${width}`, async ({ page }) => {
    await page.setViewportSize({ width, height: 700 });
    await openCashLedger(page, Array.from({ length: 15 }, (_, i) => ({
      occurred_at: i < 2 ? "2026-10-24T02:30:00Z" : "2026-09-24T02:30:00Z",
      amount: "-10", currency: "CNY", counterparty: `店铺 ${i}`, note: "", record_type: "consumption",
    })));
    const byId = (id: string) => page.locator(`[id="${id}"]:visible`).first();
    const viewport = byId("ledger.list");
    if (width === 390) {
      await stableComposeBounds(page, viewport);
      await page.mouse.move(width / 2, 500);
      await page.mouse.wheel(0, 135);
      await expect(byId("ledger.more-filters")).not.toBeInViewport();
    }
    const list = await stableComposeBounds(page, viewport);
    const october = (await byId("ledger.month-header-2026-10").boundingBox())!;
    const september = byId("ledger.month-header-2026-09");
    const next = (await september.boundingBox())!;
    const sticky = byId("ledger.sticky-summary");
    await page.mouse.move(width / 2, list.y + 100);
    for (const delta of [Math.round(next.y - list.y - october.height * 0.65), 12, -10]) {
      const before = (await september.boundingBox())!;
      await page.mouse.wheel(0, delta);
      if (width === 390 && delta < 0) {
        // 短距离回滑先展开部分筛选区，松手后吸附回原位。
        await expect.poll(async () => (await viewport.boundingBox())!.y).toBe(list.y);
      } else {
        await expect.poll(async () => {
          const after = (await september.boundingBox())!;
          return Math.abs(after.y - before.y + delta);
        }).toBeLessThanOrEqual(2);
      }
      await expect.poll(async () => {
        const pinned = await sticky.boundingBox();
        const incoming = await september.boundingBox();
        const top = (await viewport.boundingBox())!.y;
        return pinned && incoming && incoming.y > top && incoming.y < top + october.height &&
          Math.abs(incoming.y - pinned.y - pinned.height - 12) <= 1;
      }).toBe(true);
      await expect(sticky).toContainText("2026年10月");
    }
    await page.mouse.wheel(0, Math.round(october.height));
    await expect(sticky).toContainText("2026年9月");
  });
}

test("横屏固定展开导航时仍可核对月份、首行合计和流水", async ({ page }) => {
  await page.setViewportSize({ width: 600, height: 320 });
  await page.route("**/cash-ledger/page", async route => {
    const response = await route.fetch();
    await route.fulfill({ response, json: { ...await response.json(), pending_item_count: 9 } });
  });
  await openCashLedger(page, Array.from({ length: 12 }, (_, i) => ({
    occurred_at: "2026-10-24T02:30:00Z",
    amount: "-10", currency: "CNY", counterparty: `店铺 ${i}`, note: "", record_type: "consumption",
  })));
  const collapse = page.getByRole("button", { name: "收起导航" });
  const list = page.locator('[id="ledger.list"]');
  await expect(page.locator('[id="ledger.filter.pending"]')).toBeVisible();
  await page.mouse.move(32, 40);
  await clickComposeTarget(page, collapse);
  await clickComposeTarget(page, page.getByRole("button", { name: "展开导航" }));
  await page.mouse.move(535, 305);
  await expect(collapse).toBeVisible();
  await expect.poll(async () => (await list.boundingBox())?.x ?? 0).toBeGreaterThan(230);
  await page.mouse.wheel(0, 300);
  const sticky = page.locator('[id="ledger.sticky-summary"]');
  await expect(sticky).toContainText("2026年10月");
  for (const label of ["CNY", "-120"]) {
    await expect.poll(async () =>
      (await sticky.getByText(label, { exact: true }).boundingBox())?.height ?? 0,
    ).toBeGreaterThanOrEqual(15);
  }
  const bounds = (await list.boundingBox())!;
  const pinned = (await sticky.boundingBox())!;
  expect(bounds.height - pinned.height).toBeGreaterThanOrEqual(52);
});

test.describe("触摸滚动", () => {
  test.use({ hasTouch: true });
  for (const width of [390, 1280]) {
    test(`流水上滑和反向滚动按窗口收放筛选区 ${width}`, async ({ page }) => {
      await page.setViewportSize({ width, height: 800 });
      await openCashLedger(page, Array.from({ length: 40 }, (_, i) => ({
        occurred_at: "2026-10-24T02:30:00Z", amount: "-10", currency: "CNY",
        counterparty: `商户 ${i}`, note: "", record_type: "consumption",
      })));
      const target = (id: string) => page.locator(`[id="ledger.${id}"]:visible`).first();
      const y = async (id: string) => Math.round((await target(id).boundingBox())!.y);
      await expect(target("summary")).toContainText("-400");
      await expect(target("more-filters")).toBeVisible();
      await stableComposeBounds(page, target("more-filters"));
      const start = Math.round((await stableComposeBounds(page, target("list"))).y);
      const toolbar = await y("add");
      const client = await page.context().newCDPSession(page);
      const swipe = async (from: number, to: number) => {
        const point = (y: number) => [{ x: width / 2, y }];
        await client.send("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: point(from) });
        for (let i = 1; i <= 18; i++) {
          await client.send("Input.dispatchTouchEvent", {
            type: "touchMove", touchPoints: point(from + (to - from) * i / 18),
          });
          await page.waitForTimeout(20);
        }
        await page.waitForTimeout(120);
        await client.send("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
      };
      let refreshes = 0;
      page.on("request", request => {
        if (request.url().endsWith("/cash-ledger/page") && request.postDataJSON()?.start_index === 0) refreshes++;
      });
      if (width === 390) {
        await swipe(600, 480);
        await expect.poll(() => y("list")).toBeLessThan(start - 90);
        await swipe(300, 480);
        await expect.poll(() => y("list")).toBe(start);
        expect(refreshes).toBe(0);
        await swipe(300, 610);
        await expect.poll(() => refreshes).toBeGreaterThan(0);
        await expect(target("summary")).toContainText("-400");
        await stableComposeBounds(page, target("list"));
        refreshes = 0;
      }
      await swipe(710, 120);
      await expect(target("sticky-summary")).toBeVisible();
      if (width === 390) {
        await expect.poll(() => y("list")).toBeLessThan(start - 90);
        await expect(target("more-filters")).not.toBeInViewport();
      } else {
        expect(await y("list")).toBe(start);
      }
      expect(await y("add")).toBe(toolbar);
      await swipe(230, 420);
      await expect.poll(() => y("list")).toBe(start);
      await expect(target("more-filters")).toBeInViewport();
      await expect(target("sticky-summary")).toBeVisible();
      if (width === 390) {
        await clickComposeTarget(page, target("search"));
        await swipe(650, 270);
        await expect(target("more-filters")).not.toBeInViewport();
        for (let i = 0; i < 4; i++) await page.keyboard.press("Tab");
        await expect(target("more-filters")).toBeInViewport();
      }
      expect(refreshes).toBe(0);
      await client.detach();
    });
  }
});
