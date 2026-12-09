package de.danoeh.antennapod.ui.adskip;

import android.content.Context;
import android.util.Log;
import android.view.View;
import androidx.core.util.Consumer;
import de.danoeh.antennapod.R;
import de.danoeh.antennapod.model.feed.FeedItem;
import de.danoeh.antennapod.model.feed.FeedMedia;
import de.danoeh.antennapod.net.download.service.adskip.AdSkipWorker;
import de.danoeh.antennapod.net.download.serviceinterface.DownloadServiceInterface;
import de.danoeh.antennapod.storage.preferences.AdSkipPreferences;
import de.danoeh.antennapod.ui.episodeslist.EpisodeItemViewHolder;
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers;
import io.reactivex.rxjava3.core.Observable;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

public final class AdSkipQueueViewBinder {
    private static final String TAG = "AdSkipQueueViewBinder";
    private Disposable disposable;
    private int generation;

    public void load(Context context, List<FeedItem> queue, Consumer<Map<Long, AdSkipQueueStatus>> onLoaded) {
        if (queue == null) {
            return;
        }
        if (disposable != null) {
            disposable.dispose();
        }
        int currentGeneration = ++generation;
        List<FeedItem> items = new ArrayList<>(queue);
        Context appContext = context.getApplicationContext();
        disposable = Observable.fromCallable(() -> AdSkipQueueStatus.load(appContext, items))
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(statuses -> {
                    if (currentGeneration == generation) {
                        onLoaded.accept(statuses);
                    }
                }, error -> {
                    Log.e(TAG, Log.getStackTraceString(error));
                    if (currentGeneration == generation) {
                        onLoaded.accept(Collections.emptyMap());
                    }
                });
    }

    public void dispose() {
        if (disposable != null) {
            disposable.dispose();
            disposable = null;
        }
        generation++;
    }

    public static void bind(Context context, EpisodeItemViewHolder holder, Map<Long, AdSkipQueueStatus> statuses) {
        holder.adSkipStatusRow.setVisibility(View.GONE);
        holder.adSkipStageProgress.setVisibility(View.GONE);
        holder.adSkipStageProgress.setIndeterminate(false);
        holder.adSkipStageProgress.setProgressCompat(0, false);
        if (!AdSkipPreferences.showQueueStatus(context)) {
            return;
        }
        FeedItem item = holder.getFeedItem();
        FeedMedia media = item == null ? null : item.getMedia();
        AdSkipQueueStatus status = media == null ? null : statuses.get(media.getId());
        DownloadServiceInterface downloadService = DownloadServiceInterface.get();
        boolean downloadingSource = status != null && status.isWaitingForDownload()
                && downloadService != null && media.getDownloadUrl() != null
                && downloadService.isDownloadingEpisode(media.getDownloadUrl())
                && !downloadService.isEpisodeQueued(media.getDownloadUrl());
        if (downloadingSource) {
            status = AdSkipQueueStatus.sourceProgress();
        }
        boolean activeUpload = media != null && status != null && status.isUploading()
                && AdSkipWorker.isUploading(media.getId());
        if (status != null && status.isUploading() && !activeUpload) {
            status = AdSkipQueueStatus.queued();
        }
        if (status == null) {
            return;
        }
        int uploadPercent = activeUpload ? AdSkipWorker.uploadPercent(media.getId()) : -1;
        String label = uploadPercent >= 0
                ? context.getString(R.string.ad_skip_indicator_upload_progress, uploadPercent)
                : status.label(context);
        holder.adSkipStatusIcon.setImageResource(status.iconResource());
        holder.adSkipStatusIcon.setContentDescription(label);
        holder.adSkipStatusText.setText(label);
        if (status.kind == AdSkipQueueStatus.Kind.IN_PROGRESS) {
            holder.adSkipStageProgress.setVisibility(View.VISIBLE);
            if (downloadingSource) {
                int progress = downloadService.getProgress(media.getDownloadUrl());
                holder.adSkipStageProgress.setIndeterminate(progress < 0);
                if (progress >= 0) {
                    holder.adSkipStageProgress.setProgressCompat(Math.min(progress, 100), false);
                }
            } else if (uploadPercent >= 0) {
                holder.adSkipStageProgress.setIndeterminate(false);
                holder.adSkipStageProgress.setProgressCompat(uploadPercent, false);
            } else {
                holder.adSkipStageProgress.setIndeterminate(true);
            }
        }
        holder.adSkipStatusRow.setVisibility(View.VISIBLE);
    }
}
