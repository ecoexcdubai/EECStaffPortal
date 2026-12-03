package ae.eec.portal;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** runs about every 15 minutes (Android decides the exact time to save battery) */
public class NotifyJob extends JobService {
    @Override
    public boolean onStartJob(final JobParameters params) {
        new Thread(() -> {
            boolean keep = false;
            try { keep = Notify.check(getApplicationContext()); } catch (Exception ignored) { keep = true; }
            jobFinished(params, false);
            if (!keep) { /* signed out: the job was cancelled in clearSession */ }
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) { return true; }
}
