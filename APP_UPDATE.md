# In-app updates (VowHrms)

Phones check the server for a newer version every time the app opens (cold start or back from recent apps, on any screen).
If one exists they show **Update → Install**. Nobody copies APKs by hand any more.

## How it works

```
Phone (HrmsApp, on foreground)              Backend (vowerp3be, FastAPI)
  GET <base-url>/apk/version.json   ───────▶  serves  <APK_DIR>/version.json
  versionCode > installed?  → dialog
  GET <base-url>/apk/VowHrms_v1.39.apk ────▶  serves  <APK_DIR>/VowHrms_v1.39.apk
  opens Android installer → user taps Install
```

`<base-url>` is the server URL set in the app's Settings, without the tenant.
For example, `http://sls.192.168.0.133:8000` becomes `http://192.168.0.133:8000/apk/version.json`.

## Each release: 1 step

```powershell
.\gradlew.bat assembleRelease
# optional message and forced update:
.\gradlew.bat assembleRelease -PupdateNotes="Hours accept 2 decimals" -PforceUpdate=true
```
(`.\run.ps1` also works. It runs `assembleRelease` too.)

The build publishes the update itself: it writes `version.json`, copies
`VowHrms_v1.XX.apk` into the backend's `apk` folder **first** and `version.json`
**last** (so a phone never sees the version before its APK), and deletes older
APKs there. The build log says `Update published: ... -> <folder>`.

| Where the backend runs | Folder the build publishes to |
|---|---|
| Local / dev (default) | `D:\vownextjs\vowerp3be\apk\` |
| Anywhere else | `.\gradlew.bat assembleRelease -PapkDir=\\server\share\apk` (or env `APK_DIR`) |
| Docker | mount a host folder at `/app/apk` (`docker run -v /srv/vowhrms-apk:/app/apk ...`) and point `-PapkDir` at it |

If the folder does not exist the build still succeeds and logs `Update not published`;
the two files are then in `app\build\outputs\apk\release\` to copy by hand.

Check it in a browser: `http://<server>:8000/apk/version.json` should show the new JSON.
Every phone shows the Update prompt the next time the app opens.

## One-time setup

- **Last manual install:** every phone needs one manual install of a build that contains the updater (v1.39 or later). After that, updates arrive in the app.
- **"Install unknown apps":** on the first update, Android opens this settings screen. Turn it on for VowHrms, then press Back. The installer opens automatically.
- **Same keystore every time:** the build uses `keystore.properties`. If the signature changes, Android refuses the update, and the old app has to be uninstalled, which loses its offline data.

## Rules and notes

- `versionCode` goes up automatically on every `assemble` (`app/version.properties`), so a new build is always "newer".
- `"force": true` means the dialog has no **Later** button. Use it when the old app would break against the updated backend.
- Android always asks the user to confirm the install. A fully silent install needs MDM or device-owner setup.
- If the server can't be reached, or `version.json` is missing, the check is skipped silently and the app works as normal.
- The app reaches the server over plain HTTP on the LAN (`usesCleartextTraffic` is already on). Use HTTPS if the server is ever exposed to the internet.

## Code involved

| File | Role |
|---|---|
| `app/src/main/java/com/example/slsHrms/AppUpdater.kt` | check, dialog, download, install |
| `HrmsApp.kt` | `AppUpdater.check` when the app comes to the foreground, `resumePendingInstall` on every resume |
| `AndroidManifest.xml` | `REQUEST_INSTALL_PACKAGES` permission |
| `res/xml/file_paths.xml` | `cache-path apk/` so the installer can read the downloaded APK |
| `app/build.gradle.kts` | `writeUpdateJson` task after `assembleRelease`: writes `version.json` and publishes both files |
| `d:\vownextjs\vowerp3be\src\main.py` | `app.mount("/apk", StaticFiles(...))` before the Flask mount at `/` |
