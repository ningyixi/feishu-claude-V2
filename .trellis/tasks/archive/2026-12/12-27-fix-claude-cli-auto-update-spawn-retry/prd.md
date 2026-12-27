# 修复 Claude CLI 自动更新窗口内启动失败（Cannot run program "claude" / CreateProcess error=2）

## 现象（2026-12-27 17:10，job 197 / 实例 106）

重启后端后用户继续在供应商工作台对话，返回：

`Claude 对话失败: 启动 claude 进程失败: Cannot run program "claude" (in directory "D:\dida\SupplierV2"): CreateProcess error=2, 系统找不到指定的文件。`

## 根因（日志 + 文件时间戳取证）

- 17:10:11 起 `TerminalSession.start()` 启动 Claude CLI 时正好遇到 CLI 自动更新：
  - `claude.cmd` 指向的 `node_modules\@anthropic-ai\claude-code\bin\claude.exe` 当时已被 npm 替换/删除，`cmd.exe /c claude.cmd` 启动即退（`'...claude.exe' is not recognized...`）；
  - 17:10:11–17:10:15 前 4 次重试仍解析到 `C:\Users\yixi.ning\AppData\Roaming\npm\claude.cmd` 并启动即退；
  - 17:10:19 第 5 次重试时 npm 重装正处于空窗，`claude.cmd` 暂时不存在，`resolveCommand("claude")` 返回原始字符串 `"claude"`，`buildCommand()` 直接用裸命令 `claude` 调 `ProcessBuilder` → `CreateProcess error=2`；
  - 重试预算耗尽（默认 5 次、指数退避总等待仅约 7.5s），抛出 `启动 claude 进程失败: Cannot run program "claude"...`。
- 文件时间戳：`claude.cmd` 17:10:21.304、`bin/claude.exe` 17:10:21.278 安装完成，后端在 17:10:19.699 已放弃——只差约 2 秒。当前 CLI 已恢复（`claude --version` = 2.1.358）。

## 修复要求

1. **扩大/覆盖 CLI 更新窗口的重试预算**：`TerminalSession.start()` 全新启动重试默认从 5 次提高到至少 7 次（指数退避 0.5/1/2/4/8/8s，总等待约 23.5s + 存活确认），覆盖 npm 重装 claude-code 的常见 10–25s 空窗；仍保留 `-Dterminal.spawnMaxAttempts` / `-Dterminal.spawnRetryBaseMs` 可调。
2. **Windows 命令解析健壮性**：`resolveCommand("claude")` 在 PATH 中找不到时，回退查找常见全局 npm 目录（`%APPDATA%\npm`、`%USERPROFILE%\AppData\Roaming\npm`，扩展名 .exe/.cmd/.bat）；把纯查找逻辑抽成可测试方法。
3. **找不到命令时给可读错误并继续重试**：Windows 下若 `resolveCommand` 仍返回 null，不要拿裸 `"claude"` 调 `ProcessBuilder` 报 `CreateProcess error=2`；在 `spawn()`/启动路径中抛出明确 `IOException`（如「找不到 claude 命令（可能正在自动更新，请稍后重试）」），由现有重试循环继续退避重试。最终失败信息仍包含「自动更新」提示。
4. 保留现有 --resume 存活确认、stderr 摘要、严格恢复逻辑不变。CLI 文件恢复正常后能成功启动（无需重启后端）。
5. 仅改 `TerminalSession` 与相关测试/规范；不改前端。

## 验收标准

- AC1：CLI 命令短暂不可用（`launchProcess`/解析抛 IOException 连续失败）后恢复可用时，`start()` 在重试预算内成功返回存活会话，不把错误抛给用户。
- AC2：Windows 下 PATH 无 npm 目录时能通过 `%APPDATA%\npm` 等回退目录找到 `claude.cmd`；完全不存在时 `resolveCommand` 返回 null，spawn 抛出可读 IOException 而非 `CreateProcess error=2`。
- AC3：重试默认次数 ≥7，退避总时长覆盖 ≥20s；测试可用系统属性缩短预算。
- AC4：`TerminalStartupRecoveryTest` 原有 16 条与新增用例全部通过；`TerminalWatchdogIdleTest`、`TerminalQueueBoundaryTest` 不回归。
- AC5：验证后提交；需要重启后端使修复生效（当前无进行中 job），重启后 `claude.cmd --version` 与对话启动正常。
