# CLAUDE.md

YFNotes is a handwriting notes app for Android tablets with a stylus, built for the Samsung Galaxy Tab S7+ (SM-T970, Android 13) with S Pen. Sister app of YFPaint (`../YFPaint`): same design, same project setup, same conventions. `PLAN.md` (German) holds the decisions and the phases; keep its checkboxes current.

## Build and run

Same as YFPaint: JDK 17+, SDK platform 36, `local.properties` (gitignored) or `ANDROID_HOME`. `.\gradlew.bat assembleDebug` / `installDebug`. Single module, the root `build.gradle.kts` is the app; sources in `src/main/kotlin/de/yfserver/notes/`. AGP 9 compiles Kotlin itself.

Signing: `keystore.properties` (gitignored) points at `~/.android/yfnotes-release.jks` (alias `yfnotes`); debug and release both use it so they install over each other. CI uses the secrets `ANDROID_KEYSTORE_BASE64` / `ANDROID_KEYSTORE_PASSWORD` (`.github/workflows/release.yml`, a `v*` tag push or a manual run replaces release `latest` with `YFNotes.apk`, pushes to `main` only build; versionCode = commit count). Never commit the key or the properties file.

Testing: emulator AVD `yftab13` (Android 13 tablet with Play Store) or the real tablet over wireless ADB. adb is at `$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe`; `adb shell input stylus swipe X1 Y1 X2 Y2 MS` draws with a pen. Pen feel (latency, pressure) can only be judged on the tablet.

## Conventions

- UI built in code with the plain `Activity` API, no Compose/AppCompat. Reuse YFPaint's pieces (`island()`, `popover()`, `gridMenu()`, `SlidingPill`, `Motion`) instead of new ones; colors through getters so dark mode works.
- Notes are vector strokes (see PLAN.md, section 3), not pixels.
- UI strings, README and PLAN are German; code comments English.
- Store entry lives in the yf-apps repo (`apps.tsv`, `public/metadata/de.yfserver.notes.yml`, color `#29b6f6` in `web/app.js`).
