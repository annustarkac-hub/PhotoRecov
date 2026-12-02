package com.phoenix.recovery.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.phoenix.recovery.PhoenixApp
import com.phoenix.recovery.R
import com.phoenix.recovery.data.SessionStatus
import com.phoenix.recovery.device.ResourceGovernor
import com.phoenix.recovery.scan.GovernorPause
import com.phoenix.recovery.scan.ScanContext
import com.phoenix.recovery.scan.ScanPipeline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Runs one scan session as a foreground data-sync job. Pause = stop the job and keep the resume
 * point (phase index + carve checkpoint); Resume = enqueue again with the same session id.
 */
class ScanWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    private val graph = (ctx.applicationContext as PhoenixApp).graph

    override suspend fun doWork(): Result {
        val id = inputData.getLong(KEY_SESSION, -1)
        val dao = graph.db.sessions()
        var session = dao.get(id) ?: return Result.failure()
        runCatching { setForeground(foregroundInfo(session.title, "Starting…", 0)) }
        session = session.copy(status = SessionStatus.RUNNING, message = "")
        dao.update(session)
        val ctx = ScanContext(applicationContext, graph, session, ResourceGovernor(applicationContext))
        ctx.checkpoint = session.checkpoint
        val phases = ScanPipeline.phases(session.type)
        var outcome = SessionStatus.COMPLETED
        var message = ""
        try {
            for (i in session.phaseIndex until phases.size) {
                ctx.phase = phases[i].name
                ctx.publish()
                runCatching { setForeground(foregroundInfo(session.title, phases[i].name, 0)) }
                phases[i].run(ctx)
                ctx.publish()
                dao.phaseDone(id, i + 1)
                ctx.session = dao.get(id) ?: ctx.session
                ctx.checkpoint = 0
            }
        } catch (e: GovernorPause) {
            outcome = SessionStatus.PAUSED
            message = e.reason
        } catch (e: CancellationException) {
            val now = withContext(NonCancellable) { dao.get(id) }
            outcome = if (now?.status == SessionStatus.PAUSE_REQUESTED) SessionStatus.PAUSED else SessionStatus.CANCELLED
            message = if (outcome == SessionStatus.PAUSED) "Paused" else "Cancelled"
        } catch (e: Throwable) {
            outcome = SessionStatus.FAILED
            message = e.message ?: e.javaClass.simpleName
        } finally {
            withContext(NonCancellable) {
                runCatching { ctx.publish() }
                val s = dao.get(id)
                if (s != null) {
                    dao.update(
                        s.copy(
                            status = outcome,
                            message = message,
                            finishedAt = if (outcome == SessionStatus.COMPLETED || outcome == SessionStatus.FAILED || outcome == SessionStatus.CANCELLED) System.currentTimeMillis() else null,
                            error = if (outcome == SessionStatus.FAILED) message else null,
                        ),
                    )
                }
            }
        }
        return if (outcome == SessionStatus.FAILED) Result.failure() else Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo("Phoenix Recovery", "Scanning…", 0)

    private fun foregroundInfo(title: String, text: String, progress: Int): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, applicationContext.getString(R.string.notif_channel_scans), NotificationManager.IMPORTANCE_LOW).apply {
                    description = applicationContext.getString(R.string.notif_channel_scans_desc)
                },
            )
        }
        val n = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, progress == 0)
            .build()
        val nid = 1000 + (inputData.getLong(KEY_SESSION, 0) % 1000).toInt()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(nid, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(nid, n)
    }

    companion object {
        const val KEY_SESSION = "session"
        const val CHANNEL = "scans"
    }
}
