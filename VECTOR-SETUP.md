# MITMy 0.4 — Vector module

The Vector/LSPosed module is embedded in **MitMy.apk**. This ZIP is a distribution archive, not a Magisk/KernelSU flashable module.

1. Extract and install MitMy.apk, updating the existing installation to preserve its CA.
2. In Vector, enable the MITMy module and select only the apps you want to inspect.
3. Export MITMy's current CA and install it using IQOOSu's system and Conscrypt certificate overlays.
4. In MITMy's Certificate screen, enable Android 17 CT compatibility, then start capture.
5. Restart the selected target apps so Vector loads the module into their new processes.

The hook only skips platform Certificate Transparency checks for chains matching MITMy's current CA while the compatibility option and capture are active. Normal certificate-chain verification, hostname checks and pin checks remain. It is not a universal certificate-pinning bypass. Disable the option or stop capture to stop the exception.

Android versions without the matching platform CT method simply do not install that hook. Existing IPv6, HTTP/1, HTTP/2 and HTTP/3 capture support remains in the app.

No CA private key, signing key or captured traffic is included in this archive.
