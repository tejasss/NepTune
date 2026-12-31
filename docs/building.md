# Building NepTune

Back to the [README](../README.md).

## Build

Open the repository in Android Studio, or build from the command line:

```
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-<abi>-debug.apk
./gradlew assembleRelease      # app/build/outputs/apk/release/app-<abi>-release.apk
./gradlew testDebugUnitTest    # unit tests
./gradlew lintDebug            # lint
```

Each build makes one APK per processor type (`arm64-v8a` for most phones,
`armeabi-v7a`, `x86_64`) and a `universal` one that runs anywhere. Release
builds go through R8, which only removes unused code: nothing is renamed,
so crash logs stay readable (see `app/proguard-rules.pro`).

You need JDK 17 or newer (CI uses 21) and an Android SDK with platform 37
(InnerTubeX is compiled against it; the app targets 36), set through
`ANDROID_HOME` or `local.properties`.

## CI and releases

There is one workflow. `.github/workflows/android-release.yml` reads the
commit messages pushed to main, and when one calls for a release (`feat`, `fix`
and so on, see `scripts/next-version.sh`) it bumps the version, builds a signed
universal APK without TDLib and publishes it as a GitHub release.
Once that has succeeded, the same run publishes the website and web player; a
push with no release leaves the site alone. To publish only the site, run the
workflow by hand from the Actions tab when nothing is waiting to be released. Tests and
lint don't run on GitHub; run them locally before pushing. Release signing needs
the repository secrets `OPENTUNE_KEYSTORE_BASE64`, `OPENTUNE_KEYSTORE_PASSWORD`,
`OPENTUNE_KEY_ALIAS` and `OPENTUNE_KEY_PASSWORD`; the release fails without
them. Keep the same key for every release: the in-app updater can only install
a release signed with the same key as the copy already on the phone.

### Critical releases

The app offers every new version, but keeps working without it. Only a **critical** release locks
older versions to the update screen until they're updated. To make one, start a line of its notes
(in `CHANGELOG.md`'s Unreleased section, or `docs/releases/<version>.md`) with `Critical update:`
and say why:

```
- Critical update: fixes a bug that could delete playlists.
```

Keep it for security holes and damage to people's data. To mark or unmark a release already out, edit
its notes on GitHub, then run the workflow by hand to publish the site's release list again.

## Project layout

```
app/src/main/java/com/opentune/
  data/innertube/   Innertube client and parser, StreamResolver (engine switch),
                    InnerTubeXResolver, PoToken WebView
  data/             account, downloads, library, history, lyrics, loudness, settings
  playback/         PlaybackService (ExoPlayer, cache, loudness, upgrade, sleep timer),
                    Crossfade, DSP
  ui/               Compose screens: home, explore, search, library, player, settings
ios/
  OpenTuneCore/     Swift package: YouTube Music client and parsers, LRCLIB lyrics,
                    likes and history (Foundation only; `swift test` runs on Linux too)
  OpenTune/         SwiftUI app: screens, AVPlayer playback, lock screen, AirPlay
  project.yml       XcodeGen project (`xcodegen generate`, then open in Xcode)
docs/               README banner, screenshots and the 40-second video
```

The README's screenshots are drawn from the app's own screens by
`ReadmeScreenshotTest`, which runs when `OPENTUNE_SHOT_ART` points at a
folder of cover images (they aren't kept in the repository).
