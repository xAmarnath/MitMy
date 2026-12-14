# Validation record — 2026-11-03

## Host engine tests

`go test ./...` and `go vet ./...` passed.

| Test | Coverage |
| --- | --- |
| TestCertificatePersistence | Public CA/key persistence across engine initializations |
| TestDecodeAndLimits | Compressed/text body decoding and bounded previews |
| TestExplicitHTTPAndCONNECT | Explicit HTTP proxy and TLS CONNECT interception |
| TestForwardingLimitsTrailersAndHTTP10 | HTTP/1.0, response trailers, full large upload/download forwarding despite preview limits |
| TestControlAuthAndUpstreamVerification | Control API authentication, mutation method restriction, rejection of an untrusted upstream certificate |
| TestDirectHTTP3 | Real HTTP/3 QUIC request and response interception |
| TestVPNStackTCPAndQUIC | Userspace VPN stack TCP and QUIC paths |

The expected rejected-certificate test logs a TLS handshake failure. QUIC over the userspace packet interface can log that kernel UDP buffer sizing is unavailable; the QUIC integration tests still pass.

## Android end-to-end tests

Dedicated Android 15 / API 35 x86_64 emulator (`IQOOCaptureTest`, serial `emulator-5560`). No physical phone was connected and the unrelated emulator was not used.

The Android test client trusts only the CA exported by the installed app. Requests travel through its real Android VpnService TUN, userspace stack, TLS/QUIC MITM, and back to a controlled Windows origin. The origin echoes the request and its negotiated HTTP protocol. The origin's self-signed certificate was accepted with the explicit test-only upstream-verification setting; the separate host test verifies default rejection.

Observed results with the latest native engine:

```
PASS client=HTTP/1.1 upstream=HTTP/1.1
PASS client=HTTP/2.0 upstream=HTTP/2.0
PASS client=HTTP/3.0 upstream=HTTP/3.0
PASS stop
PASS restart
PASS cURL clipboard including original request body
```

The POST JSON body was `{"device":"IQOO","test":"real interception"}`. All three captured exchanges retained the request, returned the origin's gzip-compressed response, and displayed decoded JSON. HTTP/3 remained HTTP/3 upstream.

Additional observed checks:

- DER CA exported through Android's Storage Access Framework and compared byte-for-byte with the app's public CA file.
- CA remained stable after an APK upgrade.
- Android share sheet opened with an exchange TXT file; the exported content contained both headers and decoded request/response bodies.
- Copy-as-cURL clipboard pasted into the search field and inspected: included `curl --path-as-is` and the base64 request-body pipeline.
- Portrait UI inspected at 360 × 640 dp; traffic details, search/filter, certificate, settings, and floating navigation inspected.
- Short landscape layout fixed and inspected: controls and traffic list appear side by side. The open exchange survives rotation.
- Invalid port `70000` and DNS address `invalid` rejected with visible field errors; persisted settings remained unchanged.
- Non-debuggable release installed and app data cleared for a fresh-install check: CA generation, default VPN start, and stop passed, with no AndroidRuntime fatal exceptions.

The final app is named **MITMy**. Some local test artifact filenames and the development folder retain the earlier working name, IQOO Capture.

Test artifacts are kept locally in `test-artifacts/`; they are not packaged into the release. The debug test preferences used ports 18080/18443 and disabled upstream verification only for the controlled origin. These are not application defaults.

## Original validation scope (superseded below for ARM64 and CA stores)

ARM64 executable was cross-compiled, but no ARM64 phone was attached. IQOOSu system/Conscrypt CA installation, the user's OriginOS firmware, pinned third-party apps, ECH, mTLS, and vendor-specific background restrictions were not tested. IPv6 and all possible content types were not exhaustively tested. WebSocket frame decoding and generic non-HTTP protocol decoding are not implemented.


## Earlier physical I2401 update (superseded by Android 17 findings below)

