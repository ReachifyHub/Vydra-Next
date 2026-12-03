package boostlyte.vydra.ui

import android.Manifest
import android.app.Application
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import boostlyte.vydra.VydraApplication
import boostlyte.vydra.cloud.AccountState
import boostlyte.vydra.cloud.AppUpdateInfo
import boostlyte.vydra.cloud.AppUpdateService
import boostlyte.vydra.cloud.SupabaseAuthResult
import boostlyte.vydra.cloud.SupabaseProfileResult
import boostlyte.vydra.cloud.SupabaseService
import boostlyte.vydra.cloud.UpdateCheckResult
import boostlyte.vydra.cloud.UpdateDownloadResult
import boostlyte.vydra.cloud.UpdateRequirement
import boostlyte.vydra.cloud.UserProfile
import boostlyte.vydra.core.ExportQuality
import boostlyte.vydra.core.ExportSettings
import boostlyte.vydra.core.frameSizeFor
import boostlyte.vydra.core.trimMemory
import boostlyte.vydra.engine.Engine
import boostlyte.vydra.engine.ProjectEntry
import boostlyte.vydra.engine.Projects
import boostlyte.vydra.engine.runSuspendCatching
import boostlyte.vydra.engine.userMessage
import boostlyte.vydra.ui.editor.EditorController
import boostlyte.vydra.ui.editor.EditorHost
import boostlyte.vydra.ui.editor.PickKind
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The screens. */
enum class Screen { Welcome, Home, Editor, Export, Settings, About, Licences }

/** How a new project starts. */
enum class NewProject { PhotoLibrary, Files, Folder, Blank, ExtractAudio }

/** A request for the activity: show a picker and hand back what was chosen. */
data class PickRequest(val kind: PickKind, val onPicked: (List<Uri>) -> Unit)

/** An export's progress. */
sealed interface ExportPhase {
    data object Settings : ExportPhase
    data class Running(val progress: Float) : ExportPhase
    data class Done(val uri: Uri, val path: String, val savedToGallery: Boolean = true) : ExportPhase
    data class Failed(val message: String) : ExportPhase
}

/** In-app update check and download state. */
data class AppUpdateUiState(
    val checking: Boolean = false,
    val mandatoryUpdate: AppUpdateInfo? = null,
    val optionalUpdate: AppUpdateInfo? = null,
    val upToDateNotice: Boolean = false,
    val lastCheckedUpToDate: Boolean = false,
    val checkError: String? = null,
    val downloading: Boolean = false,
    val downloadProgress: Float? = null,
    val downloadError: String? = null,
    val downloadedApk: File? = null,
    val downloadedForVersionCode: Long? = null,
    val browserFallbackUrl: String? = null,
    val awaitingInstallPermission: Boolean = false,
)

/**
 * All of the app's state: the screen, the projects on Home, the open editor and the export. The
 * activity drains the request channels (pickers, permissions, shares) and shows the messages.
 */
class AppViewModel(app: Application) : AndroidViewModel(app), EditorHost {
    var engine: Engine? by mutableStateOf(null)
        private set
    var engineProblem by mutableStateOf<String?>(null)
        private set
    val projects = Projects(app)
    val supabase = SupabaseService(app)
    private val onboardingPrefs = app.getSharedPreferences("vydra_onboarding", android.content.Context.MODE_PRIVATE)
    var accountState by mutableStateOf(buildInitialAccountState())
        private set

    var screen by mutableStateOf(
        run {
            val signedIn = supabase.currentSession() != null
            val seenWelcome = onboardingPrefs.getBoolean(KEY_WELCOME_COMPLETED, false)
            if (signedIn && !seenWelcome) {
                onboardingPrefs.edit().putBoolean(KEY_WELCOME_COMPLETED, true).apply()
            }
            if (!seenWelcome && !signedIn) Screen.Welcome else Screen.Home
        },
    )
        private set
    var projectList by mutableStateOf<List<ProjectEntry>>(emptyList())
        private set
    var editor by mutableStateOf<EditorController?>(null)
        private set
    var opening by mutableStateOf(false)
        private set

    // home dialogs
    var renaming by mutableStateOf<ProjectEntry?>(null)
    var deleting by mutableStateOf<ProjectEntry?>(null)

