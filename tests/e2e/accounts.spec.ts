import { expect, test, type BrowserContext, type Page } from '@playwright/test';
import { randomBytes } from 'node:crypto';

// Real development accounts are intentionally retained; never reset a shared database.
// Passwords, cookies and CSRF values must not enter traces, screenshots or storageState.
test.use({ trace: 'off', screenshot: 'off', video: 'off' });

const WEB_URL = process.env.LOREATLAS_WEB_URL ?? 'http://127.0.0.1:3000';
const ORIGIN = new URL(WEB_URL).origin;
const SHELF_KEY = 'loreatlas.shelf.v1';
const COOKIE_NAME = 'loreatlas_session';

type Credentials = { username: string; password: string; displayName: string };
type Session = {
  user: { id: string; username: string; displayName: string } | null;
  csrfToken: string | null;
  expiresAt: string | null;
};
type ShelfItem = { work: { id: string }; status: 'want' | 'reading' | 'read'; version: number };
type Shelf = { items: ShelfItem[]; total: number };
type Recommendation = {
  constraints: { excludeWorkIds: string[] };
  items: { work: { id: string } }[];
};

function credentials(): Credentials {
  return {
    username: `e2e_${randomBytes(8).toString('hex')}`,
    password: randomBytes(24).toString('base64url'),
    displayName: '阅读验收',
  };
}

function matches(path: string, method: string) {
  return (response: { url(): string; request(): { method(): string } }) =>
    new URL(response.url()).pathname === path && response.request().method() === method;
}

async function fillPrivateField(page: Page, label: string, value: string) {
  const input = page.getByLabel(label, { exact: true });
  await expect(input).toBeVisible();
  // Sanitise an action failure instead of including the fill argument in its error.
  try {
    await input.fill(value);
  } catch {
    throw new Error(`Could not fill the ${label} field.`);
  }
}

async function register(page: Page, account: Credentials): Promise<Session> {
  await page.goto('/account');
  await page.getByRole('tab', { name: '创建账户', exact: true }).click();
  await fillPrivateField(page, '用户名', account.username);
  await fillPrivateField(page, '密码', account.password);
  await page.getByLabel('显示名称', { exact: true }).fill(account.displayName);
  const pending = page.waitForResponse(matches('/api/v1/auth/register', 'POST'));
  await page.getByRole('button', { name: '注册账户', exact: true }).click();
  const response = await pending;
  expect(response.status()).toBe(201);
  const session = await response.json() as Session;
  expect(Boolean(session.user && session.csrfToken && session.expiresAt)).toBe(true);
  await expect(page.getByRole('button', { name: '退出登录', exact: true })).toBeVisible();
  return session;
}

async function login(page: Page, account: Credentials): Promise<Session> {
  await page.goto('/account');
  await fillPrivateField(page, '用户名', account.username);
  await fillPrivateField(page, '密码', account.password);
  const pending = page.waitForResponse(matches('/api/v1/auth/login', 'POST'));
  await page.locator('form').getByRole('button', { name: '登录', exact: true }).click();
  const response = await pending;
  expect(response.status()).toBe(200);
  const session = await response.json() as Session;
  expect(Boolean(session.user && session.csrfToken)).toBe(true);
  await expect(page.getByRole('button', { name: '退出登录', exact: true })).toBeVisible();
  return session;
}

async function logout(page: Page) {
  await page.goto('/account');
  const pending = page.waitForResponse(matches('/api/v1/auth/logout', 'POST'));
  await page.getByRole('button', { name: '退出登录', exact: true }).click();
  expect((await pending).status()).toBe(204);
  await expect(page.getByLabel('用户名', { exact: true })).toBeVisible();
}

async function putShelf(context: BrowserContext, session: Session, workId: string,
  status: ShelfItem['status'], expectedVersion = 0): Promise<ShelfItem> {
  let response;
  try {
    response = await context.request.put(`${WEB_URL}/api/v1/me/shelf/${workId}`, {
      data: { status, expectedVersion },
      headers: { Origin: ORIGIN, 'X-CSRF-Token': session.csrfToken! },
    });
  } catch {
    throw new Error('The authenticated bookshelf setup request did not complete.');
  }
  expect(response.status()).toBe(200);
  return await response.json() as ShelfItem;
}

async function getShelf(context: BrowserContext): Promise<Shelf> {
  const response = await context.request.get(`${WEB_URL}/api/v1/me/shelf`);
  expect(response.status()).toBe(200);
  return await response.json() as Shelf;
}