ARM64 Android 17, installed MitMy.apk:
- VPN startup, application attribution (including Play Store), and SNI hostnames
  observed on captured traffic; smaller yellow launcher artwork inspected.
- CA identity and regeneration actions exposed on Certificate page.
- Existing CA preserved across update. Identity dialog recognizes
  `system:4b6c7436.0` in AndroidCAStore and the default trust manager.
- Regeneration form opens with named CN/organization/unit, editable location;
  three-letter country input does not advance. Cancel preserves existing CA.
- Current public CA matches both system and Conscrypt paths in Play Store's
  process view. Prior namespace audit covered 155 namespaces with no failures.
- Play Store still reports remote TLS unknown certificate on some Google hosts
  with the full CA chain served. This remains unresolved; pinning is not proven.
- Capture left stopped. Existing CA was not silently regenerated.

Native authority/metadata tests and go vet passed. Build verifies the APK's
signature and alignment. Export filename is MitMy.apk.


## Android 17 investigation and final validation ? 2026-11-03

Phone: I2401, Android 17/API 37, ARM64, locked bootloader, sux root,
SELinux globally enforcing. Existing MITMy CA and preferences retained.

### Root cause and trust stores

Android 17 target-37 apps enable Certificate Transparency (compat change
407952621). The system Conscrypt CT check rejected the private inspection CA;
recursive chain validation then reported the misleading error `Trust anchor
for certification path not found`. A controlled target-35 app passed, the
same app at target 37 failed, and target 37 with only CT disabled in its own
network security configuration passed. No global trust validation was disabled.

SystemCertificateSource on this firmware uses
`/apex/com.android.conscrypt/cacerts`, with `/system/etc/security/cacerts` as
fallback. There is no additional Android-17 system CA directory to mount.
IQOOSu already overlays both. Final read-only mount/hash checks passed in
init, Zygote, and Play Store's process view. The prior audit covered 155 mount
namespaces. The exact current CA was present in AndroidCAStore and default
trust-manager issuers, including the diagnostic using GmsCore_OpenSSL.

### Scoped compatibility

MITMy contains an optional legacy-API Vector/LSPosed module. The user enables
it in Vector and selects target apps; the Certificate page enables the
compatibility switch. It exempts only a chain ending at the current MITMy CA's
exact DER SHA-256 from Conscrypt CT checks, and only while capture is running
and not busy. Normal PKIX, hostname validation and certificate pinning continue.

The exported read-only provider returns only the public CA fingerprint while
active. No keys, traffic, or mutable settings are exposed. URI read grants make
it visible across Android package filtering. A dynamic receiver refreshes the
grant after a target package is installed or replaced during capture. Missing
policy, disabled compatibility, and mismatched fingerprints fail closed.
The Xposed API JAR is a compile-only dependency (see compile-only/README.md).

### Observed results

- Java default trust, target 37: HTTP 204 over IPv4 and IPv6 through MITMy.
- Cronet 143: HTTP 204 over HTTP/2, including an observed IPv6 destination.
- Forced IPv6 Cronet with a QUIC hint: HTTP 204 over HTTP/3; captured IPv6
  destination verified separately in flow metadata.
- Turning compatibility off during capture: Java IPv4/IPv6 and Cronet fail
  certificate validation, as expected. Restoring it succeeds.
- Updating the target diagnostic APK during active capture: policy visibility
  refreshes automatically and IPv4, IPv6, and IPv6 HTTP/3 pass.
- Actual Play Store: Firefox detail view and Termux/VLC search flows returned
  HTTP 200 over HTTP/3 from play-fe.googleapis.com,
  play-lh.googleusercontent.com, and android.clients.google.com. Connectivity
  check returned HTTP 204 over HTTP/1.1. The sampled post-fix Play flows had
  no TLS errors. These Play sessions selected IPv4; IPv6 is independently
  verified with the target-37 client rather than inferred from Play's traffic.
