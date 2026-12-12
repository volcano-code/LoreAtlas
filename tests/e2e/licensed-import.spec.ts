import { createHash, randomUUID } from 'node:crypto';
import { expect, test } from '@playwright/test';

test.use({ trace: 'off', screenshot: 'off', video: 'off', serviceWorkers: 'block' });
test.skip(process.env.LOREATLAS_LICENSED_IMPORT_E2E !== '1', 'Only scripts/verify-stack.py enables publication.');

const imports = '/api/v1/imports';
const work = 'horus-rising';
const edition = 'horus-rising-en-9781836093145';
const publicList = imports + '?workId=' + work;

function isolatedStack(baseURL: string | undefined) {
  const { LOREATLAS_WEB_URL: web, LOREATLAS_CATALOGUE_URL: api, LOREATLAS_ADMIN_TOKEN: token,
    DATABASE_URL: database, SPRING_DATASOURCE_URL, SPRING_FLYWAY_URL } = process.env;
  const local = /^http:\/\/127\.0\.0\.1:\d{4,5}$/;
  if (!web || !api || !local.test(web) || !local.test(api) || web === api || web !== baseURL ||
      !database || !/^jdbc:postgresql:\/\/(?:127\.0\.0\.1|localhost|\[::1\])(?::\d+)?\/loreatlas_e2e$/.test(database) ||
      database !== SPRING_DATASOURCE_URL || database !== SPRING_FLYWAY_URL || !token || token.length < 32) {
    throw new Error('Publication requires the dedicated loopback verify-stack environment.');
  }
  return { web, api, token };
}

// Find even an incomplete upload if the browser failed before receiving its ID.
// Never delete by work, edition or list position. Never log authenticated request errors.
async function cleanup(api: string, token: string, title: string, sha256: string) {
  const options = { headers: { 'X-Admin-Token': token }, redirect: 'error' as const };
  try {
    const list = await fetch(api + imports, { ...options, signal: AbortSignal.timeout(5000) });
    if (!list.ok) throw new Error();
    for (const row of (await list.json()).items) {
      if (row.title !== title || row.sha256 !== sha256) continue;
      if (!/^[a-f0-9-]{36}$/.test(row.uploadId)) throw new Error();
      const result = await fetch(api + imports + '/' + row.uploadId, {
        ...options, method: 'DELETE', signal: AbortSignal.timeout(5000),
      });
      if (result.status !== 204 && result.status !== 404) throw new Error();
    }
  } catch {
    throw new Error('Could not verify cleanup of the synthetic licensed upload.');
  }
}

