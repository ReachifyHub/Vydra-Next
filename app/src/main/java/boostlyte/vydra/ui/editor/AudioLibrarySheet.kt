package boostlyte.vydra.ui.editor

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import boostlyte.vydra.core.MediaProber
import boostlyte.vydra.engine.NaturalSort
import boostlyte.vydra.ui.DialogButton
import boostlyte.vydra.ui.Fc
import boostlyte.vydra.ui.FcIconButton
import boostlyte.vydra.ui.FcType
import boostlyte.vydra.ui.GlyphIcon
import boostlyte.vydra.ui.Glyphs
import boostlyte.vydra.ui.LucideIcons
import boostlyte.vydra.ui.PrimaryButton
import boostlyte.vydra.ui.SelectChip
import boostlyte.vydra.ui.glyph
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class DeviceAudioItem(
    val id: Long,
    val uri: Uri,
    val displayName: String,
    val title: String,
    val artist: String,
    val folder: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val formatTag: String,
    val dateModifiedSec: Long,
)

private enum class AudioSort { Recent, Name }

private fun audioPermission(): String =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_AUDIO
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }

private suspend fun queryDeviceAudioFiles(context: Context): List<DeviceAudioItem> = withContext(Dispatchers.IO) {
    val result = ArrayList<DeviceAudioItem>()
    val projection = mutableListOf(
        MediaStore.Audio.Media._ID,
        MediaStore.Audio.Media.DISPLAY_NAME,
        MediaStore.Audio.Media.TITLE,
        MediaStore.Audio.Media.ARTIST,
        MediaStore.Audio.Media.DURATION,
        MediaStore.Audio.Media.SIZE,
        MediaStore.Audio.Media.MIME_TYPE,
        MediaStore.Audio.Media.DATE_MODIFIED,
    )
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        projection += MediaStore.Audio.Media.BUCKET_DISPLAY_NAME
    } else {
        @Suppress("DEPRECATION")
        projection += MediaStore.Audio.Media.DATA
    }

    val uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
    val sortOrder = "${MediaStore.Audio.Media.DATE_MODIFIED} DESC"
    runCatching {
        context.contentResolver.query(uri, projection.toTypedArray(), null, null, sortOrder)?.use { c ->
            val idIdx = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val nameIdx = c.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
            val titleIdx = c.getColumnIndex(MediaStore.Audio.Media.TITLE)
            val artistIdx = c.getColumnIndex(MediaStore.Audio.Media.ARTIST)
            val durIdx = c.getColumnIndex(MediaStore.Audio.Media.DURATION)
            val sizeIdx = c.getColumnIndex(MediaStore.Audio.Media.SIZE)
            val mimeIdx = c.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE)
            val dateIdx = c.getColumnIndex(MediaStore.Audio.Media.DATE_MODIFIED)
            val bucketIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                c.getColumnIndex(MediaStore.Audio.Media.BUCKET_DISPLAY_NAME)
            } else {
                -1
            }
            @Suppress("DEPRECATION")
            val dataIdx = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                c.getColumnIndex(MediaStore.Audio.Media.DATA)
            } else {
                -1
            }

            while (c.moveToNext()) {
                val id = c.getLong(idIdx)
                val size = if (sizeIdx >= 0) c.getLong(sizeIdx) else 0L
                if (size <= 0L) continue
                val displayName = (if (nameIdx >= 0) c.getString(nameIdx) else null).orEmpty()
                val title = (if (titleIdx >= 0) c.getString(titleIdx) else null).orEmpty()
                val name = displayName.ifBlank { title.ifBlank { "Audio $id" } }
                val ext = name.substringAfterLast('.', "").lowercase()
                val mime = (if (mimeIdx >= 0) c.getString(mimeIdx) else null).orEmpty().lowercase()

                // Strictly include only audio files
                val isAudio = mime.startsWith("audio/") || mime == "application/ogg" || ext in MediaProber.audioExt
                if (!isAudio) continue

                val artistRaw = (if (artistIdx >= 0) c.getString(artistIdx) else null).orEmpty()
                val artist = if (artistRaw == "<unknown>") "" else artistRaw
                val durationMs = if (durIdx >= 0) c.getLong(durIdx).coerceAtLeast(0L) else 0L
                val dateSec = if (dateIdx >= 0) c.getLong(dateIdx) else 0L
                val folder = when {
                    bucketIdx >= 0 -> c.getString(bucketIdx).orEmpty()
                    dataIdx >= 0 -> c.getString(dataIdx)?.let { File(it).parentFile?.name }.orEmpty()
                    else -> ""
                }.ifBlank { "Audio" }
                val formatTag = when {
                    ext.isNotBlank() && ext.length <= 5 -> ext.uppercase()
                    mime.startsWith("audio/") -> mime.removePrefix("audio/").removePrefix("x-").uppercase().take(5)
                    else -> "AUDIO"
                }

                val itemUri = ContentUris.withAppendedId(uri, id)
                result += DeviceAudioItem(
                    id = id,
                    uri = itemUri,
                    displayName = name,
                    title = title.ifBlank { name.substringBeforeLast('.') },
                    artist = artist,
                    folder = folder,
                    durationMs = durationMs,
                    sizeBytes = size,
                    formatTag = formatTag,
                    dateModifiedSec = dateSec,
                )
            }
        }
    }
    result
}

