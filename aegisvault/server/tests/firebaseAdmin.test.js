/**
 * Firebase Admin REST deleter (server-side account deletion path).
 *
 * The factory must refuse to run unconfigured (the deletion worker then
 * falls back to the client-delete + finalize path), and when configured
 * it must: mint a correctly-signed RS256 service-account JWT, exchange
 * it for an OAuth token, and call accounts:delete for exactly the
 * requesting uid. An already-deleted user (404) is success; every other
 * failure throws so the durable worker parks and retries instead of
 * reporting a false completion. No real Google endpoints are contacted:
 * fetch is injected.
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import { generateKeyPairSync, createVerify } from 'node:crypto';

import { createFirebaseAdminDeleter, parseServiceAccount } from '../src/services/firebaseAdmin.js';

const { publicKey, privateKey } = generateKeyPairSync('rsa', { modulusLength: 2048 });
const privatePem = privateKey.export({ type: 'pkcs8', format: 'pem' });
const publicPem = publicKey.export({ type: 'spki', format: 'pem' });

const SERVICE_ACCOUNT = {
  client_email: 'firebase-adminsdk@test-project.iam.gserviceaccount.com',
  private_key: privatePem,
  project_id: 'test-project',
};

function fakeFetch({ tokenStatus = 200, deleteStatus = 200 } = {}) {
  const calls = [];
  const fetchImpl = async (url, init) => {
    calls.push({ url, init });
    if (url.startsWith('https://oauth2.googleapis.com/')) {
      return {
        ok: tokenStatus >= 200 && tokenStatus < 300,
        status: tokenStatus,
        json: async () => (tokenStatus === 200 ? { access_token: 'ya29.fake-token' } : { error: 'nope' }),
      };
    }
    return {
      ok: deleteStatus >= 200 && deleteStatus < 300,
      status: deleteStatus,
      json: async () => ({ error: { message: 'delete failed' } }),
    };
  };
  return { fetchImpl, calls };
}

test('unconfigured or malformed service account disables the deleter (client path)', () => {
  assert.equal(createFirebaseAdminDeleter({}), null);
  assert.equal(createFirebaseAdminDeleter({ serviceAccountJson: '' }), null);
  assert.equal(createFirebaseAdminDeleter({ serviceAccountJson: 'not json' }), null);
  assert.equal(createFirebaseAdminDeleter({ serviceAccountJson: { project_id: 'p' } }), null);
  assert.equal(parseServiceAccount(null), null);
});

test('configured deleter mints a verifiable RS256 JWT and deletes exactly one uid', async () => {
  const { fetchImpl, calls } = fakeFetch();
  const deleter = createFirebaseAdminDeleter({ serviceAccountJson: SERVICE_ACCOUNT, fetchImpl });
  assert.ok(deleter);

  await deleter.deleteUser('uid-to-delete');
  assert.equal(calls.length, 2);

  // 1) OAuth token exchange with a properly signed JWT-bearer assertion.
  const [tokenCall, deleteCall] = calls;
  assert.match(tokenCall.url, /^https:\/\/oauth2\.googleapis\.com\/token$/);
  const params = new URLSearchParams(tokenCall.init.body);
  assert.equal(params.get('grant_type'), 'urn:ietf:params:oauth:grant-type:jwt-bearer');
  const [headerB64, claimsB64, signatureB64] = params.get('assertion').split('.');
  const header = JSON.parse(Buffer.from(headerB64, 'base64url').toString());
  assert.equal(header.alg, 'RS256');
  const claims = JSON.parse(Buffer.from(claimsB64, 'base64url').toString());
  assert.equal(claims.iss, SERVICE_ACCOUNT.client_email);
  assert.equal(claims.aud, 'https://oauth2.googleapis.com/token');
  assert.match(claims.scope, /firebase/);
  const verified = createVerify('RSA-SHA256')
    .update(`${headerB64}.${claimsB64}`)
    .verify(publicPem, Buffer.from(signatureB64, 'base64url'));
  assert.equal(verified, true, 'JWT signature must verify against the service-account key');

  // 2) accounts:delete for exactly the requested uid, bearer-authenticated.
  assert.match(deleteCall.url, /projects\/test-project\/accounts:delete$/);
  assert.equal(deleteCall.init.headers.authorization, 'Bearer ya29.fake-token');
  assert.deepEqual(JSON.parse(deleteCall.init.body), { localId: 'uid-to-delete' });
});

test('already-deleted user (404) counts as success; other failures throw', async () => {
  const gone = createFirebaseAdminDeleter({
    serviceAccountJson: SERVICE_ACCOUNT,
    fetchImpl: fakeFetch({ deleteStatus: 404 }).fetchImpl,
  });
  await gone.deleteUser('uid-already-gone'); // must not throw

  const failing = createFirebaseAdminDeleter({
    serviceAccountJson: SERVICE_ACCOUNT,
    fetchImpl: fakeFetch({ deleteStatus: 500 }).fetchImpl,
  });
  await assert.rejects(() => failing.deleteUser('uid-x'), /Firebase user delete failed \(500\)/);

  const tokenDown = createFirebaseAdminDeleter({
    serviceAccountJson: SERVICE_ACCOUNT,
    fetchImpl: fakeFetch({ tokenStatus: 503 }).fetchImpl,
  });
  await assert.rejects(() => tokenDown.deleteUser('uid-x'), /token exchange failed \(503\)/);

  // Empty uid never reaches the network.
  const { fetchImpl, calls } = fakeFetch();
  const deleter = createFirebaseAdminDeleter({ serviceAccountJson: SERVICE_ACCOUNT, fetchImpl });
  await assert.rejects(() => deleter.deleteUser(''), /requires a uid/);
  assert.equal(calls.length, 0);
});
