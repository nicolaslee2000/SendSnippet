# SendSnippet

[Open the web app](https://sendsnippet.web.app) · [Download the Android APK](https://github.com/nicolaslee2000/SendSnippet/releases/latest/download/SendSnippet.apk)

Send files and text directly between two online devices without an account. Create a transfer on the sender and keep the app or tab open. On the receiver, enter the four-digit code, open the link, or scan the QR. Text opens as soon as it arrives and files start streaming automatically. Android saves to Downloads. Browsers save to temporary local disk as bytes arrive and export completed files to Downloads when you enter a code. Links and QR codes offer save buttons after each file arrives.

The code is valid for five minutes. Links and QR codes use the selected pairing lifetime of 15 minutes, one hour, or 24 hours. An established transfer continues past pairing expiry. Each code or link pairs one receiver. Both devices must stay online. If a network blocks the direct connection, try another network or the same Wi-Fi.

Send up to 20 files, 10 GiB per file, 20 GiB per transfer, and a text snippet up to 64 KiB. Web and Android use reliable WebRTC data channels with bounded buffering. Two Android devices can switch file bytes to direct TLS over TCP when the selected network path offers usable local IPv4 addresses. They use WebRTC if the TCP connection cannot be established. In-progress transfers can be paused on the sender. After a connection failure, start a new transfer.

Android 8.0 and newer support sending from the system share sheet or selected-text actions, opening verified SendSnippet links, scanning a QR, and receiving in the background. Long-press the app icon for Send and Receive shortcuts. Use **Quick access → Add Receive tile** to open Receive from Quick Settings.

## Local development

Install Node.js 22, JDK 21, Firebase CLI, and Android SDK 36 for Android builds.

- Run `npm ci`, `npm --prefix functions ci`, and `npm run build`.
- Start `firebase emulators:start --project demo-sendsnippet --only firestore,functions,hosting`, then run `npm run dev` for the web app.
- Use `npm run test:integration` for the local signaling API, and `npm run test:browser` with `SNIPPET_TEST_URL` set to the web app. Set `SNIPPET_BENCH_MIB=128` to check a 128 MiB transfer and verify its checksum.
- Run `cd android && ./gradlew -PlocalEmulator=true assembleDebug` for the Android emulator build. It uses `10.0.2.2` to reach the Mac's signaling emulator and installs beside the release.

## Deployment

Firebase Hosting serves the app and routes pairing requests to Cloud Functions in `europe-west1`. Firestore holds a temporary pairing code, ICE/SDP connection data, and hashed session credentials. STUN helps discover direct routes. The app closes the pairing session after transfer and a scheduled job cleans up expired sessions. Files, names, and snippets travel across the encrypted connection between the two devices. The legacy upload API is retired and the Storage bucket rejects client writes.

- Deploy with `firebase deploy --project sendsnippet --only functions:sendsnippet-v2,firestore:rules,storage:transfers,hosting`.
- Build Android with `cd android && ./gradlew assembleRelease`. Zip-align the unsigned APK, sign it with the SendSnippet release key, and verify it with `apksigner verify --print-certs`.
- Publish the signed APK as `SendSnippet.apk` on the GitHub release for the source tag. The release key must match the published App Links certificate.
