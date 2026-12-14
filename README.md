<p align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="120" height="120" alt="MITMy yellow M app icon">
</p>

<h1 align="center">MITMy</h1>

<p align="center"><strong>See what your Android apps send. Inspect every captured exchange on your phone.</strong></p>

<p align="center">
  <a href="https://github.com/xAmarnath/MitMy/tags"><img alt="Latest Git tag" src="https://img.shields.io/github/v/tag/xAmarnath/MitMy?label=version&color=F5B821"></a>
  <img alt="Android 9 and newer" src="https://img.shields.io/badge/Android-9%2B-3DDC84?logo=android&logoColor=white">
  <img alt="Go networking engine" src="https://img.shields.io/badge/engine-Go-00ADD8?logo=go&logoColor=white">
  <a href="https://github.com/xAmarnath/MitMy/issues"><img alt="GitHub issues" src="https://img.shields.io/github/issues/xAmarnath/MitMy"></a>
</p>

MITMy is an **on-device Android HTTP debugger, HTTPS traffic inspector, and local proxy** for app development and API testing. Capture through Android's VPN, inspect headers and bodies, and hold, edit, forward, or replay requests from your phone.

## Features

- **Capture where you test.** Use the on-device VPN or configure a client for the loopback HTTP/CONNECT proxy. The app itself runs without root.
- **Inspect modern HTTP traffic.** View HTTP/1.x, HTTP/2, and HTTP/3 over QUIC. The traffic view shows the client and upstream protocols separately.
- **Control outgoing requests.** Hold requests before forwarding, change a method, URL, header, or body, or replay a completed request as a separate exchange.
- **Find what matters.** Filter exchanges by app or protocol, search traffic, and inspect decoded text, formatted JSON, or raw bytes.
- **Take a reproducible request back to your editor.** Copy complete requests as cURL or export exchanges as TXT or JSON. Captures are stored locally with rolling retention limits.

## Using MITMy

1. Build and install the APK on an Android 9+ device or emulator running ARM64 or x86_64.
2. In **Settings**, choose **On-device VPN**, then tap **Start** and approve Android's VPN prompt. For explicit proxy mode, configure a client on the same device to use `127.0.0.1:8088`.
3. Generate traffic from an app or service you own or have permission to test. Open **Traffic** and select an exchange to inspect it.
4. For HTTPS debugging, open **Certificate**, export the public CA, and configure your test client to trust it. MITMy generates the CA locally and keeps its private key in app-private storage.
5. Tap **Intrc** to hold new requests, then choose **Edit** or **Forward** on a held request. **Edit & replay** creates a separate exchange from an existing capture.

| Traffic | What you can inspect |
| --- | --- |
| HTTP/1.x and HTTP/2 | Request and response headers and bodies |
| HTTP/3 over QUIC | Request and response data in VPN mode on selected UDP ports |
| WebSocket | The HTTP upgrade handshake. Frames are relayed. |
| Other TCP and UDP | Traffic can be relayed. Payload decoding is limited to supported HTTP protocols. |

HTTPS visibility depends on the test client's trust settings. Certificate pinning, mutual TLS, ECH, and private trust stores can limit capture. Upstream certificate verification is enabled by default.

## Build from source

The current [build script](build.py) uses a Windows toolchain.

| Dependency | Version or location |
| --- | --- |
| Python | Python 3 |
| JDK | Java 21 at `~/scoop/apps/openjdk21/current` |
| Go | 1.26.3 at `C:/Program Files/Go/bin/go.exe` |
| Android SDK | `~/scoop/apps/android-clt/current` |
| Android SDK platform and build tools | `android-37.0` and `37.0.0` |
| Android NDK | `28.2.13676358` |

Run this from the repository root:

```powershell
python -X utf8 build.py
```

The script builds the Go engine for both ABIs, compiles the Java Android app, and writes the signed APK and SHA-256 checksum to `build/`. It creates a local development signing key on the first build. Use `--debug` for a debuggable APK.

Run the engine checks from `engine/`:

```powershell
go test ./...
go vet ./...
```

## Project layout

| Path | What it contains |
| --- | --- |
| [app/src/main](app/src/main) | Android UI, VPN service, resources, and launcher artwork |
| [engine](engine) | Go networking engine, proxy, capture, and replay |
| [tests](tests) | Android-side test sources |
| [TESTING.md](TESTING.md) | Validation history and known limits |
| [Third-party notices](app/src/main/assets/NOTICES.txt) | Dependency credits and licenses |
