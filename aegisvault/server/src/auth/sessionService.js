/**
 * TELEVAULT session service: exchanges verified Firebase identity for
 * short-lived, server-side bridge sessions.
 *
 * Token model (never a permanent bearer baked into the APK):
 *  - Access tokens are opaque 256-bit random strings, TTL 1h by default,
 *    stored only as SHA-256 hashes. Presented as `Authorization: Bearer`.
 *  - Refresh tokens are opaque 256-bit random strings, TTL 30d by default,
 *    single-use with rotation: every refresh mints a new pair and retires
 *    the presented token. Presenting an already-rotated token is treated
 *    as theft — every session for that account is revoked — EXCEPT inside
 *    a short reuse grace window right after rotation. A refresh whose
 *    response was lost to a timeout, or a duplicate concurrent refresh,
 *    legitimately re-presents the just-retired token; punishing that with
 *    total revocation logged users out of healthy sessions whenever the
 *    bridge was slow to wake ("Session expired" on cold start). Inside
 *    the window the retry simply rotates again; outside it, replay is
 *    treated as theft exactly as before.
 *  - Logout / logout-all / device list operate on these server records,
 *    so revocation is immediate — there is no long-lived credential to
 *    chase after a theft report.
 *
 * The Firebase ID token is the ONLY way in. Account ids are never accepted
 * from the client at any point.
 */
import { randomBytes } from 'node:crypto';
import { hashToken } from '../store/AccountStore.js';
import { unauthorized, forbidden, badRequest, HttpError } from '../lib/errors.js';
import { IdTokenError } from './idTokenVerifier.js';
import { logger } from '../lib/logger.js';

const log = logger.child({ mod: 'session-service' });

function newToken() {
  return randomBytes(32).toString('base64url');
}

function publicAccount(account) {
  return {
    id: account.id,
    email: account.email,
    emailVerified: account.emailVerified,
    providers: account.providers,
    status: account.status,
    quotaBytes: account.quotaBytes ?? null,
    createdAt: account.createdAt,
    lastLoginAt: account.lastLoginAt,
  };
}

/**
 * @param {object} deps
 * @param {ReturnType<import('./idTokenVerifier.js').createIdTokenVerifier>} deps.verifier
 *        null when Firebase is not configured (exchange then 501s upstream).
 * @param {ReturnType<import('../store/AccountStore.js').createMemoryAccountStore>} deps.store
 * @param {number} [deps.accessTtlSec]
 * @param {number} [deps.refreshTtlSec]
 * @param {number} [deps.refreshReuseGraceSec] post-rotation reuse grace
 * @param {() => number} [deps.now]
 */
