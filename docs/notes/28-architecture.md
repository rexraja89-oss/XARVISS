# Architecture

Entry points: `XarvisApp`/`XarvisCore` (process-wide core), `agent/XarvisAgent.kt`, `llm/LocalLlm.kt`, `net/DeviceLink.kt` (mDNS + ECDH pairing + AES-GCM; reconnects when Wi-Fi returns), `memory/MemorySync.kt`, `service/XarvisService.kt` (always-on foreground service; opening the app turns it back on). Runtime permissions go through `tools/PermissionGate`, which MainActivity attaches to.