- Pure CtPolicy tests pass: exact/case-insensitive hash, mismatched hash,
  malformed/missing policy, empty/missing/leaf-only/invalid chain and non-CA root.
- Native dual-stack TCP, QUIC and generic UDP integration tests passed earlier
  in this investigation; the production Go network engine was not modified.
- APK signature and alignment verified for MITMy and IQOOSu.
- Home app filtering selects the diagnostic app and survives landscape rotation.
  Clearing saved requests works both during capture and while stopped; the empty
  list disables Clear. Device rotation settings were restored afterward.
- Stopping capture clears the compatibility provider's active policy. IPv4/IPv6
  HTTPS then succeeds with normal Google Trust Services certificates, and Cronet
  succeeds over HTTP/3 without interception.
- Final cleanup removed the diagnostic app and its Vector scope. Play Store
  remains selected, capture is stopped, and SELinux remains enforcing.

This does not establish that every Play Store endpoint or third-party app
works. Certificate pinning, app-specific trust stores, ECH and mTLS can require
separate support. The module is scoped to Play Store on the test phone;
other target apps must be selected explicitly in Vector.

### IQOOSu correction

Vector SQLite writes failed with SQLITE_IOERR_WRITE/EACCES because its config
and journal files had system_file labels while the daemon used system_server.
Relabeling config/log directories and their files to system_data_file fixed
module/scope writes under enforcing SELinux. IQOOSu's bundled vector-run.sh
now reapplies those labels and database modes before starting Vector. The
updated script and rebuilt IQOOSu APK were deployed. No extra CA store was
invented or mounted, and the CA was not regenerated.


## Version 0.4.0 follow-up (2026-11-03, emulator only)

- Android API 36 x86_64 emulator: updated APK installed successfully.
- Go tests and vet passed, including replay, IPv6 and QUIC/HTTP3 tests.
- RequestCode Java tests passed; generated Python requests and Go net/http
  snippets sent binary PATCH bodies and custom headers to a synthetic origin.
- Edit/replay changed method, headers and body and recorded HTTP 201.
  Modal draft survives rotation; Send and Close stay reachable with the keyboard.
- Dark/light/system theme switching verified.
- Exclusion picker lists installed apps with icons, labels and package names.
  Search, selected-only filter, rotation, Save persistence, Clear, and Cancel
  preserving the previous selection passed. Saved empty selection verified.
- CtPolicy's 11 tests passed. Android 17 integration remains in the APK.
- APK signing and alignment checks passed.

The phone was disconnected for this release. Earlier Android 17 and Play Store
results above are historical; they were not rerun for this UI/replay release.
The Vector ZIP contains the APK, setup instructions and checksum; it is not
a flashable root-manager module.

## Version 0.6.0 hold and forward (2026-11-12)

- `go test ./...` and `go vet ./...` passed. HTTP/1, HTTP/2 and HTTP/3 tests
  verify no upstream request before Forward, cancellation, FIFO queue order,
  individual release, Forward all, and switching intercept off.
- Engine tests verify request headers and binary uploads survive forwarding,
  control API authentication/method checks, and stale request IDs.
- Retention tests verify 3,001 saved records retain the newest 3,000, storage
  accounting survives restart/clear, and the configured byte limit is enforced.
  The default storage budget is now 512 MiB; the count default/maximum is 3,000.
- Full native/Java APK build, alignment and signing checks passed. Installed
  version 0.6.0 (code 7) on the connected I2401 phone, Android 17/API 37,
  using the existing signing certificate and without clearing application data.
- Real phone test through explicit proxy: three simultaneous POST requests
  stayed held with zero origin hits. Tapping the first request's Forward
  released only that request. The top Forward all released the remaining two
  and kept interception enabled. A fourth request stayed held until Intercept
  off was tapped. All four returned HTTP 201, with each 192,000-byte binary
  upload and its custom header unchanged.
