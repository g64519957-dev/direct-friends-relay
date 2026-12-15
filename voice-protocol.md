# Universal Voice Chat — proposed protocol v1

This is a design draft, not an active endpoint. Preserve `/relay` and existing health checks. Add `/voice` on the same HTTP server only after regression testing.

Clients explicitly enable voice and join a private room using a randomly generated 256-bit invitation secret shared out of band. Do not use Minecraft server address alone as authentication. Authenticate room membership before forwarding audio; use per-session sender identifiers, not claimed Minecraft identities. No microphone capture before explicit opt-in; mute and leave must stop transmission. Provide local blocking and per-peer volume. Never record audio or log invitation secrets. TLS is transport protection, not end-to-end encryption.

Proposed transport: WSS, binary Opus frames, 20 ms per frame, bounded payload and rate, heartbeat, bounded rooms and connections, drop frames for slow receivers. Keep voice quotas separate from existing relay quotas. Position metadata is client-reported and cannot be trusted as authoritative on unmodified Minecraft servers. Test isolation, malformed messages, flood limits, disconnects, and existing relay behavior before deployment.

Fabric 1.21.11 is the first target. Other versions require separate compatibility testing. Simple Voice Chat and Plasmo Voice interoperability is not provided by this protocol and requires their respective server-side integration or compatible gateways.
