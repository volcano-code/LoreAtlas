import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { importFile, readDocument, listDocuments, removeDocument } from '../src/lib/document-import.ts';

const access = { csrfToken: 'synthetic' };
const partSize = 1048576;
const digest = b => createHash('sha256').update(b).digest('hex');
const bytes = Buffer.from('X'.repeat(partSize) + 'test');
const file = new File([bytes], 'private-name.txt');
const data = { uploadId: 'test-uuid', title: '临时文稿', byteLength: bytes.length, sha256: digest(bytes),
  format: 'txt', partSize, available: false, received: [1], expiresAt: '2027-01-01T00:00:00Z', revisionId: null };
const ready = { ...data, available: true, received: [0,1], expiresAt: null, revisionId: 'rev-uuid' };
const signal = new AbortController().signal;
const form = { title: data.title, consent: true };
test('resumes only missing parts, with exact checksums and no file name or implicit rights', async t => {
  const calls = [];
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push(url);
    assert.equal(init.headers.get('X-CSRF-Token'), access.csrfToken);
    assert.equal(init.cache, 'no-store');
    assert.equal(init.redirect, 'error');
    if (calls.length === 1) {
      assert.deepEqual(JSON.parse(init.body), { ...form, format: 'txt', sha256: data.sha256, byteLength: bytes.length });
      return Response.json(data);
    }
    if (calls.length === 2) {
      assert.equal(init.method, 'PUT');
      assert.equal(init.headers.get('X-Part-SHA256'), digest(bytes.subarray(0,partSize)));
      return Response.json({ ...data, received: [0,1] });
    }
    return Response.json(ready);
  });
  const book = await importFile(access, file, form, signal, () => {});
  assert.equal(book.revisionId, ready.revisionId);
  assert.deepEqual(calls, ['/api/v1/imports','/api/v1/imports/test-uuid/parts/0','/api/v1/imports/test-uuid/complete']);
});
test('requires consent, matching selected content and size limit before network', async t => {
  const mock = t.mock.method(globalThis, 'fetch', async () => { throw new Error('unexpected'); });
  await assert.rejects(importFile(access, file, { ...form, consent:false }, signal, () => {}), /同意/);
  await assert.rejects(importFile(access, file, form, signal, () => {}, { ...data, sha256: digest('bad') }), /原文件/);
  await assert.rejects(importFile(access, { name:'book.pdf',size:104857601 }, form, signal, () => {}), /100/);
  assert.equal(mock.mock.callCount(), 0);
});
test('rejects an unrelated or malformed server response before sending body', async t => {
  const mock = t.mock.method(globalThis, 'fetch', async () => Response.json({ ...data, uploadId: '../wrong', received: [7] }));
  await assert.rejects(importFile(access, file, form, signal, () => {}), /校验/);
  assert.equal(mock.mock.callCount(), 1);
});
test('reassembles only committed files and verifies part and whole digests before opening', async t => {
  let corrupt = false;
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    assert.equal(init.headers.get('X-CSRF-Token'), access.csrfToken);
    const buf = url.endsWith('/0') ? bytes.subarray(0,partSize) : bytes.subarray(partSize);
    return new Response(buf, { headers: { 'X-Part-SHA256': corrupt ? digest('bad') : digest(buf) } });
  });
  await assert.rejects(readDocument(access, data, signal, () => {}), /未完成/);
  await assert.rejects(readDocument(access, { ...ready, available: false }, signal, () => {}), /授权/);
  const opened = await readDocument(access, ready, signal, () => {});
  assert.equal(opened.name, data.title + '.txt');
  assert.equal(digest(Buffer.from(await opened.arrayBuffer())), data.sha256);
  await assert.rejects(readDocument(access, { ...ready, sha256: digest('bad') }, signal, () => {}), /校验/);
  corrupt = true;
  await assert.rejects(readDocument(access, ready, signal, () => {}), /校验/);
});
test('public and licensed reads omit session cookies, and a public reader cannot delete', async t => {
  const mock = t.mock.method(globalThis,'fetch', async (url, init) => {
    assert.equal(init.credentials, 'omit');
    if (url.endsWith('?workId=test-id')) assert.equal(init.headers.has('X-Admin-Token'), false);
    else assert.equal(init.headers.get('X-Admin-Token'), 'test');
    return Response.json({ items: [ready] });
  });
  assert.equal((await listDocuments({ workId:'test-id' },signal)).length, 1);
  assert.equal((await listDocuments({ token:'test' },signal)).length, 1);
  await assert.rejects(removeDocument({ workId:'test-id' }, ready, signal), /权限/);
  assert.equal(mock.mock.callCount(),2);
});

test('repeated resume looks up already accepted parts, even without a page reload', async t => {
  const calls = [];
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push(url);
    if (url.endsWith('complete')) return Response.json(ready);
    return Response.json({items: [{...data, received: [0,1]}]});
  });
  const result = await importFile(access, file, form, signal, () => {}, data);
  assert.equal(result.revisionId, ready.revisionId);
  assert.deepEqual(calls, ['/api/v1/imports', '/api/v1/imports/test-uuid/complete']);
});
test('public part downloads never carry a publisher credential', async t => {
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    assert.equal(init.headers.has('X-Admin-Token'), false);
    assert.equal(init.credentials, 'omit');
    const buf = url.endsWith('/0') ? bytes.subarray(0,partSize) : bytes.subarray(partSize);
    return new Response(buf, { headers: { 'X-Part-SHA256': digest(buf) } });
  });
  await readDocument({token:'test'}, ready, signal, () => {});
});
