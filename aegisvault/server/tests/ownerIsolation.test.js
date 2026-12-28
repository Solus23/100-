/**
 * Owner isolation (private multi-user deployment).
 *
 * One backend, one database, one Telegram channel — five accounts. Every
 * account-scoped surface must refuse cross-account access: an item id or
 * Telegram message id belonging to Ada must read as a plain 404 to Grace
 * and to the legacy shared secret, must never reach Grace's list/changes
 * feed, and must never cause a Telegram delete. Grace's own uploads land
 * under her owner id, and a legacy-pool upload stays invisible to both
 * sessions (and they to it).
 */
import test from 'node:test';
import assert from 'node:assert/strict';

import { buildApp, listen, TEST_SECRET } from './helpers/buildApp.js';
import { createMemoryAccountStore } from '../src/store/AccountStore.js';
import { IdTokenError } from '../src/auth/idTokenVerifier.js';

function fakeVerifier() {
  const users = {
    'token-ada': { uid: 'uid-ada', email: 'ada@example.com', emailVerified: true, providers: ['google.com'] },
    'token-grace': { uid: 'uid-grace', email: 'grace@example.com', emailVerified: true, providers: ['google.com'] },
  };
  return {
    async verifyIdToken(token) {
      const user = users[token];
      if (!user) throw new IdTokenError('TOKEN_SIGNATURE_INVALID', 'bad token');
      return { ...user, authTimeMs: Date.now(), expiresAtMs: Date.now() + 3_600_000 };
    },
  };
}

async function exchange(baseUrl, idToken) {
  const res = await fetch(`${baseUrl}/auth/session`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ idToken, deviceLabel: 'test device' }),
  });
  const body = await res.json().catch(() => null);
  assert.equal(res.status, 200, JSON.stringify(body));
  return body;
}

function buildMultipart({ bytes, fields }) {
  const boundary = '----ownertest' + Math.random().toString(16).slice(2);
  const parts = [];
  for (const [key, value] of Object.entries(fields)) {
    parts.push(Buffer.from(`--${boundary}\r\nContent-Disposition: form-data; name="${key}"\r\n\r\n${value}\r\n`));
  }
  parts.push(
    Buffer.from(
      `--${boundary}\r\nContent-Disposition: form-data; name="file"; filename="blob.bin"\r\n` +
        'Content-Type: application/octet-stream\r\n\r\n',
    ),
  );
  parts.push(Buffer.from(bytes));
  parts.push(Buffer.from(`\r\n--${boundary}--\r\n`));
  return { body: Buffer.concat(parts), contentType: `multipart/form-data; boundary=${boundary}` };
}

async function uploadAs(baseUrl, token, text) {
  const payload = Buffer.from(text);
  const { body, contentType } = buildMultipart({
    bytes: payload,
    fields: {
      encrypted_name: 'v1:AAAAAAAAAAAAAAAA:AQIDBA==',
      category: 'DOCS',
      tags: '[]',
      mime_type: 'application/pdf',
      size_bytes: String(payload.length),
      iv_hex: '11'.repeat(16),
    },
  });
  const res = await fetch(`${baseUrl}/upload`, {
    method: 'POST',
    headers: { authorization: `Bearer ${token}`, 'content-type': contentType },
    body,
  });
  const json = await res.json().catch(() => null);
  assert.equal(res.status, 201, JSON.stringify(json));
  return json.item;
}

function bearer(token) {
  return { authorization: `Bearer ${token}` };
}

async function call(baseUrl, path, { method = 'GET', token, body, raw } = {}) {
  const res = await fetch(`${baseUrl}${path}`, {
    method,
    headers: {
      ...(token ? bearer(token) : {}),
      ...(body ? { 'content-type': 'application/json' } : {}),
      ...(raw?.headers ?? {}),
    },
    body: body ? JSON.stringify(body) : raw?.body,
  });
  return { status: res.status, body: res.status === 204 ? null : await res.json().catch(() => null) };
}

