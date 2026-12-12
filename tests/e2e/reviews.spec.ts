import { expect, test, type APIResponse, type BrowserContext, type Page } from '@playwright/test';
import { randomBytes } from 'node:crypto';

// These tests use real accounts and admin credentials. Never save their browser state.
test.use({ trace: 'off', screenshot: 'off', video: 'off' });

const WEB_URL = process.env.LOREATLAS_WEB_URL ?? 'http://127.0.0.1:3000';
const ORIGIN = new URL(WEB_URL).origin;
const WORK_ID = 'horus-rising';
const TOKEN = process.env.LOREATLAS_ADMIN_TOKEN;
const PRIVATE_PATH = '/api/v1/me/corrections';
const ADMIN_PATH = '/api/v1/admin/corrections';
const WORK_FIELDS = ['id', 'title', 'chineseTitle', 'chineseTitleStatus', 'category', 'author',
  'series', 'sequence', 'kind', 'year', 'intro', 'introStatus', 'aliases', 'verifiedChinese',
  'siteReadable', 'sourceIds', 'entities', 'editions'];

type Session = { csrfToken: string; user: { id: string; username: string } };
type Source = { id: string; title: string; [key: string]: unknown };
type ReviewContext = {
  workId: string; baseRevision: string;
  values: { title: string; author: string; series: string | null; year: number | null;
    intro: string; aliases: string[] };
  sources: Source[];
};
type Correction = { id: string; status: string; changes: { aliases?: string[] } };
type Snapshot = {
  work: Record<string, unknown>;
  review: ReviewContext;
  stats: { datasetVersion: string; [key: string]: unknown };
  entities: { id: string; [key: string]: unknown }[];
};

function unique(prefix: string) { return `${prefix}_${randomBytes(8).toString('hex')}`; }

function matches(path: string, method: string) {
  return (response: { url(): string; request(): { method(): string } }) =>
    new URL(response.url()).pathname === path && response.request().method() === method;
}

async function safeRequest(send: () => Promise<APIResponse>): Promise<APIResponse> {
  try { return await send(); } catch {
    // Transport exceptions can include request headers. Only report a fixed message.
    throw new Error('The review acceptance HTTP request did not complete.');
  }
}

async function read<T>(context: BrowserContext, path: string, admin = false): Promise<T> {
  const response = await safeRequest(() => context.request.get(WEB_URL + path, {
    ...(admin ? { headers: { 'X-Admin-Token': TOKEN! } } : {}),
  }));
  expect(response.status()).toBe(200);
  return await response.json() as T;
}

async function register(context: BrowserContext): Promise<Session> {
  const response = await safeRequest(() => context.request.post(WEB_URL + '/api/v1/auth/register', {
    data: { username: unique('reviewui'), password: randomBytes(24).toString('base64url'),
      displayName: '纠错浏览器验收' },
    headers: { Origin: ORIGIN },
  }));
  expect(response.status()).toBe(201);
  const session = await response.json() as Session;
  expect(Boolean(session.csrfToken && session.user)).toBe(true);
  return session;
}

async function logout(context: BrowserContext, session: Session) {
  const response = await safeRequest(() => context.request.post(WEB_URL + '/api/v1/auth/logout', {
    headers: { Origin: ORIGIN, 'X-CSRF-Token': session.csrfToken },
  }));
  expect(response.status()).toBe(204);
}

async function snapshot(context: BrowserContext): Promise<Snapshot> {
  const [work, review, stats, entities] = await Promise.all([
    read<Record<string, unknown>>(context, `/api/v1/works/${WORK_ID}`),
    read<ReviewContext>(context, `/api/v1/works/${WORK_ID}/review-context`),
    read<Snapshot['stats']>(context, '/api/v1/catalog/stats'),
    read<{ items: Snapshot['entities'] }>(context, '/api/v1/entities'),
  ]);
  return { work, review, stats, entities: entities.items };
}

