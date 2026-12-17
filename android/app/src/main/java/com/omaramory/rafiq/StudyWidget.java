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

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/**
 * ويدجت المذاكرة: جلسة النهاردة الجاية ووقتها والوقت الفاضل، محسوبة على الجهاز
 * من الجدول المحفوظ، فبتفضل صح والتطبيق مقفول. الضغط عليه بيفتح التطبيق على الجدول.
 */
public class StudyWidget extends AppWidgetProvider {
    static final String ACTION_TICK = "rafiq.study.tick";
    private static final int TICK_ID = 399000003;
    private static final int OPEN_ID = 399000004;
    private static final long TICK_MS = 10L * 60000L;

    static int[] ids(Context c) {
        try {
            AppWidgetManager m = AppWidgetManager.getInstance(c);
            int[] a = m.getAppWidgetIds(new ComponentName(c, StudyWidget.class));
            return a == null ? new int[0] : a;
        } catch (Exception e) {
            return new int[0];
        }
    }

    /* الجدول المحفوظ من التطبيق: [{d,start,end,sub}] */
    private static StudyLogic.Next compute(Context c) {
        try {
            SharedPreferences p = Auto.prefs(c);
            String raw = p.getString("plan", "[]");
            JSONArray arr = new JSONArray(raw == null || raw.trim().isEmpty() ? "[]" : raw);
            List<Integer> ds = new ArrayList<>(), st = new ArrayList<>(), en = new ArrayList<>();
            List<String> subs = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                int d = o.optInt("d", -1), s = o.optInt("start", -1), e = o.optInt("end", -1);
                if (d < 0 || d > 6 || s < 0 || e <= s) continue;
                ds.add(d);
                st.add(s);
                en.add(e);
                subs.add(o.optString("sub", ""));
            }
            int n = ds.size();
            int[] a = new int[n], b = new int[n], f = new int[n];
            String[] g = new String[n];
            for (int i = 0; i < n; i++) {
                a[i] = ds.get(i);
                b[i] = st.get(i);
                f[i] = en.get(i);
                g[i] = subs.get(i);
            }
            Calendar now = Calendar.getInstance();
            int dow = now.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY;
            if (dow < 0) dow = 0;
            int nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE);
            Calendar day = Calendar.getInstance();
            day.set(Calendar.HOUR_OF_DAY, 0);
            day.set(Calendar.MINUTE, 0);
            day.set(Calendar.SECOND, 0);
            day.set(Calendar.MILLISECOND, 0);
            return StudyLogic.next(day.getTimeInMillis(), dow, nowMin, a, b, f, g, n);
        } catch (Exception e) {
            return null;
        }
    }

    static void refresh(Context c) {
        try {
            int[] ids = ids(c);
            if (ids.length == 0) return;
            AppWidgetManager m = AppWidgetManager.getInstance(c);
            StudyLogic.Next n = compute(c);
            String head, sub, when, left;
            if (n == null) {
                head = "مذاكرة النهاردة";
                sub = "مفيش جلسات";
                when = "";
                left = "وزّع الجدول من التطبيق";
            } else {
                head = n.head;
                sub = n.sub.isEmpty() ? "—" : n.sub;
                when = n.when;
                left = n.left;
            }
            for (int id : ids) {
                RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget_study);
                v.setTextViewText(R.id.wSHead, head);
                v.setTextViewText(R.id.wSSub, sub);
                v.setTextViewText(R.id.wSWhen, when);
                v.setTextViewText(R.id.wSLeft, left);
                Intent i = new Intent(c, MainActivity.class);
                i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                i.putExtra("tab", "sched");
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
                PendingIntent pi = PendingIntent.getActivity(c, OPEN_ID, i, flags);
                v.setOnClickPendingIntent(R.id.wSRoot, pi);
                m.updateAppWidget(id, v);
            }
        } catch (Exception ignored) {
        }
    }

    /* منبّه كل ١٠ دقايق (أو عند بداية الجلسة) عشان الوقت الفاضل يفضل صح */
    static void scheduleTick(Context c) {
        try {
            if (ids(c).length == 0) return;
            long now = System.currentTimeMillis();
            long at = now + TICK_MS;
            StudyLogic.Next n = compute(c);
            if (n != null && n.at > now && n.at < at) at = n.at;
            Intent i = new Intent(c, StudyWidget.class);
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
            RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget_study);
            v.setTextViewText(R.id.wSHead, "مذاكرة النهاردة");
            v.setTextViewText(R.id.wSSub, "");
            v.setTextViewText(R.id.wSWhen, "");
            v.setTextViewText(R.id.wSLeft, "افتح التطبيق ليظهر جدولك");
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
