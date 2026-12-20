# Releases

Private Flow currently distributes Android APKs for direct sideloading. There is no configured Play Store, package-registry, container, or hosted-site release pipeline.

## Version policy

Use SemVer: patch for fixes only, minor for backward-compatible user-visible capabilities or installation improvements, major for breaking behavior or configuration changes. Update `versionName` in `app/build.gradle.kts` and increment Android `versionCode` for every distributed update.

## Sideload release

1. Merge the reviewed change into `main` and clean up its task worktree.
2. Update version metadata, install the pinned networking dependencies with `(cd pear && npm ci --ignore-scripts)`, then run `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug` using JDK 21, Android SDK 36, build tools 35, NDK 28.2.13676358 and Node 22+. Run the Python bridge and script suites, `npm --prefix pear test`, and the live LAN and transcription checks from README.md for transport changes.
3. Run applicable emulator regressions from `README.md`, including an update installation over the previous APK. Verify the APK package, version, and signing certificate match the intended upgrade.
4. Commit the version, push `main`, and tag the release `v<version>`.
5. Publish a GitHub release for the tag. Deliver the verified APK as `private-flow-<version>.apk` with its SHA-256 checksum, the [license](LICENSE), the [scanner exception](app/SCANNER-EXCEPTION.md), and required third-party notices. Alongside the APK, link to the complete Corresponding Source for that exact build. Keep signing material private and out of git.

The existing sideload channel uses the debug build signed with the existing local Android debug signing identity. This is not a Play Store or production-release signing setup. Preserve that signing identity for in-place updates; switching keys requires a separately planned migration. Do not uninstall the existing app merely to work around an incompatible signature, because uninstalling removes local pairing and preferences.
