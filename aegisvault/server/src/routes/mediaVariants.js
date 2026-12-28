/**
 * Adaptive-streaming variant metadata endpoints.
 *
 * Mounted under the same vault auth as /items. Ownership rules:
 *  - Session-authenticated: the item's `owner_id`, when set, must match the
 *    session account (mismatch -> 404, indistinguishable from missing so
 *    ids cannot be probed across accounts). Unowned legacy rows stay
 *    readable in transitional mode; after the owner migration every row
 *    is owned and this becomes strict.
 *  - Legacy-secret (transitional single-owner era): allowed to read and
 *    register, mirroring /items today. Once AUTH_REQUIRED=true the vault
 *    middleware rejects the legacy secret before this router runs.
 *
 * No endpoint serves media bytes: variants are metadata over encrypted
 * blobs the client resolves through the normal authenticated item routes.
 */
import { Router } from 'express';

import { badRequest, notFound, unauthorized } from '../lib/errors.js';
import { createMediaStore } from '../store/MediaVariantStore.js';
import { processJob } from '../media/mediaWorker.js';
import { ownerIdOf } from '../middleware/sessionAuth.js';

export function createMediaRouter({ config, store, mediaStore }) {
  const router = Router();

  async function loadOwnedItem(req, id) {
    // Strictly owner-scoped: a session resolves only its own rows; the
    // legacy-secret pool resolves only unowned rows. Anything else is a
    // 404 indistinguishable from missing, so ids cannot be probed across
    // accounts. (Before the owner migration this tolerated unowned rows
    // for any session; the first-account claim removes that pool.)
    const item = await store.getById(id, ownerIdOf(req));
    if (!item) throw notFound('Item not found');
    return item;
  }

  function requireSessionWhenMandatory(req) {
    if (config?.auth?.required === true && !req.account) {
      throw unauthorized('A TELEVAULT session token is required');
    }
  }

  router.get('/:id/variants', async (req, res, next) => {
    try {
      const item = await loadOwnedItem(req, req.params.id);
      const variants = await mediaStore.listVariants(item.id);
      res.json({ itemId: item.id, variants });
    } catch (error) {
      next(error);
    }
  });

  router.post('/:id/variants', async (req, res, next) => {
    try {
      requireSessionWhenMandatory(req);
      const item = await loadOwnedItem(req, req.params.id);
      const body = req.body ?? {};
      const kind = body.kind;
      const label = typeof body.label === 'string' ? body.label.trim() : '';
      const storageRef = typeof body.storageRef === 'string' ? body.storageRef.trim() : '';
      if (kind !== 'video' && kind !== 'audio') throw badRequest('`kind` must be "video" or "audio"');
      if (!label || label.length > 40) throw badRequest('`label` (1-40 chars) is required');
      if (!storageRef || storageRef.length > 512) throw badRequest('`storageRef` (1-512 chars) is required');
      const intOrNull = (value, name) => {
        if (value === undefined || value === null) return null;
        if (!Number.isInteger(value) || value < 0) throw badRequest(`\`${name}\` must be a non-negative integer`);
        return value;
      };
      const variant = await mediaStore.addVariant(item.id, {
        kind,
        label,
        width: intOrNull(body.width, 'width'),
        height: intOrNull(body.height, 'height'),
        bitrateBps: intOrNull(body.bitrateBps, 'bitrateBps'),
        codec: typeof body.codec === 'string' && body.codec.length <= 40 ? body.codec : null,
        storageRef,
      });
      res.status(201).json({ variant });
    } catch (error) {
      next(error);
    }
  });

  // Authenticated playback manifest: the original stream plus every
  // registered rendition. Renditions are encrypted blobs resolved by the
  // client through the normal item routes; there are no public URLs.
  router.get('/:id/manifest', async (req, res, next) => {
    try {
      const item = await loadOwnedItem(req, req.params.id);
      const variants = await mediaStore.listVariants(item.id);
      res.json({
        itemId: item.id,
        original: {
          label: 'Original',
          // Item-addressed so the stream route can enforce ownership
          // without a message-id scan.
          streamPath: `/stream/${item.tg_message_id}?item_id=${encodeURIComponent(item.id)}` +
            (item.channel_id ? `&channel_id=${encodeURIComponent(item.channel_id)}` : ''),
          mimeType: item.mime_type,
        },
        variants,
      });
    } catch (error) {
      next(error);
    }
  });

  // Queue a processing job. Duplicate active jobs are returned as-is
  // (idempotent enqueue); the worker records the honest terminal state.
  router.post('/:id/process', async (req, res, next) => {
    try {
      requireSessionWhenMandatory(req);
      const item = await loadOwnedItem(req, req.params.id);
      const existing = await mediaStore.findActiveJob(item.id);
      if (existing) {
        return res.status(200).json({ job: existing, deduped: true });
      }
      const job = await mediaStore.createJob(item.id);
      // Fire-and-forget: the response returns the queued job immediately;
      // the client polls GET /:id/process for the terminal state.
      processJob(job, { mediaStore }).catch(() => {});
      return res.status(202).json({ job });
    } catch (error) {
      return next(error);
    }
  });

  router.get('/:id/process', async (req, res, next) => {
    try {
      const item = await loadOwnedItem(req, req.params.id);
      const jobs = await mediaStore.listJobs(item.id);
      res.json({ itemId: item.id, jobs });
    } catch (error) {
      next(error);
    }
  });

  return router;
}

export { createMediaStore };
