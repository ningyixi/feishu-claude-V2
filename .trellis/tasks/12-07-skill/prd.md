# Skill 维护列表顶部新增模糊搜索框

## Goal
用户：「Skill维护功能里新建的东西越来越多，在上面新增一个搜索框，能模糊查询」。
页面=frontend/src/pages/Hooks.jsx（/api/hooks 列表，卡片含 name/intent/skillDir/
实例名/创建人/cron）。列表本地渲染，纯前端过滤即可，零后端改动。

## Requirements
- R1 页头操作区加搜索输入框（🔍，placeholder 说明可搜字段），state query。
- R2 过滤=大小写不敏感子串；按空白分词，多词 AND；haystack=name+intent+skillDir+
  instName(每个instanceIds)+creatorEmployeeName+cronExpr+triggerType 中文标签。
- R3 过滤后计数徽标"命中 N / 共 M"；非空时给一键清空✕；无命中显示"无匹配 Hook"空态
  （区别于真正零 Hook 的空态，不误导去新建）。
- R4 搜索只影响列表展示：新建/编辑/启停/删除/记录弹窗行为逐字不变；30s 轮询刷新
  不重置输入框与焦点。
- R5 Playwright 新增 tests/hooks-search.spec.js：route mock /api/hooks 三条不同字段
  的 Hook → 按名字片段命中/按 skillDir 命中/按中文词命中/大小写不敏感/多词AND/
  无命中空态/清空恢复，全程零后端零网络。

## Acceptance Criteria
- [x] AC1 spec 全绿（R5 场景）且既有 specs 零回归
- [x] AC2 vite build 过，static 刷新提交
- [x] AC3 提交隔离、推送；部署顺延（用户服务使用中，重启需其点头）

## Out of Scope
- 后端搜索参数、分页、拼音模糊、跨页面全局搜索。

## Technical Notes
- 纯函数 matchesQuery(hay, terms) 可抽 module 内导出供测试（Playwright 走 DOM 层即可，不强求）
- Hook 列表字段名以 load() 后 setHooks 的原样对象为准
