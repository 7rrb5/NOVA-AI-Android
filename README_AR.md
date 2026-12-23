# NOVA AI Android — v0.12.0

هذا المستودع يحتوي حاليًا على إعداد بناء APK عبر GitHub Actions. ملف المصدر الكامل لم يُرفع إلى GitHub بعد؛ يجب وضع الأرشيف التالي في جذر المستودع بالاسم نفسه:

`NOVA_AI_ANDROID_v0.12.0.zip`

بعد رفعه، يبدأ Workflow تلقائيًا. كما يمكن تشغيله يدويًا من تبويب **Actions** بعد رفع الأرشيف.

## بناء APK

1. افتح **Add file → Upload files** في جذر المستودع.
2. ارفع `NOVA_AI_ANDROID_v0.12.0.zip` دون تغيير الاسم.
3. انتقل إلى **Actions → Build NOVA AI Android APK**.
4. بعد اكتمال البناء بنجاح، نزّل Artifact باسم `nova-ai-debug-apk`.
5. فك ضغط Artifact وخذ الملف `app-debug.apk`.

عند التشغيل، يقوم الـ Workflow بفحص ZIP، واستخراج مصدر التطبيق، وإضافة مجلد المصدر إلى المستودع، وتشغيل 72 اختبارًا لخادم Python، ثم محاولة بناء APK باستخدام JDK 17 وGradle 9.4.1 وAndroid SDK 37.

## حالة التحقق من الحزمة

- سلامة الأرشيف: ناجحة.
- اختبارات Python محليًا: 72/72 ناجحة.
- بناء Android APK: لم يُنفذ بعد؛ النتيجة النهائية تعتمد على GitHub Actions.
- لا ترفع ملفات `.env` أو مفاتيح API أو مفاتيح التشفير إلى GitHub. استخدم `backend/.env.example` كقالب فقط.

## التقنيات

- Android: Kotlin وJetpack Compose.
- Backend: Python وFastAPI.
- التخزين: SQLite مع تشفير البيانات الحساسة.
