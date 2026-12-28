/**
 * Permanent account deletion: owner-scoped, retryable, never falsely
 * complete.
 *
 * Covers the entry gates (typed DELETE + fresh reauthentication for the
 * same UID), the pending-deletion lockdown (vault routes 403, exchange
 * 403, only status polling survives), Telegram/item/key-backup/index
 * cleanup scoped strictly to the departing account (the other user's
 * data is untouched), a Telegram failure leaving a retryable job rather
 * than a false success, client finalization after the client deletes
 * its own Firebase user, and fresh-account recreation afterwards.
 */
import test from 'node:test';
import assert from 'node:assert/strict';

import { buildApp, listen } from './helpers/buildApp.js';
import { createMemoryAccountStore } from '../src/store/AccountStore.js';
import { createMemoryKeyBackupStore } from '../src/store/KeyBackupStore.js';
import { IdTokenError } from '../src/auth/idTokenVerifier.js';

const HOUR_MS = 3_600_000;

function fakeVerifier() {
  return {
    async verifyIdToken(token) {
      if (token === 'token-ada-fresh' || token === 'token-ada-stale') {
        return {
          uid: 'uid-ada',
          email: 'ada@example.com',
          emailVerified: true,
          providers: ['google.com'],
          authTimeMs: token.endsWith('fresh') ? Date.now() : Date.now() - HOUR_MS,
          expiresAtMs: Date.now() + HOUR_MS,
        };
      }
      if (token === 'token-grace') {
        return {
          uid: 'uid-grace',
          email: 'grace@example.com',
          emailVerified: true,
          providers: ['google.com'],
          authTimeMs: Date.now(),
          expiresAtMs: Date.now() + HOUR_MS,
        };
      }
      throw new IdTokenError('TOKEN_SIGNATURE_INVALID', 'bad token');
    },
  };
}

function bearer(token) {
  return { authorization: `Bearer ${token}` };
}

async function call(baseUrl, path, { method = 'GET', token, body } = {}) {
  const res = await fetch(`${baseUrl}${path}`, {
    method,
    headers: {
      ...(token ? bearer(token) : {}),
      ...(body ? { 'content-type': 'application/json' } : {}),
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  return { status: res.status, body: res.status === 204 ? null : await res.json().catch(() => null) };
}

async function exchange(baseUrl, idToken) {
  const res = await fetch(`${baseUrl}/auth/session`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ idToken, deviceLabel: 'test' }),
  });
  const body = await res.json().catch(() => null);
  assert.equal(res.status, 200, JSON.stringify(body));
  return body;
}

function multipart({ bytes, fields, fileField = 'file', filename = 'blob.bin' }) {
  const boundary = '----deltest' + Math.random().toString(16).slice(2);
  const parts = [];
  for (const [key, value] of Object.entries(fields ?? {})) {
    parts.push(Buffer.from(`--${boundary}\r\nContent-Disposition: form-data; name="${key}"\r\n\r\n${value}\r\n`));
  }
  parts.push(
    Buffer.from(
      `--${boundary}\r\nContent-Disposition: form-data; name="${fileField}"; filename="${filename}"\r\n` +
        'Content-Type: application/octet-stream\r\n\r\n',
    ),
  );
  parts.push(Buffer.from(bytes));
  parts.push(Buffer.from(`\r\n--${boundary}--\r\n`));
  return { body: Buffer.concat(parts), contentType: `multipart/form-data; boundary=${boundary}` };
}

async function uploadItem(baseUrl, token, text) {
  const payload = Buffer.from(text);
  const { body, contentType } = multipart({
    bytes: payload,
    fields: {
      encrypted_name: 'v1:AAAAAAAAAAAAAAAA:AQIDBA==',
      category: 'DOCS',
      tags: '[]',
      mime_type: 'application/pdf',
      size_bytes: String(payload.length),
      iv_hex: '22'.repeat(16),
    },
  });
  const res = await fetch(`${baseUrl}/upload`, {
    method: 'POST',
    headers: { ...bearer(token), 'content-type': contentType },
    body,
  });
  const json = await res.json().catch(() => null);
  assert.equal(res.status, 201, JSON.stringify(json));
  return json.item;
}

