# 临时需求需求评论：修复多行截断，完整同步「完成的动作」

## Goal
用户原话：「可以优化一下临时需求的向需求写评论的部分，目前我看着你是能正常写背景了，但是最好就是能够在完成什么动作的时候也同步上去」

## 根因（Phase 1 证据）
- 临时需求 14（story 7209654351）的两条已发评论都只有一行：
  - `- 背景：依据 story e354 及 Wiki ... 供导出。`
  - `- 背景：应要求把供应商2186被过滤RP记录开关从全局配置改为 AccountDic 下按账号配置。`
- 但实例原始回复里的【需求进展评论】块实际写全了三行（session transcript 核实）：
  `- 背景：…` / `- 我做了什么：…` / `- 校验通过的办法：…`。
- 原因：`MeegleCli.run` 在 Windows 上直接用 `ProcessBuilder("node", meegle.js, ...args)` 传参，
  而 JDK→node 的 argv 在**真换行符处截断**（12-09 已实证并记入记忆；本次用 Java 探针复现：
  `node echoargs.cjs --content "第一行\n第二行\n- 第三行"` 收到的只有 `["--content","第一行"]`）。
  meegle CLI 的 `--content` 只能是单 token 的 markdown，因此只剩第一条 bullet（背景）送达 story。
- 对照验证：node→node / node→原生 exe 的 spawn 会正确引用参数，换行、引号、反斜杠、`&|%` 全部原样保留。

## 设计
- `MeegleCli.run` 在 Windows 上改走 node 启动器：argv 数组序列化为 JSON 经环境变量 `MEEGLE_ARGS` 传入，
  启动器 `node -e <script>` 读 `process.env.MEEGLE_ENTRY` + `JSON.parse(MEEGLE_ARGS)` 后
  `spawnSync(process.execPath, [entry, ...args])` 调 meegle.js —— 绕开 JDK argv 换行截断/引号不转义。
  非 Windows 保持直连 `node entry args...`。
- 纯函数拆出便于单测：`argvJson(List<String>)`、`buildCommand(entry, args, windows)`、
  `newProcessBuilder(entry, args)`、`commentAddArgs(ref, content)`。
- 强化评论契约（`AdHocService.storyCommentContract`）：明确「必须写清本轮完成的动作和校验情况
  （背景可一句带过）」，避免模型只写背景。

## Requirements
- R1 Windows 下 MeegleCli 所有子命令的 argv 经 JSON 环境变量 + node 启动器传递，换行/引号/反斜杠/`&|%` 原样到达。
- R2 【需求进展评论】多行块（背景+我做了什么+校验通过的办法）完整送达 meegle comment add，不再只剩第一行。
- R3 评论契约要求：有实质动作时评论块必须写清「我做了什么」「校验通过的办法」，背景可一句带过。
- R4 单测：argvJson 往返（含真换行/引号/反斜杠/`&|%`/中文，序列化结果不含真换行）；
  Windows 启动器实跑回合（用 echo 脚本验证收到的 argv 与入参逐字相等）；commentAddArgs 保真；
  既有 MeegleCliStoryTest 零回归。
- R5 提交并 push；干净 worktree 从 origin/master 打包、重启后端并冒烟。

## Acceptance Criteria
- [x] AC1 新单测全绿、既有 MeegleCliStoryTest/AdHocServiceTest 全绿（24 + 47 全绿）
- [x] AC2 全量 `mvn test` 仅剩既有 Windows 环保失败（GitPrServiceTest/WorkspaceGitServiceTest）
- [x] AC3 代码提交并 push 到 origin/master（889f171）
- [x] AC4 部署重启完成（PID 34992），/api/workflows 200，启动日志 0 ERROR

## 交付记录（2026-12-22，889f171）
- 根因实证：Java ProcessBuilder→node 的 argv 在真换行截断（探针复现：多行 --content 只剩第一行），
  story 评论因此只落了「- 背景」第一行；实例原始回复的 3 行块（背景/我做了什么/校验通过的办法）完整存在于 session jsonl。
- 修复：`MeegleCli` Windows 下改走 node 启动器，argv 序列化为 JSON 经 `MEEGLE_ARGS` 环境变量传入，
  spawnSync 调 meegle.js；非 Windows 保持不变。`commentAddArgs` 抽出纯函数。
- 契约强化：`AdHocService.storyCommentContract` 明确必须写清完成的动作和校验情况，背景可一句带过。
- 单测：`MeegleCliStoryTest` 新增 4 项（argvJson 往返/commentAddArgs/buildCommand/Windows 启动器实跑回合），
  实测 echo 脚本收到的多行+引号+反斜杠+`&|%` argv 与入参逐字相等。
- 部署：origin/master 889f171 干净 worktree `mvn -DskipTests package` → 替换 `D:\feishu-claude-data\run\app.jar`
  → 重启（PID 34992），15+ 实例 WS 连接、健康检查 200、启动 0 ERROR。
- 未向真实 story 实发测试评论（外部不可逆，由用户下次实际对话验收）。

## Out of Scope
- 不新增「解析/Wiki 编译等流水线动作」自动发评论（本次先修复已有对话动作评论只送第一行的缺陷；
  用户若需要流水线动作评论再单独加）。
- 不向真实 story 实发验证评论（外部不可逆，留给用户实际使用验收）。