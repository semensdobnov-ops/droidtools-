# DroidTools 0.3.0

Android USB diagnostics prototype for connecting an iPhone to an Android host.

## Included in 0.3.0
- Detect Apple USB devices.
- Request Android USB Host permission.
- Display USB interface and endpoint descriptors.
- Find the Apple usbmux-style interface descriptor (class FF, subclass FE, protocol 02) with bulk IN and OUT endpoints.
- Open the USB device and attempt to claim/release that interface using Android USB Host APIs.

## Not included yet
- usbmuxd packet exchange.
- Lockdown pairing or pairing-record management.
- Reading iOS device information.
- AFC / House Arrest file access.

A successful interface claim only confirms that Android can access the candidate USB interface. It does not mean that usbmuxd is working or that the iPhone is paired.

Root on Android does not bypass iOS trust, passcode, Activation Lock, or app sandbox protections.
