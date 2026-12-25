# VpnM — نقشه جامع معماری، منطق و قرارداد رفتاری
**تاریخ تهیه:** 2026-12-25  
**مخزن:** `morteza-taheri/VpnM`  
**شاخه مبنا:** `audit/auto-mode-strict-audit`  
**وضعیت سند:** نقشه معماری مبتنی بر ساختار و کد قابل مشاهده در شاخه ممیزی؛ این سند به‌تنهایی تأیید سلامت همه ماژول‌ها یا آمادگی ادغام نیست.

> این سند دو موضوع را از هم جدا می‌کند: «آنچه اکنون در کد وجود دارد» و «قرارداد رفتاری که سیستم باید رعایت کند». هر جا پیاده‌سازی هنوز آزمون یا شواهد کافی ندارد، آن مورد صریحاً به‌عنوان شکاف/نیازمند راستی‌آزمایی مشخص شده است. وجود یک کلاس یا مسیر کد، اثبات اجرای صحیح آن نیست.

---

## 1. هدف و نمای کلی سیستم

VpnM یک کلاینت VPN چندپروتکلی Android است. برنامه علاوه بر رابط کاربری، مسئول کشف و نگهداری فهرست سرورها، مدیریت تنظیمات و داده‌های محلی، اتصال دستی، انتخاب خودکار سرور و پروتکل (Auto Mode)، پایش سلامت تونل، مسیریابی ترافیک و هماهنگی چند موتور VPN مستقل است.

### 1.1 اجزای اصلی

| لایه | مسئولیت اصلی | کد/ماژول شاخص |
|---|---|---|
| رابط کاربری | صفحات، تنظیمات، فرمان‌های کاربر و نمایش وضعیت | `app/.../ui`, `activities`, `viewmodels` |
| هماهنگ‌کننده برنامه | ساخت وابستگی‌ها، دیتابیس‌ها، تنظیمات و Scopeهای برنامه | `App.kt`, `DataUtil.kt` |
| دامنه Auto Mode | انتخاب سرور/پروتکل، retry، timeout، Stop/Skip و recovery | `automode/AutoModeController.kt` |
| تطبیق Android | تبدیل تصمیم دامنه به فرمان واقعی سرویس‌ها | `automode/AndroidConnectionAdapter.kt` |
| وضعیت و مالکیت VPN | وضعیت واحد برنامه و تشخیص مالک واقعی نشست | `state/GlobalVpnTracker.kt`, `routingCore` |
| موتورهای VPN | اجرای واقعی تونل و چرخه عمر پروتکل | `:vpnLib`, `:SoftEtherClient`, `:sstpClient` |
| داده سرورها | دریافت، تجزیه، ادغام، ذخیره، رتبه‌بندی و بازیابی | `collector`, `parser`, `merger`, `repository`, `db` |
| تاریخچه و کیفیت | ثبت نتیجه واقعی اتصال و داده عملکرد | `history`, `ranking`, `automode/AutoModeHistory.kt` |
| DNS و Routing | DNS سفارشی، مستثنی‌سازی برنامه‌ها و Split Routing | `utils`, `routingCore`, adapterها |
| انتشار و کنترل کیفیت | تست، CI، نسخه‌بندی و بسته‌بندی | `.github/workflows`, Gradle |

### 1.2 نمودار ارتباط لایه‌ها

```mermaid
flowchart TD
    UI[Compose UI / Activities] --> VM[ViewModels]
    VM --> APP[App / DataUtil]
    VM --> AME[AutoModeEngine]
    APP --> DB[(Room databases)]
    APP --> COL[Collector / ServerListUpdater]
    COL --> SRC[VPN Gate HTML / API / Mirrors / Emergency CSV]
    COL --> PAR[Parsers + Validation]
    PAR --> MERGE[Provenance-aware Merger]
    MERGE --> REPO[VpnServerRepository]
    REPO --> DB
    DB --> AME
    AME --> CTRL[AutoModeController]
    CTRL --> ADAPTER[AndroidConnectionAdapter]
    ADAPTER --> TRACK[GlobalVpnTracker / Session identity]
    ADAPTER --> SE[SoftEtherClient]
    ADAPTER --> OVPN[vpnLib / OpenVPN]
    ADAPTER --> SSTP[sstpClient / SSTP]
    ADAPTER --> ROUTE[routingCore]
    SE --> TRACK
    OVPN --> TRACK
    SSTP --> TRACK
    TRACK --> CTRL
    TRACK --> UI
    CTRL --> HIST[(Server history)]
    HIST --> CTRL
```

این نمودار مرز مسئولیت‌ها را نشان می‌دهد، نه ترتیب قطعی تمام callbackها. ترتیب واقعی اتصال/قطع باید در هر موتور و Adapter با آزمون lifecycle تأیید شود.

---

## 2. ساختار مخزن و ماژول‌های Gradle

ماژول‌های Gradle ثبت‌شده در `settings.gradle`:

- `:app` — برنامه اصلی، UI، منطق انتخاب و مدیریت سرور، Auto Mode و اتصال دستی.
- `:vpnLib` — کتابخانه/موتور OpenVPN و منابع مرتبط.
- `:SoftEtherClient` — پیاده‌سازی SoftEther شامل Kotlin/Java، کد C/C++ و JNI و کتابخانه‌های بومی.
- `:sstpClient` — کلاینت SSTP و سرویس Android آن.
- `:routingCore` — هسته مشترک هویت نشست و سیاست/رویدادهای Routing و مالکیت.

### 2.1 ماژول app

ریشه کد: `app/src/main/java/vn/unlimit/vpngate`

