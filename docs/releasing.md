# Releasing

For the maintainer: how a version is tagged, built, signed and published. Building and testing the app is in [building.md](building.md); the one-time signing setup is in [KEYSTORE_SETUP.md](KEYSTORE_SETUP.md).

## Version tags

The git tag is the version: `app/build.gradle.kts` derives `versionName` and `versionCode` from it at build time (see [building.md](building.md#versions-come-from-git-tags)). Tags are strict semver without a prefix (`1.23.0`, not `v1.23.0`) and must be higher than the previous one.

To catch a bad tag before it reaches CI, enable the repository's pre-push hook once per clone:

```bash
git config core.hooksPath .githooks
```

## Cutting a release

1. Add a `## [X.Y.Z]` section to [CHANGELOG.md](../CHANGELOG.md), moving the entries from `## [Unreleased]`.
2. Prepare the release files and commit them:

   ```bash
   scripts/prepare-release.sh 1.23.0
   ```

   This writes `version.properties`, drafts the store release note for that version and updates the version links at the bottom of the changelog.

3. Tag and push:

   ```bash
   git tag 1.23.0
   git push origin 1.23.0
   ```

4. Build the Play bundle from the tag, with the signing variables from [KEYSTORE_SETUP.md](KEYSTORE_SETUP.md#local-signed-build-optional) set, and upload it to Google Play (see [The Play build](#the-play-build)). Build it from a clean tree: on a tag the version name is the tag even when files have changed (F-Droid's builder changes the tree, see `app/build.gradle.kts`), so a bundle with local changes would carry the release's version without being the release.

   ```bash
   git status --short   # prints nothing
   ./gradlew bundlePlay
   ```

   The bundle is `app/build/outputs/bundle/play/app-play.aab`. Its release note in the Play Console is the same store release note F-Droid shows.

The tag starts the [release workflow](../.github/workflows/release.yml). It checks that the tag is strict semver and higher than the last one, runs the hardcoded-strings check, the unit tests and Android Lint, builds and signs the APK, and attests its build provenance. It then creates the GitHub release with the APK, the provenance bundle (`app-release.apk.sigstore.json`, and the same provenance as `app-release.apk.intoto.jsonl`) and the R8 mapping (`mapping-X.Y.Z.txt`) attached. The release notes are the tag's section of `CHANGELOG.md`, followed by the list of changes GitHub generates.

## Files that must match the tag

The workflow fails the release when `version.properties` does not match the tag, or when the store release note for the tag is missing:

- **`version.properties`** holds the version as plain values (`VERSION_NAME`, `VERSION_CODE`). The Gradle build does not need it on a tagged checkout, but F-Droid's update checker cannot run Gradle and reads this file instead. It is also the fallback for a clone without tags.
- **`fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`** is the short release note that F-Droid and Play show. When it does not exist yet, `prepare-release.sh` writes a first draft from the version's section in `CHANGELOG.md` (its Highlights, or else its first list), kept under Play's 500-character limit with a link to the full changelog. Edit the draft before you commit it; an existing file is never overwritten.

The versionCode is `major * 10000 + minor * 100 + patch`, the same formula as `app/build.gradle.kts`.

## Release builds and R8

`assembleRelease` runs R8 with resource shrinking (`isMinifyEnabled` and `isShrinkResources` in `app/build.gradle.kts`). The keep rules live in `app/proguard-rules.pro`: the MQTT stack (the HiveMQ client and the Netty it bundles) and kotlinx.serialization resolve classes by reflection, enum names are stored in preferences, and WorkManager's Room database is instantiated by name, so those are kept whole.

R8 renames classes, so a stack trace from a release build is unreadable without the mapping. Every release build writes it to `app/build/outputs/mapping/release/mapping.txt`, and the release workflow attaches it to the GitHub release as `mapping-X.Y.Z.txt`.

Without the `KEYSTORE_PATH` variables (see [KEYSTORE_SETUP.md](KEYSTORE_SETUP.md#local-signed-build-optional)) the build produces `app-release-unsigned.apk`. For a quick device test of a release build, sign it with the debug key:

```bash
apksigner sign --ks ~/.android/debug.keystore --ks-pass pass:android \
  --out app-release-debugsigned.apk app/build/outputs/apk/release/app-release-unsigned.apk
```

## The Play build

The [Google Play listing](https://play.google.com/store/apps/details?id=com.owen282000.lifedashboard) is paid, so its build leaves out the Ko-fi row under **About > Support**, and the row that points to Google Play. It is a build type of its own, `play`, made from the release build with the same application ID and signing key. `./gradlew bundlePlay` makes the bundle for Play. The GitHub release and the F-Droid recipe use `assembleRelease` and are not affected.

The Play build is also the only one that asks for a rating, with Google Play's In-App Review API, and the only one with **Rate the app** under **About > Support**. Its code is in `app/src/play`: `PlayApplication`, which its manifest names, and `PlayStoreReview`; `app/src/main` has the rule (`ReviewPrompt`) and a `StoreReview` that does nothing. The same rule shows a card on the Health tab: in the Play build a link to the listing, in the other builds a request for a star on GitHub (`show_star_card` in `bools.xml`), never both. The Google library (`review-ktx`, and the newer Fragment it needs) is a `playImplementation` dependency, with its R8 rule in `app/proguard-play.pro`, so `assembleRelease` resolves exactly the same dependencies as before and stays free of Google libraries. Play shows the dialog only to an install from Play: try it through internal app sharing, where it opens but cannot submit, and a debug or sideloaded build never shows it. Play does not say whether the dialog appeared, so the app goes by how long the review flow took (`ReviewPrompt.wasShown`); `adb logcat -s PlayStoreReview` prints that time, to check the threshold against a real dialog.
