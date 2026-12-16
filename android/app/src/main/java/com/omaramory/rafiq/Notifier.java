package com.omaramory.rafiq;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;

final class Notifier {

    static final String CHANNEL = "rafiq_reminders";

    private Notifier() {
    }

    static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT < 26) {
            return;
        }
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        NotificationChannel ch = new NotificationChannel(CHANNEL, "تذكيرات Lumen", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("تنبيهات المواعيد وجلسات المذاكرة");
        nm.createNotificationChannel(ch);
    }

    static boolean allowed(Context c) {
        if (Build.VERSION.SDK_INT >= 33) {
            return c.checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
        }
        if (Build.VERSION.SDK_INT < 24) {
            return true;
        }
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        return nm != null && nm.areNotificationsEnabled();
    }

    static void post(Context c, long id, String title, String body) {
        ensureChannel(c);
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        Intent open = new Intent(c, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int code = (int) (id & 0x7fffffff);
        PendingIntent tap = PendingIntent.getActivity(c, code, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(c, CHANNEL);
        } else {
            b = new Notification.Builder(c);
            b.setPriority(Notification.PRIORITY_HIGH);
        }
        b.setSmallIcon(R.drawable.ic_stat_lumen)
                .setLargeIcon(large(c))
                .setContentTitle(title == null ? "Lumen" : title)
                .setContentText(body == null ? "" : body)
                .setStyle(new Notification.BigTextStyle().bigText(body == null ? "" : body))
                .setAutoCancel(true)
                .setContentIntent(tap);
        nm.notify(code, b.build());
    }

    private static Bitmap largeIcon;

    /* The colour artwork on the notification itself; the small icon is only the
       tinted silhouette, which is all the system allows in the status bar. */
    private static Bitmap large(Context c) {
        if (largeIcon == null) {
            try {
                largeIcon = BitmapFactory.decodeResource(c.getResources(), R.drawable.ic_large);
            } catch (Exception ignored) {
            }
        }
        return largeIcon;
    }

    static void clear(Context c, long id) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.cancel((int) (id & 0x7fffffff));
        }
    }
}
