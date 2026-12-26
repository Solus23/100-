# Avatar Universe — initial audit, implementation state, honest counts

Date: 2026-12-26. Scope: upgrade of the existing TELEVAULT Avatar Studio
(replace-in-place, not a new app). Stage 1 implemented this session;
counts below are measured, not aspirational.

## 1. Mandatory initial audit (existing system, pre-change)

| Surface | Finding |
|---|---|
| `AvatarConfig` | v1 index-based config (10 styles × 14 categories = 76,441,190,400 indexed combos), compact short-key JSON, clamped parse, syncs to `GET/PUT /auth/avatar`. |
| `AvatarRenderer` | Procedural Kotlin Canvas (`drawAvatarArt`, clip + frame stroke + effects: glow/sparkles/orbit), 8 Canvas backgrounds, 5 frames, 4 effects. `renderAvatarBitmap` for 1024px export. |
| `AvatarStyles` / `AvatarFeatures` | 806-line Canvas character painters (anime, pixel, robot, cyberpunk, animal, astronaut, geometric, solarpunk, gradient, abstract) + face-feature tables. |
| Avatar Studio screen | Single scroll: preview (custom photo wins), Randomise, Favourite, favourites strip, custom-photo card, 14 category option-rows, PNG export. No tabs/search/locks/undo/history/packs. |
| Profile integration | `ProfileAvatar`: custom photo > generated (customised, then deterministic default) > provider photo > initials. 72dp circle in account header. |
| Backend sync | `GET/PUT /auth/avatar` session-required, opaque JSON object per account (`vault_accounts.avatar_config`). Avatar follows the user; local edits win, remote adopted only when local blank. |
| Favourites / persistence | Classic favourites: newline JSON in SecureSettings, cap 24, local-only. Config in SecureSettings (encrypted store). |
| Custom picture | System photo picker (`PickVisualMedia`), downscaled ≤512px PNG in app-private `filesDir/avatar_custom.png`, never uploaded. No crop/zoom UI; centre-crop display. |
| Image loading | Coil 2.7.0 already a dependency (profile photos); bundled assets decode via BitmapFactory sampling (new loader). |
| DB tables/endpoints | No avatar tables; one opaque column + the two endpoints above. RLS enabled on account tables 2026-12-26. |

Compatibility requirements derived: keep v1 config/favourites/custom photo
working untouched; keep `/auth/avatar` opaque storage; keep deterministic
default for first-run users; never reset auth/keys; profile precedence
(custom > universe > classic customised > provider > classic default >
initials).

## 2. What stage 1 implements

- **Catalog architecture** (`AvatarUniverseCatalog.kt`): stable-ID records
  (id, type via separate lists, name, category, tags, collection, version,
  dimensions, format, size, sha256, animated flag, availability, licence)
  for base images; parameterized definitions for backgrounds/frames/
  colours/effects. Configs store IDs only (`AvatarUniverseConfig`, schema
  v2, ~120 bytes), validated per-field against installed catalogs.
- **Bundled starter bases**: 10 genuine AI-generated professional images
  (1254px masters → 512×512 WebP q82, ≈424 KB total), generated this
  session with prompts requiring original characters, centred square
  composition, circular-crop margin, no text/watermarks/logos. Categories:
  anime-inspired, cyberpunk, futuristic-robots, androids-mechanical,
  animals-pets, fantasy-creatures, astronauts-explorers, pixel-art,
  solarpunk, gaming-heroes. (`tools/avatar/gen_catalog.py` regenerates
  `BundledBaseAvatars.kt` + `catalog.json` from the files on disk;
  checksums verified in CI.)
- **Backgrounds**: 320 definitions (16 hue families × 5 styles × 4
  variants): vertical/diagonal/radial gradients, AMOLED, transparent.
  Native-gradient rendering (allowed for simple colour backgrounds).
- **Frames**: 320 definitions (8 materials × 4 shapes × 5 widths × 2
  finishes), parameterized gradient strokes, circular + rounded-square.
  Ornate photographic frames are pack territory later.
- **Colour presets**: 160 (16 families × 10 variants). Retint tintable
  backgrounds/frames/effects only — base artwork is never recoloured.
