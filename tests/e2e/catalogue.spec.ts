import { readFileSync } from 'node:fs';
import { expect, test } from '@playwright/test';
const seedWorkCount = JSON.parse(readFileSync('data/catalogue.v1.json', 'utf8')).works.length;

test('home uses live statistics and opens all four categories', async ({ page }) => {
  await page.goto('/');
  await expect(page.locator('.hero-stats strong').first()).toHaveText(String(seedWorkCount));
  await expect(page.locator('.world-card')).toHaveCount(4);
  await expect(page.locator('.world-card').filter({ hasText: '中古战锤' })).toContainText('8 部作品');
  await expect(page.locator('.hero')).toContainText('从一个名字');
  await page.locator('.world-card.world-fantasy').click();
  await expect(page).toHaveURL(/category=fantasy/);
  await expect(page.locator('.results-toolbar')).toContainText('8');
});

test('category and Chinese filters survive reload and never relax an empty result', async ({ page }) => {
  await page.goto('/catalog?category=fantasy');
  await expect(page.locator('.results-toolbar')).toContainText('8');
  await page.getByRole('checkbox', { name: '仅显示已核实中文译本' }).check();
  await expect(page).toHaveURL(/chineseOnly=true/);
  await expect(page.locator('.results-toolbar')).toContainText('0');
  await page.reload();
  await expect(page.getByRole('checkbox', { name: '仅显示已核实中文译本' })).toBeChecked();
  await expect(page.locator('.results-toolbar')).toContainText('0');
});

test('Chinese alias search opens the sourced edition detail', async ({ page }) => {
  await page.goto('/catalog');
  await page.getByLabel('搜索书名、作者、人物或派系').fill('荷鲁斯崛起');
  await page.getByRole('button', { name: '搜索', exact: true }).click();
  await expect(page.locator('.results-toolbar')).toContainText('1');
  await page.locator('.catalog-book-grid').getByRole('link', { name: /荷鲁斯崛起/ }).first().click();
  await expect(page).toHaveURL(/\/works\/horus-rising/);
  await expect(page.getByRole('heading', { level: 1 })).toContainText('荷鲁斯崛起');
  await expect(page.locator('.edition-list')).toContainText('9787534188541');
  await expect(page.locator('.source-list a').first()).toHaveAttribute('href', /^https:\/\//);
  await expect(page.locator('.detail-summary').getByRole('link', { name: '查看授权原件' })).toBeVisible();
});

test('local bookshelf persists read state and exclusions reach the workflow', async ({ page }) => {
  await page.goto('/works/horus-rising');
  await page.getByRole('button', { name: '加入我的书架' }).click();
  await page.goto('/shelf');
  await expect(page.locator('.shelf-card')).toHaveCount(1);
  await page.locator('#status-horus-rising').selectOption('read');
  await page.reload();
  await expect(page.locator('#status-horus-rising')).toHaveValue('read');
  await page.goto('/recommend');
  await page.getByLabel('你想读怎样的故事？').fill('30K 荷鲁斯，只要中文');
  const response = page.waitForResponse(r => r.url().endsWith('/agent/v1/recommendations') && r.request().method() === 'POST');
  await page.getByRole('button', { name: '生成候选书单' }).click();
  const result = await (await response).json();
  expect(result.constraints.excludeWorkIds).toContain('horus-rising');
  expect(result.items.every((item: { work: { id: string } }) => item.work.id !== 'horus-rising')).toBeTruthy();
});

test('recommendation respects natural language Chinese and maximum-one constraints', async ({ page }) => {
  await page.goto('/recommend');
  await page.getByLabel('你想读怎样的故事？').fill('30K 荷鲁斯，只要中文，最多一本');
  await page.getByLabel('推荐数量', { exact: true }).selectOption('5');
  await page.getByRole('button', { name: '生成候选书单' }).click();
  await expect(page.getByRole('heading', { name: '找到 1 部候选作品' })).toBeVisible();
  await expect(page.locator('.recommend-card')).toHaveCount(1);
  await expect(page.locator('.recommend-reason')).toContainText('已核实中文译本');
});

test('missing Chinese edition yields an honest empty result', async ({ page }) => {
  await page.goto('/recommend');
  await page.getByLabel('你想读怎样的故事？').fill('40k 艾森霍恩，只要中文');
  await page.getByRole('button', { name: '生成候选书单' }).click();
  await expect(page.getByRole('heading', { name: '暂未找到符合条件的作品' })).toBeVisible();
  await expect(page.locator('.result-warnings')).toContainText('未自动放宽筛选');
  await expect(page.locator('.recommend-card')).toHaveCount(0);
});

test('workflow network failure preserves a useful catalogue route', async ({ page }) => {
  await page.route('**/agent/v1/recommendations', route => route.abort('failed'));
  await page.goto('/recommend');
  await page.getByLabel('你想读怎样的故事？').fill('30K 荷鲁斯');
  await page.getByRole('button', { name: '生成候选书单' }).click();
  await expect(page.getByRole('heading', { name: '本次查询尚未完成' })).toBeVisible();
  await page.getByRole('link', { name: '先浏览书库' }).click();
  await expect(page.locator('.results-toolbar')).toContainText(String(seedWorkCount));
});

test('mobile pages have no document-wide horizontal overflow', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  for (const route of ['/', '/catalog?category=30k', '/works/horus-rising', '/recommend', '/shelf']) {
    await page.goto(route);
    await expect(page.locator('h1')).toBeVisible();
    await expect.poll(() => page.evaluate(() => document.fonts.status)).toBe('loaded');
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1), route).toBeTruthy();
    if (route.startsWith('/catalog')) {
      const label = await page.locator('.filter-panel .checkbox-label').boundingBox();
      expect(label).not.toBeNull();
      // Keep the Chinese filter readable instead of a one-character-wide column.
      expect(label!.height).toBeLessThan(80);
      expect(label!.width).toBeGreaterThan(120);
    }
  }
});