test('cross-account reads, patches, streams and deletes are refused', async () => {
  const { app, client } = buildApp({}, {
    accountStore: createMemoryAccountStore(),
    idTokenVerifier: fakeVerifier(),
  });
  const { baseUrl, close } = await listen(app);
  try {
    const ada = await exchange(baseUrl, 'token-ada');
    const grace = await exchange(baseUrl, 'token-grace');
    const adaToken = ada.accessToken;
    const graceToken = grace.accessToken;

    const adaItem = await uploadAs(baseUrl, adaToken, 'ADA-CIPHERTEXT');
    assert.equal(adaItem.owner_id, ada.account.id, 'upload is stamped with the authenticated owner');

    // Listing: each account sees only its own rows; the legacy secret sees
    // none of either session's rows.
    const adaList = await call(baseUrl, '/items', { token: adaToken });
    assert.deepEqual(adaList.body.items.map((i) => i.id), [adaItem.id]);
    const graceList = await call(baseUrl, '/items', { token: graceToken });
    assert.equal(graceList.body.count, 0);
    const legacyList = await call(baseUrl, '/items', { token: TEST_SECRET });
    assert.equal(legacyList.body.count, 0);

    // The change feed is owner-scoped too (no metadata or tombstone leaks).
    const graceChanges = await call(baseUrl, '/items/changes', { token: graceToken });
    assert.equal(graceChanges.body.changes.length, 0);

    // Single-item reads and mutations: 404 across accounts and for legacy.
    for (const token of [graceToken, TEST_SECRET]) {
      assert.equal((await call(baseUrl, `/items/${adaItem.id}`, { token })).status, 404);
      assert.equal(
        (await call(baseUrl, `/items/${adaItem.id}`, { method: 'PATCH', token, body: { category: 'PHOTOS' } })).status,
        404,
      );
      assert.equal(
        (await call(baseUrl, `/items/${adaItem.id}/trash`, { method: 'POST', token })).status,
        404,
      );
      assert.equal(
        (await call(baseUrl, `/items/${adaItem.id}`, { method: 'DELETE', token })).status,
        404,
      );
    }
    // Nothing was deleted in Telegram by the refused calls.
    assert.equal(client.deleted.length, 0);
    assert.ok(client.documents.has(adaItem.tg_message_id));

    // The owner still sees everything.
    const own = await call(baseUrl, `/items/${adaItem.id}`, { token: adaToken });
    assert.equal(own.status, 200);
    assert.equal(own.body.item.id, adaItem.id);

    // Streaming: owner streams; cross-account by item_id AND by bare
    // message id both 404.
    const ownStream = await fetch(
      `${baseUrl}/stream/${adaItem.tg_message_id}?item_id=${adaItem.id}`,
      { headers: bearer(adaToken) },
    );
    assert.equal(ownStream.status, 200);
    assert.equal(await ownStream.text(), 'ADA-CIPHERTEXT');

    const graceStreamByItem = await fetch(
      `${baseUrl}/stream/${adaItem.tg_message_id}?item_id=${adaItem.id}`,
      { headers: bearer(graceToken) },
    );
    assert.equal(graceStreamByItem.status, 404);
    const graceStreamBare = await fetch(`${baseUrl}/stream/${adaItem.tg_message_id}`, {
      headers: bearer(graceToken),
    });
    assert.equal(graceStreamBare.status, 404);

    // Media variants: registration by the owner works; Grace gets 404s.
    const variant = await call(baseUrl, `/media/${adaItem.id}/variants`, {
      method: 'POST',
      token: adaToken,
      body: { kind: 'video', label: '720p', storageRef: 'tg://720p' },
    });
    assert.equal(variant.status, 201, JSON.stringify(variant.body));
    assert.equal(
      (await call(baseUrl, `/media/${adaItem.id}/variants`, { token: graceToken })).status,
      404,
    );
    assert.equal(
      (
        await call(baseUrl, `/media/${adaItem.id}/variants`, {
          method: 'POST',
          token: graceToken,
          body: { kind: 'video', label: '480p', storageRef: 'tg://480p' },
        })
      ).status,
      404,
    );
    const manifest = await call(baseUrl, `/media/${adaItem.id}/manifest`, { token: adaToken });
    assert.equal(manifest.status, 200);
    assert.match(manifest.body.original.streamPath, new RegExp(`item_id=${adaItem.id}`));
    assert.equal(
      (await call(baseUrl, `/media/${adaItem.id}/manifest`, { token: graceToken })).status,
      404,
    );

    // Key backup: Ada uploads; Grace's latest reads 404, Ada's reads 200.
    const blobBody = (() => {
      const boundary = '----kbtest' + Math.random().toString(16).slice(2);
      const bytes = Buffer.from('{"envelope":"ada-secret"}');
      const body = Buffer.concat([
        Buffer.from(
          `--${boundary}\r\nContent-Disposition: form-data; name="blob"; filename="k.enc"\r\n` +
            'Content-Type: application/octet-stream\r\n\r\n',
        ),
        bytes,
        Buffer.from(`\r\n--${boundary}--\r\n`),
      ]);
      return { body, contentType: `multipart/form-data; boundary=${boundary}` };
    })();
    const kbUp = await fetch(`${baseUrl}/key-backup`, {
      method: 'POST',
      headers: { ...bearer(adaToken), 'content-type': blobBody.contentType },
      body: blobBody.body,
    });
    assert.equal(kbUp.status, 201);
    assert.equal((await call(baseUrl, '/key-backup/latest', { token: graceToken })).status, 404);
    assert.equal((await call(baseUrl, '/key-backup/latest', { token: TEST_SECRET })).status, 404);
    const kbOwn = await call(baseUrl, '/key-backup/latest', { token: adaToken });
    assert.equal(kbOwn.status, 200);
    assert.equal(kbOwn.body.key_backup.source, 'database');

    // Index backup: same scoping through the owner-tagged caption.
    const idxBytes = Buffer.from('{"index":"ada"}');
    const idxBody = (() => {
      const boundary = '----idxtest' + Math.random().toString(16).slice(2);
      const body = Buffer.concat([
        Buffer.from(
          `--${boundary}\r\nContent-Disposition: form-data; name="blob"; filename="i.enc"\r\n` +
            'Content-Type: application/octet-stream\r\n\r\n',
        ),
        idxBytes,
        Buffer.from(`\r\n--${boundary}--\r\n`),
      ]);
      return { body, contentType: `multipart/form-data; boundary=${boundary}` };
    })();
    const idxUp = await fetch(`${baseUrl}/backup-index`, {
      method: 'POST',
      headers: { ...bearer(adaToken), 'content-type': idxBody.contentType },
      body: idxBody.body,
    });
    assert.equal(idxUp.status, 201);
    assert.equal((await call(baseUrl, '/latest-index/latest', { token: graceToken })).status, 404);
    assert.equal((await call(baseUrl, '/latest-index/latest', { token: adaToken })).status, 200);

    // Resumable uploads: Grace cannot read, append to, or drop Ada's spool.
    const session = await call(baseUrl, '/uploads/sessions', {
      method: 'POST',
      token: adaToken,
      body: { size_bytes: 10, producer: 'ada-producer' },
    });
    assert.equal(session.status, 201, JSON.stringify(session.body));
    const uploadId = session.body.upload_id;
    assert.equal(
      (await call(baseUrl, `/uploads/sessions/${uploadId}`, { token: graceToken })).status,
      404,
    );
    const graceChunk = await fetch(`${baseUrl}/uploads/sessions/${uploadId}/chunks`, {
      method: 'PUT',
      headers: { ...bearer(graceToken), 'content-range': 'bytes 0-9/10', 'content-type': 'application/octet-stream' },
      body: Buffer.from('0123456789'),
    });
    assert.equal(graceChunk.status, 404);
    const graceAbort = await fetch(`${baseUrl}/uploads/sessions/${uploadId}`, {
      method: 'DELETE',
      headers: bearer(graceToken),
    });
    assert.equal(graceAbort.status, 204);
    // The spool survived the cross-account abort attempt.
    const adaStatus = await call(baseUrl, `/uploads/sessions/${uploadId}`, { token: adaToken });
    assert.equal(adaStatus.status, 200);
    assert.equal(adaStatus.body.received_bytes, 0);

    // Legacy-pool isolation: an upload made with the shared secret is
    // invisible to both sessions, and session items invisible to it.
    const legacyItem = await uploadAs(baseUrl, TEST_SECRET, 'LEGACY-CIPHERTEXT');
    assert.equal(legacyItem.owner_id, null);
    assert.equal((await call(baseUrl, `/items/${legacyItem.id}`, { token: adaToken })).status, 404);
    assert.equal((await call(baseUrl, '/items', { token: graceToken })).body.count, 0);
    const legacyList2 = await call(baseUrl, '/items', { token: TEST_SECRET });
    assert.deepEqual(legacyList2.body.items.map((i) => i.id), [legacyItem.id]);
  } finally {
    await close();
  }
});

