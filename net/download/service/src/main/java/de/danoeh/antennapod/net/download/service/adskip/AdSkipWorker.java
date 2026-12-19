package de.danoeh.antennapod.net.download.service.adskip;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.PowerManager;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import androidx.work.ForegroundInfo;
import androidx.work.WorkInfo;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import de.danoeh.antennapod.event.adskip.AdSkipEvent;
import de.danoeh.antennapod.model.MediaMetadataRetrieverCompat;
import de.danoeh.antennapod.model.adskip.AdSkipState;
import de.danoeh.antennapod.model.feed.FeedItem;
import de.danoeh.antennapod.model.feed.FeedMedia;
import de.danoeh.antennapod.model.playback.MediaType;
import de.danoeh.antennapod.net.common.adskip.AdSkipResultParser;
import de.danoeh.antennapod.net.common.adskip.AudioAdDetectClient;
import de.danoeh.antennapod.net.download.service.R;
import de.danoeh.antennapod.storage.database.DBReader;
import de.danoeh.antennapod.storage.database.adskip.AdSkipStore;
import de.danoeh.antennapod.storage.preferences.AdSkipPreferences;
import de.danoeh.antennapod.ui.notifications.NotificationUtils;
import org.greenrobot.eventbus.EventBus;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.File;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

public class AdSkipWorker extends Worker {
    private static final String TAG = "AdSkipWorker";
    private static final int MAX_STEPS = 20;
    private static final long MAX_FILE_BYTES = 256L * 1024 * 1024;
    private static final long MAX_DURATION_MS = 7_200_000L;
    private static final long MAX_UNAVAILABLE_BACKOFF_SECONDS = 900L;
    private static final long MAX_RETRY_AFTER_SECONDS = 3600L;
    private static final int MAX_SERVER_ERROR_ATTEMPTS = 5;
    private static final int MAX_UPLOAD_TRANSFER_ATTEMPTS = 3;
    private static final int MAX_CANCEL_ATTEMPTS = 2;
    private static final long STOP_RETRY_COOLDOWN_MS = 30_000L;
    private static final long UPLOAD_WAKELOCK_TIMEOUT_MS = 610_000L;
    private static final ReentrantLock WORK_LOCK = new ReentrantLock();

    private static volatile AudioAdDetectClient uploading;
    private static volatile long uploadingMediaId = -1;
    private static volatile long uploadingBytesSent;
    private static volatile long uploadingTotalBytes;
    private static volatile String uploadCancelReason;
    private volatile AudioAdDetectClient client;
    private final AdSkipStore store;
    private JSONObject record;
    private FeedMedia media;
    private boolean uploadTransferredBytes;

    private static final class Selection {
        final JSONObject record;
        final FeedMedia media;
        final long earliestWaitSeconds;

        Selection(JSONObject record, FeedMedia media, long earliestWaitSeconds) {
            this.record = record;
            this.media = media;
            this.earliestWaitSeconds = earliestWaitSeconds;
        }
    }

    public AdSkipWorker(@NonNull Context context, @NonNull WorkerParameters parameters) {
        super(context, parameters);
        store = new AdSkipStore(context);
    }

    @NonNull
    @Override
    public Result doWork() {
        if (!WORK_LOCK.tryLock()) {
            Log.i(TAG, "doWork: another worker instance is active, skipping");
            if (!getTags().contains(AdSkipCoordinator.PERIODIC_WORK_NAME)) {
                AdSkipCoordinator.requestFollowUp();
            }
            return Result.success();
        }
        AdSkipCoordinator.onWorkerStarted(getApplicationContext());
        long finalDelay = Long.MIN_VALUE;
        boolean scheduleFollowUp = false;
        try {
            if (getTags().contains(AdSkipCoordinator.PERIODIC_WORK_NAME)
                    && AdSkipPreferences.isEnabled(getApplicationContext())) {
                store.resetBackoffForRetry(STOP_RETRY_COOLDOWN_MS);
            }
            finalDelay = runWorkLoop();
            if (finalDelay == Long.MIN_VALUE) {
                return Result.retry();
            }
            scheduleFollowUp = true;
            return Result.success();
        } finally {
            WORK_LOCK.unlock();
            if (scheduleFollowUp) {
                AdSkipCoordinator.scheduleFromWorker(getApplicationContext(), finalDelay);
            }
        }
    }

