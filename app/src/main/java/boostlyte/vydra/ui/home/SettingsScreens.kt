package boostlyte.vydra.ui.home

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import boostlyte.vydra.R
import boostlyte.vydra.cloud.AppUpdateService
import boostlyte.vydra.cloud.SupabaseService
import boostlyte.vydra.cloud.UserProfile
import boostlyte.vydra.core.KokoroModelFiles
import boostlyte.vydra.core.ModelPackage
import boostlyte.vydra.core.OfflineKokoroTts
import boostlyte.vydra.core.engineVersion
import boostlyte.vydra.core.kokoroModels
import boostlyte.vydra.core.speechModels
import boostlyte.vydra.engine.ModelDownloads
import boostlyte.vydra.engine.megabytes
import boostlyte.vydra.ui.AppViewModel
import boostlyte.vydra.ui.DialogButton
import boostlyte.vydra.ui.Fc
import boostlyte.vydra.ui.FcDialog
import boostlyte.vydra.ui.FcIconButton
import boostlyte.vydra.ui.FcType
import boostlyte.vydra.ui.GlyphIcon
import boostlyte.vydra.ui.LucideIcons
import boostlyte.vydra.ui.PrimaryButton
import boostlyte.vydra.ui.Screen
import boostlyte.vydra.ui.SelectChip
import boostlyte.vydra.ui.glyph
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun Page(title: String, onClose: () -> Unit, tag: String, content: @Composable () -> Unit) {
    BackHandler(onBack = onClose)
    Column(Modifier.fillMaxSize().background(Fc.Black).statusBarsPadding().navigationBarsPadding().testTag(tag)) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            FcIconButton(LucideIcons.X.glyph(), "Close", onClose)
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            Text(title, style = FcType.PanelTitle.copy(fontSize = FcType.PanelTitle.fontSize * 1.3f), color = Fc.Title)
            Spacer(Modifier.height(24.dp))
            content()
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun Row48(
    label: String,
    subtitle: String? = null,
    tag: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .then(if (tag != null) Modifier.testTag(tag) else Modifier)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = FcType.Body, color = if (enabled) Fc.Body else Fc.Detail)
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(subtitle, style = FcType.BodySmall, color = Fc.Detail)
            }
        }
        GlyphIcon(LucideIcons.ChevronRight.glyph(), Fc.Detail, size = 20.dp)
    }
}

/** What a downloaded package is for, in the user's words. */
private fun packageLabel(id: String) = when (id) {
    "whisper-base" -> "Captions: faster speech model"
    "whisper-small" -> "Captions: more accurate speech model"
    "whisper-tiny" -> "Captions: legacy faster model"
    KokoroModelFiles.FAST_MODEL_ID -> "Kokoro Fast voices (offline TTS)"
    KokoroModelFiles.QUALITY_MODEL_ID -> "Kokoro Studio Pro voices (offline TTS)"
    else -> "Offline voice model"
}

/** Bytes a package's folder holds now (finished, extracted, and partly downloaded files). */
private fun bytesOnDisk(p: ModelPackage): Long = KokoroModelFiles.directorySizeBytes(File(p.dir))