- Phone screenshots checked in dark/light portrait, light landscape, and
  1.3 font scale. Hold controls remain readable and reachable. Original System
  theme, font scale 1.0, rotation preferences and VPN mode were restored.
- Certificate, private key and fingerprint hashes match the pre-update backup.
  The 31 prior captures were visible after installation. They were absent on
  returning after the user interruption, before the forwarding test; their
  backup remains in `test-artifacts/intercept-20261112/app-data-before.tar`.
  No restoration or capture-clear operation was performed during these tests.
- Capture is stopped and interception is off. Task-created ADB forwards and
  reverse mapping were removed. Four clearly named local test exchanges remain.

Evidence and the phone test script are in `test-artifacts/intercept-20261112/`.
Phone forwarding integration covered HTTP/1; HTTP/2 and HTTP/3 forwarding are
covered by real-client engine tests. A client can still cancel or time out a
held request. UDP datagrams, excluded/tunneled traffic and explicit replay
do not enter the HTTP hold queue.

## Version 0.5.0 UDP capture (2026-11-04)

- VPN UDP datagrams saved separately for sent/received traffic, with app metadata,
  endpoints, timestamps, payload size, Base64, text, decoded fields and hex export.
- Decoders: DNS/mDNS/LLMNR, NTP fields, STUN attributes/mapped addresses, JSON/text.
  Unknown binary and encrypted UDP remain available as raw payloads.
- UDP filter and compact packet details; copy displayed view/Base64 and share/save TXT.
  Save UDP packets setting defaults on in the app and applies on next capture.
- Bounded 32-preview concurrency; busy storage may omit previews while forwarding
  continues. Subsequent packet details include the cumulative omission count.
  Existing storage/preview limits and destination exclusions apply.
- Generic UDP on selected ports no longer automatically goes into the H3 server.
  QUIC v1/v2 Initial detection preserves existing HTTP/3 interception.
- Go tests and vet passed: IPv4/IPv6 VPN H2/H3 and UDP bidirectional recording,
  decoder validity/truncation, preview bounds, exclusions and overload accounting.
- ARM64 and x86_64 APK built. Signature and alignment verified.
- Emulator UI/device testing skipped at user request. Android 17 support retained.
- Capture stores UDP payloads, not IP/UDP wire headers or a PCAP. HTTP/3 traffic
  handled by the interceptor remains represented as decrypted HTTP exchanges.

## Version 0.7.0 compact UI and list exports (2026-11)

- Built with `python build.py --skip-native`; signing and alignment checks passed.
  Existing ARM64/x86_64 engine binaries were reused. Installed version 0.7.0
  (code 8) over wireless ADB on I2401, Android 17/API 37, preserving app data.
- Pure Java scroll-anchor tests passed for insertion, removal, shrinking/empty
  lists, partial offsets, filter reset and following enabled/disabled.
- Android FlowSummary regression tests passed for HTTP and UDP records,
  saved/live metadata, malformed/missing bodies and zero-byte packets.
- Physical-phone instrumentation verified exact request identity and pixel
  offset after details/back, Settings, filter collapse and activity recreation.
  Simulated live insertion preserves reading position; updates defer during
  dragging/flinging. Jump-to-newest and following at the top passed.
- Filters passed: HTTP 4xx is included under Errors, empty searches offer reset,
  and app filtering includes only the selected package. Compact/comfortable
  rows, destination metadata and toolbar control states passed.
- Per-app JSON records matched complete stored exchanges, including retained
  bodies/headers. TXT filtered scope, full retained content and expired-record
  accounting passed. Held exchanges are excluded from list export.
- Manual Android Save-to-device test exported 79 DiskWala records as JSON and
  verified that every record belongs to com.diskwalaapp. The test download was
  removed. The Android Share chooser opened for TXT; no recipient was selected.
- Real phone HTTP/1 proxy test: intercept held three requests with zero origin
  hits; individual Forward released one; toolbar Forward all released two
  requests hidden by search and left intercept on; intercept off released a
  fourth request. All four returned 201, preserving binary uploads and headers.
