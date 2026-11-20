package boostlyte.vydra.ui.home

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import boostlyte.vydra.cloud.AppUpdateInfo
import boostlyte.vydra.cloud.AppUpdateService
import boostlyte.vydra.ui.AppUpdateUiState
import boostlyte.vydra.ui.AppViewModel
import boostlyte.vydra.ui.DialogButton
import boostlyte.vydra.ui.Fc
import boostlyte.vydra.ui.FcType
import boostlyte.vydra.ui.GlyphIcon
import boostlyte.vydra.ui.Inter
import boostlyte.vydra.ui.LucideIcons
import boostlyte.vydra.ui.PrimaryButton
import boostlyte.vydra.ui.glyph
import java.io.File
import kotlin.math.roundToInt

internal fun openExternalUrl(ctx: Context, url: String, onError: (String) -> Unit) {
    try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        onError("No browser or supported app was found to open this link.")
    } catch (_: SecurityException) {
        onError("Vydra isn't allowed to open this link.")
    }
}

private fun openWhatsAppPurchase(
    ctx: Context,
    email: String,
    pkg: AppUpdateService.PurchasePackage,
    onError: (String) -> Unit,
) {
    val (appUri, webUri) = AppUpdateService.buildWhatsAppPurchaseUrls(email, pkg)
    try {
        val appIntent = Intent(Intent.ACTION_VIEW, Uri.parse(appUri))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(appIntent)
    } catch (_: ActivityNotFoundException) {
        openExternalUrl(ctx, webUri, onError)
    } catch (_: SecurityException) {
        openExternalUrl(ctx, webUri, onError)
    }
}