@Composable
fun SettingsScreen(vm: AppViewModel) {
    val ctx = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    var asking by remember { mutableStateOf<ModelPackage?>(null) }
    val downloading = ModelDownloads.state?.id
    val updateUi = vm.updateUi
    val stored by produceState(emptyList<Pair<ModelPackage, Long>>(), refresh, downloading) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                (kokoroModels() + speechModels())
                    .map { it to bytesOnDisk(it) }
                    .filter { it.second > 0 }
            }.getOrDefault(emptyList())
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(Unit) { vm.refreshAccountProfile(silent = true) }
    DisposableEffect(lifecycleOwner, vm.accountState.profile?.userId) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && vm.accountState.profile != null) {
                vm.refreshAccountProfile(silent = true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    Page("Settings", { vm.back() }, "screen_settings") {
        UserProfileSection(vm)
        Spacer(Modifier.height(24.dp))
        val updateSubtitle = when {
            updateUi.checking -> "Checking for updates…"
            updateUi.lastCheckedUpToDate -> "You're using the latest version."
            vm.appVersion.isNotBlank() -> "Current version ${vm.appVersion}"
            else -> null
        }
        Row48(
            label = "Check update",
            subtitle = updateSubtitle,
            tag = "settings_check_update",
            enabled = !updateUi.checking && !updateUi.downloading,
        ) {
            vm.checkForUpdates(silent = false)
        }
        Row48("Join community", tag = "settings_join_community") {
            openExternalUrl(ctx, AppUpdateService.COMMUNITY_WHATSAPP_URL) { vm.tell(it) }
        }
        Row48("Privacy policy", tag = "settings_privacy_policy") {
            openExternalUrl(ctx, AppUpdateService.PRIVACY_POLICY_URL) { vm.tell(it) }
        }
        Row48("Terms of service", tag = "settings_terms_of_service") {
            openExternalUrl(ctx, AppUpdateService.TERMS_OF_SERVICE_URL) { vm.tell(it) }
        }
        Row48("About Vydra", tag = "settings_about_vydra") { vm.show(Screen.About) }
        if (stored.isNotEmpty()) {
            Spacer(Modifier.height(24.dp))
            Text("Downloaded offline models", style = FcType.Label, color = Fc.Secondary, modifier = Modifier.padding(horizontal = 12.dp))
            Spacer(Modifier.height(8.dp))
            for ((p, bytes) in stored) {
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 12.dp).testTag("settings_model_${p.id}"), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(packageLabel(p.id), style = FcType.Body, color = Fc.Body)
                        Text(megabytes(bytes), style = FcType.BodySmall, color = Fc.Detail)
                    }
                    if (downloading != p.id) DialogButton("Delete", { asking = p }, filled = false)
                }
            }
        }
    }
    asking?.let { p ->
        FcDialog(
            "Delete ${packageLabel(p.id).lowercase().replaceFirstChar { it.uppercase() }}?",
            "Delete",
            onConfirm = {
                asking = null
                if (p.id in KokoroModelFiles.ALL_MODEL_IDS) {
                    OfflineKokoroTts.trimMemory()
                }
                File(p.dir).deleteRecursively()
                refresh++
            },
            onDismiss = { asking = null },
            destructive = true,
        ) {
            Text("It's downloaded again the next time it's needed.", style = FcType.Body, color = Fc.Body)
        }
    }
}

@Composable
private fun UserProfileSection(vm: AppViewModel) {
    val account = vm.accountState
    val profile = account.profile
    var editingName by remember { mutableStateOf(false) }

    Text("Profile", style = FcType.Label, color = Fc.Secondary, modifier = Modifier.padding(horizontal = 12.dp))
    Spacer(Modifier.height(8.dp))

    if (profile != null) {
        ProfileCard(
            profile = profile,
            ttsCreditsRemaining = account.ttsCreditsRemaining,
            autoAssembleCreditsRemaining = account.autoAssembleCreditsRemaining,
            projectCount = vm.projectList.size,
            busy = account.busy,
            statusMessage = account.statusMessage,
            isError = account.isError,
            onRefresh = { vm.refreshAccountProfile(silent = false) },
            onEditName = { editingName = true },
            onBuyCredit = { vm.show(Screen.BuyCredit) },
            onSignOut = { vm.signOutAccount() },
        )
    } else {
        AuthCard(
            busy = account.busy,
            statusMessage = account.statusMessage,
            isError = account.isError,
            onModeSwitch = { vm.clearAccountStatus() },
            onSignIn = { email, password -> vm.signInAccount(email, password) },
            onSignUp = { email, password, name -> vm.signUpAccount(email, password, name) },
        )
    }

    if (editingName && profile != null) {
        EditDisplayNameDialog(
            initialName = profile.displayName.ifBlank { profile.effectiveName },
            onSave = { newName ->
                editingName = false
                vm.updateProfileDisplayName(newName)
            },
            onDismiss = { editingName = false },
        )
    }
}

