/**
 * Firebase ID-token verification without trusting the client.
 *
 * The bridge NEVER accepts a client-supplied account id. The only way to
 * obtain a TELEVAULT session is to present a Firebase ID token whose
 * RS256 signature verifies against Google's published SecureToken signing
 * certificates and whose issuer/audience/expiry claims check out here,
 * server-side. The account key is the verified `sub` (Firebase UID) claim.
 *
 * Implementation notes:
 *  - No new dependency: public keys come from Google's X.509 endpoint
 *    (the same certificates the Admin SDK uses) and are parsed with
 *    `node:crypto`. Certificates are cached; an unknown `kid` triggers one
 *    refetch so key rotation does not lock users out.
 *  - `resolveKey(kid)` is injectable so tests can supply a generated
 *    keypair instead of touching the network.
 *  - Verification is deliberately boring: alg pinning, signature check,
 *    then claim checks. Any deviation is a hard reject, with a stable
 *    machine-readable `code` but no detail that helps an attacker.
 */
import { createPublicKey, verify as cryptoVerify, X509Certificate } from 'node:crypto';
import { logger } from '../lib/logger.js';

const log = logger.child({ mod: 'id-token-verifier' });

/** Google SecureToken signing certificates (kid -> PEM), one JSON object. */
export const FIREBASE_CERTS_URL =
  'https://www.googleapis.com/serviceaccount/v1/metadata/x509/securetoken@system.gserviceaccount.com';

export class IdTokenError extends Error {
  constructor(code, message) {
    super(message);
    this.name = 'IdTokenError';
    this.code = code;
  }
}

function reject(code, message) {
  throw new IdTokenError(code, message);
}

function decodeJsonSegment(segment) {
  let parsed;
  try {
    parsed = JSON.parse(Buffer.from(segment, 'base64url').toString('utf8'));
  } catch {
    reject('TOKEN_MALFORMED', 'ID token is not a well-formed JWT');
  }
  if (!parsed || typeof parsed !== 'object') {
    reject('TOKEN_MALFORMED', 'ID token is not a well-formed JWT');
  }
  return parsed;
}

/**
 * Default key source: fetch Google's SecureToken X.509 certificates and
 * cache the parsed public keys by `kid`.
 */
/** Bounded so a hung certs endpoint surfaces as CERTS_UNAVAILABLE (a
 * retryable 503 upstream) instead of hanging the exchange until the
 * client times out. 10s rather than the first-cut 5s: on a just-woken
 * free-tier instance, DNS + TLS to googleapis.com can legitimately eat
 * most of 5s, and every exchange that lost that race failed — live
 * evidence: zero completed exchanges against production while cold
 * instances kept answering 503 AUTH_CERTS_UNAVAILABLE. */
const CERTS_FETCH_TIMEOUT_MS = 10_000;
/** One quick retry absorbs a single dropped connection mid-wake. */
const CERTS_FETCH_ATTEMPTS = 2;
const CERTS_RETRY_DELAY_MS = 250;

export function createGoogleSigningKeyResolver({ fetchImpl = fetch, certsUrl = FIREBASE_CERTS_URL } = {}) {
  const cache = new Map(); // kid -> KeyObject
  let fetchedAt = 0;
  let inflight = null;

  async function fetchCertsOnce() {
    const response = await fetchImpl(certsUrl, {
      signal: AbortSignal.timeout(CERTS_FETCH_TIMEOUT_MS),
    });
    if (!response.ok) {
      throw new IdTokenError('CERTS_UNAVAILABLE', 'Could not load signing certificates');
    }
    return response.json();
  }

  async function refresh() {
    // Single-flight: concurrent exchanges (and the startup prefetch
    // below) share one fetch instead of stampeding the endpoint.
    if (inflight) return inflight;
    inflight = (async () => {
      let lastError;
      for (let attempt = 1; attempt <= CERTS_FETCH_ATTEMPTS; attempt += 1) {
        try {
          const certs = await fetchCertsOnce();
          cache.clear();
          for (const [kid, pem] of Object.entries(certs)) {
            try {
              cache.set(kid, new X509Certificate(pem).publicKey);
            } catch {
              log.warn('skipping unparsable signing certificate', { kid });
            }
          }
          fetchedAt = Date.now();
          return;
        } catch (error) {
          lastError = error;
          if (attempt < CERTS_FETCH_ATTEMPTS) {
            await new Promise((resolve) => setTimeout(resolve, CERTS_RETRY_DELAY_MS));
          }
        }
      }
      // Sanitized diagnostics: enough to tell timeout vs DNS vs reset
      // apart in the server log; the client still only ever sees
      // CERTS_UNAVAILABLE (verifyIdToken normalizes raw errors).
      log.warn('signing cert fetch failed', {
        attempts: CERTS_FETCH_ATTEMPTS,
        error: String(lastError?.name ?? 'Error'),
        message: String(lastError?.message ?? lastError),
        causeCode: lastError?.cause?.code ? String(lastError.cause.code) : undefined,
      });
      throw lastError;
    })();
    try {
      await inflight;
    } finally {
      inflight = null;
    }
  }

  // Warm the cache at startup, in parallel with boot, instead of making
  // the first post-wake exchange race DNS+TLS against the fetch timeout
  // alone. Fire-and-forget: failures are logged by refresh() and, if the
  // endpoint is still unreachable at first use, surface there as before.
  refresh().catch(() => {});

  return async function resolveKey(kid) {
    const fresh = Date.now() - fetchedAt < 6 * 60 * 60 * 1000;
    if (!cache.has(kid) || !fresh) {
      try {
        await refresh();
      } catch (error) {
        // A failed refetch must not lock out every user when a (possibly
        // stale) cached key for this kid is already known: a previous
        // rotation's public key can only fail signature checks, never
        // forge one. Only an unknown kid with no usable cache is an
        // error (CERTS_UNAVAILABLE, retryable upstream).
        if (!cache.has(kid)) throw error;
      }
    }
    return cache.get(kid) ?? null;
  };
}

