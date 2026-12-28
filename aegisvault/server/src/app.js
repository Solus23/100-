/**
 * Express application factory.
 *
 * Everything is injected (store, gateway, config) which keeps the HTTP layer
 * unit-testable without Telegram or Supabase credentials.
 */
import express from 'express';
import cors from 'cors';

import { createHealthHandlers } from './routes/health.js';
import { createItemsRouter } from './routes/items.js';
import { createUploadRouter } from './routes/upload.js';
import { createResumableUploadRouter } from './routes/resumableUpload.js';
import { createStreamRouter } from './routes/stream.js';
import { createMediaRouter, createMediaStore } from './routes/mediaVariants.js';
import { createBackupRouter } from './routes/backup.js';
import { createKeyBackupRouter } from './routes/keyBackup.js';
import { createKeyBackupStore } from './store/KeyBackupStore.js';
import { createAuthMiddleware } from './middleware/auth.js';
import { createVaultAuthMiddleware } from './middleware/sessionAuth.js';
import { createAccountStore } from './store/AccountStore.js';
import { createIdTokenVerifier } from './auth/idTokenVerifier.js';
import { createSessionService } from './auth/sessionService.js';
import { createAuthRouter } from './routes/auth.js';
import { createRateLimiter } from './middleware/rateLimit.js';
import { requestLog } from './middleware/requestLog.js';
import { errorHandler, notFoundHandler } from './middleware/errors.js';
import { createUploadService } from './services/uploadService.js';
import { createAccountDeletionWorker } from './services/accountDeletion.js';
import { createFirebaseAdminDeleter } from './services/firebaseAdmin.js';
import { logger } from './lib/logger.js';
import { resolveDependency } from './lib/ready.js';

/**
 * @param {object} deps
 * @param {ReturnType<import('./config.js').getConfig>} deps.config
 * @param {object | Promise<object>} deps.store
 *        A ready store, or a promise for one. A promise is wrapped so requests
 *        that arrive before it resolves get a 503 instead of hanging.
 * @param {object | Promise<object>} deps.gateway same contract as `store`
 * @param {ReturnType<import('./services/tempStorage.js').createTempStorage>} deps.tempStorage
 */
