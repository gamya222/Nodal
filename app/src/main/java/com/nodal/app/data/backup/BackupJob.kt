package com.nodal.app.data.backup

import android.app.job.JobParameters
import android.app.job.JobService
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@AndroidEntryPoint
internal class BackupJob : JobService() {
    @Inject lateinit var automation: BackupAutomation
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (running?.isActive == true) return false
        running = CoroutineScope(Dispatchers.Main).launch {
            try {
                automation.runScheduled()
                jobFinished(params, false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        running = null
        return false
    }

    override fun onDestroy() {
        running?.cancel()
        super.onDestroy()
    }
}
