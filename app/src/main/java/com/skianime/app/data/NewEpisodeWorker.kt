package com.skianime.app.data

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.skianime.app.SkianimeApp

class NewEpisodeWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? SkianimeApp ?: return Result.success()
        return runCatching { app.container.notifier.check() }
            .fold(onSuccess = { Result.success() }, onFailure = { Result.success() })
    }
}
