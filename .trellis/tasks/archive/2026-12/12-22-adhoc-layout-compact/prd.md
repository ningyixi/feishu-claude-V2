# 临时需求页面布局优化：收起任务目录、去掉左侧留白、放大对话区

## Goal
用户原话：「优化一下"临时需求"的前端布局，左边不要留白太多，可以设计一下那个目录不要一直显示占用真正干活的空间，然后右边的对话这些信息就能看的面积更大了」。

现状根因（1920/2560 实测）：
- `.main` 全局 `max-width: 1500px; margin: 0 auto`，2560 宽屏时侧边栏与内容之间出现 418px 空白（1920 时 98px）。
- 左侧「任务（N）」目录列常驻（`minmax(235px, 26%)`，1920 时 361px），干活时也一直占 26% 宽度。
- 对话框正文区 `maxHeight: 360`（内联样式），长回复只能看到很小一块。

## 设计决定
- **全宽左对齐**：AdHoc 根节点加 `adhoc-page`；`.main:has(.adhoc-page)` 取消 `max-width`，padding 收窄为 `14px 20px 24px`（移动端 12px），内容紧贴侧边栏、右侧铺满。
- **任务目录不常驻**：
  - 选中任务（干活中）或新建表单时，左列不渲染；工具栏出现「📁 任务目录（N）」按钮。
  - 点击按钮打开左侧滑出的原生 dialog 抽屉（复用 `Surface kind="drawer"` + `className` 扩展，`task-dir-surface` 改为靠左、宽 `min(360px,92vw)`），列出全部任务；点击任务项 = 切换任务并关闭抽屉；删除仍走 `useConfirm()`；Esc/点遮罩/× 关闭，焦点归还触发按钮。
  - 未选中任务（空闲页）时目录仍内联展示（左列收窄到 `minmax(260px,340px)`），点一下即可进入任务，无需多开一次抽屉。
  - 任务列表拉取/轮询/删除状态上提到 `AdHoc`，一份轮询同时供工具栏计数与目录渲染。
- **对话区更大**：
  - 详情页占满全宽（不再被 26% 目录挤占）。
  - 对话框正文 `.adhoc-chat-body` 最大高度由 360px 提升到 `min(58vh, 720px)`，气泡/输入/键位行为不变。
- **顺带修复**：`SpaForwardController` 补上 `/ad-hoc`（以及 `/kb-catalogs`、`/router`、`/eval-loop`、`/quick-probe`），否则 8080 直接打开或刷新临时需求页是 404。

## Requirements
- R1 工具栏：标题 + 「任务目录（N）」按钮（仅任务详情视图显示）+ 新建任务；`.task-toolbar` 下间距收紧。
- R2 任务抽屉使用 `Surface kind="drawer"`，左侧滑入；`Surface` 增加可选 `className` 透传到 dialog。
- R3 点击任务项切换 `?task=id` 路由并关闭抽屉；删除当前选中任务后回到空闲页；其余删除/确认/轮询语义不变。
- R4 空闲页：目录内联 + 原空闲引导；新建页：表单舒适宽度（≤860px）。
- R5 对话框：`ChatPanel` 正文用 `.adhoc-chat-body` 类，高度 `max-height: min(58vh, 720px)`；原有 `data-chat-body`、`data-chat-input`、`data-msg-id`、拖选/轮询/发送逻辑不变。
- R6 保留 `.task-index`、`.task-row`、`.task-row-name`、`.task-remove` 类名与现有 Playwright 用例依赖的选择器。
- R7 后端 `SpaForwardController` 增加缺失前端路由。

## Acceptance Criteria
- [x] AC1 1920/2560 宽度下 `.main` 左缘紧贴侧边栏（无居中留白），`.main` computed max-width 为 none。
- [x] AC2 打开 `?task=14`：页面无左侧常驻任务目录；工具栏显示「任务目录（6）」；点击后抽屉出现 6 个任务；点击另一任务 URL 切换且抽屉关闭；Esc 关闭。
- [x] AC3 空闲态 `/ad-hoc`：任务列表内联可见，可点击进入任务。
- [x] AC4 对话框正文 computed max-height ≥ 600px @1080 高视口（或 min(58vh,720px)），对话区域宽度占满右侧。
- [x] AC5 新增 Playwright 用例 `frontend/tests/adhoc-layout.spec.js` 覆盖 AC1-AC4；既有 adhoc 相关 spec 全绿。
- [x] AC6 `npm run build` 成功并更新 `src/main/resources/static`；重启后端后 `GET /ad-hoc` 返回 200（forward index.html）。

## Out of Scope
- 其它页面的 `.main` 宽度/留白；临时需求业务流程与后端接口改造；对话流虚拟化。

## Technical Notes
- 抽屉复用 `Surface`（原生 `showModal()`，焦点圈定/遮罩/Esc/焦点归还由既有机制提供）；`Surface` 新增可选 `className` 只拼接在 dialog 类名上，不改变既有调用。
- CSS 文件：`frontend/src/pages/TaskPages.css`（页面级、抽屉皮肤、响应式），`ProductUI.css` 保持不动。
- 新增 Playwright 用例 mock `/api/ad-hoc-tasks` 系列，和现有 adhoc-* spec 一致。

## 交付记录（2026-12-22，019481c）
- 改动：AdHoc.jsx（全宽根容器、任务目录抽屉/空闲内联、任务列表状态上提、ChatPanel 正文类）、
  TaskPages.css（全宽 `.main:has(> .adhoc-page)`、左侧抽屉皮肤、`.adhoc-chat-body` 高度、响应式）、
  FloatingUI.jsx（Surface 可选 className 透传）、SpaForwardController.java（补 /ad-hoc 等前端路由）、
  static 构建产物、新增 `frontend/tests/adhoc-layout.spec.js`。
- 验证：adhoc-layout 4 用例在 vite dev 与部署后 8080（`UI_BASE_URL=http://localhost:8080`）各全绿；
  既有 adhoc-chat-select/adhoc-kb-delete/adhoc-manual-stages/adhoc-site-crawl/composer-keys/
  instance-directory/floating-ui 共 49 用例全绿。1920 实测 `.main` 左缘=侧栏右缘 224px（原 322px）、
  详情宽 1656px，对话框正文 1614×626（原 965×360）；2560 无 418px 左侧留白；390 无横向溢出。
- 部署：clean worktree 打包 app.jar → 重启后端 PID 53864；`/api/workflows` 200、`/ad-hoc?task=14` 200、
  17 个飞书 WS 已连接、0 ERROR。
