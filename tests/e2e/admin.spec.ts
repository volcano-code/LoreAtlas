import { readFileSync } from 'node:fs';
import { randomUUID } from 'node:crypto';
import { expect, test } from '@playwright/test';
const seed = JSON.parse(readFileSync('data/catalogue.v1.json', 'utf8'));
const seedWorkCount = seed.works.length;

// Credentials must never enter saved browser traces or screenshots.
test.use({ trace: 'off', screenshot: 'off' });

test('rejects wrong token without storing it in browser persistence', async ({ page }) => {
  await page.goto('/admin');
  const invalid = 'invalid-administrator-token-for-a-local-test';
  await page.getByLabel('管理员凭据', { exact: true }).fill(invalid);
  await page.getByRole('button', { name: '验证并读取记录' }).click();
  await expect(page.locator('.alert-error[role="alert"]')).toBeVisible();
  const stored = await page.evaluate(() => JSON.stringify({ ...localStorage, ...sessionStorage }));
  expect(stored).not.toContain(invalid);
  await page.reload();
  await expect(page.getByLabel('管理员凭据', { exact: true })).toHaveValue('');
});

test('replays an authenticated import without duplicate data', async ({ page }) => {
  const token = process.env.LOREATLAS_ADMIN_TOKEN;
  test.skip(!token, 'Requires a local administrator token; no default credential exists.');
  // Review tests restore the same public catalogue through hydrated records,
  // whose child-array order may differ from raw import order. Establish this
  // test's exact fixture before asserting a byte-identical no-op import. A
  // unique version also avoids replaying an earlier test run's historical job.
  const fixture = { ...seed, datasetVersion: `e2e-admin-${randomUUID()}` };
  const importFixture = async (data: unknown) => {
    const response = await page.request.post('/api/v1/admin/imports', {
      headers: { 'X-Admin-Token': token!, 'Idempotency-Key': `admin-fixture-${randomUUID()}` }, data,
    }).catch(() => { throw new Error('The administrator import fixture request did not complete.'); });
    expect(response.status()).toBe(200);
    expect((await response.json()).created).toBe(0);
  };
  try {
    await importFixture(fixture);
    await page.goto('/admin');
    await page.getByLabel('管理员凭据', { exact: true }).fill(token!);
    await page.locator('#dataset-file').setInputFiles({
      name: 'isolated-import-fixture.json', mimeType: 'application/json', buffer: Buffer.from(JSON.stringify(fixture)),
    });
    const submit = async () => {
      const response = page.waitForResponse(r => r.url().endsWith('/api/v1/admin/imports') && r.request().method() === 'POST');
      await page.getByRole('button', { name: '校验并导入' }).click();
      const result = await (await response).json();
      await expect(page.locator('.alert-success')).toContainText('导入已完成');
      await expect(page.getByRole('button', { name: '校验并导入' })).toBeEnabled();
      return result;
    };
    const first = await submit();
    const second = await submit();
    expect(first.jobId).toBe(second.jobId);
    expect(first.created).toBe(0);
    expect(first.updated).toBe(0);
    expect(first.unchanged).toBe(seedWorkCount);
    await page.reload();
    await expect(page.getByLabel('管理员凭据', { exact: true })).toHaveValue('');
  } finally {
    await importFixture(seed);
  }
});