- `activities/`: Activityهای Android مانند `MainActivity`, `DetailActivity`, `SplashActivity` و مسیر L2TP.
- `ui/`: رابط Compose؛ صفحه‌های Home، Auto Mode، Settings، Status، Detail، About و اجزای مشترک.
- `viewmodels/`: اتصال UI به داده و عملیات؛ از جمله `AutoModeViewModel`.
- `automode/`: هسته انتخاب/تلاش/بازیابی خودکار، هویت تلاش، مالکیت، watcher، probe و log.
- `data/model/`: مدل‌های دامنه و داده پروتکل.
- `data/remote/`: دریافت HTTP، mirror، emergency source، داده سرور دستی و دانلود پروفایل.
- `repository/`: مرز دسترسی به فهرست سرورها، به‌روزرسانی، import، retention و profile management.
- `parser/`: parserهای VPN Gate HTML/API، CSV اضطراری و OpenVPN profile.
- `merger/`: ادغام چند منبع و ثبت provenance/conflict.
- `ranking/`: محاسبه امتیاز کیفیت سرور.
- `db/`: دیتابیس اصلی و DAOهای سرور و برنامه‌های مستثنا.
- `history/`: دیتابیس جداگانه تاریخچه اتصال/کیفیت و خلاصه‌های شبکه.
- `state/`: وضعیت سراسری VPN و تطبیق رخدادهای موتورهای مختلف.
- `network/`: reachability و resolution مربوط به endpoint.
- `utils/`: تنظیمات، DNS، Split Routing، Notification و ابزارهای مشترک.
- `favourites/`: سرورهای محبوب.
- `update/`: بررسی نسخه و اطلاعات به‌روزرسانی برنامه.
- `collector/`: ابزارهای تشخیصی جمع‌آوری داده.

### 2.2 فایل‌های راه‌اندازی مهم

- `app/src/main/AndroidManifest.xml`: مجوزهای شبکه، وضعیت شبکه، Foreground Service، اعلان‌ها، باتری و ثبت سرویس OpenVPN. سرویس‌های SoftEther و SSTP در Manifest ماژول‌های خود نیز تعریف می‌شوند.
- `App.kt`: ساخت دیتابیس‌ها، DAOها، history sink و کارهای startup. کارهای seed/maintenance باید در background انجام شوند و نباید شروع UI یا اتصال را مسدود کنند.
- `DataUtil.kt`: لایه خواندن/نوشتن تنظیمات و ترجیحات. این کلاس باید مرجع واحد تنظیمات باشد؛ کپی کردن مقدار پیش‌فرض در Controller یا Adapter ممنوع است.
- `settings.gradle`: مرز ماژول‌های Gradle.

---

## 3. معماری داده و چرخه عمر فهرست سرورها

### 3.1 منابع داده

منابع شناخته‌شده در ساختار برنامه:
1. VPN Gate HTML directory و mirrorهای معتبر.
2. VPN Gate API/CSV به‌عنوان مسیر جایگزین محدود، نه جایگزین کامل HTML.
3. Emergency CSV sourceهای قابل پیکربندی.
4. سرورهای دستی و داده‌های importشده از CSV.

هر منبع باید شناسه و منشأ خود را حفظ کند. داده دریافتی تا قبل از parse و validation نباید وارد دیتابیس اصلی شود.

### 3.2 مسیر پردازش

```mermaid
flowchart TD
    A[Refresh request / Scheduler] --> B[Choose network route]
    B --> C[Fetch source]
    C --> D[Parse HTML / API / CSV]
    D --> E[Validate schema and dataset integrity]
    E -->|invalid / degraded| F[Reject snapshot; preserve last-known-good]
    E -->|valid| G[Normalize records + provenance]
    G --> H[Merge conflicts and protocol fields]
    H --> I[Apply exclusions / dedupe / retention cap]
    I --> J[Atomic repository/database update]
    J --> K[Recompute quality and notify observers]
```

مسئولیت‌ها:
- `HttpFetcher`, `MirrorRegistry`, `SourceDiscoveryCoordinator`, `SourceProbe`: دریافت و انتخاب مسیر/منبع.
- `VpnGateHtmlParser`, `VpnGateApiParser`, `EmergencyCsvParser`: تبدیل ورودی به رکوردهای ساخت‌یافته.
- `DatasetIntegrity`: جلوگیری از جایگزینی دیتاست سالم با پاسخ ناقص یا خراب.
- `VpnServerMerger` و `Provenance`: ادغام بر اساس منبع، حفظ منشأ و ثبت اختلاف‌های قابل مشاهده.
- `ServerListUpdates` و `VpnServerRepository`: مرز commit داده پذیرفته‌شده به دیتابیس.
- `ServerListCap`, `ServerPurge`, `DeletedServers`: ظرفیت، حذف و retention.

### 3.3 قراردادهای داده

- هر پورت متعلق به همان پروتکل/transport است؛ پورت TCP نباید برای اثبات قابلیت UDP استفاده شود.
- برای SSTP، پورت منتشرشده، پورت پیش‌فرض و پورت نامشخص سه حالت جدا هستند. UNKNOWN نباید به‌طور حدسی به 443 تبدیل شود.
- وجود لینک دانلود OpenVPN به معنی آماده بودن پروفایل نیست. برای Auto Mode باید بایت‌های پروفایل معتبر و محلی موجود باشند.
- منبع، تعداد منابع مستقل، تعارض‌ها و آخرین زمان مشاهده باید قابل ردیابی باشند.
- سرور دستی نباید در refresh عادی حذف شود؛ تعارض فیلدها باید قابل مشاهده باشد، نه اینکه بی‌صدا پاک شود.
- اگر validation شکست خورد، آخرین دیتاست سالم باید باقی بماند.

### 3.4 دیتابیس‌ها

**دیتابیس اصلی** با نام `vpn_gate_connector`:
- فهرست سرورها و اطلاعات پروتکل.
- برنامه‌های مستثنا از VPN.
- تنظیمات Emergency Source.
- سرورهای دستی و داده‌های مرتبط.

**دیتابیس تاریخچه** با نام `vpn_server_history.db`:
- رخدادهای تلاش و نتیجه اتصال.
- عملکرد تفکیک‌شده بر اساس سرور، پروتکل و نوع شبکه.
- پنجره‌های throughput و خلاصه‌های کیفیت.
- شواهد Wi-Fi SSID فقط در صورت فعال بودن اجازه کاربر.

تاریخچه عملکردی نباید به‌عنوان مرجع قطعی اتصال فعال استفاده شود. وضعیت فعلی تونل از tracker و مالکیت نشست می‌آید؛ تاریخچه صرفاً ورودی رتبه‌بندی و تحلیل است.