async function addThroughUi(page: Page, workId: string, account = false) {
  await page.goto(`/works/${workId}`);
  const pending = account
    ? page.waitForResponse(matches(`/api/v1/me/shelf/${workId}`, 'PUT')) : null;
  await page.getByRole('button', { name: '加入我的书架', exact: true }).click();
  if (pending) expect((await pending).status()).toBe(200);
  await expect(page.getByRole('button', {
    name: account ? '已加入账户书架' : '已加入本机书架', exact: true,
  })).toBeVisible();
}

async function expectPrivateSession(context: BrowserContext, page: Page,
  session: Session, account: Credentials) {
  const cookies = await context.cookies(`${ORIGIN}/api/v1/health`);
  const cookie = cookies.find(item => item.name === COOKIE_NAME);
  expect(Boolean(cookie)).toBe(true);
  expect(cookie?.httpOnly).toBe(true);
  expect(cookie?.sameSite).toBe('Lax');
  expect(cookie?.path).toBe('/api/v1');
  expect(cookie?.domain).toBe(new URL(WEB_URL).hostname);

  const secrets = [account.password, session.csrfToken!, cookie!.value,
    session.user!.id, session.user!.username];
  const leaked = await page.evaluate(values => {
    const stored = [...Object.values(localStorage), ...Object.values(sessionStorage)];
    return stored.some(value => values.some(secret => secret && value.includes(secret)));
  }, secrets);
  expect(leaked, 'Account data and credentials must not enter browser persistence.').toBe(false);

  // Test on a matching cookie path: an /account-only check could pass because of Path.
  const probe = await context.newPage();
  try {
    await probe.goto(`${ORIGIN}/api/v1/health`);
    expect(await probe.evaluate(() => document.cookie.includes('loreatlas_session='))).toBe(false);
  } finally {
    await probe.close();
  }
}

test('account read state survives logout and login in an independent browser context', async ({ browser, context, page }) => {
  const account = credentials();
  const session = await register(page, account);
  await addThroughUi(page, 'horus-rising', true);
  await page.goto('/shelf');
  await expect(page.locator('.shelf-card')).toHaveCount(1);
  const saved = page.waitForResponse(matches('/api/v1/me/shelf/horus-rising', 'PUT'));
  await page.locator('#status-horus-rising').selectOption('read');
  expect((await saved).status()).toBe(200);
  await expect(page.locator('#status-horus-rising')).toHaveValue('read');
  await expectPrivateSession(context, page, session, account);
  await logout(page);
  expect((await context.request.get(`${WEB_URL}/api/v1/me/shelf`)).status()).toBe(401);

  const otherContext = await browser.newContext({ baseURL: WEB_URL });
  try {
    const otherPage = await otherContext.newPage();
    const otherSession = await login(otherPage, account);
    await otherPage.goto('/shelf');
    await expect(otherPage.locator('.shelf-card')).toHaveCount(1);
    await expect(otherPage.locator('#status-horus-rising')).toHaveValue('read');
    await expectPrivateSession(otherContext, otherPage, otherSession, account);
    const localShelf = await otherPage.evaluate(() => localStorage.getItem('loreatlas.shelf.v1'));
    expect(localShelf === null || localShelf === '[]').toBe(true);
    await logout(otherPage);
  } finally {
    await otherContext.close();
  }
});

test('independent accounts own different shelves and statuses for the same work', async ({ browser, context, page }) => {
  const first = await register(page, credentials());
  await putShelf(context, first, 'horus-rising', 'read');
  const secondContext = await browser.newContext({ baseURL: WEB_URL });
  try {
    const secondPage = await secondContext.newPage();
    const second = await register(secondPage, credentials());
    await secondPage.goto('/shelf');
    await expect(secondPage.locator('.shelf-card')).toHaveCount(0);
    expect((await getShelf(secondContext)).total).toBe(0);

    await putShelf(secondContext, second, 'horus-rising', 'want');
    await putShelf(secondContext, second, 'false-gods', 'reading');
    await secondPage.reload();
    await expect(secondPage.locator('.shelf-card')).toHaveCount(2);
    await expect(secondPage.locator('#status-horus-rising')).toHaveValue('want');
    await expect(secondPage.locator('#status-false-gods')).toHaveValue('reading');
    await page.goto('/shelf');
    await expect(page.locator('.shelf-card')).toHaveCount(1);
    await expect(page.locator('#status-horus-rising')).toHaveValue('read');
    expect((await getShelf(context)).items.map(item => item.work.id)).toEqual(['horus-rising']);
    await logout(secondPage);
    await logout(page);
  } finally {
    await secondContext.close();
  }
});