private fun formatAudioDuration(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return when {
        h > 0 -> "%d:%02d:%02d".format(h, m, s)
        else -> "%d:%02d".format(m, s)
    }
}

private fun formatFileSize(bytes: Long): String {
    if (bytes < 1024L * 1024L) {
        return "${(bytes / 1024L).coerceAtLeast(1L)} KB"
    }
    return "%.1f MB".format(bytes / (1024.0 * 1024.0))
}

@Composable
fun AudioLibrarySheet(ed: EditorController) {
    val context = LocalContext.current
    val perm = remember { audioPermission() }
    var hasPermission by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED)
    }
    var refreshKey by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var allItems by remember { mutableStateOf<List<DeviceAudioItem>>(emptyList()) }
    var search by remember { mutableStateOf("") }
    var selectedFolder by remember { mutableStateOf("All") }
    var sort by remember { mutableStateOf(AudioSort.Recent) }
    val selectedUris = remember { mutableStateListOf<Uri>() }
    var playingId by remember { mutableStateOf<Long?>(null) }

    val mediaPlayer = remember { MediaPlayer() }
    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                if (mediaPlayer.isPlaying) mediaPlayer.stop()
                mediaPlayer.release()
            }
        }
    }

    fun stopPreview() {
        runCatching {
            if (mediaPlayer.isPlaying) mediaPlayer.stop()
            mediaPlayer.reset()
        }
        playingId = null
    }

    fun togglePreview(item: DeviceAudioItem) {
        if (playingId == item.id) {
            stopPreview()
            return
        }
        stopPreview()
        runCatching {
            mediaPlayer.setDataSource(context, item.uri)
            mediaPlayer.setOnCompletionListener { playingId = null }
            mediaPlayer.setOnErrorListener { _, _, _ ->
                playingId = null
                true
            }
            mediaPlayer.prepare()
            mediaPlayer.start()
            playingId = item.id
        }.onFailure {
            stopPreview()
            ed.tellUser("Couldn't play that audio file.")
        }
    }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasPermission = granted
        if (granted) refreshKey++
    }

    LaunchedEffect(hasPermission, refreshKey) {
        if (!hasPermission) return@LaunchedEffect
        loading = true
        allItems = queryDeviceAudioFiles(context)
        loading = false
    }

    val folders = remember(allItems) {
        listOf("All") + allItems.map { it.folder }.distinct().sortedWith { a, b -> NaturalSort.compare(a, b) }
    }

    val filtered = remember(allItems, search, selectedFolder, sort) {
        val q = search.trim().lowercase()
        val list = allItems.filter { item ->
            val folderOk = selectedFolder == "All" || item.folder == selectedFolder
            val searchOk = q.isEmpty() ||
                item.displayName.lowercase().contains(q) ||
                item.title.lowercase().contains(q) ||
                item.artist.lowercase().contains(q) ||
                item.folder.lowercase().contains(q)
            folderOk && searchOk
        }
        when (sort) {
            AudioSort.Recent -> list.sortedByDescending { it.dateModifiedSec }
            AudioSort.Name -> list.sortedWith { a, b -> NaturalSort.compare(a.displayName, b.displayName) }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Fc.Scrim)
            .clickable(enabled = true, onClick = { stopPreview(); ed.showAudioLibrary = false })
            .statusBarsPadding(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .fillMaxHeight(0.88f)
                .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .background(Fc.Panel)
                .clickable(enabled = true, onClick = {})
                .navigationBarsPadding()
                .testTag("audio_library_sheet"),
        ) {
            // Header
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(36.dp).clip(CircleShape).background(Fc.Accent.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    GlyphIcon(LucideIcons.Music.glyph(), Fc.Accent, size = 18.dp)
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Device audio", style = FcType.PanelTitle, color = Fc.Title)
                    Text(
                        if (hasPermission) "${filtered.size} audio files" else "Audio files on this device",
                        style = FcType.Caption,
                        color = Fc.Detail,
                    )
                }
                Row(
                    Modifier
                        .heightIn(min = 40.dp)
                        .clip(CircleShape)
                        .background(Fc.PillButton)
                        .clickable(role = Role.Button) {
                            stopPreview()
                            ed.showAudioLibrary = false
                            ed.addMedia(PickKind.FilesAudio)
                        }
                        .padding(horizontal = 12.dp)
                        .testTag("audio_library_browse_files"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GlyphIcon(LucideIcons.FolderOpen.glyph(), Fc.Body, size = 16.dp)
                    Spacer(Modifier.width(6.dp))
                    Text("Files", style = FcType.Caption, color = Fc.Body)
                }
                Spacer(Modifier.width(4.dp))
                FcIconButton(
                    LucideIcons.X.glyph(),
                    "Close",
                    { stopPreview(); ed.showAudioLibrary = false },
                    size = 48.dp,
                    modifier = Modifier.testTag("audio_library_close"),
                )
            }

            HorizontalDivider(color = Fc.Divider, thickness = 1.dp)

            if (!hasPermission) {
                Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    Column(
                        Modifier.widthIn(max = 380.dp).fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            Modifier.size(64.dp).clip(CircleShape).background(Fc.Raised),
                            contentAlignment = Alignment.Center,
                        ) {
                            GlyphIcon(LucideIcons.AudioLines.glyph(), Fc.Accent, size = 28.dp)
                        }
                        Spacer(Modifier.height(16.dp))
                        Text("Allow access to device audio", style = FcType.Header, color = Fc.Title)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Browse your music, voice recordings, and sound effects right inside Vydra. Only audio files are shown.",
                            style = FcType.BodySmall,
                            color = Fc.Detail,
                        )
                        Spacer(Modifier.height(24.dp))
                        PrimaryButton(
                            "Allow audio access",
                            onClick = { permLauncher.launch(perm) },
                            tag = "audio_library_grant_permission",
                        )
                        Spacer(Modifier.height(12.dp))
                        DialogButton(
                            "Browse files instead",
                            onClick = {
                                stopPreview()
                                ed.showAudioLibrary = false
                                ed.addMedia(PickKind.FilesAudio)
                            },
                            filled = false,
                        )
                    }
                }
            } else {
                // Search & Filters
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Fc.Layer1)
                            .border(1.dp, Fc.Divider, RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GlyphIcon(LucideIcons.Search.glyph(), Fc.Detail, size = 18.dp)
                        Spacer(Modifier.width(8.dp))
                        Box(Modifier.weight(1f)) {
                            if (search.isEmpty()) {
                                Text("Search songs, recordings, folders…", style = FcType.BodySmall, color = Fc.Detail)
                            }
                            BasicTextField(
                                value = search,
                                onValueChange = { search = it },
                                singleLine = true,
                                textStyle = FcType.BodySmall.copy(color = Fc.Title),
                                cursorBrush = SolidColor(Fc.Accent),
                                modifier = Modifier.fillMaxWidth().testTag("audio_library_search"),
                            )
                        }
                        if (search.isNotEmpty()) {
                            FcIconButton(LucideIcons.X.glyph(), "Clear search", { search = "" }, size = 32.dp, iconSize = 16.dp)
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SelectChip(
                            label = if (sort == AudioSort.Recent) "Sort: Recent" else "Sort: Name",
                            selected = true,
                            onClick = { sort = if (sort == AudioSort.Recent) AudioSort.Name else AudioSort.Recent },
                            tag = "audio_library_sort",
                        )
                        for (folder in folders) {
                            SelectChip(
                                label = folder,
                                selected = selectedFolder == folder,
                                onClick = { selectedFolder = folder },
                            )
                        }
                    }
                }

                // Audio list
                if (loading) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = Fc.Accent)
                    }
                } else if (filtered.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            GlyphIcon(LucideIcons.Music.glyph(), Fc.Detail, size = 32.dp)
                            Spacer(Modifier.height(12.dp))
                            Text(
                                if (allItems.isEmpty()) "No audio files found on this device." else "No audio files match your filter.",
                                style = FcType.Body,
                                color = Fc.Detail,
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(filtered, key = { it.id }) { item ->
                            val isSelected = item.uri in selectedUris
                            val isPlaying = playingId == item.id
                            AudioTrackRow(
                                item = item,
                                selected = isSelected,
                                playing = isPlaying,
                                onTogglePlay = { togglePreview(item) },
                                onToggleSelect = {
                                    if (isSelected) selectedUris.remove(item.uri) else selectedUris.add(item.uri)
                                },
                            )
                        }
                    }
                }

                // Bottom import bar
                HorizontalDivider(color = Fc.Divider, thickness = 1.dp)
                Column(Modifier.fillMaxWidth().background(Fc.PanelBand).padding(horizontal = 16.dp, vertical = 12.dp)) {
                    if (selectedUris.isNotEmpty()) {
                        Row(
                            Modifier.fillMaxWidth().padding(bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "${selectedUris.size} ${if (selectedUris.size == 1) "track" else "tracks"} selected",
                                style = FcType.BodySmall,
                                color = Fc.Title,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                "Clear",
                                style = FcType.Label,
                                color = Fc.Accent,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(role = Role.Button) { selectedUris.clear() }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                    PrimaryButton(
                        text = if (selectedUris.isEmpty()) "Select audio to import" else "Import audio (${selectedUris.size})",
                        enabled = selectedUris.isNotEmpty(),
                        onClick = {
                            val chosen = selectedUris.toList()
                            stopPreview()
                            ed.showAudioLibrary = false
                            ed.importAndAdd(chosen, audio = true)
                        },
                        tag = "audio_library_import_button",
                    )
                }
            }
        }
    }
}

