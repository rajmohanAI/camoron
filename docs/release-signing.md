# Signed release builds (Play Store)

Camoron ships to Google Play as an Android App Bundle (`.aab`) signed with an **upload key**.
Google Play App Signing then re-signs the app for phones with Google's app signing key, so the
upload key can be reset through Play Console support if it is ever lost. It still must stay secret.

The upload key never goes in this repository, in chat, or in shared folders. It lives on the
owner's computer (with a backup) and, for CI, in four GitHub Actions secrets.

## One-time setup (owner only)

1. **Create the upload key** on your own computer. `keytool` comes with Java and Android Studio
   (in Android Studio's folder under `jbr/bin`):

   ```sh
   keytool -genkeypair -v -keystore camoron-upload.jks -alias upload \
     -keyalg RSA -keysize 4096 -validity 10000
   ```

   It asks for a password and your name/organisation. Use the same password for the store and the
   key when asked, and save it in your password manager. Back up `camoron-upload.jks` somewhere safe
   (not in the repository).

   Android Studio's *Build > Generate Signed App Bundle > Create new* makes the same file.

2. **Turn the keystore into text** for GitHub:

   - macOS / Linux: `base64 -i camoron-upload.jks | tr -d '\n' > camoron-upload.b64`
   - Windows (PowerShell): `[Convert]::ToBase64String([IO.File]::ReadAllBytes("camoron-upload.jks")) | Set-Content camoron-upload.b64`

3. **Add four repository secrets** at GitHub > rajmohanAI/camoron > Settings > Secrets and
   variables > Actions > New repository secret:

   | Secret | Value |
   |---|---|
   | `CAMORON_UPLOAD_KEYSTORE_BASE64` | the contents of `camoron-upload.b64` |
   | `CAMORON_UPLOAD_STORE_PASSWORD` | the keystore password |
   | `CAMORON_UPLOAD_KEY_ALIAS` | `upload` (or the alias you chose) |
   | `CAMORON_UPLOAD_KEY_PASSWORD` | the key password (same as the store password if you used one) |

   Then delete `camoron-upload.b64`.

## Building a release

- **Actions > Release > Run workflow.** Optionally give a version name such as `1.0.0`.
- Or push a tag: `git tag v1.0.0 && git push origin v1.0.0`. The tag becomes the version name and
  a draft GitHub release is created with the files attached.

The run's artifact `camoron-release-<code>` holds:

- `camoron-<code>.aab`: upload this to Play Console.
- `camoron-release-<code>.apk`: the same build as one APK, to install and try on a phone first
  (it is minified, unlike the dev builds, so it is worth a quick check before each upload). It is
  signed with the upload key, so uninstall the dev build first.
- `mapping-<code>.txt`: R8's mapping file. Play Console reads crash stack traces with it; Play
  normally takes it from the bundle, and this copy is a backup.

The run summary shows the upload certificate's SHA-256. On the first upload, Play Console
registers that certificate as the upload key (*Test and release > App integrity*); later uploads
must match it.

**Version codes:** each run uses the Release workflow's run number as `versionCode`, so every new
run is higher than the last. Play rejects a bundle whose version code it has already seen; if a
run is ever needed with a specific number, enter it in *version code* when running the workflow.

## Local signed build (optional)

Put these in `~/.gradle/gradle.properties` (your home folder, never the project's) and run
`./gradlew :app:bundleRelease`:

```properties
CAMORON_UPLOAD_STORE_FILE=/path/to/camoron-upload.jks
CAMORON_UPLOAD_STORE_PASSWORD=...
CAMORON_UPLOAD_KEY_ALIAS=upload
CAMORON_UPLOAD_KEY_PASSWORD=...
```

Without them, `bundleRelease` produces an unsigned bundle. Pull-request CI builds that one to check
that the R8-minified release still compiles.
