# 新增 Loop 可视化白板：实例 · 知识库 · Skill 流动拓扑

## Goal
用户原话：「在这个系统左边再加多一个功能模块，"Loop"……可视化的前端，一个个节点，节点有线连通。节点是长方形，连通的线应该是流动的，有从源节点到目的节点流动的样式……首先是一个大散盘/大白板，有很多的实例，实例有线连到它的知识库，有另一根线连到他的维护的 skill（即知识库、skill 这个也是分别是其他种类的节点）」。

## 设计决定
- **新模块**：侧边栏「工作区」新增第一项 `Loop`（路径 `/loop`），新图标 `loop`；`SpaForwardController` 补 `/loop` 以便刷新/直达。
- **数据来自 DB 真实关系**（新增只读接口 `GET /api/loop/graph`，服务端派生，零新表、零写路径）：
  - 节点 `instance`：全部 `bot_instance`（id/name/enabled/claudeModel/工作目录；不输出 secret/openId）。
  - 节点 `kb`：`KbCatalogService.list()` 的全部知识库（kbCode/title/kind/status/pageCount/builderInstanceId）。
  - 节点 `skill`：`skill_hook` 按规范化 `skillDir` 聚合去重（label=目录名，meta 含维护/监控实例、Hook 列表、是否启用）。
  - 边（源 → 目的，带 relation 说明）：
    - `instance → kb`：`wikiCodes` 绑定（绑定知识库）、`supplier_job` 执行实例（供应商任务）、`ad_hoc_task` 执行实例（临时需求）、Wiki 最新版本 `builderInstanceId`（编译 Wiki）；同一 (实例, 知识库) 合并成一条边、关系用「·」连接，优先级 绑定 > 供应商任务 > 临时需求 > 编译 Wiki。KB 或实例不存在时丢弃该边。
    - `instance → skill`：`skill_hook.maintainerInstanceId`（维护）+ `instanceIds`（监控）；同一 (实例, skill) 合并，角色为「维护 · 监控」等。禁用 Hook 也保留但边标记 `enabled=false`。
- **前端白板（Loop.jsx + Loop.css）**：
  - 铺满视口的大白板，点阵底纹；全宽页面（`.main:has(> .loop-page)` 去 max-width/限高，沿用 emp-detail 模式）。
  - 节点为带圆角的长方形卡片：类型色条 + 图标 + 名称 + 副标题 + 类型标签；按类型分列散布（Skill 左 / 实例中 / 知识库右），确定性伪随机抖动形成「大散盘」，支持拖拽单个节点（位置存 localStorage，可「重置布局」）。
  - 连线 SVG 贝塞尔曲线 + 目标端箭头；流动样式 = 虚线 `stroke-dashoffset` 动画 + 箭头，方向恒为源→目的（实例→知识库 青色、实例→Skill 紫色）；`prefers-reduced-motion` 下停用动画。
  - 交互：滚轮缩放（以指针为中心）、空白拖拽平移、缩放按钮 + 「适应画布」；点击节点高亮其关联边/邻居并打开右侧详情卡（属性、关联节点列表可点、跳转对应功能页）；点击空白取消选中；搜索框高亮匹配节点并压暗其它；图例可切换三类节点显隐（隐去节点同时隐去其边）；刷新按钮重拉 `/api/loop/graph`。
  - 加载/失败/空数据三态如实展示，失败可重试；深色主题使用 `data-theme='dark'` 变量覆盖；390 宽无横向溢出。

## Requirements
- R1 导航：`Loop` 项 + `/loop` 路由；页面标题「Loop」。
- R2 后端 `GET /api/loop/graph` → `{ nodes: [...], edges: [...] }`，纯派生函数 `LoopGraphService.build(...)` 可离线单测。
- R3 节点长方形、按类型着色；边为流动虚线 + 箭头，源→目的方向明确。
- R4 画布缩放/平移/节点拖拽/适应画布/重置布局可用；选择节点显示详情与关联跳转。
- R5 搜索、类型图例切换、刷新、三态与深色主题/移动端适配。
- R6 单测：`LoopGraphServiceTest` 覆盖合并/优先级/缺失过滤/skill 聚合/角色合并；Playwright `loop.spec.js` 覆盖渲染、流动动画、交互、移动端。

