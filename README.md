# BeamDrop

## Türkçe

BeamDrop, aynı yerel ağdaki Mac, Android ve tarayıcı arasında dosya ve pano içeriği aktarır. Android uygulamasını Mac’te gösterilen güncel QR kodla eşleştirin. Sertifika doğrulaması olmayan eski Android eşleştirmelerini yenileyin. Tarayıcıdan kullanırken önce yerel `ca.crt` sertifikasını kurun; güvensiz ağlarda QR doğrulamalı Android uygulamasını kullanın.

- macOS 14+, Xcode komut satırı araçları ve Python 3 ile `./build.sh` komutunu çalıştırın. `open BeamDrop.app` ile açın.
- Android için JDK 17 ve Android SDK 35 kurun. `JAVA_HOME` ve `ANDROID_HOME` ayarlandıktan sonra `./Android/build_apk.sh` komutunu çalıştırın. APK proje kökünde oluşur ve Android 10+ gerektirir.
- Teknolojiler: Swift, SwiftUI, Apple Network ve CryptoKit, Kotlin, Jetpack Compose, OkHttp ve JavaScript.

## English

BeamDrop transfers files and clipboard content between Mac, Android, and a browser on the same local network. Pair the Android app using the current QR code on the Mac. Pair again if your previous Android pairing did not verify the certificate. When using a browser, install the local `ca.crt` certificate first; on untrusted networks, use the QR-verified Android app.

- With macOS 14+, Xcode command-line tools, and Python 3, run `./build.sh` and then `open BeamDrop.app`.
- For Android, install JDK 17 and Android SDK 35. Set `JAVA_HOME` and `ANDROID_HOME` and run `./Android/build_apk.sh`. The APK appears in the project root and requires Android 10+.
- Stack: Swift, SwiftUI, Apple Network and CryptoKit, Kotlin, Jetpack Compose, OkHttp, and JavaScript.

Bu proje yapay zeka kodlama araçları (Claude Code / Gemini) yardımıyla geliştirildi; kodu inceleyip test ettim.

This project was developed with the help of AI coding tools (Claude Code / Gemini). I reviewed and tested the code.
