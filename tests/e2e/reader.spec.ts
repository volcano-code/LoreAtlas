import { expect, test, type Page } from '@playwright/test';

// All names and text are synthetic. The ASCII markers remain visible even in
// URL-encoded queries, form data and JSON surrounded by Chinese text.
const name = 'ReaderFile-8237.txt';
const renamed = 'ReaderCopy-8237.txt';
const text = [
  '第一章 雨声', 'ReaderText-8237-A <em>仍是普通文字</em>',
  '第二章 云层', 'ReaderText-8237-B 雨停了。',
  '第三章 晴天', 'ReaderText-8237-C 云散了。',
].join('\r\n');
const privateMarker = /Reader(?:Text|File|Copy)-8237/;

const openText = (page: Page, filename = name, body = text) =>
  page.locator('input[type=file]').setInputFiles({ name: filename, mimeType: 'text/plain', buffer: Buffer.from(body, 'utf8') });
const remember = (page: Page) => page.getByRole('checkbox', { name: '在本机记住进度和书签' });
const button = (page: Page, label: string) => page.getByRole('button', { name: label, exact: true });
const bookmarks = (page: Page) => page.getByRole('combobox', { name: /书签/ });
const storage = (page: Page) => page.evaluate(() => JSON.stringify([localStorage, sessionStorage, document.cookie]));

test('local TXT reading is temporary by default and renders markup as text on a narrow screen', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto('/reader');
  await expect(remember(page)).not.toBeChecked();
  const before = await storage(page);
  await openText(page);
  const article = page.getByRole('article');
  await expect(article).toContainText('<em>仍是普通文字</em>');
  await expect(article.locator('em')).toHaveCount(0);
  await button(page, '下一页').click();
  await expect(article).toContainText('ReaderText-8237-B');
  await button(page, '添加书签').click();
  await expect(button(page, '移除书签')).toBeVisible();
  await expect.poll(() => page.evaluate(() => document.fonts.status)).toBe('loaded');
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1)).toBe(true);
  expect(await storage(page)).toBe(before);
  await button(page, '关闭文件').click();
  await expect(article).toHaveCount(0);
  expect(await storage(page)).toBe(before);
  await page.reload();
  await openText(page);
  await expect(article).toContainText('ReaderText-8237-A');
  await expect(bookmarks(page).locator('option[value="1"]')).toHaveCount(0);
});

test('opted-in progress and bookmarks follow content across renames without storing or sending file text', async ({ page }) => {
  let sentPrivateData = false;
  page.on('request', request => {
    // Ignore unrelated session checks, prefetches and asset requests.
    if ([request.url(), JSON.stringify(request.headers()), request.postData() ?? ''].some(value => privateMarker.test(value))) {
      sentPrivateData = true;
    }
  });
  await page.goto('/reader');
  await remember(page).check();
  await openText(page);
  const article = page.getByRole('article');
  await expect(article).toContainText('ReaderText-8237-A');
  const chapters = page.getByRole('combobox', { name: /章节/ });
  const lastChapter = chapters.locator('option').filter({ hasText: '晴天' });
  await chapters.selectOption({ label: await lastChapter.innerText() });
  await expect(article).toContainText('ReaderText-8237-C');
  await button(page, '添加书签').click();
  await button(page, '上一页').click();
  await expect(article).toContainText('ReaderText-8237-B');
  expect(await storage(page)).not.toMatch(privateMarker);

  await page.reload();
  await expect(article).toHaveCount(0);
  await remember(page).check();
  await openText(page, renamed);
  await expect(article).toContainText('ReaderText-8237-B');
  await bookmarks(page).selectOption('2');
  await expect(article).toContainText('ReaderText-8237-C');
  await expect(button(page, '移除书签')).toBeVisible();
  await button(page, '关闭文件').click();
  await remember(page).check();
  // Same name and byte count, different content.
  await openText(page, renamed, text.replace('8237-A', '8237-D'));
  await expect(article).toContainText('ReaderText-8237-D');
  await expect(bookmarks(page).locator('option[value="2"]')).toHaveCount(0);
  await button(page, '关闭文件').click();
  await remember(page).check();
  await openText(page);
  await expect(article).toContainText('ReaderText-8237-C');
  await button(page, '移除书签').click();
  await expect(bookmarks(page).locator('option[value="2"]')).toHaveCount(0);
  expect(await storage(page)).not.toMatch(privateMarker);
  expect(sentPrivateData).toBe(false);
});

test('an invalid UTF-8 file produces a local alert and a valid selection recovers', async ({ page }) => {
  await page.goto('/reader');
  await page.locator('input[type=file]').setInputFiles({ name, mimeType: 'text/plain', buffer: Buffer.from([0xc3, 0x28]) });
  const alert = page.getByRole('main').getByRole('alert');
  await expect(alert).toBeVisible();
  await expect(page.getByRole('article')).toHaveCount(0);
  await openText(page);
  await expect(page.getByRole('article')).toContainText('ReaderText-8237-A');
  await expect(alert).toHaveCount(0);
});

