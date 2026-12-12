import { expect, test, type Page } from '@playwright/test';
import { randomBytes } from 'node:crypto';
import { samplePdf } from '../../apps/web/tests/pdf-fixture.mjs';
import { book } from '../../apps/web/tests/epub-fixture.mjs';

test.use({ trace: 'off', screenshot: 'off', video: 'off' });
const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true });
const choose = (page: Page, name: string, buffer: Buffer) =>
  page.locator('input[type=file]').setInputFiles({ name, buffer, mimeType: 'application/octet-stream' });
const confirm = (page: Page) => page.getByRole('checkbox', { name: /我有权上传/ }).check();

async function register(page: Page) {
  const origin = new URL(process.env.LOREATLAS_WEB_URL!).origin;
  const response = await page.request.post('/api/v1/auth/register', {
    headers: { Origin: origin },
    data: { username: 'doc_' + randomBytes(8).toString('hex'), password: randomBytes(24).toString('hex') },
  });
  expect(response.status()).toBe(201);
  await page.goto('/library');
  await expect(button(page, '上传至私有书库')).toBeEnabled();
}

test('guest library keeps all uploads behind login and links back to local reading', async ({page}) => {
  await page.goto('/library');
  await expect(page.getByRole('link', { name: '登录或创建账户', exact: true })).toBeVisible();
  await expect(page.locator('input[type=file]')).toHaveCount(0);
  await page.getByRole('link', { name: '继续本机阅读' }).click();
  await expect(page.getByRole('heading', { name: '本机阅读' })).toBeVisible();
});

test.describe('private encrypted library', () => {
  test.skip(process.env.LOREATLAS_LICENSED_IMPORT_E2E !== '1', 'Requires the disposable verification stack with a document key.');
  test('resumes only missing parts after network loss and reload, reads privately and removes the file', async ({page, browser}) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await register(page);
    const title = '断点验收';
    const buffer = Buffer.from('第一章\nSynthetic-8241\n' + ('x'.repeat(200) + '\n').repeat(10600));
    const sent: string[] = [];
    let interruptions = 0;
    await page.route('**/api/v1/imports/*/parts/*', route => {
      if (route.request().method() !== 'PUT') return route.continue();
      const n = route.request().url().split('/').at(-1)!;
      sent.push(n);
      if ((n === '1' || n === '2') && interruptions < Number(n)) {
        interruptions++;
        return route.abort('internetdisconnected');
      }
      return route.continue();
    });
    await page.getByLabel('书名').fill(title);
    await choose(page, 'Synthetic-8241.txt', buffer);
    await confirm(page);
    await button(page, '上传至私有书库').click();
    await expect(page.locator('p[role=alert]')).toContainText('连接中断');
    await page.reload();
    await expect(page.getByText(/已上传 1 \/ 3 片/)).toBeVisible();
    await expect(button(page, '打开阅读')).toHaveCount(0);
    await button(page, '续传').click();
    await choose(page, 'wrong.txt', Buffer.from('different'));
    await confirm(page);
    await button(page, '补传分片').click();
    await expect(page.locator('p[role=alert]')).toContainText('与原文件不同');
    await choose(page, 'renamed.txt', buffer);
    await button(page, '补传分片').click();
    await expect(page.locator('p[role=alert]')).toContainText('连接中断');
    await button(page, '补传分片').click();
    await expect(button(page, '打开阅读')).toBeVisible();
    expect(sent).toEqual(['0', '1', '1', '2', '2']);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1)).toBe(true);
    const {items} = await (await page.request.get('/api/v1/imports')).json();
    const path = `/api/v1/imports/${items[0].uploadId}/parts/0`;
    const other = await browser.newPage({ baseURL: process.env.LOREATLAS_WEB_URL });
    try {
      await register(other);
      await expect(other.getByText(title)).toHaveCount(0);
      expect((await other.request.get(path)).status()).toBe(404);
    } finally {
      await other.close();
    }
    await button(page, '打开阅读').click();
    await expect(page.locator('article[aria-labelledby="chapter-title"]')).toContainText('Synthetic-8241');
    await button(page, '关闭文件').click();
    expect(await page.evaluate(() => JSON.stringify([localStorage, sessionStorage]))).not.toMatch(/Synthetic-8241|断点验收/);
    page.once('dialog', dialog => dialog.accept());
    await button(page, '删除').click();
    await expect(page.getByText('文件已删除。')).toBeVisible();
    expect((await page.request.get(path)).status()).toBe(404);
    // A cookie can disappear without a focus or BroadcastChannel event.
    await page.context().clearCookies();
    await button(page, '刷新列表').click();
    await expect(page.getByRole('link', {name: '继续本机阅读'})).toBeVisible();
  });

  test('server-validated PDF and EPUB reopen from verified bytes and disappear on logout', async ({page}) => {
    await register(page);
    for (const [type, data] of [
      ['pdf', samplePdf()], ['epub', Buffer.from(await book({ body: '<p>PrivateBook-8243</p>' }).arrayBuffer())],
    ] as const) {
      const name = 'Original-' + type;
      await page.getByLabel('书名').fill(name);
      await choose(page, name + '.' + type, data);
      await confirm(page);
      await button(page, '上传至私有书库').click();
      const row = page.getByRole('article').filter({hasText: name});
      await row.getByRole('button', {name: type === 'pdf' ? '逐页阅读' : '逐章阅读'}).click({ timeout: 15000 });
      if (type === 'pdf') {
        await expect(page.getByRole('img',{name:'PDF 第 1 页'})).toBeVisible({timeout:10000});
        await button(page,'下一页').click();
        await expect(page.getByRole('img',{name:'PDF 第 2 页'})).toBeVisible({timeout:10000});
        await button(page,'重排本页文字').click();
        await expect(page.getByRole('article')).toContainText('SearchPdf-8237');
      } else await expect(page.getByRole('article')).toContainText('PrivateBook-8243',{timeout:10000});
      await button(page,'关闭阅读').click();
      await row.getByRole('button', {name: '打开阅读'}).click({ timeout: 15000 });
      if (type === 'pdf') await expect(page.getByRole('img', {name: 'PDF 第 1 页'})).toBeVisible();
      else await expect(page.locator('article[aria-labelledby="chapter-title"]')).toContainText('PrivateBook-8243');
      await button(page, '关闭文件').click();
    }
    await page.getByRole('article').filter({hasText: 'Original-epub'}).getByRole('button', {name: '打开阅读'}).click();
    await expect(page.locator('article[aria-labelledby="chapter-title"]')).toContainText('PrivateBook-8243');
    await page.context().clearCookies();
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await expect(page.getByRole('link', { name: '继续本机阅读' })).toBeVisible();
    await expect(page.getByText('PrivateBook-8243')).toHaveCount(0);
  });
});
