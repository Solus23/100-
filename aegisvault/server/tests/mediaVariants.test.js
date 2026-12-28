/**
 * Adaptive-streaming variant metadata + avatar config endpoints.
 *
 * The bridge holds only E2E ciphertext, so these endpoints carry metadata
 * and job state — never media bytes and never public URLs. Pinned here:
 *   - variants register/list per item and surface in the manifest
 *   - invalid payloads are 400s, missing items 404s
 *   - writes are rejected sessionless once AUTH_REQUIRED=true
 *   - processing jobs reach an honest terminal state (the worker has no
 *     authorized plaintext path on the E2E ciphertext host)
 *   - /auth/avatar cannot be reached without a session
 */
import { describe, test } from 'node:test';
import assert from 'node:assert/strict';

import { createApp } from '../src/app.js';
import { createTempStorage } from '../src/services/tempStorage.js';
import { baseConfig, listen } from './helpers/buildApp.js';
import { createFakeGateway } from './helpers/fakeTelegram.js';

const UUID_A = '11111111-1111-4111-8111-111111111111';
const UUID_B = '22222222-2222-4222-8222-222222222222';

function fakeStore(rows = []) {
  const byId = new Map(rows.map((row) => [row.id, { ...row }]));
  return {
    kind: 'memory',
    async getById(id) {
      return byId.get(id) ?? null;
    },
  };
}

function makeItem(overrides = {}) {
  return {
    id: UUID_A,
    encrypted_name: 'enc-name',
    category: 'video',
    folder_id: null,
    tags: [],
    mime_type: 'video/mp4',
    size_bytes: 1024,
    iv_hex: 'aa'.repeat(16),
    thumb_iv_hex: null,
    tg_message_id: 42,
    thumb_message_id: null,
    channel_id: '-1001234567890',
    content_sha256: null,
    part_index: null,
    total_parts: null,
    is_trashed: false,
    owner_id: null,
    created_at: '2026-01-01T00:00:00.000Z',
    updated_at: '2026-01-01T00:00:00.000Z',
    ...overrides,
  };
}

async function boot({ rows = [], authRequired = false } = {}) {
  const config = baseConfig({ auth: { required: authRequired } });
  const store = fakeStore(rows);
  const { gateway } = createFakeGateway();
  const tempStorage = createTempStorage({ ttlMs: 60_000 });
  const app = createApp({ config, store, gateway, tempStorage });
  const server = await listen(app);
  return { ...server, store, config };
}