---

## 4. معماری Auto Mode / Auto Connect

Auto Mode مهم‌ترین هماهنگ‌کننده سطح برنامه است. این بخش خودش socket یا تونل VPN ایجاد نمی‌کند؛ تصمیم می‌گیرد «کدام سرور و کدام پروتکل» و سپس از Adapter می‌خواهد سرویس واقعی را راه‌اندازی کند.

### 4.1 اجزای اصلی

| فایل/کلاس | وظیفه |
|---|---|
| `AutoModeEngine` | singleton در سطح process، ساخت Controller و تأمین candidateها |
| `AutoModeController` | ماشین حالت، انتخاب، retry، timeout، Stop/Skip و recovery |
| `AutoModeCandidate` | snapshot مستقل از Android object برای تصمیم‌گیری JVM |
| `AutoModeProtocol` | هویت دقیق protocol/transport و endpoint mapping |
| `AndroidConnectionAdapter` | dispatch به SoftEther/OpenVPN/SSTP و انتظار برای نتیجه |
| `AttemptIdentity` / `AttemptOwnershipLedger` | تشخیص اینکه رخداد متعلق به کدام تلاش است |
| `GlobalVpnTracker` | snapshot وضعیت VPN فعال در سطح برنامه |
| `TunnelStateWatcher`, `TunnelLivenessWatchdog` | مشاهده تغییر وضعیت و بررسی زنده‌بودن تونل |
| `ServerQuarantine`, `TunnelLossPolicy`, `AutoModeRecoveryPolicy` | مهار سرورهای ناپایدار و سیاست بازیابی |
| `AutoModeHistory` و `ServerHistorySink` | ثبت نتیجه و داده عملکرد |
| `AutoModeNotifier`, `AutoModeLogStore` | اعلان و گزارش قابل مشاهده |

### 4.2 منطق شروع

هنگام Start:
1. فرمان Start با قفل transition هماهنگ می‌شود تا دو شروع هم‌زمان دو run نسازند.
2. یک run/session epoch و Job مالک ایجاد می‌شود.
3. وضعیت VPN موجود بررسی می‌شود. اگر نشست دستی یا نشست متعلق به run دیگر فعال است، Auto Mode نباید آن را تصاحب یا قطع کند.
4. در شروع صریح و تازه کاربر، وضعیت‌های session-local مانند tried/wedge/reconnect history مربوط به run قبلی پاک می‌شوند؛ recovery داخلی نباید این محدودیت‌ها را پاک کند.
5. فهرست پروتکل‌های فعال و ترتیب ذخیره‌شده برای نوع شبکه فعلی (Wi-Fi یا Cellular) خوانده می‌شود.
6. اگر هیچ پروتکلی فعال نیست، شروع با خطای روشن متوقف می‌شود؛ fallback به پروتکل خاموش مجاز نیست.
7. نبود شبکه پیش از شروع اتصال تشخیص داده می‌شود و نباید به‌عنوان شکست سرور ثبت شود.
8. candidateها از دیتاست محلی/Repository خوانده می‌شوند؛ Auto Mode نباید برای خودش دیتاست موازی بسازد.

### 4.3 انتخاب سرور و پروتکل

برای هر سرور:
1. فیلترهای کشور، حذف‌ها و سیاست‌های کاربر اعمال می‌شوند.
2. پروتکل‌های قابل استفاده با توجه به priority، قابلیت واقعی سرور، transport و داده لازم استخراج می‌شوند.
3. L2TP/IPsec در نسخه فعلی مسیر Auto Mode نیست.
4. OpenVPN فقط وقتی قابل انتخاب است که profile محلی معتبر موجود باشد. SID/HID یا لینک دانلود به‌تنهایی کافی نیست.
5. SSTP فقط با endpoint و port معتبر قابل انتخاب است؛ پورت ناشناخته حدس زده نمی‌شود.
6. SoftEther TCP و UDP با قابلیت واقعی سرور و قواعد transport خودشان بررسی می‌شوند.
7. Reachability probe در صورت فعال بودن، فقط endpointهایی را می‌سنجد که Controller قبلاً انتخاب کرده است. Probe نباید خودش capability یا protocol priority را بازتعریف کند.
8. Probe یک gate است، نه ranker؛ نباید ترتیب کیفیت یا اولویت پروتکل را تغییر دهد.
9. ترتیب پروتکل‌ها از تنظیمات همان شبکه می‌آید. سابقه موفقیت می‌تواند در چارچوب تعریف‌شده tie-break کند، اما نباید پروتکل خاموش یا اولویت کاربر را فعال/جابه‌جا کند.
10. سرورهای دارای افت سریع مکرر می‌توانند موقتاً quarantine شوند؛ اگر همه candidateها در quarantine بودند، سیستم نباید به‌اشتباه فهرست را خالی و تمام سرورها را مردود اعلام کند.

### 4.4 رتبه‌بندی

ورودی‌های رتبه‌بندی می‌توانند شامل موارد زیر باشند:
- کیفیت پایه/داده منتشرشده سرور: speed، ping، sessions، uptime.
- اطمینان منبع: تعداد گروه‌های مستقل منبع، نه تعداد mirrorهای تکراری.
- امتیاز اختصاصی پروتکل.
- تجربه واقعی و پایدار اتصال در تاریخچه محلی.
- throughput واقعی اندازه‌گیری‌شده روی شبکه و پروتکل متناظر.
- شکست‌های معتبر قبلی و quarantine.

قواعد:
- سرعت یا ping منتشرشده VPN Gate، تضمین سرعت واقعی آینده نیست.
- داده اندازه‌گیری‌نشده باید UNKNOWN بماند؛ صفر ساختگی یا مقدار حدسی ثبت نشود.
- تاریخچه Wi-Fi نباید بدون قاعده به Cellular تعمیم داده شود.
- Reachability فقط دسترس‌پذیری endpoint را نشان می‌دهد، نه موفقیت handshake یا سلامت تونل.

### 4.5 چرخه تلاش

