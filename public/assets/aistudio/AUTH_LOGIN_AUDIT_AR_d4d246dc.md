# تقرير فحص CloneSpace وإصلاح توافق تسجيل الدخول

**تاريخ الفحص:** 29 نوفمبر 2026  
**المشروع:** CloneSpace  
**الجهاز الظاهر في السجلات:** Xiaomi Redmi Note 9S — Android 12 / API 31 — MIUI V14.0.3.0.SJWMIXM  
**اللعبة في السجلات:** `com.dts.freefireth` (Free Fire)

## 1. خلاصة النتيجة

تم فحص ملفات المشروع المرفق، بما فيها طبقات تشغيل التطبيقات المستنسخة، واعتراض `Binder`، و`PackageManager`، و`ActivityManager`، ومسار OAuth داخل `VirtualBrowserActivity`، وإعادة توجيه ملفات اللعبة، وواجهات SAF، وسجلات الأعطال والصور المرفقة.

تم العثور على عدة عيوب حقيقية في توافق البيئة الافتراضية مع خدمات Google ومزودي تسجيل الدخول، ونُفذت تعديلات مصدرية محددة في نسخة المشروع الموجودة بهذا الأرشيف.

**لكن لا يمكن تأكيد اختفاء `ERROR_IN_PARAMS` نهائياً من دون بناء التطبيق وتشغيله على الهاتف ثم اختبار استجابة خادم Free Fire.** لم يظهر النص `ERROR_IN_PARAMS` في ملفات Java أو C++ الخاصة بـ CloneSpace؛ لذلك فالرسالة المعروضة في الصورة صادرة من مسار اللعبة/خدمة تسجيل الدخول، ولا يكشف مشروع CloneSpace وحده أي حقل طلب رفضه الخادم.

كذلك لم يتم إنشاء APK في بيئة الفحص: لا يوجد Android SDK/NDK أو Gradle مثبت هنا، وملفات تشغيل Gradle Wrapper غير مكتملة في الأرشيف. تفاصيل ذلك في القسم 8.

## 2. الأدلة المباشرة من السجلات

### 2.1 تعذّر على Google Play Services التعرّف على هوية حزمة اللعبة

في ملف السجل:

`public/assets/aistudio/Paste_November_28__2026_-_2_59PM_113a99f4`

توجد واقعة بتاريخ **28 نوفمبر 2026، 10:36:38** تقريباً، في العملية `:p4` الخاصة باللعبة:

```text
CLONE_CRASH
FATAL UNCAUGHT EXCEPTION thread=main | API=31 | MODEL=Redmi Note 9S
PROC=com.aistudio.clonespace.vbxkrm:p4
CLONE=com.dts.freefireth
Cause #1: java.lang.SecurityException
Unknown calling package name 'com.dts.freefireth'.
```

هذا دليل على أن Google Play Services رفضت طلباً من حزمة اللعبة الافتراضية لأنها لا تتعامل معها كتطبيق مثبت مستقل على الجهاز. هذا عيب في توافق خدمات Google مع هوية الحزمة داخل بيئة الاستنساخ. وهو دليل مهم في مسار الدخول، لكنه **ليس وحده إثباتاً أن هذا الاستثناء هو ردّ الخادم نفسه الذي أنتج `ERROR_IN_PARAMS`**.

لا يصح حل هذا النوع من الرفض بتزييف هوية الحزمة أو شهادة توقيع اللعبة أو نتائج Play Integrity/attestation. الحل السليم يحتاج دعماً رسمياً من اللعبة/مزود الخدمة للبيئة الافتراضية، أو تشغيل اللعبة مثبتة بالطريقة العادية خارج الاستنساخ.

### 2.2 المشروع كان يعيد كتابة معاملات Google وFirebase داخل Parcel

في النسخة الأصلية كان `GmsBinderProxy` يفعل أمرين خطرين:

- يستبدل قيمة `callingPackage` في طلب `IGmsServiceBroker.getService` من اسم حزمة التطبيق المستنسخ إلى اسم حزمة CloneSpace.
- يفحص رسائل `Parcel` عامة بحثاً عن نص يساوي اسم الحزمة ويستبدله، مع محاولة تفسير بعض SafeParcelable بشكل عام.