test('explicit visitor import preserves account state and repeats without duplicates', async ({ context, page }) => {
  await addThroughUi(page, 'horus-rising');
  await addThroughUi(page, 'false-gods');
  const visitorSnapshot = await page.evaluate(key => localStorage.getItem(key), SHELF_KEY);
  expect(JSON.parse(visitorSnapshot!).length).toBe(2);
  const session = await register(page, credentials());
  expect((await getShelf(context)).total, 'Registration must not import visitor records automatically.').toBe(0);
  await putShelf(context, session, 'horus-rising', 'read');
  await page.goto('/shelf');
  await expect(page.locator('.shelf-card')).toHaveCount(1);
  await expect(page.locator('#status-horus-rising')).toHaveValue('read');

  const importShelf = async () => {
    const pending = page.waitForResponse(matches('/api/v1/me/shelf/import', 'POST'));
    await page.getByRole('button', { name: '导入本机书架', exact: true }).click();
    const response = await pending;
    expect(response.status()).toBe(200);
    const result = await response.json();
    await expect(page.getByRole('button', { name: '导入本机书架', exact: true })).toBeEnabled();
    return result;
  };
  expect(await importShelf()).toMatchObject({ created: 1, preserved: 1, total: 2 });
  await expect(page.locator('.shelf-card')).toHaveCount(2);
  await expect(page.locator('#status-horus-rising')).toHaveValue('read');
  await expect(page.locator('#status-false-gods')).toHaveValue('want');
  expect(await importShelf()).toMatchObject({ created: 0, preserved: 2, total: 2 });
  expect((await getShelf(context)).total).toBe(2);
  expect(await page.evaluate(key => localStorage.getItem(key), SHELF_KEY)).toBe(visitorSnapshot);
  await logout(page);
});

test('recommendations merge the latest server read state even when this browser is stale', async ({ context, page }) => {
  const session = await register(page, credentials());
  await addThroughUi(page, 'horus-rising', true);
  const current = (await getShelf(context)).items.find(item => item.work.id === 'horus-rising')!;
  expect(current.status).toBe('want');

  const loaded = page.waitForResponse(matches('/api/v1/me/shelf', 'GET'));
  await page.goto('/recommend');
  expect((await loaded).status()).toBe(200);
  await expect(page.getByRole('button', { name: '生成候选书单', exact: true })).toBeEnabled();
  // Change the server behind the UI. No reload, storage event or provider refresh occurs.
  await putShelf(context, session, 'horus-rising', 'read', current.version);
  await page.getByLabel('你想读怎样的故事？', { exact: true }).fill('30K 荷鲁斯');
  const pending = page.waitForResponse(matches('/api/v1/me/recommendations', 'POST'));
  await page.getByRole('button', { name: '生成候选书单', exact: true }).click();
  const response = await pending;
  expect(response.status()).toBe(200);
  const submitted = response.request().postDataJSON();
  expect(submitted.excludeRead ?? true).toBe(true);
  expect(submitted.excludeWorkIds ?? []).not.toContain('horus-rising');
  const result = await response.json() as Recommendation;
  expect(result.constraints.excludeWorkIds).toContain('horus-rising');
  expect(result.items.length).toBeGreaterThan(0);
  expect(result.items.every(item => item.work.id !== 'horus-rising')).toBe(true);
  await expect(page.locator('.recommend-card')).toHaveCount(result.items.length);
  await logout(page);
});

