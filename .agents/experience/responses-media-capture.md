---
name: responses-media-capture
description: Large audio, PDF or video parts filled captured requests and truncated later messages, including nested tool results.
---

## Symptom

Inline non-image attachments could fill the request capture limit and crowd later history out of request details.

## Cause

The existing capture walker externalized images only. Responses uses data URLs, whereas Chat audio, Gemini inline parts and Anthropic documents also carry raw base64 inside nested objects. Once truncated, the JSON cannot reliably be parsed for cleanup.

## Fix

RequestImageService replaces non-image attachments in the capture copy with bounded MIME and length placeholders before applying the capture limit. Transport serialization uses the original, not the capture. Storage repeats the operation idempotently.

## Verification

`RequestImageServiceTest` checked nested tool history, repeated sanitization and failed image writes. `scripts/media_integration_test.py` compared actual upstream parts including 20 MiB WAV data over HTTP and WebSocket, and checked both request copies and trailing text in 35 SQLite records.
