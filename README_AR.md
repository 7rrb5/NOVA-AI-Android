# NOVA AI Android — v0.12.0

تم رفع أرشيف المصدر الكامل إلى جذر المستودع باسم `NOVA_AI_ANDROID_v0.12.0.zip`.

بعد تشغيل GitHub Actions، يُستخرج المصدر داخل المجلد:

`NOVA_AI_ANDROID_v0.12.0/`

## البناء والاختبارات

يعمل Workflow باسم **Build NOVA AI Android APK**. يقوم بفحص الأرشيف، واستخراج المصدر، وإضافة شجرة المصدر إلى GitHub، وتشغيل اختبارات Python، ثم بناء APK تجريبي.

- اختبارات الخادم محليًا: 72/72 ناجحة.
- فحص ZIP: ناجح.
- بناء Android: راجع حالة آخر تشغيل في تبويب Actions؛ لا تعتبر APK جاهزًا قبل ظهور نجاح خطوة **Build debug APK** ووجود Artifact باسم `nova-ai-debug-apk`.

## تنزيل APK

بعد نجاح Workflow:
1. افتح **Actions**.
2. اختر آخر تشغيل ناجح من **Build NOVA AI Android APK**.
3. من قسم **Artifacts** نزّل `nova-ai-debug-apk`.
4. استخرج `app-debug.apk`.

## الأمان

لا ترفع ملفات `.env` أو مفاتيح API أو مفاتيح تشفير حقيقية إلى المستودع. استخدم `backend/.env.example` كقالب فقط.

## التقنيات

- Android: Kotlin وJetpack Compose.
- Backend: Python وFastAPI.
- التخزين: SQLite مع تشفير البيانات الحساسة.
