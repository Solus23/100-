# TELEVAULT master upgrade — pre-change audit

Snapshot of the implementation as found (2026-12-26), recorded before any
refactoring in this upgrade. Line references are to the pre-upgrade tree on
`arena/26202a43-100`.

## Authentication & entry flow

- **Intro gate** (`AegisNavHost`, `decideIntro`): welcome + 4-page onboarding
  (`TeleVaultIntroScreen`, real `HorizontalPager` with per-page parallax,
  reduced-motion aware). Skipped for established installs (completed intro,
  live/pending session, or pre-existing vault signal = `apiSecret` set).
  Settings can replay it. Completion persists in SecureSettings.
- **Liquid Login gate**: shown only when `authGateMandatory ||
  liquidAuthPreview` (SecureSettings booleans, Settings toggle for the
  preview) and the user is not authenticated. Otherwise the app goes
  straight to the PIN unlock — hence "Liquid Login only via Settings".
- **Auth providers**: Firebase (email/password + Google via Credential
  Manager) and a local Mock provider for demo builds. Real Firebase ID
  tokens are exchanged at `POST /auth/session` for opaque bridge sessions
  (1h access / 30d rotating refresh, PG-persisted, single-flight renewal
  + transient-vs-invalid taxonomy added in the session-hardening work).
- **Email verification** is enforced client-side (verify screen routing)
  and server-side (`403 EMAIL_NOT_VERIFIED` at exchange). Unverified
  identities never skip the gate on restore.

## Every PIN / password / biometric mechanism (complete inventory)

| Mechanism | Purpose | Storage | Notes |
|---|---|---|---|
| Firebase account password | Remote identity | Firebase only | Reset via email flow. Never stored locally. |
| **Vault (master-key) PIN** | Unwraps the vault master key (`VaultKeyStore`) | Keystore-wrapped key; PIN itself never stored | Required to open the vault. Settings has "Change master PIN" (re-wrap). Biometric unlock (Settings toggle) caches the unwrapped key behind a strong biometric. **Removing this mechanism would strand every existing vault's key — it is encryption-key protection, not an entry gate.** |
| **Duress/decoy PIN** | Panic PIN opening an empty decoy vault | Hashed locally | Deliberate anti-forensic feature, with intruder-selfie after 3 failures. Independent of the real PIN. |
| **App Lock PIN** | Optional entry gate in front of everything | PBKDF2-HMAC-SHA256 record (100k iters) in EncryptedSharedPreferences | Added in this upgrade series. Separate from Firebase credentials and from the master key by design; own rate-limit backoff; timeout wired into `AutoLockController`. Setup via Profile → Security & devices or the 60s invitation. |
| Calculator camouflage PIN | Opens the app when the icon is disguised as a calculator | Local check | Legacy disguise feature. |

Consequence for "remove the separate Vault PIN": the vault PIN cannot be
deleted without re-wrapping every existing master key under a different
credential — a cryptographic migration that needs on-device verification.
The safe simplification delivered here is presentation-level (one clear
unlock story, redundant toggles removed, App Lock as *the* optional local
gate) with the key-unlock mechanism intact. See the final report.

## Video player

- `MediaViewerScreen`: ExoPlayer via `PlayerView` (built-in controller:
  timeline + transport at the bottom) plus Compose overlay chips:
  PiP (top-start), speed/audio/subtitle/"Shot" (top-end column), track
  picker panel (bottom-center, 170dp), screenshot toast (bottom-center,
  118dp), and **frame steppers** (bottom-start, `bottom = 64.dp`).
- Frame stepping: shown only while paused (good), but uses a **fixed
  33 ms** step (nominal 30 fps assumption) and floats at a fixed 64dp
  bottom offset with no navigation-bar inset — on short/landscape
  stages it collides with the built-in controller's top edge and
  transport row. ExoPlayer `Format.frameRate` is available via the
  existing track-group state but unused.
- Track selection: audio/subtitle overrides are rebuilt from
  `TrackSelectionParameters.DEFAULT` in `selectAudioTrack` /
  `selectTextTrack` (any future global caps must be merged there or
  they will be silently dropped).

## Music player

- `PlaybackController` (media-session service player for the music queue)
  exposes no track-selection-parameter API; `NowPlayingScreen` has
  speed/shuffle/repeat/sleep/lyrics but no quality controls.
- No resolution/bitrate metadata exists for vault items (the wire DTO
  carries mime/size/category only), so no quality menu can honestly
  claim available variants today.

## Media pipeline (encryption / storage)

- Client encrypts files (master key, per-file IVs) and uploads ciphertext
  to Telegram via the bridge; the bridge stores metadata in PostgreSQL
  (`vault_items`) and never sees plaintext or keys.
- Playback streams ciphertext through the bridge and decrypts on-device
  (`EncryptedStreamDataSource`); downloads fetch the original ciphertext.
- **Consequence:** server-side transcoding is cryptographically
  impossible in this architecture — the bridge cannot decrypt. Adaptive
  variants can only be produced (a) on-device from the decrypted stream
  (future client-side generation, uploaded as additional encrypted
  items), or (b) in a non-E2E deployment. Any server "transcode" that
  ignores this would be cosmetic; this upgrade therefore ships the
  variant metadata + job architecture and documents the constraint
  instead of faking renditions.

## Profile & avatars

- Header avatar: Google/Firebase photo (Coil) or generated initials
  (`profileInitials`). No custom-avatar system existed.
- Profile editing (display name, password) goes through Firebase; bridge
  device management through `/auth/*`.

## Backend

- Express + `pg` (Postgres/Supabase) or in-memory fallback; sessions in
  `vault_accounts`/`vault_sessions` (Postgres when `DATABASE_URL` set).
- Auth enforcement (`AUTH_REQUIRED`) remains **off** pending the owner
  migration gates in `docs/AUTH_OWNER_MIGRATION.md`. Dual-accept
  (legacy secret or session token) in transitional mode.
- Schema bootstraps are idempotent (`IF NOT EXISTS` + column ALTERs);
  ordering lesson from the 42703 incident applies to any new DDL:
  **ALTERs before indexes**.
