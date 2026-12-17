package com.omaramory.rafiq;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class ReminderReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context c, Intent intent) {
        if (intent == null) {
            return;
        }
        long id = intent.getLongExtra("id", System.currentTimeMillis());
        String title = intent.getStringExtra("title");
        String body = intent.getStringExtra("body");
        if (title == null || title.isEmpty()) {
            title = "تذكير";
        }
        Notifier.post(c, id, title, body);
        Reminders.remove(c, id);
        /* الويدجت يتحرّك مع كل تنبيه يوصل، والتطبيق مقفول */
        try {
            Widget.refresh(c);
            Widget.scheduleTick(c);
        } catch (Exception ignored) {
        }
    }
}
