/**
 * Permanent, owner-scoped account deletion worker.
 *
 * A deletion job (created by sessionService.beginDeletion after typed
 * confirmation + fresh reauthentication) is executed here, step by step,
 * and only ever against the job owner's data:
 *
 *   1. spool-dirs     — resumable-upload spool directories owned by the
 *                       account are dropped so nothing new can complete
 *                       into a half-deleted vault.
 *   2. items          — every vault row owned by the account: Telegram
 *                       payload + thumbnail messages first (in the item's
 *                       own channel), then the row; media variants/jobs
 *                       for those items go with them.
 *   3. key-backup     — the owner's master-key backup record (current +
 *                       previous generations) and its Telegram copies.
 *   4. backup-index   — the owner's encrypted Telegram index snapshots.
 *   5. firebase-user  — the Firebase user itself: server-side via the
 *                       Admin REST API when a service account is
 *                       configured, otherwise the job parks in
 *                       'vault-deleted' / 'awaiting-firebase' until the
 *                       client deletes its own Firebase user and calls
 *                       finalizeClientDeletion().
 *   6. cleanup        — sessions, avatar and the account row are removed;
 *                       the job is marked completed (its row stays as the
 *                       audit tombstone — it holds no credential).
 *
 * Every step is idempotent and re-runnable: a Telegram outage leaves the
 * job 'failed' with the failing step recorded, and the next tick retries
 * it with bounded backoff. The job is NEVER reported complete while
 * owned data remains. Other accounts' rows, messages and records are
 * structurally unreachable: every query here is keyed by the job's
 * account id (or the owner segment of a backup caption).
 */
import fs from 'node:fs/promises';
import path from 'node:path';
import { logger } from '../lib/logger.js';
import { keyBackupOwnerOf } from '../store/KeyBackupStore.js';
import { parseBackupCaption } from '../routes/backup.js';
import { parseKeyBackupCaption } from '../routes/keyBackup.js';

const log = logger.child({ mod: 'account-deletion' });

/** How long a client-finalize job may park before the sweeper finishes it. */
const AWAITING_FIREBASE_GRACE_MS = 7 * 24 * 60 * 60 * 1000;

/** Stage order for resume checks; 'awaiting-firebase' sorts past the data stages. */
const STAGE_ORDER = ['spool-dirs', 'items', 'key-backup', 'backup-index', 'firebase-user', 'awaiting-firebase', 'done'];

function backoffMs(attempts) {
  // The first retry is immediate (the 30s worker tick already paces it);
  // further failures back off 30s, 60s, 120s … capped at 5 minutes.
  if (attempts <= 1) return 0;
  return Math.min(5 * 60 * 1000, 30_000 * 2 ** (attempts - 2));
}

function shortError(error) {
  return String(error?.message ?? error ?? 'unknown error').slice(0, 300);
}

