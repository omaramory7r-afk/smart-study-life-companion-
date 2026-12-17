package com.omaramory.rafiq;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/**
 * جدولة تنبيهات التطبيق داخل أندرويد: الصلاة، جلسات المذاكرة، وأذكار الصباح والمساء.
 * الحساب والجدولة يتمّان هنا في الخلفية، فتظل التنبيهات تعمل والتطبيق مقفول،
 * وتُجدَّد النافذة تلقائيًا مرة كل يوم دون الحاجة لفتح التطبيق.
 */
final class Auto {

    static final String PREFS = "rafiq_auto";
    static final String ACTION_MAINTAIN = "rafiq.auto.maintain";

    private static final int PRAY_DAYS = 30;   /* تنبيهات الصلاة: ٣٠ يومًا قدام */
    private static final int STUDY_DAYS = 14;  /* جلسات المذاكرة: أسبوعان قدام */
    private static final int ADH_DAYS = 30;    /* الأذكار: ٣٠ يومًا قدام */

    private static final long MAINT_ID = 399000001L;
    private static final long PRAY_BASE = 100000000L;
    private static final long STUDY_BASE = 200000000L;
    private static final long ADH_BASE = 300000000L;

    static final String[] PRAYER_NAMES = {"الفجر", "الشروق", "الظهر", "العصر", "المغرب", "العشاء"};

