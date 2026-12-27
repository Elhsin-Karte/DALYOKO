package com.example.dalyoko.harness

import android.app.job.JobParameters
import android.app.job.JobService
import com.example.dalyoko.DalyokoApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class PersistentTaskJobService : JobService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters): Boolean {
        serviceScope.launch {
            try {
                val container = (applicationContext as? DalyokoApplication)?.container
                if (container != null) {
                    BackgroundWakeCheck.run(applicationContext, container)
                }
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
