package de.danoeh.antennapod.ui.adskip;

import android.content.Context;
import android.widget.Toast;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import de.danoeh.antennapod.R;
import de.danoeh.antennapod.event.adskip.AdSkipEvent;
import de.danoeh.antennapod.model.adskip.AdSkipState;
import de.danoeh.antennapod.model.feed.FeedMedia;
import de.danoeh.antennapod.net.common.NetworkUtils;
import de.danoeh.antennapod.net.download.service.adskip.AdSkipCoordinator;
import de.danoeh.antennapod.net.download.service.adskip.AdSkipWorker;
import de.danoeh.antennapod.storage.database.adskip.AdSkipStore;
import de.danoeh.antennapod.storage.preferences.AdSkipPreferences;
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.schedulers.Schedulers;
import org.greenrobot.eventbus.EventBus;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.Arrays;
import java.util.Locale;

public final class AdSkipStatusDialog {
    private AdSkipStatusDialog() {
    }

    public static void show(Context context, FeedMedia media) {
        AdSkipStore store = new AdSkipStore(context);
        Single.fromCallable(() -> {
            JSONObject record;
            try {
                record = store.read(media.getId());
            } catch (Exception e) {
                record = new JSONObject().put("status", "INVALID").put("corrupt_record", true);
            }
            if (record == null) {
                record = new JSONObject().put("status", "WAITING");
            }
            if ("UPLOADING".equals(record.optString("status")) && !AdSkipWorker.isUploading(media.getId())) {
                record.put("status", "WAITING");
            }
            return record.put("background_work_state", AdSkipCoordinator.workState(context));
        }).subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread()).subscribe(record -> {
            int message = record.optBoolean("corrupt_record") ? R.string.ad_skip_corrupt_record
                    : message(record);
            String stage = record.optString("stage", "");
            String text = context.getString(message);
            if (!stage.trim().isEmpty() && !"null".equals(stage) && stage.matches("[a-zA-Z0-9_ -]{1,80}")) {
                text = context.getString(R.string.ad_skip_status_stage, text, stage);
            }
            String detail = detail(context, media, record);
            if (detail != null && !detail.isEmpty()) {
                text = text + "\n\n" + detail;
            }
            String status = record.optString("status");
            boolean hasValidResult = record.has("result")
                    && Arrays.asList("READY", "EMPTY", "DEGRADED").contains(status)
                    && record.optString("signature", "").equals(AdSkipStore.signature(media));
            boolean canCancel = record.has("media_id") && !hasValidResult
                    && !Arrays.asList("CANCELLED", "READY", "EMPTY", "DEGRADED").contains(status);
            MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.ad_skip_title)
                    .setMessage(text)
                    .setPositiveButton(android.R.string.ok, null);
            if (!hasValidResult) {
                builder.setNeutralButton(R.string.retry_label,
                        (dialog, which) -> request(context, store, media, false));
            }
            if (canCancel) {
                builder.setNegativeButton(R.string.ad_skip_cancel_analysis,
                        (dialog, which) -> request(context, store, media, true));
            }
            builder.show();
        }, error -> Toast.makeText(context, R.string.ad_skip_invalid, Toast.LENGTH_LONG).show());
    }

    private static void request(Context context, AdSkipStore store, FeedMedia media, boolean cancel) {
        Context appContext = context.getApplicationContext();
        Single.fromCallable(() -> {
            if (cancel) {
                store.cancel(media.getId());
                AdSkipWorker.stopUploadFor(media.getId());
            } else {
                store.requestForMedia(media, AdSkipPreferences.origin(appContext),
                        AdSkipPreferences.generation(appContext), false);
            }
            return true;
        }).subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread()).subscribe(ignored -> {
            EventBus.getDefault().post(new AdSkipEvent(media.getId()));
            AdSkipCoordinator.scheduleNow(appContext);
            Toast.makeText(context, R.string.ad_skip_request_saved, Toast.LENGTH_SHORT).show();
        }, error -> Toast.makeText(context, R.string.ad_skip_invalid, Toast.LENGTH_LONG).show());
    }

    private static String detail(Context context, FeedMedia media, JSONObject record) {
        final String status = record.optString("status");
        StringBuilder sb = new StringBuilder();
        if (record.has("result")) {
            JSONObject result = record.optJSONObject("result");
            JSONArray ranges = result == null ? null : result.optJSONArray("ranges");
            if (ranges != null) {
                sb.append(context.getString(R.string.ad_skip_detail_ranges, ranges.length()));
            }
            return sb.toString().trim();
        }
        if (AdSkipWorker.isUploading(media.getId())) {
            int percent = AdSkipWorker.uploadPercent(media.getId());
            if (percent >= 0) {
                String sent = String.format(Locale.US, "%.1f MB",
                        AdSkipWorker.uploadBytesSent(media.getId()) / (1024.0 * 1024.0));
                String total = String.format(Locale.US, "%.1f MB",
                        AdSkipWorker.uploadTotalBytes(media.getId()) / (1024.0 * 1024.0));
                sb.append(context.getString(R.string.ad_skip_detail_upload_progress, sent, total, percent))
                        .append("\n");
            }
        }
        String lastError = record.optString("last_error", "");
        if (!lastError.isEmpty()) {
            sb.append(context.getString(R.string.ad_skip_detail_last_error, lastError)).append("\n");
        }
        long nextAttempt = record.optLong("next_attempt", 0);
        long remainingMs = nextAttempt - System.currentTimeMillis();
        if (remainingMs > 1000 && ("UNAVAILABLE".equals(status) || "QUEUED".equals(status)
                || "RUNNING".equals(status))) {
            sb.append(context.getString(R.string.ad_skip_detail_next_retry,
                    formatDuration(remainingMs))).append("\n");
        }
        if ("media_changed_during_hash".equals(record.optString("deferred_reason"))) {
            sb.append(context.getString(R.string.ad_skip_detail_media_changed)).append("\n");
        }
        if (!AdSkipPreferences.isEnabled(context)) {
            sb.append(context.getString(R.string.ad_skip_detail_disabled)).append("\n");
        }
        sb.append(context.getString(R.string.ad_skip_detail_origin, AdSkipPreferences.origin(context)));
        sb.append("\n").append(context.getString(AdSkipPreferences.hasToken(context)
                ? R.string.ad_skip_detail_token_ok : R.string.ad_skip_detail_token_missing));
        sb.append("\n").append(context.getString(R.string.ad_skip_detail_work_state,
                record.optString("background_work_state", "UNKNOWN")));
        boolean downloaded = !AdSkipStore.signature(media).isEmpty();
        boolean uploadAllowed = AdSkipPreferences.mobileData(context) || !NetworkUtils.isNetworkRestricted();
        int networkLabel;
        if (downloaded) {
            networkLabel = uploadAllowed ? R.string.ad_skip_detail_network_ok : R.string.ad_skip_detail_network_blocked;
        } else if (!uploadAllowed) {
            networkLabel = R.string.ad_skip_detail_network_blocked;
        } else if (!NetworkUtils.isEpisodeDownloadAllowed()) {
            networkLabel = R.string.ad_skip_detail_download_network_blocked;
        } else {
            networkLabel = R.string.ad_skip_detail_network_ok;
        }
        sb.append("\n").append(context.getString(networkLabel));
        return sb.toString().trim();
    }

    private static String formatDuration(long millis) {
        long seconds = (millis + 999L) / 1000L;
        if (seconds < 60) {
            return String.format(Locale.US, "%ds", seconds);
        }
        long minutes = seconds / 60;
        long rem = seconds % 60;
        return rem == 0 ? String.format(Locale.US, "%dm", minutes)
                : String.format(Locale.US, "%dm %ds", minutes, rem);
    }

    private static int message(JSONObject record) {
        try {
            return switch (AdSkipState.valueOf(record.optString("status"))) {
                case WAITING_DOWNLOAD -> R.string.ad_skip_waiting_download;
                case WAITING_NETWORK -> R.string.ad_skip_waiting_network;
                case DOWNLOAD_FAILED -> R.string.ad_skip_download_failed;
                case RECOVERY -> R.string.ad_skip_recovery;
                case WAITING -> record.has("job_id") ? R.string.ad_skip_waiting_job : R.string.ad_skip_waiting;
                case UPLOADING -> R.string.ad_skip_uploading;
                case QUEUED -> R.string.ad_skip_queued;
                case RUNNING -> R.string.ad_skip_running;
                case COMPLETED -> R.string.ad_skip_fetching;
                case READY -> R.string.ad_skip_ready;
                case EMPTY -> R.string.ad_skip_empty;
                case DEGRADED -> R.string.ad_skip_degraded;
                case UNAVAILABLE -> R.string.ad_skip_unavailable;
                case CREDENTIALS -> R.string.ad_skip_credentials;
                case UNSUPPORTED -> R.string.ad_skip_unsupported;
                case FAILED -> R.string.ad_skip_failed;
                case INTERRUPTED -> R.string.ad_skip_interrupted;
                case CANCELLED -> R.string.ad_skip_cancelled;
                case CANCELLING -> R.string.ad_skip_cancelling;
                case EXPIRED -> R.string.ad_skip_expired;
                case CONFIGURATION -> R.string.ad_skip_configuration;
                default -> R.string.ad_skip_invalid;
            };
        } catch (IllegalArgumentException e) {
            return R.string.ad_skip_invalid;
        }
    }
}
