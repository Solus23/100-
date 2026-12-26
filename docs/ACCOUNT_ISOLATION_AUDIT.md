# TELEVAULT account-isolation audit (endpoint by endpoint)

Date: 2026-12-26 (post PR #14 merge `efc3451`). Method: source inspection of
`aegisvault/server/src/routes/*.js` and the store layer. `req.account` is set
by `sessionAuth.js` only for session-authenticated requests in mandatory
mode (transitional mode also accepts the legacy shared secret with no
account attached).

## Verdict

**Account isolation is INCOMPLETE — `AUTH_REQUIRED=true` stays OFF.**
In transitional mode (`AUTH_REQUIRED=false`, current production setting) a
valid session OR the legacy secret reaches every vault route, and most
routes never look at `req.account` at all. Flipping the flag without the
owner migration below would lock out legacy data and still not isolate
accounts on the unscoped routes.

## Per-endpoint findings

| Area | Endpoints (file) | Owner enforcement today | Cross-account risk |
|---|---|---|---|
| File listing / changes | `GET /items`, `GET /items/changes` (`items.js`) | None — global list | Any authenticated caller sees all items |
| Item read/update | `GET /items/:id`, `PATCH /items/:id` (`items.js`) | None | Read/modify any item by id |
| Trash / restore / purge / delete | `POST /items/:id/trash`, `/:id/restore`, `/trash/purge`, `DELETE /items/:id`, `POST /items/reconcile` (`items.js`) | None (purge has two-step confirm + reconcile has 409 guard, both account-blind) | Trash/purge/reconcile any item |
| Upload | `POST /upload`, `POST /upload/sessions*` resumable (`upload.js`, `resumableUpload.js`) | None — rows created without `owner_id` (`INSERT_COLUMNS` excludes it) | Attribute files to no/other account |
| Download / streaming | `GET /stream/:messageId`, `/:messageId/describe` (`stream.js`) | None — keyed by Telegram message id only | Stream any file by id |
| Backup index | `GET /backup/index`, `POST /backup`, `GET /backup/latest(+blob)` (`backup.js`) | None | Read/overwrite the single global backup |
| Key backup / recovery | `POST /keys`…, `GET /keys/latest|previous(+blob)` (`keyBackup.js`) | None — global single-row (`id=1`) | **Highest risk:** read/replace another account's encrypted key envelope |
| Avatar settings | `GET/PUT /auth/avatar` (`auth.js`) | **Enforced** — `requireSession`, scoped by verified account id | Account-owned ✓ |
| Recovery envelope | `GET/PUT /auth/recovery-envelope` (`auth.js`) | **Enforced** — session account-scoped | Account-owned ✓ |
| Account / devices | `GET /auth/me`, devices list/revoke, logout(-all) (`auth.js`) | **Enforced** — session-scoped | Account-owned ✓ |
| Media variants | `GET/POST /media/:id/variants`, manifest, process (`mediaVariants.js`) | **Partial** — owner mismatch → 404 when `req.account` present and row has an owner; NULL-owner (transitional) rows readable by any session | Legacy rows unprovenanced |
| Health | `GET /health` (`health.js`) | Authenticated (either credential), no per-account data | Info only |

Store layer corroborates: `PostgresVaultStore.owner_id` exists but
`INSERT_COLUMNS` excludes it; list/get/update/remove/listChanges are
unscoped SQL. `vault_key_backup` has no account column at all.

## Required before `AUTH_REQUIRED=true` (unchanged runbook gates)

1. Backfill `owner_id` for existing rows (dry-run → apply → verify unowned = 0).
2. Scope every store query by `owner_id` when `req.account` is present;
   reject ownerless writes in mandatory mode.
3. Migrate `vault_key_backup` to per-account rows (idempotent migration,
   preserve existing envelope bytes).
4. Scope resumable-upload sessions and backup index per account.
5. Verify with two-account tests (cross-account read/write/delete → 404/403)
   on top of the RLS guarantees (DB layer already denies anon/authenticated
   Supabase access; `service_role`/`postgres` bypass is server-only).

Until then: production blocker, documented. No endpoint behaviour was
changed by this audit.
