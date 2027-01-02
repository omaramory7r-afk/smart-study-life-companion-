# Lumen — تطبيق المذاكرة

تطبيق عربي للمذاكرة والقرآن، شغّال بدون إنترنت. التطبيق كله صفحة واحدة (`index.html`)، وملفوف لأندرويد كـ APK بيتنزّل من صفحة الإصدارات.

## التحميل

آخر نسخة من صفحة الإصدارات:
<https://github.com/omaramory7r-afk/smart-study-life-companion-/releases/latest>

الملف اسمه `rafiq-study-app.apk`، وموقّع بمفتاح ثابت من أول نسخة، فبيركب فوق أي نسخة قديمة من غير ما يمسح بياناتك.

## اللي جوّاه

- **جدول المذاكرة**: مواد وأوقات فراغ وامتحانات، توزيع تلقائي بياخد في حسبانه قرب الامتحان، تعليم كل جلسة خلصت، وقائمة «اللي فاتك».
- **المصحف**: النص القرآني كامل (من مشروع تنزيل) بدون إنترنت، بحث في نص الآيات، نسخ ومشاركة أي آية، أكتر من علامة، وتفسير الجلالين لكل آية.
- **الصلاة والأذكار**: مواقيت محسوبة على الجهاز، وتنبيهات أندرويد حقيقية بتشتغل والتطبيق مقفول، وويدجت بيحسب الصلاة القادمة بنفسه.
- **المذاكرة**: دفاتر، مكتبة ملفات، بطاقات مراجعة بتكرار متباعد، وشرح بالصوت من Gemini بمفتاح المستخدم.
- **البيانات**: نسخة احتياطية كاملة في ملف واحد على التليفون، واستيراد بيرجّع كل حاجة.

## إزاي البيلد بيحصل

كل دفع لفرع `main` بيلمس `index.html` أو `android/**` أو الوركفلو نفسه بيشغّل GitHub Actions (`.github/workflows/android.yml`):

1. يتأكد إن كل السكربتات اللي جوّه `index.html` سليمة (`.github/scripts/check-inline-js.mjs`)، فأي غلطة كتابة بتوقف البيلد.
2. ينسخ `index.html` جوّه الـ APK.
3. يبني APK موقّع، ويتحقق من التوقيع، وينشر Release بتاج `apk-YYYYMMDD-HHMMSS` مع الحجم وبصمة SHA-256.
4. يبني كمان **AAB** لـ Google Play (`bundleRelease`)، ويتأكد إن الملف موجود ومتوقّع (`jar verified`) وجواه `base/manifest/AndroidManifest.xml`، ويرفعه كـ Artifact اسمه `lumen-release-aab` (مش بينزل في الـ Release، عشان الـ Release تفضل للـ APK بس).

الأدوات: AGP 8.13.2 وGradle 8.13 وJDK 17، عشان `compileSdk`/`targetSdk` 36 (متطلب Google Play من 31 أغسطس 2026).

الأسرار المطلوبة في إعدادات الريبو: `KEYSTORE_BASE64` و`KEYSTORE_PASSWORD` و`KEY_PASSWORD` و`KEY_ALIAS`.

## قبل أي نسخة جديدة

- ارفع `versionCode` و`versionName` في `android/app/build.gradle`.
- حدّث `WHATS_NEW.md` في نفس الكوميت: شاشة «فيه تحديث» جوّه التطبيق بتقرأ الملف ده من تاج الإصدار.

## النموذج المحلي (Llama)

مفيش نموذج ذكاء اصطناعي محلي في النسخة اللي بتتنشر: `android/app/src/main/cpp/` و`LlamaBridge.java` موجودين في الريبو كمصدر مش مبني (مفيش `externalNativeBuild` ولا `jniLibs`)، والواجهة (`index.html`) مش بتنادي عليهم خالص. القرار المتخذ: الميزة **مخفية ومش متبنية**، والذكاء الاصطناعي كله شغال أونلاين بمفاتيح المستخدم (Gemini ثم Groq/OpenRouter). لو رجعنا نبنيها بعدين، لازم `externalNativeBuild` + مكتبة `liblumenllama` + دعم 16KB page size.

## فحص محلي

- افتح `index.html` في المتصفح: كل حاجة شغالة ما عدا حاجات أندرويد (التنبيهات، الويدجت، الحفظ في التنزيلات).
- فحص سكربتات الصفحة: `node .github/scripts/check-inline-js.mjs index.html`

## الخصوصية وGoogle Play

- سياسة الخصوصية العامة: [`privacy.html`](privacy.html) — بتتنشر على GitHub Pages على `https://omaramory7r-afk.github.io/smart-study-life-companion-/privacy.html`، وده اللينك اللي بيتحط في Play Console.
- متطلبات الرفع الباقية والردود المقترحة على Data safety: [`PLAY-CHECKLIST.md`](PLAY-CHECKLIST.md).

## شكل الريبو

```
index.html                  التطبيق كله (واجهة + بيانات المصحف والتفسير)
privacy.html                سياسة الخصوصية العامة (GitHub Pages)
PLAY-CHECKLIST.md           متطلبات Google Play الباقية وData safety
WHATS_NEW.md                اللي اتغيّر في كل نسخة، بيتقري من جوّه التطبيق
android/                    مشروع أندرويد: جافا + الموارد + البيلد
.github/workflows/android.yml   البيلد والنشر
.github/scripts/            فحص الجافاسكربت قبل البيلد
```

## الترخيص

MIT — شوف [`LICENSE`](LICENSE).
