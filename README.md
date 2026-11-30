# EEC Portal – Android app

The Economic Exchange Centre staff portal (Cash register & closing, Duty roster, Attendance, Staff requests,
IT Checklist, Help, Settings) as an Android app. It uses the same Google Apps Script and Google Sheet as the
browser version – nothing changes on the server.

* Android 7.0 or newer · app id `ae.eec.portal` · name **EEC Portal**
* The portal page is inside the app (`app/src/main/assets/index.html`), so it opens instantly; the data still
  needs internet.
* Works like the browser version, plus:
  * **Print** (closing reports, checklists, attendance, schedules) opens Android's print screen – print or **Save as PDF**.
  * **Excel / CSV downloads** are saved to **Downloads › EEC Portal** and offered to open.
  * **Choosing files** (attendance files – several at once –, signature picture, Excel import) opens the phone's file picker.
  * **Back button**: closes the open window or menu, then goes Home; press twice on Home to leave.

## Build the APK – easiest: GitHub (free, no software needed)

1. Create a **private** repository on github.com (private, because `keystore/` holds the app's signing key).
2. Upload everything in this folder (keep the folder structure, including `.github`).
3. Open the **Actions** tab. The build "Build Android app" starts by itself (about 5 minutes).
4. When it is green, open **Releases** (right side of the repository page) → **EEC Portal v1.0.N** → download the `.apk`.

## Build the APK – Android Studio

Open this folder in Android Studio → **Build ▸ Build Bundle(s) / APK(s) ▸ Build APK(s)**.
The APK is in `app/build/outputs/apk/`.

## Install on the phones

Send the `.apk` to the phone (WhatsApp, e-mail, Google Drive or a direct link to the GitHub release) → tap it →
allow **Install unknown apps** for that app when Android asks → **Install**.
Later versions install over the old one; sign-ins are kept.

## When the portal changes

Replace `app/src/main/assets/index.html` with the new `EEC_Staff_Portal.html` (rename it to `index.html`) and
upload it to the repository – GitHub builds the new APK by itself (the version number goes up automatically).
Staff then install the new APK. Changes only to `Code.gs` (Apps Script) need no new app.

## Signing key – keep it safe

`keystore/eec-portal.jks` (password `EECportal2026`, alias `eecportal`) signs every version. Phones accept an update
only if it is signed with the same key, so keep a copy of this file. To use your own passwords, set the repository
secrets `EEC_KEYSTORE_PASSWORD` and `EEC_KEY_PASSWORD` and pass them to the build as environment variables.