test('a stale write refreshes the shelf, an unavailable write stays private, and removal uses the latest version', async ({ context, page }) => {
  await addThroughUi(page, 'false-gods');
  const visitorSnapshot = await page.evaluate(key => localStorage.getItem(key), SHELF_KEY);
  const session = await register(page, credentials());
  await addThroughUi(page, 'horus-rising', true);
  await page.goto('/shelf');
  await expect(page.locator('#status-horus-rising')).toHaveValue('want');
  const before = (await getShelf(context)).items[0];
  const latest = await putShelf(context, session, 'horus-rising', 'read', before.version);

  // The UI still owns the previous version, so this is a real optimistic conflict.
  const conflict = page.waitForResponse(matches('/api/v1/me/shelf/horus-rising', 'PUT'));
  const refreshed = page.waitForResponse(matches('/api/v1/me/shelf', 'GET'));
  await page.locator('#status-horus-rising').selectOption('reading');
  expect((await conflict).status()).toBe(409);
  expect((await refreshed).status()).toBe(200);
  await expect(page.locator('.shelf-result-error[role="alert"]')).toContainText('已刷新当前书架');
  await expect(page.locator('#status-horus-rising')).toHaveValue('read');

  // Inject one unavailable write at the browser boundary, then resume real requests.
  await page.route('**/api/v1/me/shelf/horus-rising', route => route.fulfill({
    status: 503,
    contentType: 'application/json',
    headers: { 'Cache-Control': 'no-store' },
    body: JSON.stringify({
      error: { code: 'SERVICE_UNAVAILABLE', message: '服务暂时不可用，请稍后重试。' },
      requestId: 'e2e-injected-shelf-write-failure',
    }),
  }), { times: 1 });
  const unavailable = page.waitForResponse(matches('/api/v1/me/shelf/horus-rising', 'PUT'));
  await page.locator('#status-horus-rising').selectOption('want');
  expect((await unavailable).status()).toBe(503);
  await expect(page.locator('.shelf-result-error[role="alert"]')).toContainText('服务暂时不可用');
  await expect(page.locator('#status-horus-rising')).toHaveValue('read');
  await expect(page.locator('.shelf-storage-note')).toContainText('账户书架');
  expect(await page.evaluate(key => localStorage.getItem(key), SHELF_KEY)).toBe(visitorSnapshot);
  const unchanged = (await getShelf(context)).items[0];
  expect(unchanged.status).toBe('read');
  expect(unchanged.version).toBe(latest.version);

  const removed = page.waitForResponse(matches('/api/v1/me/shelf/horus-rising', 'DELETE'));
  await page.getByRole('button', { name: '从书架移除 Horus Rising', exact: true }).click();
  const removal = await removed;
  expect(removal.status()).toBe(204);
  expect(new URL(removal.url()).searchParams.get('expectedVersion')).toBe(String(latest.version));
  await expect(page.locator('.shelf-card')).toHaveCount(0);
  expect((await getShelf(context)).total).toBe(0);
  await logout(page);
  await page.goto('/shelf');
  await expect(page.locator('.shelf-card')).toHaveCount(1);
  await expect(page.locator('#status-false-gods')).toHaveValue('want');
  expect(await page.evaluate(key => localStorage.getItem(key), SHELF_KEY)).toBe(visitorSnapshot);
});

test('logout still clears another tab when a focus refresh supersedes the original request', async ({ context, page }) => {
  await register(page, credentials());
  await addThroughUi(page, 'horus-rising', true);
  const otherPage = await context.newPage();
  let releaseReply!: () => void;
  const replyGate = new Promise<void>(resolve => { releaseReply = resolve; });
  let finishInterception!: () => void;
  const interceptionFinished = new Promise<void>(resolve => { finishInterception = resolve; });
  let interceptionStarted = false;
  let upstreamStatus: number | null = null;
  const logoutRoute = '**/api/v1/auth/logout';

  try {
    await otherPage.goto('/shelf');
    await expect(otherPage.locator('.shelf-storage-note')).toContainText('账户书架');
    await expect(otherPage.locator('.shelf-card')).toHaveCount(1);
    await expect(otherPage.locator('.header-account')).toHaveText('账户');
    // Settle normal activation first. The later synthetic focus must occur in flight.
    await page.bringToFront();
    await page.goto('/account');
    await expect(page.getByRole('button', { name: '退出登录', exact: true })).toBeVisible();
    await otherPage.evaluate(() => {
      document.documentElement.dataset.e2eFocusEvents = '0';
      window.addEventListener('focus', () => {
        const root = document.documentElement;
        root.dataset.e2eFocusEvents = String(Number(root.dataset.e2eFocusEvents ?? '0') + 1);
      });
    });

    await page.route(logoutRoute, async route => {
      interceptionStarted = true;
      try {
        // The API really revokes the session; only delivery to the UI is delayed.
        const actual = await route.fetch({ timeout: 10_000 });
        upstreamStatus = actual.status();
        await replyGate;
        await route.fulfill({ response: actual });
      } catch {
        // Never emit a transport exception that could contain request credentials.
        await route.abort('failed').catch(() => undefined);
      } finally {
        finishInterception();
      }
    });
    await page.getByRole('button', { name: '退出登录', exact: true }).click();
    await expect.poll(() => upstreamStatus).toBe(204);
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await expect(otherPage.locator('.header-account')).toHaveText('账户');
    await expect(otherPage.locator('.shelf-card')).toHaveCount(1);

    const delivered = page.waitForResponse(matches('/api/v1/auth/logout', 'POST'));
    releaseReply();
    expect((await delivered).status()).toBe(204);
    await expect(otherPage.locator('.header-account')).toHaveText('登录');
    await expect(otherPage.locator('.shelf-storage-note')).toContainText('本机书架');
    await expect(otherPage.locator('.shelf-card')).toHaveCount(0);
    expect(await otherPage.evaluate(() => document.documentElement.dataset.e2eFocusEvents)).toBe('0');
    await expect(page.getByLabel('用户名', { exact: true })).toBeVisible();
  } finally {
    releaseReply();
    await page.unroute(logoutRoute);
    if (interceptionStarted) await interceptionFinished;
    await otherPage.close();
  }
});