/**
 * @param {object} options
 * @param {string} options.projectId Firebase project id (token audience).
 * @param {(kid: string) => Promise<object|null>} [options.resolveKey]
 *        kid -> KeyObject (or PEM/JWK accepted by createPublicKey).
 * @param {() => number} [options.now] clock in ms (injectable for tests)
 * @param {number} [options.clockToleranceSec] leeway for clock skew
 * @returns {{ verifyIdToken(token: string): Promise<object> } | null}
 *          null when no project id is configured (auth not configured).
 */
export function createIdTokenVerifier({ projectId, resolveKey, now = Date.now, clockToleranceSec = 60 } = {}) {
  if (!projectId) return null;
  const resolve = resolveKey ?? createGoogleSigningKeyResolver();

  async function verifyIdToken(token) {
    if (typeof token !== 'string' || token.length === 0 || token.length > 8192) {
      reject('TOKEN_MALFORMED', 'ID token is missing or oversized');
    }
    const parts = token.split('.');
    if (parts.length !== 3) reject('TOKEN_MALFORMED', 'ID token has the wrong shape');
    const [headerSeg, payloadSeg, signatureSeg] = parts;

    const header = decodeJsonSegment(headerSeg);
    if (header.alg !== 'RS256') reject('TOKEN_ALG_REJECTED', 'Unexpected signing algorithm');
    if (typeof header.kid !== 'string' || !header.kid) {
      reject('TOKEN_MALFORMED', 'ID token has no key id');
    }

    let key;
    try {
      const resolved = await resolve(header.kid);
      key = resolved && typeof resolved === 'object' && resolved.type === 'public'
        ? resolved
        : resolved
          ? createPublicKey(resolved)
          : null;
    } catch (error) {
      if (error instanceof IdTokenError) throw error;
      reject('CERTS_UNAVAILABLE', 'Could not load signing certificates');
    }
    if (!key) reject('TOKEN_KID_UNKNOWN', 'ID token signing key is not recognised');

    const signingInput = Buffer.from(`${headerSeg}.${payloadSeg}`, 'utf8');
    const signature = Buffer.from(signatureSeg, 'base64url');
    let signatureOk = false;
    try {
      signatureOk = cryptoVerify('RSA-SHA256', signingInput, key, signature);
    } catch {
      signatureOk = false;
    }
    if (!signatureOk) reject('TOKEN_SIGNATURE_INVALID', 'ID token signature did not verify');

    const claims = decodeJsonSegment(payloadSeg);
    const nowSec = Math.floor(now() / 1000);

    if (claims.iss !== `https://securetoken.google.com/${projectId}`) {
      reject('TOKEN_ISSUER_INVALID', 'ID token issuer does not match this project');
    }
    if (claims.aud !== projectId) {
      reject('TOKEN_AUDIENCE_INVALID', 'ID token audience does not match this project');
    }
    if (typeof claims.exp !== 'number' || claims.exp <= nowSec - clockToleranceSec) {
      reject('TOKEN_EXPIRED', 'ID token has expired');
    }
    if (typeof claims.iat !== 'number' || claims.iat > nowSec + clockToleranceSec) {
      reject('TOKEN_NOT_YET_VALID', 'ID token was issued in the future');
    }
    if (typeof claims.sub !== 'string' || !claims.sub || claims.sub.length > 128) {
      reject('TOKEN_SUBJECT_INVALID', 'ID token has no subject');
    }

    const providers = claims.firebase?.identities
      ? Object.keys(claims.firebase.identities)
      : [];
    return {
      uid: claims.sub,
      email: typeof claims.email === 'string' ? claims.email : null,
      emailVerified: claims.email_verified === true,
      providers,
      authTimeMs: typeof claims.auth_time === 'number' ? claims.auth_time * 1000 : null,
      expiresAtMs: claims.exp * 1000,
    };
  }

  return { verifyIdToken };
}
