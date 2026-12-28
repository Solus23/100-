import test from 'node:test';
import assert from 'node:assert/strict';
import { generateKeyPairSync, sign as cryptoSign } from 'node:crypto';

import {
  createIdTokenVerifier,
  createGoogleSigningKeyResolver,
  IdTokenError,
} from '../src/auth/idTokenVerifier.js';

const PROJECT_ID = 'demo-project';
const KID = 'test-key-1';
const NOW_MS = 1_800_000_000_000;
const NOW_SEC = Math.floor(NOW_MS / 1000);

const { publicKey, privateKey } = generateKeyPairSync('rsa', { modulusLength: 2048 });

function b64url(input) {
  return Buffer.from(input).toString('base64url');
}

function signToken(payload, { header = {}, key = privateKey } = {}) {
  const headerSeg = b64url(JSON.stringify({ alg: 'RS256', kid: KID, typ: 'JWT', ...header }));
  const payloadSeg = b64url(JSON.stringify(payload));
  const signingInput = Buffer.from(`${headerSeg}.${payloadSeg}`, 'utf8');
  const signature = cryptoSign('RSA-SHA256', signingInput, key).toString('base64url');
  return `${headerSeg}.${payloadSeg}.${signature}`;
}

function validPayload(overrides = {}) {
  return {
    iss: `https://securetoken.google.com/${PROJECT_ID}`,
    aud: PROJECT_ID,
    sub: 'firebase-uid-123',
    iat: NOW_SEC - 30,
    exp: NOW_SEC + 3300,
    auth_time: NOW_SEC - 30,
    email: 'ada@example.com',
    email_verified: true,
    firebase: { identities: { password: ['ada@example.com'] } },
    ...overrides,
  };
}

function makeVerifier() {
  return createIdTokenVerifier({
    projectId: PROJECT_ID,
    now: () => NOW_MS,
    resolveKey: async (kid) => (kid === KID ? publicKey : null),
  });
}

async function expectCode(promise, code) {
  await assert.rejects(promise, (error) => {
    assert.ok(error instanceof IdTokenError, `expected IdTokenError, got ${error}`);
    assert.equal(error.code, code);
    return true;
  });
}

test('valid token verifies and maps claims', async () => {
  const verifier = makeVerifier();
  const claims = await verifier.verifyIdToken(signToken(validPayload()));
  assert.equal(claims.uid, 'firebase-uid-123');
  assert.equal(claims.email, 'ada@example.com');
  assert.equal(claims.emailVerified, true);
  assert.deepEqual(claims.providers, ['password']);
});

test('wrong audience is rejected', async () => {
  const verifier = makeVerifier();
  await expectCode(
    verifier.verifyIdToken(signToken(validPayload({ aud: 'other-project' }))),
    'TOKEN_AUDIENCE_INVALID',
  );
});

test('wrong issuer is rejected', async () => {
  const verifier = makeVerifier();
  await expectCode(
    verifier.verifyIdToken(
      signToken(validPayload({ iss: 'https://securetoken.google.com/other-project' })),
    ),
    'TOKEN_ISSUER_INVALID',
  );
});

test('expired token is rejected', async () => {
  const verifier = makeVerifier();
  await expectCode(
    verifier.verifyIdToken(signToken(validPayload({ exp: NOW_SEC - 3600 }))),
    'TOKEN_EXPIRED',
  );
});

test('tampered payload fails signature verification', async () => {
  const verifier = makeVerifier();
  const token = signToken(validPayload());
  const [headerSeg, , signatureSeg] = token.split('.');
  const forgedPayload = b64url(JSON.stringify(validPayload({ sub: 'attacker-uid' })));
  await expectCode(
    verifier.verifyIdToken(`${headerSeg}.${forgedPayload}.${signatureSeg}`),
    'TOKEN_SIGNATURE_INVALID',
  );
});

test('non-RS256 alg is rejected before signature check', async () => {
  const verifier = makeVerifier();
  await expectCode(
    verifier.verifyIdToken(signToken(validPayload(), { header: { alg: 'HS256' } })),
    'TOKEN_ALG_REJECTED',
  );
});

test('unknown kid is rejected', async () => {
  const verifier = makeVerifier();
  await expectCode(
    verifier.verifyIdToken(signToken(validPayload(), { header: { kid: 'no-such-key' } })),
    'TOKEN_KID_UNKNOWN',
  );
});

test('malformed tokens are rejected', async () => {
  const verifier = makeVerifier();
  await expectCode(verifier.verifyIdToken('not-a-jwt'), 'TOKEN_MALFORMED');
  await expectCode(verifier.verifyIdToken(''), 'TOKEN_MALFORMED');
  await expectCode(verifier.verifyIdToken(undefined), 'TOKEN_MALFORMED');
});

test('no project id means auth is not configured', () => {
  assert.equal(createIdTokenVerifier({ projectId: '' }), null);
  assert.equal(createIdTokenVerifier({}), null);
});

