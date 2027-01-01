import { test, expect, type Page, type Locator } from '@playwright/test';
import { mkdir, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { composeTargetBounds, activeSession, installComposeApiFixtures, typeIntoComposeInput, captureBrowserDiagnostics, clickStableComposeTarget, stableComposeBounds } from './compose-fixtures';

const root = '/w/workspace-1';
const id = (page: Page, value: string) => page.locator(`[id="${value}"]`).last();
const evidence = path.resolve('..', 'local-evidence', 'unify-management-settings');

const backgroundPixel = (page: Page) => page.screenshot({ clip: { x: page.viewportSize()!.width - 40, y: 16, width: 24, height: 24 } });
const markerClip = (box: { x: number; y: number; height: number }) => ({
  x: Math.round(box.x) - 2, y: Math.round(box.y + (box.height - 24) / 2) + 2, width: 1, height: 20,
});

async function click(page: Page, target: Locator) {
  await expect(target).toBeVisible();
  const box = await target.boundingBox();
  if (!box) throw new Error('Missing Compose target geometry');
  await page.mouse.click(box.x + box.width / 2, box.y + box.height / 2);
  await page.waitForTimeout(100);
}

async function directoryMarker(page: Page, key: string) {
  const box = (await composeTargetBounds(page, id(page, `management.directory.item.${key}`)));
  return page.screenshot({ clip: markerClip(box) });
}

async function openDirectory(page: Page) {
  const trigger = id(page, 'management.directory.open');
  if (await trigger.isVisible().catch(() => false)) await click(page, trigger);
  else {
    // Compose Web may retain a disposed Dialog semantics mirror after Escape.
    // Exercise the visibly rendered Toolbar action, as in the existing import QA.
    await page.mouse.click(page.viewportSize()!.width - 28, 28);
  }
  await expect(id(page, 'management.directory.dialog')).toBeVisible();
}

async function openEditor(page: Page, category: string) {
  for (let n = 0; n < 3; n++) {
    await click(page, id(page, `cash-category.edit.${category}`));
    try {
      await expect(id(page, 'cash-category.editor')).toBeVisible({ timeout: 1_500 });
      return;
    } catch {
      if (!(await id(page, `cash-category.edit.${category}`).isVisible().catch(() => false))) {
        await expect(id(page, 'cash-category.editor')).toBeVisible();
        return;
      }
    }
  }
  await expect(id(page, 'cash-category.editor')).toBeVisible();
}

async function section(page: Page, key: string) {
  if (page.viewportSize()!.width < 600) {
    await openDirectory(page);
    await expect(id(page, 'management.directory.dialog')).toBeVisible();
  }
  await clickStableComposeTarget(page, id(page, `management.directory.item.${key}`));
  if (page.viewportSize()!.width >= 600) await expect(id(page, 'management.directory.dialog')).toHaveCount(0);
  const target = id(page, `management.section.${key}`);
  await expect.poll(async () => {
    const box = await target.boundingBox();
    return box && box.width > 0 && box.height > 0 && box.y >= 0 && box.y < 120;
  }, { message: `管理分组 ${key} 应显示在窗口上方` }).toBe(true);
}

test('管理共用目录在三类窗口定位分组，手机使用底部目录', async ({ page }) => {
  test.setTimeout(120_000);
  const diagnostics = captureBrowserDiagnostics(page);
  await installComposeApiFixtures(page);
  await mkdir(evidence, { recursive: true });
  for (const width of [390, 768, 1440]) {
    await page.setViewportSize({ width, height: 900 });
    await page.goto(`${root}/workspace-management`);
    await expect(id(page, 'workspace-management.name')).toBeVisible();
    await expect(id(page, 'destination.top-bar-title')).toHaveText('管理');
    await expect(id(page, 'navigation-item-cash-categories')).toHaveCount(0);
    await page.screenshot({ path: path.join(evidence, `compose-management-${width}.png`) });
    if (width === 390) {
      await openDirectory(page);
      await expect(id(page, 'management.directory.dialog')).toBeInViewport();
      await page.waitForTimeout(450);
      const box = await id(page, 'management.directory.dialog').boundingBox();
      expect(box?.x).toBeCloseTo(0, 0);
      expect(box?.width).toBeCloseTo(width, 0);
      expect(box!.y).toBeGreaterThan(40);
      expect(box!.height + box!.y).toBeCloseTo(900, 0);
      await page.screenshot({ path: path.join(evidence, `compose-directory-${width}.png`) });
      await page.waitForTimeout(350);
      const categories = (await composeTargetBounds(page, id(page, 'management.directory.item.categories')));
      const workspace = (await composeTargetBounds(page, id(page, 'management.directory.item.workspace')));
      const marker = markerClip;
      const selected = await page.screenshot({ clip: marker(workspace) });
      await click(page, id(page, 'management.directory.item.categories'));
      await page.waitForTimeout(350);
      await expect(id(page, 'management.directory.dialog')).toHaveCount(0);
      await expect(id(page, 'management.section.categories')).toBeInViewport();
      await page.screenshot({ path: path.join(evidence, 'p1-category.png') });
      await clickStableComposeTarget(page, id(page, 'cash-category.search'));
      await expect.poll(() => page.evaluate(() => {
        let active = document.activeElement;
        while (active?.shadowRoot?.activeElement) active = active.shadowRoot.activeElement;
        return (active instanceof HTMLInputElement || active instanceof HTMLTextAreaElement)
          && active.classList.contains('compose-backing-field') && active.value === '';
      })).toBe(true);
      await page.screenshot({ path: path.join(evidence, `compose-categories-${width}.png`) });
      await openDirectory(page);
      await stableComposeBounds(page, id(page, 'management.directory.item.categories'));
      await page.screenshot({ path: path.join(evidence, 'compose-directory-selected-390.png') });
      await expect.poll(async () => (await page.screenshot({ clip: marker(categories) })).equals(selected),
        { intervals: [100], timeout: 5_000 }).toBe(true);
      await page.keyboard.press('Escape');
    } else {
      await expect(id(page, 'management.directory')).toBeVisible();
      await page.waitForTimeout(350);
      const selected = await directoryMarker(page, 'workspace');
      await section(page, 'categories');
      expect((await directoryMarker(page, 'categories')).equals(selected)).toBe(true);
      await page.waitForTimeout(350);
      await page.screenshot({ path: path.join(evidence, `compose-categories-${width}.png`) });
      await section(page, 'danger');
      await expect(id(page, 'workspace.management.delete')).toBeVisible();
      await section(page, 'workspace');
    }
    await page.goto(`${root}/cash-categories`);
    await expect(id(page, 'cash-category.search')).toBeVisible();
    const background = await backgroundPixel(page);
    await openEditor(page, 'coffee');
    const editor = id(page, 'cash-category.editor');
    const box = (await composeTargetBounds(page, editor));
    if (width === 390) { expect(box.x).toBeCloseTo(0, 0); expect(box.width).toBeCloseTo(width, 0); }
    else { expect(box.width).toBeLessThanOrEqual(560); expect(box.height).toBeLessThan(900); }
    await page.waitForTimeout(350);
    await page.screenshot({ path: path.join(evidence, `compose-category-editor-${width}.png`) });
    await page.keyboard.press('Escape');
    await expect.poll(async () => (await backgroundPixel(page)).equals(background)).toBe(true);
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  }
  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
});

test('旧分类链接打开管理页，分类编辑保留搜索并调用原 API', async ({ page }) => {
  const api = await installComposeApiFixtures(page);
  await page.setViewportSize({ width: 768, height: 900 });
  await page.goto(`${root}/workspace-management`);
  await expect(id(page, 'workspace-management.name')).toBeVisible();
  const selected = await directoryMarker(page, 'workspace');
  await page.goto(`${root}/cash-categories`);
  await expect(id(page, 'destination.top-bar-title')).toHaveText('管理');
  await expect.poll(async () => (await directoryMarker(page, 'categories')).equals(selected)).toBe(true);
  await expect(id(page, 'cash-category.search')).toBeVisible();
  await typeIntoComposeInput(page, '[id="cash-category.search"]', '餐饮');
  await expect(id(page, 'cash-category.search')).toContainText('餐饮');
  await page.keyboard.press('Tab');
  await page.waitForTimeout(350);
  const searchBox = (await composeTargetBounds(page, id(page, 'cash-category.search')));
  const searchClip = { x: searchBox.x + 16, y: searchBox.y + 18, width: 120, height: 22 };
  const searchBefore = await page.screenshot({ clip: searchClip });
  const background = await backgroundPixel(page);
  await openEditor(page, 'coffee');
  await typeIntoComposeInput(page, '[id="cash-category.name"]', '工作餐', { replace: true });
  await click(page, id(page, 'cash-category.save'));
  await expect.poll(async () => (await backgroundPixel(page)).equals(background)).toBe(true);
  await expect.poll(() => api.calls.some(c => c.method === 'PATCH' && c.path === '/api/v1/cash-categories/coffee')).toBe(true);
  expect((await page.screenshot({ clip: searchClip })).equals(searchBefore)).toBe(true);
  await page.screenshot({ path: path.join(evidence, 'compose-category-saved-search-768.png') });
  await page.goto(`${root}/`); await page.goBack();
  await expect(id(page, 'destination.top-bar-title')).toHaveText('管理');
  await expect(id(page, 'cash-category.search')).toBeVisible();
});

for (const role of ['editor', 'viewer'] as const) {
  test(`管理角色 ${role} 保持分组权限`, async ({ page }) => {
    await installComposeApiFixtures(page, { initialSession: { ...activeSession, workspaces: [{ ...activeSession.workspaces[0], role }] } });
    await page.goto(`${root}/cash-categories`);
    await expect(id(page, 'cash-category.search')).toBeVisible();
    await expect(id(page, 'management.section.danger')).toHaveCount(0);
    await expect(id(page, 'management.directory.item.danger')).toHaveCount(0);
    if (role === 'viewer') {
      await click(page, id(page, 'cash-category.edit.coffee'));
      await expect(id(page, 'cash-category.editor')).toHaveCount(0);
    }
    else {
      await expect(id(page, 'cash-category.edit.coffee')).toBeEnabled();
      await openEditor(page, 'coffee');
      await expect(id(page, 'cash-category.editor')).toBeVisible();
    }
  });
}

test('管理分类空状态不阻断工作区', async ({ page }) => {
  const { state } = await installComposeApiFixtures(page);
  state.categoryItems = [];
  await page.setViewportSize({ width: 768, height: 900 });
  await page.goto(`${root}/cash-categories`);
  await expect(id(page, 'cash-categories.screen')).toContainText('还没有分类');
  await expect(id(page, 'cash-category-create')).toBeEnabled();
  await section(page, 'workspace');
  await expect(id(page, 'workspace-management.name')).toBeEnabled();
  await page.screenshot({ path: path.join(evidence, 'compose-category-empty-768.png') });
});

test('管理目录随手动滚动高亮，工作区失败不阻断分类', async ({ page }) => {
  await installComposeApiFixtures(page);
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.goto(`${root}/workspace-management`);
  await expect(id(page, 'workspace-management.name')).toBeVisible();
  const selected = await directoryMarker(page, 'workspace');
  await page.mouse.move(650, 650);
  await page.mouse.wheel(0, 1200);
  await expect.poll(async () => (await directoryMarker(page, 'workspace')).equals(selected)).toBe(false);
  await page.mouse.wheel(0, -5000);
  await expect.poll(async () => (await directoryMarker(page, 'workspace')).equals(selected)).toBe(true);
  await page.route('**/api/v1/auth/members', route => route.fulfill({ status: 503, contentType: 'application/json', body: JSON.stringify({ error: { code: 'network_unavailable' } }) }));
  await page.goto(`${root}/cash-categories`);
  await expect(id(page, 'cash-category.search')).toBeVisible();
  await openEditor(page, 'coffee');
  await expect(id(page, 'cash-category.name')).toBeVisible();
});

test('分类保存失败保留当前任务，保存中阻止退出和重复提交', async ({ page }) => {
  const api = await installComposeApiFixtures(page);
  await page.setViewportSize({ width: 768, height: 900 });
  let release!: () => void;
  let saving = 0;
  const gate = new Promise<void>(resolve => { release = resolve; });
  await page.route('**/api/v1/cash-categories/coffee', async route => {
    if (route.request().method() !== 'PATCH') return route.fallback();
    saving++;
    await gate;
    await route.fulfill({ status: 503, contentType: 'application/json', body: JSON.stringify({ error: { code: 'network_unavailable' } }) });
  });
  try {
    await page.goto(`${root}/cash-categories`);
    await expect(id(page, 'cash-category.search')).toBeVisible();
    await openEditor(page, 'coffee');
    await typeIntoComposeInput(page, '[id="cash-category.name"]', '未保存分类', { replace: true });
    await click(page, id(page, 'cash-category.save'));
    await expect.poll(() => saving).toBe(1);
    await click(page, id(page, 'cash-category.editor.close'));
    await page.keyboard.press('Escape');
    await expect(id(page, 'cash-category.editor')).toBeVisible();
    await click(page, id(page, 'cash-category.save'));
    expect(saving).toBe(1);
    release();
    await expect(id(page, 'cash-category.editor')).toContainText('网络异常');
    await expect(id(page, 'cash-category.name')).toContainText('未保存分类');
    await page.screenshot({ path: path.join(evidence, 'compose-category-save-error-768.png') });
    expect(api.calls.filter(call => call.method === 'PATCH')).toHaveLength(0);
  } finally { release(); }
});

test('管理分类空状态之外的加载过程与旧规格小屏边界', async ({ page }) => {
  await installComposeApiFixtures(page);
  for (const width of [320, 375, 414]) {
    await page.setViewportSize({ width, height: 900 });
    await page.goto(`${root}/workspace-management`);
    const field = await stableComposeBounds(page, id(page, 'workspace-management.name'));
    expect(field.x).toBeGreaterThanOrEqual(0);
    expect(field.x + field.width).toBeLessThanOrEqual(width);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  }
});

test('管理局部操作遵循表单布局，三种窗口保持文字与分组层级', async ({ page }) => {
  await installComposeApiFixtures(page);
  for (const width of [390, 768, 1440]) {
    await page.setViewportSize({ width, height: 900 });
    await page.goto(`${root}/workspace-management`);
    const [name, save] = await Promise.all([
      stableComposeBounds(page, id(page, 'workspace-management.name')),
      stableComposeBounds(page, id(page, 'management.save-name')),
    ]);
    if (width < 600) expect(save.y).toBeGreaterThanOrEqual(name.y + name.height);
    else {
      expect(save.x).toBeGreaterThanOrEqual(name.x + name.width);
      expect(save.y + save.height / 2).toBeGreaterThanOrEqual(name.y);
      expect(save.y + save.height / 2).toBeLessThanOrEqual(name.y + name.height);
    }
    await page.screenshot({ path: path.join(evidence, `typography-management-${width}.png`) });
    await page.mouse.move(width < 600 ? width / 2 : 300, 500);
    await page.mouse.wheel(0, 650);
    await expect.poll(async () => (await id(page, 'workspace.management.invite').boundingBox())?.width ?? 0).toBeGreaterThan(0);
    const invite = (await composeTargetBounds(page, id(page, 'workspace.management.invite')));
    expect(invite.width).toBeLessThan(300);
  }
});

test('管理两级目录保持归属、父级定位与二级缩进', async ({ page }) => {
  test.setTimeout(90_000);
  await installComposeApiFixtures(page);
  await mkdir(evidence, { recursive: true });
  for (const width of [390, 768, 1440]) {
    await page.setViewportSize({ width, height: 900 });
    await page.goto(`${root}/workspace-management`);
    await expect(id(page, 'workspace-management.name')).toBeVisible();
    await expect(id(page, 'management.group.workspace')).toHaveText('工作区资料');
    if (width === 390) await openDirectory(page);
    await page.waitForTimeout(350);
    const box = async (key: string) => (await composeTargetBounds(page, id(page, key)));
    const workspace = await box('management.directory.group.workspace');
    const basic = await box('management.directory.item.workspace');
    const danger = await box('management.directory.item.danger');
    const access = await box('management.directory.group.access');
    const members = await box('management.directory.item.members');
    const invitations = await box('management.directory.item.invitations');
    const cash = await box('management.directory.group.cash-ledger');
    const personal = await box('management.directory.item.personal');
    const categories = await box('management.directory.item.categories');
    expect(basic.x).toBeGreaterThan(workspace.x);
    expect(members.x).toBeGreaterThan(access.x);
    expect(categories.x).toBeGreaterThan(cash.x);
    expect(workspace.y).toBeLessThan(basic.y);
    expect(basic.y).toBeLessThan(danger.y);
    expect(danger.y).toBeLessThan(access.y);
    expect(access.y).toBeLessThan(members.y);
    expect(members.y).toBeLessThan(invitations.y);
    expect(invitations.y).toBeLessThan(cash.y);
    expect(cash.y).toBeLessThan(personal.y);
    expect(personal.y).toBeLessThan(categories.y);
    expect(personal.x).toBe(categories.x);
    await expect(id(page, 'management.directory.item.workspace')).toHaveText('基本信息');
    await expect(page.locator('[id^="management.directory.group."]')).toHaveCount(3);
    const selected = await directoryMarker(page, 'workspace');
    await writeFile(path.join(evidence, `hierarchy-marker-baseline-${width}.png`), selected);
    await page.screenshot({ path: path.join(evidence, `hierarchy-directory-${width}.png`) });
    await clickStableComposeTarget(page, id(page, 'management.directory.group.access'));
    if (width === 390) {
      await expect(id(page, 'management.directory.dialog')).toHaveCount(0);
      await expect(id(page, 'management.section.members')).toBeInViewport();
      await page.waitForTimeout(350);
      const memberMenuRegion = { x: 20, y: 450, width: 340, height: 100 };
      const beforeMemberMenu = await page.screenshot({ clip: memberMenuRegion });
      await clickStableComposeTarget(page, id(page, 'workspace-management.member-role'));
      const memberRoles = id(page, 'choice-overlay-menu');
      await expect(memberRoles).toBeVisible();
      await expect(memberRoles).toContainText('可编辑');
      await expect(memberRoles).toContainText('仅可查看');
      await page.keyboard.press('Escape');
      await expect.poll(async () => (await page.screenshot({ clip: memberMenuRegion })).equals(beforeMemberMenu)).toBe(true);
      await page.screenshot({ path: path.join(evidence, `hierarchy-access-${width}.png`) });
      await page.mouse.click(width - 28, 28);
      await page.waitForTimeout(200);
      await page.screenshot({ path: path.join(evidence, 'hierarchy-directory-reopened-390.png') });
      const membersMarker = () => page.screenshot({ clip: markerClip(members) });
      await writeFile(path.join(evidence, 'hierarchy-marker-members-390.png'), await membersMarker());
      await expect.poll(async () => (await membersMarker()).equals(selected)).toBe(true);
      await page.keyboard.press('Escape');
    } else {
      await expect.poll(async () => (await id(page, 'management.section.members').boundingBox())?.y).toBeLessThan(120);
      await expect.poll(async () => (await directoryMarker(page, 'members')).equals(selected)).toBe(true);
      await page.screenshot({ path: path.join(evidence, `hierarchy-access-${width}.png`) });
      await section(page, 'danger');
      await section(page, 'categories');
      await click(page, id(page, 'management.directory.group.workspace'));
      await expect.poll(async () => (await id(page, 'management.group.workspace').boundingBox())?.y).toBeLessThan(120);
    }
  }
});

test('管理页复制与改名使用短暂反馈，创建邀请直接显示链接', async ({ page }) => {
  const diagnostics = captureBrowserDiagnostics(page);
  await page.addInitScript(() => {
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText: (value: string) => value === 'workspace-1' ? Promise.resolve() : Promise.reject(new Error('clipboard denied')) },
    });
  });
  await installComposeApiFixtures(page);
  await page.goto(`${root}/workspace-management`);
  await expect(id(page, 'workspace-management.name')).toBeVisible();
  const copy = page.getByRole('button', { name: '复制工作区 ID' });
  await click(page, copy);
  const notice = id(page, 'workspace-management.snackbar');
  await expect(notice.getByText('已复制。')).toBeVisible();
  await click(page, copy);
  await expect(notice.getByText('已复制。')).toHaveCount(1);
  await expect(notice.getByText('已复制。')).toHaveCount(0, { timeout: 8_000 });
  await page.evaluate(() => Object.defineProperty(navigator, 'clipboard', { value: undefined, configurable: true }));
  await click(page, copy);
  await expect(notice.getByText(/复制失败/)).toBeVisible();
  await typeIntoComposeInput(page, '[id="workspace-management.name"]', '测试工作区', { replace: true });
  await click(page, id(page, 'management.save-name'));
  await expect(notice.getByText('已保存。')).toBeVisible();
  await expect(notice.getByText('已保存。')).toHaveCount(0, { timeout: 8_000 });
  await page.mouse.move(180, 550);
  await page.mouse.wheel(0, 650);
  await clickStableComposeTarget(page, id(page, 'workspace.management.invite'));
  await expect(id(page, 'workspace-management.invite-link')).toBeVisible();
  await expect(page.getByText('链接已生成。')).toHaveCount(0);
  await page.evaluate(() => Object.defineProperty(navigator, 'clipboard', {
    value: { writeText: () => Promise.reject(new Error('clipboard denied')) }, configurable: true,
  }));
  await click(page, id(page, 'workspace-management.copy-link'));
  await expect(notice.getByText(/复制失败/)).toBeVisible();
  await page.screenshot({ path: '/tmp/compose-snackbar-workspace-390.png' });
  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
  expect(diagnostics.staticHttpErrors).toEqual([]);
});

