import { expect, test, type APIResponse, type BrowserContext, type Page } from '@playwright/test';
import { randomBytes } from 'node:crypto';

// One case authenticates against the real services. Keep all session material out
// of trace archives, screenshots, video and persistent browser storageState.
test.use({ trace: 'off', screenshot: 'off', video: 'off' });

const WEB_URL = process.env.LOREATLAS_WEB_URL ?? 'http://127.0.0.1:3000';
const ORIGIN = new URL(WEB_URL).origin;
type Session = { csrfToken: string; user: { id: string } };
type Recommendation = {
  strategy: string;
  mode: string;
  constraints: { excludeWorkIds: string[]; chineseOnly: boolean };
  items: { work: { id: string }; evidenceIds: string[] }[];
  execution: { planner: string; modelCalls: number; stopReason: string; vectorUsed: boolean };
  trace: { sequence: number; action: string }[];
};

function matches(path: string) {
  return (response: { url(): string; request(): { method(): string } }) =>
    new URL(response.url()).pathname === path && response.request().method() === 'POST';
}

async function submit(page: Page, path = '/agent/v1/recommendations') {
  const pending = page.waitForResponse(matches(path));
  await page.getByRole('button', { name: '生成候选书单', exact: true }).click();
  const response = await pending;
  expect(response.status()).toBe(200);
  return { result: await response.json() as Recommendation,
    sent: response.request().postDataJSON() as { strategy: string; excludeRead?: boolean } };
}

async function safeRequest(operation: () => Promise<APIResponse>): Promise<APIResponse> {
  try { return await operation(); } catch {
    // Transport errors can contain request headers or registration credentials.
    throw new Error('The retrieval acceptance HTTP request did not complete.');
  }
}

async function register(context: BrowserContext): Promise<Session> {
  const response = await safeRequest(() => context.request.post(WEB_URL + '/api/v1/auth/register', {
    data: { username: `m4ui_${randomBytes(8).toString('hex')}`,
      password: randomBytes(24).toString('base64url'), displayName: '检索验收' },
    headers: { Origin: ORIGIN },
  }));
  expect(response.status()).toBe(201);
  const session = await response.json() as Session;
  expect(Boolean(session.csrfToken && session.user)).toBe(true);
  return session;
}

test('chosen feature strategy reaches Python and displays evidence and honest ranking signals', async ({ page }) => {
  await page.goto('/recommend');
  await expect(page.getByLabel('推荐策略', { exact: true })).toHaveValue('rerank');
  await page.getByLabel('推荐策略', { exact: true }).selectOption('rerank');
  await page.getByLabel('世界背景', { exact: true }).selectOption('aos');
  await page.getByLabel('你想读怎样的故事？').fill('Plague Garden Josh Reynolds');
  const { result, sent } = await submit(page);
  expect(sent.strategy).toBe('rerank');
  expect(result.strategy).toBe('rerank');
  expect(result.mode).toBe('hybrid_retrieval');
  expect(result.items[0].work.id).toBe('plague-garden');
  expect(result.items[0].evidenceIds.length).toBeGreaterThan(0);
  expect(result.execution.modelCalls).toBe(0);
  await expect(page.locator('.execution-summary')).toContainText('固定检索流程');
  await expect(page.locator('.execution-summary')).toContainText('确定性特征重排');
  const first = page.locator('.recommend-card').first();
  await expect(first).toContainText('Plague Garden');
  await first.locator('.retrieval-scores summary').click();
  await expect(first.locator('.retrieval-scores')).toContainText('并非推荐置信度');
  await expect(first.locator('.retrieval-scores')).toContainText('BM25');
  await first.getByRole('link', { name: '查看作品与来源' }).click();
  await expect(page).toHaveURL(/\/works\/plague-garden$/);
  await expect(page.locator('.source-list a').first()).toHaveAttribute('href', /^https:\/\//);
});

test('adaptive policy shows actual trace and stays readable with expanded details on mobile', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto('/recommend');
  await page.getByLabel('推荐策略', { exact: true }).selectOption('agent');
  await page.getByLabel('推荐数量', { exact: true }).selectOption('5');
  await page.getByLabel('你想读怎样的故事？').fill('AOS 高崔克');
  const { result, sent } = await submit(page);
  expect(sent.strategy).toBe('agent');
  expect(result.execution.planner).toBe('policy');
  expect(result.execution.modelCalls).toBe(0);
  expect(result.execution.vectorUsed).toBe(false);
  expect(result.trace.length).toBeGreaterThan(0);
  await expect(page.locator('.execution-summary')).toContainText('条件规则规划器');
  await expect(page.locator('.agent-capabilities')).toContainText('无向量索引');
  await page.getByText('查看本次检索过程', { exact: true }).click();
  await expect(page.locator('.run-trace li')).toHaveCount(result.trace.length);
  await expect(page.locator('.run-trace')).toBeVisible();
  await expect(page.locator('.execution-summary')).not.toContainText('模型规划器');
  await expect.poll(() => page.evaluate(() => document.fonts.status)).toBe('loaded');
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1))
    .toBe(true);
});

