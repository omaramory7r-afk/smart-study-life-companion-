package com.omaramory.rafiq;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * يستقبل منبّه الصيانة اليومي وتغييرات الوقت والمنطقة الزمنية، ويعيد جدولة
 * تنبيهات الصلاة والمذاكرة والأذكار من غير ما يحتاج التطبيق يتفتح.
 */
public class AutoReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context c, Intent intent) {
        String a = intent == null ? "" : String.valueOf(intent.getAction());
        boolean force = Intent.ACTION_TIME_CHANGED.equals(a)
                || Intent.ACTION_TIMEZONE_CHANGED.equals(a);
        try {
            Auto.rearm(c, force);
        } catch (Exception ignored) {
        }
    }
}
