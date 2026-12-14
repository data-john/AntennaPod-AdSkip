package de.danoeh.antennapod.ui.adskip;

import android.content.Context;
import android.os.Bundle;
import android.view.Menu;
import android.view.MenuItem;
import androidx.annotation.Nullable;
import de.danoeh.antennapod.R;
import de.danoeh.antennapod.event.adskip.AdSkipPlaybackEvent;
import de.danoeh.antennapod.model.feed.FeedMedia;
import de.danoeh.antennapod.playback.service.PlaybackController;
import de.danoeh.antennapod.playback.service.internal.MediaLibrarySessionCallback;
import de.danoeh.antennapod.storage.database.adskip.AdSkipStore;
import de.danoeh.antennapod.storage.preferences.AdSkipPreferences;
import org.greenrobot.eventbus.EventBus;
import org.json.JSONArray;
import org.json.JSONObject;

public final class AdSkipPlayerMenu {
    private AdSkipPlayerMenu() {
    }

    public static void onPrepare(@Nullable Menu menu, @Nullable FeedMedia currentMedia) {
        AdSkipPlaybackEvent event = EventBus.getDefault().getStickyEvent(AdSkipPlaybackEvent.class);
        if (event != null) {
            onPlaybackEvent(menu, currentMedia, event);
        }
    }

    public static void onPlaybackEvent(@Nullable Menu menu, @Nullable FeedMedia currentMedia,
            AdSkipPlaybackEvent event) {
        if (menu == null) {
            return;
        }
        MenuItem skipItem = menu.findItem(R.id.ad_skip_manual);
        if (skipItem != null) {
            skipItem.setVisible(currentMedia != null && event.mediaId == currentMedia.getId() && event.canSkip);
        }
    }

    public static boolean onMenuItemClick(Context context, int itemId, @Nullable FeedMedia currentMedia) {
        if (itemId == R.id.ad_skip_status && currentMedia != null) {
            AdSkipStatusDialog.show(context, currentMedia);
            return true;
        }
        if (itemId == R.id.ad_skip_manual) {
            PlaybackController.bindToMedia3Service(context, controller ->
                    controller.sendCustomCommand(MediaLibrarySessionCallback.SESSION_COMMAND_SKIP_AD, Bundle.EMPTY));
            return true;
        }
        return false;
    }

    @Nullable
    public static float[] loadSkipSegments(Context context, @Nullable FeedMedia media) {
        if (media == null || !AdSkipPreferences.isEnabled(context)) {
            return null;
        }
        String signature = AdSkipStore.signature(media);
        if (signature.isEmpty()) {
            return null;
        }
        try {
            JSONObject record = new AdSkipStore(context).read(media.getId());
            if (record == null || !record.has("result") || !signature.equals(record.optString("signature"))) {
                return null;
            }
            JSONObject result = record.getJSONObject("result");
            long durationMs = result.optLong("duration_ms", 0);
            JSONArray ranges = result.optJSONArray("ranges");
            if (durationMs <= 0 || ranges == null || ranges.length() == 0) {
                return null;
            }
            float[] segments = new float[ranges.length() * 2];
            int count = 0;
            for (int i = 0; i < ranges.length(); i++) {
                JSONObject range = ranges.getJSONObject(i);
                long startMs = range.optLong("start_ms", -1);
                long endMs = range.optLong("end_ms", -1);
                if (startMs >= 0 && endMs > startMs) {
                    segments[count++] = startMs / (float) durationMs;
                    segments[count++] = Math.min(endMs, durationMs) / (float) durationMs;
                }
            }
            if (count == 0) {
                return null;
            }
            if (count == segments.length) {
                return segments;
            }
            float[] trimmed = new float[count];
            System.arraycopy(segments, 0, trimmed, 0, count);
            return trimmed;
        } catch (Exception ignored) {
            return null;
        }
    }
}