test('unknown content stays empty when a category is available', async ({ page }) => {
  await page.goto('/recommend');
  await page.getByLabel('世界背景', { exact: true }).selectOption('40k');
  await page.getByLabel('推荐策略', { exact: true }).selectOption('hybrid');
  await page.getByLabel('你想读怎样的故事？').fill('未收录的水晶树懒星团');
  const { result } = await submit(page);
  expect(result.items).toHaveLength(0);
  expect(['no_match', 'clarification']).toContain(result.execution.stopReason);
  await expect(page.getByRole('heading', { name: '暂未找到符合条件的作品' })).toBeVisible();
  await expect(page.locator('.recommend-card')).toHaveCount(0);
  await expect(page.locator('.result-warnings')).toContainText('未自动放宽筛选');
  await expect(page.locator('.execution-summary')).toBeVisible();
});

test('account bridge forwards adaptive strategy and injects server read exclusions', async ({ context, page }) => {
  const session = await register(context);
  let shelfVersion: number | null = null;
  try {
    const saved = await safeRequest(() => context.request.put(WEB_URL + '/api/v1/me/shelf/horus-rising', {
      data: { status: 'read', expectedVersion: 0 },
      headers: { Origin: ORIGIN, 'X-CSRF-Token': session.csrfToken },
    }));
    expect(saved.status()).toBe(200);
    shelfVersion = (await saved.json() as { version: number }).version;
    await page.goto('/recommend');
    await expect(page.getByRole('checkbox', { name: '排除账户书架中的已读作品' })).toBeChecked();
    await page.getByLabel('推荐策略', { exact: true }).selectOption('agent');
    await page.getByLabel('你想读怎样的故事？').fill('30K 荷鲁斯，只要中文');
    const { result, sent } = await submit(page, '/api/v1/me/recommendations');
    expect(sent.strategy).toBe('agent');
    expect(sent.excludeRead).toBe(true);
    expect(result.strategy).toBe('agent');
    expect(result.execution.planner).toBe('policy');
    expect(result.constraints.excludeWorkIds).toContain('horus-rising');
    expect(result.constraints.chineseOnly).toBe(true);
    expect(result.items.map(item => item.work.id)).toEqual(['false-gods']);
    await expect(page.locator('.recommend-card')).toHaveCount(1);
    await expect(page.locator('.execution-summary')).toContainText('条件规则规划器');
    await expect(page.locator('.recommend-card').getByRole('link', { name: /荷鲁斯崛起/ })).toHaveCount(0);
  } finally {
    const failures: string[] = [];
    if (shelfVersion !== null) {
      try {
        const removed = await safeRequest(() => context.request.delete(
          `${WEB_URL}/api/v1/me/shelf/horus-rising?expectedVersion=${shelfVersion}`, {
            headers: { Origin: ORIGIN, 'X-CSRF-Token': session.csrfToken },
          }));
        if (removed.status() !== 204) failures.push('The test shelf entry could not be removed.');
      } catch { failures.push('The test shelf cleanup did not complete.'); }
    }
    try {
      const response = await safeRequest(() => context.request.post(WEB_URL + '/api/v1/auth/logout', {
        headers: { Origin: ORIGIN, 'X-CSRF-Token': session.csrfToken },
      }));
      if (response.status() !== 204) failures.push('The test session could not be logged out.');
    } catch { failures.push('The test logout did not complete.'); }
    if (failures.length) throw new Error(failures.join(' '));
  }
});
