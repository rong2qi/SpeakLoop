# Room is supported by its generated keep rules. Keep only the wire-contract models
# because their serialized names form part of the v1 server protocol.
-keep class com.fireprogram.speakloop.contract.v1.** { *; }

