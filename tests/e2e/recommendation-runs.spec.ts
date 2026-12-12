import { expect, test, type APIResponse, type BrowserContext } from '@playwright/test';
import { randomBytes } from 'node:crypto';

// Private query/result/session material is never captured in browser artifacts.
test.use({ trace: 'off', screenshot: 'off', video: 'off' });
test.setTimeout(60_000);

const WEB_URL = process.env.LOREATLAS_WEB_URL ?? 'http://127.0.0.1:3000';
const ORIGIN = new URL(WEB_URL).origin;
const BASE = '/api/v1/me/recommendation-runs';
type Session = { csrfToken: string; user: { id: string } };
type Run = { id: string; status: string; query: string; lastSequence: number; effectiveExcludeWorkIds: string[];
  result: { runId: string; items: { work: { id: string } }[]; execution: { modelCalls: number; planner: string }; trace: unknown[] } | null };
const terminal = (status: string) => ['succeeded', 'failed', 'cancelled', 'interrupted'].includes(status);
const matches = (path: string, method = 'POST') => (response: { url(): string; request(): { method(): string } }) => new URL(response.url()).pathname === path && response.request().method() === method;

async function safeRequest(operation: () => Promise<APIResponse>): Promise<APIResponse> {
  try { return await operation(); } catch { throw new Error('The run-history acceptance HTTP request did not complete.'); }
}
async function register(context: BrowserContext): Promise<Session> {
  const response = await safeRequest(() => context.request.post(`${WEB_URL}/api/v1/auth/register`, {
    data: { username: `m6ui_${randomBytes(8).toString('hex')}`, password: randomBytes(24).toString('base64url'), displayName: '运行验收' }, headers: { Origin: ORIGIN },
  }));
  expect(response.status()).toBe(201);
  const session = await response.json() as Session;
  expect(Boolean(session.user && session.csrfToken)).toBe(true);
  return session;
}
async function logout(context: BrowserContext, session: Session) {
  const response = await safeRequest(() => context.request.post(`${WEB_URL}/api/v1/auth/logout`, { headers: { Origin: ORIGIN, 'X-CSRF-Token': session.csrfToken } }));
  expect(response.status()).toBe(204);
}
async function create(context: BrowserContext, session: Session, query = 'AOS 高崔克') {
  const response = await safeRequest(() => context.request.post(`${WEB_URL}${BASE}`, {
    headers: { Origin: ORIGIN, 'X-CSRF-Token': session.csrfToken, 'Idempotency-Key': `m6ui-${randomBytes(12).toString('hex')}` },
    data: { query, strategy: 'agent', chineseOnly: false, excludeRead: true, limit: 3 },
  }));
  expect(response.status()).toBe(202);
  return (await response.json() as { run: Run; created: boolean }).run;
}
async function read(context: BrowserContext, id: string) {
  const response = await safeRequest(() => context.request.get(`${WEB_URL}${BASE}/${id}`));
  expect(response.status()).toBe(200);
  return await response.json() as Run;
}
async function settled(context: BrowserContext, id: string) {
  let result: Run | null = null;
  await expect.poll(async () => { result = await read(context, id); return terminal(result.status); }, { timeout: 35_000, intervals: [100, 250, 500] }).toBe(true);
  return result! as Run;
}

test('guest run history has an account gate and the original synchronous recommendation remains default', async ({ page }) => {
  await page.goto('/runs');
  await expect(page.getByRole('heading', { name: '登录后查看运行记录', exact: true })).toBeVisible();
  await page.getByRole('link', { name: '开始新的推荐', exact: true }).click();
  await expect(page.getByRole('button', { name: '生成候选书单', exact: true })).toBeVisible();
  await expect(page.getByRole('checkbox', { name: '后台执行并保留运行记录', exact: true })).toHaveCount(0);
});

