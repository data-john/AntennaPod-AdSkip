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
import org.greenrobot.eventbus.EventBus;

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
}