// Throwaway self-signed cert (CN=tele-test) — only its public key is used,
// to prove the resolver caches and falls back. Not a credential.
const TEST_CERT_PEM = `-----BEGIN CERTIFICATE-----
MIIDCTCCAfGgAwIBAgIUelZOQDx041BTykpJt3M65UlvjA0wDQYJKoZIhvcNAQEL
BQAwFDESMBAGA1UEAwwJdGVsZS10ZXN0MB4XDTI2MTIyODExMTcxOVoXDTM2MTIy
NTExMTcxOVowFDESMBAGA1UEAwwJdGVsZS10ZXN0MIIBIjANBgkqhkiG9w0BAQEF
AAOCAQ8AMIIBCgKCAQEAofbUGzBVf4fiyAudpiqSXSI26umpICuTjnuYTV95Xql5
7xRVH1LaGu7jqwYtDiMJ8eFlZxDd/ieZ53bfkVkDUiWbDRNfJ0hHjKlt6Vpu6nXt
NlcuuaWDmclNGX3qYiuOyi+WMNAjVz/4AYdOGnvyR2hCc2kIk2zYSpSXFHqEfl6z
MbtCChLrnztb6d7yXQRsMu17txxbez0cOU5pJwGUmEL1sUQaxqGNZyANhHY43FGH
wf9bgAZD6VHRDu8C+j2nrD1jdrzyDHQRCXXLCRVaUkbydtO22dEaCUsbOfz2UswI
CP1ta+1Sv+5SkGz81PuOiVr7QxruaC6nMX/iIqcpFQIDAQABo1MwUTAdBgNVHQ4E
FgQUdQVViSPxpa43CEYXvma181KMk70wHwYDVR0jBBgwFoAUdQVViSPxpa43CEYX
vma181KMk70wDwYDVR0TAQH/BAUwAwEB/zANBgkqhkiG9w0BAQsFAAOCAQEACZca
lNFWKvrQKBMOhPLY0uVOfUz6UjBykgxTjCfpn3wMNun+4DH26aZg7lit7pQFRLVX
onf5e+fyfIOy7IclUGbcMaHRet81gZe2EISbI29TbY0Q4agf4j1UO0Bkc4J1Aide
51iIaLXHqUxdJEgsKFQTywkSpS2ivWAM5GN/hs8y+DDvTKjAmTznCSJGXcyZUzm6
lu86/2x6e60jq0ZYm1j6QgUyUcDzcXS4ajSjavYvyX5/xPYiIfropvAufE4fdc9Q
0No+f38angmz6TkizA0Zvdu40waiEgWdalp3Tx2voogEB49CZiIwFTsU5XDjBSFt
WVZG5oc23Xyu1s4Jng==
-----END CERTIFICATE-----`;

test('a failed cert refetch falls back to the cached key instead of rejecting', async (t) => {
  let calls = 0;
  const fetchImpl = async () => {
    calls += 1;
    if (calls === 1) {
      return { ok: true, json: async () => ({ 'test-kid': TEST_CERT_PEM }) };
    }
    throw new Error('network down');
  };
  t.mock.timers.enable({ apis: ['Date'] });
  try {
    const resolveKey = createGoogleSigningKeyResolver({ fetchImpl });
    const first = await resolveKey('test-kid');
    assert.ok(first, 'first resolution populates the cache');

    // Past the 6h freshness window the next resolution must refetch; the
    // refetch fails, so the cached key is the only thing standing between
    // "stale but valid" and rejecting every sign-in.
    t.mock.timers.tick(7 * 60 * 60 * 1000);
    const second = await resolveKey('test-kid');
    assert.equal(second, first);
  } finally {
    t.mock.timers.reset();
  }
});

test('an unknown kid with failing cert fetch still errors', async () => {
  const fetchImpl = async () => {
    throw new Error('network down');
  };
  const resolveKey = createGoogleSigningKeyResolver({ fetchImpl });
  await assert.rejects(resolveKey('no-such-kid'), /network down/);
});

test('cert fetch is retried once: a first failure still resolves via the retry', async () => {
  // Live failure shape: on a just-woken instance the first fetch loses
  // the DNS+TLS race and times out; the retry (250ms later, sockets
  // warm) succeeds. Prefetch + first resolve share the single flight.
  let calls = 0;
  const fetchImpl = async () => {
    calls += 1;
    if (calls === 1) throw new Error('connection reset');
    return { ok: true, json: async () => ({ 'test-kid': TEST_CERT_PEM }) };
  };
  const resolveKey = createGoogleSigningKeyResolver({ fetchImpl });
  const key = await resolveKey('test-kid');
  assert.ok(key, 'retry must populate the cache');
  assert.equal(calls, 2);
});

test('resolver prefetches certs at startup so the first exchange need not fetch', async () => {
  let calls = 0;
  const fetchImpl = async () => {
    calls += 1;
    return { ok: true, json: async () => ({ 'test-kid': TEST_CERT_PEM }) };
  };
  const resolveKey = createGoogleSigningKeyResolver({ fetchImpl });
  // Let the fire-and-forget prefetch land, then prove resolution is a
  // pure cache hit: no second fetch for the first real lookup.
  await new Promise((resolve) => setTimeout(resolve, 25));
  assert.equal(calls, 1, 'prefetch fetched exactly once');
  const key = await resolveKey('test-kid');
  assert.ok(key);
  assert.equal(calls, 1, 'first resolution used the prefetched cache');
});
