# 🎬 ArProv - إضافات كلاود ستريم عربية احترافية

<p align="center">
  <img src="https://img.shields.io/badge/Project-ArProv-blueviolet?style=for-the-badge&logo=android" alt="ArProv">
  <img src="https://img.shields.io/badge/Kotlin-Expert-7F52FF?style=for-the-badge&logo=kotlin" alt="Kotlin">
  <img src="https://img.shields.io/badge/Status-Optimized-green?style=for-the-badge" alt="Status">
</p>

<p align="center">
  <strong>المعيار الذهبي للمحتوى العربي على كلاود ستريم. نظيف، عالي الأداء، ومدعوم من المجتمع.</strong>
</p>

<p align="center">
  <strong>العربية</strong> | <a href="README_EN.md"><strong>English</strong></a>
</p>

## 📊 الإحصائيات
- **المواقع النشطة**: 21+ موقع
- **المستخرجات**: 15+ مستخرج
- **اللغات**: العربية والإنجليزية
- **الجودة**: 4K، 1080p، 720p

---

## 🏗️ هندسة النظام

تم تصميم ArProv بهندسة معيارية تفصل بين جلب المحتوى (Providers) وبين استخراج روابط الفيديو (Extractors). يضمن ذلك أقصى قدر من الاستقرار وسهولة الصيانة.

```mermaid
graph TD
    User([User App]) --> Core[CloudStream Core]
    Core --> Providers[ArProv Providers Library]
    
    subgraph "منطق ArProv"
        Providers --> CP[Cima4u Forum]
        Providers --> AS[ArabSeed]
        Providers --> AK[Akwam]
        
        CP --> tier[منطق الملصقات المتعدد]
        CP --> ajax[استخراج المشغل عبر AJAX]
    end
    
    ajax --> Ext[صندوق المستخرجات المشترك]
    Ext --> FM[FileMoon]
    Ext --> DM[DoodStream]
    Ext --> ST[StreamTape]
    
    FM --> CDN[(CDN / خوادم الفيديو)]
    DM --> CDN
    ST --> CDN
    
    style ArProv Logic fill:#f9f,stroke:#333,stroke-width:2px
```

---

## 🚀 المميزات الرئيسية

*   🛡️ **استخراج الملصقات المتدرج**: منطق خاص لضمان معدل التقاط 100% لملصقات الأفلام باستخدام نطاق واجهة المستخدم المحلي وبدائل العلامات الوصفية الآمنة.
*   ⚡ **استرجاع المشغل عبر AJAX**: التواصل المباشر مع واجهات الخادم الخلفية (`admin-ajax.php`) لتجاوز أكواد الواجهة الأمامية المعقدة.
*   🌍 **توافق عالمي**: محسن لواجهات Android و Android TV و الويب.
*   💎 **جودة ممتازة**: دعم البث المتعدد الدقة (4K, 1080p, 720p).

---

## 📦 دليل الإضافات

> [!IMPORTANT]
> **تحقق من الحالة**: جميع الإضافات المذكورة أدناه تعمل بكامل طاقتها ومحسنة، باستثناء تلك المذكورة في قسم **المحظورة / غير العاملة**.

### ✅ نشطة ومحسنة
| الإضافة | النوع | اسم الحزمة | ملاحظات الحالة |
| :--- | :--- | :--- | :--- |
| **ArabSeed** | أفلام ومسلسلات | `com.lagradost.cloudstream3.arabseed` | تعمل |
| **Akwam** | ترفيه عام | `com.lagradost.cloudstream3.akwam` | تعمل |
| **FaselHD** | عربي وعالمي | `com.lagradost.cloudstream3.faselhd` | تعمل (CloudStream) / تحتاج FlareSolverr في Stremio |
| **Anime4up** | أنمي وأفلام | `com.lagradost.cloudstream3` | تعمل |
| **MovizLand** | أفلام ومسلسلات | `com.lagradost.cloudstream3.movizlands` | المسلسلات تعمل / الأفلام: `upbom.cam` فارغ و `playmogo` محجوب بـ CF |
| **Cima4U** | أفلام ومسلسلات | `com.lagradost.cloudstream3.cima4u` | تعمل (تم تحديث روابط `/category/movies/` و `/series/` و `/anime/`) |
| **CimaClub** | أفلام ومسلسلات | `com.lagradost.cloudstream3.cimaclub` | تعمل (تم إصلاح MixDrop عبر `unpackPacker`) |
| **QisatTv** | مسلسلات وقصص | `com.lagradost.cloudstream3.qisat` | تعمل |
| **Fushaar** | أفلام ومسلسلات | `com.lagradost.cloudstream3.fushaar` | الأفلام تعمل / المسلسلات: نطاق `w.shadwo.pro` متوقف (parked) |
| **EgyBest** | أفلام ومسلسلات | `com.lagradost.cloudstream3.egybest` | تعمل |
| **EgyDead** | أفلام ومسلسلات | `com.lagradost.cloudstream3.egydead` | تعمل |
| **MyCima** | أفلام ومسلسلات | `com.lagradost.cloudstream3.mycima` | تعمل |
| **Shahid4u** | أفلام ومسلسلات | `com.lagradost.cloudstream3.shahid4u` | تعمل |
| **RistoAnime** | أنمي متخصص | `com.lagradost.cloudstream3.ristoanime` | تعمل |
| **Tuk Tuk Cinema** | أفلام ومسلسلات | `com.lagradost.cloudstream3.tuk` | تعمل |
| **TopCinema** | أفلام ومسلسلات | `com.lagradost.cloudstream3.topcinema` | تعمل |
| **iFilmTV (Arabic)** | أفلام ومسلسلات + بث مباشر | `com.lagradost.cloudstream3.ifilmtv` | تعمل |
| **iFilmTV (English)** | Series & Movies + Live | `com.lagradost.cloudstream3.ifilmtv` | تعمل |
| **iFilmTV (فارسی)** | سریال و فیلم + پخش زنده | `com.lagradost.cloudstream3.ifilmtv` | تعمل |
| **GogoAnime** | أنمي (Sub/Dub) | `com.lagradost.cloudstream3.gogoanime` | تعمل (CloudStream) |
| **Shoffree** | أفلام ومسلسلات | `com.lagradost.cloudstream3.shoffree` | تعمل (CloudStream) / تحتاج FlareSolverr في Stremio |

