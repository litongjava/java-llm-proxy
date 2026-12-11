---
name: upstream-sse-idle
description: A long Responses tool-call stream cut after 90 s was dcl's decoded-event idle timer, not the relay or upstream.
---

## Symptom

dcl receives HTTP 200 and thousands of argument deltas, then reports 90 seconds without new bytes. The proxy eventually records 499.

## Cause

Not the relay and not the upstream. dcl (before deepseek-code `8dd97b1f`) timed 90 s between *decoded* events; its Responses decoder emits nothing per `function_call_arguments.delta`, so a tool call streaming arguments for over 90 s was cancelled mid-stream. The proxy's 499 records that client disconnect.

## Fix

Fixed in dcl (idle measured between provider body reads). To check a similar report, replay the recorded `.request.json` through the proxy with a client that has no timeout and logs gaps; steady deltas with no long gap mean the client timer, not the relay. Compare upstream, downstream and client captures as bytes without displaying their contents.

## Verification

For each affected request, all three captures matched through the final complete delta. The installed JAR relayed 3,178,125 synthetic SSE bytes both fast and paced, and finished the same stream over HTTP/2 after a deliberately injected 92-second pause. See [I1 measurements and limits](../../docs/long-sse-stall.md).
