package com.omaramory.rafiq;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class Reminders {

    static final String PREFS = "rafiq_reminders";

    private Reminders() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String pack(String title, String body, long at) {
        return (title == null ? "" : title) + "\u0001" + (body == null ? "" : body) + "\u0001" + at;
    }

    private static String[] unpack(String v) {
        if (v == null) {
            return null;
        }
        String[] p = v.split("\u0001", -1);
        if (p.length < 3) {
            return null;
        }
        return p;
    }

    static void save(Context c, long id, String title, String body, long at) {
        prefs(c).edit().putString("r_" + id, pack(title, body, at)).apply();
    }

    static void remove(Context c, long id) {
        prefs(c).edit().remove("r_" + id).apply();
    }

    static List<long[]> pendingIds(Context c) {
        List<long[]> out = new ArrayList<>();
        for (Map.Entry<String, ?> e : prefs(c).getAll().entrySet()) {
            String k = e.getKey();
            if (!k.startsWith("r_")) {
                continue;
            }
            try {
                long id = Long.parseLong(k.substring(2));
                String[] v = unpack(String.valueOf(e.getValue()));
                if (v != null) {
                    out.add(new long[]{id, Long.parseLong(v[2])});
                }
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static PendingIntent intentFor(Context c, long id, String title, String body, long at) {
        Intent i = new Intent(c, ReminderReceiver.class);
        i.setAction("rafiq.reminder." + id);
        i.putExtra("id", id);
        i.putExtra("title", title);
        i.putExtra("body", body);
        i.putExtra("at", at);
        int code = (int) (id & 0x7fffffff);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getBroadcast(c, code, i, flags);
    }

    /* المنبّه الفعلي في أندرويد: دقيق لو مسموح، وإلا أقرب منبّه ممكن */
    static void armAt(Context c, PendingIntent pi, long at) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) {
            return;
        }
        long when = Math.max(at, System.currentTimeMillis() + 1000L);
        boolean exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms();
        try {
            if (exact) {
                if (Build.VERSION.SDK_INT >= 23) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
                } else {
                    am.setExact(AlarmManager.RTC_WAKEUP, when, pi);
                }
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
            }
        } catch (Exception e) {
            try {
                am.set(AlarmManager.RTC_WAKEUP, when, pi);
            } catch (Exception ignored) {
            }
        }
    }

    static void schedule(Context c, long id, String title, String body, long at) {
        armAt(c, intentFor(c, id, title, body, at), at);
        save(c, id, title, body, at);
    }

    static void cancel(Context c, long id) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am != null) {
            try {
                am.cancel(intentFor(c, id, null, null, 0));
            } catch (Exception ignored) {
            }
        }
        remove(c, id);
        Notifier.clear(c, id);
    }

    static void restore(Context c) {
        for (Map.Entry<String, ?> e : prefs(c).getAll().entrySet()) {
            String k = e.getKey();
            if (!k.startsWith("r_")) {
                continue;
            }
            try {
                long id = Long.parseLong(k.substring(2));
                String[] v = unpack(String.valueOf(e.getValue()));
                if (v == null) {
                    continue;
                }
                long at = Long.parseLong(v[2]);
                if (at > System.currentTimeMillis()) {
                    schedule(c, id, v[0], v[1], at);
                } else {
                    remove(c, id);
                }
            } catch (Exception ignored) {
            }
        }
    }
}
