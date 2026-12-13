package com.shurufa.ime;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.os.Handler;
import android.os.Looper;

/** A periodic system job is best effort. Opening settings or the IME also checks due dates. */
public final class PredictionJob extends JobService {
    private PredictionUpdates.Stop running;

    @Override public boolean onStartJob(final JobParameters params) {
        final PredictionUpdates.Stop stop = new PredictionUpdates.Stop();
        running = stop;
        PredictionUpdates.IO.execute(new Runnable() {
            public void run() {
                try { PredictionUpdates.maintain(getApplicationContext(), stop); }
                finally {
                    new Handler(Looper.getMainLooper()).post(new Runnable() {
                        public void run() {
                            if (running != stop || stop.cancelled) return;
                            running = null;
                            jobFinished(params, false);
                            // Oldest records may have aged out since scheduling.
                            PredictionUpdates.IO.execute(new Runnable() {
                                public void run() { PredictionUpdates.schedule(getApplicationContext()); }
                            });
                        }
                    });
                }
            }
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        if (running != null) running.cancelled = true;
        running = null;
        return false;
    }
}