رسائل Binder/SafeParcelable ليست نصوصاً حرة. إعادة كتابة سلسلة نصية من دون معرفة المخطط الدقيق للرسالة قد تغيّر بيانات وصفية أو معاملات خدمة أو مصادقة غير مرتبطة باسم الحزمة. لا يمكن الجزم بأن هذا التعديل وحده سبب `ERROR_IN_PARAMS`، لكنه خلل برمجي مؤكد يمكنه إفساد بيانات الطلب.

**الإصلاح:** أُزيلت إعادة كتابة الحقول والنصوص من معاملات Google/Firebase. تمرر النسخة المعدلة بيانات الطلب كما وردت، وتُبقي فقط تغليف Binder الخاص بمسار callback/الخدمة عند الحاجة إلى توجيه خدمات البيئة الافتراضية. ويجري تمرير بايتات `GetServiceRequest` نفسها دون استبدال محتواها.

### 2.3 تطبيقات Facebook وX الأصلية كانت مخفية عن النظام

كانت `PackageManagerHook` تُظهر تطبيقات Facebook وFacebook Lite وMessenger وTwitter/X كأنها غير مثبتة، وتفلتر نتائج البحث عنها. كان هذا يمنع اللعبة من اكتشاف تطبيقات مزود تسجيل الدخول الموجودة فعلياً على الهاتف.

**الإصلاح:** أصبحت قائمة الحزم المخفية فارغة، وأُنشئت قائمة منفصلة `NATIVE_SSO_PACKAGES` حتى لا يحوّل محرك الاستنساخ طلب تسجيل الدخول إلى نسخة مستنسخة ثانية من تطبيق مزود الهوية. كما تم تصحيح `VirtualLauncher` لتمرير قيمة `sdkIntercept` الفعلية إلى قرار توجيه التطبيق؛ كان يمرر `false` ثابتة، مما يلغي المنع في ذلك المسار.

هذا التعديل يعيد ظهور التطبيقات الأصلية للنظام ويصحح قرار اختيار الهدف داخل CloneSpace، لكنه لا يضمن وحده نجاح رجوع OAuth من تطبيق خارجي إلى لعبة افتراضية؛ ذلك يعتمد أيضاً على رابط callback الذي تستخدمه اللعبة وطريقة تسجيله في النظام.

### 2.4 مسار Google OAuth الداخلي غير متوافق مع سياسة Google

المشروع يعترض روابط HTTP/HTTPS وخدمات Custom Tabs ويوجهها إلى `VirtualBrowserActivity` التي تستخدم `WebView` داخلياً لالتقاط رابط العودة وإرساله إلى النشاط الافتراضي.

يوجد في `VirtualBrowserActivity` فحص صريح لرسالة `disallowed_useragent` الخاصة بتسجيل الدخول عبر Google داخل WebView.

توثيق Google الرسمي يذكر صراحة أنها لا تدعم تسجيل الدخول عبر WebView مضمّن، وتوصي على Android باستخدام Credential Manager مع OAuth Client ID من نوع Android. كما يوصي توثيق Android باستخدام Custom Tabs عند التوجه إلى مزود هوية خارجي. لذلك فإن تغيير إعدادات الشبكة أو مسح ذاكرة التخزين المؤقت لا يعالج هذا التعارض المعماري.

**ما الذي لم أغيّره؟** لم أفتح Custom Tabs خارجياً بشكل أعمى. المتصفح الداخلي الحالي هو أيضاً المسار الذي يعرف كيف يلتقط بعض روابط العودة ويوجهها إلى النشاط داخل النسخة الافتراضية. فتح المتصفح الخارجي من دون مسار callback صالح قد يسمح بظهور صفحة تسجيل الدخول، لكنه لن يضمن أن اللعبة المستنسخة ستستقبل نتيجة تسجيل الدخول.