برای هر زوج سرور/پروتکل:
1. پیش از dispatch، شبکه و epoch و مالکیت نشست دوباره بررسی می‌شود.
2. attempt identity یکتا تولید و در Adapter/engine ثبت می‌شود.
3. timeout مستقل همان پروتکل خوانده می‌شود. تنظیم فعلی در DataUtil بازه 5 تا 30 ثانیه و default برابر 8 ثانیه دارد.
4. Adapter سرویس صحیح را با server، transport، attempt identity و تنظیمات لازم راه‌اندازی می‌کند.
5. Controller منتظر نتیجه مسلح‌شده (armed) همان attempt می‌ماند؛ رخداد نشست قبلی نباید این attempt را موفق اعلام کند.
6. نتیجه باید به دسته‌های مشخص تبدیل شود: موفقیت تأییدشده، رد endpoint، timeout واقعی، خطای محلی، permission missing، cancellation، native busy/unresolved و network loss.
7. پس از شکست، teardown متعلق به همان attempt باید کامل شود یا وضعیت unresolved صریح ثبت شود.
8. فقط پس از اثبات پایان/آزادسازی منابع، تلاش بعدی مجاز است.

### 4.6 تفاوت خطای سرور و خطای موتور محلی

این تفکیک حیاتی است:

- **Server-attributable:** endpoint واقعاً dial شده و سرور اتصال را رد کرده یا handshake/auth مشخصاً شکست خورده است.
- **Local engine/admission:** موتور درگیر تلاش قبلی است، JNI گیر کرده، سرویس اجازه شروع نمی‌دهد، permission وجود ندارد یا منابع آزاد نشده‌اند.
- **Network:** دستگاه شبکه ندارد یا شبکه حین تلاش عوض/قطع شده است.
- **Unknown/suspect:** داده کافی برای نسبت دادن شکست وجود ندارد.

خطای محلی نباید server wedge، امتیاز منفی سرور یا `ERROR_NO_SERVER` ایجاد کند. اگر Native Slot همچنان held است، Auto Mode باید fail-closed متوقف شود و به candidate بعدی نرود. آزادسازی اجباری lease بدون proof خروج native operation ممنوع است.

### 4.7 Retry و Timeout

- timeout اتصال برای هر protocol attempt مستقل است؛ چند پروتکل usable می‌توانند هرکدام بودجه خودشان را داشته باشند.
- مقدار retry از تنظیم ذخیره‌شده runtime خوانده می‌شود؛ مقدار پیش‌فرض فعلی 2 است و باید در کل مسیرهای مربوط به سرور/پروتکل به‌صورت یکنواخت اعمال شود.
- شمارنده retry باید دقیقاً مشخص کند «تلاش اولیه» را شامل می‌شود یا «تلاش اضافه» را؛ UI و کد باید یک تعریف واحد داشته باشند. در مستندات کاربر، مقدار 2 به‌عنوان تعداد redial اضافه پس از disconnect غیرمنتظره تعریف شده است.
- timeout به‌تنهایی نباید Auto Mode را خاتمه دهد؛ بعد از teardown تأییدشده، انتخاب بعدی ادامه پیدا می‌کند.
- cleanup budget با remaining dial budget یکی نیست. اگر timeout اتصال تمام شده، wait آزادسازی native slot نباید صفر شود.
- NATIVE_BUSY یعنی candidate فعلی ممکن است اصلاً تماس نگرفته باشد؛ این رویداد verdict سرور نیست.
- اگر آزادسازی slot تأیید نشد: توقف با `ERROR_NATIVE_UNRESOLVED`، حفظ مالکیت، بدون rotation و بدون server penalty.
- اگر slot آزاد و teardown قبلی resolved شد، تلاش جدید با attempt identity جدید مجاز است.

### 4.8 تعریف موفقیت اتصال

صرفاً فشردن Connect، دریافت startService، status=CONNECTING یا حتی TUN_UP به‌تنهایی موفقیت نهایی نیست.

موفقیت باید با شواهد هم‌راستا از موارد زیر ارزیابی شود:
- engine/session identity با attempt جاری مطابقت دارد.
- مرحله negotiation/auth به موفقیت رسیده است.
- TUN ساخته و به نشست جاری نسبت داده شده است.
- tracker وضعیت CONNECTED را از موتور/مالک صحیح دریافت کرده است.
- مسیر داده/سلامت tunnel با probe یا مشاهده ترافیک معتبر تأیید می‌شود؛ اگر روش فعال سلامت هنوز در یک موتور وجود ندارد، آن محدودیت باید صریح گزارش شود.
- رخداد disconnect/teardown قدیمی یا callback متعلق به attempt قبلی نباید state جاری را تغییر دهد.

### 4.9 اتصال موفق و پایش

پس از موفقیت:
1. Controller سرور و پروتکل متصل را ثبت می‌کند.
2. state به Connected تغییر می‌کند و UI/Notification از همان state مشترک تغذیه می‌شوند.
3. اسکن candidateها متوقف می‌شود؛ نباید پس از اتصال موفق همچنان فهرست صدها سرور را امتحان کند.
4. watcher و liveness monitor فقط همان session owner را دنبال می‌کنند.
5. throughput و تاریخچه با شناسه سرور، پروتکل و نوع شبکه ثبت می‌شوند.
6. اگر تونل غیرمنتظره قطع شد، loss policy علت و مالک را بررسی می‌کند.

### 4.10 Auto-Reconnect پس از قطع غیرمنتظره

1. قطع عمدی کاربر reconnect ایجاد نمی‌کند.
2. فقط قطع غیرمنتظره نشست متعلق به Auto Mode می‌تواند recovery را فعال کند.
3. قبل از recovery، مالکیت نشست و عدم وجود اتصال دستی/جدید بررسی می‌شود.
4. retry budget برای همان سرور/پروتکل و همان session اعمال می‌شود.
5. اگر بودجه تمام شد یا سرور ناپایدار بود، سرور کنار گذاشته و candidate بعدی انتخاب می‌شود.
6. اگر شبکه قطع است، retry اتصال نباید بی‌هدف اجرا شود؛ شبکه باید دوباره آماده شود و retry محدود و قابل لغو باشد.
7. Stop کاربر باید از هر recovery یا callback قدیمی قوی‌تر باشد و هیچ job قدیمی نتواند دوباره VPN را روشن کند.
8. recovery داخلی wedge exclusions را حفظ می‌کند؛ Start تازه کاربر session جدید می‌سازد.

