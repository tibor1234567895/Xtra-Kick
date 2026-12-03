package com.xtrakick.app.service

import android.content.Context
import android.os.Build
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.xtrakick.app.repository.KickFollowActions
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit

@HiltWorker
class KickFollowWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    private val actions: KickFollowActions,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = if (actions.drain()) Result.success() else Result.retry()

    companion object {
        fun enqueue(context: Context): androidx.work.Operation {
            val request = OneTimeWorkRequestBuilder<KickFollowWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                request.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
            return WorkManager.getInstance(context).enqueueUniqueWork(
                "kick-follow-updates", ExistingWorkPolicy.APPEND_OR_REPLACE, request.build(),
            )
        }
    }
}
