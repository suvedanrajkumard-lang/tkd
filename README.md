# TKD Pulse Pro v2.0 — Dual Android APK Suite (Scoring Host + Referee Client)

This repository contains **both complete native Android apps** in one clean Gradle project:
1. **`:scoring-host` (`TKD-Pulse-Pro-Scoring-Host.apk`)** — Full-fledged Jury Scoring Console with an embedded offline Wi-Fi HTTP + WebSocket Server, UDP Auto-Discovery Beacon, 6-Point Advance Head Scoring, WT Best-of-3 & Tie-Breaker Engine, IVR Video Replay Quota, WT Poomsae Pro, Live TV Display (`/display`), and OBS Broadcast Overlay (`/overlay`).
2. **`:referee-client` (`TKD-Pulse-Pro-Referee-Client.apk`)** — Native low-latency Android Referee Controller with 1-tap Wi-Fi Auto-Discovery, `ACTION_DOWN` instant touch response, tactile haptic feedback, Gold **+6 Advance Head** button, Side Swap, and Auto-Switching WT Poomsae Judging Pad.

---

## How to Generate Both `.apk` Files (2 Easy Methods)

### Method 1: Free Cloud Build via GitHub Actions (NO Android Studio Needed!)
1. Extract this ZIP and upload all files (including `.github/workflows/build-apks.yml`) to a new GitHub repository.
2. Open the **Actions** tab in your GitHub repository -> click **Build TKD Pulse Pro APKs (Host + Referee)** -> click **Run workflow**.
3. Wait ~3 minutes, click the finished run, and download the **TKD-Pulse-Pro-APKs** artifact containing:
   - `TKD-Pulse-Pro-Scoring-Host.apk`
   - `TKD-Pulse-Pro-Referee-Client.apk`
4. Transfer both APKs to your Android tablet/phones and install!

### Method 2: Build Locally in Android Studio
1. Open the extracted `tkd-pulse-pro-android` folder in **Android Studio**.
2. Wait for Gradle Sync (JDK 17, Android SDK 35).
3. Click **Build -> Build Bundle(s) / APK(s) -> Build APK(s)** (or run `gradle :scoring-host:assembleDebug :referee-client:assembleDebug`).
4. Find both APKs in:
   - `scoring-host/build/outputs/apk/debug/scoring-host-debug.apk`
   - `referee-client/build/outputs/apk/debug/referee-client-debug.apk`

---

## Tournament Day Setup (100% Offline)
1. Turn on a **Wi-Fi router** or a **Mobile Hotspot** (no internet data required).
2. Connect your **Scoring Host tablet/phone**, **Referee phones**, and optional **Smart TV / Laptop** to that Wi-Fi.
3. Launch **TKD Pulse Host** on the jury tablet/phone (starts the local server on port `8080` and broadcasts UDP discovery on port `45454`).
4. Launch **TKD Pulse Referee** on each corner judge's phone -> pick Judge 1/2/3 & Mat -> tap the auto-discovered Host to connect instantly!