    // export
    var exportSettings by mutableStateOf(ExportSettings(1080u, 30u, ExportQuality.HIGH))
    var exportPhase by mutableStateOf<ExportPhase>(ExportPhase.Settings)
        private set
    var exportSheet by mutableStateOf(false)
    private var exportJob: Job? = null
    private var exportEngineJob: ULong? = null

    val messages = Channel<String>(Channel.BUFFERED)
    val pickRequests = Channel<PickRequest>(Channel.BUFFERED)
    val micRequests = Channel<() -> Unit>(Channel.BUFFERED)
    val storageRequests = Channel<() -> Unit>(Channel.BUFFERED)
    val shareRequests = Channel<Uri>(Channel.BUFFERED)
    private var askedLegacyStorage = false

    private val packageInfo = runCatching { app.packageManager.getPackageInfo(app.packageName, 0) }.getOrNull()
    val appVersion: String = packageInfo?.versionName ?: ""
    val appVersionCode: Long = packageInfo?.let { PackageInfoCompat.getLongVersionCode(it) } ?: 1L

    var updateUi by mutableStateOf(AppUpdateUiState())
        private set
    private var updateCheckJob: Job? = null
    private var updateDownloadJob: Job? = null
    private var lastUpdateCheckSuccessElapsedMs: Long = -1L

    init {
        viewModelScope.launch {
            getApplication<VydraApplication>().engine.await()
                .onSuccess { engine = it }
                .onFailure { engineProblem = it.userMessage }
            refreshProjects()
            if (supabase.currentSession() != null) {
                refreshAccountProfile(silent = true)
            }
            checkForUpdatesOnForeground()
        }
    }

    fun checkForUpdatesOnForeground() {
        if (updateUi.checking || updateUi.downloading || updateUi.mandatoryUpdate != null) return
        val now = android.os.SystemClock.elapsedRealtime()
        val stale = lastUpdateCheckSuccessElapsedMs < 0L || (now - lastUpdateCheckSuccessElapsedMs) >= 30L * 60_000L
        if (stale) {
            checkForUpdates(silent = true)
        }
    }

    fun checkForUpdates(silent: Boolean = false) {
        if (updateUi.checking || updateUi.downloading) return
        updateCheckJob?.cancel()
        updateUi = updateUi.copy(
            checking = true,
            checkError = null,
            upToDateNotice = false,
        )
        updateCheckJob = viewModelScope.launch {
            when (val res = AppUpdateService.checkForUpdate(appVersionCode)) {
                is UpdateCheckResult.Success -> {
                    lastUpdateCheckSuccessElapsedMs = android.os.SystemClock.elapsedRealtime()
                    when (res.requirement) {
                        UpdateRequirement.MANDATORY -> {
                            editor?.stop()
                            val keepApk = updateUi.downloadedApk?.takeIf {
                                updateUi.downloadedForVersionCode == res.info.latestVersionCode && it.isFile && it.length() > 0L
                            }
                            updateUi = updateUi.copy(
                                checking = false,
                                mandatoryUpdate = res.info,
                                optionalUpdate = null,
                                upToDateNotice = false,
                                lastCheckedUpToDate = false,
                                checkError = null,
                                downloadedApk = keepApk,
                                downloadedForVersionCode = if (keepApk != null) res.info.latestVersionCode else null,
                                downloadError = null,
                                awaitingInstallPermission = false,
                            )
                        }
                        UpdateRequirement.AVAILABLE -> {
                            val keepApk = updateUi.downloadedApk?.takeIf {
                                updateUi.downloadedForVersionCode == res.info.latestVersionCode && it.isFile && it.length() > 0L
                            }
                            updateUi = updateUi.copy(
                                checking = false,
                                optionalUpdate = if (!silent || updateUi.mandatoryUpdate == null) res.info else null,
                                upToDateNotice = false,
                                lastCheckedUpToDate = false,
                                checkError = null,
                                downloadedApk = keepApk,
                                downloadedForVersionCode = if (keepApk != null) res.info.latestVersionCode else null,
                                downloadError = null,
                                awaitingInstallPermission = false,
                            )
                        }
                        UpdateRequirement.UP_TO_DATE -> {
                            updateUi = updateUi.copy(
                                checking = false,
                                optionalUpdate = null,
                                upToDateNotice = !silent,
                                lastCheckedUpToDate = true,
                                checkError = null,
                            )
                        }
                    }
                }
                is UpdateCheckResult.Error -> {
                    updateUi = updateUi.copy(
                        checking = false,
                        checkError = if (silent) null else res.message,
                    )
                }
            }
        }
    }

