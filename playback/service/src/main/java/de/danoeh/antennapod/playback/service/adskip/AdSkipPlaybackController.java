package de.danoeh.antennapod.playback.service.adskip;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.DeviceInfo;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import de.danoeh.antennapod.event.adskip.AdSkipEvent;
import de.danoeh.antennapod.event.adskip.AdSkipPlaybackEvent;
import de.danoeh.antennapod.model.adskip.AdSkipRanges;
import de.danoeh.antennapod.model.feed.FeedMedia;
import de.danoeh.antennapod.storage.database.adskip.AdSkipStore;
import de.danoeh.antennapod.storage.preferences.AdSkipPreferences;
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Observable;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.schedulers.Schedulers;
import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;
import java.io.File;
import java.util.concurrent.TimeUnit;

public final class AdSkipPlaybackController {
    private static final int FILE_EVENTS = FileObserver.MODIFY | FileObserver.CLOSE_WRITE
            | FileObserver.DELETE_SELF | FileObserver.MOVE_SELF;

    private final Context context;
    private final Player player;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private FeedMedia currentMedia;
    private Disposable loader;
    private Disposable timer;
    private AdSkipRanges ranges;
    private String signature;
    private FileObserver fileObserver;
    private long generation;
    private long seekTarget = -1;
    private long seekTime;
    private boolean available;

    public AdSkipPlaybackController(Context context, Player player) {
        this.context = context;
        this.player = player;
        EventBus.getDefault().register(this);
    }

    public void setMedia(@Nullable FeedMedia media) {
        if (media == null) {
            currentMedia = null;
            clear();
            return;
        }
        String currentSig = AdSkipStore.signature(media);
        if (currentMedia != null && currentMedia.getId() == media.getId()
                && (ranges != null || loader != null)
                && signature != null && !currentSig.isEmpty() && signature.equals(currentSig)
                && AdSkipPreferences.isEnabled(context)) {
            currentMedia = media;
            updateTimer();
            check(false);
            return;
        }
        currentMedia = media;
        refresh();
    }

    public void onMediaItemTransition(@Nullable MediaItem mediaItem) {
        if (mediaItem == null || currentMedia == null
                || !String.valueOf(currentMedia.getId()).equals(mediaItem.mediaId)) {
            currentMedia = null;
            clear();
            return;
        }
        if (ranges == null && loader == null) {
            refresh();
            return;
        }
        updateTimer();
        check(false);
    }

    public void onPositionDiscontinuity(long newPositionMs) {
        if (seekTarget >= 0 && newPositionMs >= seekTarget) {
            seekTarget = -1;
        }
        handler.post(() -> check(false));
    }

    public void onIsPlayingChanged() {
        updateTimer();
        check(false);
    }

    public boolean skipManually() {
        return check(true);
    }

    public void clear() {
        generation++;
        ranges = null;
        signature = null;
        seekTarget = -1;
        if (loader != null) {
            loader.dispose();
            loader = null;
        }
        if (timer != null) {
            timer.dispose();
            timer = null;
        }
        if (fileObserver != null) {
            fileObserver.stopWatching();
            fileObserver = null;
        }
        available = false;
        EventBus.getDefault().postSticky(new AdSkipPlaybackEvent(-1, false));
    }