test('an isolated publisher can release and withdraw a synthetic TXT for anonymous reading', async ({ page, browser, baseURL }) => {
  test.setTimeout(60_000);
  page.setDefaultTimeout(10_000);
  const { web, api, token } = isolatedStack(baseURL);
  // The existing seed edition is only a foreign key in this disposable database.
  const marker = randomUUID();
  const title = '合成授权验收样本 ' + marker;
  const evidence = 'synthetic-evidence-' + marker;
  const text = 'Synthetic reading fixture ' + marker;
  const buffer = Buffer.from('第一章 合成样本\n' + text);
  const sha256 = createHash('sha256').update(buffer).digest('hex');

  await page.route(url => url.origin !== web, route => route.abort());
  await Promise.all([page.waitForResponse(web + '/api/v1/auth/session'), page.goto('/admin/library')]);
  const [authenticated] = await Promise.all([
    page.waitForResponse(web + imports),
    // Avoid a fill step containing the credential. Suppress any native GET
    // fallback and clear the password field immediately after form submission.
    page.getByLabel('管理员凭据', { exact: true }).evaluate((element, secret) => {
      const input = element as HTMLInputElement;
      const form = input.form!;
      form.addEventListener('submit', event => event.preventDefault(), { once: true });
      input.value = secret;
      try { form.requestSubmit(); } finally { input.value = ''; }
    }, token),
  ]);
  expect(authenticated.status()).toBe(200);
  await page.getByLabel('书名', { exact: true }).fill(title);
  await page.getByLabel('选择文件', { exact: true }).setInputFiles({ name: 'synthetic.txt', mimeType: 'text/plain', buffer });
  await page.getByLabel('作品编号').fill(work);
  await page.getByLabel('版次编号').fill(edition);
  await page.getByLabel('授权凭据编号').fill(evidence);
  await page.getByLabel(/有效期至/).fill(new Date(Date.now() + 48 * 3600_000).toISOString().slice(0, 16));
  const consent = page.getByRole('checkbox', { name: /托管与公开阅读许可/ });
  const exportConsent = page.getByRole('checkbox', { name: /公开提供完整原件/ });
  await expect(consent).not.toBeChecked();
  await expect(exportConsent).not.toBeChecked();
  await expect(consent).toHaveJSProperty('required', true);
  await expect(exportConsent).toHaveJSProperty('required', true);
  await consent.check();
  await exportConsent.check();

  // Separate browser context with no administrator state or account cookies.
  const guest = await browser.newPage({ baseURL: web, serviceWorkers: 'block' });
  guest.setDefaultTimeout(10_000);
  try {
    const [published] = await Promise.all([
      page.waitForResponse(r => r.url().startsWith(web + imports + '/') && r.url().endsWith('/complete') &&
        r.request().method() === 'POST', { timeout: 20_000 }),
      page.getByRole('button', { name: '上传并发布' }).click(),
    ]);
    expect(published.status()).toBe(200);
    const upload = await published.json();
    expect(upload).toMatchObject({ title, sha256, workId: work, editionId: edition, evidenceRef: evidence,
      format: 'txt', received: [0], available: true });
    expect(Date.parse(upload.grantExpiresAt)).toBeGreaterThan(Date.now());
    expect(upload.revisionId).toBeTruthy();
    await expect(page.getByText('已发布授权原件。')).toBeVisible();
    expect((await guest.request.get(imports)).status()).toBe(401);
    await guest.goto('/works/' + work);
    const [visible] = await Promise.all([
      guest.waitForResponse(web + publicList),
      guest.getByRole('link', { name: '查看授权原件' }).click(),
    ]);
    await expect(guest).toHaveURL(web + '/library/' + work);
    expect(visible.status()).toBe(200);
    expect((await visible.text()).includes(evidence)).toBe(false);
    const part = imports + '/' + upload.uploadId + '/parts/0';
    // Export authorization permits separate retrieval, even though reading is now chapter-only.
    const download = await guest.request.get(part);
    const fetchedParts:string[]=[];
    guest.on("request",r=>{if(r.url().includes("/parts/"))fetchedParts.push(r.url())});
    const [chapter] = await Promise.all([
      guest.waitForResponse(web + "/api/v1/documents/"+upload.revisionId+"/chapters/0"),
      guest.getByRole('article').filter({ hasText: title }).getByRole('button', { name: '打开阅读' }).click(),
    ]);
    expect(chapter.status()).toBe(200);
    expect(fetchedParts).toEqual([]);
    expect(download.status()).toBe(200);
    expect(download.headers()['x-part-sha256']).toBe(sha256);
    await expect(guest.getByRole('article')).toContainText(text);

    page.once('dialog', dialog => dialog.message().includes(title) ? dialog.accept() : dialog.dismiss());
    const [removed] = await Promise.all([
      page.waitForResponse(r => r.url() === web + imports + '/' + upload.uploadId && r.request().method() === 'DELETE'),
      page.getByRole('article').filter({ hasText: title }).getByRole('button', { name: '删除', exact: true }).click(),
    ]);
    expect(removed.status()).toBe(204);
    expect((await guest.request.get(part)).status()).toBe(404);
    const [after] = await Promise.all([guest.waitForResponse(web + publicList), guest.reload()]);
    expect(after.status()).toBe(200);
    expect((await after.text()).includes(upload.uploadId)).toBe(false);
    await expect(guest.getByRole('article').filter({ hasText: title })).toHaveCount(0);
  } finally {
    try { await cleanup(api, token, title, sha256); } finally { await guest.close(); }
  }
});
