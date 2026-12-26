package com.aegisvault.app.ui.avatar

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.aegisvault.app.di.AppContainer
import java.io.File
import java.io.FileOutputStream

/**
 * Local + remote persistence for generated avatars.
 *
 * The generated config is stored locally as compact JSON in SecureSettings
 * and synced per-account through the bridge (`/auth/avatar`), so the same
 * avatar follows the user across devices. Sync is best-effort: a sleeping
 * free-tier backend must never block avatar editing — local state is the
 * source of truth on this device and the next successful edit re-pushes.
 *
 * The optional custom photo is a downscaled PNG in app-private storage
 * (`avatar_custom.png`), never uploaded anywhere.
 */
object AvatarStore {

    private const val CUSTOM_FILE = "avatar_custom.png"
    private const val CUSTOM_MAX_PX = 512

    fun customFile(context: Context): File = File(context.filesDir, CUSTOM_FILE)

    fun hasCustom(context: Context): Boolean = customFile(context).exists()

    /** Loads the custom photo (sampled to ≤512px), or null when absent. */
    fun loadCustomBitmap(context: Context): ImageBitmap? {
        val file = customFile(context)
        if (!file.exists()) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= CUSTOM_MAX_PX && bounds.outHeight / (sample * 2) >= CUSTOM_MAX_PX) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(file.absolutePath, opts)?.asImageBitmap()
        }.getOrNull()
    }

    /** Copies a picked image into app-private storage (downscaled, PNG). */
    fun saveCustomFromUri(context: Context, uri: Uri): Boolean = runCatching {
        // Validate dimensions before decoding: reject absurd sources
        // instead of risking an OOM on a 100+ megapixel photo.
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { input ->
            BitmapFactory.decodeStream(input, null, bounds)
        } ?: return false
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        if (bounds.outWidth > 8192 || bounds.outHeight > 8192) return false
        if (bounds.outWidth.toLong() * bounds.outHeight.toLong() > 64_000_000L) return false
        context.contentResolver.openInputStream(uri)?.use { input ->
            val bitmap = BitmapFactory.decodeStream(input) ?: return false
            val scaled = if (bitmap.width > CUSTOM_MAX_PX || bitmap.height > CUSTOM_MAX_PX) {
                val scale = CUSTOM_MAX_PX.toFloat() / maxOf(bitmap.width, bitmap.height)
                android.graphics.Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).toInt().coerceAtLeast(1),
                    (bitmap.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
            } else {
                bitmap
            }
            FileOutputStream(customFile(context)).use { out ->
                scaled.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
            }
            true
        } ?: false
    }.getOrElse { false }

    fun deleteCustom(context: Context) {
        runCatching { customFile(context).delete() }
    }

    /**
     * The config to display for [accountId]: the locally stored (or
     * previously synced) config when present, otherwise a deterministic
     * generated default seeded from the account id — so first-run users
     * immediately have a stable avatar without any setup.
     */
    fun resolve(container: AppContainer, accountId: String?): AvatarConfig {
        val stored = container.settings.avatarConfigJson
        if (stored.isNotBlank()) return AvatarConfig.fromJson(stored)
        val seed = (accountId?.takeIf { it.isNotBlank() } ?: "televault").hashCode().toLong()
        return AvatarConfig().randomized(kotlin.random.Random(seed))
    }

    fun favorites(container: AppContainer): List<AvatarConfig> =
        container.settings.avatarFavorites
            .split("\n")
            .filter { it.isNotBlank() }
            .map { AvatarConfig.fromJson(it) }

    fun saveFavorites(container: AppContainer, favorites: List<AvatarConfig>) {
        container.settings.setAvatarFavorites(favorites.take(24).map { it.toJson() })
    }

    /** Persists locally, then best-effort pushes to the account on the bridge. */
    suspend fun persistAndSync(container: AppContainer, config: AvatarConfig) {
        container.settings.setAvatarConfigJson(config.toJson())
        val token = container.authSessions.storedBackendAccessToken() ?: return
        runCatching { container.authBackend.saveAvatarConfig(token, config) }
    }

    // --- Avatar Universe (v2) -------------------------------------------
    // Coexists with the classic v1 config above: never overwrites or
    // deletes it. A stored v2 config wins for display; otherwise the
    // classic procedural avatar (and deterministic default) still applies.

    /** Stored Universe config, or null when this device never customised one. */
    fun resolveUniverse(container: AppContainer): AvatarUniverseConfig? =
        AvatarUniverseConfig.fromJson(container.settings.avatarUniverseConfigJson)

    fun universeFavorites(container: AppContainer): List<AvatarUniverseConfig> =
        container.settings.avatarUniverseFavorites
            .split("\n")
            .filter { it.isNotBlank() }
            .mapNotNull { AvatarUniverseConfig.fromJson(it) }

    fun saveUniverseFavorites(container: AppContainer, favorites: List<AvatarUniverseConfig>) {
        container.settings.setAvatarUniverseFavorites(favorites.take(24).map { it.toJson() })
    }

    fun universeRecent(container: AppContainer): List<AvatarUniverseConfig> =
        container.settings.avatarUniverseRecent
            .split("\n")
            .filter { it.isNotBlank() }
            .mapNotNull { AvatarUniverseConfig.fromJson(it) }

    /** Most-recent-first, de-duplicated, capped. Current selection is preserved by callers. */
    fun pushUniverseRecent(container: AppContainer, config: AvatarUniverseConfig) {
        val json = config.normalized().toJson()
        val existing = container.settings.avatarUniverseRecent
            .split("\n")
            .filter { it.isNotBlank() && it != json }
        container.settings.setAvatarUniverseRecent((listOf(json) + existing).take(24))
    }

    fun clearUniverseRecent(container: AppContainer) {
        container.settings.setAvatarUniverseRecent(emptyList())
    }

    /** Persists locally, then best-effort pushes to the account on the bridge. */
    suspend fun persistUniverse(container: AppContainer, config: AvatarUniverseConfig) {
        val normalized = config.normalized()
        container.settings.setAvatarUniverseConfigJson(normalized.toJson())
        val token = container.authSessions.storedBackendAccessToken() ?: return
        runCatching { container.authBackend.saveUniverseConfig(token, normalized) }
    }

    /** Adopts the account's Universe config only when this device has none. */
    suspend fun pullUniverseRemote(container: AppContainer) {
        if (container.settings.avatarUniverseConfigJson.isNotBlank()) return
        val token = container.authSessions.storedBackendAccessToken() ?: return
        val remote = runCatching { container.authBackend.universeConfig(token) }.getOrNull() ?: return
        container.settings.setAvatarUniverseConfigJson(remote.toJson())
    }

    /**
     * Pulls the account's avatar config from the bridge. Adopts it locally
     * only when this device has never customised one (local edits always
     * win on this device and push on the next change).
     */
    suspend fun pullRemote(container: AppContainer) {
        val token = container.authSessions.storedBackendAccessToken() ?: return
        val remote = runCatching { container.authBackend.avatarConfig(token) }.getOrNull() ?: return
        if (container.settings.avatarConfigJson.isBlank()) {
            container.settings.setAvatarConfigJson(remote.toJson())
        }
    }
}
