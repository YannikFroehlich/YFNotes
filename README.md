# YFNotes

Handschrift-Notizen für Android-Tablets mit Stift, gebaut für das Galaxy Tab S7+ mit S Pen. Gleiche Familie wie [YFPaint](https://github.com/YannikFroehlich/YFPaint): gleiches Design, Verteilung über den YFAppstore.

**Stand:** Phase 0, nur das Gerüst (Logo, leere App, Release). Was kommt, steht in [PLAN.md](PLAN.md).

## Installieren

Über den YFAppstore (apps.yfserver.de) oder direkt das APK aus dem Release [`latest`](https://github.com/YannikFroehlich/YFNotes/releases/tag/latest). Jeder Push auf `main` baut es neu.

## Bauen

JDK 17+, Android SDK Platform 36. `local.properties` mit `sdk.dir` oder `ANDROID_HOME` setzen.

```powershell
.\gradlew.bat assembleDebug
.\gradlew.bat installDebug
```

## Signatur

Debug und Release werden mit demselben Schlüssel signiert, wenn `keystore.properties` existiert (nicht im Git): `storeFile` (`~/.android/yfnotes-release.jks`, PKCS12, Alias `yfnotes`), `storePassword`, `keyAlias`, `keyPassword`. Ohne die Datei nimmt Debug den Standard-Debug-Schlüssel, Release bleibt unsigniert.

Im CI kommen Schlüssel und Passwort aus den Repo-Secrets `ANDROID_KEYSTORE_BASE64` (Base64 der `.jks`) und `ANDROID_KEYSTORE_PASSWORD`.

**Schlüssel und Passwort offline sichern.** Ohne sie lässt sich kein Update mehr über die installierte App installieren.
