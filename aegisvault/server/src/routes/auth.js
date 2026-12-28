/**
 * /auth/* — account sign-in, TELEVAULT session exchange/refresh, devices,
 * and the per-account recovery-envelope slot.
 *
 * Security posture:
 *  - POST /session is the only entry point and it demands a Firebase ID
 *    token verified server-side (see idTokenVerifier). No account id, no
 *    email, and no password is ever accepted or trusted from the client.
 *  - /refresh rotates single-use tokens; reuse of a rotated token revokes
 *    every session for the account (handled in the service).
 *  - The recovery-envelope slot stores an OPAQUE client-encrypted string.
 *    The server cannot decrypt it: the wrist key is derived on-device
 *    from the user's password / recovery key (see FIREBASE_SETUP.md).
 *    Storing it here only makes it *findable* after a reinstall, bound to
 *    the verified account instead of an anonymous device.
 *  - Nothing here logs tokens, emails beyond routine account ids, or any
 *    envelope content.
 */
import { Router } from 'express';
import { createHash } from 'node:crypto';
import { badRequest, unauthorized, forbidden, notFound, HttpError } from '../lib/errors.js';
import { safeEqual } from '../lib/crypto-utils.js';

const MAX_ENVELOPE_CHARS = 65_536;

function bearerToken(req) {
  const header = req.get('authorization') ?? '';
  const match = /^Bearer\s+(.+)$/i.exec(header.trim());
  return match ? match[1].trim() : null;
}

