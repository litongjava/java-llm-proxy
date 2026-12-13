---
name: responses-websocket-first-event
description: A Responses upstream may accept the upgrade but never send a usable event, even on a previously working connection.
---

## Symptom

The client sees a successful upgrade but waits until the long idle timeout, or an incremental tool result is lost when the upstream closes.

## Cause

HTTP 101 proves only that a socket opened. Support depends on the resolved endpoint and model, and can disappear between turns. A timer on the connection alone misses a silent second turn; blocking the session worker during upgrade also delays cancellation.

## Fix

Queue handshake completion on the same worker as frames. Arm a five-second deadline for each pending Responses turn, including reuse. Check the socket and turn identities again on expiry. Clear the pending state on the first delivered event so later losses cannot authorize a resend. Only the client can rebuild and resend a declined turn in full over HTTP.

## Verification

After packaging, `python scripts/responses_websocket_test.py` exercises first, second and third turn silence, refusal, protocol failure, cancellation during upgrade and output safety. `python scripts/websocket_integration_test.py` also exercises idle expiry after text, credential changes, large messages and the upstream connection limit.
