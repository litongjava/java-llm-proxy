---
name: provider-add-http
description: Multi-Protocol Add API Key and OpenAI Compatible Add Service did nothing on an insecure HTTP origin.
---

## Symptom

The enabled Add button did not open the group editor over LAN HTTP. It worked on localhost. Editing an existing group could fail the same way.

## Cause

`openCreate` built a key draft before opening the dialog. `providerKeyDraft` called `crypto.randomUUID()`, which Chromium does not expose outside a secure context. The old empty state was only a hint, not another button.

## Fix

Use a local sequence for React row identity, not a secure-context API. Route both actual buttons through the same handler.

## Verification

The packaged-page test `frontend/tests/multi-protocol-web.cjs` maps `proxy.test` to loopback and asserts an insecure context. The deployed JAR threw `crypto.randomUUID is not a function`; the fixed JAR passed both languages, validation, retry and CRUD.
