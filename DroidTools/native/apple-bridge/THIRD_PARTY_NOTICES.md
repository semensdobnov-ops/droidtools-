DroidTools Apple signing bridge

This component uses the isideload Rust library (version 0.4.6), distributed under the MIT License:
https://github.com/nab138/isideload

The isideload license and copyright notice are included in the upstream crate. The component uses
the library's Apple account authentication, two-factor callback, developer-services, certificate,
provisioning-profile, and IPA signing APIs.

DroidTools does not store the Apple ID password. The signing key and Anisette provisioning state
are kept in the app's private, no-backup storage directory so the same development certificate can
be reused.