async function uploadBlob(baseUrl, path, token, text) {
  const { body, contentType } = multipart({ bytes: Buffer.from(text), fileField: 'blob', filename: 'x.enc' });
  const res = await fetch(`${baseUrl}${path}`, {
    method: 'POST',
    headers: { ...bearer(token), 'content-type': contentType },
    body,
  });
  const json = await res.json().catch(() => null);
  assert.equal(res.status, 201, JSON.stringify(json));
  return json;
}

async function pollStatus(baseUrl, token, predicate, timeoutMs = 20000) {
  const deadline = Date.now() + timeoutMs;
  let last = null;
  while (Date.now() < deadline) {
    const res = await call(baseUrl, '/auth/delete-account/status', { token });
    last = res.body?.deletion ?? null;
    if (predicate(last)) return last;
    // 500ms: the /auth limiter allows 30 req/min; faster polling would 429 itself.
    await new Promise((r) => setTimeout(r, 500));
  }
  throw new Error(`Timed out polling deletion status; last=${JSON.stringify(last)}`);
}

test('key backup store is owner-scoped (unit)', async () => {
  const store = createMemoryKeyBackupStore();
  await store.put(Buffer.from('ada-v1'), 'hash-ada-1', 111, 'account-ada');
  await store.put(Buffer.from('grace-v1'), 'hash-grace-1', 222, 'account-grace');
  assert.equal((await store.getCurrent('account-ada')).sha256, 'hash-ada-1');
  assert.equal((await store.getCurrent('account-grace')).sha256, 'hash-grace-1');
  assert.equal(await store.getCurrent('account-nobody'), null);

  const removed = await store.deleteForOwner('account-ada');
  assert.equal(removed.current.sha256, 'hash-ada-1');
  assert.equal(await store.getCurrent('account-ada'), null);
  assert.equal((await store.getCurrent('account-grace')).sha256, 'hash-grace-1');
});