    private long runWorkLoop() {
        long[] initialResume = getInputData().getLongArray("resume_downloads");
        long nextDelay = -1;
        boolean downloadsPending = false;
        long lastMediaId = -1;
        String lastStatus = null;
        for (int step = 0; step < MAX_STEPS && !isStopped(); step++) {
            record = null;
            media = null;
            uploadTransferredBytes = false;
            long stepDelay = -1;
            try {
                List<FeedItem> queue = DBReader.getQueue();
                reconcileLocalState(queue);
                downloadsPending = AdSkipDownloads.reconcile(getApplicationContext(), store, queue,
                        step == 0 && initialResume != null ? initialResume : new long[0]);
                Selection selection = selectNext(queue);
                if (selection.record == null) {
                    nextDelay = mergeDelay(selection.earliestWaitSeconds, downloadsPending ? 60L : -1L);
                    break;
                }
                record = selection.record;
                media = selection.media;
                final long currentId = record.optLong("media_id", -1);
                final String statusBefore = record.optString("status");
                stepDelay = advance();
                if (isStopped()) {
                    break;
                }
                String statusAfter = record.optString("status");
                if (stepDelay > 0) {
                    nextDelay = mergeDelay(stepDelay, selection.earliestWaitSeconds);
                    if (downloadsPending) {
                        nextDelay = mergeDelay(nextDelay, 60L);
                    }
                    break;
                }
                if (currentId == lastMediaId && statusAfter.equals(lastStatus) && statusBefore.equals(statusAfter)) {
                    nextDelay = mergeDelay(selection.earliestWaitSeconds, downloadsPending ? 60L : 60L);
                    break;
                }
                lastMediaId = currentId;
                lastStatus = statusAfter;
            } catch (GeneralSecurityException e) {
                Log.w(TAG, "Credentials error", e);
                updateWithError(AdSkipState.CREDENTIALS, "Credentials unavailable", 0);
            } catch (AudioAdDetectClient.ApiException e) {
                Log.w(TAG, "API error " + e.code, e);
                stepDelay = handleApiException(e);
                if (stepDelay > 0) {
                    nextDelay = mergeDelay(nextDelay, stepDelay);
                    break;
                }
            } catch (JSONException | RuntimeException e) {
                Log.w(TAG, "Record/runtime error", e);
                updateWithError(AdSkipState.INVALID, sanitizeError(e.getMessage()), 0);
            } catch (IOException e) {
                Log.w(TAG, "Network error", e);
                stepDelay = unavailable(0, sanitizeError(e.getMessage()),
                        uploadTransferredBytes, MAX_UPLOAD_TRANSFER_ATTEMPTS);
                if (stepDelay > 0) {
                    nextDelay = mergeDelay(nextDelay, stepDelay);
                    break;
                }
            } finally {
                if (record != null) {
                    EventBus.getDefault().post(new AdSkipEvent(record.optLong("media_id", -1)));
                }
            }
        }
        if (isStopped()) {
            int stopReason = currentStopReason();
            Log.w(TAG, "runWorkLoop stopped: stopReason=" + stopReason);
            if (record != null && "UPLOADING".equals(record.optString("status")) && !isRecordSuperseded()) {
                try {
                    record.put("next_attempt", System.currentTimeMillis() + STOP_RETRY_COOLDOWN_MS);
                } catch (JSONException ignored) {
                    Log.w(TAG, "Failed to set stop retry cooldown");
                }
                updateWithError(AdSkipState.WAITING, "Upload interrupted (stop reason " + stopReason + ")", 0);
            }
            return Long.MIN_VALUE;
        }
        return mergeDelay(nextDelay, downloadsPending ? 60L : -1L);
    }

    private void reconcileLocalState(List<FeedItem> queue) throws IOException, JSONException {
        Context context = getApplicationContext();
        String origin = AdSkipPreferences.origin(context);
        String configuration = AdSkipPreferences.generation(context);
        boolean enabled = AdSkipPreferences.isEnabled(context);
        Set<Long> queuedIds = new HashSet<>();
        for (FeedItem item : queue) {
            if (item.getMedia() != null) {
                queuedIds.add(item.getMedia().getId());
            }
        }
        for (long id : store.mediaIds()) {
            FeedMedia candidate = DBReader.getFeedMedia(id);
            JSONObject saved;
            try {
                saved = candidate == null ? store.read(id) : store.readForMedia(candidate, origin, configuration);
            } catch (IOException | JSONException e) {
                continue;
            }
            if (saved == null) {
                continue;
            }
            boolean hasRemote = saved.has("job_id");
            if (candidate == null && !hasRemote) {
                store.delete(id);
                continue;
            }
            String currentSig = AdSkipStore.signature(candidate);
            String savedSig = saved.optString("signature", "");
            boolean changed = candidate == null || !currentSig.equals(savedSig);
            if ((changed || saved.optBoolean("local_invalid"))
                    && isServerTerminal(saved.optString("server_status"))) {
                if (candidate == null || !currentSig.isEmpty()) {
                    store.delete(id);
                    EventBus.getDefault().post(new AdSkipEvent(id));
                }
                continue;
            }
            if (changed && hasRemote) {
                if (!saved.optBoolean("local_invalid") || saved.has("result")) {
                    saved.remove("result");
                    saved.put("local_invalid", true).put("cancel_pending", true);
                    store.save(saved, saved.getString("generation"));
                    EventBus.getDefault().post(new AdSkipEvent(id));
                }
                continue;
            }
            if (changed && !savedSig.isEmpty()) {
                if (queuedIds.contains(id) && saved.optBoolean("user_cancelled")) {
                    saved.put("signature", currentSig)
                            .put("admission_uncertain", false)
                            .put("cancel_pending", false)
                            .put("download_suppressed", true)
                            .put("status", "CANCELLED");
                    store.save(saved, saved.getString("generation"));
                } else {
                    store.delete(id);
                }
                EventBus.getDefault().post(new AdSkipEvent(id));
                continue;
            }
            if (savedSig.isEmpty() && !currentSig.isEmpty() && !hasRemote) {
                saved.put("signature", currentSig)
                        .put("download_requested", false)
                        .put("download_suppressed", false);
                if (!terminal(saved.optString("status")) || saved.optBoolean("retry_pending")) {
                    saved.put("status", "WAITING");
                    saved.remove("last_error");
                }
                store.save(saved, saved.getString("generation"));
                EventBus.getDefault().post(new AdSkipEvent(id));
            }
            if ("UPLOADING".equals(saved.optString("status")) && !isUploading(id)) {
                saved.put("status", "WAITING");
                store.save(saved, saved.getString("generation"));
                EventBus.getDefault().post(new AdSkipEvent(id));
            }
            if (!queuedIds.contains(id)) {
                if (hasRemote && !saved.has("result") && !terminal(saved.optString("status"))
                        && !saved.optBoolean("cancel_pending")) {
                    store.request(id, true);
                    EventBus.getDefault().post(new AdSkipEvent(id));
                } else if (!hasRemote && !saved.has("result") && !saved.optBoolean("retry_pending")) {
                    store.delete(id);
                    EventBus.getDefault().post(new AdSkipEvent(id));
                }
            } else if (!enabled && hasRemote && !saved.has("result")
                    && !terminal(saved.optString("status")) && !saved.optBoolean("cancel_pending")) {
                store.request(id, true);
                EventBus.getDefault().post(new AdSkipEvent(id));
            }
        }
    }