    fun dismissOptionalUpdate() {
        if (updateUi.mandatoryUpdate != null) return
        updateDownloadJob?.cancel()
        updateUi = updateUi.copy(
            optionalUpdate = null,
            upToDateNotice = false,
            checkError = null,
            downloading = false,
            downloadProgress = null,
            downloadError = null,
            browserFallbackUrl = null,
            awaitingInstallPermission = false,
        )
    }

    fun startUpdateDownload(onApkReady: (File) -> Unit, onBrowserFallback: (String) -> Unit) {
        val info = updateUi.mandatoryUpdate ?: updateUi.optionalUpdate ?: return
        if (updateUi.downloading) return
        val existingApk = updateUi.downloadedApk
        if (existingApk != null &&
            updateUi.downloadedForVersionCode == info.latestVersionCode &&
            existingApk.isFile &&
            existingApk.length() > 0L
        ) {
            onApkReady(existingApk)
            return
        }
        val updatesDir = File(getApplication<Application>().cacheDir, "updates")
        updateUi = updateUi.copy(
            downloading = true,
            downloadProgress = null,
            downloadError = null,
            downloadedApk = null,
            downloadedForVersionCode = null,
            browserFallbackUrl = null,
            awaitingInstallPermission = false,
        )
        updateDownloadJob = viewModelScope.launch {
            when (
                val res = AppUpdateService.downloadUpdatePackage(
                    apkUrl = info.apkUrl,
                    targetDir = updatesDir,
                    onProgress = { progress ->
                        updateUi = updateUi.copy(downloadProgress = progress)
                    },
                )
            ) {
                is UpdateDownloadResult.ApkReady -> {
                    updateUi = updateUi.copy(
                        downloading = false,
                        downloadProgress = 1f,
                        downloadedApk = res.file,
                        downloadedForVersionCode = info.latestVersionCode,
                        downloadError = null,
                    )
                    onApkReady(res.file)
                }
                is UpdateDownloadResult.BrowserFallback -> {
                    updateUi = updateUi.copy(
                        downloading = false,
                        downloadProgress = null,
                        browserFallbackUrl = res.url,
                        downloadError = null,
                    )
                    onBrowserFallback(res.url)
                }
                is UpdateDownloadResult.Error -> {
                    updateUi = updateUi.copy(
                        downloading = false,
                        downloadProgress = null,
                        downloadError = res.message,
                    )
                }
            }
        }
    }

    fun setAwaitingInstallPermission(waiting: Boolean, errorMessage: String? = null) {
        updateUi = updateUi.copy(
            awaitingInstallPermission = waiting,
            downloadError = errorMessage ?: updateUi.downloadError,
        )
    }

    fun refreshProjects() {
        viewModelScope.launch { projectList = withContext(Dispatchers.IO) { projects.list() } }
    }

    fun markWelcomeCompleted() {
        if (!onboardingPrefs.getBoolean(KEY_WELCOME_COMPLETED, false)) {
            onboardingPrefs.edit().putBoolean(KEY_WELCOME_COMPLETED, true).apply()
        }
    }

    fun dismissWelcome() {
        markWelcomeCompleted()
        clearAccountStatus()
        screen = Screen.Home
    }

    private fun buildInitialAccountState(): AccountState {
        val cfg = supabase.configStatus()
        return AccountState(
            configured = cfg.isConfigured,
            profile = supabase.currentProfile(),
            ttsCreditsRemaining = supabase.currentTtsCreditsRemaining(),
            autoAssembleCreditsRemaining = supabase.currentAutoAssembleCreditsRemaining(),
        )
    }

    fun clearAccountStatus() {
        accountState = accountState.copy(statusMessage = null, isError = false)
    }

