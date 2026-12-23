# 供应商实测节点重跑保留已采集证据

## 背景（2026-12-24 现场，job 200「接入 DCHongboAPI」）

用户在 n4「让实例写供应商代码」点「用公司 skill 生成提示词」持续被拦：

> 请先完成带真实 Postman 工具证据（MCP 或 CLI）的实测节点

但 n2「接口实测 → 响应示例存档」确实做过真实 Postman CLI 实测：

- 23:28–23:50（`answerNode` 卡点续跑）实例用 `postman collection run` 跑了 P1/P2/Q1/Q1B/A1/O1/O2/O4/E* 等请求，工具返回里带完整 `SUPPLIER_EVIDENCE:{request,response}`；23:50 节点产 26182 字。
- 00:04、00:21 用户在前端用「🔄 带指示重跑」两次调用 `runNode`，让实例整理待供应商确认问题清单；00:06 产 26248 字、00:23 产 9490 字。
- 00:26:58 用户确认完成时日志为「节点按用户确认强制完成（跳过写代码门禁）」，n2 变 DONE、artifact 9490 字，但 `tool_evidence` 长度为 0。

## 根因

1. `SupplierJobService.runNode()` 每次派发（含带指示重跑）都会先执行 `n.setToolEvidence("")`（`SupplierJobService.java:677`），把 n2 之前已经采集到的真实 Postman 证据整体清空。
2. 00:04 / 00:21 两次重跑没有再产生合规证据：00:04 的 Postman 输出经 `grep EXTRACT/TIMING` 过滤，00:21 经 `grep -oE "status=..."` 只剩一行 `status=CANCELING payStatus=1`，均不满足 `SupplierProbeEvidence.hasHttpRequest && hasHttpResponse` 的采集条件。
3. 00:26 完成 n2 走 force 通道后节点为 DONE 但证据为空；`SupplierJobService.codegenPrompt()` 的实测门禁（`:1094-1095`）只认 `isProbeNode && DONE && !toolEvidence.isBlank()`，于是 n4 生成提示词被拦。

## 修复

- `runNode` 不再清空节点已有的 `toolEvidence`；重跑期间新采集的实测事件继续由 `progressListener.onToolEnd` 追加（1,000,000 字符上限已有）。
- 带指示重跑时，若节点已有非空 artifact，在派发 prompt 中显式携带「现有工件」作为修改基础，要求实例按补充/纠正指示在现有内容上覆盖修改、保留未要求改动的有效内容，而不是从零重写。
- 保留现有严格门禁：没有真实采集到合规 Postman 证据的实测节点仍不能正常完成，也不能生成开发提示词。

## 已恢复现场数据（用户明确要求）

- 用户要求恢复 job 200 n2 之前被误删的证据，以便直接点 n4「用公司 skill 生成提示词」。
- 从实例 116 会话 `51d96bf4-5f83-466e-820e-72c6ebacd072` 23:28–23:50（UTC 15:28–15:50）真实 `postman collection run` 工具事件中，按 `progressListener.onToolEnd` 同一判据重放出 7 条合规证据（P1/Q1/A1/O1/O2+O3/E2 等价采样/O4+E7，共 43,397 字符），写入 MySQL `supplier_job_node.id=224`（job 200 n2）的 `tool_evidence`。
- 修改前备份：`D:/feishu-claude-data/tmp/job200-n2-backup-before-evidence-restore.json`；恢复内容：`D:/feishu-claude-data/tmp/job200-n2-evidence-reconstructed.txt`。
- 验证：`GET /api/supplier-jobs/200` 显示 n2 `toolEvidence` 43,397 字符；`GET /api/supplier-jobs/200/codegen-prompt` 返回 200 并产出 5,356 字符提示词（门禁已放行）。

## 验收标准

- AC1 回归测试：节点已有 toolEvidence 时再次 `runNode`（带指示重跑），完成后旧证据仍在，节点状态/新产物正常回写；修复前该测试失败，修复后通过。
- AC2 目标测试通过：`SupplierWorkflowGateTest`、`SupplierSharedSessionTest`、`SupplierStreamEvidenceTest`、`SupplierNodeReleaseTest`。
- AC3 带指示重跑测试：节点已有 artifact 时再次 `runNode`，派发给实例的消息同时包含现有工件正文与本次补充/纠正指示；首次执行（artifact 为空）不注入该段。
- AC4 `SupplierJobService` 不改门禁文案与 force 语义，不影响其他节点类型。
- AC5 按用户要求暂不重启运行中的后端（当前有用户在用），修复提交推送后待通知再部署。

## 不做

- 不自动触发实例 live Postman 请求（会真实调用供应商接口）。
- 不改 `QuickProbeService` 与前端 UI；不改既有证据采集规则；不恢复被覆盖的旧 artifact（当前 9490 字报告保留；如需 23:50 版 26182 字报告另行处理）。