    public void release() {
        EventBus.getDefault().unregister(this);
        clear();
        currentMedia = null;
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onAdSkipChanged(AdSkipEvent event) {
        if (currentMedia != null && (event.mediaId == -1 || event.mediaId == currentMedia.getId())) {
            if (ranges != null && AdSkipPreferences.isEnabled(context)
                    && signature != null && signature.equals(AdSkipStore.signature(currentMedia))) {
                updateTimer();
                check(false);
            } else {
                refresh();
            }
        }
    }

    private void refresh() {
        clear();
        if (currentMedia == null || !currentMedia.localFileAvailable()
                || !AdSkipPreferences.isEnabled(context)) {
            return;
        }
        String path = currentMedia.getLocalFileUrl();
        String currentSig = AdSkipStore.signature(currentMedia);
        if (path == null || currentSig.isEmpty()) {
            return;
        }
        signature = currentSig;
        long mediaId = currentMedia.getId();
        long activeGeneration = generation;
        fileObserver = createFileObserver(path, activeGeneration);
        fileObserver.startWatching();
        loader = Maybe.fromCallable(() -> AdSkipPlayback.load(context, mediaId))
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(loaded -> applyLoadedRanges(activeGeneration, mediaId, currentSig, loaded),
                        ignored -> clear(),
                        () -> applyLoadedRanges(activeGeneration, mediaId, currentSig, null));
    }

    private void applyLoadedRanges(long activeGeneration, long mediaId, String currentSig,
            @Nullable AdSkipRanges loaded) {
        if (activeGeneration != generation) {
            return;
        }
        loader = null;
        if (currentMedia == null || currentMedia.getId() != mediaId || player.getCurrentMediaItem() == null
                || !String.valueOf(mediaId).equals(player.getCurrentMediaItem().mediaId)) {
            return;
        }
        ranges = loaded;
        signature = currentSig;
        updateTimer();
        check(false);
    }

    @SuppressWarnings("deprecation")
    private FileObserver createFileObserver(String path, long activeGeneration) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return new FileObserver(new File(path), FILE_EVENTS) {
                @Override
                public void onEvent(int event, @Nullable String changedPath) {
                    handler.post(() -> {
                        if (activeGeneration == generation) {
                            refresh();
                        }
                    });
                }
            };
        }
        return new FileObserver(path, FILE_EVENTS) {
            @Override
            public void onEvent(int event, @Nullable String changedPath) {
                handler.post(() -> {
                    if (activeGeneration == generation) {
                        refresh();
                    }
                });
            }
        };
    }

    private void updateTimer() {
        if (timer != null) {
            timer.dispose();
            timer = null;
        }
        if (player != null && player.isPlaying() && ranges != null && !ranges.isEmpty()) {
            timer = Observable.interval(250, TimeUnit.MILLISECONDS)
                    .observeOn(AndroidSchedulers.mainThread())
                    .subscribe(ignored -> check(false));
        }
    }

    @OptIn(markerClass = UnstableApi.class)
    boolean check(boolean manual) {
        MediaItem item = player == null ? null : player.getCurrentMediaItem();
        boolean casting = player != null
                && player.getDeviceInfo().playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE;
        boolean local = currentMedia != null && item != null && item.localConfiguration != null
                && currentMedia.localFileAvailable() && currentMedia.getLocalFileUrl() != null && !casting
                && String.valueOf(currentMedia.getId()).equals(item.mediaId)
                && Uri.parse(currentMedia.getLocalFileUrl()).equals(item.localConfiguration.uri);
        long target = local && ranges != null && AdSkipPreferences.isEnabled(context)
                ? ranges.skipTarget(player.getCurrentPosition()) : -1;
        boolean canSkip = target >= 0;
        if (canSkip != available) {
            available = canSkip;
            EventBus.getDefault().postSticky(new AdSkipPlaybackEvent(
                    currentMedia == null ? -1 : currentMedia.getId(), canSkip));
        }
        if (!canSkip || (!manual && (!player.isPlaying() || !AdSkipPreferences.autoSkip(context)))) {
            return false;
        }
        long now = SystemClock.elapsedRealtime();
        if (target == seekTarget && now - seekTime < 2000) {
            return false;
        }
        seekTarget = target;
        seekTime = now;
        player.seekTo(target);
        return true;
    }

    void setLoadedStateForTest(FeedMedia media, AdSkipRanges loadedRanges, String loadedSignature) {
        currentMedia = media;
        ranges = loadedRanges;
        signature = loadedSignature;
    }
}
