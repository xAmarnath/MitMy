# Xposed API (compile only)

Official legacy Xposed API 82, used by the optional Vector/LSPosed module.
Source: https://api.xposed.info/de/robv/android/xposed/api/82/api-82.jar
Project: https://github.com/rovo89/XposedBridge
License: Apache License 2.0 (upstream API).
SHA-256: f48c635f1c7469fdec0e00ad2ea0b7a6b2f5b55065784a35b7ca3a84615e8e25

This JAR is supplied to javac and D8 as a classpath dependency. Its classes are
not packaged in MitMy.apk; Vector supplies the runtime API. The MITMy hook is
inactive without a compatible module runtime and a user-selected app scope.