التصميم الصحيح للمرحلة التالية هو دمج مسار مصادقة رسمي يدعم callback موثقاً ومحدداً. يمكن استخدام AndroidX Auth Tab في الأنظمة والمتصفحات المدعومة، لكن يجب تصميم مسار fallback إلى Custom Tabs وIntent Filter بصورة صحيحة؛ Auth Tab ليس مفتاحاً عاماً يضمن توافق كل لعبة مغلقة المصدر.

### 2.5 فشل استنساخ Google Play Store بسبب صلاحية GServices محمية

تظهر سجلات عملية `:p5` الخاصة بـ `com.android.vending` فشل `Application.onCreate` بسبب:

```text
Permission Denial: opening provider
com.google.android.gsf.gservices.GservicesProvider
requires com.google.android.providers.gsf.permission.READ_GSERVICES
or com.google.android.providers.gsf.permission.WRITE_GSERVICES
```

وتظهر أيضاً أخطاء تتطلب `android.permission.DUMP` عند محاولة قراءة سجلات خروج العمليات. إعلان صلاحية محمية في Manifest لا يمنح التطبيق صلاحية نظام/توقيع لا يملكها.

**الإصلاح:** منع استيراد وتشغيل Google Play Store وGoogle Play Services وGoogle Services Framework كنسخ افتراضية، وإزالة إعلان `READ_GSERVICES` غير المفيد من Manifest. يجب استخدام مكونات Google الأصلية المثبتة على الهاتف، لا نسخها داخل CloneSpace.

### 2.6 فشل استنساخ DocumentsUI / منتقي الملفات

توجد في العملية `:p3` أخطاء تشغيل مباشرة من واجهة النظام:

```text
InflateException ... com.android.documentsui:layout/drag_shadow_layout
Failed to resolve attribute at index 3
```

كما تظهر أخطاء عند بدء بعض موفري المستندات لأن `DocumentsProvider` يتطلب خصائص تصدير ومنح URI مناسبة.

هذا يؤكد أن منتقي ملفات Android لا ينبغي تشغيله كنسخة تطبيق عادية داخل محرك الاستنساخ. المشروع لديه أصلاً مسار SAF و`PermissionProxyActivity` للتعامل مع واجهة النظام الأصلية.

**الإصلاح:** منع استنساخ/تشغيل DocumentsUI وPermissionController وPackageInstaller ومكونات المنصة المحمية المحددة في `ApkImporter` و`VirtualLauncher`.

## 3. مراجعة ملف حساب الضيف Guest

وجدت أن المشروع يتضمن مساراً مخصصاً لملفات Garena:

- يعيد `NativeEngine` توجيه المسارات مثل `/storage/emulated/0/com.garena.msdk` و`/mnt/sdcard/com.garena.msdk` إلى مجلد بيانات النسخة المستنسخة.
- ينشئ `SafStorageHelper` مجلد `com.garena.msdk` ويطلب من المستخدم منحه الإذن عبر منتقي ملفات Android (SAF).
- تتم مزامنة الملفات، ومنها أسماء مثل `guest100067.dat`، بين المجلد الخارجي المصرح به ومجلد النسخة الافتراضية.
- قبل تشغيل اللعبة، يستدعي `VirtualLauncher` مزامنة مجلد Garena إذا كان إذن SAF محفوظاً.

**مهم:** ظهور مجلد `com.garena.msdk` فارغاً عند فتحه لأول مرة لا يثبت وجود عطل؛ قد لا يكون ملف حساب الضيف قد أُنشئ بعد. كما أن عدم وجود ملف ضيف قبل نجاح إنشاء جلسة Guest لا يفسر تلقائياً رفض Google/Facebook أو `ERROR_IN_PARAMS`.

إذا سبق إنشاء حساب ضيف داخل نسخة اللعبة نفسها، فملفاته قد تكون محفوظة داخل `dataDir` الخاص بتلك النسخة. لا تحذف نسخة Free Fire أو بياناتها قبل نسخ ملفات الضيف احتياطياً. أما أذونات SAF فيجب منحها للمجلد المقصود عند ظهور الطلب، مع الضغط على «استخدام هذا المجلد».

## 4. التعديلات المطبقة في هذه النسخة