    private Selection selectNext(List<FeedItem> queue) throws IOException, JSONException {
        Context context = getApplicationContext();
        String origin = AdSkipPreferences.origin(context);
        String configuration = AdSkipPreferences.generation(context);
        boolean enabled = AdSkipPreferences.isEnabled(context);
        long now = System.currentTimeMillis();
        long earliestWaitSeconds = -1;

        boolean hasActiveRemoteJob = false;
        boolean hasCredentialsBlock = false;
        JSONObject bestCancel = null;
        FeedMedia bestCancelMedia = null;
        JSONObject bestActive = null;
        FeedMedia bestActiveMedia = null;
        JSONObject bestPriorityRetry = null;
        FeedMedia bestPriorityMedia = null;
        long bestPriorityAt = -1;

        for (long id : store.mediaIds()) {
            JSONObject saved;
            try {
                saved = store.read(id);
            } catch (IOException | JSONException e) {
                continue;
            }
            if (saved == null) {
                continue;
            }
            String status = saved.optString("status");
            boolean hasRemote = saved.has("job_id");
            boolean isTerminal = terminal(status);
            long waitSec = waitSeconds(saved, now);

            if ("CREDENTIALS".equals(status) && origin.equals(saved.optString("origin"))
                    && !saved.optBoolean("retry_pending")) {
                hasCredentialsBlock = true;
            }

            if (saved.optBoolean("cancel_pending") && !isTerminal) {
                if (hasRemote) {
                    hasActiveRemoteJob = true;
                }
                if (waitSec == 0 && bestCancel == null) {
                    bestCancel = saved;
                    bestCancelMedia = DBReader.getFeedMedia(id);
                } else if (waitSec > 0) {
                    earliestWaitSeconds = mergeDelay(earliestWaitSeconds, waitSec);
                }
                continue;
            }

            if (hasRemote && !saved.has("result") && !isTerminal) {
                hasActiveRemoteJob = true;
                if (waitSec == 0 && bestActive == null) {
                    bestActive = saved;
                    bestActiveMedia = DBReader.getFeedMedia(id);
                } else if (waitSec > 0) {
                    earliestWaitSeconds = mergeDelay(earliestWaitSeconds, waitSec);
                }
                continue;
            }

            if (enabled && saved.optBoolean("retry_pending") && !saved.has("result")) {
                FeedMedia candidate = DBReader.getFeedMedia(id);
                boolean hasLocalAudio = candidate != null && candidate.getMediaType() == MediaType.AUDIO
                        && !AdSkipStore.signature(candidate).isEmpty();
                if (hasLocalAudio || hasRemote) {
                    long priorityAt = saved.optLong("priority_at", 0);
                    if (waitSec == 0 && priorityAt > bestPriorityAt) {
                        bestPriorityAt = priorityAt;
                        bestPriorityRetry = saved;
                        bestPriorityMedia = candidate;
                    } else if (waitSec > 0) {
                        earliestWaitSeconds = mergeDelay(earliestWaitSeconds, waitSec);
                    }
                }
            }
        }

        if (bestCancel != null) {
            return new Selection(bestCancel, bestCancelMedia, earliestWaitSeconds);
        }
        if (bestActive != null) {
            return new Selection(bestActive, bestActiveMedia, earliestWaitSeconds);
        }
        if (!enabled || hasActiveRemoteJob) {
            return new Selection(null, null, earliestWaitSeconds);
        }
        if (bestPriorityRetry != null) {
            return new Selection(bestPriorityRetry, bestPriorityMedia, earliestWaitSeconds);
        }
        if (hasCredentialsBlock) {
            return new Selection(null, null, earliestWaitSeconds);
        }

        for (FeedItem item : queue) {
            FeedMedia candidate = item.getMedia();
            if (candidate == null || !candidate.localFileAvailable() || !candidate.fileExists()
                    || candidate.getMediaType() != MediaType.AUDIO
                    || AdSkipStore.signature(candidate).isEmpty()) {
                continue;
            }
            JSONObject saved;
            try {
                saved = store.readForMedia(candidate, origin, configuration);
            } catch (IOException | JSONException e) {
                continue;
            }
            if (saved == null) {
                saved = store.create(candidate, origin, configuration);
                store.save(saved, null);
            }
            if (saved.has("result")) {
                continue;
            }
            String status = saved.optString("status");
            if (terminal(status) && !saved.optBoolean("retry_pending")) {
                continue;
            }
            long waitSec = waitSeconds(saved, now);
            if (waitSec > 0) {
                earliestWaitSeconds = mergeDelay(earliestWaitSeconds, waitSec);
                continue;
            }
            return new Selection(saved, candidate, earliestWaitSeconds);
        }
        return new Selection(null, null, earliestWaitSeconds);
    }