    private Auto() {
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /* تُنادى من الواجهة عند كل تشغيل أو تغيير في المدينة أو الطريقة أو الجدول */
    static void configure(Context c, String json) {
        JSONObject o;
        try {
            o = new JSONObject(json == null || json.trim().isEmpty() ? "{}" : json);
        } catch (Exception e) {
            o = new JSONObject();
        }
        JSONArray plan = o.optJSONArray("plan");
        SharedPreferences.Editor e = prefs(c).edit();
        e.putString("lat", String.valueOf(o.optDouble("lat", 30.04)));
        e.putString("lng", String.valueOf(o.optDouble("lng", 31.24)));
        e.putString("meth", o.optString("meth", "mwl"));
        e.putInt("lead", o.optInt("lead", 15));
        e.putString("place", o.optString("place", ""));
        e.putInt("adh", o.optInt("adh", 1));
        e.putString("plan", plan == null ? "[]" : plan.toString());
        e.putBoolean("ready", true);
        e.apply();
        rearm(c, true);
    }

    static String place(Context c) {
        String v = prefs(c).getString("place", "");
        return v == null ? "" : v;
    }

    /* الصلاة القادمة محسوبة على الجهاز: اسمها ووقتها منسّقًا، أو null لو الإعدادات لم تصل بعد */
    static String[] nextPrayer(Context c) {
        SharedPreferences p = prefs(c);
        if (!p.getBoolean("ready", false)) {
            return null;
        }
        PrayerCalc.Slot s = PrayerCalc.next(lat(p), lng(p), p.getString("meth", "mwl"), System.currentTimeMillis());
        if (s == null || s.index < 0 || s.index >= PRAYER_NAMES.length) {
            return null;
        }
        return new String[]{PRAYER_NAMES[s.index], fmt(s.hours)};
    }

    static double lat(SharedPreferences p) {
        return parse(p.getString("lat", "30.04"), 30.04);
    }

    static double lng(SharedPreferences p) {
        return parse(p.getString("lng", "31.24"), 31.24);
    }

    static int count(Context c) {
        String s = prefs(c).getString("ids", "");
        if (s == null || s.isEmpty()) {
            return 0;
        }
        int n = 0;
        for (String part : s.split(",")) {
            if (!part.trim().isEmpty()) {
                n++;
            }
        }
        return n;
    }

    /* يعيد بناء كل التنبيهات من الآن إلى نهاية النافذة */
    static void rearm(Context c, boolean force) {
        SharedPreferences p = prefs(c);
        if (!p.getBoolean("ready", false)) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!force && sameDay(p.getLong("rearmedAt", 0L), now)) {
            ensureMaintenance(c);
            Widget.refresh(c);
            Widget.scheduleTick(c);
            StudyWidget.refresh(c);
            StudyWidget.scheduleTick(c);
            return;
        }

        cancelScheduled(c);

        List<Long> ids = new ArrayList<>();
        double lat = lat(p);
        double lng = lng(p);
        String meth = p.getString("meth", "mwl");
        int lead = Math.max(0, Math.min(60, p.getInt("lead", 15)));
        String place = p.getString("place", "");

        Calendar base = Calendar.getInstance();
        base.setTimeInMillis(now);

        /* ---------- الصلاة ---------- */
        for (int d = 0; d < PRAY_DAYS; d++) {
            Calendar day = day(base, d);
            double[] t = PrayerCalc.times(day, lat, lng, meth);
            long start = startOfDay(day.getTimeInMillis());
            long dayIdx = dayIndex(day);
            for (int i = 0; i < t.length; i++) {
                if (i == 1) {
                    continue; /* الشروق ليس صلاة */
                }
                double h = t[i];
                if (Double.isNaN(h) || h < 0 || h >= 24) {
                    continue;
                }
                long atPrayer = start + Math.round(h * 3600000.0);
                long at = atPrayer - lead * 60000L;
                if (at < now + 60000L) {
                    continue;
                }
                long id = PRAY_BASE + (dayIdx % 100000L) * 10L + i;
                Reminders.schedule(c, id, prayerTitle(i, lead), prayerBody(i, h, lead, place), at);
                ids.add(id);
            }
        }

        /* ---------- جلسات المذاكرة ---------- */
        JSONArray plan = new JSONArray();
        try {
            plan = new JSONArray(p.getString("plan", "[]"));
        } catch (Exception ignored) {
        }
        for (int d = 0; d < STUDY_DAYS; d++) {
            Calendar day = day(base, d);
            long start = startOfDay(day.getTimeInMillis());
            long dayIdx = dayIndex(day);
            int dow = day.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY;
            if (dow < 0) {
                dow += 7;
            }
            for (int k = 0; k < plan.length() && k < 20; k++) {
                JSONObject b = plan.optJSONObject(k);
                if (b == null || b.optInt("d", -1) != dow) {
                    continue;
                }
                int startMin = b.optInt("start", -1);
                if (startMin < 0) {
                    continue;
                }
                long at = start + startMin * 60000L - 600000L;
                if (at < now + 60000L) {
                    continue;
                }
                String sub = b.optString("sub", "").trim();
                long id = STUDY_BASE + (dayIdx % 100000L) * 20L + k;
                Reminders.schedule(c, id, "بعد 10 دقائق", sub.isEmpty() ? "جلسة مذاكرة" : sub, at);
                ids.add(id);
            }
        }

        /* ---------- أذكار الصباح والمساء ---------- */
        if (p.getInt("adh", 1) == 1) {
            for (int d = 0; d < ADH_DAYS; d++) {
                Calendar day = day(base, d);
                double[] t = PrayerCalc.times(day, lat, lng, meth);
                long start = startOfDay(day.getTimeInMillis());
                long dayIdx = dayIndex(day);
                long morning = start + Math.round(t[1] * 3600000.0);   /* مع الشروق */
                long evening = start + Math.round(t[3] * 3600000.0);   /* مع العصر */
                if (!Double.isNaN(t[1]) && morning >= now + 60000L) {
                    long id = ADH_BASE + (dayIdx % 100000L) * 2L;
                    Reminders.schedule(c, id, "أذكار الصباح", "لا تنسَ أذكارك", morning);
                    ids.add(id);
                }
                if (!Double.isNaN(t[3]) && evening >= now + 60000L) {
                    long id = ADH_BASE + (dayIdx % 100000L) * 2L + 1;
                    Reminders.schedule(c, id, "أذكار المساء", "لا تنسَ أذكارك", evening);
                    ids.add(id);
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(ids.get(i));
        }
        p.edit().putString("ids", sb.toString()).putLong("rearmedAt", now).apply();

        ensureMaintenance(c);
        Widget.refresh(c);
        Widget.scheduleTick(c);
        StudyWidget.refresh(c);
        StudyWidget.scheduleTick(c);
    }

    private static void cancelScheduled(Context c) {
        String old = prefs(c).getString("ids", "");
        if (old == null || old.isEmpty()) {
            return;
        }
        for (String part : old.split(",")) {
            try {
                Reminders.cancel(c, Long.parseLong(part.trim()));
            } catch (Exception ignored) {
            }
        }
        prefs(c).edit().putString("ids", "").apply();
    }

    /* منبّه واحد في اليوم يمدّد النافذة، فيبقى كل شيء شغالًا بدون فتح التطبيق */
    private static void ensureMaintenance(Context c) {
        Calendar t = Calendar.getInstance();
        t.set(Calendar.HOUR_OF_DAY, 0);
        t.set(Calendar.MINUTE, 10);
        t.set(Calendar.SECOND, 0);
        t.set(Calendar.MILLISECOND, 0);
        if (t.getTimeInMillis() <= System.currentTimeMillis() + 60000L) {
            t.add(Calendar.DAY_OF_MONTH, 1);
        }
        Intent i = new Intent(c, AutoReceiver.class);
        i.setAction(ACTION_MAINTAIN);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(c, (int) MAINT_ID, i, flags);
        Reminders.armAt(c, pi, t.getTimeInMillis());
    }

    private static String prayerTitle(int i, int lead) {
        if (lead <= 0) {
            return "حان وقت صلاة " + PRAYER_NAMES[i];
        }
        return PRAYER_NAMES[i] + " بعد " + lead + (lead <= 10 ? " دقائق" : " دقيقة");
    }

    private static String prayerBody(int i, double h, int lead, String place) {
        String time = fmt(h);
        if (lead <= 0) {
            return place == null || place.isEmpty() ? time : place + " · " + time;
        }
        String head = "موعدها " + time;
        return place == null || place.isEmpty() ? head : head + " · " + place;
    }

    static String fmt(double h) {
        if (Double.isNaN(h)) {
            return "—";
        }
        double v = h % 24.0;
        if (v < 0) {
            v += 24.0;
        }
        long total = Math.round(v * 60.0);
        int hh = (int) ((total / 60) % 24);
        int mm = (int) (total % 60);
        int h12 = hh % 12;
        if (h12 == 0) {
            h12 = 12;
        }
        return h12 + ":" + (mm < 10 ? "0" + mm : String.valueOf(mm)) + (hh < 12 ? " ص" : " م");
    }

    private static double parse(String s, double fallback) {
        try {
            return Double.parseDouble(s);
        } catch (Exception e) {
            return fallback;
        }
    }

    private static Calendar day(Calendar base, int offset) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(base.getTimeInMillis());
        c.add(Calendar.DAY_OF_MONTH, offset);
        return c;
    }

    private static long startOfDay(long ms) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(ms);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    private static long dayIndex(Calendar c) {
        return c.get(Calendar.YEAR) * 400L + (c.get(Calendar.MONTH) + 1) * 32L + c.get(Calendar.DAY_OF_MONTH);
    }

    private static boolean sameDay(long a, long b) {
        if (a <= 0L) {
            return false;
        }
        Calendar x = Calendar.getInstance();
        x.setTimeInMillis(a);
        Calendar y = Calendar.getInstance();
        y.setTimeInMillis(b);
        return x.get(Calendar.YEAR) == y.get(Calendar.YEAR)
                && x.get(Calendar.DAY_OF_YEAR) == y.get(Calendar.DAY_OF_YEAR);
    }
}
