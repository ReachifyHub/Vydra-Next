package boostlyte.vydra

import android.app.Application
import android.content.ComponentCallbacks2
import boostlyte.vydra.core.MobileSession
import boostlyte.vydra.core.SpeechRuntime
import boostlyte.vydra.core.initLogging
import boostlyte.vydra.core.trimMemory
import boostlyte.vydra.engine.Engine
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

class VydraApplication : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The engine, loaded once per process on a background thread and shared by the screens. */
    val engine: Deferred<Result<Engine>> by lazy {
        scope.async {
            runCatching {
                val data = File(filesDir, "engine").apply { mkdirs() }
                SpeechRuntime.appContext = applicationContext
                initLogging()
                val session = MobileSession()
                session.start(data.absolutePath)
                engineLoaded = true
                Engine(session)
            }
        }
    }

    @Volatile
    private var engineLoaded = false

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            // the engine's caches refill as they are needed
            if (engineLoaded) scope.launch { runCatching { trimMemory() } }
            System.gc()
        }
    }
}