| الملف | التعديل |
|---|---|
| `app/src/main/java/com/example/clonespace/engine/hook/GmsBinderProxy.java` | إيقاف تعديل نصوص وحقول معاملات GMS/Firebase؛ تمرير بيانات الطلب دون إعادة كتابة محتواها، مع الإبقاء على تغليف callback Binder المطلوب لتوجيه الخدمة. |
| `app/src/main/java/com/example/clonespace/engine/hook/PackageManagerHook.java` | عدم إخفاء تطبيقات Facebook/X الأصلية عن PackageManager؛ فصل قائمة مزودي SSO الأصليين عن قائمة الحزم المخفية وتحديث التوثيق. |
| `app/src/main/java/com/example/clonespace/engine/VirtualLauncher.java` | منع توجيه مزودي SSO إلى نسخة افتراضية أخرى عندما يكون `sdkIntercept` مفعلاً، وتمرير قيمة الخيار الفعلية بدلاً من `false` الثابتة؛ رفض تشغيل نسخ مكونات النظام المحمية. |
| `app/src/main/java/com/example/clonespace/engine/ApkImporter.java` | منع استيراد أو إعادة استيراد مكونات Android/Google الأساسية المحددة. |
| `app/src/main/AndroidManifest.xml` | حذف طلب `READ_GSERVICES` غير القادر على منح صلاحية GServices المحمية. |
| `app/src/test/java/com/example/CloneSpaceUnitTest.java` | تحديث اختبارات ظهور مزودي SSO ومنع استنساخ مكونات المنصة ومسار توجيه التطبيقات. |

لم أغير مسار OAuth الخارجي أو آلية callback في المتصفح الداخلي؛ لأن فصلها من دون بناء callback بديل قد يكسر رجوع تسجيل الدخول إلى التطبيق المستنسخ.

## 5. ما لا يمكن حسمه أو إصلاحه من ملفات CloneSpace وحدها

1. لا يحتوي المشروع على مصدر Free Fire أو مصدر Firebase/Google/Facebook الخاص باللعبة؛ لذلك لا يمكن معرفة معامل خادم Free Fire الذي ولّد `ERROR_IN_PARAMS` من هذا الأرشيف فقط.
2. سجل `Unknown calling package name` يثبت وجود رفض من Google Play Services لهوية الحزمة داخل البيئة الافتراضية. لا يمكن إصلاحه بتعديل عشوائي لاسم الحزمة أو الشهادة أو بيانات Play Integrity.
3. Google Sign-In داخل WebView غير مدعوم رسمياً. يحتاج الحل إلى تكامل أصلي/رسمي أو مسار Auth Tab/Custom Tabs صحيح مع callback معروف، وليس مجرد فتح صفحة تسجيل الدخول في متصفح آخر.
4. دعم Facebook/X من تطبيقهما الأصلي يحتاج اختباراً فعلياً لمسار callback الخاص بإصدار اللعبة. إعادة ظهور التطبيقين في PackageManager تزيل عائقاً مؤكداً، لكنها ليست ضماناً لكل تدفق SSO.
5. لم يتم تشغيل اللعبة بعد التعديل على الهاتف، لذلك لا يوجد دليل عملي حتى الآن أن تسجيل الدخول نجح أو أن خادم اللعبة قبل الطلب.

## 6. طريقة اختبار النسخة المعدلة على الهاتف