test('account background recommendation preserves server exclusions, recorded steps and results across reloads', async ({ context, page }) => {
  const session = await register(context);
  const saved = await safeRequest(() => context.request.put(`${WEB_URL}/api/v1/me/shelf/horus-rising`, { data: { status: 'read', expectedVersion: 0 }, headers: { Origin: ORIGIN, 'X-CSRF-Token': session.csrfToken } }));
  expect(saved.status()).toBe(200);
  await page.goto('/recommend');
  await expect(page.getByRole('checkbox', { name: '后台执行并保留运行记录', exact: true })).not.toBeChecked();
  await page.getByLabel('推荐策略', { exact: true }).selectOption('agent');
  await page.getByLabel('你想读怎样的故事？').fill('30K 荷鲁斯，只要中文');
  await page.getByRole('checkbox', { name: '后台执行并保留运行记录', exact: true }).check();
  const pending = page.waitForResponse(matches(BASE));
  await page.getByRole('button', { name: '开始后台推荐', exact: true }).click();
  const response = await pending;
  expect(response.status()).toBe(202);
  const created = await response.json() as { run: Run; created: boolean };
  expect(created.created).toBe(true);
  const sent = response.request().postDataJSON() as { excludeRead: boolean; excludeWorkIds: string[]; strategy: string };
  expect(sent.excludeRead).toBe(true);
  expect(sent.excludeWorkIds).toEqual([]);
  expect(sent.strategy).toBe('agent');
  await expect(page).toHaveURL(new RegExp(`/runs/${created.run.id}$`));
  await expect(page.getByTestId('run-overview').locator('.run-status')).toHaveText('执行完成', { timeout: 35_000 });
  await expect(page.locator('.run-saved-result .recommend-card')).toHaveCount(1);
  const complete = await settled(context, created.run.id);
  expect(complete.status).toBe('succeeded');
  expect(complete.effectiveExcludeWorkIds).toContain('horus-rising');
  expect(complete.result!.items.map(item => item.work.id)).toEqual(['false-gods']);
  expect(complete.result!.execution.modelCalls).toBe(0);
  const eventResponse = await safeRequest(() => context.request.get(`${WEB_URL}${BASE}/${complete.id}/events?after=0`));
  expect(eventResponse.status()).toBe(200);
  const events = await eventResponse.json() as { items: { sequence: number; type: string }[] };
  await expect(page.getByTestId('run-event')).toHaveCount(events.items.length);
  expect(events.items.map(event => event.sequence)).toEqual(events.items.map((_, index) => index + 1));
  expect(events.items.filter(event => event.type === 'trace')).toHaveLength(complete.result!.trace.length);
  await expect(page.locator('.run-history-note')).toContainText('作品页和来源链接展示当前资料');
  await page.reload();
  await expect(page.getByTestId('run-overview').locator('.run-status')).toHaveText('执行完成');
  await expect(page.getByTestId('run-event')).toHaveCount(events.items.length);
  expect((await read(context, complete.id)).result!.runId).toBe(complete.result!.runId);
  const leaked = await page.evaluate(values => {
    const stored = JSON.stringify({ local: Object.fromEntries(Object.entries(localStorage)), session: Object.fromEntries(Object.entries(sessionStorage)) });
    return values.some(value => stored.includes(value));
  }, [session.user.id, session.csrfToken, complete.id, complete.result!.runId]);
  expect(leaked).toBe(false);
  await page.getByRole('link', { name: '我的运行记录', exact: true }).click();
  await expect(page.getByTestId(`run-${complete.id}`)).toBeVisible();
  await logout(context, session);
});

test('mobile history shows an honest empty result without a fabricated completion percentage', async ({ context, page }) => {
  const session = await register(context);
  const run = await create(context, session, '未收录的水晶树懒星团');
  const complete = await settled(context, run.id);
  expect(complete.status).toBe('succeeded');
  expect(complete.result!.items).toHaveLength(0);
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto(`/runs/${run.id}`);
  await expect(page.getByRole('heading', { name: '暂未找到符合条件的作品', exact: true })).toBeVisible();
  await expect(page.getByTestId('run-event').last()).toContainText('执行完成');
  await expect(page.getByRole('progressbar')).toHaveCount(0);
  await expect(page.locator('.run-saved-result .execution-summary')).toContainText('0 次');
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1)).toBe(true);
  await logout(context, session);
});

