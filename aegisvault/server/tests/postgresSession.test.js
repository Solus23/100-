/**
 * Real-PostgreSQL session persistence tests (production acceptance).
 *
 * The bridge runs on Render's free tier: instances restart without
 * warning, so backend sessions MUST survive process death via the
 * database — a memory store would sign every user out on each restart
 * and there is no vault-key impact, only a forced re-exchange. These
 * tests run against a real Postgres (CI service container; locally
 * they skip unless TEST_POSTGRES_URL or DATABASE_URL is present):
 *
 *   exchange → rows persist → a BRAND-NEW service instance (the
 *   restart) refreshes/rotates against the same database → reuse of
 *   the rotated-out token inside the grace window is benign → after
 *   revocation every refresh is refused.
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import pg from 'pg';

import { createPostgresAccountStore } from '../src/store/AccountStore.js';
import { createSessionService } from '../src/auth/sessionService.js';

const PG_URL = process.env.TEST_POSTGRES_URL || process.env.DATABASE_URL || '';
const SKIP = !PG_URL;

const CLAIMS = {
  uid: 'uid-pg-persist',
  email: 'persist@example.com',
  emailVerified: true,
  providers: ['google.com'],
  authTimeMs: Date.now(),
  expiresAtMs: Date.now() + 3_600_000,
};

function fakeVerifier() {
  return {
    async verifyIdToken(token) {
      if (token !== 'firebase-token') throw new Error('bad token');
      return { ...CLAIMS };
    },
  };
}

async function reset(pool) {
  await pool.query('DROP TABLE IF EXISTS vault_sessions, vault_accounts CASCADE');
}

test('postgres sessions survive a process restart: exchange, rotate, grace, revoke', { skip: SKIP }, async () => {
  const pool = new pg.Pool({ connectionString: PG_URL });
  try {
    await reset(pool);

    // First "process": exchange creates account + session rows.
    const service1 = createSessionService({
      verifier: fakeVerifier(),
      store: createPostgresAccountStore(pool),
    });
    const first = await service1.exchangeIdToken('firebase-token');
    assert.ok(first.accessToken && first.refreshToken);
    assert.equal(first.account.email, CLAIMS.email);

    const { rows: accountRows } = await pool.query('SELECT count(*)::int AS n FROM vault_accounts');
    const { rows: sessionRows } = await pool.query('SELECT count(*)::int AS n FROM vault_sessions');
    assert.equal(accountRows[0].n, 1);
    assert.equal(sessionRows[0].n, 1);

    // Restart: a brand-new service + store over the same database
    // refreshes and rotates without any in-process state.
    const service2 = createSessionService({
      verifier: fakeVerifier(),
      store: createPostgresAccountStore(pool),
    });
    const rotated = await service2.refreshSession(first.refreshToken);
    assert.ok(rotated.accessToken);
    assert.notEqual(rotated.refreshToken, first.refreshToken);

    // Benign duplicate (lost response) inside the reuse grace: the
    // rotated-out token still resolves to a fresh pair, no revocation.
    const grace = await service2.refreshSession(first.refreshToken);
    assert.ok(grace.accessToken);

    // Access token from the restarted instance authenticates.
    const auth = await service2.authenticateAccessToken(grace.accessToken);
    assert.ok(auth, 'rotated access token must authenticate after restart');
    assert.equal(auth.account.email, CLAIMS.email);

    // Revocation is durable too: after a fresh instance revokes, every
    // refresh generation is refused.
    await service2.logoutAll(rotated.account.id);
    await assert.rejects(service2.refreshSession(grace.refreshToken), (error) => {
      assert.equal(error.status, 401);
      return true;
    });
    await assert.rejects(service2.refreshSession(rotated.refreshToken), (error) => {
      assert.equal(error.status, 401);
      return true;
    });
  } finally {
    await reset(pool).catch(() => {});
    await pool.end();
  }
});