test('删除分类前临时读取失败在管理任务提示，删除请求尚未发出', async ({ page }) => {
  const diagnostics = captureBrowserDiagnostics(page);
  await page.setViewportSize({ width: 768, height: 900 });
  await installComposeApiFixtures(page);
  let impactRequests = 0;
  let deleteRequests = 0;
  await page.route('**/api/v1/cash-categories/**', async route => {
    if (route.request().method() === 'DELETE') {
      deleteRequests++;
    }
    if (route.request().url().includes('/deletion-impact') && ++impactRequests === 1) {
      await route.fulfill({ status: 503, json: { error: { code: 'network_unavailable' } } });
    } else {
      await route.fallback();
    }
  });
  await page.goto(`${root}/workspace-management`);
  await expect(id(page, 'workspace-management.name')).toBeVisible();
  await section(page, 'categories');
  const more = page.locator('[id^="cash-category.more."]').last();
  await expect(more).toBeVisible();
  const moreBounds = (await composeTargetBounds(page, more));
  const footer = () => page.screenshot({ clip: { x: 120, y: 842, width: 400, height: 50 } });
  const beforeNotice = await footer();
  await click(page, more);
  const deleteItem = page.getByRole('button', { name: '删除', exact: true }).last();
  await expect(deleteItem).toBeVisible();
  const deleteBounds = (await composeTargetBounds(page, deleteItem));
  await click(page, deleteItem);
  await expect.poll(() => impactRequests).toBe(1);
  // A dismissed Web popup can keep its semantics mirror while the page draws the Snackbar.
  await expect.poll(async () => (await footer()).equals(beforeNotice)).toBe(false);
  await page.screenshot({ path: '/tmp/compose-snackbar-delete-impact-768.png' });
  await expect(id(page, 'cash-category.delete-error-dialog')).toHaveCount(0);
  expect(deleteRequests).toBe(0);
  await page.mouse.click(moreBounds.x + moreBounds.width / 2, moreBounds.y + moreBounds.height / 2);
  // Wait for the fresh canvas popup to open before reusing its confirmed item geometry.
  await page.waitForTimeout(250);
  await expect(deleteItem).toBeVisible();
  await page.mouse.click(deleteBounds.x + deleteBounds.width / 2, deleteBounds.y + deleteBounds.height / 2);
  await expect.poll(() => impactRequests).toBe(2);
  await expect(id(page, 'cash-category.delete.dialog')).toBeVisible();
  expect(deleteRequests).toBe(0);
  await diagnostics.settle();
  expect(diagnostics.consoleErrors).toEqual([]);
  expect(diagnostics.failedRequests).toEqual([]);
  expect(diagnostics.staticHttpErrors).toEqual([]);
  expect(diagnostics.expectedApiErrors).toEqual([expect.stringMatching(/^503 .*\/deletion-impact$/)]);
});

