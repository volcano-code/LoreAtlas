import { expect, test, type APIResponse, type BrowserContext, type Page } from '@playwright/test';
import { randomBytes } from 'node:crypto';

// Real accounts and service responses are used; no credentials or private plan
// snapshots may be captured in traces, screenshots, video or storageState.
test.use({ trace: 'off', screenshot: 'off', video: 'off' });

const WEB_URL = process.env.LOREATLAS_WEB_URL ?? 'http://127.0.0.1:3000';
const ORIGIN = new URL(WEB_URL).origin;
type Session = { csrfToken: string; user: { id: string } };
type Plan = { routeId: string; revision: string; targetWorkId: string; chineseOnly: boolean; status: string; totalSteps: number; completedCount: number; nextWorkId: string | null; blockers: { workId: string }[]; steps: { work: { id: string }; state: string }[] };
type Saved = { created: boolean; plan: { id: string; stale: boolean; plan: Plan } };

function matches(path: string, method = 'POST') {
  return (response: { url(): string; request(): { method(): string } }) => new URL(response.url()).pathname === path && response.request().method() === method;
}
async function safeRequest(operation: () => Promise<APIResponse>): Promise<APIResponse> {
  try { return await operation(); } catch { throw new Error('The reading-plan acceptance HTTP request did not complete.'); }
}
async function register(context: BrowserContext): Promise<Session> {
  const response = await safeRequest(() => context.request.post(`${WEB_URL}/api/v1/auth/register`, {
    data: { username: `m5ui_${randomBytes(8).toString('hex')}`, password: randomBytes(24).toString('base64url'), displayName: '路线验收' }, headers: { Origin: ORIGIN },
  }));
  expect(response.status()).toBe(201);
  const session = await response.json() as Session;
  expect(Boolean(session.user && session.csrfToken)).toBe(true);
  return session;
}
async function preview(page: Page, account = false) {
  const pending = page.waitForResponse(matches(`/api/v1/${account ? 'me/' : ''}reading-plans/preview`));
  await page.getByRole('button', { name: '预览阅读计划', exact: true }).click();
  const response = await pending;
  expect(response.status()).toBe(200);
  return { plan: await response.json() as Plan, sent: response.request().postDataJSON() as Record<string, unknown> };
}
async function save(page: Page) {
  const pending = page.waitForResponse(matches('/api/v1/me/reading-plans'));
  await page.getByRole('button', { name: '保存阅读计划', exact: true }).click();
  const response = await pending;
  expect(response.status()).toBe(200);
  return { saved: await response.json() as Saved, sent: response.request().postDataJSON() as Record<string, unknown> };
}

test('guest chooses a source-backed route and a strict target prefix without saving an account plan', async ({ page }) => {
  await page.goto('/routes');
  await page.getByLabel('世界背景', { exact: true }).selectOption('30k');
  const card = page.getByTestId('route-horus-opening');
  await expect(card).toBeVisible();
  await card.getByRole('link', { name: '查看路线', exact: true }).click();
  await page.getByLabel('希望读到哪一部？', { exact: true }).selectOption('false-gods');
  const { plan, sent } = await preview(page);
  expect(plan.steps.map(step => step.work.id)).toEqual(['horus-rising', 'false-gods']);
  expect(plan.targetWorkId).toBe('false-gods');
  expect(plan.totalSteps).toBe(2);
  expect(sent.completedWorkIds).toEqual([]);
  await expect(page.getByTestId('reading-plan-view').locator('.route-step')).toHaveCount(2);
  await expect(page.getByRole('link', { name: '登录后保存', exact: true })).toBeVisible();
  await page.locator('.route-sources summary').click();
  await expect(page.locator('.route-sources a').first()).toHaveAttribute('href', /^https:\/\//);
  await expect(page.locator('.route-order-note')).toContainText('出版社系列顺序');
});

test('mobile Chinese-only preview retains unavailable steps and respects the guest bookshelf', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto('/routes/eisenhorn-core');
  await page.getByRole('checkbox', { name: '未读步骤仅使用已核实中文译本', exact: true }).check();
  const first = await preview(page);
  expect(first.plan.status).toBe('blocked');
  expect(first.plan.nextWorkId).toBeNull();
  expect(first.plan.totalSteps).toBe(3);
  expect(first.plan.blockers.length).toBe(3);
  await expect(page.locator('.plan-blockers')).toBeVisible();
  await expect(page.locator('.route-step')).toHaveCount(3);
  await page.locator('.route-step[data-work-id="xenos"] select').selectOption('read');
  const second = await preview(page);
  expect(second.sent.completedWorkIds).toEqual(['xenos']);
  expect(second.plan.steps.map(step => step.work.id)).toEqual(['xenos', 'malleus', 'hereticus']);
  expect(second.plan.steps[0].state).toBe('read');
  expect(second.plan.completedCount).toBe(1);
  expect(second.plan.blockers.length).toBe(2);
  await expect(page.getByRole('progressbar')).toHaveAttribute('value', '1');
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1)).toBe(true);
});

