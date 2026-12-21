package com.omaramory.rafiq;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.widget.RemoteViews;

/**
 * ويدجت الشاشة الرئيسية. الصلاة القادمة تُحسب هنا على الجهاز بنفس معادلة التطبيق،
 * فيتحرّك الويدجت مع كل صلاة والتطبيق مقفول. ورد الختمة ما زال يأتي من طبقة الويب.
 */
public class Widget extends AppWidgetProvider {
    static final String PREFS = "lumen_widget";
    static final String ACTION_TICK = "rafiq.widget.tick";

    private static final int TICK_ID = 399000002;

    private static int[] ids(Context c) {
        try {
            AppWidgetManager m = AppWidgetManager.getInstance(c);
            int[] a = m.getAppWidgetIds(new ComponentName(c, Widget.class));
            return a == null ? new int[0] : a;
        } catch (Exception e) {
            return new int[0];
        }
    }

    static void refresh(Context c) {
        try {
            int[] ids = ids(c);
            if (ids.length == 0) return;
            AppWidgetManager m = AppWidgetManager.getInstance(c);
            SharedPreferences p = c.getSharedPreferences(PREFS, 0);
            String head = p.getString("head", "");
            String time = p.getString("time", "");
            String wird = p.getString("wird", "");
            String foot = p.getString("foot", "");
            /* المواقيت تُحسب على الجهاز، فتظل صحيحة والتطبيق مقفول */
            String[] np = null;
            try {
                np = Auto.nextPrayer(c);
            } catch (Exception ignored) {
            }
            if (np != null) {
                head = "الصلاة القادمة";
                time = np[0] + " · " + np[1];
                String place = Auto.place(c);
                if (place != null && !place.isEmpty()) foot = place;
            }
            if (time == null || time.isEmpty()) {
                time = "افتح التطبيق مرة ليظبط المواقيت";
            }
            for (int id : ids) {
                RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget_lumen);
                v.setTextViewText(R.id.wHead, head.isEmpty() ? c.getString(R.string.app_name) : head);
                v.setTextViewText(R.id.wTime, time);
                v.setTextViewText(R.id.wWird, wird);
                v.setTextViewText(R.id.wFoot, foot);
                Intent i = new Intent(c, MainActivity.class);
                i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                i.putExtra("tab", "pray");
                PendingIntent pi = PendingIntent.getActivity(c, 0, i,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                v.setOnClickPendingIntent(R.id.wRoot, pi);
                m.updateAppWidget(id, v);
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * منبّه واحد على وقت الصلاة القادمة بالظبط، يخلّي الويدجت ينتقل للصلاة اللي بعدها
     * من غير ما يحتاج التطبيق يتفتح. كل ما يرن يعيد جدولة نفسه على الوقت الجديد.
     */
    static void scheduleTick(Context c) {
        try {
            if (ids(c).length == 0) return;
            long now = System.currentTimeMillis();
            long at = now + 6L * 3600000L;
            try {
                PrayerCalc.Slot s = PrayerCalc.next(
                        Auto.lat(Auto.prefs(c)), Auto.lng(Auto.prefs(c)),
                        Auto.prefs(c).getString("meth", "mwl"), now);
                if (s != null && s.at > now) at = s.at;
            } catch (Exception ignored) {
            }
            Intent i = new Intent(c, Widget.class);
            i.setAction(ACTION_TICK);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(c, TICK_ID, i, flags);
            Reminders.armAt(c, pi, at);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onReceive(Context c, Intent intent) {
        super.onReceive(c, intent);
        String a = intent == null ? "" : String.valueOf(intent.getAction());
        if (ACTION_TICK.equals(a)) {
            refresh(c);
            scheduleTick(c);
        }
    }

    @Override
    public void onUpdate(Context c, AppWidgetManager m, int[] ids) {
        for (int id : ids) {
            RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget_lumen);
            v.setTextViewText(R.id.wHead, c.getString(R.string.app_name));
            v.setTextViewText(R.id.wTime, "");
            v.setTextViewText(R.id.wWird, "افتح التطبيق ليظهر وردك");
            v.setTextViewText(R.id.wFoot, "");
            m.updateAppWidget(id, v);
        }
        refresh(c);
        scheduleTick(c);
    }

    @Override
    public void onEnabled(Context c) {
        refresh(c);
        scheduleTick(c);
    }
}
