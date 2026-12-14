package de.danoeh.antennapod.playback.service.adskip;

import android.content.Context;
import androidx.media3.common.DeviceInfo;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import de.danoeh.antennapod.event.adskip.AdSkipEvent;
import de.danoeh.antennapod.model.adskip.AdSkipRanges;
import de.danoeh.antennapod.model.feed.FeedMedia;
import de.danoeh.antennapod.storage.preferences.AdSkipPreferences;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import java.io.File;
import java.nio.file.Files;
import java.util.Collections;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@RunWith(RobolectricTestRunner.class)
public class AdSkipSeekingTest {
    private Context context;
    private Player player;
    private FeedMedia media;
    private AdSkipPlaybackController controller;
    private MockedStatic<AdSkipPreferences> preferences;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        player = Mockito.mock(Player.class);
        media = Mockito.mock(FeedMedia.class);
        when(media.getId()).thenReturn(5L);
        when(media.localFileAvailable()).thenReturn(true);
        when(media.getLocalFileUrl()).thenReturn("/local/audio.mp3");
        when(player.getCurrentMediaItem()).thenReturn(new MediaItem.Builder()
                .setMediaId("5").setUri("/local/audio.mp3").build());
        when(player.getDeviceInfo()).thenReturn(DeviceInfo.UNKNOWN);
        when(player.getCurrentPosition()).thenReturn(1500L);
        when(player.isPlaying()).thenReturn(true);
        controller = new AdSkipPlaybackController(context, player);
        controller.setLoadedStateForTest(media,
                new AdSkipRanges(Collections.singletonList(new AdSkipRanges.Range(1000, 2000)), 10000),
                null);
        preferences = Mockito.mockStatic(AdSkipPreferences.class);
        preferences.when(() -> AdSkipPreferences.isEnabled(context)).thenReturn(true);
        preferences.when(() -> AdSkipPreferences.autoSkip(context)).thenReturn(true);
    }

    @After
    public void tearDown() {
        controller.release();
        preferences.close();
    }

    @Test
    public void automaticSeekUsesRangeEndAndSuppressesUnacknowledgedRepeats() {
        assertTrue(controller.check(false));
        assertFalse(controller.check(false));
        verify(player).seekTo(2000L);
    }

    @Test
    public void automaticOffStillAllowsManualSkipWhilePaused() {
        preferences.when(() -> AdSkipPreferences.autoSkip(context)).thenReturn(false);
        when(player.isPlaying()).thenReturn(false);
        assertFalse(controller.check(false));
        assertTrue(controller.skipManually());
        verify(player).seekTo(2000L);
    }

    @Test
    public void pausedAutomaticPlaybackDoesNotSeek() {
        when(player.isPlaying()).thenReturn(false);
        assertFalse(controller.check(false));
        verify(player, never()).seekTo(2000L);
    }

    @Test
    public void staleEpisodeStreamingAndCastCannotUseLocalRanges() {
        when(player.getCurrentMediaItem()).thenReturn(new MediaItem.Builder()
                .setMediaId("6").setUri("/local/audio.mp3").build());
        assertFalse(controller.skipManually());
        when(player.getCurrentMediaItem()).thenReturn(new MediaItem.Builder()
                .setMediaId("5").setUri("https://example.com/audio.mp3").build());
        assertFalse(controller.skipManually());
        when(player.getCurrentMediaItem()).thenReturn(new MediaItem.Builder()
                .setMediaId("5").setUri("/local/audio.mp3").build());
        when(player.getDeviceInfo()).thenReturn(new DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE).build());
        assertFalse(controller.skipManually());
        verify(player, never()).seekTo(2000L);
    }

    @Test
    public void rangeEndAndDisabledIntegrationNeverSeek() {
        when(player.getCurrentPosition()).thenReturn(2000L);
        assertFalse(controller.skipManually());
        when(player.getCurrentPosition()).thenReturn(1500L);
        preferences.when(() -> AdSkipPreferences.isEnabled(context)).thenReturn(false);
        assertFalse(controller.skipManually());
        verify(player, never()).seekTo(2000L);
    }

    @Test
    public void unrelatedAndUnchangedEventsDoNotReloadPlaybackCache() throws Exception {
        File file = File.createTempFile("adskip-cache", ".audio");
        try (MockedStatic<AdSkipPlayback> loader = Mockito.mockStatic(AdSkipPlayback.class)) {
            Files.write(file.toPath(), new byte[]{1, 2, 3});
            FeedMedia localMedia = Mockito.mock(FeedMedia.class);
            when(localMedia.getId()).thenReturn(5L);
            when(localMedia.localFileAvailable()).thenReturn(true);
            when(localMedia.getLocalFileUrl()).thenReturn(file.getAbsolutePath());
            String signature = file.getAbsolutePath() + ":" + file.length() + ":" + file.lastModified();
            controller.setLoadedStateForTest(localMedia,
                    new AdSkipRanges(Collections.singletonList(new AdSkipRanges.Range(1000, 2000)), 10000),
                    signature);
            when(player.getCurrentMediaItem()).thenReturn(new MediaItem.Builder()
                    .setMediaId("5").setUri(file.getAbsolutePath()).build());
            when(player.isPlaying()).thenReturn(false);
            controller.onAdSkipChanged(new AdSkipEvent(99));
            controller.onAdSkipChanged(new AdSkipEvent(5));
            controller.onAdSkipChanged(new AdSkipEvent(-1));
            loader.verifyNoInteractions();
            assertTrue(controller.skipManually());
        } finally {
            file.delete();
        }
    }

    @Test
    public void sameMediaItemTransitionPreservesRangesAndDifferentTransitionClears() {
        when(player.isPlaying()).thenReturn(false);
        MediaItem sameItem = new MediaItem.Builder()
                .setMediaId("5").setUri("/local/audio.mp3").build();
        controller.onMediaItemTransition(sameItem);
        assertTrue(controller.skipManually());
        verify(player).seekTo(2000L);

        MediaItem otherItem = new MediaItem.Builder()
                .setMediaId("6").setUri("/local/other.mp3").build();
        controller.onMediaItemTransition(otherItem);
        assertFalse(controller.skipManually());
    }
}
