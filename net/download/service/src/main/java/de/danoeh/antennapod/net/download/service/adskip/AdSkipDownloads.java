package de.danoeh.antennapod.net.download.service.adskip;

import android.content.Context;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import de.danoeh.antennapod.event.adskip.AdSkipEvent;
import de.danoeh.antennapod.model.feed.FeedItem;
import de.danoeh.antennapod.model.feed.FeedMedia;
import de.danoeh.antennapod.model.playback.MediaType;
import de.danoeh.antennapod.net.common.NetworkUtils;
import de.danoeh.antennapod.net.download.serviceinterface.DownloadServiceInterface;
import de.danoeh.antennapod.storage.database.DBReader;
import de.danoeh.antennapod.storage.database.adskip.AdSkipStore;
import de.danoeh.antennapod.storage.preferences.AdSkipPreferences;
import de.danoeh.antennapod.storage.preferences.UserPreferences;
import org.greenrobot.eventbus.EventBus;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutionException;

final class AdSkipDownloads {
    private static final long STARTUP_GRACE_MS = 60_000L;

    private AdSkipDownloads() {
    }

    static boolean allowed(Context context) {
        return NetworkUtils.isEpisodeDownloadAllowed()
                && uploadAllowed(context);
    }

    static boolean uploadAllowed(Context context) {
        return AdSkipPreferences.mobileData(context) || !NetworkUtils.isNetworkRestricted();
    }

    static boolean reconcile(Context context, AdSkipStore store, List<FeedItem> queue, long[] resume)
            throws IOException, JSONException {
        if (!AdSkipPreferences.isEnabled(context)) {
            return false;
        }
        boolean pending = false;
        String origin = AdSkipPreferences.origin(context);
        String configuration = AdSkipPreferences.generation(context);
        for (FeedItem item : queue) {
            FeedMedia media = item.getMedia();
            if (media == null || media.getMediaType() != MediaType.AUDIO
                    || !AdSkipStore.signature(media).isEmpty()) {
                continue;
            }
            JSONObject record;
            try {
                record = store.readForMedia(media, origin, configuration);
            } catch (IOException | JSONException e) {
                continue;
            }
            if (record == null) {
                record = store.create(media, origin, configuration);
                store.save(record, null);
            }
            if (record.has("job_id") || record.optBoolean("admission_uncertain")
                    || ("INVALID".equals(record.optString("status")) && !record.optBoolean("retry_pending"))) {
                continue;
            }
            if (media.getDownloadUrl() == null || media.getDownloadUrl().trim().isEmpty()) {
                if (!"UNSUPPORTED".equals(record.optString("status"))) {
                    record.put("status", "UNSUPPORTED").put("last_error", "Missing download URL");
                    store.save(record, record.getString("generation"));
                    EventBus.getDefault().post(new AdSkipEvent(media.getId()));
                }
                continue;
            }
            boolean resumed = false;
            for (long id : resume) {
                if (id == media.getId()) {
                    resumed = true;
                    break;
                }
            }
            if (resumed && (record.optBoolean("download_suppressed") || record.optBoolean("user_cancelled"))) {
                record.put("download_requested", false)
                        .put("download_suppressed", false)
                        .put("user_cancelled", false);
                record.remove("last_error");
            }
            if (record.optBoolean("cancel_pending")) {
                record.put("download_suppressed", true)
                        .put("user_cancelled", true)
                        .put("status", "CANCELLED");
                store.consumeRequest(record, "cancel_pending");
            }
            if (record.optBoolean("retry_pending")) {
                record.put("download_requested", false)
                        .put("download_suppressed", false)
                        .put("user_cancelled", false);
                record.remove("last_error");
                store.consumeRequest(record, "retry_pending");
            }
            String policy = AdSkipPreferences.mobileData(context) + ":"
                    + UserPreferences.isAllowMobileEpisodeDownload();
            if (record.has("download_policy") && !policy.equals(record.optString("download_policy"))
                    && !record.optBoolean("download_suppressed") && !record.optBoolean("user_cancelled")) {
                record.put("download_requested", false);
            }
            record.put("download_policy", policy);
            String previous = record.optString("status");
            if ("CANCELLED".equals(previous) && record.optBoolean("user_cancelled")) {
                store.save(record, record.getString("generation"));
                continue;
            }
            if (record.optBoolean("download_suppressed")) {
                record.put("status", "DOWNLOAD_FAILED");
            } else if (!allowed(context)) {
                record.put("status", "WAITING_NETWORK");
                pending = true;
            } else if (record.optBoolean("download_requested")) {
                pending |= checkRequestedDownload(context, media, record);
            } else {
                record.put("download_requested", true)
                        .put("download_requested_at", System.currentTimeMillis())
                        .put("status", "WAITING_DOWNLOAD");
                record.remove("last_error");
                store.save(record, null);
                DownloadServiceInterface.get().download(context, item, AdSkipPreferences.mobileData(context));
                pending = true;
            }
            store.save(record, record.getString("generation"));
            if (!previous.equals(record.optString("status"))) {
                EventBus.getDefault().post(new AdSkipEvent(media.getId()));
            }
        }
        return pending;
    }

    private static boolean checkRequestedDownload(Context context, FeedMedia media, JSONObject record)
            throws IOException, JSONException {
        try {
            List<WorkInfo> work = WorkManager.getInstance(context)
                    .getWorkInfosForUniqueWork(media.getDownloadUrl()).get();
            boolean active = false;
            boolean succeeded = false;
            boolean failed = false;
            boolean cancelled = false;
            for (WorkInfo info : work) {
                WorkInfo.State state = info.getState();
                if (!state.isFinished()) {
                    active = true;
                } else if (state == WorkInfo.State.SUCCEEDED) {
                    succeeded = true;
                } else if (state == WorkInfo.State.FAILED) {
                    failed = true;
                } else if (state == WorkInfo.State.CANCELLED) {
                    cancelled = true;
                }
            }
            if (active) {
                record.put("status", "WAITING_DOWNLOAD");
                return true;
            }
            if (succeeded) {
                FeedMedia latest = DBReader.getFeedMedia(media.getId());
                String latestSignature = AdSkipStore.signature(latest);
                if (!latestSignature.isEmpty()) {
                    record.put("signature", latestSignature)
                            .put("download_requested", false)
                            .put("download_suppressed", false)
                            .put("status", "WAITING");
                    return false;
                }
                if (System.currentTimeMillis() - record.optLong("download_requested_at") <= STARTUP_GRACE_MS) {
                    record.put("status", "WAITING_DOWNLOAD");
                    return true;
                }
                record.put("download_suppressed", true)
                        .put("status", "DOWNLOAD_FAILED")
                        .put("last_error", "Downloaded audio unavailable");
                return false;
            }
            if (failed || cancelled
                    || System.currentTimeMillis() - record.optLong("download_requested_at") > STARTUP_GRACE_MS) {
                record.put("download_suppressed", true)
                        .put("status", "DOWNLOAD_FAILED")
                        .put("last_error", failed ? "Episode download failed"
                                : cancelled ? "Episode download cancelled" : "Episode download did not start");
                return false;
            }
            record.put("status", "WAITING_DOWNLOAD");
            return true;
        } catch (ExecutionException e) {
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Download reconciliation interrupted", e);
        }
    }
}