async function call(baseUrl, path, { method = 'GET', auth, body } = {}) {
  const res = await fetch(`${baseUrl}${path}`, {
    method,
    headers: {
      ...(auth ? { authorization: auth.authorization } : {}),
      ...(body ? { 'content-type': 'application/json' } : {}),
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  const json = await res.json().catch(() => ({}));
  return { status: res.status, json };
}

describe('media variants routes', () => {
  test('lists no variants for an item without renditions', async () => {
    const { baseUrl, auth, close } = await boot({ rows: [makeItem()] });
    try {
      const res = await call(baseUrl, `/media/${UUID_A}/variants`, { auth });
      assert.equal(res.status, 200);
      assert.equal(res.json.itemId, UUID_A);
      assert.deepEqual(res.json.variants, []);
    } finally {
      close();
    }
  });

  test('returns 404 for a missing item', async () => {
    const { baseUrl, auth, close } = await boot();
    try {
      const res = await call(baseUrl, `/media/${UUID_A}/variants`, { auth });
      assert.equal(res.status, 404);
    } finally {
      close();
    }
  });

  test('registers and lists a variant, and shows it in the manifest', async () => {
    const { baseUrl, auth, close } = await boot({ rows: [makeItem()] });
    try {
      const created = await call(baseUrl, `/media/${UUID_A}/variants`, {
        method: 'POST',
        auth,
        body: {
          kind: 'video',
          label: '720p',
          width: 1280,
          height: 720,
          bitrateBps: 2_500_000,
          codec: 'avc1',
          storageRef: UUID_B,
        },
      });
      assert.equal(created.status, 201);
      assert.equal(created.json.variant.label, '720p');
      assert.equal(created.json.variant.bitrateBps, 2_500_000);

      const manifest = await call(baseUrl, `/media/${UUID_A}/manifest`, { auth });
      assert.equal(manifest.status, 200);
      assert.equal(manifest.json.original.label, 'Original');
      // Item-addressed stream path so the stream route enforces ownership.
      assert.equal(
        manifest.json.original.streamPath,
        `/stream/42?item_id=${UUID_A}&channel_id=-1001234567890`,
      );
      assert.equal(manifest.json.variants.length, 1);
      assert.equal(manifest.json.variants[0].storageRef, UUID_B);
    } finally {
      close();
    }
  });

  test('rejects invalid variant payloads with 400', async () => {
    const { baseUrl, auth, close } = await boot({ rows: [makeItem()] });
    try {
      for (const body of [
        { kind: 'image', label: '720p', storageRef: 'x' },
        { kind: 'video', label: '', storageRef: 'x' },
        { kind: 'video', label: '720p', storageRef: '' },
        { kind: 'video', label: '720p', storageRef: 'x', width: -1 },
        { kind: 'video', label: '720p', storageRef: 'x', bitrateBps: 1.5 },
      ]) {
        const res = await call(baseUrl, `/media/${UUID_A}/variants`, { method: 'POST', auth, body });
        assert.equal(res.status, 400, JSON.stringify(body));
      }
    } finally {
      close();
    }
  });

  test('rejects sessionless writes once AUTH_REQUIRED=true', async () => {
    const { baseUrl, auth, close } = await boot({ rows: [makeItem()], authRequired: true });
    try {
      // No Authorization header at all: mandatory mode rejects before the
      // router runs (the vault middleware never attaches an account).
      const res = await call(baseUrl, `/media/${UUID_A}/variants`, {
        method: 'POST',
        body: { kind: 'video', label: '720p', storageRef: 'x' },
      });
      assert.equal(res.status, 401);
      void auth;
    } finally {
      close();
    }
  });

  test('queues a processing job and reaches an honest terminal state', async () => {
    const { baseUrl, auth, close } = await boot({ rows: [makeItem()] });
    try {
      const created = await call(baseUrl, `/media/${UUID_A}/process`, { method: 'POST', auth });
      assert.equal(created.status, 202);
      assert.equal(created.json.job.status, 'queued');

      let jobs = [];
      for (let attempt = 0; attempt < 60; attempt += 1) {
        const poll = await call(baseUrl, `/media/${UUID_A}/process`, { auth });
        jobs = poll.json.jobs ?? [];
        if (jobs.length > 0 && jobs[0].status === 'failed') break;
        await new Promise((resolve) => setTimeout(resolve, 25));
      }
      assert.equal(jobs.length, 1);
      assert.equal(jobs[0].status, 'failed');
      assert.ok(
        jobs[0].errorCode === 'TRANSCODE_UNAVAILABLE' || jobs[0].errorCode === 'KEY_ACCESS_UNAVAILABLE',
        `unexpected error code ${jobs[0].errorCode}`,
      );
    } finally {
      close();
    }
  });
});

describe('avatar config route', () => {
  test('PUT /auth/avatar without a session is unauthorized for every payload shape', async () => {
    const { baseUrl, close } = await boot();
    try {
      for (const body of [{ config: { v: 1 } }, { config: 'nope' }, { config: [1, 2] }, {}]) {
        const res = await call(baseUrl, '/auth/avatar', { method: 'PUT', body });
        assert.equal(res.status, 401);
      }
      const get = await call(baseUrl, '/auth/avatar');
      assert.equal(get.status, 401);
    } finally {
      close();
    }
  });
});
