# Publishing SilentPulse on F-Droid

SilentPulse uses F-Droid's [reproducible builds](https://f-droid.org/docs/Reproducible_Builds/)
flow. F-Droid builds each release from source, compares the result with the
APK attached to the GitHub release, and, if they match apart from the
signature, distributes our developer-signed APK. Users can therefore move
between F-Droid and GitHub builds without reinstalling.

`com.silentpulse.messenger.yml` is the draft
[fdroiddata](https://gitlab.com/fdroid/fdroiddata) recipe. Store metadata
(title, descriptions, changelogs) lives in `fastlane/metadata/android/`.

## Release keys

The release key is kept outside every repository, in the canonical key store
`/mnt/development/keys/` (one subdirectory per app; index in
`/mnt/development/keys/README.md`):

| Path | Contents |
|---|---|
| `/mnt/development/keys/silentpulse/` | keystore, password file, `signing.properties`, `cert-sha256.txt` |

Losing this key means F-Droid and existing installs can never be updated
again under the same app ID. The whole `/mnt/development/keys/` tree is
backed up as an encrypted archive on other drives; refresh that archive
after creating or changing a key.

Create it once with:

```bash
scripts/generate-release-keystore.sh /mnt/development/keys/silentpulse
```

`AllowedAPKSigningKeys` in the recipe is the value of `cert-sha256.txt`.

## Making a release

1. Bump `versionCode` and `versionName` in `presentation/build.gradle`, and
   add `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`.
2. Commit, then verify the commit is reproducible:

   ```bash
   scripts/verify-reproducible-build.sh "$PWD" HEAD /mnt/development/sources/silentpulse-repro
   ```

3. Build the signed APK from a full clone of the same commit:

   ```bash
   SILENTPULSE_SIGNING_PROPERTIES=/mnt/development/keys/silentpulse/signing.properties \
     ./gradlew --no-daemon --no-build-cache :presentation:assembleNoAnalyticsRelease
   apksigner verify --print-certs \
     presentation/build/outputs/apk/noAnalytics/release/SilentPulse-v<version>-noAnalytics-release.apk
   apksigcopier compare <signed.apk> --unsigned <unsigned.apk from step 2>
   ```

4. Push the commit, tag it `release-<versionName>` (F-Droid checks only
   `release-*` tags; CI's automatic `v1.0.N` pre-release tags are ignored),
   and attach the signed APK to a GitHub release under the exact name
   `SilentPulse-v<versionName>-noAnalytics-release.apk`.

F-Droid's checkupdates bot picks up new `release-*` tags after the app has
been accepted.

## Companion apps

Grafium and Microcore are signed with their own release keys. SilentPulse
pins each one to its certificate SHA-256 in
`CommandRouter.COMPANION_CERT_DIGESTS` and lists the same digests in
`presentation/src/main/res/values/companion_certs.xml`, which is the
`knownCerts` of the `com.silentpulse.messenger.permission.VOICE_COMMAND`
permission (`signature|knownSigner`, Android 12+). Companions may reference
that permission (receiver `android:permission`, `sendBroadcast` receiver
permission) but must never declare it: Android refuses a second declaration
from a different signer. Each app's key lives in its own directory of the
canonical key store (`/mnt/development/keys/<app>/`). When a companion's
release key changes, update both places.

## Notes for the fdroiddata review

- **Native code** is built from source: whisper.cpp/ggml come from the
  `whisper_cpp` submodule and transcribe.cpp (for Cohere models, which users
  download themselves) from `transcribe_cpp`. Releases that include the latter
  also need `scandelete` entries for its unused directories. Unused submodule directories with test models and
  Gradle wrapper JARs are removed with `scandelete`.
- **Maven native libraries:** Realm, Vosk and JNA ship native libraries inside
  their Maven Central AARs. QKSMS, which SilentPulse is forked from, was on
  F-Droid with Realm.
- **Bundled speech model:** `presentation/src/main/assets/model-en-us` is
  Alpha Cephei's `vosk-model-small-en-us-0.15` (Apache-2.0), used for the
  offline wake word.
- **Realm build analytics:** the `realm-android` Gradle plugin reports build
  statistics unless `REALM_DISABLE_ANALYTICS` is set. `./gradlew` sets it;
  F-Droid's own Gradle runner does not.
- **NonFreeNet:** Yahoo Finance, Brave Search API, Bing/Copilot and Outlook
  web. All other network services (Open-Meteo, wttr.in, DuckDuckGo,
  Wikipedia, Nominatim, OSRM, OpenStreetMap tiles) are free services.

## TODO

- Screenshots: add phone screenshots as
  `fastlane/metadata/android/en-US/images/phoneScreenshots/1.png`, `2.png`, …
  (conversation list, conversation, drive mode, settings backup, widgets).
  Take them on a test device with no real messages or contacts visible.
- Optional: a 512×512 `fastlane/metadata/android/en-US/images/icon.png` and a
  1024×500 `featureGraphic.png`. F-Droid otherwise uses the APK icon.
