package com.aegisvault.app.ui.avatar

import android.content.ContentValues
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Shuffle
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aegisvault.app.di.AppContainer
import com.aegisvault.app.ui.components.NeumChip
import com.aegisvault.app.ui.components.NeumSurface
import com.aegisvault.app.ui.theme.NeumTheme
import java.text.NumberFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Avatar Studio: live preview, randomise, per-category customisation with
 * miniature previews of every option, favourites, an optional custom photo
 * (app-private storage only), and hi-res PNG export. Every generated change
 * persists locally at once and syncs to the account in the background.
 */
@Composable
fun AvatarStudioScreen(
    container: AppContainer,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val palette = NeumTheme.colors
    val scope = rememberCoroutineScope()
    val authState by container.authViewModel.state.collectAsStateWithLifecycle()
    val accountId = authState.user?.uid

    var config by remember { mutableStateOf(AvatarStore.resolve(container, accountId)) }
    var customBitmap by remember { mutableStateOf(AvatarStore.loadCustomBitmap(context)) }
    var favorites by remember { mutableStateOf(AvatarStore.favorites(container)) }
    var category by remember { mutableStateOf(CATEGORIES.first()) }
    var syncJob by remember { mutableStateOf<Job?>(null) }

    // Pull the account's synced config once (adopts remote when local blank).
    LaunchedEffect(accountId) { AvatarStore.pullRemote(container) }

    fun applyChange(next: AvatarConfig) {
        config = next.normalized()
        container.settings.setAvatarConfigJson(config.toJson())
        container.settings.setAvatarCustom(customBitmap != null)
        syncJob?.cancel()
        syncJob = scope.launch {
            delay(500)
            AvatarStore.persistAndSync(container, config)
        }
    }

    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) {
            scope.launch(Dispatchers.IO) {
                val saved = AvatarStore.saveCustomFromUri(context, uri)
                withContext(Dispatchers.Main) {
                    if (saved) {
                        customBitmap = AvatarStore.loadCustomBitmap(context)
                        container.settings.setAvatarCustom(true)
                        Toast.makeText(context, "Profile photo updated", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(context, "Could not load that image", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    val isFavorite = favorites.any { it.toJson() == config.toJson() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 24.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.Outlined.ArrowBack, contentDescription = "Back", tint = palette.textPrimary)
            }
            Text(
                text = "Avatar Studio",
                style = MaterialTheme.typography.titleLarge,
                color = palette.textPrimary,
            )
        }

        Text(
            text = "${NumberFormat.getIntegerInstance().format(AvatarConfig.COMBINATION_COUNT)} combinations",
            style = MaterialTheme.typography.labelMedium,
            color = palette.textSecondary,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        Spacer(Modifier.height(12.dp))

        // Live preview (custom photo wins when present).
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 56.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (customBitmap != null) {
                Image(
                    bitmap = customBitmap!!,
                    contentDescription = "Your avatar",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(220.dp)
                        .clip(RoundedCornerShape(28.dp)),
                )
            } else {
                AnimatedContent(
                    targetState = config,
                    transitionSpec = { fadeIn() togetherWith fadeOut() },
                    label = "avatarPreview",
                ) { shown ->
                    VaultAvatar(
                        config = shown,
                        modifier = Modifier
                            .size(220.dp)
                            .clip(RoundedCornerShape(28.dp)),
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // Primary actions.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Button(
                onClick = { applyChange(config.randomized()) },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 52.dp),
            ) {
                Icon(Icons.Outlined.Shuffle, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Randomise")
            }
            Button(
                onClick = {
                    favorites = if (isFavorite) {
                        favorites.filter { it.toJson() != config.toJson() }
                    } else {
                        listOf(config) + favorites
                    }
                    AvatarStore.saveFavorites(container, favorites)
                },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 52.dp),
            ) {
                Icon(
                    Icons.Filled.Star,
                    contentDescription = null,
                    tint = if (isFavorite) palette.accent else palette.textSecondary,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(if (isFavorite) "Favourited" else "Favourite")
            }
        }

        // Favourites strip.
        if (favorites.isNotEmpty()) {
            Spacer(Modifier.height(18.dp))
            Text(
                text = "Favourites",
                style = MaterialTheme.typography.titleSmall,
                color = palette.textPrimary,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
            Spacer(Modifier.height(8.dp))
            LazyRow(
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(favorites, key = { it.toJson() }) { fav ->
                    Box(
                        modifier = Modifier
                            .size(58.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { applyChange(fav) }
                            .semantics { contentDescription = "Apply favourite avatar" },
                    ) {
                        VaultAvatar(fav, modifier = Modifier.fillMaxSize())
                    }
                }
            }
        }

        // Custom photo controls.
        Spacer(Modifier.height(18.dp))
        NeumSurface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            shape = RoundedCornerShape(18.dp),
            elevation = 4.dp,
        ) {
            Column(Modifier.padding(16.dp)) {
                Text(
                    text = "Custom photo",
                    style = MaterialTheme.typography.titleSmall,
                    color = palette.textPrimary,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = if (customBitmap != null) {
                        "Your photo is shown instead of the generated avatar. It never leaves this device."
                    } else {
                        "Use your own picture instead of the generated avatar. It stays on this device."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    NeumChip(
                        label = if (customBitmap != null) "Change photo" else "Upload photo",
                        selected = false,
                        onClick = {
                            photoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        },
                    )
                    if (customBitmap != null) {
                        NeumChip(
                            label = "Remove",
                            selected = false,
                            onClick = {
                                AvatarStore.deleteCustom(context)
                                customBitmap = null
                                container.settings.setAvatarCustom(false)
                            },
                        )
                    }
                }
            }
        }

        // Category tabs.
        Spacer(Modifier.height(18.dp))
        Text(
            text = "Customise",
            style = MaterialTheme.typography.titleSmall,
            color = palette.textPrimary,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        Spacer(Modifier.height(8.dp))
        LazyRow(
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(CATEGORIES, key = { it.id }) { cat ->
                NeumChip(
                    label = cat.label,
                    selected = category.id == cat.id,
                    onClick = { category = cat },
                )
            }
        }

        // Option previews for the selected category.
        Spacer(Modifier.height(10.dp))
        LazyRow(
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            itemsIndexed((0 until category.count).toList(), key = { _, i -> i }) { index, option ->
                val selected = category.get(config) == option
                val previewConfig = category.set(config, option)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .border(
                                width = if (selected) 2.5.dp else 1.dp,
                                color = if (selected) palette.accent else palette.textTertiary.copy(alpha = 0.35f),
                                shape = RoundedCornerShape(16.dp),
                            )
                            .clickable { applyChange(previewConfig) }
                            .semantics {
                                contentDescription = "${category.label} option ${option + 1}"
                                role = Role.Button
                            },
                    ) {
                        VaultAvatar(previewConfig, modifier = Modifier.fillMaxSize())
                    }
                    if (category.id == "style") {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = AvatarConfig.STYLE_NAMES[option],
                            style = MaterialTheme.typography.labelSmall,
                            color = if (selected) palette.accent else palette.textSecondary,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }

        // Hi-res export.
        Spacer(Modifier.height(22.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.Center,
        ) {
            NeumChip(
                label = "Export PNG (1024px)",
                selected = false,
                onClick = {
                    scope.launch {
                        val saved = withContext(Dispatchers.IO) { exportAvatarPng(context, config) }
                        Toast.makeText(
                            context,
                            if (saved) "Avatar saved to Pictures/AegisVault" else "Export failed",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
            )
        }
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                Icons.Outlined.Download,
                contentDescription = null,
                tint = palette.textTertiary,
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = "Exports the generated avatar, not your custom photo",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textTertiary,
            )
        }
    }
}

private data class AvatarCategoryDef(
    val id: String,
    val label: String,
    val count: Int,
    val get: (AvatarConfig) -> Int,
    val set: (AvatarConfig, Int) -> AvatarConfig,
)

private val CATEGORIES = listOf(
    AvatarCategoryDef("style", "Style", AvatarConfig.STYLE_COUNT, { it.style }, { c, v -> c.copy(style = v) }),
    AvatarCategoryDef("skin", "Tone", AvatarConfig.SKIN_COUNT, { it.skin }, { c, v -> c.copy(skin = v) }),
    AvatarCategoryDef("hair", "Hair", AvatarConfig.HAIR_COUNT, { it.hair }, { c, v -> c.copy(hair = v) }),
    AvatarCategoryDef("hairColor", "Hair colour", AvatarConfig.HAIR_COLOR_COUNT, { it.hairColor }, { c, v -> c.copy(hairColor = v) }),
    AvatarCategoryDef("eyes", "Eyes", AvatarConfig.EYES_COUNT, { it.eyes }, { c, v -> c.copy(eyes = v) }),
    AvatarCategoryDef("eyeColor", "Eye colour", AvatarConfig.EYE_COLOR_COUNT, { it.eyeColor }, { c, v -> c.copy(eyeColor = v) }),
    AvatarCategoryDef("mouth", "Mouth", AvatarConfig.MOUTH_COUNT, { it.mouth }, { c, v -> c.copy(mouth = v) }),
    AvatarCategoryDef("accessory", "Accessory", AvatarConfig.ACCESSORY_COUNT, { it.accessory }, { c, v -> c.copy(accessory = v) }),
    AvatarCategoryDef("clothing", "Clothing", AvatarConfig.CLOTHING_COUNT, { it.clothing }, { c, v -> c.copy(clothing = v) }),
    AvatarCategoryDef("clothingColor", "Cloth colour", AvatarConfig.CLOTHING_COLOR_COUNT, { it.clothingColor }, { c, v -> c.copy(clothingColor = v) }),
    AvatarCategoryDef("headwear", "Headwear", AvatarConfig.HEADWEAR_COUNT, { it.headwear }, { c, v -> c.copy(headwear = v) }),
    AvatarCategoryDef("background", "Background", AvatarConfig.BACKGROUND_COUNT, { it.background }, { c, v -> c.copy(background = v) }),
    AvatarCategoryDef("frame", "Frame", AvatarConfig.FRAME_COUNT, { it.frame }, { c, v -> c.copy(frame = v) }),
    AvatarCategoryDef("effect", "Effect", AvatarConfig.EFFECT_COUNT, { it.effect }, { c, v -> c.copy(effect = v) }),
)

private fun exportAvatarPng(context: android.content.Context, config: AvatarConfig): Boolean = runCatching {
    val bitmap = renderAvatarBitmap(config, 1024)
    val name = "televault-avatar-${System.currentTimeMillis()}.png"
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/AegisVault")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        context.contentResolver.openOutputStream(uri)?.use { out ->
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
        } ?: return false
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        context.contentResolver.update(uri, values, null, null)
    } else {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: return false
        java.io.FileOutputStream(java.io.File(dir, name)).use { out ->
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
        }
    }
    true
}.getOrDefault(false)
