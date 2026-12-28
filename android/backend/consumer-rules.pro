# Consumer ProGuard rules for :backend.
# Chaquopy's own consumer rules are shipped by the Chaquopy plugin; the Kotlin backend
# accesses Python only through reflection-free Chaquopy APIs, so no extra keep rules are needed.
# Keep the public backend API (host apps may reflect on it, e.g. via DI / serialization).
-keep class com.ncmconverter.backend.** { *; }