1. احتفظ بنسخة احتياطية من بيانات CloneSpace وملفات مجلد `com.garena.msdk` قبل أي حذف. لا تحذف نسخة Free Fire القديمة إن كان عليها حساب ضيف تريد الاحتفاظ به.
2. ثبّت نسخة CloneSpace المبنية من المشروع المعدل.
3. احذف من قائمة النسخ داخل CloneSpace أي نسخ قديمة أنشأتها أنت من Google Play Store أو Google Play Services أو GSF أو DocumentsUI أو PermissionController أو PackageInstaller. لا تحاول تشغيلها كنسخ افتراضية؛ استخدم التطبيقات الأصلية التي يوفرها النظام.
4. اترك Google Play Services وPlay Store الأصليين مثبتين ومفعّلين على الهاتف، ولا تستوردهما إلى CloneSpace.
5. شغّل نسخة Free Fire المستنسخة الحالية أولاً بحساب الضيف، مع التأكد من عدم حذف بياناتها المحلية. عند طلب إذن مجلد Garena، اختر `com.garena.msdk` وامنح الإذن.
6. اختبر تسجيل الدخول من نسخة اللعبة المثبتة بالطريقة العادية خارج CloneSpace للمقارنة. إذا نجح خارج CloneSpace وفشل داخله، فهذا يرجح أن سبب المشكلة هو حدود توافق البيئة الافتراضية، وليس كلمة المرور أو الحساب وحده.
7. اختبر Facebook/X فقط مع التطبيق الأصلي مثبتاً. لا تعتبر ظهور صفحة التفويض وحده نجاحاً؛ يجب أن تعود اللعبة إلى جلستها بعد اكتمال التفويض.
8. بعد كل اختبار، استخرج سجل CloneSpace من وقت فتح زر الدخول حتى ظهور الخطأ. احذف أو اخفِ كلمات المرور ورموز OAuth وملفات تعريف الارتباط وأي رموز جلسة قبل مشاركة السجل.

## 7. مصادر التوثيق الرسمية

- Google — أفضل ممارسات تسجيل الدخول: يذكر أن Google لا تدعم WebView المضمّن لتسجيل الدخول، ويوصي بـ Credential Manager وتطبيق Android OAuth Client ID: https://developers.google.com/identity/siwg/best-practices
- Android Developers — استخدام WebView وCustom Tabs: يوصي بـ Custom Tabs عند الانتقال إلى مزود هوية خارجي، مع Credential Manager لمسارات الدخول الأصلية: https://developer.android.com/develop/ui/views/layout/webapps
- AndroidX AuthTabIntent: واجهة callback عبر Activity Result، أضيفت في AndroidX Browser 1.9.0: https://developer.android.com/reference/androidx/browser/auth/AuthTabIntent
- Android Developers — اختيار بنية المصادقة، يشرح أن Auth Tab متاح في Chrome 137+ مع AndroidX Browser 1.9.0، وأن fallback إلى Custom Tabs يتطلب Intent Filter في Manifest لاستقبال redirect: https://developer.android.com/identity/passkeys/architecture

## 8. حالة البناء والاختبار الآلي

لم يتم إنشاء APK ولم يتم تشغيل Unit Tests في بيئة الفحص للأسباب التالية:

- لا يوجد Android SDK أو NDK مضبوط في بيئة التنفيذ (`ANDROID_HOME` غير مضبوط).
- لا يوجد أمر `gradle` مثبت.
- الأرشيف يحتوي على `gradle/wrapper/gradle-wrapper.properties` فقط، ولا يحتوي على `gradlew` أو `gradlew.bat` أو `gradle-wrapper.jar`.
- إعداد Gradle يستخدم `compileSdk 34` وCMake `3.22.1` وNDK، ولا يمكن التحقق من ذلك من دون Android build tools.
- إعداد التوقيع يشير إلى `debug.keystore` و`my-upload-key.jks`، وهما غير موجودين في الأرشيف. ملف README يذكر إزالة ربط `debugConfig` للبناء المحلي حتى يستخدم Android Gradle Plugin توقيع debug الافتراضي. أما بناء Release فيتطلب ملف توقيع تملكه أنت.

تمت مراجعة الفروقات المصدرية وإجراء تحقق ساكن من ملفات XML ومراجع الدوال، لكن ذلك لا يعادل `assembleDebug` ولا اختبار تسجيل دخول حقيقياً على Redmi Note 9S.

**النتيجة النهائية:** النسخة المرفقة تحتوي على إصلاحات مصدرية لعيوب حقيقية في CloneSpace، لكنها ليست إعلاناً بأن كل طرق تسجيل الدخول في Free Fire أصبحت مضمونة. نقطة الحسم التالية هي بناء APK في بيئة Android صحيحة واختباره على الجهاز، ثم فحص سجل جديد لمعرفة ما إذا كان `Unknown calling package name` أو `disallowed_useragent` أو ردّ `ERROR_IN_PARAMS` ما زال يظهر.
