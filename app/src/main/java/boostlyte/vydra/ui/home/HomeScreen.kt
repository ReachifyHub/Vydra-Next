package boostlyte.vydra.ui.home

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import boostlyte.vydra.R
import boostlyte.vydra.cloud.SupabaseService
import boostlyte.vydra.engine.ProjectEntry
import boostlyte.vydra.ui.AppViewModel
import boostlyte.vydra.ui.Fc
import boostlyte.vydra.ui.FcDialog
import boostlyte.vydra.ui.FcIconButton
import boostlyte.vydra.ui.FcType
import boostlyte.vydra.ui.Glyph
import boostlyte.vydra.ui.GlyphIcon
import boostlyte.vydra.ui.LucideIcons
import boostlyte.vydra.ui.NewProject
import boostlyte.vydra.ui.Screen
import boostlyte.vydra.ui.glyph
import boostlyte.vydra.ui.editor.TPS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Home: ways to start a project, the projects, and the + button. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeScreen(vm: AppViewModel) {
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(vm.accountState.profile?.userId) {
        if (vm.accountState.profile != null) {
            vm.refreshAccountProfile(silent = true)
        }
    }
    DisposableEffect(lifecycleOwner, vm.accountState.profile?.userId) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && vm.accountState.profile != null) {
                vm.refreshAccountProfile(silent = true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    Box(Modifier.fillMaxSize().background(Fc.Black).windowInsetsPadding(WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal)).testTag("screen_home")) {
        Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState())) {
            HomeTopBar(vm)
            FlowRow(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 32.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                maxItemsInEachRow = 5,
            ) {
                QuickTile(LucideIcons.Images.glyph(), "From your photo library", "from_your_photo_library") { vm.newProject(NewProject.PhotoLibrary) }
                QuickTile(LucideIcons.FilePlus.glyph(), "New from files", "new_from_files") { vm.newProject(NewProject.Files) }
                QuickTile(LucideIcons.FolderOpen.glyph(), "Import folder", "import_folder") { vm.newProject(NewProject.Folder) }
                QuickTile(LucideIcons.SquarePlus.glyph(), "New blank project", "new_blank_project") { vm.newProject(NewProject.Blank) }
                QuickTile(LucideIcons.AudioLines.glyph(), "Extract audio", "extract_audio_button") { vm.newProject(NewProject.ExtractAudio) }
            }
            if (vm.projectList.isNotEmpty()) {
                Text("Your projects", style = FcType.Header, color = Fc.Title, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp).testTag("home_your_projects_header"))
                BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("home_projects_list")) {
                    val columns = (maxWidth / 116.dp).toInt().coerceIn(3, 6)
                    val rows = remember(vm.projectList, columns) { vm.projectList.chunked(columns) }
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        for (row in rows) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                for (p in row) {
                                    ProjectCard(vm, p, Modifier.weight(1f))
                                }
                                repeat(columns - row.size) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(32.dp))
            }
            vm.engineProblem?.let {
                Text("The editor couldn't start: $it", style = FcType.Body, color = Fc.Negative, modifier = Modifier.padding(16.dp))
            }
            Spacer(Modifier.height(124.dp))
        }
        // the + button
        Box(
            Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(16.dp)
                .size(56.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Fc.Accent)
                .clickable(role = Role.Button) { vm.newProject(NewProject.PhotoLibrary) }
                .testTag("new_project")
                .semantics { contentDescription = "New project" },
            contentAlignment = Alignment.Center,
        ) {
            GlyphIcon(LucideIcons.Plus.glyph(), Color.White, size = 26.dp)
        }
        if (vm.opening) {
            Box(Modifier.fillMaxSize().background(Fc.Scrim), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Fc.Accent) }
        }
    }
    vm.renaming?.let { RenameDialog(vm, it) }
    vm.deleting?.let { p ->
        FcDialog("“${p.name}”?", "Delete", { vm.delete(p) }, { vm.deleting = null }, destructive = true) {
            Text("The project will be deleted from this phone.", style = FcType.Body, color = Fc.Body)
        }
    }
}