    fun refreshAccountProfile(silent: Boolean = false) {
        if (accountState.busy && !silent) return
        if (supabase.currentSession() == null) {
            accountState = buildInitialAccountState()
            return
        }
        if (!silent) {
            accountState = accountState.copy(busy = true, statusMessage = "Refreshing profile…", isError = false)
        }
        viewModelScope.launch {
            when (val res = supabase.fetchProfile()) {
                is SupabaseProfileResult.Loaded -> {
                    accountState = accountState.copy(
                        busy = false,
                        profile = res.profile,
                        ttsCreditsRemaining = res.ttsCreditsRemaining ?: accountState.ttsCreditsRemaining,
                        autoAssembleCreditsRemaining = res.autoAssembleCreditsRemaining ?: accountState.autoAssembleCreditsRemaining,
                        statusMessage = if (silent) accountState.statusMessage else "Profile updated.",
                        isError = if (silent) accountState.isError else false,
                    )
                }
                is SupabaseProfileResult.AuthRequired -> {
                    accountState = accountState.copy(
                        busy = false,
                        profile = null,
                        ttsCreditsRemaining = null,
                        autoAssembleCreditsRemaining = null,
                        statusMessage = if (silent) null else res.message,
                        isError = !silent,
                    )
                }
                is SupabaseProfileResult.Error -> {
                    accountState = accountState.copy(
                        busy = false,
                        statusMessage = if (silent) accountState.statusMessage else res.message,
                        isError = if (silent) accountState.isError else true,
                    )
                }
            }
        }
    }

    fun signInAccount(email: String, password: String) {
        if (accountState.busy) return
        accountState = accountState.copy(busy = true, statusMessage = "Signing in…", isError = false)
        viewModelScope.launch {
            when (val res = supabase.signIn(email, password)) {
                is SupabaseAuthResult.SignedIn -> {
                    markWelcomeCompleted()
                    accountState = accountState.copy(
                        busy = false,
                        profile = res.session.profile,
                        ttsCreditsRemaining = supabase.currentTtsCreditsRemaining(),
                        autoAssembleCreditsRemaining = supabase.currentAutoAssembleCreditsRemaining(),
                        statusMessage = "Welcome back, ${res.session.profile.effectiveName}!",
                        isError = false,
                    )
                    tell("Signed in as ${res.session.profile.email}")
                    if (screen == Screen.Welcome) screen = Screen.Home
                    refreshAccountProfile(silent = true)
                }
                is SupabaseAuthResult.ConfirmationPending -> {
                    accountState = accountState.copy(busy = false, statusMessage = res.message, isError = false)
                }
                is SupabaseAuthResult.Error -> {
                    accountState = accountState.copy(busy = false, statusMessage = res.message, isError = true)
                }
            }
        }
    }

    fun signUpAccount(email: String, password: String, displayName: String) {
        if (accountState.busy) return
        accountState = accountState.copy(busy = true, statusMessage = "Creating account…", isError = false)
        viewModelScope.launch {
            when (val res = supabase.signUp(email, password, displayName)) {
                is SupabaseAuthResult.SignedIn -> {
                    markWelcomeCompleted()
                    accountState = accountState.copy(
                        busy = false,
                        profile = res.session.profile,
                        ttsCreditsRemaining = supabase.currentTtsCreditsRemaining(),
                        autoAssembleCreditsRemaining = supabase.currentAutoAssembleCreditsRemaining(),
                        statusMessage = "Account created! Welcome, ${res.session.profile.effectiveName}.",
                        isError = false,
                    )
                    tell("Account created")
                    if (screen == Screen.Welcome) screen = Screen.Home
                    refreshAccountProfile(silent = true)
                }
                is SupabaseAuthResult.ConfirmationPending -> {
                    accountState = accountState.copy(busy = false, statusMessage = res.message, isError = false)
                }
                is SupabaseAuthResult.Error -> {
                    accountState = accountState.copy(busy = false, statusMessage = res.message, isError = true)
                }
            }
        }
    }

    fun updateProfileDisplayName(newName: String) {
        if (accountState.busy) return
        accountState = accountState.copy(busy = true, statusMessage = "Saving profile…", isError = false)
        viewModelScope.launch {
            when (val res = supabase.updateDisplayName(newName)) {
                is SupabaseProfileResult.Loaded -> {
                    accountState = accountState.copy(
                        busy = false,
                        profile = res.profile,
                        ttsCreditsRemaining = res.ttsCreditsRemaining ?: accountState.ttsCreditsRemaining,
                        autoAssembleCreditsRemaining = res.autoAssembleCreditsRemaining ?: accountState.autoAssembleCreditsRemaining,
                        statusMessage = "Display name updated.",
                        isError = false,
                    )
                    tell("Profile saved")
                }
                is SupabaseProfileResult.AuthRequired -> {
                    accountState = accountState.copy(
                        busy = false,
                        profile = null,
                        ttsCreditsRemaining = null,
                        autoAssembleCreditsRemaining = null,
                        statusMessage = res.message,
                        isError = true,
                    )
                }
                is SupabaseProfileResult.Error -> {
                    accountState = accountState.copy(busy = false, statusMessage = res.message, isError = true)
                }
            }
        }
    }