### 4.11 Stop و Skip

**Stop:**
- ابتدا درخواست کاربر ثبت و epoch نامعتبر می‌شود.
- jobهای scan، reconnect، delay، watcher و skip لغو می‌شوند.
- teardown فقط به سرویس/نشست متعلق به Auto Mode و با owner token صحیح ارسال می‌شود.
- تا پایان teardown، اتصال جدید شروع نمی‌شود.
- callback دیررس نشست قبلی حق تغییر state نشست جدید را ندارد.

**Skip / Next Server:**
- فقط run فعلی و owner فعلی را تغییر می‌دهد.
- اگر tunnel فعال است، ابتدا teardown آن با owner identity تأیید می‌شود.
- تا زمانی که پایان teardown روشن نشده، اتصال به سرور بعدی ممنوع است.
- Skip نباید سرور قبلی را به‌عنوان خراب ثبت کند.
- در وضعیت native unresolved، Skip نباید lease را دور بزند.

### 4.12 State machine مفهومی

```mermaid
stateDiagram-v2
    [*] --> Disconnected
    Disconnected --> Preparing: Start
    Preparing --> Selecting: settings + network valid
    Preparing --> Error: no protocol / no network / no candidates
    Selecting --> Probing: optional reachability gate
    Probing --> Connecting: candidate retained
    Probing --> Selecting: all endpoints unreachable
    Connecting --> Verifying: engine accepted / events arriving
    Connecting --> TearingDown: timeout / failure / Stop / Skip
    Verifying --> Connected: same attempt + tunnel verified
    Verifying --> TearingDown: failed or stale owner
    TearingDown --> Selecting: cleanup confirmed; continue
    TearingDown --> Error: cleanup unresolved; fail closed
    Connected --> Monitoring: watcher active
    Monitoring --> Connected: health remains valid
    Monitoring --> Recovering: unexpected loss
    Recovering --> Selecting: retry/rotate permitted
    Recovering --> Error: retry/network/engine policy exhausted
    Connected --> TearingDown: user Stop
    Error --> Disconnected: explicit reset / new user run
    TearingDown --> Disconnected: user Stop and teardown complete
```

نام stateهای واقعی کد ممکن است جزئیات بیشتری داشته باشد؛ این نمودار قرارداد مفهومی است.

---

## 5. اتصال دستی و مدیریت مالکیت

اتصال دستی باید از همان موتورهای واقعی و قواعد owner identity استفاده کند، اما سیاست انتخاب خودکار ندارد.

مسیر مفهومی:
1. کاربر سرور و پروتکل را انتخاب می‌کند.
2. UI فقط گزینه‌هایی را نمایش می‌دهد که اطلاعات لازم آن‌ها حاضر است.
3. در صورت نیاز OpenVPN profile از مسیر دستی دانلود/ترمیم و cache می‌شود.
4. Adapter/Activity سرویس موتور را با owner token/session identity راه‌اندازی می‌کند.
5. موتور stateهای Connecting/Connected/Disconnecting/Disconnected را منتشر می‌کند.
6. Stop/Disconnect فقط به نشست مورد نظر dispatch می‌شود.

قانون اصلی: یک برنامه VPN نباید با نمایش یک label مشترک، مالکیت واقعی سرویس را حدس بزند. «SoftEther» بدون دانستن TCP/UDP نباید به یکی از آن‌ها تبدیل شود. هر disconnect باید engine identity و owner token را تطبیق دهد.

---

## 6. موتورهای پروتکل

### 6.1 SoftEther

ماژول: `:SoftEtherClient`  
ساختار قابل مشاهده: `src/main/java`, `src/main/cpp`, `jniLibs`, Manifest و منابع Android.

وظیفه:
- اجرای native SoftEther engine.
- مدیریت TCP/UDP، session، hub/auth، TUN و انتقال بسته.
- اتصال lifecycle به Android foreground VPN service.
- گزارش state/health و teardown به لایه مشترک.

قرارداد ضروری:
- مالکیت native engine در سطح process باید یکتا باشد، نه فقط یکتا در یک Service instance.
- هر attempt شناسه و owner مستقل داشته باشد.
- cancellation/interrupt باید به عملیات و socket واقعی برسد.
- teardown موفق فقط وقتی اعلام شود که native flow واقعاً خارج شده، منابع آزاد و lease قابل آزادسازی باشد.
- در وضعیت unresolved، engine باید fail-closed بماند؛ اتصال بعدی نباید وارد native slot شود.
- TCP و UDP SoftEther از نظر transport قابل تفکیک‌اند، اما اگر native engine یک slot مشترک دارد، هر دو باید همان قفل مالکیت را رعایت کنند.

**شکاف فعلی شناخته‌شده:** لاگ‌های قبلی attempt=2 در TEARDOWN unresolved را نشان داده‌اند؛ علت دقیق توقف داخل native/JNI تا مشاهده entry/exit و cleanup واقعی اثبات نشده است. این موضوع در شاخه تخصصی SoftEther پیگیری می‌شود، نه با force-release در Auto Mode.

### 6.2 OpenVPN

ماژول: `:vpnLib`  
در Manifest برنامه، سرویس `de.blinkt.openvpn.core.OpenVPNService` ثبت شده است.

وظیفه:
- دریافت پروفایل معتبر .ovpn.
- اعمال DNS و تنظیمات split routing/excluded apps.
- راه‌اندازی سرویس و native OpenVPN process.
- انتشار وضعیت و آمار نشست.

قرارداد:
- پروفایل باید برای همان سرور و transport معتبر باشد.
- آماده‌سازی/نوشتن profile و I/O سنگین در Main Thread انجام نشود.
- نشست قدیمی نباید پس از شروع نشست جدید، status global را به‌روزرسانی کند.
- owner token و attempt key باید در callbackها حفظ شوند.
- پایان process و TUN باید قبل از اعلام آزاد بودن موتور تأیید شوند.