export function createAuthRouter({ config, sessionService, deletionWorker = null }) {
  const router = Router();

  async function requireSession(req) {
    const token = bearerToken(req);
    const auth = token ? await sessionService.authenticateAccessToken(token) : null;
    if (!auth) throw unauthorized('Invalid or expired access token');
    // A pending-deletion account may read its status and sign out, but no
    // /auth writes (avatar, recovery envelope) run while deletion is in
    // flight — the worker is removing those records.
    if (
      auth.account.status === 'pending-deletion' &&
      (req.method === 'PUT' || req.method === 'PATCH')
    ) {
      throw forbidden('This account is being deleted', { code: 'ACCOUNT_PENDING_DELETION' });
    }
    req.account = auth.account;
    req.session = auth.session;
    req.accessToken = token;
    return auth;
  }

  // Invite administration (private deployment). Guarded by a server-side
  // admin token that never ships in the APK; the route 501s when the
  // token is unconfigured so a missing env var cannot become an open mint.
  function requireInviteAdmin(req) {
    const configured = config?.auth?.inviteAdminToken ?? '';
    if (!configured) {
      throw new HttpError(501, 'Invitation administration is not configured on this bridge', {
        code: 'INVITES_NOT_CONFIGURED',
      });
    }
    const presented =
      req.get('x-invite-admin-token') ?? bearerToken(req) ?? '';
    if (!presented || !safeEqual(presented, configured)) {
      throw forbidden('Invalid invitation admin token', { code: 'INVALID_ADMIN_TOKEN' });
    }
  }

  // Per-account generated-avatar configuration. The config is compact
  // option indices (see the Android avatar engine); the bridge stores it
  // opaquely per account so the avatar follows the user across devices.
  router.get('/avatar', async (req, res, next) => {
    try {
      const { account } = await requireSession(req);
      res.status(200).json({ avatar: await sessionService.getAvatarConfig(account.id) });
    } catch (error) {
      next(error);
    }
  });

  router.put('/avatar', async (req, res, next) => {
    try {
      const { account } = await requireSession(req);
      const { config } = req.body ?? {};
      if (!config || typeof config !== 'object' || Array.isArray(config)) {
        throw badRequest('`config` object is required');
      }
      if (JSON.stringify(config).length > 8192) {
        throw badRequest('Avatar configuration is too large');
      }
      res.status(200).json({ avatar: await sessionService.saveAvatarConfig(account.id, config) });
    } catch (error) {
      next(error);
    }
  });

  // Exchange a verified Firebase ID token for short-lived bridge sessions.
  // `inviteCode` is required for a NEW account when the deployment is
  // invite-only (enforced server-side in the session service).
  router.post('/session', async (req, res, next) => {
    try {
      const { idToken, deviceLabel, inviteCode } = req.body ?? {};
      if (typeof idToken !== 'string' || !idToken) {
        throw badRequest('`idToken` is required');
      }
      let result;
      try {
        result = await sessionService.exchangeIdToken(idToken, { deviceLabel, inviteCode });
      } catch (error) {
        if (error && error.code === 'AUTH_NOT_CONFIGURED') {
          throw new HttpError(501, 'Firebase auth is not configured on this bridge', {
            code: 'AUTH_NOT_CONFIGURED',
          });
        }
        throw error;
      }
      res.status(200).json(result);
    } catch (error) {
      next(error);
    }
  });

  // Rotate a refresh token. The presented token is single-use.
  router.post('/refresh', async (req, res, next) => {
    try {
      const { refreshToken } = req.body ?? {};
      if (typeof refreshToken !== 'string' || !refreshToken) {
        throw badRequest('`refreshToken` is required');
      }
      const result = await sessionService.refreshSession(refreshToken);
      res.status(200).json(result);
    } catch (error) {
      next(error);
    }
  });

  router.post('/logout', async (req, res, next) => {
    try {
      const token = bearerToken(req);
      if (token) await sessionService.logout(token);
      res.status(204).end();
    } catch (error) {
      next(error);
    }
  });

  router.post('/logout-all', async (req, res, next) => {
    try {
      const { account } = await requireSession(req);
      const revoked = await sessionService.logoutAll(account.id);
      res.status(200).json({ revoked });
    } catch (error) {
      next(error);
    }
  });

  router.get('/me', async (req, res, next) => {
    try {
      const { account } = await requireSession(req);
      res.status(200).json({ account: sessionService.publicAccount(account) });
    } catch (error) {
      next(error);
    }
  });

  router.get('/devices', async (req, res, next) => {
    try {
      const { account, session } = await requireSession(req);
      const devices = await sessionService.listDevices(account.id, session.id);
      res.status(200).json({ devices });
    } catch (error) {
      next(error);
    }
  });

  // Revoke one other device. The current session cannot be revoked this
  // way (it ends via /logout); another account's session id reads as 404.
  router.delete('/devices/:id', async (req, res, next) => {
    try {
      const { account, session } = await requireSession(req);
      const outcome = await sessionService.revokeDevice(account.id, req.params.id, session.id);
      if (outcome === 'not-found') throw notFound('Device session not found');
      if (outcome === 'current') throw badRequest('Sign out to end the current session');
      res.status(200).json({ revoked: true });
    } catch (error) {
      next(error);
    }
  });

  // Sign out everywhere else: revoke all of the account's sessions except
  // the one presenting this request.
  router.post('/devices/revoke-others', async (req, res, next) => {
    try {
      const { account, session } = await requireSession(req);
      const revoked = await sessionService.revokeOtherDevices(account.id, session.id);
      res.status(200).json({ revoked });
    } catch (error) {
      next(error);
    }
  });

  // ---- permanent account deletion -------------------------------------
  //
  // POST /delete-account gates entry (typed DELETE + fresh Firebase
  // reauthentication, enforced in the session service) and starts the
  // durable, retryable job. GET /delete-account/status polls it — the
  // requesting session stays valid for exactly this while pending.
  // POST /delete-account/finalize is the client-deletes-its-own-Firebase-
  // user path (no service account configured): it only completes the job
  // once the worker confirms every vault-side record is already gone.
  router.post('/delete-account', async (req, res, next) => {
    try {
      const { account, session } = await requireSession(req);
      const { confirm, idToken } = req.body ?? {};
      const deletion = await sessionService.beginDeletion(account, session.id, {
        confirm,
        idToken,
      });
      res.status(202).json({ deletion });
    } catch (error) {
      next(error);
    }
  });

  router.get('/delete-account/status', async (req, res, next) => {
    try {
      const { account } = await requireSession(req);
      const deletion = await sessionService.getDeletionStatus(account.id);
      res.status(200).json({ deletion });
    } catch (error) {
      next(error);
    }
  });

  router.post('/delete-account/finalize', async (req, res, next) => {
    try {
      const { account } = await requireSession(req);
      if (!deletionWorker) {
        throw new HttpError(501, 'Account deletion worker is not available', {
          code: 'DELETION_WORKER_UNAVAILABLE',
        });
      }
      const job = await deletionWorker.finalizeClientDeletion(account.id);
      if (!job) {
        throw new HttpError(409, 'Vault deletion has not finished yet', {
          code: 'DELETION_NOT_READY',
        });
      }
      res.status(200).json({ deletion: sessionService.publicDeletionJob(job) });
    } catch (error) {
      next(error);
    }
  });

  // ---- invitation administration ---------------------------------------
  router.post('/invites', async (req, res, next) => {
    try {
      requireInviteAdmin(req);
      const { emailHint, expiresInDays } = req.body ?? {};
      let expiresAt = null;
      if (expiresInDays !== undefined && expiresInDays !== null) {
        const days = Number(expiresInDays);
        if (!Number.isFinite(days) || days <= 0 || days > 365) {
          throw badRequest('`expiresInDays` must be between 1 and 365');
        }
        expiresAt = new Date(Date.now() + days * 86_400_000).toISOString();
      }
      const { code, invite } = await sessionService.createInviteCode({
        emailHint: typeof emailHint === 'string' ? emailHint : null,
        expiresAt,
      });
      // The plaintext code exists only in this response.
      res.status(201).json({ code, invite });
    } catch (error) {
      next(error);
    }
  });

  router.get('/invites', async (req, res, next) => {
    try {
      requireInviteAdmin(req);
      res.status(200).json({ invites: await sessionService.listInvites() });
    } catch (error) {
      next(error);
    }
  });

  router.delete('/invites/:id', async (req, res, next) => {
    try {
      requireInviteAdmin(req);
      const revoked = await sessionService.revokeInvite(req.params.id);
      if (!revoked) throw notFound('Invitation not found');
      res.status(200).json({ revoked: true });
    } catch (error) {
      next(error);
    }
  });

  // Recovery envelope (opaque to the server by design).
  router.put('/recovery-envelope', async (req, res, next) => {
    try {
      const { account } = await requireSession(req);
      const { envelope } = req.body ?? {};
      if (typeof envelope !== 'string' || !envelope || envelope.length > MAX_ENVELOPE_CHARS) {
        throw badRequest('`envelope` must be a non-empty string up to 64K characters');
      }
      const sha256 = createHash('sha256').update(envelope, 'utf8').digest('hex');
      await sessionService.store.setRecoveryEnvelope(account.id, envelope, sha256);
      res.status(200).json({ sha256, hasEnvelope: true });
    } catch (error) {
      next(error);
    }
  });

  router.get('/recovery-envelope', async (req, res, next) => {
    try {
      const { account } = await requireSession(req);
      if (!account.recoveryEnvelopeRef) {
        throw notFound('No recovery envelope stored for this account', {
          code: 'NO_RECOVERY_ENVELOPE',
        });
      }
      res.status(200).json({
        envelope: account.recoveryEnvelopeRef,
        sha256: account.recoveryEnvelopeSha256,
      });
    } catch (error) {
      next(error);
    }
  });

  return router;
}
