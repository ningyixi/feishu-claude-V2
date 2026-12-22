# Loop 连线方向调整：知识库 → 实例 → Skill

## Goal
用户原话：「再优化一下，知识库应该是指向实例，然后实例是指向skill」。

现状：实例 → 知识库、实例 → Skill 两条边都从实例出发。改为数据流方向：**知识库 → 实例 → Skill**（知识库指向绑定/任务/编译它的实例；实例指向其维护/监控的 Skill）。流动虚线动画与箭头随边方向自动反转。

## 设计
- 后端 `LoopGraphService`：知识库边的 source/target 改为 `kb:<kbCode>` → `instance:<id>`（关系 label、合并规则、去重不变）；Skill 边保持 `instance:<id>` → `skill:<dir>`。
- 前端 `Loop.jsx`：散盘布局镜像为 **知识库在左 · 实例居中 · Skill 在右**，让两段流向统一自左向右；图例与类型提示同步改成「知识库 → 实例」「实例 → Skill」。详情卡按边方向自动显示「流向 / 来源」（无需改逻辑）。
- 测试同步：`LoopGraphServiceTest` 更新边方向断言；`loop.spec.js` 断言 kb 边 source 为 kb、target 为 instance，skill 边 source 为 instance、target 为 skill，两条流均从左向右；详情关联文案改为知识库→实例为「流向」、实例侧为「来源」。

## Acceptance Criteria
- [x] AC1 `/api/loop/graph` 中 kb 边 `source=kb:*`、`target=instance:*`；skill 边不变 `instance:* → skill:*`。
- [x] AC2 白板布局知识库左、实例中、Skill 右；流动动画与箭头方向为 知识库 → 实例 → Skill。
- [x] AC3 详情卡方向文案：选中知识库显示流向实例；选中实例显示知识库为来源、Skill 为流向。
- [x] AC4 Java 单测 + Playwright loop.spec 全绿；构建静态并重启后端，8080 实测 `/loop` 渲染新方向。

## 交付记录（2026-12-22，e68d707）
- 改动：`LoopGraphService` 知识库边翻转为 `kb:* → instance:*`；`Loop.jsx` 散盘列镜像为 知识库左 / 实例中 / Skill 右，图例与类型提示改为「知识库 → 实例」「实例 → Skill」；Java 单测与 `loop.spec.js` 同步断言方向。
- 验证：`LoopGraphServiceTest` 全绿；`loop.spec.js` 5 用例在 dev 与部署后 8080 均全绿；真实 `/api/loop/graph` 20 条知识库边全部 kb→instance、16 条 Skill 边全部 instance→skill；8080 实测 legend/流向/动画正常、0 pageerror。
- 部署：clean worktree 打包 app.jar → 重启后端 PID 24264；`/api/workflows` 200、`/loop` 200；18 个飞书 WS 已连接、日志 0 ERROR。