export function createSessionService({ verifier, store, accessTtlSec = 3600, refreshTtlSec = 2592000, refreshReuseGraceSec = 60, now = Date.now, inviteOnly = false, maxAccounts = 5, approvedEmails = [], claimUnownedOnFirstAccount = false, onFirstAccountClaim = null, deletionRecentAuthSec = 600, onDeletionRequested = null }) {
  const accessMs = accessTtlSec * 1000;
  const refreshMs = refreshTtlSec * 1000;
  const reuseGraceMs = Math.max(0, refreshReuseGraceSec) * 1000;
  const approvedEmailSet = new Set(
    approvedEmails.map((email) => String(email).trim().toLowerCase()).filter(Boolean),
  );

  // Admission serialization. The new-account sequence — account lookup,
  // invite validation, slot count, invite consume, account creation —
  // must be atomic across concurrent exchanges: without it, two racers
  // can both observe "cap-1 of cap" (their COUNTs snapshot the same
  // pre-admission state) and both create accounts, bypassing the cap,
  // and both can claim firstAccount. The bridge runs as a single
  // instance, so an in-process promise chain is sufficient here; the
  // stores' invite CAS additionally guarantees one code can never mint
  // two accounts even across processes.
  let admissionChain = Promise.resolve();
  function withAdmissionLock(task) {
    const run = admissionChain.then(task, task);
    admissionChain = run.then(
      () => undefined,
      () => undefined,
    );
    return run;
  }

  function tokenPair(accessExpiresAtMs, refreshExpiresAtMs) {
    const accessToken = newToken();
    const refreshToken = newToken();
    return {
      accessToken,
      refreshToken,
      accessHash: hashToken(accessToken),
      refreshHash: hashToken(refreshToken),
      accessExpiresAt: new Date(accessExpiresAtMs).toISOString(),
      refreshExpiresAt: new Date(refreshExpiresAtMs).toISOString(),
    };
  }

  async function exchangeIdToken(idToken, { deviceLabel, inviteCode } = {}) {
    if (!verifier) {
      const error = new Error('Firebase auth is not configured on this bridge');
      error.code = 'AUTH_NOT_CONFIGURED';
      throw error;
    }
    let claims;
    try {
      claims = await verifier.verifyIdToken(idToken);
    } catch (error) {
      if (error instanceof IdTokenError) {
        // Certificate-fetch failures are a *server* problem (503,
        // retryable), never a user rejection: the same valid token must
        // succeed on retry once Google's certs are reachable again.
        if (error.code === 'CERTS_UNAVAILABLE') {
          log.warn('signing certs unavailable during exchange', { code: error.code });
          throw new HttpError(503, 'Sign-in verification is temporarily unavailable', {
            code: 'AUTH_CERTS_UNAVAILABLE',
          });
        }
        // Propagate the verifier's stable code (TOKEN_EXPIRED, audience /
        // issuer / signature / kid ...) so the client can tell an expired
        // token from a genuine rejection instead of one generic 401 for
        // every cause. The codes are fixed enum strings — safe to expose.
        throw unauthorized('Invalid or expired sign-in token', { code: error.code });
      }
      throw error;
    }
    // Email-verification enforcement (defense in depth behind the client's
    // verify gate): an identity carrying an email address that has not been
    // verified gets NO session. Without this, anyone could mint a token
    // for an unverified address and reach vault routes the moment
    // AUTH_REQUIRED flips, bypassing the Android verify screen entirely.
    // Google identities arrive verified from Firebase; `code` is stable so
    // the client can route back to the verify screen instead of erroring.
    // (Email-less identities, e.g. a future phone sign-in, are unaffected.)
    if (!claims.emailVerified && claims.email) {
      throw forbidden('Please verify your email before signing in', {
        code: 'EMAIL_NOT_VERIFIED',
      });
    }
    // Private-deployment admission control. Existing accounts (keyed by
    // verified UID) always pass — the cap and invitation rules apply only
    // to NEW accounts, and they are enforced here, server-side, never by
    // trusting the client: an allowlisted verified email, or a single-use
    // invitation code whose hash matches an unconsumed invite. The code is
    // consumed (CAS) only after both checks pass and before the account
    // row is created, so one code can never mint two accounts.
    const { account, existingAccount, firstAccount } = await withAdmissionLock(async () => {
    try {
    const existing = await store.getAccountByFirebaseUid(claims.uid);
    let first = false;
    if (!existing) {
      if (inviteOnly) {
        const email = typeof claims.email === 'string' ? claims.email.toLowerCase() : null;
        const allowlisted = email !== null && approvedEmailSet.has(email);
        let inviteToConsumeId = null;
        if (!allowlisted) {
          if (typeof inviteCode !== 'string' || !inviteCode) {
            throw forbidden('This vault is invite-only. Ask for an invitation code.', {
              code: 'INVITE_REQUIRED',
            });
          }
          const invite = await store.findInviteByHash(hashToken(inviteCode));
          if (
            !invite ||
            invite.usedAt ||
            invite.revokedAt ||
            (invite.expiresAt && Date.parse(invite.expiresAt) <= now())
          ) {
            throw forbidden('This invitation code is invalid or has expired.', {
              code: 'INVITE_INVALID',
            });
          }
          inviteToConsumeId = invite.id;
        }
        const activeCount = await store.countActiveAccounts();
        if (activeCount >= maxAccounts) {
          throw forbidden('This private vault already has its maximum number of accounts.', {
            code: 'ACCOUNT_LIMIT_REACHED',
          });
        }
        first = activeCount === 0;
        if (inviteToConsumeId) {
          const consumed = await store.consumeInvite(inviteToConsumeId, claims.uid);
          if (!consumed) {
            throw forbidden('This invitation code is invalid or has expired.', {
              code: 'INVITE_INVALID',
            });
          }
        }
      } else {
        first = (await store.countActiveAccounts()) === 0;
      }
    }

    // The identity is verified at this point, so a store failure is a
    // database problem (503 DB_UNAVAILABLE, retryable), never a sign-in
    // rejection: the client's identity was fine.
    let created;
    try {
      created = await store.upsertAccountByFirebaseUid({
        firebaseUid: claims.uid,
        email: claims.email,
        emailVerified: claims.emailVerified,
        providers: claims.providers,
      });
    } catch (error) {
      log.error('account upsert failed during exchange', { message: error?.message });
      throw new HttpError(503, 'Account database is unavailable', { code: 'DB_UNAVAILABLE' });
    }
    return { account: created, existingAccount: existing, firstAccount: first };
    } catch (error) {
      if (error instanceof HttpError) throw error;
      log.error('account store lookup failed during exchange', { message: error?.message });
      throw new HttpError(503, 'Account database is unavailable', { code: 'DB_UNAVAILABLE' });
    }
    });
    if (account.status === 'pending-deletion') {
      throw forbidden('This account is being deleted', { code: 'ACCOUNT_PENDING_DELETION' });
    }
    if (account.status !== 'active') {
      throw forbidden('This account is disabled', { code: 'ACCOUNT_DISABLED' });
    }
    const nowMs = now();
    const pair = tokenPair(nowMs + accessMs, nowMs + refreshMs);
    try {
      await store.createSession({
        accountId: account.id,
        accessHash: pair.accessHash,
        refreshHash: pair.refreshHash,
        deviceLabel: typeof deviceLabel === 'string' && deviceLabel ? deviceLabel.slice(0, 120) : null,
        accessExpiresAt: pair.accessExpiresAt,
        refreshExpiresAt: pair.refreshExpiresAt,
      });
    } catch (error) {
      log.error('session creation failed during exchange', { message: error?.message });
      throw new HttpError(503, 'Account database is unavailable', { code: 'DB_UNAVAILABLE' });
    }
    // First-ever account on a deployment whose data predates ownership:
    // claim the unowned legacy pool for it (items + key backup + marker),
    // best-effort — a claim failure must not block sign-in, and it is
    // logged loudly for the owner to finish by hand.
    if (!existingAccount && firstAccount && claimUnownedOnFirstAccount && onFirstAccountClaim) {
      await onFirstAccountClaim(account.id).catch((error) => {
        log.error('legacy pool claim failed for first account', { message: error?.message });
      });
    }
    return {
      account: publicAccount(account),
      accessToken: pair.accessToken,
      refreshToken: pair.refreshToken,
      accessExpiresAt: pair.accessExpiresAt,
      refreshExpiresAt: pair.refreshExpiresAt,
    };
  }

  async function refreshSession(refreshToken) {
    if (typeof refreshToken !== 'string' || !refreshToken) {
      throw unauthorized('Invalid refresh token');
    }
    const hash = hashToken(refreshToken);
    // Bounded re-read loop: a lost CAS race means a concurrent refresh (or a
    // lost-response retry) rotated first; re-reading lets this call land on
    // the grace path below instead of failing — or worse, revoking.
    for (let attempt = 0; attempt < 10; attempt += 1) {
      const session = await store.findSessionByRefreshHash(hash);
      if (!session || session.revokedAt) throw unauthorized('Invalid refresh token');

      const nowMs = now();
      const isCurrent = session.refreshHash === hash;
      // Recent retirees (bounded ring, newest first). A burst of concurrent
      // refreshes chains several rotations, so a benign duplicate can hold
      // a token more than one generation back — but only the immediate
      // predecessor is theft evidence after the window; older ring entries
      // are simply stale.
      const retirees = session.prevRefreshHashes ?? [];
      const isImmediatePrev = !isCurrent && session.prevRefreshHash === hash;
      const retiredEntry = retirees.find((e) => e.hash === hash);
      const isRetired = isImmediatePrev || (!isCurrent && retiredEntry !== undefined);
      if (isRetired) {
        // Grace is measured from THIS token's retirement, so repeatedly
        // replaying one stolen token cannot keep extending its own window.
        const retiredAtMs =
          retiredEntry?.retiredAtMs ??
          (session.refreshRotatedAt ? Date.parse(session.refreshRotatedAt) : NaN);
        const withinGrace =
          reuseGraceMs > 0 && Number.isFinite(retiredAtMs) && nowMs - retiredAtMs <= reuseGraceMs;
        if (!withinGrace) {
          if (isImmediatePrev) {
            await store.revokeAllSessions(session.accountId);
            throw unauthorized('Session revoked');
          }
          throw unauthorized('Invalid refresh token');
        }
        // Inside the window: benign retry (lost response / duplicate).
      } else if (!isCurrent) {
        throw unauthorized('Invalid refresh token');
      }
      if (Date.parse(session.refreshExpiresAt) <= nowMs) {
        throw unauthorized('Refresh token expired');
      }
      const account = await store.getAccountById(session.accountId);
      if (account?.status === 'pending-deletion') {
        // No rotation while deletion runs — but also no theft revocation:
        // the polling session stays usable for its deletion-status reads.
        throw unauthorized('Account deletion in progress');
      }
      if (!account || account.status !== 'active') {
        await store.revokeAllSessions(session.accountId).catch(() => {});
        throw unauthorized('Session revoked');
      }
      const pair = tokenPair(nowMs + accessMs, nowMs + refreshMs);
      const rotated = await store.rotateSession(session.id, session.refreshHash, {
        accessHash: pair.accessHash,
        refreshHash: pair.refreshHash,
        accessExpiresAt: pair.accessExpiresAt,
        refreshExpiresAt: pair.refreshExpiresAt,
        rotatedAt: new Date(nowMs).toISOString(),
        rotatedAtMs: nowMs,
      });
      if (rotated && !rotated.revokedAt) {
        return {
          account: publicAccount(account),
          accessToken: pair.accessToken,
          refreshToken: pair.refreshToken,
          accessExpiresAt: pair.accessExpiresAt,
          refreshExpiresAt: pair.refreshExpiresAt,
        };
      }
      // CAS lost the race: loop and re-decide against the winner's row.
    }
    throw unauthorized('Invalid refresh token');
  }

  /**
   * Resolves an access token to { account, session } or null. Expiry,
   * revocation and account status are all enforced here, server-side.
   */
  async function authenticateAccessToken(accessToken) {
    if (typeof accessToken !== 'string' || !accessToken) return null;
    const session = await store.findSessionByAccessHash(hashToken(accessToken));
    if (!session || session.revokedAt) return null;
    if (Date.parse(session.accessExpiresAt) <= now()) return null;
    const account = await store.getAccountById(session.accountId);
    // A pending-deletion account keeps exactly one capability: polling its
    // own deletion status over /auth/*. Vault routes reject it in the
    // vault-auth middleware, and refresh/minting stay blocked below.
    if (!account || (account.status !== 'active' && account.status !== 'pending-deletion')) return null;
    return { account, session };
  }

  async function logout(accessToken) {
    const auth = await authenticateAccessToken(accessToken);
    if (!auth) return false;
    await store.revokeSession(auth.session.id);
    return true;
  }

  async function logoutAll(accountId) {
    return store.revokeAllSessions(accountId);
  }

  async function listDevices(accountId, currentSessionId = null) {
    const sessions = await store.listSessions(accountId);
    return sessions.map((s) => ({
      id: s.id,
      deviceLabel: s.deviceLabel,
      createdAt: s.createdAt,
      lastUsedAt: s.lastUsedAt,
      accessExpiresAt: s.accessExpiresAt,
      refreshExpiresAt: s.refreshExpiresAt,
      // "Current" is the session presenting this very request — the device
      // in the caller's hand. Liveness is visible via the timestamps.
      current: currentSessionId !== null && s.id === currentSessionId,
    }));
  }

  /**
   * Revoke one device session owned by the account. Returns 'revoked',
   * 'not-found' (unknown id, another account's session, or already revoked
   * — deliberately indistinguishable), or 'current' when the target is the
   * requesting session itself (that one ends via logout instead).
   */
  async function revokeDevice(accountId, sessionId, currentSessionId) {
    const target = await store.getSessionById(sessionId);
    if (!target || target.accountId !== accountId || target.revokedAt) return 'not-found';
    if (currentSessionId && sessionId === currentSessionId) return 'current';
    const revoked = await store.revokeSession(sessionId);
    return revoked ? 'revoked' : 'not-found';
  }

  /** Revoke every session except the requesting one ("sign out elsewhere"). */
  async function revokeOtherDevices(accountId, currentSessionId) {
    return store.revokeOtherSessions(accountId, currentSessionId);
  }

  // ---- permanent account deletion ----------------------------------------
  //
  // The destructive work itself lives in services/accountDeletion.js (the
  // worker owns Telegram cleanup and retries). This service only gates
  // entry: typed DELETE confirmation + a FRESH Firebase authentication
  // (auth_time within deletionRecentAuthSec) for the same UID. On success
  // the account flips to 'pending-deletion' (vault middleware then 403s
  // every vault route), sibling sessions are revoked, and the worker is
  // kicked. Re-requesting is idempotent: the active job is returned.

  function publicDeletionJob(job) {
    if (!job) return null;
    return {
      id: job.id,
      status: job.status,
      step: job.step ?? null,
      attempts: job.attempts ?? 0,
      lastError: job.lastError ?? null,
      createdAt: job.createdAt,
      updatedAt: job.updatedAt,
      completedAt: job.completedAt ?? null,
    };
  }

  async function beginDeletion(account, currentSessionId, { confirm, idToken } = {}) {
    const existing = await store.getActiveDeletionJob(account.id);
    if (existing) return publicDeletionJob(existing);
    if (account.status === 'pending-deletion') {
      // Status flipped but no job row (crash between writes): recreate it.
      const job = await store.createDeletionJob({
        accountId: account.id,
        firebaseUid: account.firebaseUid,
      });
      onDeletionRequested?.(job)?.catch?.(() => {});
      return publicDeletionJob(job);
    }
    if (account.status !== 'active') {
      throw forbidden('This account is disabled', { code: 'ACCOUNT_DISABLED' });
    }
    if (confirm !== 'DELETE') {
      throw badRequest('Type DELETE to confirm account deletion', {
        code: 'DELETE_CONFIRM_REQUIRED',
      });
    }
    if (!verifier) {
      throw new HttpError(501, 'Firebase auth is not configured on this bridge', {
        code: 'AUTH_NOT_CONFIGURED',
      });
    }
    if (typeof idToken !== 'string' || !idToken) {
      throw unauthorized('Please sign in again to confirm deletion', { code: 'REAUTH_REQUIRED' });
    }
    let claims;
    try {
      claims = await verifier.verifyIdToken(idToken);
    } catch (error) {
      if (error instanceof IdTokenError) {
        if (error.code === 'CERTS_UNAVAILABLE') {
          throw new HttpError(503, 'Sign-in verification is temporarily unavailable', {
            code: 'AUTH_CERTS_UNAVAILABLE',
          });
        }
        throw unauthorized('Invalid or expired sign-in token', { code: error.code });
      }
      throw error;
    }
    if (claims.uid !== account.firebaseUid) {
      throw unauthorized('Please sign in again to confirm deletion', { code: 'REAUTH_REQUIRED' });
    }
    const freshForMs = deletionRecentAuthSec * 1000;
    if (
      typeof claims.authTimeMs !== 'number' ||
      !Number.isFinite(claims.authTimeMs) ||
      now() - claims.authTimeMs > freshForMs
    ) {
      throw unauthorized('Please sign in again to confirm deletion', { code: 'REAUTH_REQUIRED' });
    }
    const job = await store.createDeletionJob({
      accountId: account.id,
      firebaseUid: account.firebaseUid,
    });
    await store.setAccountStatus(account.id, 'pending-deletion');
    // Every other device loses access immediately; the requesting session
    // survives only so the client can poll the deletion status.
    await store.revokeOtherSessions(account.id, currentSessionId).catch(() => {});
    onDeletionRequested?.(job)?.catch?.(() => {});
    return publicDeletionJob(job);
  }

  async function getDeletionStatus(accountId) {
    const job = await store.getLatestDeletionJob(accountId);
    return publicDeletionJob(job);
  }

  // ---- invitations (invite-admin surface) ---------------------------------
  //
  // Codes are 256-bit random tokens; only their SHA-256 hash is stored and
  // the plaintext leaves the server exactly once, in the mint response.
  // The admin token guarding these calls lives in the route.

  async function createInviteCode({ emailHint = null, expiresAt = null } = {}) {
    const code = newToken();
    const invite = await store.createInvite({
      codeHash: hashToken(code),
      emailHint: typeof emailHint === 'string' && emailHint ? emailHint.slice(0, 254) : null,
      expiresAt: expiresAt ?? null,
    });
    // Never hand the stored hash back: the plaintext code above is the
    // only credential, and it leaves the server exactly once.
    const { codeHash: _omit, ...publicInvite } = invite;
    return { code, invite: publicInvite };
  }

  async function listInvites() {
    return store.listInvites();
  }

  async function revokeInvite(inviteId) {
    return store.revokeInvite(inviteId);
  }

  /** Per-account generated-avatar configuration (opaque JSON object). */
  async function getAvatarConfig(accountId) {
    const raw = await store.getAvatar(accountId);
    if (!raw) return null;
    try {
      const parsed = JSON.parse(raw);
      return parsed && typeof parsed === 'object' ? parsed : null;
    } catch {
      return null;
    }
  }

  async function saveAvatarConfig(accountId, config) {
    await store.upsertAvatar(accountId, JSON.stringify(config));
    return config;
  }

  return {
    getAvatarConfig,
    saveAvatarConfig,
    store,
    exchangeIdToken,
    refreshSession,
    authenticateAccessToken,
    logout,
    logoutAll,
    listDevices,
    revokeDevice,
    revokeOtherDevices,
    publicAccount,
    beginDeletion,
    getDeletionStatus,
    publicDeletionJob,
    createInviteCode,
    listInvites,
    revokeInvite,
    refreshReuseGraceSec,
  };
}
