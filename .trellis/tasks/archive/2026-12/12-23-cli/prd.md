# 全功能统一：CLI 发现需要登录时立即中断并向用户说明

## 目标
项目里不管通过哪个功能（飞书对话、Router 代答、临时需求、供应商工作流、E2E、数字员工、Skill Hook 等）使用 Claude 终端，只要调用的任意 CLI 工具（lark-cli、meegle、postman、gh 等）提示未登录/授权过期/401/403 认证失败/交互式登录提示，Agent 必须立即中断当前任务并向用户说明：哪个 CLI 需要登录、要执行哪条登录命令、登录后再继续；不得反复重试、绕过、继续后续步骤或谎称成功。

## 现状与缺口
- 后端 Java 主动调用 CLI 的路径已有登录卡点：`DocParser`（lark-cli）、`LarkUserSend`（lark-cli）、`MeegleCli`/`AdHocService`（meegle）、`GitPrService`（git/gh）。
- 缺口：Agent 在 Claude 终端里通过 Bash 工具自行调用任意 CLI 时没有统一行为规则，可能反复重试或把失败混在长回复里，用户看不到明确的"需要登录"提示。

## 方案
1. 新增 `CliLoginGuard`（package-private 工具类）：
   - 常量 `RULE`：全局 CLI 登录卡点规则文本，明确要求发现登录要求后立即中断、先终止卡住命令、不重试/不绕过/不继续/不谎称成功，并用中文说明是哪个 CLI、执行哪条登录命令（举例 lark-cli auth login / meegle auth login / gh auth login），等待用户登录后再继续。
   - `appendTo(String message)`：把规则以 `（系统注入，非用户消息）` 块追加到用户消息末尾；幂等（已包含规则不重复追加），null 归一空串，不抛异常。
2. `TerminalSession.sendMessage` 在排队登记（`queuePreview` 保留原始消息）之后、`buildUserMessageJson` 之前，用 `CliLoginGuard.appendTo(message)` 组装实际发送内容。
   - 所有功能都经过 `TerminalSession.sendMessage`，因此一处注入全功能生效，且不依赖 `--resume` 会话的 system prompt 快照（旧会话续接也能收到规则）。
   - 不新增 CLI 参数，避免 Windows `cmd.exe` 传递中文参数风险。

## 验收标准
- [x] AC1 任意功能经 `TerminalSession.sendMessage` 发给 Claude 的用户消息都包含 CLI 登录卡点规则，原用户内容保留在前，规则以系统注入块结尾。
- [x] AC2 规则明确覆盖：立即中断、终止卡住命令、不重试/不绕过/不继续/不谎称成功、说明 CLI 与登录命令并等待用户登录。
- [x] AC3 `CliLoginGuard.appendTo` 幂等、null 安全；排队面板预览仍为原始消息文本。
- [x] AC4 新增单测覆盖规则内容与 `TerminalSession` 实际写入 stdin 的消息包含规则；既有终端相关单测全绿。
- [x] AC5 提交并 push；线上实例 115 的临时需求任务仍在执行，按用户要求暂不重启后端，待空闲后部署生效。

## 交付记录（2026-12-23）
- 改动：
  - 新增 `CliLoginGuard`：全局 CLI 登录卡点规则文本 + 幂等 `appendTo`（系统注入标记与 `InstanceKnowledgePointers` 一致）。
  - `TerminalSession.sendMessage` 在组装 NDJSON 前调用 `CliLoginGuard.appendTo(message)`，所有功能（飞书对话 / Router / 临时需求 / 供应商工作流 / E2E / 数字员工 / Skill Hook）统一生效。
  - 新增 `CliLoginGuardTest`（4 用例：规则内容、拼接格式、幂等/null、假会话 stdin 实际内容）。
- 验证：`CliLoginGuardTest` 4/4、`SupplierFeishuPointerTest` 13/13、`SessionResumeTest` 16/16、`ResultHandoffTest` 1/1、`SupplierStreamEvidenceTest` 1/1、`TerminalQueueBoundaryTest` 2/2、`TerminalStartupRecoveryTest` 11/11 全绿。
- 部署：未重启（backend.log 17:30 仍见实例 115 ad-hoc-chat-15 活跃写入 / 工具调用）；重启后新消息即带规则。

## 不在范围
- 不改各后端 Java CLI 包装类已有登录检测逻辑及其文案。
- 不做 CLI 输出关键词的硬中断/强制终止（避免误杀正常业务输出），由规则约束 Agent 行为。
