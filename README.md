# KathaToon Studio (Android)

A 2D cartoon story maker for Android: characters of every age, ghosts and monsters, animals and talking objects; dialogue in Tamil and English with text-to-speech or your own recorded voice; fight, magic and horror effects; and video export to your gallery.

## Get the app
Open the **Releases** section of this repository on your phone and download `KathaToon.apk`. Every push to `main` builds a new APK automatically (see the Actions tab).

## How it is built
- `app/src/main/assets/index.html` is the studio itself (canvas animation engine + editor).
- `MainActivity.java` hosts it in a WebView and adds native Android text-to-speech (rendered to audio so voices are saved in exported videos), microphone access, file picking, and saving/sharing videos.
- The signing key in `keystore/` is a convenience key for personal installs so updates install over each other. Create your own private key before publishing on the Play Store.

## Two versions
- **GitHub version** (`direct` flavor): `KathaToon.apk` on the Releases page. Updates itself from inside the app.
- **Google Play version** (`play` flavor): `KathaToon-PlayStore.aab`, built only when the `UPLOAD_KEY_PASSWORD` secret is set. No self-updater, as Play requires. The upload key is stored encrypted in `keystore/upload.keystore.enc` and decrypted only during the build.