    private long advance() throws IOException, JSONException, GeneralSecurityException {
        Context context = getApplicationContext();
        String currentOrigin = AdSkipPreferences.origin(context);
        String currentConfig = AdSkipPreferences.generation(context);
        Log.d(TAG, "advance: media=" + record.optLong("media_id") + " status=" + record.optString("status")
                + " job=" + record.optString("job_id", "(none)")
                + " retry=" + record.optBoolean("retry_pending")
                + " cancel=" + record.optBoolean("cancel_pending"));

        if (!record.has("job_id") && !record.optBoolean("admission_uncertain") && !record.has("sha256")) {
            record.put("origin", currentOrigin).put("configuration", currentConfig);
        }

        if (record.optBoolean("retry_pending") && !record.getString("origin").equals(currentOrigin)) {
            record.put("origin", currentOrigin)
                    .put("configuration", currentConfig)
                    .put("admission_uncertain", false)
                    .put("submission_key", UUID.randomUUID().toString());
            record.remove("job_id");
            record.remove("server_status");
            record.remove("stage");
        } else if (!record.getString("origin").equals(currentOrigin)) {
            Log.w(TAG, "advance: origin mismatch");
            store.consumeRequest(record, "retry_pending");
            updateWithError(AdSkipState.CONFIGURATION, "Server address changed", 0);
            return 0;
        }

        if (record.optBoolean("cancel_pending") && !record.has("job_id")) {
            forceCancelLocally();
            return 0;
        }

        if (record.optBoolean("retry_pending") && !AdSkipPreferences.isEnabled(context)) {
            store.consumeRequest(record, "retry_pending");
            return 0;
        }

        if (record.optBoolean("retry_pending") && record.optBoolean("admission_uncertain")
                && !record.has("job_id") && media != null && !AdSkipStore.signature(media).isEmpty()) {
            String currentHash = AdSkipStore.sha256(new File(media.getLocalFileUrl()));
            if (currentHash.equals(record.optString("sha256"))) {
                record.put("signature", AdSkipStore.signature(media)).put("local_invalid", false);
            } else {
                record.put("signature", AdSkipStore.signature(media))
                        .put("local_invalid", false)
                        .put("admission_uncertain", false)
                        .put("submission_key", UUID.randomUUID().toString());
                record.remove("sha256");
            }
        }

        if (record.optBoolean("admission_uncertain") && !record.has("job_id") && !current()) {
            store.consumeRequest(record, "retry_pending");
            updateWithError(AdSkipState.RECOVERY, "Original audio missing", 0);
            return 0;
        }

        if (!record.has("job_id") && !AdSkipDownloads.uploadAllowed(context)) {
            Log.i(TAG, "advance: network not allowed, deferring");
            update(AdSkipState.WAITING_NETWORK);
            return 60;
        }

        String token;
        try {
            token = AdSkipPreferences.token(context);
        } catch (IOException e) {
            throw new GeneralSecurityException("Credentials unavailable", e);
        }
        client = new AudioAdDetectClient(record.getString("origin"), token);

        if (record.optBoolean("retry_pending")) {
            handleRetryPending();
        }

        if (!record.has("job_id")) {
            long uploadDelay = uploadAudio(context);
            if (uploadDelay != Long.MIN_VALUE) {
                return uploadDelay;
            }
        } else if (record.optBoolean("cancel_pending") && !record.optBoolean("cancel_sent")) {
            sendCancel();
        } else {
            accept(client.status(record.getString("job_id")));
        }

        record.put("network_attempts", 0).put("next_attempt", 0);
        record.remove("last_error");
        record.remove("http_status");

        if ("COMPLETED".equals(record.getString("status"))) {
            return fetchAndStoreResult();
        }
        if (terminal(record.optString("status"))) {
            store.consumeRequest(record, "cancel_pending");
            persist();
            return 0;
        }
        int polls = Math.min(6, record.optInt("polls") + 1);
        long delay = Math.min(60, polls * 10L);
        record.put("polls", polls).put("next_attempt", System.currentTimeMillis() + delay * 1000L);
        persist();
        return delay;
    }

