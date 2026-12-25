# lib-sdk

Local-first Android WebView shells for two self-hosted reader apps. Each app
loads its existing web UI through an embedded localhost proxy, so the same UI
works online and offline. Reading progress is queued locally and merged with
the cloud when reachable. HonLib's highlights and journals are kept in full on
the device the same way, so they can be made and reviewed with no connection
and are exchanged with the cloud when it is reachable. The HonLib app downloads
and keeps the books by itself; no other syncing app is needed.

Built for [BOOX](https://shop.boox.com/) e-ink readers that are sometimes
offline. Backends are unchanged: the shells just sit in front of them.

## Modules

| Module     | App     | Backend                                                  |
|------------|---------|----------------------------------------------------------|
| `core/`    | shared  | embedded HTTP proxy, local index, progress queue, auth   |
| `honlib/`  | HonLib  | <https://github.com/east35/HonLib> (ebooks, `.epub`)     |
| `galib/`   | GaLib   | GaLib (manga, `.cbz`)                                    |

The two app modules are thin shells — config + bundled web assets — sharing
`core/`.

## Build

Requires the Android SDK (set its location in `local.properties` as
`sdk.dir=...`) and the two web-app repos checked out as siblings of this
repo. At build time each app module copies `static/` and `fonts/` from its
sibling into the APK's `assets/web/`.

Build and install to a connected device:

```sh
./gradlew :honlib:installDebug
./gradlew :galib:installDebug
```

The HonLib build path is set in `honlib/build.gradle.kts`; the GaLib path in
`galib/build.gradle.kts`. Adjust if your sibling layout differs. HonLib is also
found when this repo is checked out as its `android/` submodule.

### Releases

HonLib is installed from the [releases page](https://github.com/east35/lib-sdk/releases)
with the device's own browser. After that the app looks there itself, a few
times a day at most, and offers a newer version in the library. It checks the
file's hash and signer before it opens Android's installer.

```sh
NOTES="What changed." scripts/build-apk.sh release   # or: test
scripts/publish-apk.sh <commit it was built from>
```

The first builds and signs an APK in `dist/`, with a small JSON file that tells
the app about it. The second puts both on the releases page. Bump `versionCode`
and `versionName` in `honlib/build.gradle.kts` for each release; "test" and
"release" are separate apps with releases of their own.

The signing key stays on the computer that builds, in `~/.keystores` or wherever
`HONLIB_KEYS` points, and never on GitHub. Android only installs an update signed
with the same key as the app it replaces, so keep the key and its password backed
up. Without the key, `./gradlew :honlib:assembleRelease` makes an unsigned APK.

Up to version 0.4.0 the app was `com.readershell.ebook`. Newer versions are
`com.readershell.honlib` and install beside it.

### Test builds beside an installed app

```sh
./gradlew :honlib:installDebug -PidSuffix=.dev -PcloudUrl=http://127.0.0.1:8765
adb reverse tcp:8765 tcp:8765
```

`-PidSuffix` makes it a separate app, "HonLib Test", with its own icon and data.
It only talks to a HonLib that runs with `EBOOK_LIB_TEST_COPY=1`, and the real
app refuses such a copy, so test places never mix with real ones. `-PcloudUrl`
pre-fills the setup screen; with `adb reverse` the device reaches a HonLib server
on the build machine over USB (cleartext is permitted to 127.0.0.1 only).

### Tests

```sh
HONLIB_PYTHON=../HonLib/.venv/bin/python ./gradlew :core:testDebugUnitTest :honlib:testDebugUnitTest
```

They run on the computer, against a real HonLib server from `../HonLib`, so
`HONLIB_PYTHON` has to be a Python with HonLib's requirements.

## Settings UI

Both web UIs ship a hidden `#app-settings` gear link pointing at
`shell://settings`. The shell reveals it inside the WebView and routes the
scheme to the in-app `SetupActivity`. The gear hides itself while the reader
overlay is open.