- App-name/package search, protocol filtering, filter collapse, dark/light
  portrait, landscape and font scale 1.3 were inspected on the phone. System
  theme, font scale 1.0 and original rotation settings were restored.
- All 100 original capture files, CA certificates, private key and fingerprint
  have unchanged SHA-256 hashes. Only synthetic test records and exports were
  removed. Temporary instrumentation, device test files and test-created ADB
  mappings were removed. MITMy is foreground, capture stopped, intercept off.

Evidence, screenshots and the full change report are in
[test-artifacts/ui-0.7/REPORT.md](test-artifacts/ui-0.7/REPORT.md).
The final APK SHA-256 is
`b62c87c305956d69bf18ed0fbb68c623cd96ba76efa824f35a1af238d8d2a9b4`.
This release retested live HTTP/1 forwarding; it did not rerun the full native
HTTP/2/HTTP/3 suite or establish universal third-party app compatibility.

## Version 0.8.0 request editing and final UI corrections (2026-11-16)

- Full native/Java build passed, including ARM64 and x86_64 engines, alignment
  and signing. Installed version 0.8.0 (code 9) on I2401, Android 17/API 37,
  over wireless ADB. Installed APK hash matches `build/MitMy.apk`.
- `go test ./... -timeout 90s`, `go test -race ./... -timeout 120s`, and
  `go vet ./...` passed. Real-client HTTP/1, HTTP/2 and HTTP/3 tests cover
  original held-body preview and preserve/replace/empty/retarget forwarding,
  binary uploads, oversized bodies, invalid/stale edits and Expect: 100-continue.
- Final-APK phone instrumentation passed for scroll restoration, deferred
  updates, filters, retained-content exports, settings, centered labels,
  colors, toolbar states and exact current-CA store status.
- Held editor displays original UTF-8 body enabled for editing; binary bodies
  use lossless editable Base64. Oversized previews cannot silently replace
  the complete upload. A 530 KB private draft survives activity recreation
  without resubmitting. Preservation ignores unused invalid replacement data.
- Live phone HTTP/1 test verified zero origin hits before Forward, the exact
  displayed original body, and edits to method, URL, header and body reaching
  the controlled origin. Original client received 201. Closing kept the
  request held; invalid/stale and empty edits behaved correctly; retargeting
  preserved binary bytes. Fwd kept interception on; Intrc off released the queue.
- Visually reviewed plain Intrc/Fwd controls, compact navigation and filters,
  themed selectors, dark/light portrait, landscape, font scale 1.3 and the
  certificate page. Current CA is valid and matches the system store.
- Portrait editor actions stay above the keyboard; the form expands after
  dismissal. The phone keyboard uses full-screen text editing in landscape;
  dismiss it to return to the themed form. Larger landscape labels can
  ellipsize; chooser labels remain available.
- Final SHA-256 checks preserve all 100 original captures, CA certificates,
  private key and fingerprint. Original app preferences, font scale and
  rotation settings are restored. Synthetic records, instrumentation and
  device test files were removed; test ADB mappings are absent. Capture is
  stopped, interception off, and Traffic shows 100 saved requests.
- Retained crash buffer has no MITMy entry. Available application exit
  history shows test force-stops/package updates with no crash or ANR entry.

Held upload preview/editing is limited to 1 MiB with a five-second preview
read deadline. Larger uploads can be forwarded intact or explicitly replaced;
binary/compressed bytes use Base64. Exports include retained content only.
Phone integration covered HTTP/1; HTTP/2 and HTTP/3 were tested on the host.
The full third-party-app VPN/QUIC/CT compatibility matrix was not rerun.

Evidence, limitations and all alterations:
[0.8 report](test-artifacts/ui-0.8/REPORT.md).
Final APK SHA-256:
`79b1521cd467ddc10ee7c5fe699fecc2a9006902acaba3e429b4f4364380b91b`.
