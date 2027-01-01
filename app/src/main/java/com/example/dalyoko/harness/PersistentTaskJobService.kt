package com.example.dalyoko.harness

import android.app.job.JobParameters
import android.app.job.JobService
import com.example.dalyoko.DalyokoApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class PersistentTaskJobService : JobService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runs = JobServiceRunRegistry()

    override fun onStartJob(params: JobParameters): Boolean {
        return runs.start(serviceScope, params.jobId, { jobFinished(params, false) }) {
            val container = (applicationContext as? DalyokoApplication)?.container
            if (container != null) {
                BackgroundWakeCheck.run(applicationContext, container)
            }
        }
    }

    override fun onStopJob(params: JobParameters): Boolean {
        return runs.stop(params.jobId)
    }

    override fun onDestroy() {
        runs.destroy(serviceScope)
        super.onDestroy()
    }
}