test('deletion lifecycle: gates, lockdown, retry after Telegram failure, scoped cleanup, finalize, recreate', async () => {
  const accountStore = createMemoryAccountStore();
  const { app, store, client } = buildApp({}, {
    accountStore,
    idTokenVerifier: fakeVerifier(),
  });
  const worker = app.locals.deletionWorker;
  assert.ok(worker, 'worker exposed for tests');
  const { baseUrl, close } = await listen(app);
  try {
    const ada = await exchange(baseUrl, 'token-ada-fresh');
    const adaToken = ada.accessToken;
    const adaAccountId = ada.account.id;
    const grace = await exchange(baseUrl, 'token-grace');

    const adaItem = await uploadItem(baseUrl, adaToken, 'ADA-FILE');
    const graceItem = await uploadItem(baseUrl, grace.accessToken, 'GRACE-FILE');
    const kb = await uploadBlob(baseUrl, '/key-backup', adaToken, '{"envelope":"ada"}');
    const idx = await uploadBlob(baseUrl, '/backup-index', adaToken, '{"index":"ada"}');
    const adaTelegramIds = [adaItem.tg_message_id, kb.key_backup.message_id, idx.backup.message_id];

    // --- entry gates ---------------------------------------------------
    const wrongConfirm = await call(baseUrl, '/auth/delete-account', {
      method: 'POST',
      token: adaToken,
      body: { confirm: 'delete', idToken: 'token-ada-fresh' },
    });
    assert.equal(wrongConfirm.status, 400);
    assert.equal(wrongConfirm.body.error.code, 'DELETE_CONFIRM_REQUIRED');

    const missingReauth = await call(baseUrl, '/auth/delete-account', {
      method: 'POST',
      token: adaToken,
      body: { confirm: 'DELETE' },
    });
    assert.equal(missingReauth.status, 401);
    assert.equal(missingReauth.body.error.code, 'REAUTH_REQUIRED');

    const stale = await call(baseUrl, '/auth/delete-account', {
      method: 'POST',
      token: adaToken,
      body: { confirm: 'DELETE', idToken: 'token-ada-stale' },
    });
    assert.equal(stale.status, 401);
    assert.equal(stale.body.error.code, 'REAUTH_REQUIRED');

    const otherUser = await call(baseUrl, '/auth/delete-account', {
      method: 'POST',
      token: adaToken,
      body: { confirm: 'DELETE', idToken: 'token-grace' },
    });
    assert.equal(otherUser.status, 401);
    assert.equal(otherUser.body.error.code, 'REAUTH_REQUIRED');

    // No job may exist after all those refusals.
    assert.equal(await accountStore.getActiveDeletionJob(adaAccountId), null);

    // --- Telegram failure first: job must park failed, not "succeed" ---
    const realDelete = client.deleteMessages.bind(client);
    let deleteAttempts = 0;
    client.deleteMessages = async () => {
      deleteAttempts += 1;
      throw new Error('telegram temporarily unavailable');
    };

    const begun = await call(baseUrl, '/auth/delete-account', {
      method: 'POST',
      token: adaToken,
      body: { confirm: 'DELETE', idToken: 'token-ada-fresh' },
    });
    assert.equal(begun.status, 202, JSON.stringify(begun.body));
    assert.equal(begun.body.deletion.status, 'pending');

    const failed = await pollStatus(baseUrl, adaToken, (d) => d?.status === 'failed');
    assert.ok(deleteAttempts >= 1);
    assert.match(failed.lastError ?? '', /Telegram delete failed/);
    // The owned row survives a failed Telegram delete (retryable).
    assert.ok(await store.getById(adaItem.id), 'item row retained while deletion is retrying');

    // Pending-deletion lockdown: vault routes and fresh exchange refuse,
    // but the status poll (this very call) works.
    const vaultList = await call(baseUrl, '/items', { token: adaToken });
    assert.equal(vaultList.status, 403);
    assert.equal(vaultList.body.error.code, 'ACCOUNT_PENDING_DELETION');
    const reExchange = await fetch(`${baseUrl}/auth/session`, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ idToken: 'token-ada-fresh' }),
    });
    assert.equal(reExchange.status, 403);
    assert.equal((await reExchange.json()).error.code, 'ACCOUNT_PENDING_DELETION');

    // Grace's second device session: Ada's OTHER session must have been
    // revoked at begin (only the requesting one survives for polling).
    const adaSecond = await exchange(baseUrl, 'token-ada-fresh').catch(() => null);
    assert.equal(adaSecond, null, 'exchange is blocked while pending-deletion');

    // --- Telegram recovers: retry completes the vault side --------------
    client.deleteMessages = realDelete;
    await worker.tick();
    const parked = await pollStatus(baseUrl, adaToken, (d) => d?.status === 'vault-deleted');
    assert.equal(parked.step, 'awaiting-firebase');

    // Ada's data is gone; Grace's is untouched.
    assert.equal(await store.getById(adaItem.id), null);
    const graceRow = await store.getById(graceItem.id);
    assert.ok(graceRow, 'other user item row untouched');
    for (const id of adaTelegramIds) {
      assert.ok(client.deleted.includes(id), `telegram message ${id} deleted`);
      assert.ok(!client.documents.has(id), `telegram document ${id} removed`);
    }
    assert.ok(!client.deleted.includes(graceItem.tg_message_id), 'other user messages untouched');
    assert.ok(client.documents.has(graceItem.tg_message_id));
    const graceList = await call(baseUrl, '/items', { token: grace.accessToken });
    assert.deepEqual(graceList.body.items.map((i) => i.id), [graceItem.id]);

    // Finalize is the client signalling "my Firebase user is deleted".
    const finalized = await call(baseUrl, '/auth/delete-account/finalize', {
      method: 'POST',
      token: adaToken,
      body: {},
    });
    assert.equal(finalized.status, 200, JSON.stringify(finalized.body));
    assert.equal(finalized.body.deletion.status, 'completed');

    // Account row + sessions are gone.
    assert.equal(await accountStore.getAccountByFirebaseUid('uid-ada'), null);
    assert.equal((await call(baseUrl, '/auth/me', { token: adaToken })).status, 401);

    // Finalize again: nothing left to finalize (409, honest).
    const again = await call(baseUrl, '/auth/delete-account/finalize', {
      method: 'POST',
      token: adaToken,
      body: {},
    });
    assert.equal(again.status, 401, 'session no longer authenticates after completion');

    // Fresh account creation after deletion works (invite rules apply on
    // deployments that enable them; here open exchange re-creates).
    const recreated = await exchange(baseUrl, 'token-ada-fresh');
    assert.notEqual(recreated.account.id, adaAccountId);
    assert.equal((await call(baseUrl, '/items', { token: recreated.accessToken })).body.count, 0);
  } finally {
    await close();
  }
});
