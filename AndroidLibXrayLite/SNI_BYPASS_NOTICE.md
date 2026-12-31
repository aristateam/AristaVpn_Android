SNiBypass Android — third-party attribution

Copyright (C) 2026 SNiBypass contributors
Upstream project: https://github.com/mado3ein/SNiBypass-Android
Upstream revision: c57af415eb30b686ffc718d7b3c71a34ba86d3f8
Crafted by: @iMoh4mm4d
Telegram channel: @DevMado3ein (https://t.me/DevMado3ein)

The SNI Bypass implementation in this directory adapts the TLS ClientHello/SNI
parsing and TCP ClientHello sharding approach from the upstream project's
Tls.java and Shard.java into Go, then integrates that logic with Xray's
SystemDialer. The port preserves the upstream sharding behavior: 3–8 byte
writes, 2–8 ms jitter, four bytes of padding after the SNI, TCP_NODELAY, and a
100 ms pacing budget.

TCP is a byte stream: TCP_NODELAY and multiple small Write calls reduce
coalescing but cannot guarantee that the operating system or network offload
will preserve those write boundaries as distinct wire segments.

The standalone Android application, RelayService, RelayAndroidService,
Engine, TargetPool, updater, tester, and UI are not included. AristaVpn already
owns the Xray transport and VPN lifecycle; its existing leastPing Policy Group
is used for selecting compatible subscription profiles, so the upstream
standalone IP pool and local relay service are not applicable here.

The adapted SNI Bypass code is distributed under GPL-3.0-or-later, consistent
with the upstream project and the AristaVpn repository's root LICENSE.
