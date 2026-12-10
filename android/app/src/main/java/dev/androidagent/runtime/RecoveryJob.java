package dev.androidagent.runtime;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

/** Lets Android schedule a low priority connectivity check after idle or reboot. */
public final class RecoveryJob extends JobService {
    private static final int JOB_ID = 701;

    static void sync(Context context) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (!Store.config(context).getBoolean("enabled", false)) {
            scheduler.cancel(JOB_ID);
        } else if (scheduler.getPendingJob(JOB_ID) == null) {
            scheduler.schedule(new JobInfo.Builder(JOB_ID, new ComponentName(context, RecoveryJob.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(15 * 60_000L)
                    .setPersisted(true)
                    .build());
        }
    }

    @Override public boolean onStartJob(JobParameters parameters) {
        AgentService service = AgentService.instance;
        if (service != null) service.checkConnection();
        return false;
    }

    @Override public boolean onStopJob(JobParameters parameters) { return false; }
}
