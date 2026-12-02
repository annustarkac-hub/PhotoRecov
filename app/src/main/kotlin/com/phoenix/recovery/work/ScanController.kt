package com.phoenix.recovery.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.phoenix.recovery.data.PhoenixDatabase
import com.phoenix.recovery.data.ScanSession
import com.phoenix.recovery.data.ScanType
import com.phoenix.recovery.data.SessionStatus

/** Start / pause / resume / cancel of scan sessions. */
class ScanController(private val context: Context, private val db: PhoenixDatabase) {
    private fun workName(id: Long) = "scan-$id"

    suspend fun start(type: ScanType, sourceUri: String? = null, sourceLabel: String = ""): Long {
        val id = db.sessions().insert(
            ScanSession(
                type = type, status = SessionStatus.QUEUED, title = type.title, sourceUri = sourceUri,
                sourceLabel = sourceLabel, startedAt = System.currentTimeMillis(),
            ),
        )
        enqueue(id, type)
        return id
    }

    private fun enqueue(id: Long, type: ScanType) {
        val heavy = type == ScanType.IMAGE || type == ScanType.DEEP
        val req = OneTimeWorkRequestBuilder<ScanWorker>()
            .setInputData(workDataOf(ScanWorker.KEY_SESSION to id))
            .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(heavy).build())
            .apply { if (!heavy) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }
            .addTag("scan")
            .addTag("session-$id")
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(workName(id), ExistingWorkPolicy.KEEP, req)
    }

    suspend fun pause(id: Long) {
        db.sessions().setStatus(id, SessionStatus.PAUSE_REQUESTED, "Pausing…")
        WorkManager.getInstance(context).cancelUniqueWork(workName(id))
    }

    suspend fun resume(id: Long) {
        val s = db.sessions().get(id) ?: return
        db.sessions().setStatus(id, SessionStatus.QUEUED, "")
        enqueue(id, s.type)
    }

    suspend fun cancel(id: Long) {
        db.sessions().setStatus(id, SessionStatus.CANCELLED, "Cancelled")
        WorkManager.getInstance(context).cancelUniqueWork(workName(id))
    }

    suspend fun delete(id: Long) {
        WorkManager.getInstance(context).cancelUniqueWork(workName(id))
        db.sessions().delete(id)
    }
}
