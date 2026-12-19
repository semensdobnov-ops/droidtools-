# DroidTools 0.2.0

Android USB diagnostics prototype for connecting an iPhone to an Android host.

## Current stage
- Detect Apple USB devices.
- Request Android USB Host permission.
- Display USB interface class/subclass/protocol and endpoint descriptors.

This build is a transport-diagnostics milestone. It does **not** yet perform usbmuxd, Lockdown pairing, or read iOS device information.

## Planned
1. Implement or integrate usbmuxd over Android USB Host.
2. Perform the user-approved Lockdown pairing flow.
3. Read device information using the iOS lockdown service.
4. Add AFC/House Arrest access where iOS permits it.

Root on Android does not bypass iOS trust, passcode, Activation Lock, or app sandbox protections.
