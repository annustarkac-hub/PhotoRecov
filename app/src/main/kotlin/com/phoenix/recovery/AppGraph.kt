package com.phoenix.recovery

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import com.phoenix.recovery.data.PhoenixDatabase
import com.phoenix.recovery.preview.PreviewCache
import com.phoenix.recovery.restore.RestoreManager
import com.phoenix.recovery.work.ScanController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Manual dependency graph (small app; no DI framework needed). */
class AppGraph(val app: Application) {
    val db: PhoenixDatabase by lazy { PhoenixDatabase.create(app) }
    val scans: ScanController by lazy { ScanController(app, db) }
    val restore: RestoreManager by lazy { RestoreManager(app, db) }
    val previews: PreviewCache by lazy { PreviewCache(app) }
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
}

class PhoenixApp : Application(), ImageLoaderFactory {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        // Sessions left RUNNING by a killed process (and not queued in WorkManager) become resumable.
        graph.appScope.launch {
            val running = androidx.work.WorkManager.getInstance(this@PhoenixApp)
                .getWorkInfosByTag("scan").get()
                .filter { !it.state.isFinished }
                .mapNotNull { w -> w.tags.firstNotNullOfOrNull { t -> t.takeIf { it.startsWith("session-") }?.removePrefix("session-")?.toLongOrNull() } }
            graph.db.sessions().markInterrupted(running.ifEmpty { listOf(-1L) })
        }
    }

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .components { add(VideoFrameDecoder.Factory()) }
        .crossfade(true)
        .build()
}