    private void handleRetryPending() throws IOException, JSONException {
        record.put("corrupt_record", false)
                .put("cancel_sent", false)
                .put("user_cancelled", false)
                .put("network_attempts", 0)
                .put("next_attempt", 0);
        record.remove("last_error");
        record.remove("http_status");
        String status = record.optString("status");
        String serverStatus = record.optString("server_status");
        store.consumeRequest(record, "retry_pending");
        if ("EXPIRED".equals(status) || ("INVALID".equals(status) && !isServerActive(serverStatus))) {
            resetForFreshSubmission();
            return;
        }
        if (record.has("job_id") && Arrays.asList("FAILED", "INTERRUPTED", "CANCELLED").contains(serverStatus)) {
            try {
                accept(client.action(record.getString("job_id"), "retry"));
            } catch (AudioAdDetectClient.ApiException e) {
                if (e.code == 404 || e.code == 409 || e.code == 410) {
                    resetForFreshSubmission();
                } else {
                    throw e;
                }
            }
            return;
        }
        update(AdSkipState.WAITING);
    }

    private void resetForFreshSubmission() throws JSONException, IOException {
        record.remove("job_id");
        record.remove("server_status");
        record.remove("stage");
        record.put("admission_uncertain", false)
                .put("polls", 0)
                .put("submission_key", UUID.randomUUID().toString());
        if (media != null && !AdSkipStore.signature(media).isEmpty()) {
            record.put("signature", AdSkipStore.signature(media));
        }
        update(AdSkipState.WAITING);
    }

    private long uploadAudio(Context context) throws IOException, JSONException {
        if (media == null || !media.localFileAvailable() || media.getLocalFileUrl() == null) {
            updateWithError(AdSkipState.UNSUPPORTED, "Audio file missing", 0);
            return 0;
        }
        File file = new File(media.getLocalFileUrl());
        if (!file.isFile() || file.length() == 0 || file.length() > MAX_FILE_BYTES) {
            updateWithError(AdSkipState.UNSUPPORTED,
                    file.length() > MAX_FILE_BYTES ? "File exceeds 256 MiB limit" : "Empty audio file", 0);
            return 0;
        }
        long duration = readDurationMs(file, media);
        if (duration <= 0 || duration > MAX_DURATION_MS) {
            updateWithError(AdSkipState.UNSUPPORTED,
                    duration > MAX_DURATION_MS ? "Audio exceeds 120 minute limit" : "Unknown audio duration", 0);
            return 0;
        }
        String hash = AdSkipStore.sha256(file);
        if (!current()) {
            Log.w(TAG, "advance: media signature changed after hashing, deferring");
            record.put("deferred_reason", "media_changed_during_hash");
            update(AdSkipState.WAITING);
            return 0;
        }
        record.remove("deferred_reason");
        if (record.has("sha256") && !hash.equals(record.getString("sha256"))) {
            if (record.optBoolean("admission_uncertain")) {
                record.put("local_invalid", true);
                updateWithError(AdSkipState.RECOVERY, "Audio changed before upload recovery", 0);
                return 0;
            }
            record.put("submission_key", UUID.randomUUID().toString());
        }
        record.put("sha256", hash).put("duration_ms", duration);
        if (isStopped() || (!record.optBoolean("admission_uncertain")
                && (!AdSkipPreferences.isEnabled(context) || media.getItem() == null
                || !DBReader.getQueueIDList().contains(media.getItem().getId())))) {
            Log.i(TAG, "advance: stopped or no longer queued/enabled, skipping upload");
            return 0;
        }
        long mediaId = record.optLong("media_id", -1);
        final long totalBytes = file.length();
        update(AdSkipState.UPLOADING);
        uploadingMediaId = mediaId;
        uploadingBytesSent = 0;
        uploadingTotalBytes = totalBytes;
        uploadCancelReason = null;
        uploading = client;
        final long uploadStartedAt = System.currentTimeMillis();
        final long[] lastProgressPost = {0L, -1L};
        boolean foregroundPromoted = tryPromoteForeground(0);
        PowerManager.WakeLock wakeLock = acquireUploadWakeLock(context);
        try {
            if (!AdSkipDownloads.uploadAllowed(context)) {
                Log.i(TAG, "advance: network disallowed at upload time, deferring");
                update(AdSkipState.WAITING_NETWORK);
                return 60;
            }
            Log.i(TAG, "advance: uploading " + totalBytes + " bytes to " + record.optString("origin"));
            accept(client.upload(file, hash, record.getString("submission_key"), () -> {
                uploadTransferredBytes = true;
                try {
                    record.put("admission_uncertain", true);
                    persist();
                } catch (IOException | JSONException e) {
                    Log.w(TAG, "Failed to persist admission uncertainty", e);
                }
            }, (bytesSent, total) -> {
                if (bytesSent > 0) {
                    uploadTransferredBytes = true;
                }
                uploadingBytesSent = bytesSent;
                uploadingTotalBytes = total;
                long now = System.currentTimeMillis();
                int percent = total > 0 ? (int) Math.min(100, (bytesSent * 100L) / total) : 0;
                if (percent != lastProgressPost[1] && (now - lastProgressPost[0] >= 1000L || percent == 100)) {
                    lastProgressPost[0] = now;
                    lastProgressPost[1] = percent;
                    if (foregroundPromoted) {
                        updateUploadNotification(percent);
                    }
                    EventBus.getDefault().post(new AdSkipEvent(mediaId));
                }
            }));
            return Long.MIN_VALUE;
        } catch (AudioAdDetectClient.ApiException e) {
            throw e;
        } catch (IOException e) {
            long elapsedSec = Math.max(0L, (System.currentTimeMillis() - uploadStartedAt) / 1000L);
            String cancelReason = uploadCancelReason;
            Log.w(TAG, "uploadAudio failed: type=" + e.getClass().getSimpleName()
                    + " msg=" + e.getMessage() + " cancelReason=" + cancelReason
                    + " sent=" + uploadingBytesSent + "/" + uploadingTotalBytes
                    + " elapsed=" + elapsedSec + "s", e);
            String described = describeIoError(e, cancelReason);
            if (uploadingBytesSent > 0 && uploadingTotalBytes > 0) {
                throw new IOException(described + " ("
                        + formatMegabytes(uploadingBytesSent) + " / "
                        + formatMegabytes(uploadingTotalBytes) + ", " + elapsedSec + "s)", e);
            }
            if (!described.equals(sanitizeError(e.getMessage()))) {
                throw new IOException(described, e);
            }
            throw e;
        } finally {
            releaseWakeLock(wakeLock);
            uploading = null;
            uploadingMediaId = -1;
            uploadingBytesSent = 0;
            uploadingTotalBytes = 0;
            uploadCancelReason = null;
        }
    }