export function createApp({ config, store: storeDep, gateway: gatewayDep, tempStorage, keyBackupStore: keyBackupStoreDep, accountStore: accountStoreDep, idTokenVerifier: idTokenVerifierDep, sessionNow: sessionNowDep }) {
  // Boot order on Render means the listener exists before these are connected.
  // Passing a promise keeps the port answering (/ping) while Supabase and the
  // MTProto session are still opening.
  const store = resolveDependency(storeDep, 'metadata store');
  const gateway = resolveDependency(gatewayDep, 'telegram gateway');

  const app = express();

  // Render terminates TLS in front of us; trust its proxy so req.ip and
  // X-Forwarded-* behave.
  app.set('trust proxy', 1);
  app.disable('x-powered-by');
  app.set('etag', false); // /stream sets its own strong ETag

  app.use(
    cors({
      origin:
        !config.corsOrigin
          ? false
          : config.corsOrigin === '*'
            ? '*'
            : config.corsOrigin.split(',').map((value) => value.trim()).filter(Boolean),
      methods: ['GET', 'HEAD', 'POST', 'PATCH', 'DELETE', 'OPTIONS'],
      allowedHeaders: [
        'Authorization',
        'Content-Type',
        'Range',
        'If-None-Match',
        'If-Range',
        'X-Request-Id',
      ],
      exposedHeaders: [
        'Content-Range',
        'Accept-Ranges',
        'Content-Length',
        'ETag',
        'X-Request-Id',
        'X-Vault-Item-Id',
        'X-Vault-Encrypted-Name',
        'X-Vault-Iv-Hex',
        'Retry-After',
      ],
      maxAge: 600,
    }),
  );

  app.use(requestLog);

  // JSON bodies for PATCH /items/:id. Express 5 no longer ships a default
  // parser, and multipart bodies are handled by multer further down.
  app.use(express.json({ limit: '1mb', type: 'application/json' }));

  const uploadService = createUploadService({ store, gateway, config, tempStorage });

  // ---- public -----------------------------------------------------------
  // /ping must never require a token: the Android app calls it on unlock to
  // wake a sleeping Render instance.
  // Account auth (Batch 2). Defaults keep today's behaviour exactly: with
  // AUTH_REQUIRED unset the vault routes use the legacy shared secret and
  // /auth/* simply reports AUTH_NOT_CONFIGURED until a Firebase project id
  // is set. Both collaborators are injectable for tests. Created before the
  // health handlers so /health can report the real store kind.
  const accountStore = accountStoreDep ?? createAccountStore(config);
  const { ping, health } = createHealthHandlers({ store, gateway, config, startedAt: Date.now(), accountStoreKind: accountStore.kind, authConfigured: Boolean(config.auth?.firebaseProjectId) });
  const idTokenVerifier =
    idTokenVerifierDep === undefined
      ? createIdTokenVerifier({ projectId: config.auth?.firebaseProjectId })
      : idTokenVerifierDep;
  // Key-backup store created early: the first-account legacy-claim closure
  // below closes over it (the /key-backup router reuses the same instance).
  const keyBackupStoreEarly = keyBackupStoreDep ?? createKeyBackupStore(config);

  // The deletion worker is assembled further down (it needs the media
  // store); holders let the session service kick it before that exists.
  const deletionState = { worker: null };

  const sessionService = createSessionService({
    verifier: idTokenVerifier,
    store: accountStore,
    accessTtlSec: config.auth?.accessTtlSec,
    refreshTtlSec: config.auth?.refreshTtlSec,
    refreshReuseGraceSec: config.auth?.refreshReuseGraceSec,
    now: sessionNowDep,
    inviteOnly: config.auth?.inviteOnly ?? false,
    maxAccounts: config.auth?.maxAccounts ?? 5,
    approvedEmails: config.auth?.approvedEmails ?? [],
    claimUnownedOnFirstAccount: config.auth?.claimUnownedOnFirstAccount ?? false,
    deletionRecentAuthSec: config.auth?.deletionRecentAuthSec ?? 600,
    onDeletionRequested: (job) => deletionState.worker?.kick(job),
    onFirstAccountClaim: async (accountId) => {
      // One-time migration marker: the unowned pre-ownership pool (items +
      // pooled key backup) belongs to the first account. Guarded by a
      // durable meta row so a later account can never re-claim it.
      if (await accountStore.getMeta('legacy-claimed-by')) return;
      await store.claimUnownedItems(accountId);
      await keyBackupStoreEarly.claimLegacy(accountId).catch(() => {});
      await accountStore.setMeta('legacy-claimed-by', accountId);
    },
  });

  app.get('/ping', ping);

  // Account sign-in + TELEVAULT sessions. Mounted before the authenticated
  // block because the router enforces its own per-route auth; the exchange
  // endpoint is tightly rate-limited (it is the credential-stuffing target).
  app.use(
    '/auth',
    createRateLimiter({ windowMs: 60_000, max: 30 }),
    createAuthRouter({
      config,
      sessionService,
      deletionWorker: {
        finalizeClientDeletion: (accountId) =>
          deletionState.worker?.finalizeClientDeletion(accountId) ?? null,
      },
    }),
  );

  // ---- authenticated ---------------------------------------------------
  const auth = createVaultAuthMiddleware({ config, sessionService });
  const limiter = createRateLimiter({ windowMs: 60_000, max: 600 });

  // Streaming is deliberately limited per IP but generously enough for
  // ExoPlayer's burst of range requests.
  const streamLimiter = createRateLimiter({ windowMs: 10_000, max: 240 });

  app.get('/health', auth, health);
  app.use('/items', auth, limiter, createItemsRouter({ store, gateway }));

  // Adaptive-streaming metadata + processing jobs. Same vault auth; the
  // media store shares the vault store's pool when PostgreSQL backs the
  // deployment (resolved lazily at first use, like the store itself).
  const mediaStore = createMediaStore({
    resolvePool: async () => (typeof store.pool !== 'undefined' ? store.pool : null),
  });
  app.use('/media', auth, limiter, createMediaRouter({ config, store, mediaStore }));
  app.use(
    '/upload',
    auth,
    createRateLimiter({ windowMs: 60_000, max: 60 }),
    createUploadRouter({ uploadService, config, tempStorage }),
  );
  // Resumable chunked uploads: many small requests per file, hence the
  // generous limiter (still only reachable with the bearer secret).
  app.use(
    '/uploads',
    auth,
    createRateLimiter({ windowMs: 60_000, max: 1800 }),
    createResumableUploadRouter({ uploadService, config, tempStorage }),
  );
  app.use('/stream', auth, streamLimiter, createStreamRouter({ store, gateway, config }));

  // Encrypted index snapshots. The blob is client-encrypted JSON, so the server
  // never sees the metadata it is storing. `uploadDir` is shared with the upload
  // route's temp storage so the same sweeper reclaims leaked spools.
  const backupRouter = createBackupRouter({ gateway, tempStorage, config });
  app.use('/backup-index', auth, createRateLimiter({ windowMs: 60_000, max: 10 }), backupRouter);
  // The brief's `GET /latest-index` spelling, as a top-level alias.
  app.use('/latest-index', auth, backupRouter);

  // Encrypted master-key backups: a wrapped copy of the vault master key so a
  // reinstall can recover the ORIGINAL key instead of minting a new one and
  // orphaning every stored file. Same opaque-blob contract as /backup-index.
  const keyBackupStore = keyBackupStoreEarly;
  const keyBackupRouter = createKeyBackupRouter({ gateway, tempStorage, config, keyBackupStore });

  // Permanent account deletion: durable jobs executed against the owner's
  // data only, retried by this worker until Telegram/Firebase cleanup is
  // verifiably done. fs the interval is unref'd so test processes exit.
  const firebaseAdmin = createFirebaseAdminDeleter({
    serviceAccountJson: config.auth?.firebaseServiceAccountJson ?? null,
  });
  deletionState.worker = createAccountDeletionWorker({
    accountStore,
    store,
    mediaStore,
    keyBackupStore,
    gateway,
    tempStorage,
    firebaseAdmin,
  });
  deletionState.worker.start();
  app.locals.deletionWorker = deletionState.worker;
  app.use('/key-backup', auth, createRateLimiter({ windowMs: 60_000, max: 10 }), keyBackupRouter);

  app.get('/', (req, res) => {
    res.json({
      service: 'aegisvault-bridge',
      endpoints: [
        'GET /ping',
        'POST /auth/session',
        'POST /auth/refresh',
        'POST /auth/logout',
        'POST /auth/logout-all',
        'GET /auth/me',
        'GET /auth/devices',
        'PUT /auth/recovery-envelope',
        'GET /auth/recovery-envelope',
        'POST /auth/delete-account',
        'GET /auth/delete-account/status',
        'POST /auth/delete-account/finalize',
        'POST /auth/invites (invite-admin token)',
        'GET /auth/invites (invite-admin token)',
        'DELETE /auth/invites/:id (invite-admin token)',
        'GET /health',
        'POST /upload',
        'GET /stream/:messageId',
        'GET /items',
        'GET /items/changes',
        'GET /items/:id',
        'PATCH /items/:id',
        'DELETE /items/:id',
        'POST /backup-index',
        'POST /key-backup',
        'GET /key-backup/latest',
        'GET /latest-index',
        'POST /items/:id/trash',
        'POST /items/:id/restore',
        'POST /items/trash/purge',
      ],
      docs: 'https://github.com/rsak0730-cmyk/100-/tree/arena/a06d99f3-100/aegisvault',
    });
  });

  app.use(notFoundHandler);
  app.use(errorHandler);

  logger.info('express app assembled');
  return app;
}
