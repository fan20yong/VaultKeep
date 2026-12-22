<p align="center">
  <img src="VaultKeep/artwork/alice.png" width="112" alt="VaultKeep" />
</p>

<h1 align="center">VaultKeep</h1>

<p align="center">
  <b>The local-first, zero-knowledge password manager built to cure "Forgot Password → Reset → New password cannot be the same as old password"</b><br />
  Windows Desktop · Android · Chrome / Edge Extension · Optional Self-Hosted Real-Time Sync Server
</p>

<p align="center">
  <a href="README.md">简体中文</a> · <b>English</b>
</p>

> This repository contains the complete, sanitized source code for **VaultKeep**. If you just want to install and use it without building from source, grab the ready-made installers from [Releases](https://github.com/fan20yong/VaultKeep/releases).

---

## Wait… What Does This Thing Actually Do?

Be honest. How many of these modern digital tragedies sound painfully familiar?

- You have a suspicious file on your desktop called `passwords_DO_NOT_DELETE_final_v3.txt`, or you've been using your own chat app's "Saved Messages" as a bank vault.
- You've been recycling the same legendary password across 48 websites since 2016 — one data breach and your entire digital life goes up in smoke.
- Every login screen turns into a high-stakes memory quiz: **"Did I capitalize the first letter? Add an exclamation mark? Or use my childhood pet's birthday?"**
- Commercial password managers want a forever subscription, while cloud-only vaults leave you wondering: **"What if their server gets pwned — or they shut down next Tuesday?"**

Meet **VaultKeep**.

Think of it as a **mildly paranoid, deeply obsessive, yet surprisingly thoughtful personal vault butler**:  
All your logins, 2FA codes, and private notes stay locked inside an open-standard **KDBX 4.1** vault right on your own devices — **no mandatory account, no subscription fee, no silent cloud uploads, and not even the developer could unlock your vault if their life depended on it**.

---

## Signature Superpowers

### 1. Paranoid-Grade Encryption (Zero Trust, Literally)
- Uses the open, battle-tested **KDBX 4.1** vault format (`Argon2id` hardware-resistant KDF + `AES-256 / ChaCha20`), so you are never trapped inside a proprietary black box.
- Supports **Master Password + offline `.keyx` Key File** two-factor physical separation: even if someone steals your `.kdbx` vault file, without your local `.keyx` file they just get a very expensive paperweight of random bytes.

### 2. Cures 2FA "Countdown Anxiety"
- Built-in 2FA (TOTP) authenticator dashboard with category filters, pinned tokens, Google / Microsoft Authenticator migration, and encrypted `.vk2fa` backups.
- **Thoughtful little flex**: if you click Copy with only 2–3 seconds left on the clock, VaultKeep refuses to let the code expire halfway through typing — it calmly waits for the **next fresh code** and copies that instead. Your blood pressure will thank you.

### 3. Multi-Device Sync — On *Your* Terms
- Choose your own sync lifestyle: **100% air-gapped offline**, **local/cloud sync folder**, **WebDAV**, **encrypted LAN Wi-Fi direct sync**, or deploy the bundled Go server for **1–2 second WebSocket real-time sync**.
- Edit passwords on your PC and phone at the same time without chaos: built-in **entry-level three-way merge + Conflict Inbox**, plus **automatic local rolling encrypted snapshots** (instant time machine if you ever delete something by accident).
- Multi-admin device management lets trusted devices issue one-time pairing QR codes — and if your phone ever goes missing, another device can revoke its access on the spot.

### 4. Protects You From Hackers *and* Yourself
- **Windows Desktop**: native rounded borderless window, quiet system tray resident mode, instant auto-lock on Windows lock/sleep, customizable global hotkeys, and **automatic clipboard wipe** so you never accidentally `Ctrl+V` your bank password into the company group chat.
- **Chrome / Edge Extension**: talks strictly to your desktop app over local loopback (`127.0.0.1`) with zero cloud relay — auto-fills logins and saves new accounts seamlessly.
- **Android**: system-wide AutofillService, biometric quick unlock, anti-screenshot protection, and offline QR pairing.

### 5. Bonus "Brutally Honest Security Coach"
- **Fuzzy & Pinyin/Initials Search**: finds what you need even when you only remember two letters of the site name.
- **Security Audit Center**: calls out your weak passwords, reused ancient passwords, and overdue credentials — then hands you a safe password-rotation wizard and a password/passphrase/PIN generator to fix them fast.

---

## Installation Guide (v0.1.0)

Download the installer for your platform from [v0.1.0 Release](https://github.com/fan20yong/VaultKeep/releases/tag/v0.1.0) and verify it against `VaultKeep-0.1.0-SHA256SUMS.txt`:

| Platform | File | Notes |
| --- | --- | --- |
| **Windows x64** | `VaultKeep-0.1.0-Windows-Setup.exe` | Double-click to run the setup wizard (supports custom install directory, Start Menu & Desktop shortcuts, and standard uninstall via Windows Settings). The binary is unsigned — if SmartScreen prompts, verify the SHA-256 checksum first, then click "Run anyway". |
| **Android** | `VaultKeep-0.1.0-Android.apk` | Install directly on your Android device (debug-signed build; always keep an offline backup of your `.kdbx` vault and `.keyx` key file before switching devices). |
| **Chrome / Edge Extension** | `VaultKeep-0.1.0-Browser-Extension.zip` | Unzip, open your browser's Extensions page, enable **Developer mode**, click **Load unpacked**, then enable Local Bridge in VaultKeep Desktop Settings and paste the pairing token. |

---

## Repository Structure

```text
VaultKeep/                  # Kotlin Multiplatform + Compose Multiplatform client (Windows / Android)
├── core/                   # Shared core (KDBX 4.1 crypto engine, TOTP, multi-device sync, merge & audit)
├── composeApp/             # Compose Multiplatform app (Windows desktop & Android mobile UI)
├── tools/                  # Windows runtime slimming/packaging scripts, icon generator & smoke tests
├── artwork/                # App icon and base visual assets
└── docs/                   # Historical version release notes
browser-extension/          # Chrome / Edge Manifest V3 autofill extension
server/                     # Optional self-hosted real-time sync server (Go + SQLite + WebSocket)
└── syncd/                  # syncd daemon, vkadmin CLI, SQLite migrations & deployment templates
```

---

## Build from Source

### 1. Windows Desktop & Android Client (`VaultKeep/`)

Requirements: JDK 17+ (for Android builds, install the Android SDK and create a local `VaultKeep/local.properties` pointing `sdk.dir` to it — already ignored by `.gitignore`).

```bash
cd VaultKeep

# Run cross-platform unit tests
./gradlew :composeApp:desktopTest :composeApp:testDebugUnitTest

# Run Windows desktop app locally
./gradlew :composeApp:run

# Build Android Debug APK
./gradlew :composeApp:assembleDebug
```

### 2. Chrome / Edge Browser Extension (`browser-extension/`)

Open your browser's Extensions page, turn on **Developer mode**, click **Load unpacked**, and select the `browser-extension/` directory. Enable the local loopback bridge in VaultKeep Desktop Settings and enter the pairing token.

### 3. Self-Hosted Real-Time Sync Server (`server/syncd/`)

Requirements: Go 1.22+. See [`server/syncd/README.md`](server/syncd/README.md) for deployment instructions, reverse-proxy TLS configuration, and `vkadmin` initialization commands.

```bash
cd server/syncd
go test ./...
go build -o syncd ./cmd/syncd
go build -o vkadmin ./cmd/vkadmin
```

---

## Security Notes (Serious Face)

- **Your master password and `.keyx` key file never leave your device, and there is no "Forgot Password" recovery button.** If you lose them, even the author can only offer thoughts and prayers — back them up offline!
- When using two-factor `.keyx` protection, **never store your `.keyx` key file in the same cloud drive or sync folder as your `.kdbx` vault** (that's basically taping the safe key to the front door of the safe).
