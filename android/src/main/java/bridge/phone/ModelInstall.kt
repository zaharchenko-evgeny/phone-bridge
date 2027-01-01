package bridge.phone

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Installs Laya by itself, only on an unmetered network such as Wi-Fi. Android may stop the job at any time;
 * the download then goes on from the same place later. The owner can turn it off in Agents.
 */
class ModelInstall : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val laya = Laya(applicationContext)
        if (!wanted(this, laya)) return false
        work = scope.launch {
            val error = laya.installError {}
            if (error == null) AgentLink.modelChanged()
            jobFinished(params, error != null)
        }
        return true
    }

    /** True asks Android to run the job again later. */
    override fun onStopJob(params: JobParameters): Boolean { work?.cancel(); return wanted(this, Laya(applicationContext)) }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    companion object {
        private const val ID = 20
        private fun prefs(context: Context) = context.getSharedPreferences("model-install-v1", Context.MODE_PRIVATE)
        private fun scheduler(context: Context) = context.getSystemService(JobScheduler::class.java)
        private fun wanted(context: Context, laya: Laya) = automatic(context) && laya.supported && !laya.installed() && !laya.disabled

        fun automatic(context: Context) = prefs(context).getBoolean("auto", true)
        fun setAutomatic(context: Context, on: Boolean) {
            prefs(context).edit().putBoolean("auto", on).apply()
            if (on) schedule(context) else pause(context)
        }

        /** Does nothing when the model is there, the owner turned this off or a job already waits. */
        fun schedule(context: Context) {
            val jobs = scheduler(context) ?: return
            if (!wanted(context, Laya(context)) || jobs.getPendingJob(ID) != null) return
            jobs.schedule(JobInfo.Builder(ID, ComponentName(context, ModelInstall::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setEstimatedNetworkBytes(Laya.TOTAL_SIZE, 0)
                .setBackoffCriteria(15 * 60_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build())
        }

        /** Stops a running or waiting job, for example because the owner started the install by hand. */
        fun pause(context: Context) { scheduler(context)?.cancel(ID) }
    }
}
