# Build, test and release

## Requirements

JDK 17+ (built with 21), Android SDK platform 36 + build-tools 36, NDK 27.2.12479018, CMake 3.22.1.

```bash
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew :app:assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew :core:test :app:testDebugUnitTest   # JVM unit tests
./gradlew :app:lintRelease
./gradlew :app:connectedDebugAndroidTest :engine:connectedDebugAndroidTest  # needs a device/emulator
```

Native engine on the host (benchmarks, sanitizer tests):

```bash
cmake -S engine/src/main/cpp/host -B build/native-asan -G Ninja -DPHOENIX_SANITIZE=ON
cmake --build build/native-asan && ctest --test-dir build/native-asan --output-on-failure
```

## Release signing

`app/build.gradle.kts` reads signing material from `keystore.properties` (git-ignored) or the
environment (`PHOENIX_STORE_FILE`, `PHOENIX_STORE_PASSWORD`, `PHOENIX_KEY_ALIAS`, `PHOENIX_KEY_PASSWORD`):

```
storeFile=/absolute/path/release.jks
storePassword=…
keyAlias=…
keyPassword=…
```

Create a production key once and keep it safe (losing it means you can never update the app):

```bash
keytool -genkeypair -keystore release.jks -alias phoenix -keyalg RSA -keysize 4096 -validity 10000
./gradlew :app:assembleRelease        # or :app:bundleRelease for Google Play (AAB)
```

Without signing material, `assembleRelease` produces an **unsigned** APK.

**About the delivered `PhoenixRecovery.apk`:** it is the release build (R8-minified, native symbols
stripped, 16 KB-page-aligned native libraries) signed with a *development* key generated inside the
build container. It installs and runs, but it is not a production key: re-sign with your own key
(or rebuild as above) before distributing; Google Play additionally uses Play App Signing.

Verify an APK:

```bash
apksigner verify --verbose --print-certs PhoenixRecovery.apk
zipalign -c -P 16 -v 4 PhoenixRecovery.apk
```