**شکاف شناخته‌شده:** انتشار وضعیت نشست قدیمی در مسیر OpenVPN نیازمند آزمون runtime و تأیید owner-scoped status است؛ این موضوع در شاخه تخصصی OpenVPN ثبت شده است.

### 6.3 Microsoft SSTP

ماژول: `:sstpClient`  
وظیفه:
- برقراری TLS/TCP و SSTP negotiation.
- ساخت TUN و lifecycle سرویس VPN.
- دریافت host/port و تنظیمات route/DNS از Adapter.

قرارداد:
- host و port باید از رکورد همان سرور و provenance معتبر بیاید.
- آدرس resolveشده متعلق به همان attempt باشد؛ آدرس قبلی نباید باقی بماند.
- callbackهای kill/disconnect باید owner-scoped باشند.
- خطای teardown باید به‌عنوان unresolved گزارش شود و اتصال بعدی را تا آزاد شدن منابع متوقف کند.

**شکاف شناخته‌شده:** رفتار teardown و exception-safety در شاخه تخصصی SSTP بررسی می‌شود؛ رخداد TUN_UP سپس kill در لاگ‌های قبلی نیازمند آزمون lifecycle واقعی است.

### 6.4 L2TP/IPsec

از Android platform VPN API استفاده می‌کند و در نسخه فعلی عضو Auto Mode نیست. دسترس‌پذیری آن به نسخه Android و APIهای پلتفرم وابسته است. UI باید محدودیت دستگاه را شفاف نشان دهد و Auto Mode نباید آن را در فهرست dialable قرار دهد.

---

## 7. GlobalVpnTracker، Session Identity و سلامت تونل

`GlobalVpnTracker` نمای واحدی از وضعیت اتصال برنامه ارائه می‌کند:
- DISCONNECTED
- CONNECTING
- CONNECTED
- DISCONNECTING
- ERROR

اما status به‌تنهایی کافی نیست. snapshot باید شامل protocol، server identity و session identity باشد.

قواعد:
- CONNECTED فقط پس از تأیید تونل منتشر شود، نه صرف فشردن Connect.
- هر event باید به engine و session owner درست نسبت داده شود.
- event قدیمی یا foreign نباید state جاری را پاک یا جایگزین کند.
- disconnect OS/network فقط به مالک نشست ثبت‌شده ارسال شود.
- Auto Mode باید تفاوت «نشست من»، «نشست دستی» و «نشست متعلق به attempt قبلی» را تشخیص دهد.
- tunnel liveness و data path باید از negotiation state جدا باشند؛ ممکن است سرویس CONNECTED باشد اما data path کار نکند.

---

## 8. DNS، Split Tunneling و Routing

### 8.1 DNS

تنظیمات در `DataUtil` و ابزارهایی مانند `VpnDnsConfig` و `DnsPresets` نگهداری می‌شوند:
- DNS پیش‌فرض سیستم/پروتکل.
- presetهای DNS.
- DNS سفارشی با primary/secondary.
- فعال/غیرفعال بودن استفاده از DNS سفارشی.

قرارداد:
- یک resolver/config مشترک باید منبع تصمیم DNS برای اتصال دستی و Auto Mode باشد.
- هر engine باید DNS را قبل از ساخت TUN/route در profile یا builder خودش اعمال کند.
- DNS در Status/diagnostics باید نشان دهد چه مقداری به engine تحویل شده است، نه فقط مقدار ذخیره‌شده در Settings.
- تغییر DNS باید در اتصال بعدی یا طبق سیاست صریح reconnect اعمال شود؛ تغییر preference نباید ادعای تغییر تونل فعال ایجاد کند.

### 8.2 Excluded Apps / Split Tunneling

- فهرست برنامه‌ها در دیتابیس اصلی نگهداری می‌شود.
- Android package visibility با query محدود به برنامه‌های دارای launcher activity تعریف شده است.
- تنظیمات per-app باید به هر موتور منتقل شوند.
- اگر یک موتور نتوانست فهرست را اعمال کند، باید خطا یا محدودیت گزارش شود؛ UI نباید صرفاً به‌خاطر ذخیره preference بگوید routing اعمال شده است.

### 8.3 Split Routing مبتنی بر CIDR

`SplitRoutingSettings` و `routingCore` مسئول آماده‌سازی policy و CIDRها هستند. قابلیت‌های domain-rule و DNS-answer parsing باید از مسیرهای فعال و غیرفعال تفکیک شوند. وجود فایل یا parser به معنی فعال بودن bypass نیست. هر CIDR باید اعتبارسنجی، محدود و با همان owner/session به engine داده شود.

---

## 9. Settings و پیکربندی

تنظیمات باید در `DataUtil` خوانده/نوشته شوند و مقدارها از UI تا runtime یک منبع حقیقت داشته باشند.

گروه‌های عملکردی:
- اتصال و رفتار پیش‌فرض.
- DNS.
- Split Routing و برنامه‌های مستثنا.
- Auto Connect: ترتیب پروتکل Wi-Fi/Cellular، timeout، reconnect allowance، کشور.
- مدیریت سرورها و refresh.
- منابع اضطراری و import دستی/CSV.
- تاریخچه و کیفیت.
- اعلان‌ها.
- ظاهر، زبان و theme.
- Developer Mode و log window.

تنظیمات مهم Auto Mode که در کد دیده می‌شوند:
- `SETTING_AUTO_PROTOCOL_PRIORITY_WIFI`
- `SETTING_AUTO_PROTOCOL_PRIORITY_CELLULAR`
- `SETTING_AUTO_MODE_TIMEOUT_SECONDS` (خواندن 5..30s، پیش‌فرض 8s)
- `SETTING_AUTO_MAX_ATTEMPTS_PER_SERVER` (پیش‌فرض 2؛ مقدار ذخیره‌شده runtime)
- `SETTING_AUTO_MODE_COUNTRY`
- log retention و auto-scroll.

مقدارهای پیش‌فرض محصول باید از قرارداد تأییدشده و تست first-run بیایند. هر تغییر default باید با migration/compatibility و آزمون fresh-install و upgrade همراه باشد. default یک مقدار تنظیمات است، نه fallback پنهان در parser یا Controller.

---