    private void sendCancel() throws IOException, JSONException {
        try {
            accept(client.action(record.getString("job_id"), "cancel"));
        } catch (AudioAdDetectClient.ApiException exception) {
            if (exception.code != 409) {
                throw exception;
            }
            accept(client.status(record.getString("job_id")));
            if (!"COMPLETED".equals(record.optString("status")) && !terminal(record.optString("status"))) {
                throw exception;
            }
        }
        record.put("cancel_sent", true);
        if (!"COMPLETED".equals(record.optString("status")) && !terminal(record.optString("status"))) {
            update(AdSkipState.CANCELLING);
        }
    }

    private long fetchAndStoreResult() throws IOException, JSONException {
        if (!current() || record.optBoolean("local_invalid")) {
            store.consumeRequest(record, "cancel_pending");
            update(AdSkipState.CANCELLED);
            return 0;
        }
        JSONObject result = client.result(record.getString("job_id"));
        String hash = AdSkipStore.sha256(new File(media.getLocalFileUrl()));
        if (!current() || !hash.equals(record.getString("sha256"))) {
            record.put("local_invalid", true).put("cancel_pending", true);
            persist();
            return 0;
        }
        AdSkipResultParser.parse(result, record.getString("job_id"), hash, record.getLong("duration_ms"));
        record.put("result", result);
        store.consumeRequest(record, "cancel_pending");
        AdSkipState outcomeState = switch (result.getString("outcome")) {
            case "valid_empty" -> AdSkipState.EMPTY;
            case "degraded_fallback" -> AdSkipState.DEGRADED;
            default -> AdSkipState.READY;
        };
        update(outcomeState);
        return 0;
    }

    private long handleApiException(AudioAdDetectClient.ApiException e) {
        if (e.code == 401 || e.code == 403) {
            updateWithError(AdSkipState.CREDENTIALS, "HTTP " + e.code, e.code);
            return 0;
        }
        if (e.code == 413 || e.code == 422) {
            updateWithError(AdSkipState.UNSUPPORTED, "HTTP " + e.code, e.code);
            return 0;
        }
        if (e.code == 404 || e.code == 410) {
            if (record != null && record.optBoolean("cancel_pending")) {
                forceCancelLocally();
                return 0;
            }
            updateWithError(AdSkipState.EXPIRED, "HTTP " + e.code, e.code);
            return 0;
        }
        if (e.code == 408) {
            return unavailable(e.retryAfterSeconds, "HTTP 408 (upload timeout)",
                    true, MAX_UPLOAD_TRANSFER_ATTEMPTS);
        }
        if (e.code == 429) {
            return unavailable(e.retryAfterSeconds, "HTTP 429", false, MAX_SERVER_ERROR_ATTEMPTS);
        }
        if (e.code == 502 || e.code == 503 || e.code == 504) {
            return unavailable(e.retryAfterSeconds, "HTTP " + e.code,
                    uploadTransferredBytes, MAX_UPLOAD_TRANSFER_ATTEMPTS);
        }
        if (e.code >= 500) {
            return unavailable(e.retryAfterSeconds, "HTTP " + e.code, true, MAX_SERVER_ERROR_ATTEMPTS);
        }
        updateWithError(AdSkipState.INVALID, "HTTP " + e.code, e.code);
        return 0;
    }

    private long readDurationMs(File file, FeedMedia feedMedia) {
        try (MediaMetadataRetrieverCompat retriever = new MediaMetadataRetrieverCompat()) {
            retriever.setDataSource(file.getAbsolutePath());
            String raw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (raw != null && !raw.trim().isEmpty()) {
                return Long.parseLong(raw.trim());
            }
        } catch (Exception expected) {
            Log.w(TAG, "MediaMetadataRetriever duration read failed");
        }
        return feedMedia.getDuration();
    }