test('folders, trash restore/purge, avatar and recovery envelope stay account-scoped', async () => {
  const { app, client } = buildApp({}, {
    accountStore: createMemoryAccountStore(),
    idTokenVerifier: fakeVerifier(),
  });
  const { baseUrl, close } = await listen(app);
  try {
    const ada = await exchange(baseUrl, 'token-ada');
    const grace = await exchange(baseUrl, 'token-grace');
    const adaToken = ada.accessToken;
    const graceToken = grace.accessToken;

    const adaItem = await uploadAs(baseUrl, adaToken, 'ADA-FOLDER-TEST');

    // Folder moves are mutations like any other: Grace cannot file Ada's
    // item into her folders (404, and Ada's folder_id is untouched).
    assert.equal(
      (await call(baseUrl, `/items/${adaItem.id}`, { method: 'PATCH', token: graceToken, body: { folder_id: 'grace-folder' } })).status,
      404,
    );
    // Restore is equally owner-bound.
    assert.equal(
      (await call(baseUrl, `/items/${adaItem.id}/restore`, { method: 'POST', token: graceToken })).status,
      404,
    );
    const afterAttacks = await call(baseUrl, `/items/${adaItem.id}`, { token: adaToken });
    assert.equal(afterAttacks.status, 200);
    assert.equal(afterAttacks.body.item.folder_id ?? null, null);
    assert.equal(afterAttacks.body.item.is_trashed, false);

    // Ada trashes her item; Grace's purge (even forced, with her own
    // dry-run count of zero) must not touch it.
    assert.equal((await call(baseUrl, `/items/${adaItem.id}/trash`, { method: 'POST', token: adaToken })).status, 200);
    const graceDryRun = await call(baseUrl, '/items/trash/purge?dryRun=1&force=1', { method: 'POST', token: graceToken });
    assert.equal(graceDryRun.status, 200, JSON.stringify(graceDryRun.body));
    assert.equal(graceDryRun.body.count, 0);
    const gracePurge = await call(baseUrl, '/items/trash/purge?force=1', { method: 'POST', token: graceToken });
    assert.equal(gracePurge.status, 200);
    assert.equal(gracePurge.body.purged, 0);
    assert.equal(client.deleted.length, 0, 'no Telegram delete from a cross-account purge');
    // Ada can still restore her item afterwards.
    const restored = await call(baseUrl, `/items/${adaItem.id}/restore`, { method: 'POST', token: adaToken });
    assert.equal(restored.status, 200);
    assert.equal(restored.body.item.is_trashed, false);

    // Avatar config is per-account (session-derived, never client-named):
    // Grace reads her own empty config, not Ada's.
    const put = await call(baseUrl, '/auth/avatar', {
      method: 'PUT',
      token: adaToken,
      body: { config: { base: 3, hair: 5 } },
    });
    assert.equal(put.status, 200, JSON.stringify(put.body));
    const graceAvatar = await call(baseUrl, '/auth/avatar', { token: graceToken });
    assert.equal(graceAvatar.status, 200);
    assert.equal(graceAvatar.body.avatar, null);
    const adaAvatar = await call(baseUrl, '/auth/avatar', { token: adaToken });
    assert.deepEqual(adaAvatar.body.avatar, { base: 3, hair: 5 });

    // Recovery envelope likewise: Ada's envelope is invisible to Grace.
    const envPut = await call(baseUrl, '/auth/recovery-envelope', {
      method: 'PUT',
      token: adaToken,
      body: { envelope: 'ada-envelope-opaque' },
    });
    assert.equal(envPut.status, 200, JSON.stringify(envPut.body));
    const graceEnv = await call(baseUrl, '/auth/recovery-envelope', { token: graceToken });
    assert.equal(graceEnv.status, 404);
    assert.equal(graceEnv.body.error.code, 'NO_RECOVERY_ENVELOPE');
    const adaEnv = await call(baseUrl, '/auth/recovery-envelope', { token: adaToken });
    assert.equal(adaEnv.status, 200);
    assert.equal(adaEnv.body.envelope, 'ada-envelope-opaque');
  } finally {
    await close();
  }
});