## 10. History، Ranking و Diagnostics

- رخدادهای تلاش باید شامل server, protocol, network type, attempt identity, زمان و outcome باشند.
- فقط خطایی که واقعاً به endpoint نسبت داده شده می‌تواند سلامت سرور را کاهش دهد.
- NATIVE_BUSY، نبود permission، نبود شبکه و شکست محلی profile preparation نباید server failure تلقی شوند.
- throughput واقعی پس از اتصال و در بازه پایدار ثبت شود؛ داده VPN Gate سرعت واقعی نیست.
- SSID فقط با رضایت/تنظیم کاربر ذخیره شود و با opt-out پاک شود.
- لاگ‌ها باید attempt ID، owner، engine، phase، timeout budget، teardown outcome و علت توقف را ثبت کنند.
- log retention و auto-scroll فقط نحوه نمایش را کنترل می‌کنند؛ نباید داده اصلی تشخیص خطا را حذف کنند.

---

## 11. اعلان‌ها و اجرای پس‌زمینه

- VPN فعال باید foreground service notification مناسب داشته باشد.
- اعلان اتصال/قطع و اعلان پیشرفت Auto Mode تنظیمات جداگانه دارند.
- actionهای اعلان باید همان owner token/session identity را به کار ببرند؛ کلیک روی Disconnect نباید سرویس اشتباه را قطع کند.
- هیچ عملیات سنگین شبکه، DB، native wait یا teardown طولانی نباید Main Thread را مسدود کند.
- Doze، محدودیت battery optimization و محدودیت FGS باید در آزمون دستگاه واقعی بررسی شوند.
- UI ممکن است بسته شود؛ وضعیت session و controller باید تا پایان run در process/service scope معتبر باقی بماند.

---

## 12. امنیت، حریم خصوصی و مرز اعتماد

- ارتباط شبکه فقط از مسیرهای مجاز و سیاست cleartext تعریف‌شده انجام شود.
- URLهای mirror و emergency source باید validate و محدود شوند؛ redirect نباید trust boundary را دور بزند.
- محتوای CSV/HTML دریافتی داده غیرقابل اعتماد است؛ هیچ مقدار ورودی نباید به‌عنوان فرمان/تنظیم اجرایی تفسیر شود.
- کلید امضا و credentialهای release نباید وارد Git شوند.
- logها نباید credential، password یا داده خصوصی غیرضروری را ثبت کنند.
- Wi-Fi SSID اختیاری و حساس است؛ opt-out باید مقدارهای ذخیره‌شده را نیز پاک کند.
- excluded apps و تنظیمات خصوصی باید در storage داخلی و با migration کنترل‌شده حفظ شوند.

---

## 13. تست و دروازه پذیرش

تست‌ها باید با معماری لایه‌ای هم‌راستا باشند:

| سطح تست | چه چیزی را اثبات می‌کند | نمونه |
|---|---|---|
| Unit/JVM | منطق خالص و ماشین حالت | candidate eligibility، retry، Stop/Skip، epoch |
| Repository/DB | transaction، migration، integrity | replace/merge، cap، history isolation |
| Adapter tests | نگاشت تصمیم به intent/service و owner | dispatch صحیح پروتکل، DNS و route |
| Native/service integration | خروج واقعی native operation و teardown | JNI entry/exit، socket cancellation، lease release |
| Android instrumentation | wiring واقعی Android، lifecycle، notification و permission | start/stop، process recreation، network changes |
| Device acceptance | رفتار واقعی روی OEM/Android و شبکه واقعی | اتصال، قطع ناگهانی، reconnect، handover، DNS |

### 13.1 ماتریس اجباری Auto Mode

- شروع با هر پروتکل به‌تنهایی، با فعال‌سازی همان پروتکل در Settings و اثبات transport واقعی در log.
- ترتیب Wi-Fi و Cellular مستقل و صحیح.
- OpenVPN بدون profile باید قبل از timeout رد/skip شود.
- timeout واقعی endpoint پس از teardown تأییدشده باید به candidate بعدی برسد.
- NATIVE_BUSY و slot unresolved نباید candidate rotation یا server wedge ایجاد کنند.
- slot release واقعی و attempt identity جدید قبل از retry.
- اتصال موفق باید scan را متوقف کند.
- Stop در هر نقطه باید بر recovery و callback قدیمی پیروز شود.
- Skip هنگام Connecting و Connected باید owner-scoped و teardown-first باشد.
- قطع غیرمنتظره و reconnect با بودجه هر سرور/پروتکل.
- network loss، Wi-Fi↔Cellular handover و برگشت شبکه.
- manual↔Auto ownership conflict.
- نشست قدیمی نباید state نشست جدید را منتشر کند.
- custom DNS و excluded apps روی هر engine.
- چند چرخه متوالی connect/disconnect و process recreation.
- false `ERROR_NO_SERVER` از خطاهای محلی ممنوع.

### 13.2 تست‌های منفی

برای assertionهای حیاتی باید mutation/negative test اجرا شود:
- اگر guard مربوط به unresolved slot حذف شود، تست باید fail شود.
- اگر Stop دیگر epoch را invalidate نکند، تست race باید fail شود.
- اگر event قدیمی بتواند Connected/Disconnected جدید را overwrite کند، تست باید fail شود.
- اگر OpenVPN profile موجود بودن حذف شود، تست eligibility باید fail شود.
- اگر TCP port به‌جای UDP استفاده شود، تست endpoint mapping باید fail شود.

### 13.3 شرط سبز بودن

CI سبز فقط برای همان commit معتبر است. معیار release:
1. Android unit tests کامل.
2. Android instrumentation کامل.
3. Native/service integration برای lifecycleهای پرریسک.
4. تمام required checks روی exact final head.
5. هیچ skip مبهم یا تستی که assertion غلط دارد.
6. source diff review و بررسی تغییرات خارج از scope.
7. build با versionCode جدید و metadata کامل.
8. نصب و آزمون فیزیکی؛ سپس تأیید صریح کاربر.

---

## 14. نقشه ریسک‌ها و موارد نیازمند اثبات

