package de.danoeh.antennapod.net.download.service.adskip;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.PreferenceManager;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.OutOfQuotaPolicy;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import de.danoeh.antennapod.event.FeedItemEvent;
import de.danoeh.antennapod.event.QueueEvent;
import de.danoeh.antennapod.event.adskip.AdSkipEvent;
import de.danoeh.antennapod.model.feed.FeedItem;
import de.danoeh.antennapod.net.common.NetworkUtils;
import de.danoeh.antennapod.storage.database.adskip.AdSkipStore;
import de.danoeh.antennapod.storage.preferences.AdSkipPreferences;
import de.danoeh.antennapod.storage.preferences.UserPreferences;
import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public final class AdSkipCoordinator implements SharedPreferences.OnSharedPreferenceChangeListener {
    static final String WORK_NAME = "audio-ad-detect";
    static final String PERIODIC_WORK_NAME = "audio-ad-detect-periodic";
    private static final String TAG = "AdSkipCoordinator";
    private static final long MAX_DELAY_SECONDS = 3600L;
    private static final long STOP_UPLOAD_DEBOUNCE_SECONDS = 8L;
    private static final long BACKOFF_RESET_MIN_AGE_MS = 30_000L;
    private static final long EXPEDITED_COALESCE_WINDOW_MS = 5000L;
    private static final int WAKEUP_REQUEST_CODE = 0;
    private static final ScheduledExecutorService SCHEDULER = Executors.newSingleThreadScheduledExecutor();
    private static final Object SCHEDULE_LOCK = new Object();

    private static AdSkipCoordinator instance;
    private static boolean pendingReschedule;
    private static long pendingRescheduleDelaySeconds = Long.MAX_VALUE;
    private static long scheduledRunAtMs;
    private static boolean scheduledExpedited;

    private final Context context;
    private final SharedPreferences preferences;
    private volatile boolean lastNetworkAllowed;
    private volatile boolean lastNetworkConnected;
    private ScheduledFuture<?> pendingStopUpload;
    private int startedActivities;

    private AdSkipCoordinator(Context context) {
        this.context = context.getApplicationContext();
        preferences = PreferenceManager.getDefaultSharedPreferences(this.context);
        preferences.registerOnSharedPreferenceChangeListener(this);
        EventBus.getDefault().register(this);
        registerNetworkCallback();
        registerLifecycleCallbacks();
        syncPeriodicWork(this.context);
        schedule(this.context, 0, new long[0], false);
    }

    public static synchronized void initialize(Context context) {
        if (instance == null) {
            instance = new AdSkipCoordinator(context);
        }
    }

    public static void schedule(Context context, boolean append, long delaySeconds) {
        schedule(context, delaySeconds, new long[0]);
    }

    public static void scheduleNow(Context context) {
        schedule(context, 0, new long[0]);
    }

    static void scheduleNow(Context context, @Nullable Runnable onComplete) {
        schedule(context, 0, new long[0], true, onComplete);
    }

    static void onWorkerStarted(Context context) {
        synchronized (SCHEDULE_LOCK) {
            scheduledRunAtMs = 0;
            scheduledExpedited = false;
        }
        cancelWakeupAlarm(context.getApplicationContext());
    }

    static void requestFollowUp() {
        synchronized (SCHEDULE_LOCK) {
            pendingReschedule = true;
            pendingRescheduleDelaySeconds = 0;
        }
    }

    public static void scheduleNow(Context context, long priorityMediaId) {
        schedule(context, 0, new long[0]);
    }

    public static String workState(Context context) {
        try {
            List<WorkInfo> work = WorkManager.getInstance(context).getWorkInfosForUniqueWork(WORK_NAME).get();
            if (work.isEmpty()) {
                return "NOT_SCHEDULED";
            }
            for (WorkInfo info : work) {
                if (!info.getState().isFinished()) {
                    return info.getState().name();
                }
            }
            return work.get(work.size() - 1).getState().name();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "UNKNOWN";
        } catch (Exception e) {
            Log.w(TAG, "Unable to read background work state", e);
            return "UNKNOWN";
        }
    }

    static boolean consumePendingReschedule() {
        synchronized (SCHEDULE_LOCK) {
            boolean pending = pendingReschedule;
            pendingReschedule = false;
            pendingRescheduleDelaySeconds = Long.MAX_VALUE;
            return pending;
        }
    }

    static void scheduleFromWorker(Context context, long workerDelaySeconds) {
        long effectiveDelay;
        synchronized (SCHEDULE_LOCK) {
            if (pendingReschedule) {
                long requested = pendingRescheduleDelaySeconds;
                pendingReschedule = false;
                pendingRescheduleDelaySeconds = Long.MAX_VALUE;
                effectiveDelay = workerDelaySeconds >= 0 ? Math.min(workerDelaySeconds, requested) : requested;
            } else {
                effectiveDelay = workerDelaySeconds;
            }
            if (effectiveDelay < 0) {
                scheduledRunAtMs = 0;
                scheduledExpedited = false;
            }
        }
        if (effectiveDelay < 0) {
            cancelWakeupAlarm(context.getApplicationContext());
            return;
        }
        long clamped = Math.max(0, Math.min(MAX_DELAY_SECONDS, effectiveDelay));
        try {
            WorkManager manager = WorkManager.getInstance(context);
            boolean workRunning = false;
            for (WorkInfo info : manager.getWorkInfosForUniqueWork(WORK_NAME).get()) {
                if (info.getState() == WorkInfo.State.RUNNING) {
                    workRunning = true;
                    break;
                }
            }
            ExistingWorkPolicy policy = workRunning
                    ? ExistingWorkPolicy.APPEND_OR_REPLACE : ExistingWorkPolicy.REPLACE;
            OneTimeWorkRequest work = buildWorkRequest(clamped);
            manager.enqueueUniqueWork(WORK_NAME, policy, work).getResult().get();
            synchronized (SCHEDULE_LOCK) {
                scheduledRunAtMs = System.currentTimeMillis() + clamped * 1000L;
                scheduledExpedited = clamped == 0;
            }
            if (clamped > 0) {
                scheduleWakeupAlarm(context.getApplicationContext(), clamped);
            } else {
                cancelWakeupAlarm(context.getApplicationContext());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            Log.w(TAG, "Unable to schedule follow-up background work", e);
        }
    }

    private static void schedule(Context context, long delaySeconds, long[] resume) {
        schedule(context, delaySeconds, resume, true, null);
    }

    private static void schedule(Context context, long delaySeconds, long[] resume, boolean urgent) {
        schedule(context, delaySeconds, resume, urgent, null);
    }

    private static void schedule(Context context, long delaySeconds, long[] resume, boolean urgent,
            @Nullable Runnable onComplete) {
        Context appContext = context.getApplicationContext();
        long clamped = Math.max(0, Math.min(MAX_DELAY_SECONDS, delaySeconds));
        SCHEDULER.execute(() -> enqueueWork(appContext, clamped, resume, urgent, onComplete));
    }

    private static void enqueueWork(Context appContext, long clamped, long[] resume, boolean urgent,
            @Nullable Runnable onComplete) {
        try {
            if (resume.length > 0) {
                AdSkipStore store = new AdSkipStore(appContext);
                for (long id : resume) {
                    JSONObject record = store.read(id);
                    if (record != null && !record.optBoolean("user_cancelled")
                            && record.optBoolean("download_suppressed")) {
                        store.request(id, false);
                    }
                }
            }
            WorkManager manager = WorkManager.getInstance(appContext);
            List<WorkInfo> existing = manager.getWorkInfosForUniqueWork(WORK_NAME).get();
            boolean running = false;
            boolean pending = false;
            for (WorkInfo info : existing) {
                if (info.getState() == WorkInfo.State.RUNNING) {
                    running = true;
                } else if (info.getState() == WorkInfo.State.ENQUEUED
                        || info.getState() == WorkInfo.State.BLOCKED) {
                    pending = true;
                }
            }
            if (running || AdSkipWorker.isRunning()) {
                synchronized (SCHEDULE_LOCK) {
                    pendingReschedule = true;
                    pendingRescheduleDelaySeconds = Math.min(pendingRescheduleDelaySeconds, clamped);
                }
                return;
            }
            long now = System.currentTimeMillis();
            long desiredRunAtMs = now + clamped * 1000L;
            synchronized (SCHEDULE_LOCK) {
                if (pending) {
                    boolean recentlyScheduledExpedited = scheduledExpedited
                            && scheduledRunAtMs > 0
                            && now - scheduledRunAtMs < EXPEDITED_COALESCE_WINDOW_MS;
                    boolean futureScheduledSoonEnough = scheduledRunAtMs > now
                            && desiredRunAtMs + 2000L >= scheduledRunAtMs;
                    boolean futureDelayedNotUrgent = !urgent && scheduledRunAtMs > now;
                    if (recentlyScheduledExpedited
                            || (clamped > 0 && futureScheduledSoonEnough)
                            || futureDelayedNotUrgent) {
                        return;
                    }
                }
            }
            if (AdSkipWorker.isRunning()) {
                synchronized (SCHEDULE_LOCK) {
                    pendingReschedule = true;
                    pendingRescheduleDelaySeconds = Math.min(pendingRescheduleDelaySeconds, clamped);
                }
                return;
            }
            ExistingWorkPolicy policy = pending ? ExistingWorkPolicy.REPLACE : ExistingWorkPolicy.KEEP;
            OneTimeWorkRequest work = buildWorkRequest(clamped);
            manager.enqueueUniqueWork(WORK_NAME, policy, work).getResult().get();
            synchronized (SCHEDULE_LOCK) {
                scheduledRunAtMs = desiredRunAtMs;
                scheduledExpedited = clamped == 0;
            }
            if (clamped > 0) {
                scheduleWakeupAlarm(appContext, clamped);
            } else {
                cancelWakeupAlarm(appContext);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            Log.w(TAG, "Unable to schedule background work", e);
        } finally {
            if (onComplete != null) {
                onComplete.run();
            }
        }
    }

    private static PendingIntent wakeupPendingIntent(Context context) {
        Intent intent = new Intent(context, AdSkipWakeupReceiver.class);
        return PendingIntent.getBroadcast(context, WAKEUP_REQUEST_CODE, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static void scheduleWakeupAlarm(Context context, long delaySeconds) {
        AlarmManager alarmManager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarmManager == null) {
            return;
        }
        long triggerAtMs = SystemClock.elapsedRealtime() + (delaySeconds + 1L) * 1000L;
        PendingIntent pendingIntent = wakeupPendingIntent(context);
        alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMs, pendingIntent);
    }

    private static void cancelWakeupAlarm(Context context) {
        AlarmManager alarmManager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarmManager == null) {
            return;
        }
        alarmManager.cancel(wakeupPendingIntent(context));
    }

    private static OneTimeWorkRequest buildWorkRequest(long delaySeconds) {
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED).build();
        OneTimeWorkRequest.Builder builder = new OneTimeWorkRequest.Builder(AdSkipWorker.class)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS);
        if (delaySeconds > 0) {
            builder.setInitialDelay(delaySeconds, TimeUnit.SECONDS);
        } else {
            builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST);
        }
        return builder.build();
    }

    private static void syncPeriodicWork(Context context) {
        SCHEDULER.execute(() -> {
            try {
                WorkManager manager = WorkManager.getInstance(context);
                if (AdSkipPreferences.isEnabled(context)) {
                    Constraints constraints = new Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED).build();
                    PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(
                            AdSkipWorker.class, 15, TimeUnit.MINUTES)
                            .addTag(PERIODIC_WORK_NAME)
                            .setConstraints(constraints).build();
                    manager.enqueueUniquePeriodicWork(PERIODIC_WORK_NAME,
                            ExistingPeriodicWorkPolicy.UPDATE, request).getResult().get();
                } else {
                    manager.cancelUniqueWork(PERIODIC_WORK_NAME).getResult().get();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                Log.w(TAG, "Unable to sync periodic work", e);
            }
        });
    }

    private void registerNetworkCallback() {
        ConnectivityManager connectivity = (ConnectivityManager) context
                .getSystemService(Context.CONNECTIVITY_SERVICE);
        if (connectivity == null) {
            return;
        }
        ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(@NonNull Network network) {
                onNetworkStateChanged(true);
            }

            @Override
            public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities capabilities) {
                boolean connected = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                onNetworkStateChanged(connected);
            }

            @Override
            public void onLost(@NonNull Network network) {
                lastNetworkConnected = false;
                lastNetworkAllowed = false;
            }
        };
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            connectivity.registerDefaultNetworkCallback(callback);
        } else {
            connectivity.registerNetworkCallback(new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), callback);
        }
    }

    private void onNetworkStateChanged(boolean connected) {
        boolean uploadAllowed = connected && AdSkipDownloads.uploadAllowed(context);
        boolean downloadAllowed = connected && AdSkipDownloads.allowed(context);
        boolean allowed = uploadAllowed || downloadAllowed;
        final boolean wasConnected = lastNetworkConnected;
        final boolean wasAllowed = lastNetworkAllowed;
        lastNetworkConnected = connected;
        lastNetworkAllowed = allowed;
        if (connected && !uploadAllowed && wasAllowed && NetworkUtils.networkAvailable()) {
            scheduleDebouncedStopUpload();
        } else if (uploadAllowed) {
            cancelPendingStopUpload();
        }
        if ((connected && !wasConnected) || (allowed && !wasAllowed)) {
            SCHEDULER.execute(() -> {
                if (AdSkipPreferences.isEnabled(context) && !AdSkipWorker.isRunning()) {
                    new AdSkipStore(context).resetBackoffForRetry(BACKOFF_RESET_MIN_AGE_MS);
                }
                enqueueWork(context.getApplicationContext(), 0, new long[0], true, null);
            });
        }
    }

    private void scheduleDebouncedStopUpload() {
        SCHEDULER.execute(() -> {
            if (pendingStopUpload != null && !pendingStopUpload.isDone()) {
                return;
            }
            pendingStopUpload = SCHEDULER.schedule(() -> {
                pendingStopUpload = null;
                if (!AdSkipDownloads.uploadAllowed(context) && NetworkUtils.networkAvailable()) {
                    AdSkipWorker.stopUpload("network_restricted");
                }
            }, STOP_UPLOAD_DEBOUNCE_SECONDS, TimeUnit.SECONDS);
        });
    }

    private void cancelPendingStopUpload() {
        SCHEDULER.execute(() -> {
            if (pendingStopUpload != null) {
                pendingStopUpload.cancel(false);
                pendingStopUpload = null;
            }
        });
    }

    private void registerLifecycleCallbacks() {
        if (!(context instanceof Application)) {
            return;
        }
        ((Application) context).registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {
            }

            @Override
            public void onActivityStarted(@NonNull Activity activity) {
                if (startedActivities++ == 0 && AdSkipPreferences.isEnabled(context)) {
                    SCHEDULER.execute(() -> {
                        boolean reset = !AdSkipWorker.isRunning()
                                && new AdSkipStore(context).resetBackoffForRetry(BACKOFF_RESET_MIN_AGE_MS);
                        enqueueWork(context.getApplicationContext(), 0, new long[0], reset, null);
                    });
                }
            }

            @Override
            public void onActivityResumed(@NonNull Activity activity) {
            }

            @Override
            public void onActivityPaused(@NonNull Activity activity) {
            }

            @Override
            public void onActivityStopped(@NonNull Activity activity) {
                startedActivities = Math.max(0, startedActivities - 1);
            }

            @Override
            public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) {
            }

            @Override
            public void onActivityDestroyed(@NonNull Activity activity) {
            }
        });
    }

    @Subscribe
    public void onQueueChanged(QueueEvent event) {
        if ((event.action == QueueEvent.Action.REMOVED
                || event.action == QueueEvent.Action.IRREVERSIBLE_REMOVED
                || event.action == QueueEvent.Action.DELETED_MEDIA)
                && event.item != null && event.item.getMedia() != null) {
            AdSkipWorker.stopUploadFor(event.item.getMedia().getId());
        } else if (event.action == QueueEvent.Action.CLEARED) {
            AdSkipWorker.stopUpload("queue_cleared");
        }
        List<FeedItem> additions = new ArrayList<>();
        if (event.action == QueueEvent.Action.ADDED && event.item != null) {
            additions.add(event.item);
        } else if ((event.action == QueueEvent.Action.ADDED_ITEMS || event.action == QueueEvent.Action.SET_QUEUE)
                && event.items != null) {
            additions.addAll(event.items);
        }
        List<Long> ids = new ArrayList<>();
        for (FeedItem item : additions) {
            if (item.getMedia() != null) {
                ids.add(item.getMedia().getId());
            }
        }
        long[] resume = new long[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            resume[i] = ids.get(i);
        }
        boolean urgent = !additions.isEmpty()
                || event.action == QueueEvent.Action.SORTED
                || event.action == QueueEvent.Action.MOVED
                || event.action == QueueEvent.Action.REMOVED
                || event.action == QueueEvent.Action.IRREVERSIBLE_REMOVED
                || event.action == QueueEvent.Action.DELETED_MEDIA
                || event.action == QueueEvent.Action.CLEARED;
        schedule(context, 0, resume, urgent);
    }

    @Subscribe
    public void onMediaChanged(FeedItemEvent event) {
        boolean downloaded = false;
        for (FeedItem item : event.items) {
            if (item.getMedia() != null) {
                if (item.getMedia().localFileAvailable()) {
                    downloaded = true;
                }
                EventBus.getDefault().post(new AdSkipEvent(item.getMedia().getId()));
            }
        }
        schedule(context, 0, new long[0], downloaded);
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
        if (key == null || (!key.startsWith("adSkip") && !UserPreferences.PREF_MOBILE_UPDATE.equals(key))) {
            return;
        }
        if (AdSkipPreferences.MOBILE_DATA.equals(key) || UserPreferences.PREF_MOBILE_UPDATE.equals(key)) {
            if (AdSkipPreferences.MOBILE_DATA.equals(key)) {
                AdSkipWorker.stopUpload("mobile_data_setting");
            }
            WorkManager.getInstance(context).cancelAllWorkByTag("adSkipDownload");
            SCHEDULER.execute(() -> new AdSkipStore(context).resetBackoffForRetry(0));
            schedule(context, 0, new long[0]);
            return;
        }
        if (AdSkipPreferences.ENABLED.equals(key)) {
            AdSkipWorker.stopUpload("disabled");
            syncPeriodicWork(context);
            EventBus.getDefault().post(new AdSkipEvent(-1));
            schedule(context, 0, new long[0]);
            return;
        }
        if (AdSkipPreferences.TOKEN_UPDATED.equals(key)) {
            SCHEDULER.execute(() -> {
                if (new AdSkipStore(context).clearCredentialsErrors(AdSkipPreferences.origin(context))) {
                    EventBus.getDefault().post(new AdSkipEvent(-1));
                }
            });
            schedule(context, 0, new long[0]);
            return;
        }
        if (AdSkipPreferences.AUTO_SKIP.equals(key) || AdSkipPreferences.SHOW_QUEUE_STATUS.equals(key)) {
            EventBus.getDefault().post(new AdSkipEvent(-1));
            return;
        }
        if (AdSkipPreferences.ORIGIN.equals(key)) {
            EventBus.getDefault().post(new AdSkipEvent(-1));
            schedule(context, 0, new long[0]);
        }
    }
}
