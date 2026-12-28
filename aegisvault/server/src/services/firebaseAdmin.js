/**
 * Minimal server-side Firebase user deletion via the Admin REST API.
 *
 * Why not the `firebase-admin` SDK: this deployment needs exactly one
 * privileged operation (delete a user during approved account deletion),
 * and the REST flow is ~60 lines with zero new dependencies:
 *
 *   1. Sign a short-lived RS256 JWT with the service account's private key
 *      (the key never leaves this process; the JSON arrives via the
 *      FIREBASE_SERVICE_ACCOUNT_JSON env var, server-side only).
 *   2. Exchange it for an OAuth2 access token.
 *   3. POST identitytoolkit.googleapis.com/v1/projects/{id}/accounts:delete
 *      with { localId }.
 *
 * When no service account is configured this factory returns null and the
 * deletion worker leaves Firebase-user removal to the client (which can
 * delete its own signed-in user), then finalizes on the client's signal.
 * Either way the deletion job only reports completion once the Firebase
 * user is gone — by one path or the other.
 */
import { createSign, createHash, randomUUID } from 'node:crypto';
import { logger } from '../lib/logger.js';

const log = logger.child({ mod: 'firebase-admin' });

const TOKEN_URL = 'https://oauth2.googleapis.com/token';
const SCOPE = 'https://www.googleapis.com/auth/firebase';

function base64url(input) {
  return Buffer.from(input).toString('base64url');
}

/** Parses FIREBASE_SERVICE_ACCOUNT_JSON (string or object) defensively. */
export function parseServiceAccount(raw) {
  if (!raw) return null;
  let parsed = raw;
  if (typeof raw === 'string') {
    try {
      parsed = JSON.parse(raw);
    } catch {
      log.error('FIREBASE_SERVICE_ACCOUNT_JSON is not valid JSON; server-side Firebase deletion disabled');
      return null;
    }
  }
  if (
    !parsed ||
    typeof parsed.client_email !== 'string' ||
    typeof parsed.private_key !== 'string' ||
    typeof parsed.project_id !== 'string'
  ) {
    log.error('FIREBASE_SERVICE_ACCOUNT_JSON missing required fields; server-side Firebase deletion disabled');
    return null;
  }
  return {
    clientEmail: parsed.client_email,
    // Env vars often arrive with literal \n sequences; normalise them.
    privateKey: parsed.private_key.replace(/\\n/g, '\n'),
    projectId: parsed.project_id,
  };
}

/**
 * @param {object} deps
 * @param {string|object|null} deps.serviceAccountJson env value (server-side only)
 * @param {(url: string, init?: object) => Promise<any>} [deps.fetchImpl] injectable for tests
 * @returns {{ deleteUser(uid: string): Promise<void> } | null}
 */
export function createFirebaseAdminDeleter({ serviceAccountJson, fetchImpl = fetch } = {}) {
  const serviceAccount = parseServiceAccount(serviceAccountJson);
  if (!serviceAccount) return null;

  const { clientEmail, privateKey, projectId } = serviceAccount;

  async function mintAccessToken() {
    const nowSec = Math.floor(Date.now() / 1000);
    const header = base64url(JSON.stringify({ alg: 'RS256', typ: 'JWT' }));
    const claims = base64url(
      JSON.stringify({
        iss: clientEmail,
        scope: SCOPE,
        aud: TOKEN_URL,
        iat: nowSec,
        exp: nowSec + 3600,
        jti: randomUUID(),
      }),
    );
    const signingInput = `${header}.${claims}`;
    const signature = createSign('RSA-SHA256').update(signingInput).sign(privateKey);
    const jwt = `${signingInput}.${base64url(signature)}`;

    const response = await fetchImpl(TOKEN_URL, {
      method: 'POST',
      headers: { 'content-type': 'application/x-www-form-urlencoded' },
      body: new URLSearchParams({
        grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
        assertion: jwt,
      }).toString(),
    });
    if (!response.ok) {
      throw new Error(`Firebase service-account token exchange failed (${response.status})`);
    }
    const body = await response.json();
    if (!body?.access_token) throw new Error('Firebase token exchange returned no access token');
    return body.access_token;
  }

  return {
    /**
     * Deletes one Firebase user. An already-deleted user (404) counts as
     * success: the goal state is "this uid does not exist".
     */
    async deleteUser(uid) {
      if (typeof uid !== 'string' || !uid) throw new Error('deleteUser requires a uid');
      const accessToken = await mintAccessToken();
      const url = `https://identitytoolkit.googleapis.com/v1/projects/${projectId}/accounts:delete`;
      const response = await fetchImpl(url, {
        method: 'POST',
        headers: {
          authorization: `Bearer ${accessToken}`,
          'content-type': 'application/json',
        },
        body: JSON.stringify({ localId: uid }),
      });
      if (response.ok) return;
      if (response.status === 404) return;
      let detail = '';
      try {
        detail = JSON.stringify(await response.json()).slice(0, 200);
      } catch {
        /* non-JSON error body */
      }
      throw new Error(`Firebase user delete failed (${response.status}) ${detail}`.trim());
    },
  };
}
