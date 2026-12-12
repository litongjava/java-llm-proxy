---
name: logback-startup-directory
description: Logback tried to create working-directory logs before the proxy had loaded its configurable data and log paths.
---

## Symptom

Startup reported a failure to create parent directories for a rolling log under the service installation, even though the proxy data directory was writable.

## Cause

EnvUtils initializes its SLF4J logger before it can load the settings. The old automatic Logback configuration opened a relative file appender at that point, independently of LogService.

## Fix

The initial logback.xml sets up the console only. LLMProxyApp loads settings before attaching logback-file.xml through LogService, which resolves the same `proxy.logs-dir` override or `proxy.data-dir/logs` default used by the log reader. A custom Logback configuration is left alone.

## Verification

`python3 scripts/logback_startup_test.py` started the packaged application with a regular file blocking the working directory's `logs` path. Both the CLI data directory and the app.properties log-directory override produced a nonempty rolling log with no parent-directory error.