@Composable
private fun ProfileCard(
    profile: UserProfile,
    ttsCreditsRemaining: Long?,
    autoAssembleCreditsRemaining: Long?,
    projectCount: Int,
    busy: Boolean,
    statusMessage: String?,
    isError: Boolean,
    onRefresh: () -> Unit,
    onEditName: () -> Unit,
    onBuyCredit: () -> Unit,
    onSignOut: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Fc.Layer1)
            .border(1.dp, Fc.Hairline, RoundedCornerShape(20.dp))
            .padding(16.dp)
            .testTag("settings_profile_card"),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(Fc.Accent.copy(alpha = 0.2f))
                    .border(1.5.dp, Fc.Accent, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(profile.initials, style = FcType.Header, color = Fc.Title)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(profile.effectiveName, style = FcType.Header, color = Fc.Title)
                Spacer(Modifier.height(2.dp))
                Text(profile.email, style = FcType.BodySmall, color = Fc.Secondary)
                if (profile.emailConfirmed) {
                    Spacer(Modifier.height(4.dp))
                    Box(
                        Modifier
                            .clip(CircleShape)
                            .background(Fc.Accent.copy(alpha = 0.16f))
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text("Verified account", style = FcType.Badge, color = Fc.AccentLight)
                    }
                }
            }
            FcIconButton(
                glyph = LucideIcons.RefreshCw.glyph(),
                description = "Refresh profile",
                onClick = onRefresh,
                enabled = !busy,
                size = 48.dp,
                iconSize = 20.dp,
                tint = Fc.Secondary,
                modifier = Modifier.testTag("profile_refresh_button"),
            )
        }

        statusMessage?.let { msg ->
            Spacer(Modifier.height(10.dp))
            Text(
                msg,
                style = FcType.BodySmall,
                color = if (isError) Fc.Negative else Fc.AccentLight,
                modifier = Modifier.testTag("profile_status_message"),
            )
        }

        Spacer(Modifier.height(16.dp))
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Fc.Raised)
                .padding(horizontal = 14.dp, vertical = 6.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Display name", style = FcType.Caption, color = Fc.Detail)
                    Text(profile.effectiveName, style = FcType.BodySmall, color = Fc.Title)
                }
                DialogButton(
                    text = "Edit",
                    onClick = onEditName,
                    filled = false,
                    enabled = !busy,
                )
            }
            HorizontalDivider(color = Fc.Hairline, thickness = 1.dp)
            ProfileDetailRow("Email", profile.email)
            HorizontalDivider(color = Fc.Hairline, thickness = 1.dp)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("TTS Credits", style = FcType.Caption, color = Fc.Detail)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        ttsCreditsRemaining?.let { SupabaseService.formatCredits(it) } ?: if (busy) "Loading…" else "—",
                        style = FcType.BodySmall,
                        color = Fc.Title,
                        modifier = Modifier.testTag("profile_tts_credits_value"),
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "1 TTS credit = 1 character · Used for TTS generation",
                        style = FcType.Caption,
                        color = Fc.Detail,
                    )
                }
                Spacer(Modifier.width(8.dp))
                DialogButton(
                    text = "Buy credit",
                    onClick = onBuyCredit,
                    filled = ttsCreditsRemaining == 0L || autoAssembleCreditsRemaining == 0L,
                    tag = "profile_buy_credit_button",
                )
            }
            HorizontalDivider(color = Fc.Hairline, thickness = 1.dp)
            Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                Text("Auto Assemble Credits", style = FcType.Caption, color = Fc.Detail)
                Spacer(Modifier.height(2.dp))
                Text(
                    autoAssembleCreditsRemaining?.let { SupabaseService.formatCredits(it) } ?: if (busy) "Loading…" else "—",
                    style = FcType.BodySmall,
                    color = Fc.Title,
                    modifier = Modifier.testTag("profile_auto_assemble_credits_value"),
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    "Used when Vydra generates the voiceover timing needed to build your video automatically",
                    style = FcType.Caption,
                    color = Fc.Detail,
                )
            }
            val joined = remember(profile.createdAt) { SupabaseService.formatIsoDate(profile.createdAt) }
            if (joined.isNotBlank()) {
                HorizontalDivider(color = Fc.Hairline, thickness = 1.dp)
                ProfileDetailRow("Member since", joined)
            }
            HorizontalDivider(color = Fc.Hairline, thickness = 1.dp)
            ProfileDetailRow("Projects on device", projectCount.toString())
            val shortId = remember(profile.userId) {
                if (profile.userId.length > 14) "${profile.userId.take(8)}…${profile.userId.takeLast(4)}" else profile.userId
            }
            HorizontalDivider(color = Fc.Hairline, thickness = 1.dp)
            ProfileDetailRow("User ID", shortId)
        }

        Spacer(Modifier.height(16.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(CircleShape)
                .border(1.5.dp, Fc.Divider, CircleShape)
                .clickable(enabled = !busy, role = Role.Button, onClick = onSignOut)
                .padding(horizontal = 16.dp)
                .testTag("profile_sign_out"),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlyphIcon(LucideIcons.LogOut.glyph(), Fc.Body, size = 18.dp)
            Spacer(Modifier.width(8.dp))
            Text("Sign out", style = FcType.Button, color = Fc.Title)
        }
    }
}