## Acceptance Criteria
- [x] AC1 `/api/loop/graph` 在真实 MySQL 数据下返回全部实例/知识库/Skill 节点及上述边；无 secret 字段。
- [x] AC2 左侧导航出现 Loop，进入 `/loop` 渲染白板：节点 `[data-loop-node]` 为长方形卡片，三类节点样式区分。
- [x] AC3 边渲染为曲线且带流动动画（computed animation 生效）与目标箭头；方向从源到目的（data-source/data-target 与 path 起终点一致）。
- [x] AC4 点击实例节点：高亮关联网，右侧详情列出其知识库与 skill 并可点选；关联跳转链接可达对应页面。
- [x] AC5 拖拽节点改变位置；滚轮/按钮缩放与空白拖拽平移生效；「适应画布」「重置布局」可用。
- [x] AC6 搜索/类型切换/刷新/失败重试正常；390 宽无横向溢出；深色主题可读。
- [x] AC7 Java 单测与 Playwright `loop.spec.js` 全绿；既有前端用例不回归；构建静态资源并重启后端验证 `/loop` 200。

## Out of Scope
- 节点/边的新增编辑（只读派生视图）；拖拽位置服务端持久化；员工、任务等更多实体节点（预留后续扩展）；实时 WebSocket 推送。

## Technical Notes
- 后端：`LoopGraphService`（注入 BotInstanceRepository、KbCatalogService、SupplierJobRepository、AdHocTaskRepository、SkillHookRepository）+ `LoopGraphController`（`/api/loop/graph`）。
- 前端：`frontend/src/pages/Loop.jsx`、`Loop.css`；`App.jsx` 导航/路由；`Icon.jsx` 新增 `loop`。
- 测试：`src/test/java/.../LoopGraphServiceTest.java`、`frontend/tests/loop.spec.js`。

## 交付记录（2026-12-22，095a8d2）
- 后端：`LoopGraphService`（纯派生 build + 5 表实时聚合；Skill 同名不同目录用父目录消歧）+ `LoopGraphController`（GET /api/loop/graph）；`SpaForwardController` 补 `/loop`。
- 前端：`Loop.jsx` + `Loop.css`（全宽大画布、散盘布局、长方形节点、SVG 贝塞尔流动虚线 + 目标箭头、拖拽/缩放/平移/适应/重置、选中高亮与详情、搜索、图例显隐、刷新/重试三态、深色/390 适配）；`App.jsx` 工作区导航第一项 Loop；`Icon.jsx` 新增 loop 图标。
- 验证：
  - `LoopGraphServiceTest` 4 用例全绿（合并优先级、Skill 聚合与角色合并、过滤缺失、同名消歧、不泄露 secret/openId）。
  - `loop.spec.js` 5 用例在 vite dev 与部署后 8080（UI_BASE_URL）各全绿；既有 floating-ui/kb-catalog/router/instance-directory/adhoc-layout 29 用例回归绿（floating-ui 导航链接数随新增 Loop 更新为 11）。
  - 真实数据 `/api/loop/graph`：21 实例 / 23 知识库 / 5 Skill / 36 连线；实测 8080 `/loop` 渲染 49 节点 36 边、流动动画 running、选中 instance:114 显示关联 3 个维护 Skill、0 pageerror。
- 部署：clean worktree 打包 app.jar → 重启后端 PID 33844；`/api/workflows` 200、`/loop` 200、`/api/loop/graph` 200；18 个飞书 WS 已连接、日志 0 ERROR。
