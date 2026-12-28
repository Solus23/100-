/**
 * Dedicated storage for the encrypted master-key backup envelope.
 *
 * This is the authoritative home for the envelope (Phase 1 revision): a
 * per-owner record in Postgres, written transactionally. The Telegram
 * primary-channel copy the route also maintains is a durability fallback —
 * it survives a lost database, while this record survives wrong channel
 * configuration and doesn't depend on Telegram at restore time.
 *
 * Ownership (private multi-user deployment): every row carries an
 * `owner_id` — the account id for session uploads, or the `legacy`
 * sentinel for pre-ownership (legacy-secret) uploads, which the first
 * account claims via `claimLegacy`. Rotation and reads are always scoped
 * to one owner: one user's restore can never be served another's envelope.
 *
 * Rotation semantics (the transactional-migration requirement):
 *   - One row per owner.
 *   - `put` runs in one transaction: the current envelope moves to the
 *     `prev_*` columns and the new envelope becomes current, in the same
 *     commit. There is no observable state with neither, or with a torn
 *     current/previous pair.
 *   - Re-putting the identical bytes (same SHA-256) is a no-op rotation:
 *     `version` does not advance and `prev_*` is left untouched, so client
 *     retries cannot evict the last-known-good previous envelope.
 *   - Only the newest two envelopes are retained. A third upload replaces
 *     `prev_*`; the client re-uploads a fresh envelope after any successful
 *     restore, so two generations of redundancy is the working set.
 *
 * The server still cannot read these bytes: they are the client-built
 * AES-256-GCM envelope, stored opaquely like every other vault payload.
 *
 * Selection mirrors the vault store: Postgres when `DATABASE_URL` is
 * configured, otherwise an in-memory store (loud at boot, lost on restart).
 * The Postgres pool is opened lazily on first use so app construction stays
 * synchronous in tests.
 */
import { logger } from '../lib/logger.js';

const log = logger.child({ mod: 'key-backup-store' });

/** Owner segment for the pre-ownership (legacy-secret) pool. */
export const LEGACY_OWNER = 'legacy';

/** Maps an authenticated account id (or null for legacy) to its row owner. */
export function keyBackupOwnerOf(accountId) {
  return accountId ?? LEGACY_OWNER;
}

/**
 * Idempotent DDL, run lazily on first access (mirrors the vault store).
 * The original table had a single row (id = 1) with no owner; the ALTERs
 * backfill it to the legacy sentinel and add per-owner uniqueness. `id`
 * keeps its primary key (existing rows keep their value) and gains a
 * sequence default so per-owner inserts need no id bookkeeping.
 */
export const KEY_BACKUP_TABLE_DDL = `
CREATE TABLE IF NOT EXISTS vault_key_backup (
  id                        integer PRIMARY KEY,
  envelope                  bytea       NOT NULL,
  sha256                    text        NOT NULL,
  created_at                timestamptz NOT NULL DEFAULT now(),
  version                   integer     NOT NULL DEFAULT 1,
  telegram_message_id       bigint,
  prev_envelope             bytea,
  prev_sha256               text,
  prev_created_at           timestamptz,
  prev_version              integer,
  prev_telegram_message_id  bigint,
  updated_at                timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE vault_key_backup ADD COLUMN IF NOT EXISTS owner_id text;
UPDATE vault_key_backup SET owner_id = 'legacy' WHERE owner_id IS NULL;
ALTER TABLE vault_key_backup ALTER COLUMN owner_id SET NOT NULL;
CREATE UNIQUE INDEX IF NOT EXISTS vault_key_backup_owner_uidx ON vault_key_backup (owner_id);
CREATE SEQUENCE IF NOT EXISTS vault_key_backup_id_seq;
ALTER TABLE vault_key_backup ALTER COLUMN id SET DEFAULT nextval('vault_key_backup_id_seq');
SELECT setval('vault_key_backup_id_seq', GREATEST((SELECT COALESCE(MAX(id), 0) FROM vault_key_backup), 1));
`;

/**
 * A stored envelope plus its public metadata. `bytes` is always a private
 * copy: callers may mutate what they receive without corrupting the store.
 *
 * @typedef {{ bytes: Buffer, sha256: string, createdAt: string,
 *             version: number, telegramMessageId: number|null }} KeyBackupRecord
 */

/** Defensive copy so callers can never mutate stored state by reference. */
function copyRecord(record) {
  if (!record) return null;
  return { ...record, bytes: Buffer.from(record.bytes) };
}

/**
 * In-memory store: same contract, no persistence. Used when no DATABASE_URL
 * is configured (local development and tests).
 */
