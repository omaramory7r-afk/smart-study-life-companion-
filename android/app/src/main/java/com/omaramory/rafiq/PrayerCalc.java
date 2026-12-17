package com.omaramory.rafiq;

import java.util.Calendar;
import java.util.TimeZone;

/**
 * حساب مواقيت الصلاة على الجهاز بنفس معادلة الواجهة، حتى يستطيع أندرويد
 * جدولة تنبيهات الصلاة وتجديدها بنفسه والتطبيق مقفول.
 */
final class PrayerCalc {

    private static final double D = Math.PI / 180.0;

    private PrayerCalc() {
    }

    /* فجر، شروق، ظهر، عصر، مغرب، عشاء — بالساعات المحلية، وNaN إذا تعذّر الحساب */
    static double[] times(Calendar day, double lat, double lng, String meth) {
        int y = day.get(Calendar.YEAR);
        int mo = day.get(Calendar.MONTH);
        int d = day.get(Calendar.DAY_OF_MONTH);

        Calendar noon = Calendar.getInstance();
        noon.clear();
        noon.set(y, mo, d, 12, 0, 0);
        double tz = TimeZone.getDefault().getOffset(noon.getTimeInMillis()) / 3600000.0;

        Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        utc.clear();
        utc.set(y, mo, d, 12, 0, 0);
        double jd = utc.getTimeInMillis() / 86400000.0 + 2440587.5;

        double n = jd - 2451545.0;
        double g = mod360(357.529 + 0.98560028 * n);
        double q = mod360(280.459 + 0.98564736 * n);
        double L = q + 1.915 * Math.sin(g * D) + 0.02 * Math.sin(2 * g * D);
        double e = 23.439 - 4e-7 * n;
        double ra = mod24(Math.toDegrees(Math.atan2(Math.cos(e * D) * Math.sin(L * D), Math.cos(L * D))) / 15.0);
        double dec = Math.toDegrees(Math.asin(Math.sin(e * D) * Math.sin(L * D)));
        double eq = mod24(q / 15.0 - ra + 12.0) - 12.0;

        double noonH = 12 + tz - lng / 15.0 - eq;
        double asr = Math.toDegrees(Math.atan(1.0 / (1.0 + Math.tan(Math.abs(lat - dec) * D))));
        double maghrib = noonH + angle(lat, dec, 0.833);

        double fajrAngle = 18.0;
        double ishaAngle = 17.0;
        boolean isha90 = false;
        String m = meth == null ? "" : meth;
        if (m.equals("egy")) {
            fajrAngle = 19.5;
            ishaAngle = 17.5;
        } else if (m.equals("umq")) {
            fajrAngle = 18.5;
            isha90 = true;
        } else if (m.equals("na")) {
            fajrAngle = 15.0;
            ishaAngle = 15.0;
        }

        return new double[]{
                noonH - angle(lat, dec, fajrAngle),
                noonH - angle(lat, dec, 0.833),
                noonH + 0.03,
                noonH + angle(lat, dec, -asr),
                maghrib,
                isha90 ? maghrib + 1.5 : noonH + angle(lat, dec, ishaAngle)
        };
    }

    /* أول صلاة قادمة بعد now: فهرسها ووقتها بالملي ثانية وساعتها المحلية، أو null */
    static Slot next(double lat, double lng, String meth, long now) {
        for (int d = 0; d <= 2; d++) {
            Calendar day = Calendar.getInstance();
            day.setTimeInMillis(now);
            day.add(Calendar.DAY_OF_MONTH, d);
            double[] t = times(day, lat, lng, meth);
            Calendar s = Calendar.getInstance();
            s.setTimeInMillis(day.getTimeInMillis());
            s.set(Calendar.HOUR_OF_DAY, 0);
            s.set(Calendar.MINUTE, 0);
            s.set(Calendar.SECOND, 0);
            s.set(Calendar.MILLISECOND, 0);
            long start = s.getTimeInMillis();
            for (int i = 0; i < t.length; i++) {
                if (i == 1) {
                    continue; /* الشروق ليس صلاة */
                }
                double h = t[i];
                if (Double.isNaN(h) || h < 0 || h >= 24) {
                    continue;
                }
                long at = start + Math.round(h * 3600000.0);
                if (at > now) {
                    return new Slot(i, at, h);
                }
            }
        }
        return null;
    }

    static final class Slot {
        final int index;
        final long at;
        final double hours;

        Slot(int index, long at, double hours) {
            this.index = index;
            this.at = at;
            this.hours = hours;
        }
    }

    private static double angle(double lat, double dec, double a) {
        double cos = (-Math.sin(a * D) - Math.sin(lat * D) * Math.sin(dec * D))
                / (Math.cos(lat * D) * Math.cos(dec * D));
        if (cos > 1.0 || cos < -1.0) {
            return Double.NaN;
        }
        return Math.toDegrees(Math.acos(cos)) / 15.0;
    }

    private static double mod360(double v) {
        double r = v % 360.0;
        return r < 0 ? r + 360.0 : r;
    }

    private static double mod24(double v) {
        double r = v % 24.0;
        return r < 0 ? r + 24.0 : r;
    }
}
