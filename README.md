# LifeVault v2.2 — Native Android Java (No Gradle)

Developer: Bain Amigo. App ID `com.bainamigo.lifevault`. Android 9 (API 28)+.

## Features
- Unlock with the system prompt: fingerprint, or face on phones with *strong*
  face biometrics; on Android 11+ the screen PIN/pattern is the fallback
- Hidden Gallery: thumbnail grid, tap to view, hold to delete
- Export: one photo (viewer or hold), or EXPORT ALL, to any folder you pick
  (saved decrypted; copies stay in the vault)
- Encrypted Backup / Restore: one `.lvb` file protected by a password you choose
  (PBKDF2-HMAC-SHA256, 600k iterations, AES-256-GCM per photo). It restores on a
  fresh install, because the vault's Keystore key is deleted when the app is uninstalled.
  There is no password recovery. Restoring the same backup twice creates duplicates.
- Import with MOVE (originals deleted after encrypt + verify) or COPY
- AES-256-GCM, Android Keystore key that itself requires recent authentication
  (120 s window), so the app cannot decrypt without the user unlocking
- Screenshots blocked, Recents preview hidden (FLAG_SECURE), viewer closes on lock
- Reset Vault asks for a fresh biometric/screen-lock check, then deletes all photos and the key
- Encryption/decryption runs off the main thread; images are downsampled

## Notes
- Needs a screen lock set on the phone (Keystore requirement).
- MOVE only deletes originals if the source app allows it; otherwise the app says so.
- Adding a fingerprint does not invalidate the key (trade-off: convenience).
- Not a certified security product; get a security review before wide release.
- Not compiled in the generation environment; run `./build.sh` with JDK 17+,
  Android SDK platform 35, build-tools (aapt2, d8, zipalign, apksigner) and `zip`.

## GitHub Actions (build + release)
Put this project at the repo root, then:

- `.github/workflows/build.yml` runs on every push/PR and uploads
  `LifeVault-debug.apk` as a workflow artifact.
- `.github/workflows/release.yml` runs when you push a tag like `v2.0.0` and
  publishes `lifevault-v2.0.0.apk` to a GitHub release, signed with your
  permanent keystore so later versions install over earlier ones.

One-time setup (keep the keystore file safe; losing it means users must uninstall):

```bash
keytool -genkeypair -v -keystore lifevault-release.jks -alias lifevault \
  -keyalg RSA -keysize 2048 -validity 10000
base64 -w0 lifevault-release.jks > ks.b64        # Termux/Linux
```

In GitHub: Settings > Secrets and variables > Actions, add
`KEYSTORE_B64` (contents of ks.b64), `KEYSTORE_PASSWORD`, `KEY_ALIAS`
(`lifevault`) and `KEY_PASSWORD`. Then publish:

```bash
git tag v2.0.0 && git push origin v2.0.0
```

Bump `android:versionCode` in AndroidManifest.xml for every release, or
Android will refuse to install it as an update.

## Launcher icon
Adaptive icon (gold padlock, cyan ring, dark navy background) with a
single-colour version for Android 13+ themed icons. Files: `res/mipmap-anydpi-v26/ic_launcher.xml`,
`res/drawable/ic_launcher_foreground.xml`, `res/drawable/ic_launcher_monochrome.xml`.