test('account previews server read state, saves idempotently, persists progress and deletes only its plan', async ({ context, page }) => {
  const session = await register(context);
  const shelfResponse = await safeRequest(() => context.request.put(`${WEB_URL}/api/v1/me/shelf/horus-rising`, { data: { status: 'read', expectedVersion: 0 }, headers: { Origin: ORIGIN, 'X-CSRF-Token': session.csrfToken } }));
  expect(shelfResponse.status()).toBe(200);
  await page.goto('/routes/horus-opening');
  const { plan, sent } = await preview(page, true);
  expect('completedWorkIds' in sent).toBe(false);
  expect(plan.completedCount).toBe(1);
  expect(plan.steps[0].state).toBe('read');
  const first = await save(page);
  expect(first.saved.created).toBe(true);
  expect(first.sent.expectedRevision).toBe(plan.revision);
  expect('steps' in first.sent).toBe(false);
  const again = await save(page);
  expect(again.saved.created).toBe(false);
  expect(again.saved.plan.id === first.saved.plan.id).toBe(true);
  await expect(page.getByRole('status').filter({ hasText: '这条阅读计划已经保存' })).toBeVisible();
  await page.getByRole('link', { name: '查看我的计划', exact: true }).click();
  const savedCard = page.getByTestId(`saved-plan-${first.saved.plan.id}`);
  await expect(savedCard).toBeVisible();
  await page.reload();
  await expect(savedCard.getByRole('progressbar')).toHaveAttribute('value', '1');
  await savedCard.locator('.saved-plan-expanded>summary').click();
  const write = page.waitForResponse(matches('/api/v1/me/shelf/false-gods', 'PUT'));
  await savedCard.locator('.route-step[data-work-id="false-gods"] select').selectOption('read');
  expect((await write).status()).toBe(200);
  await expect(savedCard.getByRole('progressbar')).toHaveAttribute('value', '2');
  const leaked = await page.evaluate(({ userId, csrfToken, planId }) => {
    const stored = JSON.stringify(Object.fromEntries(Object.entries(localStorage)));
    return [userId, csrfToken, planId].some(value => stored.includes(value));
  }, { userId: session.user.id, csrfToken: session.csrfToken, planId: first.saved.plan.id });
  expect(leaked).toBe(false);
  await savedCard.getByRole('button', { name: '删除计划', exact: true }).click();
  const removed = page.waitForResponse(matches(`/api/v1/me/reading-plans/${first.saved.plan.id}`, 'DELETE'));
  await savedCard.getByRole('button', { name: '确认删除', exact: true }).click();
  expect((await removed).status()).toBe(204);
  await expect(page.locator('.saved-plan-card')).toHaveCount(0);
  const shelf = await safeRequest(() => context.request.get(`${WEB_URL}/api/v1/me/shelf`));
  expect(shelf.status()).toBe(200);
  const entries = (await shelf.json() as { items: { work: { id: string }; status: string }[] }).items;
  expect(entries.some(item => item.work.id === 'false-gods' && item.status === 'read')).toBe(true);
  const logout = await safeRequest(() => context.request.post(`${WEB_URL}/api/v1/auth/logout`, { headers: { Origin: ORIGIN, 'X-CSRF-Token': session.csrfToken } }));
  expect(logout.status()).toBe(204);
});

test('logout cancels a delayed private plan response and a new account cannot read the saved plan', async ({ context, page }) => {
  const session = await register(context);
  const previewResponse = await safeRequest(() => context.request.post(`${WEB_URL}/api/v1/me/reading-plans/preview`, { data: { routeId: 'horus-opening' }, headers: { Origin: ORIGIN, 'X-CSRF-Token': session.csrfToken } }));
  expect(previewResponse.status()).toBe(200);
  const initial = await previewResponse.json() as Plan;
  const saveResponse = await safeRequest(() => context.request.post(`${WEB_URL}/api/v1/me/reading-plans`, { data: { routeId: initial.routeId, targetWorkId: initial.targetWorkId, chineseOnly: initial.chineseOnly, expectedRevision: initial.revision }, headers: { Origin: ORIGIN, 'X-CSRF-Token': session.csrfToken } }));
  expect(saveResponse.status()).toBe(200);
  const saved = await saveResponse.json() as Saved;
  let release!: () => void;
  let captured!: () => void;
  const held = new Promise<void>(resolve => { release = resolve; });
  const obtained = new Promise<void>(resolve => { captured = resolve; });
  await page.route('**/api/v1/me/reading-plans', async route => {
    const response = await route.fetch();
    captured();
    await held;
    // Auth invalidation can cancel the original browser fetch before fulfillment.
    await route.fulfill({ response }).catch(() => {});
  });
  const accountPage = await context.newPage();
  try {
    await page.goto('/plans');
    await obtained;
    await accountPage.goto('/account');
    const logout = accountPage.waitForResponse(matches('/api/v1/auth/logout'));
    await accountPage.getByRole('button', { name: '退出登录', exact: true }).click();
    expect((await logout).status()).toBe(204);
    await expect(page.getByRole('heading', { name: '登录后查看阅读计划', exact: true })).toBeVisible();
    release();
    await page.unrouteAll({ behavior: 'wait' });
    await expect(page.locator('.saved-plan-card')).toHaveCount(0);
    const second = await register(context);
    const forbidden = await safeRequest(() => context.request.get(`${WEB_URL}/api/v1/me/reading-plans/${saved.plan.id}`));
    expect(forbidden.status()).toBe(404);
    await page.reload();
    await expect(page.getByRole('heading', { name: '为下一段阅读留一个位置', exact: true })).toBeVisible();
    await expect(page.locator('.saved-plan-card')).toHaveCount(0);
    const loggedOut = await safeRequest(() => context.request.post(`${WEB_URL}/api/v1/auth/logout`, { headers: { Origin: ORIGIN, 'X-CSRF-Token': second.csrfToken } }));
    expect(loggedOut.status()).toBe(204);
  } finally { release(); await accountPage.close(); }
});
