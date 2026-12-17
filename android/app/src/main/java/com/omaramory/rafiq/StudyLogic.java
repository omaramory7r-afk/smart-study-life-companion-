package com.omaramory.rafiq;

/**
 * حساب جلسة المذاكرة الجاية على الجهاز، بنفس منطق الويب في index.html.
 * الفصل عن أندرويد مقصود: الفحص الآلي بيقارن المخرجات بمرجع الجافاسكربت.
 */
final class StudyLogic {

    static final String[] DAYS = {"الأحد", "الاثنين", "الثلاثاء", "الأربعاء", "الخميس", "الجمعة", "السبت"};

    static final class Next {
        String head = "";
        String sub = "";
        String when = "";
        String left = "";
        long at = 0L;      /* بداية الجلسة بالمللي ثانية، صفر لو مفيش جلسات */
    }

    private StudyLogic() {
    }

    static String nAr(long n) {
        String s = String.valueOf(n);
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            b.append(c >= '0' && c <= '9' ? (char) ('٠' + (c - '0')) : c);
        }
        return b.toString();
    }

    static String hm(int m) {
        return pad(m / 60) + ":" + pad(m % 60);
    }

    private static String pad(int v) {
        return v < 10 ? "0" + v : String.valueOf(v);
    }

    static String leftTxt(int n) {
        if (n < 1) return "دلوقتي";
        if (n < 60) return "بعد " + nAr(n) + " دقيقة";
        int h = n / 60, m = n % 60;
        return "بعد " + nAr(h) + " ساعة" + (m > 0 ? " و" + nAr(m) + " دقيقة" : "");
    }

    /**
     * الجلسة الجاية خلال ٧ أيام. لو فيه جلسة شغالة الآن بترجع حيّة بالوقت الفاضل.
     * ds/starts/ends/subs: الجدول؛ n عدد الجلسات؛ todayStart: بداية اليوم بالمللي.
     */
    static Next next(long todayStart, int nowDow, int nowMin,
                     int[] ds, int[] starts, int[] ends, String[] subs, int n) {
        for (int k = 0; k < 7; k++) {
            int d = ((nowDow + k) % 7 + 7) % 7;
            int[] order = new int[n];
            int cnt = 0;
            for (int i = 0; i < n; i++) {
                if (ds[i] != d) continue;
                if (starts[i] < 0 || ends[i] <= starts[i]) continue;
                int j = cnt++;
                while (j > 0 && starts[order[j - 1]] > starts[i]) {
                    order[j] = order[j - 1];
                    j--;
                }
                order[j] = i;
            }
            for (int x = 0; x < cnt; x++) {
                int i = order[x];
                Next r = new Next();
                r.sub = subs[i] == null ? "" : subs[i];
                r.at = todayStart + (long) k * 86400000L + (long) starts[i] * 60000L;
                if (k == 0) {
                    r.head = "مذاكرة النهاردة";
                    if (nowMin >= starts[i] && nowMin < ends[i]) {
                        r.when = hm(starts[i]) + "–" + hm(ends[i]);
                        r.left = "فاضل " + nAr(ends[i] - nowMin) + " دقيقة";
                        return r;
                    }
                    if (starts[i] > nowMin) {
                        r.when = hm(starts[i]);
                        r.left = leftTxt(starts[i] - nowMin);
                        return r;
                    }
                } else {
                    r.head = "أقرب جلسة";
                    r.when = k == 1 ? "بكرة " + hm(starts[i]) : DAYS[d] + " " + hm(starts[i]);
                    r.left = "";
                    return r;
                }
            }
        }
        return null;
    }
}
