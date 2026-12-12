import { expect, test, type Page } from '@playwright/test';
import { samplePdf } from '../../apps/web/tests/pdf-fixture.mjs';

const choose = (page: Page, buffer = samplePdf(), name = 'PrivatePdf-8237.pdf') =>
  page.locator('input[type=file]').setInputFiles({ name, mimeType: 'application/pdf', buffer });
const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true });
const remember = (page: Page) => page.getByRole('checkbox', { name: '在本机记住进度和书签' });
const storage = (page: Page) => page.evaluate(() => JSON.stringify([localStorage, sessionStorage]));
const visiblePage = (page: Page, n: number) => page.getByRole('img', { name: `PDF 第 ${n} 页` });

test('self-hosted PDF preserves privacy, locates a box, searches pages and keeps the scan as an image', async ({ page, context }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto('/reader');
  const origin = new URL(page.url()).origin;
  const leaks: string[] = [];
  const workers: string[] = [];
  page.on('worker', worker => workers.push(worker.url()));
  page.on('dialog', dialog => { leaks.push('script'); void dialog.dismiss(); });
  await context.route('**/*', route => {
    const request = route.request();
    const url = new URL(request.url());
    if ((url.protocol.startsWith('http') && url.origin !== origin)
      || [url.href, JSON.stringify(request.headers()), request.postData() ?? ''].some(s => /(?:Private|Search)Pdf-8237/i.test(s))) {
      leaks.push(request.method());
      return route.abort();
    }
    return route.continue();
  });
  const before = await storage(page);
  await choose(page);
  const image = visiblePage(page, 1);
  await expect(image).toBeVisible();
  expect(workers.some(url => url.startsWith(origin + '/pdfjs/'))).toBe(true);
  await expect(page.locator('iframe,object,embed,a[href*="example.invalid"]')).toHaveCount(0);
  await button(page, '框选定位').click();
  await image.scrollIntoViewIfNeeded();
  const box = (await image.boundingBox())!;
  await page.mouse.move(box.x + box.width * .04, box.y + box.height * .04);
  await page.mouse.down();
  await page.mouse.move(box.x + box.width * .45, box.y + box.height * .13, { steps: 3 });
  await page.mouse.up();
  await button(page, '文本重排').click();
  await expect(page.getByRole('article').locator('mark')).toContainText('PrivatePdf-8237');
  await page.getByRole('searchbox', { name: '搜索全文' }).fill('SearchPdf-8237');
  await button(page, '查找').click();
  await expect(page.getByRole('combobox', { name: '搜索结果' })).toContainText('第 2 页');
  await expect(page.getByRole('article').locator('mark')).toContainText('SearchPdf-8237');
  await button(page, '原页').click();
  await expect(visiblePage(page, 2)).toBeVisible();
  await button(page, '放大').click();
  await expect(page.getByText('125%', { exact: true })).toBeVisible();
  await button(page, '下一页').click();
  await expect(visiblePage(page, 3)).toBeVisible();
  await expect(page.getByText(/未检测到文本层/)).toBeVisible();
  await expect(button(page, '文本重排')).toBeDisabled();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1)).toBe(true);
  await button(page, '关闭文件').click();
  await expect(page.locator('canvas')).toHaveCount(0);
  expect(await storage(page)).toBe(before);
  expect(leaks).toEqual([]);
});

test('a protected file can be replaced, and only opted-in visitors resume PDF page bookmarks', async ({ page }) => {
  await page.goto('/reader');
  await choose(page, samplePdf({ protectedFile: true }));
  await expect(page.getByRole('main').getByRole('alert')).toContainText('加密');
  await remember(page).check();
  await choose(page);
  await expect(visiblePage(page, 1)).toBeVisible();
  await page.getByRole('spinbutton', { name: '跳至页码' }).fill('2');
  await button(page, '跳转').click();
  await expect(visiblePage(page, 2)).toBeVisible();
  await button(page, '添加书签').click();
  await expect(button(page, '移除书签')).toBeVisible();
  await button(page, '关闭文件').click();
  expect(await storage(page)).not.toMatch(/PrivatePdf-8237|SearchPdf-8237/);
  await remember(page).check();
  await choose(page, samplePdf(), 'renamed.pdf');
  await expect(visiblePage(page, 2)).toBeVisible();
  await expect(button(page, '移除书签')).toBeVisible();
  await button(page, '清除本书记录').click();
  await button(page, '确认清除').click();
  await button(page, '关闭文件').click();
  await remember(page).check();
  await choose(page);
  await expect(visiblePage(page, 1)).toBeVisible();
});
