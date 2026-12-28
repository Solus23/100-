/**
 * Invite-only admission control (private five-user deployment).
 *
 * The rules are enforced server-side at session exchange: a NEW account
 * needs an allowlisted verified email or a single-use invitation code,
 * the deployment cap rejects further new accounts, and codes are consumed
 * exactly once (and never burned by a cap rejection). The admin surface
 * that mints codes is guarded by a server-side token and 501s when that
 * token is unconfigured. Existing accounts are unaffected.
 */
import test from 'node:test';
import assert from 'node:assert/strict';

import { buildApp, listen } from './helpers/buildApp.js';
import { createMemoryAccountStore } from '../src/store/AccountStore.js';
import { IdTokenError } from '../src/auth/idTokenVerifier.js';

const USERS = {
  'token-ada': { uid: 'uid-ada', email: 'ada@example.com' },
  'token-grace': { uid: 'uid-grace', email: 'grace@example.com' },
  'token-lin': { uid: 'uid-lin', email: 'lin@example.com' },
  'token-boss': { uid: 'uid-boss', email: 'Boss@Example.com' },
};

function fakeVerifier() {
  return {
    async verifyIdToken(token) {
      const user = USERS[token];
      if (!user) throw new IdTokenError('TOKEN_SIGNATURE_INVALID', 'bad token');
      return {
        ...user,
        emailVerified: true,
        providers: ['google.com'],
        authTimeMs: Date.now(),
        expiresAtMs: Date.now() + 3_600_000,
      };
    },
  };
}

async function exchange(baseUrl, idToken, inviteCode) {
  const res = await fetch(`${baseUrl}/auth/session`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ idToken, ...(inviteCode ? { inviteCode } : {}) }),
  });
  return { status: res.status, body: await res.json().catch(() => null) };
}

async function inviteAdmin(baseUrl, path, { method = 'GET', token, body } = {}) {
  const res = await fetch(`${baseUrl}${path}`, {
    method,
    headers: {
      ...(token ? { 'x-invite-admin-token': token } : {}),
      ...(body ? { 'content-type': 'application/json' } : {}),
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  return { status: res.status, body: await res.json().catch(() => null) };
}

test('invite-only exchange: code required, single-use, cap, admin-token guard', async () => {
  const { app } = buildApp(
    {
      auth: {
        inviteOnly: true,
        maxAccounts: 2,
        approvedEmails: ['boss@example.com'],
        inviteAdminToken: 'admin-token-for-tests',
        firebaseProjectId: 'test-project',
        required: false,
      },
    },
    { accountStore: createMemoryAccountStore(), idTokenVerifier: fakeVerifier() },
  );
  const { baseUrl, close } = await listen(app);
  try {
    // No code -> INVITE_REQUIRED (distinct from a generic rejection).
    const noCode = await exchange(baseUrl, 'token-ada');
    assert.equal(noCode.status, 403);
    assert.equal(noCode.body.error.code, 'INVITE_REQUIRED');

    // Bogus code -> INVITE_INVALID.
    const bogus = await exchange(baseUrl, 'token-ada', 'not-a-real-code');
    assert.equal(bogus.status, 403);
    assert.equal(bogus.body.error.code, 'INVITE_INVALID');

    // Admin surface: no/wrong token refuses; unconfigured-token case is
    // covered by the second app below.
    assert.equal((await inviteAdmin(baseUrl, '/auth/invites', { method: 'POST', body: {} })).status, 403);
    assert.equal(
      (await inviteAdmin(baseUrl, '/auth/invites', { method: 'POST', token: 'wrong', body: {} })).status,
      403,
    );
    const minted = await inviteAdmin(baseUrl, '/auth/invites', {
      method: 'POST',
      token: 'admin-token-for-tests',
      body: { emailHint: 'ada@example.com', expiresInDays: 30 },
    });
    assert.equal(minted.status, 201, JSON.stringify(minted.body));
    assert.equal(typeof minted.body.code, 'string');
    assert.ok(minted.body.code.length >= 32);
    // The mint response never includes the stored hash.
    assert.equal(minted.body.invite.codeHash, undefined);

    // Valid code admits Ada (account 1 of 2).
    const ada = await exchange(baseUrl, 'token-ada', minted.body.code);
    assert.equal(ada.status, 200, JSON.stringify(ada.body));
    const adaAccountId = ada.body.account.id;

    // The same code cannot mint a second account.
    const reuse = await exchange(baseUrl, 'token-grace', minted.body.code);
    assert.equal(reuse.status, 403);
    assert.equal(reuse.body.error.code, 'INVITE_INVALID');

    // Allowlisted email (case-insensitive on both sides) admits the Boss
    // with no code (account 2 of 2 — the cap is now reached).
    const boss = await exchange(baseUrl, 'token-boss');
    assert.equal(boss.status, 200, JSON.stringify(boss.body));

    // Cap reached: a fresh valid invite is refused WITHOUT being consumed.
    const second = await inviteAdmin(baseUrl, '/auth/invites', {
      method: 'POST',
      token: 'admin-token-for-tests',
      body: {},
    });
    assert.equal(second.status, 201);
    const capped = await exchange(baseUrl, 'token-grace', second.body.code);
    assert.equal(capped.status, 403);
    assert.equal(capped.body.error.code, 'ACCOUNT_LIMIT_REACHED');

    const list = await inviteAdmin(baseUrl, '/auth/invites', { token: 'admin-token-for-tests' });
    assert.equal(list.status, 200);
    const secondRow = list.body.invites.find((i) => i.id === second.body.invite.id);
    assert.equal(secondRow.usedAt, null, 'cap rejection must not burn the invite');
    const firstRow = list.body.invites.find((i) => i.id === minted.body.invite.id);
    assert.equal(firstRow.usedBy, 'uid-ada');

    // Existing accounts keep signing in with no code.
    const adaAgain = await exchange(baseUrl, 'token-ada');
    assert.equal(adaAgain.status, 200);
    assert.equal(adaAgain.body.account.id, adaAccountId);

    // Revoking an invite makes it unusable (fresh app would prove the
    // exchange side; here the cap would mask it, so assert the API).
    const revoked = await inviteAdmin(baseUrl, `/auth/invites/${second.body.invite.id}`, {
      method: 'DELETE',
      token: 'admin-token-for-tests',
    });
    assert.equal(revoked.status, 200);
    assert.equal(
      (
        await inviteAdmin(baseUrl, `/auth/invites/${second.body.invite.id}`, {
          method: 'DELETE',
          token: 'admin-token-for-tests',
        })
      ).status,
      404,
    );
  } finally {
    await close();
  }
});

test('invite admin surface 501s when no admin token is configured', async () => {
  const { app } = buildApp(
    { auth: { inviteOnly: true, maxAccounts: 5, firebaseProjectId: 'test-project', required: false } },
    { accountStore: createMemoryAccountStore(), idTokenVerifier: fakeVerifier() },
  );
  const { baseUrl, close } = await listen(app);
  try {
    const res = await inviteAdmin(baseUrl, '/auth/invites', {
      method: 'POST',
      token: 'anything',
      body: {},
    });
    assert.equal(res.status, 501);
    assert.equal(res.body.error.code, 'INVITES_NOT_CONFIGURED');
  } finally {
    await close();
  }
});