private fun launchApkInstallerOrRequestPermission(
    ctx: Context,
    apkFile: File,
    vm: AppViewModel,
) {
    val canInstall = runCatching { ctx.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
    if (!canInstall) {
        vm.setAwaitingInstallPermission(true)
        return
    }
    try {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", apkFile)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        vm.setAwaitingInstallPermission(false)
        ctx.startActivity(installIntent)
    } catch (_: ActivityNotFoundException) {
        vm.setAwaitingInstallPermission(false, "Android package installer is unavailable on this device.")
    } catch (_: SecurityException) {
        vm.setAwaitingInstallPermission(true)
    } catch (ex: Exception) {
        vm.setAwaitingInstallPermission(false, ex.message ?: "Could not launch the Android installer.")
    }
}

private fun openUnknownSourcesSettings(ctx: Context, vm: AppViewModel) {
    try {
        val settingsIntent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${ctx.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(settingsIntent)
    } catch (_: ActivityNotFoundException) {
        vm.setAwaitingInstallPermission(false, "Open Android Settings > Install unknown apps and allow Vydra.")
    } catch (_: SecurityException) {
        vm.setAwaitingInstallPermission(false, "Open Android Settings > Install unknown apps and allow Vydra.")
    }
}

@Composable
fun BuyCreditScreen(vm: AppViewModel) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var emailError by remember { mutableStateOf<String?>(null) }

    DisposableEffect(lifecycleOwner, vm.accountState.profile?.userId) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && vm.accountState.profile != null) {
                vm.refreshAccountProfile(silent = true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun startWhatsAppPurchase(pkg: AppUpdateService.PurchasePackage) {
        val userEmail = vm.accountState.profile?.email?.trim()?.takeIf { it.isNotEmpty() }
            ?: vm.supabase.currentProfile()?.email?.trim()?.takeIf { it.isNotEmpty() }
        if (userEmail == null) {
            emailError = "We couldn't find your Vydra account email.\nPlease sign in again and try again."
        } else {
            emailError = null
            openWhatsAppPurchase(ctx, userEmail, pkg) { msg ->
                emailError = msg
                vm.tell(msg)
            }
        }
    }

    Page("Buy Credits & Plans", { vm.back() }, "screen_buy_credit") {
        // Monthly validity notice
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Fc.Layer1)
                .border(1.dp, Fc.Hairline, RoundedCornerShape(12.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlyphIcon(LucideIcons.WandSparkles.glyph(), Fc.AccentLight, size = 16.dp)
            Spacer(Modifier.width(10.dp))
            Text(
                "Monthly packages · Credits expire 30 days after purchase",
                style = FcType.BodySmall,
                color = Fc.Body,
                modifier = Modifier.testTag("buy_credit_validity_banner"),
            )
        }

        emailError?.let { err ->
            Spacer(Modifier.height(14.dp))
            Text(
                text = err,
                style = FcType.BodySmall,
                color = Fc.Negative,
                modifier = Modifier.padding(horizontal = 4.dp).testTag("buy_credit_email_error"),
            )
        }

        Spacer(Modifier.height(16.dp))

        // Package 1 — Vydra Premium
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(Fc.Layer1)
                .border(1.5.dp, Fc.Accent.copy(alpha = 0.65f), RoundedCornerShape(20.dp))
                .padding(20.dp)
                .testTag("buy_credit_premium_card"),
        ) {
            Box(
                Modifier
                    .clip(CircleShape)
                    .background(Fc.Accent.copy(alpha = 0.16f))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text("Best Value", style = FcType.Badge, color = Fc.AccentLight)
            }
            Spacer(Modifier.height(10.dp))
            Text("Vydra Premium", style = FcType.Header, color = Fc.Title)
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "₦5,000",
                    style = FcType.PanelTitle.copy(fontFamily = Inter, fontSize = 32.sp, fontWeight = FontWeight.Bold),
                    color = Fc.Title,
                    modifier = Modifier.testTag("buy_credit_promo_price"),
                )
                Text(
                    text = "/ month",
                    style = FcType.BodySmall,
                    color = Fc.Secondary,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
                Text(
                    text = "₦8,000",
                    style = FcType.Header.copy(textDecoration = TextDecoration.LineThrough),
                    color = Fc.Detail,
                    modifier = Modifier.padding(bottom = 5.dp).testTag("buy_credit_original_price"),
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Everything you need to turn an idea into a finished video.",
                style = FcType.BodySmall,
                color = Fc.Body,
            )

            Spacer(Modifier.height(14.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Fc.Raised)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Includes:", style = FcType.Label, color = Fc.Secondary)
                SplitCreditRow(
                    title = "450,000 TTS Credits",
                    subtitle = "1 credit = 1 TTS character",
                )
                SplitCreditRow(
                    title = "50,000 Auto Assemble Credits",
                    subtitle = "Up to 8h 20m of audio · Used when Vydra generates the voiceover timing needed to build your video automatically",
                )
            }

            Spacer(Modifier.height(14.dp))
            val premiumFeatures = listOf(
                "Auto Assemble",
                "Premium features",
                "Credits expire 30 days after purchase",
            )
            premiumFeatures.forEachIndexed { index, item ->
                if (index > 0) Spacer(Modifier.height(10.dp))
                PackageChecklistRow(item)
            }

            Spacer(Modifier.height(18.dp))
            PrimaryButton(
                text = "Purchase Vydra Premium — ₦5,000",
                onClick = { startWhatsAppPurchase(AppUpdateService.PurchasePackage.VYDRA_PREMIUM) },
                tag = "buy_credit_purchase_premium_button",
            )
        }

        Spacer(Modifier.height(16.dp))

        // Package 2 — Auto Assemble
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(Fc.Layer1)
                .border(1.dp, Fc.Hairline, RoundedCornerShape(20.dp))
                .padding(20.dp)
                .testTag("buy_credit_auto_assemble_card"),
        ) {
            Box(
                Modifier
                    .clip(CircleShape)
                    .background(Fc.Raised)
                    .border(1.dp, Fc.Divider, CircleShape)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text("For Voiceover Creators", style = FcType.Badge, color = Fc.Title)
            }
            Spacer(Modifier.height(10.dp))
            Text("Auto Assemble", style = FcType.Header, color = Fc.Title)
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "₦3,000",
                    style = FcType.PanelTitle.copy(fontFamily = Inter, fontSize = 30.sp, fontWeight = FontWeight.Bold),
                    color = Fc.Title,
                    modifier = Modifier.testTag("buy_credit_auto_assemble_price"),
                )
                Text(
                    text = "/ month",
                    style = FcType.BodySmall,
                    color = Fc.Secondary,
                    modifier = Modifier.padding(bottom = 5.dp),
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Already have your voiceover? Turn it into a finished video faster.",
                style = FcType.BodySmall,
                color = Fc.Body,
            )

            Spacer(Modifier.height(14.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Fc.Raised)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Includes:", style = FcType.Label, color = Fc.Secondary)
                SplitCreditRow(
                    title = "50,000 Auto Assemble Credits",
                    subtitle = "Up to 8h 20m of audio · Used when Vydra generates the voiceover timing needed to build your video automatically",
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .clip(CircleShape)
                            .background(Fc.Layer1)
                            .border(1.dp, Fc.Hairline, CircleShape)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text("No TTS Credits", style = FcType.Badge, color = Fc.Secondary)
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "This package does not include TTS Credits",
                        style = FcType.Caption,
                        color = Fc.Detail,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            val autoFeatures = listOf(
                "Auto Assemble",
                "Voiceover timing/caption generation required by Auto Assemble",
                "Premium Auto Assemble features",
                "Credits expire 30 days after purchase",
            )
            autoFeatures.forEachIndexed { index, item ->
                if (index > 0) Spacer(Modifier.height(10.dp))
                PackageChecklistRow(item)
            }

            Spacer(Modifier.height(18.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(CircleShape)
                    .background(Fc.Raised)
                    .border(1.5.dp, Fc.Accent, CircleShape)
                    .clickable(role = Role.Button) {
                        startWhatsAppPurchase(AppUpdateService.PurchasePackage.AUTO_ASSEMBLE)
                    }
                    .padding(horizontal = 20.dp, vertical = 12.dp)
                    .testTag("buy_credit_purchase_auto_assemble_button"),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Purchase Auto Assemble — ₦3,000",
                    style = FcType.Button,
                    color = Fc.AccentLight,
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        // Package Comparison
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(Fc.Layer1)
                .border(1.dp, Fc.Hairline, RoundedCornerShape(20.dp))
                .padding(18.dp)
                .testTag("buy_credit_comparison_card"),
        ) {
            Text("Package comparison", style = FcType.Header, color = Fc.Title)
            Spacer(Modifier.height(12.dp))
            ComparisonTableRow("Feature", "Vydra Premium", "Auto Assemble", isHeader = true)
            ComparisonDivider()
            ComparisonTableRow("Price", "₦5,000/month", "₦3,000/month")
            ComparisonDivider()
            ComparisonTableRow("TTS Credits", "450,000", "—")
            ComparisonDivider()
            ComparisonTableRow("Auto Assemble Credits", "50,000", "50,000")
            ComparisonDivider()
            ComparisonTableRow("Audio allowance", "Up to 8h 20m", "Up to 8h 20m")
            ComparisonDivider()
            ComparisonTableRow("Auto Assemble", "✓", "✓")
            ComparisonDivider()
            ComparisonTableRow("Premium features", "✓", "✓")
            ComparisonDivider()
            ComparisonTableRow("Validity", "30 days", "30 days")
        }

        Spacer(Modifier.height(12.dp))
        Text(
            "Credits expire 30 days after purchase and do not carry over. After confirming payment via WhatsApp, your package credits are applied to your Vydra account.",
            style = FcType.Caption,
            color = Fc.Detail,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}

@Composable
private fun SplitCreditRow(title: String, subtitle: String) {
    Column(Modifier.fillMaxWidth()) {
        Text(title, style = FcType.Label, color = Fc.Title)
        Spacer(Modifier.height(2.dp))
        Text(subtitle, style = FcType.Caption, color = Fc.Detail)
    }
}

@Composable
private fun PackageChecklistRow(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(Fc.Accent.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            GlyphIcon(LucideIcons.Check.glyph(), Fc.AccentLight, size = 13.dp)
        }
        Spacer(Modifier.width(10.dp))
        Text(text, style = FcType.BodySmall, color = Fc.Body)
    }
}

@Composable
private fun ComparisonDivider() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(Fc.Hairline))
}

@Composable
private fun ComparisonTableRow(
    label: String,
    premium: String,
    autoAssemble: String,
    isHeader: Boolean = false,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = if (isHeader) FcType.Caption else FcType.BodySmall,
            color = if (isHeader) Fc.Detail else Fc.Secondary,
            modifier = Modifier.weight(1.25f),
        )
        Text(
            text = premium,
            style = if (isHeader) FcType.Caption else FcType.BodySmall,
            color = if (isHeader) Fc.AccentLight else Fc.Title,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = autoAssemble,
            style = if (isHeader) FcType.Caption else FcType.BodySmall,
            color = if (isHeader) Fc.Title else Fc.Body,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
fun UpdateHostOverlay(vm: AppViewModel) {
    val ui = vm.updateUi
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // When returning from Android's "Install unknown apps" settings screen, automatically resume APK install.
    DisposableEffect(lifecycleOwner, ui.awaitingInstallPermission, ui.downloadedApk) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && ui.awaitingInstallPermission) {
                val apk = ui.downloadedApk
                val canInstall = runCatching { ctx.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
                if (apk != null && apk.isFile && canInstall) {
                    launchApkInstallerOrRequestPermission(ctx, apk, vm)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    ui.mandatoryUpdate?.let { info ->
        MandatoryUpdateScreen(
            info = info,
            state = ui,
            onUpdateNow = {
                vm.startUpdateDownload(
                    onApkReady = { apk -> launchApkInstallerOrRequestPermission(ctx, apk, vm) },
                    onBrowserFallback = { url -> openExternalUrl(ctx, url) { vm.tell(it) } },
                )
            },
            onAllowUnknownSources = { openUnknownSourcesSettings(ctx, vm) },
            onOpenReleaseNotes = { url -> openExternalUrl(ctx, url) { vm.tell(it) } },
        )
        return
    }

    val optional = ui.optionalUpdate
    when {
        optional != null -> {
            UpdateAvailableDialog(
                info = optional,
                state = ui,
                onDownload = {
                    vm.startUpdateDownload(
                        onApkReady = { apk -> launchApkInstallerOrRequestPermission(ctx, apk, vm) },
                        onBrowserFallback = { url -> openExternalUrl(ctx, url) { vm.tell(it) } },
                    )
                },
                onAllowUnknownSources = { openUnknownSourcesSettings(ctx, vm) },
                onOpenReleaseNotes = { url -> openExternalUrl(ctx, url) { vm.tell(it) } },
                onDismiss = { vm.dismissOptionalUpdate() },
            )
        }
        ui.upToDateNotice -> {
            InfoDialog(
                title = "Check update",
                message = "You're using the latest version.",
                tag = "update_up_to_date_dialog",
                onDismiss = { vm.dismissOptionalUpdate() },
            )
        }
        ui.checkError != null -> {
            InfoDialog(
                title = "Update check failed",
                message = ui.checkError,
                tag = "update_check_error_dialog",
                onDismiss = { vm.dismissOptionalUpdate() },
            )
        }
    }
}

@Composable
private fun InfoDialog(title: String, message: String, tag: String, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier
                .padding(horizontal = 32.dp)
                .widthIn(max = 460.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(Fc.Panel)
                .padding(24.dp)
                .testTag(tag),
        ) {
            Text(title, style = FcType.DialogTitle, color = Color.White)
            Spacer(Modifier.height(12.dp))
            Text(message, style = FcType.Body, color = Fc.Body)
            Spacer(Modifier.height(24.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                DialogButton("OK", onDismiss, filled = true)
            }
        }
    }
}

@Composable
private fun UpdateAvailableDialog(
    info: AppUpdateInfo,
    state: AppUpdateUiState,
    onDownload: () -> Unit,
    onAllowUnknownSources: () -> Unit,
    onOpenReleaseNotes: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier
                .padding(horizontal = 24.dp)
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(Fc.Panel)
                .padding(24.dp)
                .testTag("update_available_dialog"),
        ) {
            Text("Update available", style = FcType.DialogTitle, color = Color.White)
            Spacer(Modifier.height(4.dp))
            Text("Vydra ${info.latestVersionName}", style = FcType.Header, color = Fc.AccentLight)
            if (info.releaseDate.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text("Released ${info.releaseDate}", style = FcType.Caption, color = Fc.Detail)
            }

            if (info.changelog.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Fc.Raised)
                        .verticalScroll(rememberScrollState())
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (entry in info.changelog) {
                        Text("• $entry", style = FcType.BodySmall, color = Fc.Body)
                    }
                }
            }

            info.releaseNotesUrl?.let { notesUrl ->
                Spacer(Modifier.height(10.dp))
                Text(
                    "View release notes",
                    style = FcType.BodySmall.copy(textDecoration = TextDecoration.Underline),
                    color = Fc.AccentLight,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) { onOpenReleaseNotes(notesUrl) }
                        .padding(vertical = 4.dp),
                )
            }

            UpdateDownloadStatusSection(
                state = state,
                onAllowUnknownSources = onAllowUnknownSources,
            )

            Spacer(Modifier.height(20.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                DialogButton("Later", onDismiss, filled = false, enabled = !state.downloading)
                val actionLabel = when {
                    state.downloading -> "Downloading…"
                    state.awaitingInstallPermission -> "Allow install"
                    state.downloadedApk != null -> "Install update"
                    else -> "Download update"
                }
                DialogButton(
                    text = actionLabel,
                    onClick = if (state.awaitingInstallPermission) onAllowUnknownSources else onDownload,
                    filled = true,
                    enabled = !state.downloading,
                    tag = "update_download_button",
                )
            }
        }
    }
}

@Composable
private fun MandatoryUpdateScreen(
    info: AppUpdateInfo,
    state: AppUpdateUiState,
    onUpdateNow: () -> Unit,
    onAllowUnknownSources: () -> Unit,
    onOpenReleaseNotes: (String) -> Unit,
) {
    // Mandatory update cannot be bypassed with the system Back button.
    BackHandler(enabled = true) {}
    Column(
        Modifier
            .fillMaxSize()
            .background(Fc.Black)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(24.dp)
            .testTag("screen_mandatory_update"),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Spacer(Modifier.height(20.dp))
            Box(
                Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(Fc.Accent.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon(LucideIcons.Download.glyph(), Fc.AccentLight, size = 26.dp)
            }
            Spacer(Modifier.height(20.dp))
            Text("Update required", style = FcType.PanelTitle.copy(fontSize = 26.sp), color = Fc.Title)
            Spacer(Modifier.height(10.dp))
            Text(
                "Your version of Vydra is no longer supported.\n\nPlease update to ${info.latestVersionName} to continue using Vydra.",
                style = FcType.Body,
                color = Fc.Body,
            )

            if (info.changelog.isNotEmpty()) {
                Spacer(Modifier.height(20.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Fc.Layer1)
                        .border(1.dp, Fc.Hairline, RoundedCornerShape(16.dp))
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("What's new in ${info.latestVersionName}", style = FcType.Label, color = Fc.Title)
                    for (entry in info.changelog) {
                        Text("• $entry", style = FcType.BodySmall, color = Fc.Body)
                    }
                }
            }

            info.releaseNotesUrl?.let { notesUrl ->
                Spacer(Modifier.height(12.dp))
                Text(
                    "View release notes",
                    style = FcType.BodySmall.copy(textDecoration = TextDecoration.Underline),
                    color = Fc.AccentLight,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) { onOpenReleaseNotes(notesUrl) }
                        .padding(vertical = 4.dp),
                )
            }

            UpdateDownloadStatusSection(
                state = state,
                onAllowUnknownSources = onAllowUnknownSources,
            )
        }

        Spacer(Modifier.height(16.dp))
        val buttonLabel = when {
            state.downloading -> "Downloading update…"
            state.awaitingInstallPermission -> "Allow unknown app installs"
            state.downloadedApk != null -> "Install update"
            else -> "Update now"
        }
        PrimaryButton(
            text = buttonLabel,
            onClick = if (state.awaitingInstallPermission) onAllowUnknownSources else onUpdateNow,
            enabled = !state.downloading,
            tag = "mandatory_update_button",
        )
    }
}

