package boostlyte.vydra

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import boostlyte.vydra.ui.AppRoot
import boostlyte.vydra.ui.AppViewModel
import boostlyte.vydra.ui.NewProject
import boostlyte.vydra.ui.PickRequest
import boostlyte.vydra.ui.Screen
import boostlyte.vydra.ui.VydraTheme
import boostlyte.vydra.ui.editor.PickKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()
    private var pending: PickRequest? = null
    private var micGranted: (() -> Unit)? = null
    private var storageResult: (() -> Unit)? = null

    private val pickVisual = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(100)) { deliver(it) }
    private val pickOneVisual = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { deliver(listOfNotNull(it)) }
    private val openDocuments = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { deliver(it) }
    private val openDocumentTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { deliverFolder(it) }
    private val mic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val run = micGranted
        micGranted = null
        if (ok) run?.invoke() else vm.tell("Vydra needs the microphone to record a voice-over. You can allow it in Settings.")
    }
    private val writeStorage = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val run = storageResult
        storageResult = null
        if (!ok) vm.tell("Storage permission wasn't allowed — tap Share after export to save your video.")
        run?.invoke()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // always dark: light bar icons, the screens paint their own bands
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        setContent { VydraTheme { AppRoot(vm) } }
        lifecycleScope.launch { for (r in vm.pickRequests) launchPicker(r) }
        lifecycleScope.launch { for (r in vm.micRequests) askMicrophone(r) }
        lifecycleScope.launch { for (r in vm.storageRequests) askLegacyStorage(r) }
        lifecycleScope.launch {
            for (uri in vm.shareRequests) {
                val send = Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                launchSafely { startActivity(Intent.createChooser(send, null)) }
            }
        }
        if (savedInstanceState == null) handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onStart() {
        super.onStart()
        vm.checkForUpdatesOnForeground()
    }

    override fun onStop() {
        super.onStop()
        vm.editor?.stop()
        vm.editor?.let { ed -> lifecycleScope.launch { ed.save() } }
    }

    private fun launchSafely(block: () -> Unit) {
        try {
            block()
        } catch (_: ActivityNotFoundException) {
            vm.tell("No app on this phone can do that.")
        } catch (_: SecurityException) {
            vm.tell("Vydra isn't allowed to do that.")
        }
    }

    private fun launchPicker(r: PickRequest) {
        pending = r
        launchSafely {
            when (r.kind) {
                PickKind.PhotosAndVideos -> pickVisual.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                PickKind.ReplaceVisual -> pickOneVisual.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                PickKind.ExtractAudioVideo -> pickOneVisual.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                PickKind.FilesVisual -> openDocuments.launch(
                    arrayOf(
                        "image/*",
                        "video/*",
                        "video/x-matroska",
                        "video/avi",
                        "video/x-msvideo",
                        "video/mp2t",
                        "video/quicktime",
                        "video/webm",
                        "video/x-flv",
                        "video/x-ms-wmv",
                        "video/3gpp2",
                        "application/ogg",
                    )
                )
                PickKind.FolderVisual -> openDocumentTree.launch(null)
                PickKind.FilesAudio -> openDocuments.launch(
                    arrayOf(
                        "audio/*",
                        "application/ogg",
                        "audio/flac",
                        "audio/x-flac",
                        "audio/wav",
                        "audio/x-wav",
                        "audio/aac",
                        "audio/mp4",
                        "audio/x-m4a",
                        "audio/opus",
                        "audio/amr",
                        "audio/amr-wb",
                        "audio/x-ms-wma",
                        "audio/aiff",
                        "audio/x-aiff",
                        "audio/ac3",
                    )
                )
            }
        }
    }

    private fun deliverFolder(treeUri: Uri?) {
        if (treeUri == null) {
            deliver(emptyList())
            return
        }
        lifecycleScope.launch {
            val uris = withContext(Dispatchers.IO) {
                runCatching { vm.projects.listVisualFolderUris(treeUri) }.getOrDefault(emptyList())
            }
            if (uris.isEmpty()) vm.tell("No images or videos were found in that folder.")
            deliver(uris)
        }
    }

    private fun deliver(uris: List<Uri>) {
        val r = pending ?: return
        pending = null
        r.onPicked(uris)
    }

    private fun askMicrophone(onGranted: () -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            onGranted()
            return
        }
        micGranted = onGranted
        mic.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun askLegacyStorage(onReady: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        ) {
            onReady()
            return
        }
        storageResult = onReady
        writeStorage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    /** Videos and pictures other apps open with or share to Vydra: a new project from them. */
    private fun handle(intent: Intent?) {
        val uris: List<Uri> = when (intent?.action) {
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> emptyList()
        }
        if (uris.isEmpty()) return
        vm.openShared(uris)
    }

    @Suppress("unused")
    private fun home() = vm.show(Screen.Home)

    @Suppress("unused")
    private val unused = NewProject.Blank
}