> [!NOTE]
> **Fushaar**: قد تفتقد بعض الملصقات، كما أن حلقات المسلسلات تشير حالياً إلى نطاق متوقف (`w.shadwo.pro`). هذه مشكلة من الموقع المصدر وليس من الإضافة.
> **MovizLand**: الأفلام تعتمد حالياً على `upbom.cam` (مشغل فارغ) و `playmogo.com` (حماية Cloudflare 403).

### 🚫 محظورة / متوقفة / تحت الصيانة
هذه الإضافات متوقفة حالياً لانتهاء نطاقات مواقعها أو خضوع مشغلاتها للصيانة وتغيير الحمايات.

| الإضافة | السبب | الحالة |
| :--- | :--- | :--- |
| **Alkawthar TV (قناة الكوثر)** | فشل DNS / انتهاء مهلة الاتصال (`alkawthartv.ir`) | `Unreachable` |
| **WitAnime** | تغيير مسار API (`POST /sources` يعيد `404`) | `Under Maintenance` |
| **GateAnime** | توقف الموقع وانتهاء النطاق (`cdn-cgi/content`) | `Disabled` |
| **Cima4u Forum** | توقف المنتدى وموقعه القديم ولا يوجد بديل حالياً | `Disabled` |
| **CimaNow** | حماية Cloudflare Turnstile / توقف المشغلات العامة (تحت الصيانة) | `Under Maintenance` |
| **CimaLeek** | تغيير نظام السيرفرات وحماية Turnstile (تحت الصيانة) | `Under Maintenance` |
| **AnimeBlkom** | حظر Cloudflare | `Disabled` |
| **FajerShow** | حظر Cloudflare | `Disabled` |
| **ShahidMBC** | حظر جغرافي / DRM | `Disabled` |
| **Animeiat** | الموقع مغلق | `Disabled` |

---

## 🌐 إضافة Stremio (ArProv Stremio Addon)

تتوفر أيضاً نسخة مباشرة لإضافة **Stremio** مستضافة على Cloudflare Workers وتضم 17 مصدراً (39 قائمة):

- **صفحة الإعداد والتثبيت (اختيار المصادر):** [https://arabian.yamado.workers.dev/](https://arabian.yamado.workers.dev/)
- **رابط Manifest المباشر:** `https://arabian.yamado.workers.dev/manifest.json`
- **الإصدار الحالي:** `v0.1.6`

---

## 🔧 التثبيت والإعداد

> [!IMPORTANT]
> **مكون مطلوب**: يجب عليك تثبيت إضافة **Extractors** من هذا المستودع. تعتمد معظم الإضافات (مثل Fushaar و Akwam وغيرها) على صندوق المستخرجات المشترك لجلب روابط الفيديو. بدونها، ستظهر لك رسالة "No link found".

### المستودعات الفورية
يمكنك استخدام **الكود المختصر** (shortcode) مباشرة في CloudStream:
```text
arprov
```

أو انسخ هذا الرابط والصقه في إعدادات مستودعات CloudStream:

```text
https://raw.githubusercontent.com/ramailo1/arprov/main/repo.json
```

### البناء اليدوي
```bash
./gradlew build
```

---

## 📝 الحقوق والمسؤولية القانونية

> [!NOTE]
> هذا المشروع هو نسخة محسنة ومطورة من [dhomred/cloudstream-extensions-arabic-v2](https://github.com/dhomred/cloudstream-extensions-arabic-v2).
> تمت إعادة الهيكلة والصيانة بواسطة **ramailo1**.

## 🏆 لوحة الشرف
نكرم العقول المبدعة التي ساهمت في نجاح ArProv.

| المساهم | الإنجاز | الأثر |
| :--- | :--- | :--- |
| **[Abodabodd](https://github.com/Abodabodd)** | **منطق تجاوز الحماية والخوادم** | فتح إمكانيات إضافة `CimaNow`. |
| **[dhomred](https://github.com/dhomred)** | **المعماري الأصلي** | مؤسس إضافات الإصدار الثاني (v2). |

هل تريد أن تكون هنا؟ أرسل إصلاحاً أو إضافة جديدة!

مرخص تحت رخصة **MIT**. راجع ملف [LICENSE](LICENSE) لمزيد من المعلومات.

---

<p align="center">
  ⭐ <strong>ادعم عملنا عبر وضع نجمة للمستودع!</strong> ⭐
</p>