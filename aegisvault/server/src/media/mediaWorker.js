/**
 * Adaptive-streaming processing worker — lifecycle only, by design.
 *
 * Why this worker cannot transcode vault media today: TELEVAULT encrypts
 * files on-device with a master key that never leaves the client. The
 * bridge stores and serves only ciphertext, so there is no authorized
 * plaintext path on this host — and Render's free tier (512 MB RAM, no
 * persistent scratch beyond /tmp) could not run FFmpeg transcodes
 * responsibly anyway. Pretending otherwise (a "quality menu" over a
 * single original) would misrepresent the product.
 *
 * What this module does implement for real:
 *  - the job lifecycle in `media_processing_jobs`
 *    (queued -> running -> failed/done) with stable error codes;
 *  - duplicate suppression (the router checks for an active job first);
 *  - a genuine FFmpeg availability probe on the host;
 *  - temp-workspace cleanup on every exit path.
 *
 * Extension point: a deployment that legitimately holds plaintext (not
 * the E2E vault) implements the transcode step between the availability
 * check and the KEY_ACCESS_UNAVAILABLE failure below, registers renditions
 * via `mediaStore.addVariant`, and flips the job to done. Client-side
 * rendition generation (decrypt on device -> transcode -> upload as
 * additional encrypted items -> register variants) is the path that
 * preserves this app's encryption guarantees; see
 * docs/MASTER_UPGRADE_AUDIT.md.
 */
import { spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

import { logger } from '../lib/logger.js';

const log = logger.child({ mod: 'media-worker' });

let ffmpegCache = null;

/** True when an ffmpeg binary is runnable on this host (cached per process). */
export function ffmpegAvailable() {
  if (ffmpegCache === null) {
    try {
      const result = spawnSync('ffmpeg', ['-version'], { encoding: 'utf8', timeout: 10_000 });
      ffmpegCache = result.status === 0;
    } catch {
      ffmpegCache = false;
    }
  }
  return ffmpegCache;
}

/**
 * Runs one queued job to a terminal state. Never throws: failures are
 * recorded on the job row (status=failed + error_code) so the client can
 * poll and show an honest "unavailable" instead of hanging forever.
 *
 * @param {{id: string, itemId: string}} job
 * @param {{mediaStore: object}} deps
 */
export async function processJob(job, { mediaStore }) {
  const dir = mkdtempSync(join(tmpdir(), 'televault-media-'));
  try {
    await mediaStore.updateJob(job.id, 'running', null);
    if (!ffmpegAvailable()) {
      log.warn('media job failed: no ffmpeg on host', { jobId: job.id, itemId: job.itemId });
      await mediaStore.updateJob(job.id, 'failed', 'TRANSCODE_UNAVAILABLE');
      return;
    }
    // FFmpeg exists, but the bridge holds only E2E ciphertext: there is no
    // authorized plaintext to transcode (see module doc). Fail closed with
    // a precise code rather than touching the encrypted original.
    log.warn('media job failed: no authorized plaintext path (E2E vault)', { jobId: job.id, itemId: job.itemId });
    await mediaStore.updateJob(job.id, 'failed', 'KEY_ACCESS_UNAVAILABLE');
  } catch (error) {
    log.error('media job worker error', { jobId: job.id, message: error?.message });
    await mediaStore.updateJob(job.id, 'failed', 'WORKER_ERROR').catch(() => {});
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}
