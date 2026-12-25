# mobile-sync has moved to mobile-core

This repository is archived. Development continues in
**[quran/mobile-core](https://github.com/quran/mobile-core)**, which has all of this repository's history.
Please open new issues and pull requests there.

## Moving an Android app

1. Use the Maven repository `https://quran.github.io/mobile-core-artifacts/maven`.
2. Replace `com.quran:mobile-sync` with `com.quran:mobile-core`, version 0.2.0 or later.

The other artifacts, such as `com.quran:auth` and `com.quran:persistence`, keep their names.

For iOS, see the [MobileCore Swift package](https://github.com/quran/mobile-core/blob/main/swift/README.md).

The last version released here is 0.1.67. Released versions stay available but get no more updates.
