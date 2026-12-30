# Reproducible builds

Two builds of one commit should come out the same, so a published APK can be
checked against the source rather than trusted.

## What CI does

For every change to the app or the crate, `.github/workflows/android.yml`
builds the full edition twice, on two machines, with no keystore in the
environment, and `compare-builds.sh` fails unless the two builds agree: the
debug APK entry for entry (each machine signs it with a debug key it makes for
itself, so the signature differs by design), and the release APK, which Gradle
writes unsigned without a keystore, byte for byte. (A release build refuses
to run without `android/asset-signing.pub`. That file is committed, so both
builds are compared; without it the workflow would compare the debug build
alone.) The unstripped crypto library is also checked for any path from the
build machine.

## Checking a published release

Build the same tag yourself, which leaves the APK unsigned, and compare it to
the release entry by entry. Signing adds `META-INF/*.SF` and `*.RSA`, rewrites
`META-INF/MANIFEST.MF` and puts the signing block outside the entries; the
script leaves those out and requires everything else to match.

```sh
git checkout v3.0.0-beta.8
(cd android && ./gradlew assembleFullSuiteRelease)
tools/reproducible/compare-apk.sh \
    android/app/build/outputs/apk/fullSuite/release/app-full-suite-release-unsigned.apk \
    clairix-v3.0.0-beta.8.apk
```

Build from the tag, except for a release listed in `built-from.txt`: its tag
was made at a different commit from the one built, so check out the listed
commit instead. None is listed today. Beta 10's tag was first made at
`a32e198`, a later commit than the one built, and was moved to `8ac66d3`, the
commit built, on 16 December 2026: if your clone fetched `v3.0.0-beta.10` before
then, `git fetch --tags --force` updates it.

You need JDK 17, the Android SDK (API 36 platform), NDK `27.2.12479018`, `cargo-ndk`
`4.1.2` and Rust `1.97.0`, which rustup installs from
`comms-crypto/rust-toolchain.toml` on the first build:

```
sdkmanager "ndk;27.2.12479018" "platforms;android-36"
cargo install cargo-ndk --version 4.1.2 --locked
```

From 3.0.0 Beta 6 the build checks both versions and stops on any other, so a
rebuild cannot quietly use a different NDK. Releases up to Beta 5 were built
with whichever NDK the CI runner had installed as its latest, so a rebuild of
one of those may differ in the native library.

3.0.0 Beta 7 is the first published release rebuilt and matched: the tag
`v3.0.0-beta.7`, built away from CI (another machine, another directory), gave
both `clairix-v3.0.0-beta.7.apk` and `clairix-comms-v3.0.0-beta.7.apk` entry
for entry, signature files aside. `.github/workflows/verify-release.yml` now
does the same for every release as it is published: it rebuilds the tag on a
runner that never saw the release made, checks `SHA256SUMS.txt` and its
signature, and fails unless both APKs match, and the foss APK
(`clairix-foss-<tag>.apk`, `assembleFossSuiteRelease`) too on releases that
carry one, from 3.0.0 Beta 9.
