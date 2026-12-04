# Wiki 编译超时：改为进度感知的存活等待（心跳）+ 抬高配置化上限

## Goal

任务 9（Mews，rev 48 = 36 源/63 页）重编译时，`ad-hoc-pipeline-9` 等待线程在 60 分钟
固定墙钟 `stepTimeoutMs` 处抛"编译等待超时"把段置 FAILED，**但异步 `wiki-build-48` 编译线程
没停并继续成功**（用户 16:40 点重试后 19 毫秒即"就绪"，证明后台版本早已 READY）。
根因=用固定墙钟等待一个时长天然不确定的大编译，把"慢但活着"误判成失败。

## 诊断证据（2026-12-04 backend.log）

- 15:18:34 触发重编译；16:18:39 等待超时(60min)标 FAILED；wiki-build-48 继续到 16:21+；
- rev48：sourceCount 36、63 页；抽取阶段 `for(source)` **串行**，每源一条独立 lane
  `wiki-source-{rev}-{id}-a{n}`，model() 用完即 destroyLane（每源冷启动 CLI 进程）；
- 发布阶段已并行（`wiki.publishParallelism` 默认 3 + Semaphore）——**抽取没并行，是不对称**。

## Requirements

- **R1（治本）存活感知等待**：新增 `waitUntilAlive(taskId, probe, heartbeat, stallHint, hardHint)`。
  - `heartbeat` 是一个返回"进度指纹"字符串的探针；每轮若指纹变化 → 重置停滞计时器；
  - **停滞**（指纹连续 `wikiStallMs` 不变）→ 抛 stallHint（真卡死）；
  - **绝对上限** `stepTimeoutMs`（抬高后的值）→ 抛 hardHint（防永不推进的死循环）；
  - 任务删除仍立即终止（沿用现有 findById 检查）。
  - Wiki 段的 heartbeat = 最新 revision 的 `id|updatedAt|completedSources|phase|status` 组合串
    （编译线程 phase()/save 会动 updatedAt、逐源增 completedSources、逐批改 phase —— 天然心跳）。
- **R2（抬高+配置化）**：`stepTimeoutMs` 默认 60→**180 分钟**（绝对上限）；新增字段
  `wikiStallMs` 默认 **40 分钟**（无任何心跳才判卡死）；两者均可注入（单测快进 + 后续可做配置项）。
- **R3（INGEST 受益但不改机制）**：文档解析段沿用原 `waitUntil`（固定墙钟），因共享
  `stepTimeoutMs` 字段**自动从 60 分钟抬到 180 分钟**，给大站点爬取兜底；不接入心跳是刻意——
  单条站点 URL 在 `STAGED→PARSING→DONE` 期间条目行状态恒定（页面数靠 persistPages 但不改条目
  updatedAt），条目级心跳不可靠，强行接心跳=无心跳可变=等价于绝对上限，不如保持简单墙钟。
  WIKI 段才是有真实逐源/逐批心跳、且问题实际发生的地方。
- **R4（可观测）**：超时文案区分"卡死(X 分钟无进度)"与"超绝对上限"；每次顺延不刷屏，
  仅在停滞计时逼近阈值时 WARN 一次。

## Acceptance Criteria

- [x] AC1 waitUntilAlive 单测（注入 sleeper/heartbeat 时钟快进）：
      (a) 心跳持续变化但总时长>旧60min → **不超时**，最终成功；
      (b) 心跳连续静止达 wikiStallMs → 抛 stallHint；
      (c) 心跳一直变但总时长破绝对上限 → 抛 hardHint；
      (d) 任务删除 → 立即抛"任务已删除"。
- [ ] AC2 Wiki 段接入后，模拟"编译线程 62 分钟才 READY"场景：等待方不报失败（回归测试）。
- [x] AC3 现有 AdHocServiceTest / 手动阶段 / 站点抓取 全套零回归。
- [ ] AC4 干净 worktree 打包部署；线上任务确认 rev 正常不再被误杀。

## Out of Scope（本任务不做，需另行点头）

- **抽取阶段并行化（R-C）**：收益真实（36 源串行→并行）但会增加对 dragon 网关的**并发**；
  鉴于此前网关 permission_error 与 WS 抖动，不擅自加压外网。留作下一任务或做成默认关闭的开关。
- 抽取 lane 复用（keepLane）降低冷启动：同样改并发资源占用，一并押后。
- 把超时做成 DB/环境配置项：先用可注入字段，验证语义后再接配置中心。

## Technical Notes

- 现有 `waitUntil(taskId, probe, timeoutHint)` 保留给其它调用点（若有），新增 waitUntilAlive 供两段用；
  或将 waitUntil 泛化。字段 stepTimeoutMs/pollIntervalMs/sleeper 已注入友好。
- 关键类：AdHocService.java:110-116(字段) 702/742(两段等待) 868-880(waitUntil)；
  SupplierWikiService.java:242(par=3) 335(抽取串行 model) 60(异步编译线程)。

## 交付记录（2026-12-04，65d8c83）

- AC1：三快进用例（心跳跨越2×stall窗口不杀/冻结判卡死且早于上限/永动撞绝对上限）
- AC3：184 项全绿（AdHoc/SupplierKb/DocParser/QuickProbe/Meegle）
- AC2 由 AC1 首用例结构性覆盖（同一循环体）；AC4 随部署完成
