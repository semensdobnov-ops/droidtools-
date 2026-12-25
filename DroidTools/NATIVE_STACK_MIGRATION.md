# DroidTools native stack migration

Status: planning baseline; no runtime behavior is changed by this document.

## Current architecture

- Android UI and orchestration live in Kotlin.
- `UsbMuxClient.kt` performs a small USBMux VERSION/SETUP probe through Android USB Host APIs.
- `native/usbmux_probe.c` is a large, custom USBMux fake-TCP, Lockdown, pairing, and mbedTLS implementation.
- The native probe is built as an ARM64 executable with ndk-build and launched by the app through the existing privileged execution path.
- The Apple signing bridge is a separate Rust executable and is not part of the USB transport.

## Target architecture

Use upstream, license-compatible components instead of reproducing proprietary 3uTools code:

1. **USB transport / usbmuxd boundary**
   - Keep Android USB permission and device selection in Kotlin.
   - Provide a supported USB backend to an Android ARM64 build of usbmuxd/libusbmuxd.
   - Expose the usbmuxd socket/API to higher layers; do not make libimobiledevice speak directly to the Android USB Host API.
2. **Apple protocol services**
   - Use libimobiledevice for Lockdown, pairing records, service startup, AFC, diagnostics, and MobileBackup2 where supported.
   - Use libplist for Apple property-list encoding/decoding.
   - Use libimobiledevice-glue and other upstream dependencies at pinned revisions.
3. **Application integration**
   - Add a narrow Kotlin-facing native API for device discovery, pair/validate, start service, and structured diagnostics.
   - Preserve existing Kotlin UI, PairRecord storage, backup workflows, IPA signing, Nugget/Pocket Poster features, and the current app package identity.
4. **Migration safety**
   - Keep the current probe available behind a diagnostic fallback until the upstream path passes the same physical-device tests.
   - Never run the old and new transports against the same USB interface simultaneously.
   - Do not remove the current TLS diagnostic path until the new transport proves Lockdown TLS and service startup on a real device.

## Upstream compatibility evidence

- The upstream libimobiledevice documentation lists Android among its tested platforms.
- The upstream usbmuxd project also lists Android among its tested platforms.
- The upstream libusbmuxd documentation explicitly says the client library requires a socket provided by a usbmuxd daemon; it is not itself the direct USB transport.

References:
- https://github.com/libimobiledevice/libimobiledevice
- https://github.com/libimobiledevice/usbmuxd
- https://github.com/libimobiledevice/libusbmuxd

This makes Android support plausible, but does not prove that the current DroidTools USB permission/root execution model is compatible. That must be demonstrated by the Android ARM64 build and physical-device tests.

## Required implementation phases

### Phase 0 — inventory and reproducible baseline
- Record the current native build inputs, app launch contract, and device-test checkpoints.
- Preserve a known-good release artifact and branch head.
- Confirm the current build workflow before changing native dependencies.

### Phase 1 — upstream Android cross-build
- Pin upstream source versions/commits and record licenses.
- Cross-compile libplist, libimobiledevice-glue, libusbmuxd, usbmuxd, and libimobiledevice for `arm64-v8a`.
- Resolve Android-specific libc, threading, socket, USB, and crypto dependencies.
- Add smoke tests that load each library and report its version/build metadata.

### Phase 2 — usbmuxd on Android
- Implement or adapt the USB backend so usbmuxd can claim the iPhone usbmux interface using the app's existing USB permission/privilege model.
- Validate daemon lifecycle, device attach/detach, socket permissions, and reconnect behavior.
- Verify USBMux VERSION, device list, and Connect operations before enabling Lockdown.

### Phase 3 — Lockdown replacement
- Route QueryType, Pair, ValidatePair, StartSession, and StartService through libimobiledevice.
- Import/export PairRecords without exposing private keys in logs.
- Compare structured results with the current probe on the target iPhone.

### Phase 4 — service migration
- Move AFC and MobileBackup2 service connections to upstream APIs incrementally.
- Preserve the existing Kotlin backup and restore UI until protocol parity is demonstrated.
- Keep Nugget/Pocket Poster and Apple signing code isolated from the transport migration.

### Phase 5 — cutover
- Require successful physical-device checks for USBMux, pairing, TLS session, service startup, read-only diagnostics, and backup smoke tests.
- Make the upstream transport the default only after those checks pass.
- Retain a reversible fallback for one preview cycle.

## Acceptance gates

- ARM64 libraries and daemon build reproducibly in CI.
- No proprietary 3uTools source or binaries are copied.
- All upstream licenses and notices are included in the APK/source distribution.
- A real iPhone completes USBMux discovery, Lockdown pairing/validation, StartSession/TLS, and at least one read-only service request.
- Existing APK signing and Nugget/Pocket Poster regression tests remain green.

## Important constraint

`libimobiledevice` is not a drop-in replacement for the current executable: it normally relies on a usbmuxd service/socket. The Android USB host transport and usbmuxd lifecycle must be solved first. A build that merely links libimobiledevice but cannot reach the phone is not a successful migration.

## Current implementation status (2026-12-25)

- The ARM64 build bundle now contains the upstream `libusb`, `libplist`,
  `libimobiledevice-glue`, `libusbmuxd`, and `usbmuxd` runtime files.
- The migration APK workflow stages the daemon, shared libraries, and a small
  `libusbmuxd` client under `app/src/main/assets/native/upstream/arm64-v8a`,
  builds a signed prerelease APK with the existing app signing key, and checks
  that the runtime assets are present in the package.
- The app includes an opt-in USBMuxd diagnostic controller and a separate
  button to start/stop it. It verifies the Unix socket and runs an upstream
  `libusbmuxd_get_device_list` query against that socket. While it runs,
  automatic probing through the existing `droidmux_probe` transport is paused
  to avoid competing for the same iPhone USB interface.
- This is not yet a full `libimobiledevice` migration. The current bundle
  does not include `libimobiledevice` itself, and the daemon has not yet been
  verified on the physical Samsung S25 + iPhone. The next acceptance gate is
  to confirm that the daemon starts under KernelSU, creates its Unix socket,
  and discovers the attached iPhone; only then should Lockdown client calls
  be migrated.
- The existing TLS implementation and production transport remain unchanged.
  No TLS-success or device-service capability is claimed by this diagnostic.