- **Effects**: 600 configurations (15 types × 4 intensities × 2 scales ×
  5 hue shifts), rendered as static overlays in stage 1 (no motion =
  reduced-motion safe; `animatedCapable` flags future animated variants).
  Includes a no-effects option everywhere.
- **Studio redesign**: 10 tabs (Discover, Avatars with search + category
  filter, Backgrounds, Frames, Colours, Effects, Favourites, Recent,
  Packs, Custom), large preview, Randomise with per-component locks +
  per-component randomise, Undo (20-deep), Reset, favourites for complete
  combinations, recent history (clearable without touching current),
  Apply-immediately model consistent with the previous studio.
- **Custom photo**: preserved; now also works as the Universe base layer
  (background/effect/frame apply over it). Added dimension validation
  (rejects >8192px / >64MP sources before decode). Still no crop/zoom UI
  and no cloud upload — documented limitation.
- **Backend**: no store changes needed — v2 objects sync through the
  existing opaque, session-scoped, account-owned `/auth/avatar` endpoint
  (new raw-JSON client methods; legacy v1 parser tolerates v2 objects).
  No schema migration, no `AUTH_REQUIRED` change, nothing deployed by
  this work (ships via the normal branch/PR flow).

## 3. Honest counts (§17 of the spec)

| Quantity | Count |
|---|---|
| Actual professional base images bundled | **10** |
| Actual backgrounds implemented | **320** |
| Actual frames implemented | **320** |
| Actual colour presets implemented | **160** |
| Actual effect configurations implemented | **600** |
| Supported capacity (design targets) | 20,000 × 320 × 320 × 160 × 601 |
| Theoretical capacity product (stage-1 sizes) | 196,935,680,000,000 ≈ 1.97 × 10¹⁴ |
| Installed combinations (10 × 320 × 320 × 160 × 601) | 98,467,840,000,000 ≈ 9.85 × 10¹³ |
| Downloaded/installed pack assets | 10 bundled; 0 downloadable (no hosting yet) |

Correction to the spec’s headline math: 20,000 × 300 × 300 × 150 × 500 =
1.35 × 10¹⁴ (135 trillion). With this stage’s catalog sizes the capacity
product is 20,000 × 320 × 320 × 160 × 601 ≈ 1.97 × 10¹⁴. Neither figure
claims visually distinct avatars: colour presets retinting the same
background, effect intensities, and transparent backgrounds produce many
visually equivalent results, so *verified distinct* combinations are far
fewer. The 20,000-image target is a **capacity**, not an existing asset
count — only 10 images exist today (generation was capped at 10 images
this session; further batches extend the starter pack via the same
generator + `--check` flow, and bulk growth belongs in hosted packs).

## 4. Asset packs (hosting requirement)

Pack format exists (`catalog.json` manifest: per-asset id/version/size/
sha256/licence, collection id, schema version). Download UI deliberately
shows **no fake download buttons**: hosting (static file/CDN + manifest
URL) is not configured. When it is: packs download to app-private storage,
verify sha256 against the manifest, register into the same catalogs,
support remove/retry/dedupe — the record shape already supports it.

## 5. Migration behaviour

Legacy v1 config, favourites, and custom photo are never deleted or
overwritten. Display precedence: custom photo > Universe v2 (once the
user touches the Universe studio or a v2 config syncs down) > classic
customised > provider photo > classic deterministic default > initials.
The classic editor remains in Discover (“Classic generator”) as fallback.
Cross-device: v2 syncs via the same opaque column; a legacy pull against
a v2 object is a safe no-op.

## 6. Generation prompts (starter pack, reproducible)

Common constraints in every prompt: original character, head-and-shoulders
centred square composition, clean background, margin for circular
cropping, no text/watermark/logo, no copyrighted characters or likenesses.
Per asset: anime teal-haired hooded woman; cyberpunk neon-streaked man;
white/graphite robot visor portrait; porcelain gynoid android; red fox
golden-hour portrait; antlered firefly-sprite forest creature; astronaut
visor-up portrait; pixel-art plume knight; solarpunk botanist; scarf-wearing
rogue game hero. Masters were 1254×1254 JPEG; shipped assets are
512×512 WebP q82 centre-crops.
