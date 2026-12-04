# BeamDrop

Transfer files and clipboard text between your Mac, Android device, and browser over your local network.

![Platform macOS](https://img.shields.io/badge/Platform-macOS-24292f) ![Platform Android](https://img.shields.io/badge/Platform-Android-3DDC84) ![Language Swift](https://img.shields.io/badge/Language-Swift-F05138) ![Language Kotlin](https://img.shields.io/badge/Language-Kotlin-7F52FF) ![Language JavaScript](https://img.shields.io/badge/Language-JavaScript-C6A700) ![License MIT](https://img.shields.io/badge/License-MIT-green)

## Features

- 📁 Send and receive files between the Mac and connected clients.
- 📋 Exchange clipboard text across devices.
- 📱 Pair the Android app by scanning the Mac’s QR code.
- 🌐 Connect from a browser using the Mac’s web interface.
- 🔔 Get Android notifications for incoming transfers.

## How it works

```mermaid
flowchart LR
  A["Mac menu bar and clipboard"] <-->|Local files and text| S["BeamDrop HTTPS server"]
  A -->|QR with key and CA fingerprint| D["Android app"]
  D <-->|Encrypted files and clipboard text| S
  W["Browser web client"] <-->|Encrypted files and clipboard text| S
```

The Mac app hosts an HTTPS server and serves the browser interface on the local network. The Mac shares a pairing key and CA fingerprint with Android through the QR code. Clients encrypt file chunks and clipboard text before sending them to the Mac and decrypt payloads they receive.

## Security & privacy

- Connections use TLS. File chunks and clipboard text are encrypted with AES-256-GCM, and protected endpoints check an HMAC-derived token.
- Android checks the downloaded CA against the SHA-256 fingerprint in the pairing QR before pinning it. Pair again with a current QR code if an older pairing did not verify the certificate.
- The browser uses its normal TLS trust store. Install the Mac’s local `ca.crt` from a trusted source before using the web client. On an untrusted network, use the QR-verified Android app.

## Getting started

**macOS.** Install the Xcode command-line tools and Python 3 on macOS 14 or later.

```sh
./build.sh
open BeamDrop.app
```

**Android.** Install JDK 17 and Android SDK 35. Set `JAVA_HOME` and `ANDROID_HOME` for those installations, then run:

```sh
./Android/build_apk.sh
```

The APK is written to the project root and requires Android 10 or later. Open the Android app and scan the current QR code displayed on the Mac. Keep both devices on the same local network.

## Tech stack

| Layer | Technology |
| --- | --- |
| Mac app and HTTPS server | Swift, SwiftUI, Apple Network |
| Android client | Kotlin, Jetpack Compose, OkHttp |
| Browser client | HTML, JavaScript, Web Crypto |
| Payload encryption | CryptoKit, Android JCA, Web Crypto |
| Build tooling | Xcode command-line tools, Python, Gradle |

<details>
<summary>🇹🇷 Türkçe</summary>

BeamDrop, aynı yerel ağdaki Mac, Android cihaz ve tarayıcı arasında dosya ve pano metni aktarır.

### Özellikler

- 📁 Mac ile bağlı istemciler arasında dosya gönderin ve alın.
- 📋 Cihazlar arasında pano metni aktarın.
- 📱 Mac’teki QR kodu tarayarak Android uygulamasını eşleştirin.
- 🌐 Mac’in web arayüzüne tarayıcıdan bağlanın.
- 🔔 Gelen aktarımlar için Android bildirimleri alın.

### Nasıl çalışır?

```mermaid
flowchart LR
  A["Mac menü çubuğu ve pano"] <-->|Yerel dosya ve metin| S["BeamDrop HTTPS sunucusu"]
  A -->|Anahtar ve CA parmak izli QR| D["Android uygulaması"]
  D <-->|Şifreli dosya ve pano metni| S
  W["Tarayıcı istemcisi"] <-->|Şifreli dosya ve pano metni| S
```

Mac uygulaması yerel ağda HTTPS sunucusunu ve tarayıcı arayüzünü çalıştırır. Mac, eşleştirme anahtarını ve CA parmak izini QR kodla Android’e verir. İstemciler dosya parçalarını ve pano metnini göndermeden önce şifreler, aldıkları verinin şifresini çözer.

### Güvenlik ve gizlilik

- Bağlantılar TLS kullanır. Dosya parçaları ve pano metni AES-256-GCM ile şifrelenir. Korumalı uç noktalar HMAC ile türetilen tokenı denetler.
- Android, indirilen CA’yı eşleştirme QR kodundaki SHA-256 parmak iziyle karşılaştırır ve doğrulanan CA’yı sabitler. Eski eşleştirme sertifikayı doğrulamadıysa güncel QR kodla yeniden eşleştirin.
- Tarayıcı kendi TLS güven deposunu kullanır. Web istemcisini açmadan önce Mac’in yerel `ca.crt` dosyasını güvenilir bir kaynaktan kurun. Güvenmediğiniz ağlarda QR ile doğrulanmış Android uygulamasını kullanın.

### Kurulum

**macOS.** macOS 14 veya üzeri, Xcode komut satırı araçları ve Python 3 gerekir.

```sh
./build.sh
open BeamDrop.app
```

**Android.** JDK 17 ve Android SDK 35 kurun. `JAVA_HOME` ve `ANDROID_HOME` değişkenlerini bu kurulumlara göre ayarlayın:

```sh
./Android/build_apk.sh
```

APK proje kökünde oluşur ve Android 10 veya üzerini gerektirir. Android uygulamasını açın ve Mac’te gösterilen güncel QR kodu tarayın. İki cihazı aynı yerel ağa bağlayın.

### Teknolojiler

| Katman | Teknoloji |
| --- | --- |
| Mac uygulaması ve HTTPS sunucusu | Swift, SwiftUI, Apple Network |
| Android istemcisi | Kotlin, Jetpack Compose, OkHttp |
| Tarayıcı istemcisi | HTML, JavaScript, Web Crypto |
| Veri şifreleme | CryptoKit, Android JCA, Web Crypto |
| Derleme | Xcode komut satırı araçları, Python, Gradle |

</details>

---

Bu proje yapay zeka kodlama araçları (Gemini) yardımıyla geliştirildi; kodu inceleyip test ettim.