async function restore(context: BrowserContext, original: Snapshot) {
  const current = await read<ReviewContext>(context, `/api/v1/works/${WORK_ID}/review-context`);
  if (current.baseRevision !== original.review.baseRevision) {
    const entityIds = new Set((original.work.entities as { entityId: string }[]).map(item => item.entityId));
    const restoredWork = Object.fromEntries(WORK_FIELDS.map(key => [key, original.work[key]]));
    restoredWork.entities = (original.work.entities as Record<string, unknown>[]).map(relation =>
      Object.fromEntries(['entityId', 'role', 'reviewStatus', 'evidenceIds'].map(key => [key, relation[key]])));
    const response = await safeRequest(() => context.request.post(WEB_URL + '/api/v1/admin/imports', {
      headers: { 'X-Admin-Token': TOKEN!, 'Idempotency-Key': unique('review-browser-restore') },
      data: { schemaVersion: 1, datasetVersion: original.stats.datasetVersion,
        sources: original.work.sources, entities: original.entities.filter(item => entityIds.has(item.id)),
        works: [restoredWork] },
    }));
    expect(response.status(), 'The original test work must be restored.').toBe(200);
  }
  expect((await read<ReviewContext>(context, `/api/v1/works/${WORK_ID}/review-context`)).baseRevision)
    .toBe(original.review.baseRevision);
  expect(await read(context, '/api/v1/catalog/stats')).toEqual(original.stats);
}

function proposal(review: ReviewContext, marker: string) {
  return { workId: WORK_ID, baseRevision: review.baseRevision,
    changes: { aliases: [...review.values.aliases, marker] },
    reason: '自动化验收临时检索别名；不代表新增书目事实，结束后恢复。',
    evidence: [{ sourceId: review.sources[0].id, locator: '验收测试：现有来源链接',
      note: '仅验证来源快照与审批流程；临时别名不是正式书目内容。' }] };
}

async function submit(context: BrowserContext, session: Session, review: ReviewContext,
  marker: string): Promise<Correction> {
  const response = await safeRequest(() => context.request.post(WEB_URL + PRIVATE_PATH, {
    headers: { Origin: ORIGIN, 'X-CSRF-Token': session.csrfToken, 'Idempotency-Key': unique('review-submit') },
    data: proposal(review, marker),
  }));
  expect(response.status()).toBe(201);
  return await response.json() as Correction;
}

async function decide(context: BrowserContext, id: string, decision: 'approve' | 'reject') {
  const response = await safeRequest(() => context.request.post(`${WEB_URL}${ADMIN_PATH}/${id}/review`, {
    headers: { 'X-Admin-Token': TOKEN! },
    data: { decision, note: '自动化验收：临时检索别名测试，完成后恢复原始书目。' },
  }));
  expect(response.status()).toBe(200);
}

async function closePending(context: BrowserContext, ids: string[]) {
  for (const id of ids) {
    const detail = await read<{ correction: Correction }>(context, `${ADMIN_PATH}/${id}`, true);
    if (detail.correction.status === 'pending') await decide(context, id, 'reject');
  }
}

async function cleanup(context: BrowserContext, session: Session, ids: string[], original?: Snapshot) {
  const failures: string[] = [];
  // Attempt every cleanup operation even if an earlier one fails. A failed UI
  // assertion must not leave the catalogue modified merely because queue cleanup failed.
  for (const id of ids) {
    try { await closePending(context, [id]); } catch { failures.push('A pending test proposal could not be closed.'); }
  }
  if (original) {
    try { await restore(context, original); } catch { failures.push('The original catalogue work could not be restored.'); }
  }
  try { await logout(context, session); } catch { failures.push('The test session could not be logged out.'); }
  if (failures.length) throw new Error(failures.join(' '));
}

async function fillForm(page: Page, review: ReviewContext, marker: string, reason: string) {
  await page.goto(`/works/${WORK_ID}/correct`);
  await expect(page.getByLabel('检索别名（每行一项）', { exact: true })).toBeVisible();
  await page.getByLabel('检索别名（每行一项）', { exact: true })
    .fill([...review.values.aliases, marker].join('\n'));
  await page.getByLabel('纠错说明', { exact: true }).fill(reason);
  await page.getByRole('checkbox', { name: review.sources[0].title, exact: true }).check();
  await page.getByLabel(`位置说明（${review.sources[0].title}）`, { exact: true })
    .fill('验收测试：现有来源链接');
  await page.getByLabel(`依据说明（${review.sources[0].title}）`, { exact: true })
    .fill('仅验证来源快照与审批流程；临时别名不是正式书目内容。');
}

async function openQueue(page: Page) {
  await page.goto('/admin/reviews');
  try { await page.getByLabel('管理员凭据', { exact: true }).fill(TOKEN!); } catch {
    throw new Error('Could not fill the review administrator credential field.');
  }
  const queued = page.waitForResponse(matches(ADMIN_PATH, 'GET'));
  await page.getByRole('button', { name: '验证并读取审核队列', exact: true }).click();
  expect((await queued).status()).toBe(200);
}

