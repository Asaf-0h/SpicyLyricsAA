# Spicy Lyrics AA — Android Auto & Galaxy S24

אפליקציית **Android Auto** המביאה את חוויית **Spicy Lyrics** (מילים מסונכרנות ברמת מילה/הברה, רקע אלבום מטושטש ודינאמי, טשטוש עומק, ובר תחתון בסגנון **Apple Liquid Glass** עם פקדי מדיה ו-Waveform אינטראקטיבי) למסך הרכב ולמכשירי **Samsung Galaxy S24**.

---

## מה כלול בפרויקט?

1. **מנוע תצוגה משותף ב-60fps (`SpicyLyricsRenderer`)**
   - רקע אלבום מטושטש ודינאמי עם תנועה חיה (`StackBlur` + `Palette`) ומעבר Crossfade חלק בין שירים.
   - כרטיס אלבום מטושטש במרכז-רקע (ניתן להדלקה/כיבוי בהגדרות) התואם במדויק לסקיצה.
   - הנפשת מילים ברמת מילה/הברה (מעבר גרדיאנט על המילה הפעילה, הרמה קלה וזוהר עדין, גלילת Spring חלקה, טשטוש עומק לשורות רחוקות, נקודות מעבר אינסטרומנטליות).
   - תמיכה אוטומטית מלאה ב-**LTR (אנגלית)** וגם ב-**RTL (עברית)**.
   - בר תחתון צף בסגנון **Apple Liquid Glass** עם שם השיר והאומן, כפתורי Shuffle / הקודם / Play-Pause / הבא / Repeat, ורצועת **Waveform ויזואלית** שניתנת ללחיצה לקפיצה לנקודה בשיר (Seek).
   - בחירת צבע הדגשה (Accent): דינאמי מצבע האלבום (ברירת מחדל), ירוק Spotify (`#1ED760`), או Apple Liquid Silver-White.

2. **סנכרון אוניברסלי מכל נגן מוזיקה (`MediaSessionTracker` + `SpicyNotificationListenerService`)**
   - עובד אוטומטית עם **Spotify, YouTube Music, Apple Music, Samsung Music, Tidal** ועוד — ללא צורך בהתחברות נפרדת.
   - שעון נגינה ב-60fps עם אינטרפולציה מדויקת וקיזוז זמן (`Sync Offset`) בהגדרות.

3. **מנוע מילים משולב (3 שכבות + Cache מקומי ל-28 יום)**
   - **שכבה 1 — Spicy Lyrics Developer API (`https://api.spicylyrics.org/v1`)**: תמיכה מלאה במפתח API מפורטל [developers.spicylyrics.org](https://developers.spicylyrics.org/) + כפתור בדיקת חיבור בהגדרות.
   - **שכבה 2 — LyricsPlus Word-Sync (חינמי ללא מפתח)**: מילים מסונכרנות ברמת מילה/הברה ישירות מתוך Apple Music TTML.
   - **שכבה 3 — LRCLIB (חינמי ללא מפתח)**: גיבוי מהיר ואמין לשירים בעברית ואינדי, כולל תמיכה ב-Enhanced LRC והנפשת מילים חלקה.

4. **אינטגרציית Android Auto (`SpicyCarAppService` + `SpicyLyricsCarScreen`)**
   - שימוש ב-`androidx.car.app:app:1.7.0` (`NavigationTemplate` + `SurfaceCallback`).
   - תמיכה בלחיצה ישירה על מסך המגע של הרכב (`SurfaceCallback.onClick` דרך `Action.PAN` ב-`setMapActionStrip`) וגם החלקה שמאלה/ימינה (`onFling`) להעברת שיר.
   - התחשבות אוטומטית ב-`visibleArea` עבור Android Auto Coolwalk ומסכים רחבים.

---

## איך לבנות את ה-APK (Windows)

1. התקן ופתח את **Android Studio** (מומלץ Ladybug / Meerkat ומעלה, הכולל JDK 17 ו-Android SDK 35).
2. בחר **Open** ופתח את התיקייה:
   `c:\Users\user\Downloads\SpicyLyricsAA`
3. המתן לסיום Gradle Sync.
4. לבניית APK:
   - דרך התפריט: **Build → Build Bundle(s) / APK(s) → Build APK(s)**
   - או מהטרמינל בתוך Android Studio:
     ```powershell
     .\gradlew.bat assembleDebug
     ```
   הקובץ ייווצר ב: `app\build\outputs\apk\debug\app-debug.apk`.

---

## התקנה והפעלה על Galaxy S24 ו-Android Auto (ללא Root)

> **חשוב לאנדרואיד 14/15/16 (Samsung Galaxy S24):**
> Android Auto אינו טוען אפליקציות `CarAppService` שהותקנו בהתקנה רגילה של קובץ APK (גם כש-"מקורות לא ידועים" פעיל). כדי שהאפליקציה תופיע ברכב ללא Root, השתמש באחת משלוש הדרכים הבאות:

### אפשרות א׳ — התקנה מהמחשב עם ADB (המהירה ביותר)
חבר את ה-Galaxy S24 ב-USB (עם USB Debugging פעיל) והרץ:
```powershell
adb install -i com.android.vending app\build\outputs\apk\debug\app-debug.apk
```

### אפשרות ב׳ — ישירות מהטלפון עם Shizuku
1. התקן **Shizuku** ו-**Install with Options**.
2. הפעל את Shizuku דרך Wireless Debugging.
3. התקן את `app-debug.apk` דרך Install with Options והגדר:
   - Installer Package: `com.android.vending`

### אפשרות ג׳ — Google Play Console (Internal Testing)
העלה קובץ `.aab` חתום למסלול **Internal Testing** פרטי והתקן דרך Google Play (לא דורש ביקורת פומבית ועובד בצורה רשמית לחלוטין).

### צ׳ק-ליסט חובה על ה-Galaxy S24 לפני הנסיעה:
1. פתח את **Spicy Lyrics AA** בטלפון לפחות **פעם אחת**.
2. בלשונית **הגדרת רכב ו-S24**:
   - אשר **גישה להתראות (Notification Access)** עבור `Spicy Lyrics Media Sync`.
   - לחץ על **בטל הגבלת סוללה** כדי ש-Samsung One UI לא ירדים את האפליקציה ברקע.
3. בטלפון: **הגדרות → מכשירים מחוברים → Android Auto → לחץ 10 פעמים על "גרסה"** לפתיחת **הגדרות מפתחים**, והפעל **מקורות לא ידועים (Unknown sources)**.
4. (אופציונלי) בלשונית **הגדרות ו-API**, הדבק מפתח מ-[developers.spicylyrics.org](https://developers.spicylyrics.org/) ולחץ **בדוק חיבור**.

---

## בדיקה מהירה במחשב (לפני שיורדים לרכב)
ניתן לבדוק את האפליקציה ב-2 דרכים מיידיות:
1. **תצוגה חיה + מצב הדגמה (Open Arms - SZA)** ישירות בתוך האפליקציה על מסך ה-Galaxy S24 (כולל כפתור **מסך מלא לרוחב**).
2. **Android Auto Desktop Head Unit (DHU)** דרך Android SDK Manager → SDK Tools → *Android Auto Desktop Head Unit Emulator*.
