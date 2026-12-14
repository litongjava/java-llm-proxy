---
name: startup-model-catalog-503
description: Codex OAuth 重启后新模型首请求 503；用官方按账号发现、首次请求共用预热结果和磁盘缓存消除目录刷新窗口。
---

## Symptom

代理重启后立即通过 dcl 发请求，前两次返回：

```json
{"data":null,"code":503,"error":null,"msg":"No enabled provider for this model and protocol","ok":false}
```

等待数秒后同一模型、同一 provider 的请求成功。

## Cause

修复前，未配置 `models` 的 Codex OAuth 账号使用通用目录。`ModelCatalogService` 首次实例化才加载 JAR 快照并异步刷新第三方目录。2026-12-02 的快照不含 `gpt-6.3-astra`，但该账号的 Codex 官方模型接口已返回此模型。

首次请求触发刷新时，静态目录先参与 `SettingsService.select`，`ModelRoutingService.resolve` 返回 null，候选 provider 为空，于是返回 503。远程刷新完成后模型才进入目录。刷新失败时下一次重试在 3 小时后。

## Fix

- `CodexModelService` 启动时按启用的账号预热，沿用账号或全局出站代理，向 Codex 基址请求 `GET /models?client_version=…`。将可见模型的 `slug` 转为 `id`，只保留必要模型字段。显式 `models` 不触发发现。
- 无缓存时，路由和管理接口等待同一次发现，避免预热尚未完成就判定无路由。有缓存时直接使用 `proxy.data-dir/codex-models/` 下对应账号和上游的快照，后台更新。成功后 30 分钟、失败后 30 秒可按需再试；失败不覆盖有效快照。无快照且发现失败时才回退通用目录，此时快照外的新模型仍可能返回 503。

## Verification

- `CodexModelDiscoveryTest.firstRouteAndAccountListingShareOfficialCatalog` 修复前路由返回 null，修复后通过。与 `ModelCatalogRefreshTest,OAuthModelRoutingTest,ModelOwnershipTest,NativeCatalogLifecycleTest` 一起运行共 16 项通过，含重启回退、账号隔离、短期重试和显式模型优先。
- `python3 -B scripts/codex_native_test.py` 用独立 JAR 和模拟上游验证：首次客户端请求前已启动发现，新模型可用于流式和非流式请求，全程仅一次目录 GET。
- 用独立数据目录调用真实账号的 Java `credentialModels`：通过已配置的 SOCKS5 代理取得 9 个可见模型，包含 `gpt-6.3-astra`，另保留 Live、图片两个独立路由。已检查缓存字段，不含凭证及上游指令。未向真实上游发送推理请求。