export function createMemoryKeyBackupStore() {
  /** ownerId -> { current, previous, counter } */
  const byOwner = new Map();

  const slot = (ownerId) => {
    let entry = byOwner.get(ownerId);
    if (!entry) {
      entry = { current: null, previous: null, counter: 0 };
      byOwner.set(ownerId, entry);
    }
    return entry;
  };

  return {
    kind: 'memory',

    /**
     * @param {Buffer} bytes
     * @param {string} sha256 hex digest of `bytes` (computed by the route)
     * @param {number|null} telegramMessageId channel copy id, when known
     * @param {string} ownerId row owner ('legacy' for the pooled row)
     * @returns {Promise<{ record: KeyBackupRecord, rotated: boolean }>}
     */
    async put(bytes, sha256, telegramMessageId = null, ownerId = LEGACY_OWNER) {
      const entry = slot(ownerId);
      if (entry.current && entry.current.sha256 === sha256) {
        // Idempotent retry: keep the newest channel copy id, rotate nothing.
        if (telegramMessageId != null) entry.current.telegramMessageId = telegramMessageId;
        return { record: copyRecord(entry.current), rotated: false };
      }
      entry.previous = entry.current;
      entry.counter += 1;
      entry.current = {
        bytes: Buffer.from(bytes),
        sha256,
        createdAt: new Date().toISOString(),
        version: entry.counter,
        telegramMessageId,
      };
      return { record: copyRecord(entry.current), rotated: true };
    },

    async getCurrent(ownerId = LEGACY_OWNER) {
      return copyRecord(byOwner.get(ownerId)?.current ?? null);
    },

    async getPrevious(ownerId = LEGACY_OWNER) {
      return copyRecord(byOwner.get(ownerId)?.previous ?? null);
    },

    /** Moves the legacy-pooled row to `accountId` (first-account claim). */
    async claimLegacy(accountId) {
      const legacy = byOwner.get(LEGACY_OWNER);
      if (!legacy?.current || byOwner.get(accountId)?.current) return false;
      byOwner.set(accountId, legacy);
      byOwner.delete(LEGACY_OWNER);
      return true;
    },

    /** Removes one owner's record; returns its records (Telegram ids) or null. */
    async deleteForOwner(ownerId) {
      const entry = byOwner.get(ownerId);
      if (!entry) return null;
      byOwner.delete(ownerId);
      return { current: copyRecord(entry.current), previous: copyRecord(entry.previous) };
    },
  };
}

/** Maps a `vault_key_backup` row (current or prev_* columns) to a record. */
function rowToRecord(row, prefix = '') {
  const bytes = row[`${prefix}envelope`];
  if (!bytes) return null;
  const createdAt = row[`${prefix}created_at`];
  const telegramId = row[`${prefix}telegram_message_id`];
  return {
    bytes: Buffer.from(bytes),
    sha256: row[`${prefix}sha256`],
    createdAt: createdAt instanceof Date ? createdAt.toISOString() : String(createdAt),
    version: Number(row[`${prefix}version`] ?? 0),
    // pg returns BIGINT as a string; message ids fit safely in a double.
    telegramMessageId: telegramId == null ? null : Number(telegramId),
    ownerId: row.owner_id ?? LEGACY_OWNER,
  };
}

/**
 * Postgres store. Rotation happens inside one transaction with the owner's
 * row locked (`SELECT ... FOR UPDATE`), so concurrent uploads for the same
 * owner serialize instead of interleaving current/previous.
 *
 * @param {import('pg').Pool} pool
 */