test('a session request that never responds reaches a retryable timeout and recovers', async ({ page }) => {
  // Exercise the production 15-second deadline without a separate test-only setting.
  test.setTimeout(45_000);
  let releaseRequest!: () => void;
  const requestGate = new Promise<void>(resolve => { releaseRequest = resolve; });
  let finishInterception!: () => void;
  const interceptionFinished = new Promise<void>(resolve => { finishInterception = resolve; });
  let interceptionStarted = false;
  const sessionRoute = '**/api/v1/auth/session';

  await page.route(sessionRoute, async route => {
    interceptionStarted = true;
    try {
      // No response or network error is delivered until the client deadline fires.
      await requestGate;
      await route.abort('timedout').catch(() => undefined);
    } finally {
      finishInterception();
    }
  }, { times: 1 });
  try {
    await page.goto('/account');
    await expect.poll(() => interceptionStarted).toBe(true);
    await expect(page.locator('.account-error[role="alert"]')).toContainText(
      '账户服务响应超时，请重试。', { timeout: 20_000 },
    );
    await expect(page.locator('.account-panel')).toHaveAttribute('aria-busy', 'false');
    const retry = page.getByRole('button', { name: '重新检查登录状态', exact: true });
    await expect(retry).toBeEnabled();
    releaseRequest();
    await interceptionFinished;
    await page.unroute(sessionRoute);
    const recovered = page.waitForResponse(matches('/api/v1/auth/session', 'GET'));
    await retry.click();
    expect((await recovered).status()).toBe(200);
    await expect(page.locator('.account-error[role="alert"]')).toHaveCount(0);
    await expect(page.locator('form').getByRole('button', { name: '登录', exact: true })).toBeEnabled();
    await expect(page.locator('.account-panel')).toHaveAttribute('aria-busy', 'false');
  } finally {
    releaseRequest();
    await page.unroute(sessionRoute);
    if (interceptionStarted) await interceptionFinished;
  }
});

test('a sign-in on a second tab closes opted-in guest content and prevents reuse of shared positions', async ({page,context}) => {
  await page.goto('/reader');
  const remember = (tab: Page) => tab.getByRole('checkbox', {name:'在本机记住进度和书签'});
  const button = (tab: Page, name: string) => tab.getByRole('button', {name, exact:true});
  const openText = (tab: Page) => tab.locator('input[type=file]').setInputFiles({name:'guest.txt',mimeType:'text/plain',buffer:Buffer.from('第一章\nReaderText-8237-A\n第二章\n另一段')});
  await remember(page).check();
  await openText(page);
  await button(page, '下一页').click();
  const guestRecord = await page.evaluate(() => Object.entries(localStorage).filter(([key])=>key.startsWith('loreatlas.reader.')));
  expect(guestRecord).toHaveLength(1);
  const other = await context.newPage();
  await register(other,credentials());
  await expect(page.getByRole('article')).toHaveCount(0);
  await expect(remember(page)).toBeDisabled();
  await openText(page);
  await expect(page.getByRole('article')).toContainText('ReaderText-8237-A');
  await button(page,'添加书签').click();
  expect(await page.evaluate(() => Object.entries(localStorage).filter(([key])=>key.startsWith('loreatlas.reader.')))).toEqual(guestRecord);
});