@Composable
private fun UpdateDownloadStatusSection(
    state: AppUpdateUiState,
    onAllowUnknownSources: () -> Unit,
) {
    if (state.downloading) {
        Spacer(Modifier.height(16.dp))
        val progress = state.downloadProgress
        if (progress != null) {
            Text(
                "Downloading update… ${(progress * 100f).roundToInt()}%",
                style = FcType.BodySmall,
                color = Fc.Secondary,
            )
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { progress.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                color = Fc.Accent,
                trackColor = Fc.SliderOff,
            )
        } else {
            Text("Downloading update…", style = FcType.BodySmall, color = Fc.Secondary)
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                color = Fc.Accent,
                trackColor = Fc.SliderOff,
            )
        }
    }

    if (state.awaitingInstallPermission) {
        Spacer(Modifier.height(14.dp))
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Fc.Raised)
                .padding(12.dp),
        ) {
            Text(
                "Android requires permission to install app updates from Vydra. Allow Vydra in Settings, then return here to finish installing.",
                style = FcType.BodySmall,
                color = Fc.Body,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Open install settings",
                style = FcType.BodySmall.copy(fontWeight = FontWeight.Bold),
                color = Fc.AccentLight,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button, onClick = onAllowUnknownSources)
                    .padding(vertical = 4.dp),
            )
        }
    }

    state.browserFallbackUrl?.let {
        Spacer(Modifier.height(14.dp))
        Text(
            "Download page opened in your browser.",
            style = FcType.BodySmall,
            color = Fc.AccentLight,
        )
    }

    state.downloadError?.let { err ->
        Spacer(Modifier.height(14.dp))
        Text(
            err,
            style = FcType.BodySmall,
            color = Fc.Negative,
            modifier = Modifier.testTag("update_download_error"),
        )
    }
}
