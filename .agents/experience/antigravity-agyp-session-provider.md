---
name: antigravity-agyp-session-provider
description: 接管 Antigravity CLI 后直接运行 agy 因缺少 GEMINI_API_KEY 退出；用 agyp 单独启动代理会话。
---

## Symptom
Windows 的 agy 1.6.0 接管前可以启动，接管后从普通终端启动时提示 settings.json 指定了 gemini，但缺少 GEMINI_API_KEY。从桌面启动正常。

## Cause
EasyCLIProxyAPI 的桌面端把 modelProvider 写入所有启动共用的 settings.json，却只在启动助手创建的子进程中设置密钥和地址。agy 不读 cpa-connection.json，测试中也没有从 .env 或 settings.json 的 env 字段取得密钥。

## Fix
保留用户的原生 provider，旧配置重新应用时按接管历史恢复原值。桌面助手用 `--settings={"modelProvider":"gemini"}` 和 `--model` 选择本次会话，地址与密钥只传给子进程。Windows 默认安装在 agy.exe 旁生成不含凭据的 agyp.cmd，和接管配置一起更新或清除，不覆盖用户脚本。

## Verification
修复前 4 个断言失败；`cargo test --frozen --bin cpa-gui -- agents::antigravity::tests` 修复后通过 9 项。用实际 agy 和隔离的回环接口验证 `/tools/antigravity-cli/v1beta/models/<model>:streamGenerateContent`、测试密钥和响应。原报错目录的伪终端中，agyp 显示代理模型，agy 仍显示原生模型；未向上游发推理请求。
