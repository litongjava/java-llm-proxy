---
name: agyp-windows-redirected-output
description: agyp 交互正常但 CMD 捕获或重定向输出为空，Windows GUI 助手 AttachConsole 会替换继承的标准句柄。
---

## Symptom
`agyp` 交互界面正常，`agyp --version` 和 `agyp --no-server -p /model` 从 CMD 重定向到文件或由脚本捕获时退出码为 0，内容却是空的。直接通过子进程 API 调用桌面助手不一定复现。

## Cause
桌面端是 Windows GUI 子系统程序。用最小 GUI 探针经 CMD 启动，实测 `AttachConsole` 前标准输出和错误为文件句柄，附加后被换成了控制台字符设备。

## Fix
`run_antigravity_helper` 附加控制台前读取标准输入、输出、错误句柄及其类型，成功后仅恢复文件和管道句柄，保留交互式控制台。附加发生在参数校验之前，配置错误也能返回给调用者。

## Verification
用 release 助手经 `agyp.cmd` 验证含空格的重定向文件能收到模型名，管道可捕获版本，冲突参数返回标准错误及退出码 1。Windows 伪终端仍可启动代理会话。