export function createPostgresKeyBackupStore(pool) {
  let schemaPromise = null;
  const ensureSchema = () => {
    schemaPromise ??= (async () => {
      await pool.query(KEY_BACKUP_TABLE_DDL);
      // RLS on, no policies: anon/authenticated PostgREST roles are denied;
      // the bridge's postgres/service_role connection (BYPASSRLS) is not.
      await pool.query('ALTER TABLE vault_key_backup ENABLE ROW LEVEL SECURITY');
    })();
    return schemaPromise;
  };

  return {
    kind: 'postgres',

    async put(bytes, sha256, telegramMessageId = null, ownerId = LEGACY_OWNER) {
      await ensureSchema();
      const client = await pool.connect();
      try {
        await client.query('BEGIN');
        // Ensure the owner's row exists so FOR UPDATE has something to lock
        // (and the unique index arbitrates a concurrent first upload).
        await client.query(
          `INSERT INTO vault_key_backup
             (owner_id, envelope, sha256, created_at, version, telegram_message_id, updated_at)
           VALUES ($1, $2, $3, $4, 0, NULL, $4)
           ON CONFLICT (owner_id) DO NOTHING`,
          [ownerId, bytes, sha256, new Date()],
        );
        const { rows } = await client.query(
          'SELECT * FROM vault_key_backup WHERE owner_id = $1 FOR UPDATE',
          [ownerId],
        );
        const currentRow = rows[0];
        const now = new Date();

        if (!currentRow.prev_envelope && Number(currentRow.version) === 0) {
          // Fresh placeholder row written above: fill it in place.
          await client.query(
            `UPDATE vault_key_backup
                SET envelope = $2, sha256 = $3, created_at = $4, version = 1,
                    telegram_message_id = $5, updated_at = $4
              WHERE owner_id = $1`,
            [ownerId, bytes, sha256, now, telegramMessageId],
          );
          await client.query('COMMIT');
          return {
            record: {
              bytes: Buffer.from(bytes),
              sha256,
              createdAt: now.toISOString(),
              version: 1,
              telegramMessageId,
              ownerId,
            },
            rotated: true,
          };
        }

        if (currentRow.sha256 === sha256) {
          if (
            telegramMessageId != null &&
            (currentRow.telegram_message_id == null ||
              String(currentRow.telegram_message_id) !== String(telegramMessageId))
          ) {
            await client.query(
              'UPDATE vault_key_backup SET telegram_message_id = $1, updated_at = now() WHERE owner_id = $2',
              [telegramMessageId, ownerId],
            );
          }
          await client.query('COMMIT');
          return { record: rowToRecord(currentRow), rotated: false };
        }

        await client.query(
          `UPDATE vault_key_backup SET
             prev_envelope = envelope,
             prev_sha256 = sha256,
             prev_created_at = created_at,
             prev_version = version,
             prev_telegram_message_id = telegram_message_id,
             envelope = $1,
             sha256 = $2,
             created_at = $3,
             version = version + 1,
             telegram_message_id = $4,
             updated_at = now()
           WHERE owner_id = $5`,
          [bytes, sha256, now, telegramMessageId, ownerId],
        );
        await client.query('COMMIT');
        return {
          record: {
            bytes: Buffer.from(bytes),
            sha256,
            createdAt: now.toISOString(),
            version: Number(currentRow.version) + 1,
            telegramMessageId,
            ownerId,
          },
          rotated: true,
        };
      } catch (error) {
        await client.query('ROLLBACK').catch(() => {});
        throw error;
      } finally {
        client.release();
      }
    },

    async getCurrent(ownerId = LEGACY_OWNER) {
      await ensureSchema();
      const { rows } = await pool.query(
        'SELECT * FROM vault_key_backup WHERE owner_id = $1',
        [ownerId],
      );
      if (!rows.length || Number(rows[0].version) === 0) return null;
      return rowToRecord(rows[0]);
    },

    async getPrevious(ownerId = LEGACY_OWNER) {
      await ensureSchema();
      const { rows } = await pool.query(
        'SELECT * FROM vault_key_backup WHERE owner_id = $1',
        [ownerId],
      );
      return rows.length ? rowToRecord(rows[0], 'prev_') : null;
    },

    /** Moves the legacy-pooled row to `accountId` (first-account claim). */
    async claimLegacy(accountId) {
      await ensureSchema();
      try {
        const { rowCount } = await pool.query(
          'UPDATE vault_key_backup SET owner_id = $1 WHERE owner_id = $2',
          [accountId, LEGACY_OWNER],
        );
        return (rowCount ?? 0) > 0;
      } catch {
        // Unique violation: the account already has its own row.
        return false;
      }
    },

    /** Removes one owner's record; returns its records (Telegram ids) or null. */
    async deleteForOwner(ownerId) {
      await ensureSchema();
      const { rows } = await pool.query(
        'DELETE FROM vault_key_backup WHERE owner_id = $1 RETURNING *',
        [ownerId],
      );
      if (!rows.length) return null;
      return {
        current: Number(rows[0].version) === 0 ? null : rowToRecord(rows[0]),
        previous: rowToRecord(rows[0], 'prev_'),
      };
    },
  };
}

/**
 * Chooses the implementation from config, mirroring `createStore`: Postgres
 * when `DATABASE_URL` is set, in-memory otherwise. The pool connects lazily
 * on first use so constructing the store never blocks app startup.
 *
 * @param {ReturnType<import('../config.js').getConfig>} config
 */
export function createKeyBackupStore(config) {
  const databaseUrl = config?.database?.url ?? '';

  let storePromise = null;
  const getStore = () => {
    storePromise ??= (async () => {
      if (!databaseUrl) {
        return createMemoryKeyBackupStore();
      }
      const { connectPool } = await import('../db.js');
      const pool = await connectPool(databaseUrl);
      log.info('using PostgreSQL master-key backup record', { provider: 'pg' });
      return createPostgresKeyBackupStore(pool);
    })();
    return storePromise;
  };

  return {
    kind: 'postgres-lazy',
    async put(bytes, sha256, telegramMessageId, ownerId) {
      return (await getStore()).put(bytes, sha256, telegramMessageId, ownerId);
    },
    async getCurrent(ownerId) {
      return (await getStore()).getCurrent(ownerId);
    },
    async getPrevious(ownerId) {
      return (await getStore()).getPrevious(ownerId);
    },
    async claimLegacy(accountId) {
      return (await getStore()).claimLegacy(accountId);
    },
    async deleteForOwner(ownerId) {
      return (await getStore()).deleteForOwner(ownerId);
    },
  };
}
