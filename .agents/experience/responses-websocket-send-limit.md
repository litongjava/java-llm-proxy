---
name: responses-websocket-send-limit
description: A 32 MiB inbound WebSocket limit alone cannot carry large Responses requests through the OkHttp WebSocket queue.
---

## Symptom

The proxy must forward a single Responses text message of up to 32 MiB, including requests larger than 16 MiB.

## Cause

OkHttp 5.4.0 RealWebSocket has a 16 MiB send queue limit even for one message. Neither the tio-boot inbound limit nor a character-count check changes this queue.

## Fix

Use the byte limit in tio-boot and the Netty upstream WebSocket pipeline. Keep the shared HTTP header builder, proxy selection, and HTTP transport; drain each upstream batch on a virtual session worker before resuming reads.

## Verification

The large case in scripts/websocket_integration_test.py sent 3 MiB and 17 MiB inputs plus an exact 32 MiB JSON message through the packaged proxy. The loopback upstream verified input lengths. A declared 32 MiB plus one byte received close 1009 before the body arrived.