test('keyboard paging, display controls and forgetting a file do not change the bookshelf', async ({ page }) => {
  await page.goto('/shelf');
  await page.getByRole('link', { name: '本机阅读', exact: true }).click();
  await remember(page).check();
  await openText(page);
  const article = page.getByRole('article');
  await expect(article).toBeFocused();
  await page.keyboard.press('ArrowRight');
  await expect(article).toContainText('ReaderText-8237-B');
  await button(page, '添加书签').click();
  const size = await article.evaluate(node => parseFloat(getComputedStyle(node).fontSize));
  await button(page, '增大字号').click();
  await expect(article).toHaveCSS('font-size', (size + 2) + 'px');
  await button(page, '纸色').click();
  await expect(button(page, '夜读')).toBeVisible();
  await button(page, '清除本书记录').click();
  await button(page, '确认清除').click();
  await expect(page.getByRole('status')).toContainText('已清除');
  await button(page, '下一页').click();
  await button(page, '关闭文件').click();
  await remember(page).check();
  await openText(page);
  await expect(article).toContainText('ReaderText-8237-A');
  await expect(bookmarks(page)).toBeDisabled();
  await button(page, '关闭文件').click();
  await page.getByRole('link', {name:'返回我的书架'}).click();
  await expect(page.locator('.shelf-card')).toHaveCount(0);
});

test('a browser refusing progress storage keeps the book usable without claiming it is saved', async ({ page }) => {
  await page.goto('/works/horus-rising');
  await page.getByRole('link', { name: '打开本机 TXT、EPUB 或 PDF 文件' }).click();
  await remember(page).check();
  await page.evaluate(() => {
    Storage.prototype.setItem = () => { throw new DOMException('storage restricted', 'QuotaExceededError'); };
  });
  await openText(page);
  await button(page, '下一页').click();
  await expect(page.getByRole('article')).toContainText('ReaderText-8237-B');
  await expect(page.getByRole('status')).toContainText('本机存储不可用');
  await button(page, '添加书签').click();
  await button(page, '上一页').click();
  await bookmarks(page).selectOption('1');
  await expect(button(page, '移除书签')).toBeVisible();
  expect(await storage(page)).not.toMatch(privateMarker);
});

test('clearing a saved book stops another tab from restoring its old bookmarks', async ({ page, context }) => {
  const other = await context.newPage();
  for (const tab of [page, other]) {
    await tab.goto('/reader');
    await remember(tab).check();
    await openText(tab);
    await expect(tab.getByRole('article')).toBeVisible();
  }
  await button(page, '添加书签').click();
  await expect(button(other, '移除书签')).toBeVisible();
  await button(other, '下一页').click();
  await expect(page.getByRole('article')).toContainText('ReaderText-8237-A');
  await button(page, '清除本书记录').click();
  await button(page, '确认清除').click();
  await expect(other.getByRole('status')).toContainText('临时阅读');
  await button(other, '下一页').click();
  await other.close();
  await page.reload();
  await remember(page).check();
  await openText(page);
  await expect(page.getByRole('article')).toContainText('ReaderText-8237-A');
  await expect(bookmarks(page)).toBeDisabled();
});

async function seedOldPosition(page: Page, body: string, record: string) {
  const key = await page.evaluate(async ({body,record}) => {
    const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(body));
    const id = Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2,'0')).join('');
    const old = 'loreatlas.reader.v1.' + id;
    localStorage.setItem(old,record);
    return old;
  }, {body,record});
  return {old:key, next:key.replace('.v1.', '.v2.')};
}

test('v1 continuation bookmark migrates to a stable grapheme across screens, reflow and reopen', async ({page}) => {
  const body = '第一章 旧书\n' + '青'.repeat(1200) + '云端' + '水'.repeat(980);
  await page.setViewportSize({width:390,height:844});
  await page.goto('/reader');
  const {old,next} = await seedOldPosition(page,body,JSON.stringify({page:1,bookmarks:[1]}));
  await remember(page).check();
  await openText(page,name,body);
  await expect(page.getByRole('article')).toContainText('云端');
  const saved = () => page.evaluate(key => JSON.parse(localStorage.getItem(key) ?? 'null'),next);
  const expected = {spineIndex:0,blockId:0,graphemeOffset:1200};
  expect(await saved()).toEqual({anchor:expected,bookmarks:[expected]});
  expect(await page.evaluate(key=>localStorage.getItem(key),old)).toBeNull();
  await expect(button(page,'移除书签')).toBeVisible();
  const narrow = await page.getByText(/^第 \d+ \/ \d+ 页$/).innerText();
  await page.setViewportSize({width:1280,height:900});
  await expect(page.getByText(/^第 \d+ \/ \d+ 页$/)).not.toHaveText(narrow);
  await button(page,'增大字号').click();
  await expect(page.getByRole('article')).toContainText('云端');
  await button(page,'上一页').click();
  await bookmarks(page).selectOption({index:1});
  await expect(page.getByRole('article')).toContainText('云端');
  await page.reload();
  await remember(page).check();
  await openText(page,renamed,body);
  await expect(page.getByRole('article')).toContainText('云端');
  expect(await saved()).toEqual({anchor:expected,bookmarks:[expected]});
  await button(page,'清除本书记录').click();
  await button(page,'确认清除').click();
  expect(await saved()).toBeNull();
  expect(await page.evaluate(key=>localStorage.getItem(key),old)).toBeNull();
});

