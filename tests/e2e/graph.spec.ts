import { expect, test } from '@playwright/test';

type GraphResponse = {
  kind: string; rootEntityId: string; depth: number; category: string | null; truncated: boolean;
  nodes: { id: string; recordId: string; kind: string; categories: string[]; category: string | null }[];
  edges: { source: string; target: string; evidenceIds: string[] }[];
  sources: { id: string; url: string }[];
  counts: { works: number; entities: number; relations: number };
};
const graphResponse = (entity: string, depth = '2') => (response: { url(): string }) => {
  const url = new URL(response.url());
  return url.pathname === '/api/v1/graph' && url.searchParams.get('entity') === entity && url.searchParams.get('depth') === depth;
};

test('graph explorer follows real book evidence and expands only within the chosen world', async ({ page }) => {
  await page.goto('/graph');
  await expect(page.getByRole('heading', { name: '选择一个人物或派系作为起点', exact: true })).toBeVisible();
  await page.getByLabel('世界背景', { exact: true }).selectOption('30k');
  const pending = page.waitForResponse(graphResponse('horus-lupercal'));
  await page.getByLabel('人物或派系起点', { exact: true }).selectOption('horus-lupercal');
  const response = await pending;
  expect(response.status()).toBe(200);
  const graph = await response.json() as GraphResponse;
  expect(graph.kind).toBe('bibliographic');
  expect(graph.counts.works).toBeGreaterThan(0);
  const view = page.getByTestId('bibliographic-graph');
  await expect(view).toHaveAttribute('data-root-entity', 'horus-lupercal');
  await expect(view.locator('.graph-work-card')).toHaveCount(graph.counts.works);
  await expect(view.locator('.graph-relation-sources a').first()).toHaveAttribute('href', /^https:\/\//);
  await expect(view.locator('.graph-visual-note')).toContainText('同书出现不表示盟友');
  expect(graph.nodes.filter(node => node.kind === 'work').every(node => node.category === '30k')).toBe(true);
  const oneHop = page.waitForResponse(graphResponse('horus-lupercal', '1'));
  await page.getByLabel('展开范围', { exact: true }).selectOption('1');
  const direct = await (await oneHop).json() as GraphResponse;
  expect(direct.counts.entities).toBe(1);
  await expect(view.locator('.graph-node-character,.graph-node-faction')).toHaveCount(0);
  await view.locator('.graph-work-heading').first().getByRole('link', { name: '作品详情', exact: true }).click();
  await expect(page.getByRole('link', { name: '查看书目图谱', exact: true })).toBeVisible();
});

test('narrow screen graph retains source access and discloses result truncation', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  const pending = page.waitForResponse(graphResponse('gotrek-gurnisson'));
  await page.goto('/graph?entity=gotrek-gurnisson&category=fantasy&depth=2&limit=1');
  const graph = await (await pending).json() as GraphResponse;
  expect(graph.truncated).toBe(true);
  await expect(page.locator('.graph-truncation')).toContainText('尚有作品或关联未显示');
  await expect(page.locator('.graph-work-card')).toHaveCount(1);
  await expect(page.locator('.graph-relation-sources a').first()).toHaveAttribute('href', /^https:\/\//);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1)).toBe(true);
  const rootChange = page.waitForResponse(graphResponse('felix-jaeger'));
  await page.locator('.graph-relation-name').getByRole('button', { name: '以菲利克斯·耶格尔为起点查看图谱' }).click();
  const next = await (await rootChange).json() as GraphResponse;
  expect(next.category).toBe('fantasy');
  await expect(page.getByTestId('bibliographic-graph')).toHaveAttribute('data-root-entity', 'felix-jaeger');
});

test('a delayed graph cannot replace the current selection and unknown roots stay explicit', async ({ page }) => {
  let release!: () => void;
  let captured!: () => void;
  const held = new Promise<void>(resolve => { release = resolve; });
  const obtained = new Promise<void>(resolve => { captured = resolve; });
  await page.route('**/api/v1/graph?**', async route => {
    if (new URL(route.request().url()).searchParams.get('entity') !== 'horus-lupercal') return route.continue();
    const response = await route.fetch();
    captured();
    await held;
    await route.fulfill({ response }).catch(() => {});
  });
  try {
    await page.goto('/graph?entity=horus-lupercal&category=30k');
    await obtained;
    const newer = page.waitForResponse(graphResponse('magnus-the-red'));
    await page.getByLabel('人物或派系起点', { exact: true }).selectOption('magnus-the-red');
    expect((await newer).status()).toBe(200);
    await expect(page.getByTestId('bibliographic-graph')).toHaveAttribute('data-root-entity', 'magnus-the-red');
    release();
    await page.unrouteAll({ behavior: 'wait' });
    await expect(page.getByTestId('bibliographic-graph')).toHaveAttribute('data-root-entity', 'magnus-the-red');
  } finally { release(); }
  await page.goto('/graph?entity=not-a-catalogue-entity&category=30k');
  await expect(page.getByRole('alert').filter({ hasText: '没有找到这个人物或派系' })).toBeVisible();
  await expect(page.getByTestId('bibliographic-graph')).toHaveCount(0);
});