@Composable
private fun HomeTopBar(vm: AppViewModel) {
    val account = vm.accountState
    val profile = account.profile
    val ttsCredits = account.ttsCreditsRemaining
    val autoCredits = account.autoAssembleCreditsRemaining
    Row(Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp).testTag("home_screen_top_bar"), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            Image(painterResource(R.drawable.ic_launcher_tile), contentDescription = "Vydra", modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)))
        }
        Spacer(Modifier.weight(1f))
        if (profile != null) {
            val ttsFormatted = ttsCredits?.let { SupabaseService.formatCredits(it) }
            val autoFormatted = autoCredits?.let { SupabaseService.formatCredits(it) }
            val placeholder = if (account.busy) "…" else "—"
            val ttsLabel = ttsFormatted ?: placeholder
            val autoLabel = autoFormatted ?: placeholder
            val creditsLabel = "TTS $ttsLabel · Auto $autoLabel"
            val creditsDescription = "TTS credits: ${ttsFormatted ?: "unavailable"}. Auto Assemble credits: ${autoFormatted ?: "unavailable"}. Open settings."
            Box(
                Modifier
                    .height(48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button) { vm.show(Screen.Settings) }
                    .padding(horizontal = 4.dp)
                    .testTag("home_credits_badge")
                    .semantics { contentDescription = creditsDescription },
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    Modifier
                        .height(34.dp)
                        .clip(CircleShape)
                        .background(Fc.Layer1)
                        .border(1.dp, Fc.Hairline, CircleShape)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GlyphIcon(LucideIcons.WandSparkles.glyph(), Fc.AccentLight, size = 15.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        creditsLabel,
                        style = FcType.Caption,
                        color = Fc.Title,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 230.dp),
                    )
                }
            }
            Box(
                Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button) { vm.show(Screen.Settings) }
                    .testTag("home_profile_button")
                    .semantics { contentDescription = "User profile (${profile.effectiveName})" },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(Fc.Accent.copy(alpha = 0.22f))
                        .border(1.5.dp, Fc.Accent, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(profile.initials, style = FcType.Caption, color = Fc.Title)
                }
            }
        } else {
            Box(
                Modifier
                    .height(48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button) { vm.show(Screen.Settings) }
                    .padding(horizontal = 4.dp)
                    .testTag("home_credits_badge")
                    .semantics { contentDescription = "Sign in to view remaining credits" },
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    Modifier
                        .height(34.dp)
                        .clip(CircleShape)
                        .background(Fc.Layer1)
                        .border(1.dp, Fc.Hairline, CircleShape)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GlyphIcon(LucideIcons.WandSparkles.glyph(), Fc.Secondary, size = 15.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "Sign in",
                        style = FcType.Caption,
                        color = Fc.Secondary,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            FcIconButton(
                glyph = LucideIcons.User.glyph(),
                description = "Sign in or profile",
                onClick = { vm.show(Screen.Settings) },
                size = 48.dp,
                tint = Fc.Icon,
                modifier = Modifier.testTag("home_profile_button"),
            )
        }
    }
}

