package de.danoeh.antennapod.net.download.service.adskip;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class AdSkipWakeupReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (AdSkipWorker.isRunning()) {
            return;
        }
        PendingResult pendingResult = goAsync();
        if (pendingResult == null) {
            AdSkipCoordinator.scheduleNow(context);
            return;
        }
        AdSkipCoordinator.scheduleNow(context, pendingResult::finish);
    }
}