    private void accept(JSONObject response) throws JSONException, IOException {
        String jobId = response.getString("job_id");
        String status = response.getString("status");
        if (jobId.trim().isEmpty()
                || !Arrays.asList("queued", "running", "completed", "failed", "interrupted", "cancelled")
                .contains(status)
                || (record.has("job_id") && !jobId.equals(record.getString("job_id")))) {
            throw new JSONException("Invalid job response");
        }
        if (response.has("media_sha256") && !response.isNull("media_sha256")
                && !record.getString("sha256").equals(response.getString("media_sha256"))) {
            throw new JSONException("Invalid job hash");
        }
        String normalized = status.toUpperCase(Locale.ROOT);
        record.put("job_id", jobId)
                .put("status", normalized)
                .put("server_status", normalized)
                .put("admission_uncertain", false);
        record.put("stage", response.isNull("stage") ? "" : response.optString("stage", ""));
        persist();
    }

    private boolean current() throws JSONException {
        FeedMedia latest = DBReader.getFeedMedia(record.getLong("media_id"));
        return latest != null && record.getString("signature").equals(AdSkipStore.signature(latest));
    }

    private void persist() throws JSONException, IOException {
        if (!current() && record.has("job_id") && !terminal(record.optString("status"))) {
            record.remove("result");
            record.put("local_invalid", true).put("cancel_pending", true);
        }
        store.save(record, record.getString("generation"));
    }

    private boolean isRecordSuperseded() {
        if (record == null) {
            return true;
        }
        try {
            JSONObject latest = store.read(record.getLong("media_id"));
            if (latest == null) {
                return true;
            }
            return !latest.getString("generation").equals(record.getString("generation"));
        } catch (IOException | JSONException e) {
            return false;
        }
    }

    private void forceCancelLocally() {
        if (record == null) {
            return;
        }
        try {
            record.put("admission_uncertain", false)
                    .put("user_cancelled", true)
                    .put("download_suppressed", true)
                    .put("next_attempt", 0)
                    .put("network_attempts", 0);
            record.remove("last_error");
            record.remove("http_status");
            store.consumeRequest(record, "cancel_pending");
            update(AdSkipState.CANCELLED);
        } catch (IOException | JSONException expected) {
            return;
        }
    }

    private void update(AdSkipState state) {
        updateWithError(state, null, 0);
    }

    private void updateWithError(AdSkipState state, String error, int httpStatus) {
        if (record == null) {
            return;
        }
        try {
            record.put("status", state.name());
            if (error != null && !error.isEmpty()) {
                record.put("last_error", error);
            }
            if (httpStatus > 0) {
                record.put("http_status", httpStatus);
            }
            persist();
            EventBus.getDefault().post(new AdSkipEvent(record.optLong("media_id", -1)));
        } catch (IOException | JSONException expected) {
            return;
        }
    }

    private long unavailable(long retryAfter, String error, boolean failAfterMaxAttempts, int maxAttempts) {
        if (record == null || isStopped() || isRecordSuperseded()) {
            return 0;
        }
        try {
            int attempts = record.optInt("network_attempts") + 1;
            if (record.optBoolean("cancel_pending")) {
                if (attempts >= MAX_CANCEL_ATTEMPTS) {
                    forceCancelLocally();
                    return 0;
                }
                long delay = Math.max(Math.min(MAX_RETRY_AFTER_SECONDS, retryAfter), 15L);
                record.put("network_attempts", attempts)
                        .put("next_attempt", System.currentTimeMillis() + delay * 1000L);
                updateWithError(AdSkipState.CANCELLING, error, 0);
                return delay;
            }
            long minBackoff = uploadTransferredBytes ? 30L : 15L;
            long backoff = Math.min(MAX_UNAVAILABLE_BACKOFF_SECONDS, minBackoff << Math.min(attempts - 1, 6));
            long delay = Math.max(Math.min(MAX_RETRY_AFTER_SECONDS, retryAfter), backoff);
            boolean giveUp = failAfterMaxAttempts && attempts >= maxAttempts;
            record.put("network_attempts", attempts)
                    .put("next_attempt", giveUp ? 0 : System.currentTimeMillis() + delay * 1000L);
            updateWithError(giveUp ? AdSkipState.FAILED : AdSkipState.UNAVAILABLE, error, 0);
            return giveUp ? 0 : delay;
        } catch (JSONException e) {
            updateWithError(AdSkipState.INVALID, sanitizeError(e.getMessage()), 0);
            return 0;
        }
    }

    private static long waitSeconds(JSONObject saved, long now) {
        long nextAttempt = saved.optLong("next_attempt", 0);
        if (nextAttempt <= now) {
            return 0;
        }
        return (nextAttempt - now + 999L) / 1000L;
    }

    private static long mergeDelay(long first, long second) {
        if (first < 0) {
            return second;
        }
        if (second < 0) {
            return first;
        }
        return Math.min(first, second);
    }

    private static String sanitizeError(String message) {
        if (message == null || message.trim().isEmpty()) {
            return "Connection error";
        }
        String trimmed = message.replace('\n', ' ').replace('\r', ' ').trim();
        return trimmed.length() > 120 ? trimmed.substring(0, 120) : trimmed;
    }

