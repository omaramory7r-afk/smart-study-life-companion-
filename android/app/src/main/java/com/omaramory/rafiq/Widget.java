package com.omaramory.rafiq;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.widget.RemoteViews;

/** Home-screen widget: next prayer and today's Quran portion. Data is pushed from the web layer. */
public class Widget extends AppWidgetProvider {
    static final String PREFS = "lumen_widget";

    static void refresh(Context c) {
        try {
            AppWidgetManager m = AppWidgetManager.getInstance(c);
            ComponentName cn = new ComponentName(c, Widget.class);
            int[] ids = m.getAppWidgetIds(cn);
            if (ids == null || ids.length == 0) return;
            SharedPreferences p = c.getSharedPreferences(PREFS, 0);
            String head = p.getString("head", "");
            String time = p.getString("time", "");
            String wird = p.getString("wird", "");
            String foot = p.getString("foot", "");
            for (int id : ids) {
                RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget_lumen);
                v.setTextViewText(R.id.wHead, head.isEmpty() ? c.getString(R.string.app_name) : head);
                v.setTextViewText(R.id.wTime, time);
                v.setTextViewText(R.id.wWird, wird);
                v.setTextViewText(R.id.wFoot, foot);
                Intent i = new Intent(c, MainActivity.class);
                i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                PendingIntent pi = PendingIntent.getActivity(c, 0, i,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                v.setOnClickPendingIntent(R.id.wRoot, pi);
                m.updateAppWidget(id, v);
            }
        } catch (Exception ignored) {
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
    }
}