    fun signOutAccount() {
        if (accountState.busy) return
        viewModelScope.launch {
            supabase.signOut()
            accountState = accountState.copy(
                busy = false,
                profile = null,
                ttsCreditsRemaining = null,
                autoAssembleCreditsRemaining = null,
                statusMessage = "Signed out.",
                isError = false,
            )
            tell("Signed out")
        }
    }

    // ---- EditorHost ----

    override fun tell(message: String) {
        messages.trySend(message)
    }

    override fun pick(kind: PickKind, onPicked: (List<Uri>) -> Unit) {
        pickRequests.trySend(PickRequest(kind, onPicked))
    }

    override fun close() = closeEditor()

    override fun export() {
        exportPhase = ExportPhase.Settings
        val t = editor?.timeline
        val short = t?.let { minOf(it.width, it.height).toInt() } ?: 1080
        exportSettings = ExportSettings(if (short == 720 || short == 1080 || short == 2160) short.toUInt() else 1080u, 30u, ExportQuality.HIGH)
        screen = Screen.Export
    }

    override fun requestMicrophone(onGranted: () -> Unit) {
        micRequests.trySend(onGranted)
    }

    override val supabaseService: SupabaseService
        get() = supabase

    override val accountProfile: UserProfile?
        get() = accountState.profile

    // ---- navigation ----

    fun show(s: Screen) {
        if (s != Screen.Welcome) markWelcomeCompleted()
        screen = s
    }

    fun back() {
        screen = when (screen) {
            Screen.Welcome -> Screen.Home
            Screen.About -> Screen.Settings
            Screen.Licences -> Screen.About
            Screen.Settings -> Screen.Home
            Screen.Export -> if (editor != null) Screen.Editor else Screen.Home
            else -> Screen.Home
        }
    }

    // ---- projects ----

    /** Start a project the way a Home tile (or the + button) says. */
    fun newProject(how: NewProject) {
        val e = engine ?: return tell(engineProblem ?: "The editor is still starting.")
        when (how) {
            NewProject.Blank -> viewModelScope.launch {
                val (w, h) = 1080 to 1920
                val p = withContext(Dispatchers.IO) { projects.create(projects.todaysName(), w, h) }
                open(e, p, fresh = true)
            }
            NewProject.PhotoLibrary, NewProject.Files, NewProject.Folder -> {
                val pickKind = when (how) {
                    NewProject.PhotoLibrary -> PickKind.PhotosAndVideos
                    NewProject.Files -> PickKind.FilesVisual
                    NewProject.Folder -> PickKind.FolderVisual
                    else -> PickKind.PhotosAndVideos
                }
                pick(pickKind) { uris ->
                    if (uris.isEmpty()) return@pick
                    viewModelScope.launch {
                        val (w, h) = withContext(Dispatchers.IO) { frameFor(uris.first()) }
                        val p = withContext(Dispatchers.IO) { projects.create(projects.todaysName(), w, h) }
                        open(e, p, fresh = true)
                        editor?.importAndAdd(uris, audio = false, first = true)
                    }
                }
            }
            NewProject.ExtractAudio -> pick(PickKind.ExtractAudioVideo) { uris ->
                val u = uris.firstOrNull() ?: return@pick
                viewModelScope.launch {
                    val p = withContext(Dispatchers.IO) { projects.create(projects.todaysName(), 1080, 1920) }
                    open(e, p, fresh = true)
                    editor?.importAndAdd(listOf(u), audio = true, first = true)
                }
            }
        }
    }

