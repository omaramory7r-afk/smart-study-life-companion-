package com.omaramory.rafiq;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context c, Intent intent) {
        String a = intent == null ? "" : String.valueOf(intent.getAction());
        if (Intent.ACTION_BOOT_COMPLETED.equals(a) || "android.intent.action.QUICKBOOT_POWERON".equals(a)) {
            try {
                Reminders.restore(c);
            } catch (Exception ignored) {
            }
            try {
                Auto.rearm(c, true);
            } catch (Exception ignored) {
            }
        }
    }
}
