package com.aegisvault.app.ui.avatar

import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Shuffle
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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

private enum class StudioTab(val label: String) {
    DISCOVER("Discover"),
    AVATARS("Avatars"),
    BACKGROUNDS("Backgrounds"),
    FRAMES("Frames"),
    COLORS("Colours"),
    EFFECTS("Effects"),
    FAVORITES("Favourites"),
    RECENT("Recent"),
    PACKS("Packs"),
    CUSTOM("Custom"),
}

/**
 * Avatar Universe studio (redesign of the legacy Avatar Studio).
 *
 * Selection flow is *Profile → Edit Avatar → pick options → every change
 * applies immediately* (with Undo), or jump straight to a base image —
 * no step is mandatory. The classic procedural editor is preserved at the
 * bottom of Discover as a migration fallback: legacy configs, favourites
 * and custom photos keep working exactly as before.
 *
 * Honest counts only: bundled base images are the files in
 * `assets/avatar/base/` (see BundledBaseAvatars.kt); backgrounds/frames/
 * colours/effects are the parameterized catalogs in AvatarUniverseCatalog.
 * The Packs tab reports installed capacity and does not offer downloads
 * until asset hosting exists.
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

    var legacyConfig by remember { mutableStateOf(AvatarStore.resolve(container, accountId)) }
    var universe by remember { mutableStateOf(AvatarStore.resolveUniverse(container)) }
    var customBitmap by remember { mutableStateOf(AvatarStore.loadCustomBitmap(context)) }
    var legacyFavorites by remember { mutableStateOf(AvatarStore.favorites(container)) }
    var universeFavorites by remember { mutableStateOf(AvatarStore.universeFavorites(container)) }
    var recent by remember { mutableStateOf(AvatarStore.universeRecent(container)) }
    var legacyCategory by remember { mutableStateOf(CATEGORIES.first()) }
    var tab by remember { mutableStateOf(StudioTab.DISCOVER) }
    var locks by remember { mutableStateOf<Set<UniverseComponent>>(emptySet()) }
    var search by remember { mutableStateOf("") }
    var baseCategory by remember { mutableStateOf<String?>(null) }
    var syncJob by remember { mutableStateOf<Job?>(null) }
    val undoStack = remember { mutableStateListOf<AvatarUniverseConfig>() }

    // Pull synced configs once (adopts remote when local blank), both schemas.
    LaunchedEffect(accountId) {
        AvatarStore.pullRemote(container)
        AvatarStore.pullUniverseRemote(container)
        if (universe == null) {
            AvatarStore.resolveUniverse(container)?.let { universe = it }
        }
    }

    fun effectiveUniverse(): AvatarUniverseConfig = universe ?: AvatarUniverseConfig.default()

    fun applyUniverse(next: AvatarUniverseConfig, recordUndo: Boolean = true) {
        val normalized = next.normalized()
        if (recordUndo) {
            undoStack.add(effectiveUniverse())
            while (undoStack.size > 20) undoStack.removeAt(0)
        }
        universe = normalized
        container.settings.setAvatarUniverseConfigJson(normalized.toJson())
        AvatarStore.pushUniverseRecent(container, normalized)
        recent = AvatarStore.universeRecent(container)
        syncJob?.cancel()
        syncJob = scope.launch {
            delay(500)
            AvatarStore.persistUniverse(container, normalized)
        }
    }

    fun applyLegacy(next: AvatarConfig) {
        legacyConfig = next.normalized()
        container.settings.setAvatarConfigJson(legacyConfig.toJson())
        container.settings.setAvatarCustom(customBitmap != null)
        syncJob?.cancel()
        syncJob = scope.launch {
            delay(500)
            AvatarStore.persistAndSync(container, legacyConfig)
        }
    }

    fun undoUniverse() {
        if (undoStack.isEmpty()) return
        val previous = undoStack.removeAt(undoStack.lastIndex)
        universe = previous
        container.settings.setAvatarUniverseConfigJson(previous.toJson())
        AvatarStore.pushUniverseRecent(container, previous)
        recent = AvatarStore.universeRecent(container)
        syncJob?.cancel()
        syncJob = scope.launch {
            delay(500)
            AvatarStore.persistUniverse(container, previous)
        }
    }

    fun randomizeComponent(component: UniverseComponent) {
        val keepLocked = (UniverseComponent.entries - component).toSet() + locks
        applyUniverse(effectiveUniverse().randomizedLocked(keepLocked))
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

    val effective = effectiveUniverse()
    val universeActive = universe != null
    val isUniverseFavorite = universeActive && universeFavorites.any { it.toJson() == effective.toJson() }
    val isLegacyFavorite = legacyFavorites.any { it.toJson() == legacyConfig.toJson() }

    Column(modifier = modifier.fillMaxSize().padding(bottom = 16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.Outlined.ArrowBack, contentDescription = "Back", tint = palette.textPrimary)
            }
            Text(
                text = "Avatar Universe",
                style = MaterialTheme.typography.titleLarge,
                color = palette.textPrimary,
            )
        }
        Text(
            text = "${AvatarCatalogs.bases.size} images · ${UNIVERSE_BACKGROUNDS.size} backgrounds · " +
                "${UNIVERSE_FRAMES.size} frames · ${UNIVERSE_COLOR_PRESETS.size} colours · ${UNIVERSE_EFFECTS.size} effects",
            style = MaterialTheme.typography.labelMedium,
            color = palette.textSecondary,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        Spacer(Modifier.height(10.dp))

        // Live preview: Universe (custom photo as base layer) > classic.
        Box(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 56.dp),
            contentAlignment = Alignment.Center,
        ) {
            val previewModifier = Modifier.size(220.dp).clip(RoundedCornerShape(28.dp))
            when {
                universeActive -> UniverseAvatar(
                    config = effective,
                    customBitmap = customBitmap,
                    modifier = previewModifier,
                )
                customBitmap != null -> Image(
                    bitmap = customBitmap!!,
                    contentDescription = "Your avatar",
                    contentScale = ContentScale.Crop,
                    modifier = previewModifier,
                )
                else -> VaultAvatar(config = legacyConfig, modifier = previewModifier)
            }
        }

        Spacer(Modifier.height(12.dp))

        // Primary actions.
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = { applyUniverse(effective.randomizedLocked(locks)) },
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            ) {
                Icon(Icons.Outlined.Shuffle, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Randomise")
            }
            OutlinedButton(
                onClick = { undoUniverse() },
                enabled = undoStack.isNotEmpty(),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Icon(Icons.Outlined.Restore, contentDescription = "Undo", modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("Undo")
            }
            OutlinedButton(
                onClick = { applyUniverse(AvatarUniverseConfig.default()) },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text("Reset")
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = {
                    if (universeActive) {
                        universeFavorites = if (isUniverseFavorite) {
                            universeFavorites.filter { it.toJson() != effective.toJson() }
                        } else {
                            listOf(effective) + universeFavorites
                        }
                        AvatarStore.saveUniverseFavorites(container, universeFavorites)
                    } else {
                        legacyFavorites = if (isLegacyFavorite) {
                            legacyFavorites.filter { it.toJson() != legacyConfig.toJson() }
                        } else {
                            listOf(legacyConfig) + legacyFavorites
                        }
                        AvatarStore.saveFavorites(container, legacyFavorites)
                    }
                },
                modifier = Modifier.weight(1f).heightIn(min = 44.dp),
            ) {
                Icon(
                    Icons.Filled.Star,
                    contentDescription = null,
                    tint = if ((universeActive && isUniverseFavorite) || (!universeActive && isLegacyFavorite)) {
                        palette.accent
                    } else {
                        palette.textSecondary
                    },
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text("Favourite")
            }
        }

        // Component locks (Randomise keeps locked parts, shuffles the rest).
        LazyRow(
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(UniverseComponent.entries.toList(), key = { it.name }) { comp ->
                NeumChip(
                    label = (if (comp in locks) "Locked · " else "") + comp.label(),
                    selected = comp in locks,
                    onClick = {
                        locks = if (comp in locks) locks - comp else locks + comp
                    },
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        // Section tabs.
        LazyRow(
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(StudioTab.entries.toList(), key = { it.name }) { t ->
                NeumChip(label = t.label, selected = tab == t, onClick = { tab = t })
            }
        }

        Spacer(Modifier.height(10.dp))

        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            when (tab) {
                StudioTab.DISCOVER -> DiscoverTab(
                    container = container,
                    effective = effective,
                    universeActive = universeActive,
                    legacyConfig = legacyConfig,
                    legacyCategory = legacyCategory,
                    onLegacyCategory = { legacyCategory = it },
                    legacyFavorites = legacyFavorites,
                    onApplyLegacy = { applyLegacy(it) },
                    onRandomComponent = { randomizeComponent(it) },
                    onToggleEffect = {
                        applyUniverse(effective.copy(effectEnabled = !effective.effectEnabled))
                    },
                    onExportUniverse = {
                        scope.launch {
                            val saved = withContext(Dispatchers.IO) {
                                exportUniversePng(context, effective, customBitmap)
                            }
                            Toast.makeText(
                                context,
                                if (saved) "Avatar saved to Pictures/AegisVault" else "Export failed",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                    onExportLegacy = {
                        scope.launch {
                            val saved = withContext(Dispatchers.IO) { exportAvatarPng(context, legacyConfig) }
                            Toast.makeText(
                                context,
                                if (saved) "Avatar saved to Pictures/AegisVault" else "Export failed",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                )
                StudioTab.AVATARS -> AvatarsTab(
                    effective = effective,
                    search = search,
                    onSearch = { search = it },
                    category = baseCategory,
                    onCategory = { baseCategory = it },
                    onSelect = { applyUniverse(effective.copy(baseAvatarId = it.id)) },
                )
                StudioTab.BACKGROUNDS -> BackgroundsTab(
                    effective = effective,
                    onSelect = { applyUniverse(effective.copy(backgroundId = it.id)) },
                )
                StudioTab.FRAMES -> FramesTab(
                    effective = effective,
                    onSelect = { applyUniverse(effective.copy(frameId = it.id)) },
                )
                StudioTab.COLORS -> ColorsTab(
                    effective = effective,
                    onSelect = { applyUniverse(effective.copy(colorPresetId = it?.id)) },
                )
                StudioTab.EFFECTS -> EffectsTab(
                    effective = effective,
                    onSelect = { id ->
                        applyUniverse(effective.copy(effectId = id, effectEnabled = id != null))
                    },
                )
                StudioTab.FAVORITES -> FavoritesTab(
                    favorites = universeFavorites,
                    onApply = { applyUniverse(it) },
                    onRemove = { fav ->
                        universeFavorites = universeFavorites.filter { it.toJson() != fav.toJson() }
                        AvatarStore.saveUniverseFavorites(container, universeFavorites)
                    },
                )
                StudioTab.RECENT -> RecentTab(
                    recent = recent,
                    onApply = { applyUniverse(it) },
                    onClear = {
                        AvatarStore.clearUniverseRecent(container)
                        recent = emptyList()
                    },
                )
                StudioTab.PACKS -> PacksTab()
                StudioTab.CUSTOM -> CustomTab(
                    hasCustom = customBitmap != null,
                    onPick = {
                        photoPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                        )
                    },
                    onRemove = {
                        AvatarStore.deleteCustom(context)
                        customBitmap = null
                        container.settings.setAvatarCustom(false)
                    },
                )
            }
        }
    }
}

private fun UniverseComponent.label(): String = when (this) {
    UniverseComponent.BASE -> "Base"
    UniverseComponent.BACKGROUND -> "Background"
    UniverseComponent.FRAME -> "Frame"
    UniverseComponent.COLOR -> "Colour"
    UniverseComponent.EFFECT -> "Effect"
}

@Composable
private fun DiscoverTab(
    container: AppContainer,
    effective: AvatarUniverseConfig,
    universeActive: Boolean,
    legacyConfig: AvatarConfig,
    legacyCategory: AvatarCategoryDef,
    onLegacyCategory: (AvatarCategoryDef) -> Unit,
    legacyFavorites: List<AvatarConfig>,
    onApplyLegacy: (AvatarConfig) -> Unit,
    onRandomComponent: (UniverseComponent) -> Unit,
    onToggleEffect: () -> Unit,
    onExportUniverse: () -> Unit,
    onExportLegacy: () -> Unit,
) {
    val palette = NeumTheme.colors
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 4.dp),
    ) {
        Text(
            text = listOfNotNull(
                AvatarCatalogs.base(effective.baseAvatarId)?.name,
                AvatarCatalogs.background(effective.backgroundId)?.name,
                AvatarCatalogs.frame(effective.frameId)?.name,
                AvatarCatalogs.color(effective.colorPresetId)?.name,
                if (effective.effectEnabled) AvatarCatalogs.effect(effective.effectId)?.name else "Effects off",
            ).joinToString(" · "),
            style = MaterialTheme.typography.bodyMedium,
            color = palette.textPrimary,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Randomise one part (locks still apply):",
            style = MaterialTheme.typography.labelMedium,
            color = palette.textSecondary,
        )
        Spacer(Modifier.height(6.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(UniverseComponent.entries.toList(), key = { it.name }) { comp ->
                NeumChip(label = comp.label(), selected = false, onClick = { onRandomComponent(comp) })
            }
            item {
                NeumChip(
                    label = if (effective.effectEnabled) "Effects on" else "Effects off",
                    selected = effective.effectEnabled,
                    onClick = onToggleEffect,
                )
            }
        }
        if (universeActive) {
            Spacer(Modifier.height(10.dp))
            NeumChip(label = "Export PNG (1024px)", selected = false, onClick = onExportUniverse)
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = "Installed combinations: " +
                NumberFormat.getIntegerInstance().format(AvatarUniverseCounts.actualCombinations()),
            style = MaterialTheme.typography.labelMedium,
            color = palette.textSecondary,
        )
        Text(
            text = "Supported capacity: " +
                NumberFormat.getIntegerInstance().format(AvatarUniverseCounts.theoreticalCapacity()) +
                " theoretical (20,000 images × 320 × 320 × 160 × 601) — not all are visually distinct.",
            style = MaterialTheme.typography.labelSmall,
            color = palette.textTertiary,
        )

        Spacer(Modifier.height(20.dp))
        Text(
            text = "Classic generator (legacy avatars still work)",
            style = MaterialTheme.typography.titleSmall,
            color = palette.textPrimary,
        )
        if (legacyFavorites.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(legacyFavorites, key = { it.toJson() }) { fav ->
                    Box(
                        modifier = Modifier.size(58.dp).clip(RoundedCornerShape(16.dp))
                            .clickable { onApplyLegacy(fav) }
                            .semantics { contentDescription = "Apply favourite classic avatar" },
                    ) {
                        VaultAvatar(fav, modifier = Modifier.fillMaxSize())
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(CATEGORIES, key = { it.id }) { cat ->
                NeumChip(
                    label = cat.label,
                    selected = legacyCategory.id == cat.id,
                    onClick = { onLegacyCategory(cat) },
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            itemsIndexed((0 until legacyCategory.count).toList(), key = { _, i -> i }) { index, option ->
                val selected = legacyCategory.get(legacyConfig) == option
                val previewConfig = legacyCategory.set(legacyConfig, option)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        modifier = Modifier.size(64.dp).clip(RoundedCornerShape(16.dp))
                            .border(
                                width = if (selected) 2.5.dp else 1.dp,
                                color = if (selected) palette.accent else palette.textTertiary.copy(alpha = 0.35f),
                                shape = RoundedCornerShape(16.dp),
                            )
                            .clickable { onApplyLegacy(previewConfig) }
                            .semantics {
                                contentDescription = "${legacyCategory.label} option ${option + 1}"
                                role = Role.Button
                            },
                    ) {
                        VaultAvatar(previewConfig, modifier = Modifier.fillMaxSize())
                    }
                    if (legacyCategory.id == "style") {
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
        Spacer(Modifier.height(14.dp))
        NeumChip(label = "Export classic PNG (1024px)", selected = false, onClick = onExportLegacy)
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun AvatarsTab(
    effective: AvatarUniverseConfig,
    search: String,
    onSearch: (String) -> Unit,
    category: String?,
    onCategory: (String?) -> Unit,
    onSelect: (BaseAvatarAsset) -> Unit,
) {
    val palette = NeumTheme.colors
    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        OutlinedTextField(
            value = search,
            onValueChange = onSearch,
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("Search avatars, tags, categories") },
            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = "Search") },
            singleLine = true,
            shape = RoundedCornerShape(16.dp),
        )
        Spacer(Modifier.height(8.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                NeumChip(label = "All", selected = category == null, onClick = { onCategory(null) })
            }
            items(AvatarCatalogs.baseCategories(), key = { it }) { cat ->
                NeumChip(label = cat, selected = category == cat, onClick = { onCategory(cat) })
            }
        }
        Spacer(Modifier.height(10.dp))
        val filtered = AvatarCatalogs.bases.filter { asset ->
            (category == null || asset.category == category) &&
                (search.isBlank() ||
                    asset.name.contains(search, ignoreCase = true) ||
                    asset.category.contains(search, ignoreCase = true) ||
                    asset.tags.any { it.contains(search, ignoreCase = true) })
        }
        if (filtered.isEmpty()) {
            EmptyState("No bundled avatars match. More arrive with downloadable packs once hosting exists.")
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(104.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(filtered, key = { it.id }) { asset ->
                    val selected = effective.baseAvatarId == asset.id
                    val bitmap = rememberBaseAvatar(asset, maxDim = 256)
                    Column {
                        Box(
                            modifier = Modifier.aspectRatio(1f).fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .border(
                                    width = if (selected) 2.5.dp else 1.dp,
                                    color = if (selected) palette.accent else palette.textTertiary.copy(alpha = 0.3f),
                                    shape = RoundedCornerShape(16.dp),
                                )
                                .clickable { onSelect(asset) }
                                .semantics {
                                    contentDescription = "Select avatar ${asset.name}"
                                    role = Role.Button
                                },
                        ) {
                            if (bitmap != null) {
                                Image(bitmap, contentDescription = asset.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                            }
                            if (selected) {
                                Icon(
                                    Icons.Outlined.Check,
                                    contentDescription = "Selected",
                                    tint = palette.accent,
                                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).size(20.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            asset.name,
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            asset.category,
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BackgroundsTab(effective: AvatarUniverseConfig, onSelect: (BackgroundDef) -> Unit) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(104.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp, vertical = 4.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(UNIVERSE_BACKGROUNDS, key = { it.id }) { bg ->
            val selected = effective.backgroundId == bg.id
            Column {
                Box(
                    modifier = Modifier.aspectRatio(1f).fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(bgBrush(bg))
                        .border(
                            width = if (selected) 2.5.dp else 1.dp,
                            color = if (selected) NeumTheme.colors.accent else NeumTheme.colors.textTertiary.copy(alpha = 0.3f),
                            shape = RoundedCornerShape(16.dp),
                        )
                        .clickable { onSelect(bg) }
                        .semantics { contentDescription = "Select background ${bg.name}"; role = Role.Button },
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    bg.name,
                    style = MaterialTheme.typography.labelSmall,
                    color = NeumTheme.colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun FramesTab(effective: AvatarUniverseConfig, onSelect: (FrameDef) -> Unit) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(104.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp, vertical = 4.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(UNIVERSE_FRAMES, key = { it.id }) { frame ->
            val selected = effective.frameId == frame.id
            Column {
                Box(
                    modifier = Modifier.aspectRatio(1f).fillMaxWidth()
                        .border(
                            width = if (selected) 2.5.dp else 1.dp,
                            color = if (selected) NeumTheme.colors.accent else NeumTheme.colors.textTertiary.copy(alpha = 0.3f),
                            shape = RoundedCornerShape(16.dp),
                        )
                        .clickable { onSelect(frame) }
                        .semantics { contentDescription = "Select frame ${frame.name}"; role = Role.Button },
                ) {
                    UniverseAvatar(
                        config = effective.copy(frameId = frame.id, effectId = null, effectEnabled = false),
                        customBitmap = null,
                        modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(16.dp)),
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    frame.name,
                    style = MaterialTheme.typography.labelSmall,
                    color = NeumTheme.colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ColorsTab(effective: AvatarUniverseConfig, onSelect: (ColorPreset?) -> Unit) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(104.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp, vertical = 4.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(key = "color_none") {
            val selected = effective.colorPresetId == null
            Column {
                Box(
                    modifier = Modifier.aspectRatio(1f).fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(NeumTheme.colors.textTertiary.copy(alpha = 0.18f))
                        .border(
                            width = if (selected) 2.5.dp else 1.dp,
                            color = if (selected) NeumTheme.colors.accent else NeumTheme.colors.textTertiary.copy(alpha = 0.3f),
                            shape = RoundedCornerShape(16.dp),
                        )
                        .clickable { onSelect(null) }
                        .semantics { contentDescription = "No colour preset"; role = Role.Button },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("None", color = NeumTheme.colors.textPrimary, style = MaterialTheme.typography.labelLarge)
                }
                Spacer(Modifier.height(4.dp))
                Text("No preset", style = MaterialTheme.typography.labelSmall, color = NeumTheme.colors.textSecondary)
            }
        }
        items(UNIVERSE_COLOR_PRESETS, key = { it.id }) { preset ->
            val selected = effective.colorPresetId == preset.id
            Column {
                Box(
                    modifier = Modifier.aspectRatio(1f).fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Brush.horizontalGradient(preset.colors.map { Color(it.toULong()) }))
                        .border(
                            width = if (selected) 2.5.dp else 1.dp,
                            color = if (selected) NeumTheme.colors.accent else NeumTheme.colors.textTertiary.copy(alpha = 0.3f),
                            shape = RoundedCornerShape(16.dp),
                        )
                        .clickable { onSelect(preset) }
                        .semantics { contentDescription = "Select colour preset ${preset.name}"; role = Role.Button },
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    preset.name,
                    style = MaterialTheme.typography.labelSmall,
                    color = NeumTheme.colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun EffectsTab(effective: AvatarUniverseConfig, onSelect: (String?) -> Unit) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(104.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp, vertical = 4.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(key = "effect_none") {
            val selected = !effective.effectEnabled || effective.effectId == null
            Column {
                Box(
                    modifier = Modifier.aspectRatio(1f).fillMaxWidth()
                        .border(
                            width = if (selected) 2.5.dp else 1.dp,
                            color = if (selected) NeumTheme.colors.accent else NeumTheme.colors.textTertiary.copy(alpha = 0.3f),
                            shape = RoundedCornerShape(16.dp),
                        )
                        .clickable { onSelect(null) }
                        .semantics { contentDescription = "No effect"; role = Role.Button },
                ) {
                    UniverseAvatar(
                        config = effective.copy(effectId = null, effectEnabled = false),
                        customBitmap = null,
                        modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(16.dp)),
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text("No effects", style = MaterialTheme.typography.labelSmall, color = NeumTheme.colors.textSecondary)
            }
        }
        items(UNIVERSE_EFFECTS, key = { it.id }) { effect ->
            val selected = effective.effectEnabled && effective.effectId == effect.id
            Column {
                Box(
                    modifier = Modifier.aspectRatio(1f).fillMaxWidth()
                        .border(
                            width = if (selected) 2.5.dp else 1.dp,
                            color = if (selected) NeumTheme.colors.accent else NeumTheme.colors.textTertiary.copy(alpha = 0.3f),
                            shape = RoundedCornerShape(16.dp),
                        )
                        .clickable { onSelect(effect.id) }
                        .semantics { contentDescription = "Select effect ${effect.name}"; role = Role.Button },
                ) {
                    UniverseAvatar(
                        config = effective.copy(effectId = effect.id, effectEnabled = true),
                        customBitmap = null,
                        modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(16.dp)),
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    effect.name,
                    style = MaterialTheme.typography.labelSmall,
                    color = NeumTheme.colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun FavoritesTab(
    favorites: List<AvatarUniverseConfig>,
    onApply: (AvatarUniverseConfig) -> Unit,
    onRemove: (AvatarUniverseConfig) -> Unit,
) {
    if (favorites.isEmpty()) {
        EmptyState("No favourite Universe avatars yet. Tap Favourite on a look you like.")
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(104.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp, vertical = 4.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(favorites, key = { it.toJson() }) { fav ->
            Column {
                Box(
                    modifier = Modifier.aspectRatio(1f).fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { onApply(fav) }
                        .semantics { contentDescription = "Apply favourite avatar"; role = Role.Button },
                ) {
                    UniverseAvatar(config = fav, customBitmap = null, modifier = Modifier.fillMaxSize())
                }
                Spacer(Modifier.height(4.dp))
                NeumChip(label = "Remove", selected = false, onClick = { onRemove(fav) })
            }
        }
    }
}

@Composable
private fun RecentTab(
    recent: List<AvatarUniverseConfig>,
    onApply: (AvatarUniverseConfig) -> Unit,
    onClear: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            NeumChip(label = "Clear history", selected = false, onClick = onClear)
        }
        Spacer(Modifier.height(10.dp))
        if (recent.isEmpty()) {
            EmptyState("Nothing used yet. Your recent Universe looks will appear here.")
        } else {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                recent.forEach { cfg ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        UniverseAvatar(
                            config = cfg,
                            customBitmap = null,
                            modifier = Modifier.size(56.dp).clip(RoundedCornerShape(14.dp)),
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = listOfNotNull(
                                AvatarCatalogs.base(cfg.baseAvatarId)?.name,
                                AvatarCatalogs.background(cfg.backgroundId)?.name,
                                AvatarCatalogs.frame(cfg.frameId)?.name,
                                AvatarCatalogs.color(cfg.colorPresetId)?.name,
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = NeumTheme.colors.textPrimary,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        NeumChip(label = "Apply", selected = false, onClick = { onApply(cfg) })
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun PacksTab() {
    val palette = NeumTheme.colors
    val bundledBytes = AvatarCatalogs.bases.sumOf { it.sizeBytes }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        NeumSurface(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), elevation = 4.dp) {
            Column(Modifier.padding(16.dp)) {
                Text("Starter pack (bundled)", style = MaterialTheme.typography.titleSmall, color = palette.textPrimary)
                Spacer(Modifier.height(4.dp))
                Text(
                    "${AvatarCatalogs.bases.size} base images · ${bundledBytes / 1024} KB · installed · works offline",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "Categories: " + AvatarCatalogs.baseCategories().joinToString(", "),
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textTertiary,
                )
            }
        }
        NeumSurface(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), elevation = 4.dp) {
            Column(Modifier.padding(16.dp)) {
                Text("Downloadable packs", style = MaterialTheme.typography.titleSmall, color = palette.textPrimary)
                Spacer(Modifier.height(4.dp))
                Text(
                    "The catalog supports expansion to ${NumberFormat.getIntegerInstance().format(AvatarUniverseCounts.BASE_CAPACITY)} base images " +
                        "via versioned packs (manifest + checksums already defined), but asset hosting is not configured yet, " +
                        "so no downloads are offered. Nothing here pretends otherwise.",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "Installed: ${AvatarCatalogs.bases.size} images, ${UNIVERSE_BACKGROUNDS.size} backgrounds, ${UNIVERSE_FRAMES.size} frames, " +
                        "${UNIVERSE_COLOR_PRESETS.size} colours, ${UNIVERSE_EFFECTS.size} effects. " +
                        "Selected avatars are IDs only and survive cache clears.",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textTertiary,
                )
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun CustomTab(hasCustom: Boolean, onPick: () -> Unit, onRemove: () -> Unit) {
    val palette = NeumTheme.colors
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 4.dp),
    ) {
        NeumSurface(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), elevation = 4.dp) {
            Column(Modifier.padding(16.dp)) {
                Text(
                    text = "Custom photo",
                    style = MaterialTheme.typography.titleSmall,
                    color = palette.textPrimary,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = if (hasCustom) {
                        "Your photo is the base layer in the Universe preview (background, effect and frame still apply). It never leaves this device."
                    } else {
                        "Use your own picture as the base layer. It stays on this device, is centre-cropped square, and can pair with any background, frame or effect."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    NeumChip(
                        label = if (hasCustom) "Change photo" else "Upload photo",
                        selected = false,
                        onClick = onPick,
                    )
                    if (hasCustom) {
                        NeumChip(label = "Remove", selected = false, onClick = onRemove)
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.PhotoLibrary, contentDescription = null, tint = palette.textTertiary, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "Picked with the system photo picker; stored app-private, downscaled to 512px",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textTertiary,
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyState(text: String) {
    Box(modifier = Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = NeumTheme.colors.textSecondary,
            textAlign = TextAlign.Center,
        )
    }
}

private fun bgBrush(bg: BackgroundDef): Brush {
    val colors = bg.colors.map { Color(it.toULong()) }
    if (colors.isEmpty()) return Brush.linearGradient(listOf(Color(0xFF9E9E9E), Color(0xFF616161)))
    return when (bg.kind) {
        BackgroundKind.RADIAL -> Brush.radialGradient(colors)
        BackgroundKind.DIAGONAL -> Brush.linearGradient(colors, start = androidx.compose.ui.geometry.Offset.Zero, end = androidx.compose.ui.geometry.Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY))
        else -> Brush.linearGradient(colors)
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

private fun exportUniversePng(
    context: android.content.Context,
    config: AvatarUniverseConfig,
    customBitmap: androidx.compose.ui.graphics.ImageBitmap?,
): Boolean {
    val base = AvatarCatalogs.base(config.baseAvatarId) ?: return false
    val source: Bitmap = customBitmap?.let { image ->
        val bmp = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        canvas.drawBitmap(image.asAndroidBitmap(), 0f, 0f, null)
        bmp
    } ?: AvatarAssetLoader.loadBitmap(context, base) ?: return false
    val scaled = Bitmap.createScaledBitmap(source, 1024, 1024, true)
    return saveBitmapToPictures(context, scaled, "televault-universe-avatar")
}

private fun saveBitmapToPictures(context: android.content.Context, bitmap: Bitmap, prefix: String): Boolean = runCatching {
    val name = "$prefix-${System.currentTimeMillis()}.png"
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/AegisVault")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        context.contentResolver.openOutputStream(uri)?.use { out ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
        } ?: return false
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        context.contentResolver.update(uri, values, null, null)
    } else {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: return false
        java.io.FileOutputStream(java.io.File(dir, name)).use { out ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
        }
    }
    true
}.getOrDefault(false)

private fun exportAvatarPng(context: android.content.Context, config: AvatarConfig): Boolean {
    val bitmap = renderAvatarBitmap(config, 1024)
    return saveBitmapToPictures(context, bitmap, "televault-avatar")
}