test('手机成员邮箱不与权限争宽，删除提示使用改名后已保存的全名', async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 800 });
  const { calls, state } = await installComposeApiFixtures(page);
  const emails = ['shared.long.name.workgroup.alpha@example.test', 'shared.long.name.workgroup.bravo@example.test'];
  await page.route(/\/api\/v1\/auth\/members(?:\?.*)?$/, route => route.fulfill({ json: {
    workspace: { id: 'workspace-1', name: state.workspaceName },
    members: [
      { user_id: 'owner-id', email: 'owner@example.com', role: 'admin', is_self: true, created_at: '2026-12-01T12:00:00' },
      ...emails.map((email, index) => ({
        user_id: `member-${index}`, email, role: 'editor', is_self: false, created_at: '2026-12-01T12:00:01',
      })),
    ],
  } }));
  await page.goto(`${root}/workspace-management`);
  await expect(id(page, 'workspace-management.name')).toBeVisible();
  await page.mouse.move(180, 500);
  await page.mouse.wheel(0, 390);
  await expect(page.getByText(emails[1], { exact: true })).toBeInViewport();
  for (const [index, email] of emails.entries()) {
    const identity = await stableComposeBounds(page, page.getByText(email, { exact: true }));
    const remove = await stableComposeBounds(page, id(page, `workspace-management.remove-member.member-${index}`));
    const role = await stableComposeBounds(page, page.locator('[id="workspace-management.member-role"]').nth(index));
    expect(identity.width).toBeGreaterThan(200);
    expect(identity.height).toBeGreaterThan(30);
    expect(role.y).toBeGreaterThanOrEqual(identity.y + identity.height);
    expect(remove.x).toBeGreaterThanOrEqual(role.x + role.width);
  }
  await page.mouse.wheel(0, -800);
  await expect(id(page, 'workspace-management.name')).toBeInViewport();
  const name = '共同生活账本';
  await typeIntoComposeInput(page, '[id="workspace-management.name"]', name, { replace: true });
  await click(page, id(page, 'management.save-name'));
  await expect(page.getByText('已保存。')).toBeVisible();
  await clickStableComposeTarget(page, id(page, 'workspace.management.delete'));
  await expect(page.getByRole('heading').filter({ hasText: `删除“${name}”？` })).toBeVisible();
  const field = id(page, 'workspace.management.delete-name');
  const label = `输入“${name}”以确认`;
  await expect(field).toHaveAttribute('aria-label', label);
  const confirm = id(page, 'workspace.management.delete-confirm');
  await expect(confirm).toBeDisabled();
  // 比较输入框中段，避开描边和光标。空框聚焦后标签必须移到上边框。
  const fieldInterior = async () => {
    const box = await stableComposeBounds(page, field);
    return page.screenshot({ clip: {
      x: Math.round(box.x + 32), y: Math.round(box.y + box.height / 2 - 5),
      width: Math.floor(box.width - 56), height: 14,
    } });
  };
  const resting = await fieldInterior();
  await clickStableComposeTarget(page, field);
  await expect.poll(fieldInterior).not.toEqual(resting);
  await expect(field).toHaveAttribute('aria-label', label);
  await typeIntoComposeInput(page, '[id="workspace.management.delete-name"]', '家庭账本');
  await expect(confirm).toBeDisabled();
  await typeIntoComposeInput(page, '[id="workspace.management.delete-name"]', name, { replace: true });
  await expect(confirm).toBeEnabled();
  await expect(field).toHaveAttribute('aria-label', label);
  await typeIntoComposeInput(page, '[id="workspace.management.delete-name"]', '', { replace: true });
  await expect(confirm).toBeDisabled();
  await page.keyboard.press('Escape');
  await expect(id(page, 'workspace.management.delete-name')).toHaveCount(0);
  expect(calls.filter(c => c.method === 'DELETE')).toEqual([]);
});

test('可编辑成员能核对工作区名称和管理员权限', async ({ page }) => {
  await installComposeApiFixtures(page, { initialSession: {
    ...activeSession, workspaces: [{ id: 'workspace-1', name: '家庭账本', role: 'editor' }],
  } });
  await page.goto(`${root}/workspace-management`);
  await expect(id(page, 'workspace-management.name')).toHaveText('家庭账本');
  await expect(id(page, 'management.section.workspace')).toContainText('只有管理员能修改工作区名称和邀请成员');
  await expect(id(page, 'management.save-name')).toHaveCount(0);
  await openDirectory(page);
  await expect(id(page, 'management.directory.item.danger')).toHaveCount(0);
});