test('cancellation races retain the committed terminal state and confirmed deletion removes its history', async ({ context, page }) => {
  const session = await register(context), run = await create(context, session);
  const cancelled = await safeRequest(() => context.request.post(`${WEB_URL}${BASE}/${run.id}/cancel`, { headers: { Origin: ORIGIN, 'X-CSRF-Token': session.csrfToken } }));
  expect(cancelled.status()).toBe(200);
  const state = await cancelled.json() as Run;
  expect(['cancelled', 'succeeded']).toContain(state.status);
  await page.goto(`/runs/${run.id}`);
  await expect(page.getByTestId('run-overview').locator('.run-status')).toHaveText(state.status === 'cancelled' ? '已取消' : '执行完成');
  const again = await safeRequest(() => context.request.post(`${WEB_URL}${BASE}/${run.id}/cancel`, { headers: { Origin: ORIGIN, 'X-CSRF-Token': session.csrfToken } }));
  expect(again.status()).toBe(200);
  expect((await again.json() as Run).status).toBe(state.status);
  await page.getByRole('button', { name: '删除运行记录', exact: true }).click();
  // A just-cancelled worker may still own its bounded cleanup lease. A 409 is
  // an honest retained record, so retry the same explicit user confirmation.
  let removed = false;
  for (let attempt = 0; attempt < 35 && !removed; attempt++) {
    const pending = page.waitForResponse(matches(`${BASE}/${run.id}`, 'DELETE'));
    await page.getByRole('button', { name: '确认删除', exact: true }).click();
    const response = await pending;
    expect([204, 409]).toContain(response.status());
    removed = response.status() === 204;
    if (!removed) {
      await expect(page.locator('.run-action-error').filter({ hasText: '当前记录仍然保留' })).toBeVisible();
      await new Promise(resolve => setTimeout(resolve, 1000));
    }
  }
  expect(removed).toBe(true);
  await expect(page).toHaveURL(/\/runs$/);
  await expect(page.getByRole('heading', { name: '留下一次探索的足迹', exact: true })).toBeVisible();
  const missing = await safeRequest(() => context.request.get(`${WEB_URL}${BASE}/${run.id}`));
  expect(missing.status()).toBe(404);
  await logout(context, session);
});

test('logout hides a delayed private result and another account cannot replay its events', async ({ context, page }) => {
  const session = await register(context), run = await create(context, session);
  await settled(context, run.id);
  let release!: () => void, captured!: () => void;
  const held = new Promise<void>(resolve => { release = resolve; });
  const obtained = new Promise<void>(resolve => { captured = resolve; });
  await page.route(`**${BASE}/${run.id}`, async route => {
    const response = await route.fetch(); captured(); await held;
    await route.fulfill({ response }).catch(() => {});
  });
  const accountPage = await context.newPage();
  try {
    await page.goto(`/runs/${run.id}`); await obtained;
    await accountPage.goto('/account');
    const pending = accountPage.waitForResponse(matches('/api/v1/auth/logout'));
    await accountPage.getByRole('button', { name: '退出登录', exact: true }).click();
    expect((await pending).status()).toBe(204);
    await expect(page.getByRole('heading', { name: '登录后查看运行记录', exact: true })).toBeVisible();
    release(); await page.unrouteAll({ behavior: 'wait' });
    await expect(page.getByTestId('run-overview')).toHaveCount(0);
    await expect(page.getByTestId('run-event')).toHaveCount(0);
    const second = await register(context);
    for (const suffix of ['', '/events?after=0', '/stream?after=0']) {
      const response = await safeRequest(() => context.request.get(`${WEB_URL}${BASE}/${run.id}${suffix}`));
      expect(response.status()).toBe(404);
    }
    await page.goto('/runs');
    await expect(page.getByRole('heading', { name: '留下一次探索的足迹', exact: true })).toBeVisible();
    await logout(context, second);
  } finally { release(); await accountPage.close(); }
});
