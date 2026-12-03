# 终端会话IO线程模型修复：虚拟线程钉死载体导致机器人全聋

## Goal

12-01 事故：飞书机器人收得到消息但永不回复。根因=长驻子进程管道读线程用虚拟线程，
JDK21 在 Windows 管道原生阻塞上**永久钉死 FJP 载体线程**：11 个常驻会话 ×
(reader + stderr) = 22 = 恰好在跑的载体数，虚拟调度器饿死，之后所有
`Thread.ofVirtual()` 派发的任务（msg-、card- 等）永不执行。线程转储铁证：22 个
ForkJoinPool-1-worker 全部停在 runContinuation 零 CPU（elapsed=自启动起全天数），
今天 msg-虚拟线程存在但**栈为空**（从未被调度）。

## Requirements

- **R1 唯一权威线程原语**：新增 `BlockingIoThreads.start(name, body)`——
  `Thread.ofPlatform().daemon(true).name(name).start(body)`。长驻阻塞 IO 一律走它，
  注释写明 JDK21 pinning 教训（12-01）。平台线程 daemon=true 必须显式（ofPlatform
  默认非守护，漏了会挡 JVM 退出——虚拟线程默认守护是个隐性福利，换模型不能丢）。
- **R2 五处长驻读线程切换**（全部现状为 ofVirtual 长驻阻塞读）：
  1. `TerminalSession:206` stderr-{key}
  2. `TerminalSession:207` reader-{key}（readerLoop 阻塞 readLine，:593）
  3. `TerminalWebSocketHandler:105` pty-reader-{wsId}
  4. `EmployeeService:1040` emp-shell-read
  5. `EvalRunner:306` eval-run-read；`GitPrService:305` 匿名 reader
  注释同步改写（TerminalSession:592"专用虚拟线程"论断作废，保留"每会话独占读流"本意）。
- **R3 短任务不动**：msg-/card-/e2e-/a2a-/ad-hoc 等虚拟线程保持——它们走
  HttpClient/OkHttp/Socket/JDBC（JDK21 虚拟兼容），且生命周期短。本任务只修
  "长驻 + 原生管道阻塞"这一类，不搞一刀切。
- **R4 回归测试**：BlockingIoThreadsTest 钉死——非虚拟、daemon、命名、即启；
  部署后现网验证：发条消息看"派发处理线程→开始处理"配对 + jstack 中 reader-/stderr-
  以平台线程出现、ForkJoinPool worker 不再零 CPU 挂死。

## Acceptance Criteria

- [ ] AC1 BlockingIoThreads 单测绿（isVirtual=false, isDaemon=true, name 生效）
- [ ] AC2 五个调用点全部改走 BlockingIoThreads，grep `ofVirtual` 不再出现在这 5 处
- [ ] AC3 TerminalSession/Session/Resume/Handoff 既有测试零回归
- [ ] AC4 部署后真实消息链路日志出现"开始处理"（此前该行为消失即事故签名）
- [ ] AC5 提交不混 11-24 WIP；干净 worktree 打包部署（11-27 spec 新规）

## Definition of Done

* 测试全绿 + 现网端到端验证记录
* 教训沉淀 spec（长驻阻塞 IO 禁用虚拟线程，JDK21 Windows）
* commit + push + 部署重启

## Out of Scope

- start() 里 synchronized+process.waitFor(1500) 的瞬时 pin（秒级自愈，非泄漏源）
- 会话泄漏治理（11 个孤儿常驻会话本身是否该回收，另议）
- 升级到 JDK24（pinning 大幅修复，但非本任务依赖）

## Technical Notes

- 转储证据：/tmp/vthreads.json（12-01 10:22，22 worker 全挂）
- 事故阈值算式：载体池≈核数16+补偿6=22；每会话吃2 → 11 会话即死
- 重启只能续命：会话按实例惰性创建，11 个实例一激活当天复发