@Composable
private fun AudioTrackRow(
    item: DeviceAudioItem,
    selected: Boolean,
    playing: Boolean,
    onTogglePlay: () -> Unit,
    onToggleSelect: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) Fc.Accent.copy(alpha = 0.14f) else Fc.Layer1)
            .border(
                width = 1.dp,
                color = if (selected) Fc.Accent.copy(alpha = 0.7f) else Fc.Hairline,
                shape = RoundedCornerShape(14.dp),
            )
            .clickable(role = Role.Checkbox, onClick = onToggleSelect)
            .padding(horizontal = 8.dp, vertical = 8.dp)
            .testTag("audio_row_${item.id}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Play/stop preview button (48dp touch target)
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onTogglePlay)
                .semantics { contentDescription = if (playing) "Stop preview" else "Play preview" },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(if (playing) Fc.Accent else Fc.Raised),
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon(if (playing) Glyphs.Stop else Glyphs.Play, if (playing) Color.White else Fc.Title, size = 16.dp)
            }
        }

        Spacer(Modifier.width(6.dp))

        Column(Modifier.weight(1f)) {
            Text(
                item.displayName,
                style = FcType.Label,
                color = Fc.Title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(3.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    Modifier.clip(RoundedCornerShape(4.dp)).background(Fc.Raised).padding(horizontal = 5.dp, vertical = 1.dp),
                ) {
                    Text(item.formatTag, style = FcType.Badge, color = Fc.Body)
                }
                val meta = buildString {
                    if (item.durationMs > 0) append(formatAudioDuration(item.durationMs)).append(" · ")
                    append(formatFileSize(item.sizeBytes))
                    if (item.artist.isNotBlank()) append(" · ").append(item.artist)
                    else if (item.folder.isNotBlank()) append(" · ").append(item.folder)
                }
                Text(meta, style = FcType.Caption, color = Fc.Detail, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }

        Spacer(Modifier.width(8.dp))

        // Selection indicator
        Box(
            Modifier
                .size(26.dp)
                .clip(CircleShape)
                .then(
                    if (selected) Modifier.background(Fc.Accent)
                    else Modifier.border(1.5.dp, Fc.Detail, CircleShape),
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                GlyphIcon(LucideIcons.Check.glyph(), Color.White, size = 15.dp)
            }
        }
        Spacer(Modifier.width(6.dp))
    }
}