test('guest correction routes explain the login requirement on a narrow screen', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto(`/works/${WORK_ID}/correct`);
  await expect(page.getByRole('heading', { name: '登录后提交纠错', exact: true })).toBeVisible();
  await expect(page.getByRole('link', { name: '前往登录', exact: true })).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
  await page.goto('/corrections');
  await expect(page.getByRole('heading', { name: '我的纠错', exact: true })).toBeVisible();
  await expect(page.locator('[data-testid^="correction-"]')).toHaveCount(0);
  await expect(page.locator('.header-account')).toHaveText('登录');
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
});

test('reader submits evidence, administrator approves, and public work history reflects the decision', async ({ context, page }) => {
  test.skip(!TOKEN, 'Requires an explicitly configured local review administrator credential.');
  test.setTimeout(45_000);
  const original = await snapshot(context);
  const session = await register(context);
  const marker = unique('__M3_BROWSER_ACCEPTANCE');
  const reason = unique('private-reader-reason');
  const note = unique('private-administrator-note');
  const ids: string[] = [];
  try {
    await fillForm(page, original.review, marker, reason);
    const submitted = page.waitForResponse(matches(PRIVATE_PATH, 'POST'));
    await page.getByRole('button', { name: '提交纠错', exact: true }).click();
    const response = await submitted;
    expect(response.status()).toBe(201);
    const item = await response.json() as Correction;
    ids.push(item.id);
    await expect(page.getByRole('heading', { name: '纠错已提交，等待审核', exact: true })).toBeVisible();

    await page.goto('/corrections');
    const mine = page.getByTestId(`correction-${item.id}`);
    await expect(mine).toBeVisible();
    await expect(mine).toContainText('待审核');
    await mine.getByText('查看提案', { exact: true }).click();
    await expect(mine).toContainText(reason);

    await openQueue(page);
    await page.getByTestId(`correction-${item.id}`)
      .getByRole('button', { name: '审核提案', exact: true }).click();
    await expect(page.getByLabel('审核意见', { exact: true })).toBeVisible();
    await page.getByLabel('审核意见', { exact: true }).fill(note);
    const reviewed = page.waitForResponse(matches(`${ADMIN_PATH}/${item.id}/review`, 'POST'));
    await page.getByRole('button', { name: '通过并更新书目', exact: true }).click();
    expect((await reviewed).status()).toBe(200);

    const leaked = await page.evaluate(token =>
      [...Object.values(localStorage), ...Object.values(sessionStorage)].some(value => value.includes(token)), TOKEN!);
    expect(leaked, 'The review credential must not enter browser persistence.').toBe(false);
    await page.reload();
    await expect(page.getByLabel('管理员凭据', { exact: true })).toHaveValue('');

    await page.goto(`/works/${WORK_ID}`);
    const change = page.getByTestId(`change-${item.id}`);
    await expect(change).toBeVisible();
    await expect(change).toContainText(marker);
    const publicText = await page.locator('main').innerText();
    expect(publicText.includes(reason) || publicText.includes(note)).toBe(false);
    const work = await read<{ aliases: string[] }>(context, `/api/v1/works/${WORK_ID}`);
    expect(work.aliases).toContain(marker);

    await page.goto('/corrections');
    await expect(page.getByTestId(`correction-${item.id}`)).toContainText('已通过');
  } finally {
    await cleanup(context, session, ids, original);
  }
});

test('review UI blocks a stale approval and allows a rejection without publishing it', async ({ context, page }) => {
  test.skip(!TOKEN, 'Requires an explicitly configured local review administrator credential.');
  const original = await snapshot(context);
  const session = await register(context);
  const ids: string[] = [];
  try {
    const winner = await submit(context, session, original.review, unique('__M3_BROWSER_WINNER'));
    const stale = await submit(context, session, original.review, unique('__M3_BROWSER_STALE'));
    ids.push(winner.id, stale.id);
    await decide(context, winner.id, 'approve');
    const before = await read<ReviewContext>(context, `/api/v1/works/${WORK_ID}/review-context`);
    await openQueue(page);
    await page.getByTestId(`correction-${stale.id}`)
      .getByRole('button', { name: '审核提案', exact: true }).click();
    await page.getByLabel('审核意见', { exact: true }).fill('书目已有新变更，请重新核对来源后提交。');
    await expect(page.locator('.review-stale[role="alert"]')).toContainText('此提案已过期');
    await expect(page.getByRole('button', { name: '通过并更新书目', exact: true })).toBeDisabled();
    const rejected = page.waitForResponse(matches(`${ADMIN_PATH}/${stale.id}/review`, 'POST'));
    await page.getByRole('button', { name: '驳回提案', exact: true }).click();
    expect((await rejected).status()).toBe(200);
    expect((await read<ReviewContext>(context, `/api/v1/works/${WORK_ID}/review-context`)).baseRevision)
      .toBe(before.baseRevision);
    const history = await read<{ items: { id: string }[] }>(context, `/api/v1/works/${WORK_ID}/history?limit=50`);
    expect(history.items.some(item => item.id === stale.id)).toBe(false);
    await page.goto('/corrections');
    await page.getByLabel('纠错状态', { exact: true }).selectOption('rejected');
    await expect(page.getByTestId(`correction-${stale.id}`)).toContainText('已驳回');
    await expect(page.getByTestId(`correction-${winner.id}`)).toHaveCount(0);
  } finally {
    await cleanup(context, session, ids, original);
  }
});