| حوزه | ریسک/سؤال باز | مسیر پیگیری |
|---|---|---|
| Auto Mode | پوشش lifecycle کامل، retry semantics و native unresolved | شاخه Auto Mode و regression gate |
| SoftEther | native call گیرکرده، socket interrupt و teardown | شاخه تخصصی SoftEther |
| OpenVPN | stale status/session publication و profile correctness | شاخه تخصصی OpenVPN |
| SSTP | exception-safe teardown و مالکیت callback | شاخه تخصصی SSTP |
| DNS | اثبات اعمال DNS واقعی روی هر موتور | تست adapter + دستگاه |
| Split Routing | تطابق policy بین سه موتور | integration/device test |
| Collector | integrity، mirror trust، emergency-source semantics | تست parser/repository |
| UI/Notifications | فرمان‌های owner-scoped و عدم block Main Thread | instrumentation |
| CI | mandatory status checks و جلوگیری از تغییر semantics تست | workflow/branch protection |

این موارد به معنی اثبات وجود همه باگ‌ها نیست؛ فهرست موضوعاتی است که برای اعلام آمادگی release باید evidence مستقل داشته باشند.

---

## 15. قواعد توسعه و تغییر معماری

1. هر مسئولیت یک مالک مشخص داشته باشد؛ UI نباید مستقیم native lifecycle را مدیریت کند.
2. Controller نباید Android API یا JNI را مستقیماً فراخوانی کند؛ Adapter مرز آن است.
3. Adapter نباید تصمیم انتخاب سرور/اولویت را دوباره پیاده‌سازی کند.
4. موتور پروتکل باید lifecycle و outcome قابل اعتماد ارائه کند؛ Controller نباید از label یا TUN تنها نتیجه‌گیری کند.
5. هر attempt باید identity یکتا و مالکیت قابل ردیابی داشته باشد.
6. هیچ cleanup unresolved با force-release حل نمی‌شود.
7. داده محلی، history و runtime state باید از هم جدا باشند.
8. هر تغییر schema دارای migration و migration test باشد.
9. هر تغییر default دارای fresh-install و upgrade test باشد.
10. هر باگ اصلاح‌شده باید regression test و سند path/commit داشته باشد.
11. تستی که رفتار اشتباه را assert می‌کند باید اصلاح شود؛ تعداد تست‌ها معیار کیفیت نیست.
12. تغییرات Auto Mode و protocol engine در scopeهای جدا review شوند.
13. `main` تا پایان CI، بازبینی، تست فیزیکی و تأیید کاربر دست‌نخورده بماند.

---

## 16. واژه‌نامه

- **Candidate:** snapshot یک سرور همراه با capability و داده کیفیت.
- **Attempt:** یک تلاش مشخص برای اتصال یک سرور با یک پروتکل.
- **Attempt identity:** شناسه‌ای برای نسبت دادن eventها به همان تلاش.
- **Session owner:** موتوری/نشستی که حق تغییر یا قطع تونل را دارد.
- **Native slot/lease:** مالکیت انحصاری منبع native که تا اثبات cleanup آزاد نمی‌شود.
- **Endpoint rejection:** شکست قابل انتساب به endpoint پس از شروع واقعی اتصال.
- **NATIVE_BUSY:** امتناع موتور از پذیرش تلاش جدید به‌دلیل مالکیت/تلاش قبلی؛ به‌خودی‌خود شکست سرور نیست.
- **Unresolved teardown:** پایان عملیات native هنوز اثبات نشده؛ شروع اتصال بعدی ممنوع است.
- **Quarantine:** حذف موقت سرور ناپایدار از چرخش.
- **Last-known-good:** آخرین دیتاست معتبر که در برابر refresh خراب حفظ می‌شود.

---

## 17. فایل‌های مرجع برای مطالعه خط‌به‌خط

- `app/src/main/AndroidManifest.xml`
- `app/src/main/java/vn/unlimit/vpngate/App.kt`
- `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeEngine.kt`
- `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeController.kt`
- `app/src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt`
- `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeModels.kt`
- `app/src/main/java/vn/unlimit/vpngate/automode/AutoModeProtocol.kt`
- `app/src/main/java/vn/unlimit/vpngate/state/GlobalVpnTracker.kt`
- `app/src/main/java/vn/unlimit/vpngate/utils/DataUtil.kt`
- `app/src/main/java/vn/unlimit/vpngate/repository/VpnServerRepository.kt`
- `app/src/main/java/vn/unlimit/vpngate/repository/ServerListUpdater.kt`
- `app/src/main/java/vn/unlimit/vpngate/merger/VpnServerMerger.kt`
- `app/src/main/java/vn/unlimit/vpngate/ranking/ServerQualityCalculator.kt`
- `app/src/main/java/vn/unlimit/vpngate/history/`
- `SoftEtherClient/src/main/`
- `vpnLib/src/main/`
- `sstpClient/src/main/`
- `routingCore/src/main/`
- `app/src/test/` و `app/src/androidTest/`
- `.github/workflows/`

## 18. وضعیت و محدودیت این نسخه از نقشه

این نسخه، نقشه سطح سیستم و قرارداد رفتاری است که از ساختار مخزن و فایل‌های کلیدی استخراج شده است. هنوز یک inventory خط‌به‌خط از تمام کلاس‌ها، تمام متدهای عمومی، تمام dependency edgeها، تمام schemaها و تمام test caseها نیست. برای تبدیل آن به مرجع معماری نهایی باید در گام‌های بعد:
- همه زیرپکیج‌ها و فایل‌های هر ماژول فهرست شوند.
- نمودار sequence برای Manual Connect، Auto Connect، Stop، Skip، reconnect، network handover و service teardown با کد و log تطبیق داده شود.
- تمام settings keyها به مصرف‌کننده runtime و default/migration map شوند.
- تمام DB entity/DAO و migrationها فهرست شوند.
- هر موتور پروتکل با قرارداد lifecycle و event map مستقل ممیزی شود.
- هر ادعای رفتاری به تست مشخص و commit SHA متصل شود.

تا انجام این تکمیل‌ها، سند را «مرجع معماری اولیه و قابل توسعه» بدانید، نه گواهی نهایی صحت همه بخش‌ها.