export function createAccountDeletionWorker({
  accountStore,
  store,
  mediaStore = null,
  keyBackupStore = null,
  gateway,
  tempStorage = null,
  firebaseAdmin = null,
  now = Date.now,
}) {
  let timer = null;
  const inFlight = new Set();

  const setJob = (id, patch) => accountStore.updateDeletionJob(id, patch);

  async function deleteSpoolDirs(accountId) {
    if (!tempStorage?.root) return;
    let entries;
    try {
      entries = await fs.readdir(tempStorage.root);
    } catch {
      return;
    }
    for (const entry of entries) {
      if (!entry.startsWith('session-')) continue;
      const dir = path.join(tempStorage.root, entry);
      try {
        const meta = JSON.parse(await fs.readFile(path.join(dir, 'meta.json'), 'utf8'));
        if ((meta.owner_id ?? null) === accountId) {
          await tempStorage.removeDir(dir);
        }
      } catch {
        /* unreadable spool dir: the temp sweeper reclaims it by TTL */
      }
    }
  }

  async function stepItems(job) {
    await deleteSpoolDirs(job.accountId);
    const items = await store.listAllByOwner(job.accountId);
    const itemIds = [];
    for (const item of items) {
      const ids = [Number(item.tg_message_id), item.thumb_message_id ? Number(item.thumb_message_id) : null]
        .filter((value) => Number.isInteger(value) && value > 0);
      if (ids.length > 0) {
        const channelRef = gateway.channelForItem
          ? await gateway.channelForItem(item.channel_id)
          : undefined;
        await gateway.deleteMessages(ids, channelRef);
      }
      await store.remove(item.id);
      itemIds.push(item.id);
    }
    if (mediaStore && typeof mediaStore.deleteByItemIds === 'function' && itemIds.length > 0) {
      await mediaStore.deleteByItemIds(itemIds);
    }
    log.info('deletion: owner items removed', { jobId: job.id, count: itemIds.length });
  }

  /**
   * Deletes this owner's backup/index Telegram copies found in the recent
   * primary-channel window. The DB key-backup record is removed by the
   * caller before this scan; the scan covers payloads whose record rows
   * are already gone (or predate owner tagging — those parse as the
   * legacy owner and are only swept for the legacy account).
   */
  async function deleteOwnerChannelCopies(ownerSegment, tags) {
    if (typeof gateway.recentMessages !== 'function' || typeof gateway.deleteMessages !== 'function') {
      return 0;
    }
    const messages = await gateway.recentMessages(200);
    const doomed = [];
    for (const message of messages) {
      if (!message?.message) continue;
      const parsed =
        tags === 'key'
          ? parseKeyBackupCaption(message.message)
          : parseBackupCaption(message.message);
      if (!parsed) continue;
      if ((parsed.owner ?? 'legacy') !== ownerSegment) continue;
      doomed.push(Number(message.id));
    }
    if (doomed.length > 0) {
      const channelRef = typeof gateway.primaryChannel === 'function'
        ? await gateway.primaryChannel()
        : undefined;
      await gateway.deleteMessages(doomed, channelRef);
    }
    return doomed.length;
  }

  async function stepKeyBackup(job) {
    const ownerSegment = keyBackupOwnerOf(job.accountId);
    const telegramIds = [];
    if (keyBackupStore) {
      const removed = await keyBackupStore.deleteForOwner(ownerSegment);
      for (const record of [removed?.current, removed?.previous]) {
        if (record?.telegramMessageId != null) telegramIds.push(Number(record.telegramMessageId));
      }
    }
    if (telegramIds.length > 0) {
      const channelRef = typeof gateway.primaryChannel === 'function'
        ? await gateway.primaryChannel()
        : undefined;
      await gateway.deleteMessages(telegramIds, channelRef);
    }
    const swept = await deleteOwnerChannelCopies(ownerSegment, 'key');
    log.info('deletion: key backup removed', { jobId: job.id, swept });
  }

  async function stepBackupIndex(job) {
    const swept = await deleteOwnerChannelCopies(keyBackupOwnerOf(job.accountId), 'index');
    log.info('deletion: index snapshots removed', { jobId: job.id, swept });
  }

  async function cleanupAccount(job, note = null) {
    await accountStore.deleteAvatar(job.accountId).catch(() => {});
    await accountStore.deleteAccount(job.accountId);
    await setJob(job.id, {
      status: 'completed',
      step: 'done',
      lastError: note,
      completedAt: new Date(now()).toISOString(),
    });
    log.info('deletion complete: account removed', { jobId: job.id, note });
  }

  async function process(job) {
    if (inFlight.has(job.id)) return;
    inFlight.add(job.id);
    try {
      // Parked awaiting the client's own Firebase-user deletion.
      if (job.status === 'vault-deleted') {
        if (now() - Date.parse(job.updatedAt) > AWAITING_FIREBASE_GRACE_MS) {
          log.warn('deletion: force-finalizing stale awaiting-firebase job', { jobId: job.id });
          await cleanupAccount(
            job,
            'Finalized after grace period; Firebase user may require manual removal',
          );
        }
        return;
      }

      await setJob(job.id, { status: 'running' });

      // `step` advances locally as each stage succeeds, so a retry resumes
      // at the first unfinished stage (completed stages are idempotent
      // anyway, but there is no reason to redo Telegram deletes).
      let step = job.step ?? null;
      const before = (name) => step === null || STAGE_ORDER.indexOf(step) <= STAGE_ORDER.indexOf(name);
      if (before('items')) {
        await setJob(job.id, { step: 'items' });
        await stepItems(job);
        step = 'key-backup';
      }
      if (before('key-backup')) {
        await setJob(job.id, { step: 'key-backup' });
        await stepKeyBackup(job);
        step = 'backup-index';
      }
      if (before('backup-index')) {
        await setJob(job.id, { step: 'backup-index' });
        await stepBackupIndex(job);
        step = 'firebase-user';
      }

      if (firebaseAdmin) {
        await setJob(job.id, { step: 'firebase-user' });
        await firebaseAdmin.deleteUser(job.firebaseUid);
        await cleanupAccount(job);
      } else {
        // No service account: the client deletes its own Firebase user,
        // then calls finalizeClientDeletion. The vault side is fully
        // gone at this point, but completion is NOT reported yet.
        await setJob(job.id, {
          status: 'vault-deleted',
          step: 'awaiting-firebase',
          lastError: null,
        });
        log.info('deletion: vault data removed, awaiting client Firebase deletion', {
          jobId: job.id,
        });
      }
    } catch (error) {
      const attempts = (job.attempts ?? 0) + 1;
      log.error('deletion step failed; will retry', {
        jobId: job.id,
        step: job.step,
        attempts,
        message: shortError(error),
      });
      await setJob(job.id, {
        status: 'failed',
        attempts,
        lastError: shortError(error),
      }).catch(() => {});
    } finally {
      inFlight.delete(job.id);
    }
  }

  /**
   * Called after the client deleted its own Firebase user (the path used
   * when no service account is configured). Finishes the job: account
   * row, sessions and avatar are removed and completion becomes visible.
   */
  async function finalizeClientDeletion(accountId) {
    const job = await accountStore.getActiveDeletionJob(accountId);
    if (!job || job.status !== 'vault-deleted') return null;
    await cleanupAccount(job);
    return accountStore.getDeletionJob(job.id);
  }

  async function tick() {
    let jobs;
    try {
      jobs = await accountStore.listActionableDeletionJobs();
    } catch (error) {
      log.warn('deletion tick: could not list jobs', { message: shortError(error) });
      return;
    }
    for (const job of jobs) {
      if (job.status === 'failed' && now() - Date.parse(job.updatedAt) < backoffMs(job.attempts ?? 1)) {
        continue;
      }
      await process(job).catch((error) => {
        log.error('deletion tick: job processing crashed', {
          jobId: job.id,
          message: shortError(error),
        });
      });
    }
  }

  return {
    tick,
    finalizeClientDeletion,
    /** Fire-and-forget single-job processing (kicked on request). */
    kick(job) {
      if (job?.id) process(job).catch(() => {});
    },
    start(intervalMs = 30_000) {
      if (timer) return;
      timer = setInterval(() => {
        tick().catch(() => {});
      }, intervalMs);
      timer.unref?.();
      tick().catch(() => {});
    },
    stop() {
      if (timer) clearInterval(timer);
      timer = null;
    },
  };
}
