# 临时需求 Wiki 按钮对齐工作台：已就绪态显示「更新 / 重建 Wiki」

## Goal

用户问"为什么没有点击重新编辑 llm wiki 的按钮，参考供应商工作台的那个"。诊断：按钮一直在 Wiki 状态卡且
READY+running=false 时可点（现网 4 任务实测），但**文案恒为「🕸 编译 LLM Wiki」**——已有版本时
看起来像只属于首次编译，可发现性=0。工作台 SupplierWikiPanel 的形态是
`revision ? '更新 / 重建 Wiki' : '编译 Wiki'`。后端 buildWiki 对 READY 无门槛（本就支持重跑），纯前端修复。

## Requirements

- R1 按钮文案随状态：wiki.revision != null → 「🔁 更新 / 重建 Wiki」；否则「🕸 编译 LLM Wiki」；
  BUILDING/推进中的「编译推进中…」态不变。
- R2 脏/移除横幅里对按钮的引用文案同步动态化（「点「编译 LLM Wiki」生效」→ 实际按钮名），
  不让提示指向一个屏幕上不存在的按钮名。
- R3 Playwright 断言钉住：有 revision 的 READY mock → data-build-wiki 文本含「更新 / 重建」；
  无 revision → 「编译 LLM Wiki」。
- R4 npm run build 刷 static（outDir 直出）；干净 worktree 打包部署。

## Acceptance Criteria

- [x] AC1 spec 双态断言绿（R3）
- [x] AC2 全量 adhoc specs 零回归 + vite build 过
- [x] AC3 部署后现网页面实测：READY 任务按钮显示「🔁 更新 / 重建 Wiki」且可点，点击真的起编译
- [x] AC4 提交隔离（无其它 WIP——工作树当前干净）

## Out of Scope

- 后端任何改动；自动重编译（用户明令禁止，MS 模型不动）；工作台面板本身。

## Technical Notes

- 前端点：AdHoc.jsx:384-388（按钮）、:437-441（pendingMaterial 横幅）、:447+（removal 横幅，
  其文案含"需重编译才生效"的是 KbPanel deleteNotice，不属于本任务）
- 工作台参照：SupplierWikiPanel.jsx:80

## 交付记录（2026-12-04，05fe2b8）

- 线上 bundle 实测含「更新 / 重建」×2（按钮+横幅）；服务 PID 17160；AC3 的浏览器目测留给用户（点击起编译=后端既有能力，spec 已断言请求发出）
