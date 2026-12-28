/**
 * Adaptive-streaming variant + processing-job metadata.
 *
 * Two backends behind one interface:
 *  - PostgreSQL (production): `vault_item_variants` / `media_processing_jobs`,
 *    created by PostgresVaultStore's SCHEMA_SQL on the same pool.
 *  - In-memory: dev/test fallback so the routes behave identically with no
 *    database (variants simply don't survive a restart, like the
 *    in-memory vault store).
 *
 * Variant rows are *registered* by clients that generated renditions
 * on-device (the bridge only ever holds ciphertext — see
 * docs/MASTER_UPGRADE_AUDIT.md). The store itself never touches media
 * bytes; `storage_ref` is an opaque reference the client resolves through
 * the normal authenticated item endpoints.
 */
import { randomUUID } from 'node:crypto';

function toWireVariant(row) {
  if (!row) return null;
  return {
    id: row.id,
    itemId: row.item_id,
    kind: row.kind,
    label: row.label,
    width: row.width ?? null,
    height: row.height ?? null,
    bitrateBps: row.bitrate_bps === null || row.bitrate_bps === undefined ? null : Number(row.bitrate_bps),
    codec: row.codec ?? null,
    storageRef: row.storage_ref,
    createdAt: row.created_at instanceof Date ? row.created_at.toISOString() : row.created_at,
  };
}

function toWireJob(row) {
  if (!row) return null;
  const iso = (v) => (v === null || v === undefined ? null : v instanceof Date ? v.toISOString() : String(v));
  return {
    id: row.id,
    itemId: row.item_id,
    status: row.status,
    errorCode: row.error_code ?? null,
    createdAt: iso(row.created_at),
    updatedAt: iso(row.updated_at),
  };
}

export function createMemoryMediaStore() {
  const variants = [];
  const jobs = [];
  const nowIso = () => new Date().toISOString();
  return {
    kind: 'memory',
    async listVariants(itemId) {
      return variants.filter((v) => v.item_id === itemId).map(toWireVariant);
    },
    async addVariant(itemId, { kind, label, width, height, bitrateBps, codec, storageRef }) {
      const row = {
        id: randomUUID(),
        item_id: itemId,
        kind,
        label,
        width: width ?? null,
        height: height ?? null,
        bitrate_bps: bitrateBps ?? null,
        codec: codec ?? null,
        storage_ref: storageRef,
        created_at: nowIso(),
      };
      variants.push(row);
      return toWireVariant(row);
    },
    async createJob(itemId) {
      const row = {
        id: randomUUID(),
        item_id: itemId,
        status: 'queued',
        error_code: null,
        created_at: nowIso(),
        updated_at: nowIso(),
      };
      jobs.push(row);
      return toWireJob(row);
    },
    async listJobs(itemId) {
      return jobs.filter((j) => j.item_id === itemId).map(toWireJob);
    },
    async findActiveJob(itemId) {
      const job = jobs.find((j) => j.item_id === itemId && (j.status === 'queued' || j.status === 'running'));
      return job ? toWireJob(job) : null;
    },
    async updateJob(id, status, errorCode = null) {
      const job = jobs.find((j) => j.id === id);
      if (!job) return null;
      job.status = status;
      job.error_code = errorCode;
      job.updated_at = nowIso();
      return toWireJob(job);
    },
    async deleteByItemIds(itemIds) {
      const wanted = new Set(itemIds);
      let removed = 0;
      for (let i = variants.length - 1; i >= 0; i -= 1) {
        if (wanted.has(variants[i].item_id)) {
          variants.splice(i, 1);
          removed += 1;
        }
      }
      for (let i = jobs.length - 1; i >= 0; i -= 1) {
        if (wanted.has(jobs[i].item_id)) jobs.splice(i, 1);
      }
      return removed;
    },
  };
}

function createPostgresMediaStore(pool) {
  return {
    kind: 'postgres',
    async listVariants(itemId) {
      const { rows } = await pool.query(
        'SELECT * FROM vault_item_variants WHERE item_id = $1 ORDER BY created_at ASC',
        [itemId],
      );
      return rows.map(toWireVariant);
    },
    async addVariant(itemId, { kind, label, width, height, bitrateBps, codec, storageRef }) {
      const { rows } = await pool.query(
        `INSERT INTO vault_item_variants (item_id, kind, label, width, height, bitrate_bps, codec, storage_ref)
         VALUES ($1, $2, $3, $4, $5, $6, $7, $8) RETURNING *`,
        [itemId, kind, label, width ?? null, height ?? null, bitrateBps ?? null, codec ?? null, storageRef],
      );
      return toWireVariant(rows[0]);
    },
    async createJob(itemId) {
      const { rows } = await pool.query(
        "INSERT INTO media_processing_jobs (item_id, status) VALUES ($1, 'queued') RETURNING *",
        [itemId],
      );
      return toWireJob(rows[0]);
    },
    async listJobs(itemId) {
      const { rows } = await pool.query(
        'SELECT * FROM media_processing_jobs WHERE item_id = $1 ORDER BY created_at DESC',
        [itemId],
      );
      return rows.map(toWireJob);
    },
    async findActiveJob(itemId) {
      const { rows } = await pool.query(
        "SELECT * FROM media_processing_jobs WHERE item_id = $1 AND status IN ('queued', 'running') ORDER BY created_at DESC LIMIT 1",
        [itemId],
      );
      return rows[0] ? toWireJob(rows[0]) : null;
    },
    async updateJob(id, status, errorCode = null) {
      const { rows } = await pool.query(
        'UPDATE media_processing_jobs SET status = $2, error_code = $3, updated_at = now() WHERE id = $1 RETURNING *',
        [id, status, errorCode],
      );
      return rows[0] ? toWireJob(rows[0]) : null;
    },
    async deleteByItemIds(itemIds) {
      if (!itemIds.length) return 0;
      const { rowCount: variantRows } = await pool.query(
        'DELETE FROM vault_item_variants WHERE item_id = ANY($1::uuid[])',
        [itemIds],
      );
      await pool.query('DELETE FROM media_processing_jobs WHERE item_id = ANY($1::uuid[])', [
        itemIds,
      ]);
      return variantRows ?? 0;
    },
  };
}

/**
 * Chooses the backend from the vault store's pool. `resolvePool` is async
 * because the vault store may still be resolving (lazy boot); it returns
 * the pg pool for PostgreSQL deployments or null for in-memory ones, in
 * which case a memory media store is used (variants registered against a
 * metadata store that itself doesn't persist are dev-only anyway).
 */
export function createMediaStore({ resolvePool }) {
  let backendPromise = null;
  const backend = () => {
    backendPromise ??= (async () => {
      const pool = await resolvePool().catch(() => null);
      return pool ? createPostgresMediaStore(pool) : createMemoryMediaStore();
    })();
    return backendPromise;
  };
  const delegate = (method) => async (...args) => (await backend())[method](...args);
  return {
    kind: 'delegating',
    listVariants: delegate('listVariants'),
    addVariant: delegate('addVariant'),
    createJob: delegate('createJob'),
    listJobs: delegate('listJobs'),
    findActiveJob: delegate('findActiveJob'),
    updateJob: delegate('updateJob'),
    deleteByItemIds: delegate('deleteByItemIds'),
  };
}