    /**
     * The frame for a project made from [uri]: the standard 1080-based size nearest the media's
     * shape (9:16, 2:3, 3:4, 4:5, 1:1, 5:4, 4:3, 16:9).
     */
    private fun frameFor(uri: Uri): Pair<Int, Int> {
        val ctx = getApplication<Application>()
        var w = 0
        var h = 0
        val type = ctx.contentResolver.getType(uri).orEmpty()
        runCatching {
            if (type.startsWith("image/")) {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
                w = o.outWidth
                h = o.outHeight
                // pictures turned by their orientation tag swap sides
                ctx.contentResolver.openInputStream(uri)?.use {
                    val rot = androidx.exifinterface.media.ExifInterface(it).rotationDegrees
                    if (rot == 90 || rot == 270) w = h.also { h = w }
                }
            } else {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(ctx, uri)
                    w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    if (rot == 90 || rot == 270) w = h.also { h = w }
                } finally {
                    runCatching { r.release() }
                }
            }
        }
        if (w <= 0 || h <= 0) return 1080 to 1920
        val shapes = listOf(9 to 16, 2 to 3, 3 to 4, 4 to 5, 1 to 1, 5 to 4, 4 to 3, 16 to 9)
        val ratio = w.toDouble() / h
        val (n, d) = shapes.minBy { (a, b) -> kotlin.math.abs(kotlin.math.ln(ratio / (a.toDouble() / b))) }
        val size = frameSizeFor(n.toUInt(), d.toUInt())
        return size[0].toInt() to size[1].toInt()
    }

    fun openProject(p: ProjectEntry) {
        val e = engine ?: return tell(engineProblem ?: "The editor is still starting.")
        viewModelScope.launch { open(e, p, fresh = false) }
    }

    private suspend fun open(e: Engine, p: ProjectEntry, fresh: Boolean) {
        markWelcomeCompleted()
        opening = true
        try {
            val entry = withContext(Dispatchers.IO) { projects.touch(p) }
            val ed = EditorController(e, entry, projects, viewModelScope, this)
            ed.load(fresh)
            editor = ed
            screen = Screen.Editor
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Exception) {
            tell(ex.userMessage)
        } finally {
            opening = false
        }
        refreshProjects()
    }

    fun closeEditor() {
        val ed = editor ?: run { screen = Screen.Home; return }
        screen = Screen.Home
        viewModelScope.launch {
            ed.close()
            editor = null
            refreshProjects()
        }
    }

    fun rename(p: ProjectEntry, name: String) {
        renaming = null
        viewModelScope.launch {
            withContext(Dispatchers.IO) { projects.rename(p, name) }
            refreshProjects()
        }
    }

    fun duplicate(p: ProjectEntry) {
        viewModelScope.launch {
            runSuspendCatching { withContext(Dispatchers.IO) { projects.duplicate(p) } }.onFailure { tell(it.userMessage) }
            refreshProjects()
        }
    }

    fun delete(p: ProjectEntry) {
        deleting = null
        viewModelScope.launch {
            withContext(Dispatchers.IO) { projects.delete(p) }
            refreshProjects()
        }
    }

    // ---- export ----

    fun exportPlan() = runCatching { editor?.engine?.session?.exportPlan(exportSettings) }.getOrNull()

    fun startExport() {
        val ctx = getApplication<Application>()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            !askedLegacyStorage &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            storageRequests.trySend {
                askedLegacyStorage = true
                runExport()
            }
            return
        }
        runExport()
    }

    private fun runExport() {
        val ed = editor ?: return
        val plan = exportPlan()
        val ctx = getApplication<Application>()
        val dir = File(ctx.cacheDir, "export").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        if (plan != null && dir.usableSpace < plan.estimatedBytes.toLong() * 3 / 2 + 50L * 1024 * 1024) {
            tell("There isn't enough space on the phone for this video. Free some space or lower the resolution or quality.")
            return
        }
        // the project's name, with only the characters a file name can't hold replaced
        val name = ed.project.name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().take(100).ifBlank { "Vydra" }
        val out = File(dir, "$name.mp4")
        exportPhase = ExportPhase.Running(0f)
        exportJob = viewModelScope.launch {
            try {
                ed.save()
                val job = ed.engine.command { startExport(out.absolutePath, exportSettings) }
                exportEngineJob = job
                while (isActive) {
                    val st = ed.engine.command { exportStatus(job) }
                    if (st.finished) {
                        if (st.error != null) {
                            out.delete()
                            exportPhase = if (st.error == "cancelled") ExportPhase.Settings else ExportPhase.Failed(st.error ?: "The export failed.")
                        } else {
                            val (uri, savedToGallery) = withContext(Dispatchers.IO) { saveToMovies(out, name) }
                            exportPhase = ExportPhase.Done(uri, out.absolutePath, savedToGallery)
                        }
                        break
                    }
                    // keep the last stretch for saving to the gallery
                    exportPhase = ExportPhase.Running((st.progress * 0.95).toFloat())
                    delay(250)
                }
            } catch (ce: CancellationException) {
                out.delete()
                throw ce
            } catch (e: Exception) {
                out.delete()
                exportPhase = ExportPhase.Failed(e.userMessage)
            } finally {
                exportEngineJob = null
                // the export's frame buffers are kept for another export; give them back now
                viewModelScope.launch(Dispatchers.IO) { runCatching { trimMemory() } }
            }
        }
    }

    fun cancelExport() {
        val ed = editor
        val job = exportEngineJob
        if (ed != null && job != null) viewModelScope.launch { runCatching { ed.engine.command { cancelExport(job) } } }
        exportJob?.cancel()
        exportPhase = ExportPhase.Settings
        editor?.scheduleProxies()
    }

    /** Copy the finished video into the phone's Movies folder; returns its address and whether it is in public Movies. */
    private fun saveToMovies(file: File, name: String): Pair<Uri, Boolean> {
        val ctx = getApplication<Application>()
        val resolver = ctx.contentResolver
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val hasWrite = ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            if (hasWrite) {
                @Suppress("DEPRECATION")
                val publicMovies = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES).apply { mkdirs() }
                val dest = Projects.uniqueFile(publicMovies, "$name.mp4")
                file.inputStream().use { input -> dest.outputStream().use { output -> input.copyTo(output) } }
                val nowSec = System.currentTimeMillis() / 1000L
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.TITLE, name)
                    put(MediaStore.Video.Media.DISPLAY_NAME, dest.name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    @Suppress("DEPRECATION")
                    put(MediaStore.Video.Media.DATA, dest.absolutePath)
                    put(MediaStore.Video.Media.SIZE, dest.length())
                    put(MediaStore.Video.Media.DATE_ADDED, nowSec)
                    put(MediaStore.Video.Media.DATE_MODIFIED, nowSec)
                }
                val mediaUri = runCatching { resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) }.getOrNull()
                MediaScannerConnection.scanFile(ctx, arrayOf(dest.absolutePath), arrayOf("video/mp4"), null)
                val shareUri = mediaUri ?: FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", dest)
                return shareUri to true
            }
            val moviesDir = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES)?.apply { mkdirs() } ?: file.parentFile!!
            val dest = Projects.uniqueFile(moviesDir, "$name.mp4")
            file.inputStream().use { input -> dest.outputStream().use { output -> input.copyTo(output) } }
            return FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", dest) to false
        }
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: throw java.io.IOException("The video couldn't be saved to the phone.")
        try {
            resolver.openOutputStream(uri)?.use { o -> file.inputStream().use { it.copyTo(o) } } ?: throw java.io.IOException("The video couldn't be saved to the phone.")
            resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri to true
    }

    /** Files another app opened or shared with Vydra: into the open project, else a new one. */
    fun openShared(uris: List<Uri>) {
        val ed = editor
        if (ed != null && screen == Screen.Editor) {
            ed.importAndAdd(uris, audio = false)
            return
        }
        viewModelScope.launch {
            val e = getApplication<VydraApplication>().engine.await().getOrNull() ?: return@launch tell(engineProblem ?: "The editor couldn't start.")
            val (w, h) = withContext(Dispatchers.IO) { frameFor(uris.first()) }
            val p = withContext(Dispatchers.IO) { projects.create(projects.todaysName(), w, h) }
            open(e, p, fresh = true)
            editor?.importAndAdd(uris, audio = false, first = true)
        }
    }

    fun share(uri: Uri) {
        shareRequests.trySend(uri)
    }

    fun finishExport() {
        exportPhase = ExportPhase.Settings
        screen = if (editor != null) Screen.Editor else Screen.Home
        editor?.scheduleProxies()
    }

    companion object {
        private const val KEY_WELCOME_COMPLETED = "welcome_completed"
    }
}