    private static String describeIoError(IOException e, String cancelReason) {
        String message = sanitizeError(e.getMessage());
        if (cancelReason != null && !cancelReason.isEmpty()) {
            return message + " [" + cancelReason + "]";
        }
        if (e.getClass() != IOException.class) {
            return e.getClass().getSimpleName() + ": " + message;
        }
        return message;
    }

    private boolean tryPromoteForeground(int percent) {
        try {
            setForegroundAsync(createUploadForegroundInfo(percent)).get();
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            Log.d(TAG, "Foreground upload promotion unavailable: " + e.getMessage());
            return false;
        }
    }

    private Notification createUploadNotification(int percent) {
        Context context = getApplicationContext();
        String title = context.getString(R.string.ad_skip_title);
        String text = percent >= 0
                ? context.getString(R.string.ad_skip_indicator_upload_progress, percent)
                : context.getString(R.string.ad_skip_stage_upload);
        return new NotificationCompat.Builder(context, NotificationUtils.CHANNEL_ID_DOWNLOADING)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_notification_sync)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setProgress(100, Math.max(0, percent), percent < 0)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .build();
    }

    private ForegroundInfo createUploadForegroundInfo(int percent) {
        Notification notification = createUploadNotification(percent);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return new ForegroundInfo(R.id.notification_ad_skip_upload, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        }
        return new ForegroundInfo(R.id.notification_ad_skip_upload, notification);
    }

    private void updateUploadNotification(int percent) {
        Context context = getApplicationContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(R.id.notification_ad_skip_upload, createUploadNotification(percent));
        }
    }

    private static PowerManager.WakeLock acquireUploadWakeLock(Context context) {
        try {
            PowerManager powerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            if (powerManager == null) {
                return null;
            }
            PowerManager.WakeLock wakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "AntennaPod:AdSkipUpload");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(UPLOAD_WAKELOCK_TIMEOUT_MS);
            return wakeLock;
        } catch (Exception e) {
            Log.d(TAG, "Upload wake lock unavailable: " + e.getMessage());
            return null;
        }
    }

    private static void releaseWakeLock(PowerManager.WakeLock wakeLock) {
        if (wakeLock != null) {
            try {
                if (wakeLock.isHeld()) {
                    wakeLock.release();
                }
            } catch (Exception e) {
                Log.d(TAG, "Failed to release upload wake lock: " + e.getMessage());
            }
        }
    }

    @NonNull
    @Override
    public ListenableFuture<ForegroundInfo> getForegroundInfoAsync() {
        return Futures.immediateFuture(createUploadForegroundInfo(-1));
    }

    private static boolean isServerTerminal(String serverStatus) {
        return Arrays.asList("COMPLETED", "FAILED", "INTERRUPTED", "CANCELLED").contains(serverStatus);
    }

    private static boolean isServerActive(String serverStatus) {
        return Arrays.asList("QUEUED", "RUNNING", "COMPLETED").contains(serverStatus);
    }

    private static boolean terminal(String status) {
        return Arrays.asList("READY", "EMPTY", "DEGRADED", "FAILED", "INTERRUPTED", "CANCELLED",
                "INVALID", "UNSUPPORTED", "EXPIRED", "CREDENTIALS", "CONFIGURATION", "RECOVERY").contains(status);
    }

    public static boolean isUploading(long mediaId) {
        return uploading != null && uploadingMediaId == mediaId;
    }

    public static int uploadPercent(long mediaId) {
        if (!isUploading(mediaId) || uploadingTotalBytes <= 0) {
            return -1;
        }
        return (int) Math.min(100, (uploadingBytesSent * 100L) / uploadingTotalBytes);
    }

    public static long uploadBytesSent(long mediaId) {
        return isUploading(mediaId) ? uploadingBytesSent : 0;
    }

    public static long uploadTotalBytes(long mediaId) {
        return isUploading(mediaId) ? uploadingTotalBytes : 0;
    }

    private static String formatMegabytes(long bytes) {
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    static boolean isRunning() {
        return WORK_LOCK.isLocked();
    }

    static void stopUpload() {
        stopUpload("stopped");
    }

    static void stopUpload(String reason) {
        AudioAdDetectClient active = uploading;
        if (active != null) {
            uploadCancelReason = reason;
            Log.i(TAG, "stopUpload: reason=" + reason + " media=" + uploadingMediaId);
            active.cancel();
        }
    }

    public static void stopUploadFor(long mediaId) {
        AudioAdDetectClient active = uploading;
        if (active != null && uploadingMediaId == mediaId) {
            uploadCancelReason = "media_cancelled";
            Log.i(TAG, "stopUploadFor: media=" + mediaId);
            active.cancel();
        }
    }

    private int currentStopReason() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                ? getStopReason() : WorkInfo.STOP_REASON_UNKNOWN;
    }

    @Override
    public void onStopped() {
        int stopReason = currentStopReason();
        Log.w(TAG, "onStopped: stopReason=" + stopReason + " media=" + uploadingMediaId);
        AudioAdDetectClient active = client;
        if (active != null) {
            uploadCancelReason = "worker_stopped:" + stopReason;
            active.cancel();
        }
    }
}
