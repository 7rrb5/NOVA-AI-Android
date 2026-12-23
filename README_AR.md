# NOVA AI Android — v0.12.0

تم رفع الأرشيف الأصلي باسم `NOVA_AI_ANDROID_v0.12.0.zip`، ثم استخراج مصدر التطبيق وتسجيله كاملًا داخل:

`NOVA_AI_ANDROID_v0.12.0/`

## حالة البناء — ناجح

- اختبارات Backend: **72/72 ناجحة**.
- `gradle assembleDebug`: **نجح** عبر GitHub Actions يوم 23 ديسمبر 2026.
- APK Debug: تم إنشاؤه ورفعه باسم `nova-ai-debug-apk`.
- تم تنزيل APK والتحقق من سلامة ملف ZIP وملف APK.
- إعدادات البناء المستخدمة: JDK 17 وGradle 9.4.1 وAndroid SDK Platform 36 وBuild Tools 36.0.0.
- `compileSdk=36` و`targetSdk=36` و`minSdk=26`.
- Compose BOM 2026.03.00 وCore KTX 1.17.0.

[فتح تشغيل البناء الناجح في GitHub Actions](https://github.com/7rrb5/NOVA-AI-Android/actions/runs/51305440872)

Artifact باسم `nova-ai-debug-apk` متاح في صفحة التشغيل حتى 6 يناير 2027.

## تثبيت APK

1. نزّل Artifact `nova-ai-debug-apk` من صفحة Actions أعلاه.
2. فك ضغطه.
3. ثبّت `app-debug.apk` على جهاز Android.

هذا إصدار Debug تجريبي، وليس إصدار Release موقّعًا للنشر العام. لم يتم اختباره على جهاز فعلي بعد.

## محرر الأكواد في 0.12.0

- تلوين أساسي للكود حسب نوع الملف.
- بحث داخل الملف مع تمييز النتائج.
- تراجع وإعادة حتى 100 خطوة.
- معاينة HTML محلية مع تعطيل JavaScript والوصول إلى ملفات الجهاز والتحميل الشبكي.

## الأمان

لا ترفع ملفات `.env` أو مفاتيح API أو مفاتيح التشفير الحقيقية إلى المستودع. استخدم `backend/.env.example` كقالب فقط، واضبط مفاتيح مزود النموذج على خادم NOVA لا داخل APK.

## التقنيات

- Android: Kotlin وJetpack Compose.
- Backend: Python وFastAPI.
- التخزين: SQLite مع تشفير البيانات الحساسة.