@Composable
private fun ProfileDetailRow(label: String, value: String, tag: String? = null) {
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        Text(label, style = FcType.Caption, color = Fc.Detail)
        Spacer(Modifier.height(2.dp))
        Text(value, style = FcType.BodySmall, color = Fc.Title, modifier = if (tag != null) Modifier.testTag(tag) else Modifier)
    }
}

@Composable
private fun AuthCard(
    busy: Boolean,
    statusMessage: String?,
    isError: Boolean,
    onModeSwitch: () -> Unit,
    onSignIn: (String, String) -> Unit,
    onSignUp: (String, String, String) -> Unit,
) {
    var createMode by remember { mutableStateOf(false) }
    var displayName by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Fc.Layer1)
            .border(1.dp, Fc.Hairline, RoundedCornerShape(20.dp))
            .padding(16.dp)
            .testTag("settings_auth_card"),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(44.dp).clip(CircleShape).background(Fc.Accent.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon(LucideIcons.User.glyph(), Fc.Accent, size = 20.dp)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = if (createMode) "Create your profile" else "Sign in to your profile",
                    style = FcType.Header,
                    color = Fc.Title,
                )
                Text(
                    text = if (createMode) "Set up a Vydra account with your email." else "Access your Vydra user profile.",
                    style = FcType.Caption,
                    color = Fc.Detail,
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SelectChip(
                label = "Sign in",
                selected = !createMode,
                onClick = {
                    if (createMode) {
                        createMode = false
                        onModeSwitch()
                    }
                },
                tag = "auth_mode_sign_in",
            )
            SelectChip(
                label = "Sign up",
                selected = createMode,
                onClick = {
                    if (!createMode) {
                        createMode = true
                        onModeSwitch()
                    }
                },
                tag = "auth_mode_sign_up",
            )
        }

        if (createMode) {
            Spacer(Modifier.height(14.dp))
            AccountTextField(
                value = displayName,
                onValueChange = { displayName = it },
                placeholder = "Display name (optional)",
                tag = "auth_display_name_input",
            )
        }

        Spacer(Modifier.height(10.dp))
        AccountTextField(
            value = email,
            onValueChange = { email = it },
            placeholder = "Email address",
            keyboardType = KeyboardType.Email,
            tag = "auth_email_input",
        )

        Spacer(Modifier.height(10.dp))
        AccountTextField(
            value = password,
            onValueChange = { password = it },
            placeholder = "Password (min 6 characters)",
            isPassword = true,
            keyboardType = KeyboardType.Password,
            tag = "auth_password_input",
        )

        statusMessage?.let { msg ->
            Spacer(Modifier.height(10.dp))
            Text(
                msg,
                style = FcType.BodySmall,
                color = if (isError) Fc.Negative else Fc.AccentLight,
                modifier = Modifier.testTag("auth_status_message"),
            )
        }

        Spacer(Modifier.height(14.dp))
        val canSubmit = !busy && email.trim().contains("@") && password.length >= 6
        PrimaryButton(
            text = when {
                busy && createMode -> "Creating account…"
                busy -> "Signing in…"
                createMode -> "Create account"
                else -> "Sign in"
            },
            enabled = canSubmit,
            onClick = {
                if (createMode) onSignUp(email, password, displayName) else onSignIn(email, password)
            },
            tag = "auth_submit_button",
        )
    }
}

