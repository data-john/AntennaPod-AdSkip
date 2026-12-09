package de.danoeh.antennapod.playback.service.adskip;

import android.content.Context;
import android.media.MediaMetadataRetriever;
import androidx.annotation.Nullable;
import de.danoeh.antennapod.model.MediaMetadataRetrieverCompat;
import de.danoeh.antennapod.model.adskip.AdSkipRanges;
import de.danoeh.antennapod.model.feed.FeedMedia;
import de.danoeh.antennapod.net.common.adskip.AdSkipResultParser;
import de.danoeh.antennapod.storage.database.DBReader;
import de.danoeh.antennapod.storage.database.adskip.AdSkipStore;
import org.json.JSONObject;
import java.io.File;

public final class AdSkipPlayback {
    private AdSkipPlayback() {
    }

    @Nullable
    public static AdSkipRanges load(Context context, long mediaId) {
        try {
            FeedMedia media = DBReader.getFeedMedia(mediaId);
            String signature = AdSkipStore.signature(media);
            if (media == null || signature.isEmpty()) {
                return null;
            }
            AdSkipStore store = new AdSkipStore(context);
            JSONObject record = store.read(mediaId);
            if (record == null || !record.has("result") || !signature.equals(record.getString("signature"))) {
                return null;
            }
            String hash = AdSkipStore.sha256(new File(media.getLocalFileUrl()));
            long duration = readDurationMs(media);
            if (duration <= 0) {
                return null;
            }
            FeedMedia latest = DBReader.getFeedMedia(mediaId);
            if (latest == null || !signature.equals(AdSkipStore.signature(latest))) {
                return null;
            }
            return AdSkipResultParser.parse(record.getJSONObject("result"),
                    record.getString("job_id"), hash, duration);
        } catch (Exception e) {
            return null;
        }
    }

    private static long readDurationMs(FeedMedia media) {
        try (MediaMetadataRetrieverCompat retriever = new MediaMetadataRetrieverCompat()) {
            retriever.setDataSource(media.getLocalFileUrl());
            String raw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (raw != null && !raw.trim().isEmpty()) {
                return Long.parseLong(raw.trim());
            }
        } catch (Exception expected) {
            return media.getDuration();
        }
        return media.getDuration();
    }
}