@Composable
private fun QuickTile(glyph: Glyph, label: String, tag: String, onClick: () -> Unit) {
    Column(
        Modifier
            .width(94.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .testTag(tag),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(16.dp)).background(Fc.Layer1), contentAlignment = Alignment.Center) {
            GlyphIcon(glyph, Fc.Icon)
        }
        Spacer(Modifier.height(8.dp))
        Text(label, style = FcType.ToolLabel, color = Fc.Body, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** A project's length on its card: whole seconds rounded up (":07", "1:05", "1:02:03"). */
fun cardDuration(ticks: Long): String {
    val s = (ticks + TPS - 1) / TPS
    val h = s / 3600
    val m = (s / 60) % 60
    val sec = s % 60
    return when {
        h > 0 -> "%d:%02d:%02d".format(h, m, sec)
        m > 0 -> "%d:%02d".format(m, sec)
        else -> ":%02d".format(sec)
    }
}

@Composable
private fun ProjectCard(vm: AppViewModel, p: ProjectEntry, modifier: Modifier = Modifier) {
    var menu by remember { mutableStateOf(false) }
    val poster by produceState<ImageBitmap?>(null, p.id, p.opened) {
        value = withContext(Dispatchers.IO) { runCatching { BitmapFactory.decodeFile(p.poster.absolutePath)?.asImageBitmap() }.getOrNull() }
    }
    Column(modifier) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(12.dp))
                .background(Fc.Raised)
                .border(1.dp, Fc.Hairline, RoundedCornerShape(12.dp))
                .clickable(role = Role.Button) { vm.openProject(p) }
                .testTag("home_project_${p.id}"),
        ) {
            val img = poster
            if (img != null) {
                Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                GlyphIcon(LucideIcons.Film.glyph(), Fc.Detail.copy(alpha = 0.55f), size = 26.dp, modifier = Modifier.align(Alignment.Center))
            }
            Box(
                Modifier.align(Alignment.TopEnd).padding(6.dp).clip(CircleShape).background(Fc.Layer1.copy(alpha = 0.7f)).padding(horizontal = 6.dp, vertical = 1.dp),
            ) {
                Text(cardDuration(p.duration), style = FcType.Badge, color = Fc.Title)
            }
            Box(Modifier.align(Alignment.BottomEnd)) {
                Box(
                    Modifier
                        .size(48.dp)
                        .clickable(role = Role.Button) { menu = true }
                        .semantics { contentDescription = "More options" },
                    contentAlignment = Alignment.BottomEnd,
                ) {
                    Box(
                        Modifier
                            .padding(4.dp)
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(Fc.Layer1.copy(alpha = 0.7f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        GlyphIcon(LucideIcons.Ellipsis.glyph(), Fc.Title, size = 18.dp)
                    }
                }
                DropdownMenu(menu, { menu = false }, containerColor = Fc.Panel, shape = RoundedCornerShape(12.dp)) {
                    DropdownMenuItem(text = { Text("Rename", style = FcType.Label, color = Fc.Body) }, leadingIcon = { GlyphIcon(LucideIcons.Pencil.glyph(), Fc.Icon, size = 20.dp) }, onClick = { menu = false; vm.renaming = p })
                    DropdownMenuItem(text = { Text("Duplicate", style = FcType.Label, color = Fc.Body) }, leadingIcon = { GlyphIcon(LucideIcons.CopyPlus.glyph(), Fc.Icon, size = 20.dp) }, onClick = { menu = false; vm.duplicate(p) })
                    DropdownMenuItem(text = { Text("Delete", style = FcType.Label, color = Fc.Negative) }, leadingIcon = { GlyphIcon(LucideIcons.Trash2.glyph(), Fc.Negative, size = 20.dp) }, onClick = { menu = false; vm.deleting = p })
                }
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(p.name, style = FcType.Caption, color = Fc.Detail, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun RenameDialog(vm: AppViewModel, p: ProjectEntry) {
    var name by remember(p.id) { mutableStateOf(p.name) }
    val ok = name.trim().isNotEmpty() && name.trim() != p.name
    FcDialog("Rename project", "Save", { if (ok) vm.rename(p, name) }, { vm.renaming = null }, confirmEnabled = ok) {
        Text("Project name", style = FcType.Caption, color = Fc.Detail)
        Spacer(Modifier.height(8.dp))
        androidx.compose.foundation.text.BasicTextField(
            value = name,
            onValueChange = { name = it },
            singleLine = true,
            textStyle = FcType.Body.copy(color = Fc.Title),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(Fc.Title),
            modifier = Modifier.fillMaxWidth().border(1.dp, Fc.Divider, RoundedCornerShape(12.dp)).padding(horizontal = 14.dp, vertical = 12.dp),
        )
    }
}
