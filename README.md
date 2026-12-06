<div align="center">

# BeamDrop

**Fast, end-to-end encrypted file and clipboard transfer between macOS, Android, and any browser.**

[![Platform](https://img.shields.io/badge/Platform-macOS%20%7C%20Android%20%7C%20Web-1f2937)](https://github.com/Ahmet-Tarik/beamdrop/releases)
[![Swift](https://img.shields.io/badge/Swift-5-F05138?logo=swift&logoColor=white)](#tech-stack)
[![Kotlin](https://img.shields.io/badge/Kotlin-Compose-7F52FF?logo=kotlin&logoColor=white)](#tech-stack)
[![JavaScript](https://img.shields.io/badge/Web-PWA-C6A700?logo=javascript&logoColor=white)](#tech-stack)
[![License: MIT](https://img.shields.io/badge/License-MIT-22c55e)](LICENSE)
[![GitHub Release](https://img.shields.io/github/v/release/Ahmet-Tarik/beamdrop?label=Release&color=3b82f6)](https://github.com/Ahmet-Tarik/beamdrop/releases)

[Download Latest Release](https://github.com/Ahmet-Tarik/beamdrop/releases) · [Features](#features) · [Architecture](#architecture) · [Security](#security--privacy) · [Build from Source](#build-from-source) · [Türkçe](#-türkçe)

</div>

---

BeamDrop is a lightweight, self-hosted macOS menu bar app paired with a native Material 3 Android client and an installable browser PWA. Drop files onto your Mac menu bar or copy text/images to sync them directly over your local Wi-Fi at full LAN speed — or toggle an optional Cloudflare Quick Tunnel to keep transferring over 4G/5G without exposing plaintext data.

## Features

- **Mac Menu Bar App & Shortcuts** — Lives quietly in the macOS menu bar with drag-and-drop file sharing, live progress, and instant keyboard shortcuts: `⌘O` to send files, `⌘⇧V` to send clipboard contents (text, images, or copied files), and `Esc` to dismiss the popover.
- **Material 3 Android "Beam Hub"** — Native Jetpack Compose client organized into three focused tabs: **Aktarım** (Transfers), **Pano** (Clipboard), and **Ayarlar** (Settings), plus Android Share Sheet integration and incoming transfer notifications.
- **Offline-Ready Browser PWA** — Connect from any desktop or mobile browser without installing a client. All assets are embedded in the Mac app (zero external CDN requests) and installable as a standalone web app.
- **Private In-App Media Preview** — Preview received photos and videos directly inside the Android app without cluttering your system gallery. Media is only exported to the gallery when you explicitly tap **Save to Gallery**.
- **6-Way Parallel LAN Transfers** — Uploads and downloads stream 4 MB encrypted chunks across up to 6 parallel connections on LAN with real-time **MB/s** throughput reporting and automatic missing-chunk recovery.
- **Bonjour / mDNS Auto-Discovery** — Advertises `_beamdrop._tcp` on the local network so Android automatically discovers your Mac even if its local IP address changes.
- **Optional Remote Access (Cloudflare Quick Tunnel)** — Need to grab a file while on 4G/5G or another Wi-Fi network? Toggle remote access in the Mac app to spin up a free `trycloudflare.com` tunnel via `cloudflared` — no account or port forwarding required.
- **Connected Devices & 1-Tap Revoke** — View all currently connected clients from the Mac or Android app, kick an individual device in one tap, or revoke all devices at once by rotating the pairing key.
- **Password Manager Friendly Clipboard** — Automatically skips concealed, transient, and auto-generated pasteboard items (such as 1Password secrets) so sensitive credentials are never broadcast.

## Architecture

BeamDrop always prefers a direct local network connection for maximum throughput and automatically falls back to the encrypted remote tunnel when the Mac is unreachable on LAN.

```mermaid
flowchart LR
  subgraph Mac["macOS Menu Bar App"]
    UI["Menu Bar UI & Clipboard Monitor"]
    SRV["Local HTTPS Server (TLS + SSE)"]
    MDNS["Bonjour / mDNS (_beamdrop._tcp)"]
    CF["Optional cloudflared Quick Tunnel"]
  end

  subgraph Clients["Paired Clients"]
    AND["Android App (Material 3 Beam Hub)"]
    WEB["Browser PWA (Web Crypto API)"]
  end

  UI <--> SRV
  MDNS -. "Auto-discover LAN IP" .-> AND
  AND <== "Direct LAN Fast-Path (6x Parallel AES-256-GCM)" ==> SRV
  WEB <== "LAN HTTPS (AES-256-GCM)" ==> SRV
  AND -. "4G/5G / Remote Fallback (End-to-End Ciphertext)" .-> CF
  CF <--> SRV
```

## Security & Privacy

BeamDrop is designed around end-to-end encryption and strict local trust:

| Layer | Protection |
| --- | --- |
| **Transport (TLS + CA Pinning)** | The Mac generates a local CA and TLS certificate. During QR pairing, the Android app verifies the downloaded CA against the SHA-256 fingerprint embedded in the QR code before pinning it. |
| **Payload Encryption** | Every 4 MB file chunk and clipboard message is encrypted client-side with **AES-256-GCM** using the shared pairing key before leaving the device. |
| **API Authentication** | Protected endpoints require an **HMAC-SHA256** authentication token derived from the pairing key, preventing unauthorized LAN or tunnel access. |
| **Key Storage** | On Android, the pairing master key is wrapped with **Android Keystore (AES-256-GCM)** and never falls back to plaintext storage. |
| **Zero-Knowledge Remote Tunnel** | Because payloads are encrypted end-to-end before entering the tunnel, Cloudflare only ever relays opaque AES-256-GCM ciphertext — never your files, clipboard text, or pairing key. |
| **Clipboard Privacy** | macOS `org.nspasteboard.ConcealedType`, `TransientType`, and `AutoGeneratedType` entries (used by 1Password and similar password managers) are automatically ignored. |

> **Note for Browser Users:** Browsers rely on the OS/browser TLS trust store. On an untrusted network, prefer the QR-pinned Android app or install the Mac's local `ca.crt` from a trusted path before using the web client.

## Quick Install

Download the latest prebuilt binaries from the [GitHub Releases](https://github.com/Ahmet-Tarik/beamdrop/releases) page.

### macOS (macOS 14 Sonoma or later)

1. Download **`BeamDrop-macOS.zip`** from the latest release and unzip it.
2. Move **`BeamDrop.app`** to `/Applications`.
3. Because the release binary is ad-hoc signed, right-click `BeamDrop.app` → **Open** on first launch (or run `xattr -dr com.apple.quarantine /Applications/BeamDrop.app` in Terminal).
4. *(Optional, for remote 4G/5G access)* Install Cloudflare's tunnel client:
   ```sh
   brew install cloudflared
   ```

### Android (Android 10 / API 29 or later)

1. Download **`BeamDrop-Android.apk`** on your phone from the latest release.
2. Open the APK and allow installation from your browser or file manager if prompted.
3. Launch **BeamDrop** on Android, tap **Scan QR**, and point your camera at the QR code shown in the Mac menu bar popover.

### Verify Downloads (Optional)

Each release includes a `SHA256SUMS.txt` file:

```sh
shasum -a 256 -c SHA256SUMS.txt
```

## Build from Source

### Prerequisites

- **macOS:** macOS 14+, Xcode Command Line Tools (`xcode-select --install`), Python 3.
- **Android:** JDK 17 (`JAVA_HOME`) and Android SDK 35 (`ANDROID_HOME`).

### Build & Run macOS App

```sh
./build.sh
open BeamDrop.app
```

Run the macOS smoke test suite:

```sh
./build.sh --test
```

### Build & Test Android App

```sh
./Android/build_apk.sh
```

The release APK is written to `BeamDrop-Android.apk` in the repository root.

Run the Android JVM unit tests:

```sh
./Android/gradlew -p Android testDebugUnitTest
```

## Tech Stack

| Component | Stack |
| --- | --- |
| **macOS App & HTTPS Server** | Swift 5, SwiftUI, AppKit, Apple `Network`, `CryptoKit` |
| **Android Client** | Kotlin, Jetpack Compose (Material 3), OkHttp + SSE, Google Code Scanner, Android Keystore |
| **Browser PWA** | Embedded HTML/CSS/JS, Web Crypto API (zero external dependencies) |
| **Discovery & Remote Access** | Bonjour / NSD (`_beamdrop._tcp`), optional `cloudflared` Quick Tunnel |

## Troubleshooting & FAQ

- **macOS says "BeamDrop cannot be opened because the developer cannot be verified"**
  The prebuilt `.app` is ad-hoc signed rather than notarized with a paid Apple Developer ID. Right-click `BeamDrop.app` → **Open**, or run `xattr -dr com.apple.quarantine /Applications/BeamDrop.app`.
- **Android can't find my Mac on Wi-Fi**
  Make sure both devices are on the same subnet (guest Wi-Fi networks often enable AP/client isolation). Also verify macOS Local Network permission is enabled for BeamDrop under **System Settings → Privacy & Security → Local Network**.
- **Remote tunnel button says `cloudflared kurulu değil` (not installed)**
  Install it with `brew install cloudflared`. BeamDrop looks for `/opt/homebrew/bin/cloudflared` and `/usr/local/bin/cloudflared`.
- **Where are received photos stored on Android?**
  Received media stays private inside BeamDrop's app storage so your gallery stays clean. Open any photo or video in the in-app viewer and tap **Save to Gallery** whenever you want to export it.
- **How do I unpair a lost or old device?**
  Open **Settings** in the Mac popover (or **Connected Devices** on Android), tap **Kick** next to the device, or click **Revoke All (Rotate Key)** to invalidate every existing pairing immediately.

## License

BeamDrop is open-source software licensed under the [MIT License](LICENSE).

---

<details>
<summary>🇹🇷 Türkçe</summary>

### BeamDrop

**macOS, Android ve tarayıcı arasında hızlı ve uçtan uca şifreli dosya ve pano aktarımı.**

BeamDrop, yerel ağınızda tam Wi-Fi hızıyla çalışan hafif bir macOS menü çubuğu uygulaması, yerel Material 3 Android istemcisi ve çevrimdışı kurulabilir bir tarayıcı PWA'sıdır. Dosyaları Mac menü çubuğuna sürükleyip bırakarak veya metin/görsel kopyalayarak anında paylaşabilir; dilerseniz ücretsiz Cloudflare Quick Tunnel ile 4G/5G üzerinden de uçtan uca şifreli aktarım yapabilirsiniz.

#### Özellikler

- **Mac Menü Çubuğu ve Kısayollar** — Menü çubuğuna sürükle-bırak ile dosya gönderme ve klavye kısayolları: `⌘O` (Dosya Gönder), `⌘⇧V` (Panoyu Gönder — metin, görsel veya dosya), `Esc` (Pencereyi Kapat).
- **Material 3 Android "Beam Hub"** — **Aktarım**, **Pano** ve **Ayarlar** sekmeleriyle yenilenmiş Jetpack Compose arayüzü, Android Paylaşım Menüsü desteği ve gelen aktarım bildirimleri.
- **Çevrimdışı Hazır Tarayıcı PWA** — Harici CDN bağımlılığı olmadan doğrudan Mac uygulamasından sunulan, ana ekrana kurulabilen web istemcisi.
- **Gizli Uygulama İçi Medya Önizleme** — Gelen fotoğraf ve videolar galeriyi kirletmeden doğrudan uygulama içinde önizlenir; yalnızca siz **Galeriye Kaydet** dediğinizde dışa aktarılır.
- **6 Paralel Kanal ile Yüksek Hızlı LAN Aktarımı** — 4 MB şifreli parçalarla 6 paralel bağlantı üzerinden yüksek aktarım hızı, anlık **MB/s** göstergesi ve eksik parça kurtarma.
- **Bonjour / mDNS Otomatik Keşif** — `_beamdrop._tcp` servisi ile yerel IP değişse bile Mac otomatik olarak bulunur.
- **İsteğe Bağlı Uzak Erişim (Cloudflare Quick Tunnel)** — Farklı Wi-Fi veya 4G/5G ağındayken `cloudflared` üzerinden ücretsiz geçici tünel açarak aktarıma devam edin.
- **Bağlı Cihazlar ve Tek Dokunuşla Çıkarma** — Bağlı cihazları canlı görüntüleyin, tek tıkla çıkarın veya eşleştirme anahtarını yenileyerek tüm cihazların erişimini anında iptal edin.
- **1Password / Gizli Pano Koruması** — Parola yöneticilerinin işaretlediği gizli (`ConcealedType` / `TransientType`) pano öğeleri otomatik olarak atlanır.

#### Mimari

```mermaid
flowchart LR
  subgraph Mac["macOS Menü Çubuğu Uygulaması"]
    UI["Menü Çubuğu ve Pano İzleyici"]
    SRV["Yerel HTTPS Sunucusu (TLS + SSE)"]
    MDNS["Bonjour / mDNS (_beamdrop._tcp)"]
    CF["İsteğe Bağlı cloudflared Tüneli"]
  end

  subgraph Clients["Eşleştirilmiş İstemciler"]
    AND["Android Uygulaması (Beam Hub)"]
    WEB["Tarayıcı PWA (Web Crypto API)"]
  end

  UI <--> SRV
  MDNS -. "Yerel IP Otomatik Keşif" .-> AND
  AND <== "Doğrudan LAN Hızlı Yol (6x Paralel AES-256-GCM)" ==> SRV
  WEB <== "Yerel HTTPS (AES-256-GCM)" ==> SRV
  AND -. "4G/5G Uzak Erişim (Uçtan Uca Şifreli)" .-> CF
  CF <--> SRV
```

#### Güvenlik ve Gizlilik

- **TLS ve QR CA Sabitleme:** Android, indirilen yerel CA sertifikasını QR kodundaki SHA-256 parmak iziyle doğruladıktan sonra sabitler.
- **AES-256-GCM & HMAC-SHA256:** Tüm dosya parçaları ve pano içerikleri cihazdan çıkmadan önce AES-256-GCM ile şifrelenir; korumalı uç noktalar HMAC-SHA256 token doğrular.
- **Android Keystore:** Eşleştirme anahtarı Android Keystore (AES-256-GCM) ile korunur, düz metin olarak saklanmaz.
- **Sıfır Bilgili Uzak Tünel:** Uzak tünel açıkken bile Cloudflare yalnızca AES-256-GCM şifreli veriyi taşır; dosyalarınızı, panonuzu veya anahtarınızı göremez.

#### Hızlı Kurulum (GitHub Releases)

En güncel sürümleri [GitHub Releases](https://github.com/Ahmet-Tarik/beamdrop/releases) sayfasından indirin:

1. **macOS (macOS 14+):** `BeamDrop-macOS.zip` dosyasını açıp `BeamDrop.app` uygulamasını `/Applications` klasörüne taşıyın. İlk açılışta sağ tık → **Aç** seçin (veya Terminal'de `xattr -dr com.apple.quarantine /Applications/BeamDrop.app` çalıştırın). Uzak erişim için isteğe bağlı olarak `brew install cloudflared` kurabilirsiniz.
2. **Android (Android 10+):** `BeamDrop-Android.apk` dosyasını kurun, uygulamayı açıp Mac'teki QR kodu tarayın.

#### Kaynaktan Derleme

```sh
# macOS uygulaması (ve smoke testleri)
./build.sh
./build.sh --test
open BeamDrop.app

# Android APK (ve birim testleri)
./Android/build_apk.sh
./Android/gradlew -p Android testDebugUnitTest
```

#### Sık Sorulan Sorular

- **macOS "geliştirici doğrulanamıyor" uyarısı veriyor:** Uygulama ad-hoc imzalıdır. İlk açılışta uygulamaya sağ tıklayıp **Aç** deyin veya karantina özniteliğini `xattr -dr com.apple.quarantine /Applications/BeamDrop.app` ile kaldırın.
- **Android, Mac'i Wi-Fi'da bulamıyor:** İki cihazın aynı yerel ağda olduğundan (misafir ağında AP izolasyonu kapalı) ve macOS **Sistem Ayarları → Gizlilik ve Güvenlik → Yerel Ağ** izninin BeamDrop için açık olduğundan emin olun.
- **Uzak tünel başlatılamıyor:** `brew install cloudflared` komutuyla Cloudflare istemcisini kurun.

</details>