test('private proposal list disappears when another tab logs out', async ({ context, page }) => {
  test.skip(!TOKEN, 'Requires an explicitly configured local review administrator credential.');
  const session = await register(context);
  const review = await read<ReviewContext>(context, `/api/v1/works/${WORK_ID}/review-context`);
  const item = await submit(context, session, review, unique('__M3_BROWSER_OWNER'));
  const peer = await context.newPage();
  try {
    await page.goto('/corrections');
    await expect(page.getByTestId(`correction-${item.id}`)).toBeVisible();
    await peer.goto('/account');
    const loggedOut = peer.waitForResponse(matches('/api/v1/auth/logout', 'POST'));
    await peer.getByRole('button', { name: '退出登录', exact: true }).click();
    expect((await loggedOut).status()).toBe(204);
    await expect(page.locator('.header-account')).toHaveText('登录');
    await expect(page.locator('[data-testid^="correction-"]')).toHaveCount(0);
    const response = await safeRequest(() => context.request.get(WEB_URL + PRIVATE_PATH));
    expect(response.status()).toBe(401);
  } finally {
    await peer.close();
    await cleanup(context, session, [item.id]);
  }
});

test('retrying a committed submission after a lost response reuses its idempotency key', async ({ context, page }) => {
  test.skip(!TOKEN, 'Requires an explicitly configured local review administrator credential.');
  const session = await register(context);
  const review = await read<ReviewContext>(context, `/api/v1/works/${WORK_ID}/review-context`);
  let createdId: string | null = null;
  let firstKey: string | undefined;
  const routePattern = '**/api/v1/me/corrections';
  try {
    await fillForm(page, review, unique('__M3_BROWSER_RETRY'), '验收网络重试；只创建一个待审核提案。');
    await page.route(routePattern, async route => {
      try {
        firstKey = route.request().headers()['idempotency-key'];
        // The API really commits. Deliver an unavailable response to mimic a lost reply.
        const actual = await route.fetch({ timeout: 10_000 });
        if (actual.status() === 201) createdId = (await actual.json() as Correction).id;
        await route.fulfill({ status: 503, contentType: 'application/json',
          headers: { 'Cache-Control': 'no-store' },
          body: JSON.stringify({ error: { code: 'SERVICE_UNAVAILABLE', message: '验收：响应暂时不可用，请重试。' },
            requestId: 'e2e-review-lost-response' }) });
      } catch {
        await route.abort('failed').catch(() => undefined);
      }
    }, { times: 1 });
    const failed = page.waitForResponse(matches(PRIVATE_PATH, 'POST'));
    await page.getByRole('button', { name: '提交纠错', exact: true }).click();
    expect((await failed).status()).toBe(503);
    await expect(page.locator('.review-error[role="alert"]')).toContainText('请重试');
    await expect(page.getByRole('button', { name: '提交纠错', exact: true })).toBeEnabled();
    expect(Boolean(createdId && firstKey)).toBe(true);

    const retried = page.waitForResponse(matches(PRIVATE_PATH, 'POST'));
    await page.getByRole('button', { name: '提交纠错', exact: true }).click();
    const response = await retried;
    expect(response.status()).toBe(201);
    expect(response.request().headers()['idempotency-key'] === firstKey).toBe(true);
    const replay = await response.json() as Correction;
    expect(replay.id === createdId).toBe(true);
    await expect(page.getByRole('heading', { name: '纠错已提交，等待审核', exact: true })).toBeVisible();
    expect((await read<{ total: number }>(context, PRIVATE_PATH)).total).toBe(1);
  } finally {
    await page.unroute(routePattern);
    await cleanup(context, session, createdId ? [createdId] : []);
  }
});