@Composable
private fun EditDisplayNameDialog(
    initialName: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(initialName) }
    val valid = name.trim().isNotEmpty()
    FcDialog(
        title = "Edit display name",
        confirm = "Save",
        onConfirm = { if (valid) onSave(name.trim()) },
        onDismiss = onDismiss,
        confirmEnabled = valid,
    ) {
        Text("Display name", style = FcType.Caption, color = Fc.Detail)
        Spacer(Modifier.height(8.dp))
        AccountTextField(
            value = name,
            onValueChange = { name = it },
            placeholder = "Your name",
            tag = "profile_edit_name_input",
        )
    }
}

@Composable
private fun AccountTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    isPassword: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    tag: String,
) {
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Fc.Panel)
            .border(1.dp, Fc.Divider, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 13.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (value.isEmpty()) {
            Text(placeholder, style = FcType.BodySmall, color = Fc.Detail)
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
            textStyle = FcType.BodySmall.copy(color = Fc.Title),
            cursorBrush = SolidColor(Fc.Accent),
            modifier = Modifier.fillMaxWidth().testTag(tag),
        )
    }
}

@Composable
fun AboutScreen(vm: AppViewModel) {
    Page("About Vydra", { vm.back() }, "screen_about") {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Fc.Layer1).padding(16.dp)) {
            Image(painterResource(R.drawable.ic_launcher_tile), contentDescription = "Vydra", modifier = Modifier.size(56.dp).clip(RoundedCornerShape(12.dp)))
            Spacer(Modifier.height(12.dp))
            Text("Vydra for Android", style = FcType.Header, color = Fc.Title)
            Text("Version ${vm.appVersion} (engine ${engineVersion()})", style = FcType.BodySmall, color = Fc.Detail)
            Spacer(Modifier.height(12.dp))
            Text(
                "Built in Kotlin and Jetpack Compose with Android MediaCodec. MIT OR Apache-2.0. Vydra is not affiliated with Adobe; Premiere is a trademark of Adobe Inc.",
                style = FcType.BodySmall,
                color = Fc.Body,
            )
        }
    }
}

@Composable
fun LicencesScreen(vm: AppViewModel) {
    val ctx = LocalContext.current
    val texts by produceState(emptyList<Pair<String, String>>()) {
        value = withContext(Dispatchers.IO) {
            val names = runCatching { ctx.assets.list("licences")?.toList() }.getOrNull().orEmpty()
            names.mapNotNull { n -> runCatching { n to ctx.assets.open("licences/$n").bufferedReader().readText() }.getOrNull() }
        }
    }
    Page("Open-source licences", { vm.back() }, "screen_licences") {
        val parts = listOf(
            "Vydra engine" to "MIT OR Apache-2.0, the Vydra contributors",
            "ONNX Runtime (captions engine)" to "MIT, Microsoft Corporation",
            "sherpa-onnx (offline TTS runtime)" to "Apache-2.0, Next-gen Kaldi / k2-fsa",
            "Kokoro-82M (offline studio voices)" to "Apache-2.0, hexgrad",
            "Apache Commons Compress" to "Apache-2.0, The Apache Software Foundation",
            "Whisper speech models (optional download)" to "MIT, OpenAI",
            "Inter (UI font)" to "SIL Open Font License 1.1, the Inter Project Authors",
            "Lucide (icons)" to "ISC, Lucide Contributors",
            "AndroidX, Jetpack Compose, Kotlin coroutines" to "Apache-2.0",
        )
        for ((name, licence) in parts) {
            Text(name, style = FcType.Label, color = Fc.Title)
            Text(licence, style = FcType.BodySmall, color = Fc.Detail)
            Spacer(Modifier.height(12.dp))
        }
        for ((name, text) in texts) {
            HorizontalDivider(color = Fc.Hairline, thickness = 1.dp)
            Spacer(Modifier.height(12.dp))
            Text(name, style = FcType.Label, color = Fc.Title)
            Spacer(Modifier.height(8.dp))
            Text(text, style = FcType.BodySmall, color = Fc.Detail)
            Spacer(Modifier.height(12.dp))
        }
    }
}