test('uncertain old positions require an explicit reset instead of overwriting bookmarks', async ({page}) => {
  await page.goto('/reader');
  const raw = '{"page":88,"bookmarks":[1]}';
  const {old,next} = await seedOldPosition(page,text,raw);
  await remember(page).check();
  await openText(page);
  await expect(page.getByRole('status')).toContainText('无法定位');
  await button(page,'下一页').click();
  expect(await page.evaluate(key=>localStorage.getItem(key),old)).toBe(raw);
  expect(await page.evaluate(key=>localStorage.getItem(key),next)).toBeNull();
  await button(page,'清除本书记录').click();
  await button(page,'确认清除').click();
  expect(await page.evaluate(key=>localStorage.getItem(key),old)).toBeNull();
});

test('two marks on the same rendered page still return to different occurrences of the same text', async ({page}) => {
  const repeated = '序章\n这里有重复的一段。\n这里有重复的一段。';
  await page.goto('/reader');
  await remember(page).check();
  await openText(page, name, repeated);
  await button(page,'添加书签').click();
  const body = page.getByRole('article').locator('p');
  await body.nth(1).click({position:{x:35,y:16}});
  await expect(body.nth(1).locator('mark')).toHaveCount(1);
  await button(page,'添加书签').click();
  await expect(bookmarks(page).locator('option')).toHaveCount(3);
  await bookmarks(page).selectOption({index:1});
  await expect(body.nth(0).locator('mark')).toHaveCount(1);
  await bookmarks(page).selectOption({index:2});
  await expect(body.nth(1).locator('mark')).toHaveCount(1);
  await page.reload();
  await remember(page).check();
  await openText(page, renamed, repeated);
  await expect(body.nth(1).locator('mark')).toHaveCount(1);
  await expect(bookmarks(page).locator('option')).toHaveCount(3);
});

test('failed migration writes preserve the old record and use it in memory', async ({page}) => {
  await page.goto('/reader');
  const raw = '{"page":1,"bookmarks":[1]}';
  const {old,next} = await seedOldPosition(page,text,raw);
  await remember(page).check();
  await page.evaluate(() => {
    Storage.prototype.setItem = () => { throw new DOMException('quota', 'QuotaExceededError'); };
  });
  await openText(page);
  await expect(page.getByRole('article')).toContainText('ReaderText-8237-B');
  await expect(button(page,'移除书签')).toBeVisible();
  await expect(page.getByRole('status')).toContainText('本机存储不可用');
  await button(page,'下一页').click();
  expect(await page.evaluate(key=>localStorage.getItem(key),old)).toBe(raw);
  expect(await page.evaluate(key=>localStorage.getItem(key),next)).toBeNull();
  await button(page,'清除本书记录').click({timeout:2500});
  await button(page,'确认清除').click();
  expect(await page.evaluate(key=>localStorage.getItem(key),old)).toBeNull();
});

test('a chooser returning during session refresh waits for guest confirmation, then stays readable offline', async ({page}) => {
  await page.goto('/reader');
  await remember(page).check();
  const {next} = await seedOldPosition(page,text,'{"page":1,"bookmarks":[1]}');
  let resume!: () => void;
  const wait = new Promise<void>(resolve=>{resume = resolve;});
  const refresh = page.waitForRequest(r=>r.url().endsWith('/api/v1/auth/session'));
  await page.route('**/api/v1/auth/session',async route=>{await wait; await route.continue();},{times:1});
  await page.evaluate(()=>window.dispatchEvent(new Event("focus")));
  await refresh;
  await openText(page);
  await expect(remember(page)).toBeDisabled();
  resume();
  await expect(page.getByRole('article')).toContainText('ReaderText-8237-B');
  await expect(button(page,'移除书签')).toBeVisible();
  const before = await page.evaluate(key=>localStorage.getItem(key),next);
  await page.route('**/api/v1/auth/session',route=>route.abort());
  await page.evaluate(()=>window.dispatchEvent(new Event("focus")));
  await expect(page.getByRole('status')).toContainText('临时阅读');
  await button(page,'下一页').click();
  await expect(page.getByRole('article')).toContainText('ReaderText-8237-C');
  expect(await page.evaluate(key=>localStorage.getItem(key),next)).toBe(before);
});
