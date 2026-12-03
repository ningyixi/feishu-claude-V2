# 临时需求KB新增「需求文档」来源：lark-cli 读取飞书文档入库

## Goal

补充知识库材料时，用户贴一个 https 飞书需求文档链接（docx/wiki），后端用本机
`lark-cli docs +fetch` 以**用户身份**读取正文转 markdown 入库；lark-cli 未登录时
条目停在失败态并给出登录指引（卡点），登录完成后点「重新解析」即可带回。

## What I already know（本会话实测）

- CLI 能力：`lark-cli docs +fetch --doc <URL> --as user --doc-format markdown`
  对 `didatravel.feishu.cn` 的 docx 与 wiki 链接均实测返回 `data.document.content`（含
  `<title>` 行的 markdown）。URL 直接传，CLI 自己解析 wiki→obj_token。
- 登录态：本机 lark-cli user 身份=宁亦锡，`auth status` 的
  `identities.user.status ∈ {ready, needs_refresh(自动刷), 未登录}`；未登录时 CLI 返回
  `{"ok":false,"error":{"type":"authentication","subtype":"token_missing","message":"need_user_authorization ..."}}`。
- 仓库惯例：`DocParser.detectSourceType` 是三入口唯一权威判定（O3）；外部 CLI 调用先例
  = ProcessBuilder 参数数组 + `BlockingIoThreads` 读流 + `killDescendants` 超时兜底
  （GitPrService/EvalRunner 形态，禁止 cmd /c 字符串拼接）。
- 前端：AdHoc.jsx「继续补充材料」面板已有文档来源/聊天/笔记入口；条目类型自动判定是既有
  文案承诺（"类型自动判定"）。

## Requirements

- **R1 类型判定**：`detectSourceType` 新增规则——http(s) 且 host 匹配
  `(^|\.)feishu\.cn$` 或 `(^|\.)larksuite\.com$` → `"feishu_doc"`（先于泛 url 判定）。
  `PARSABLE_TYPES` 加入 feishu_doc → 点解析/重解析/三入口白名单自动同源生效。
- **R2 读取原语**：`DocParser.fetchFeishuDocToMarkdown(url)`：ProcessBuilder
  `[lark-cli, docs, +fetch, --doc, url, --as, user, --doc-format, markdown]`（参数数组防注入），
  超时 120s 后 killDescendants+destroyForcibly；stdout JSON：`ok=true` →
  `data.document.content` → 走既有 chunk/header 管线入库（来源头标注"飞书文档"）；
  提取纯函数 `classifyLarkFetch(json)` 返回 {OK,content} | {NEED_LOGIN,原文摘要} | {FAILED,摘要}
  ——`error.type=="authentication"` → NEED_LOGIN，卡点文案=
  「⏸ lark-cli 用户身份未登录/已过期：在服务器执行 `lark-cli auth login` 完成授权后点重新解析」。
- **R3 接线**：AdHocService 与 SupplierKbService 解析流水线在 url/pdf… 分支处新增
  feishu_doc → R2（与既有单页解析同结构：成功 DONE / 失败 FAILED+error）。
- **R4 前端「需求文档」显式入口**：AdHoc.jsx 补充材料面板新增「需求文档（飞书链接）」
  单行输入，提交走 append-sources 既有接口（后端 R1 自动识别类型）；文档来源 textarea
  里直接贴飞书链接同样生效（同一判定，双入口）。KB 条目行显示类型徽标 feishu_doc=「需求文档」。
- **R5 权限/不存在等其它失败**：非认证类 error → FAILED+CLI 错误摘要（可读、可重解析），
  不许把鉴权失败和文档没权限混成一个文案。

## Acceptance Criteria

- [x] AC1 detectSourceType 单测：feishu.cn/wiki、x.larksuite.com → feishu_doc；
      普通 https → url；feishu 域名后缀伪装（evil.com/?x=feishu.cn、feishu.cn.evil.com）不入坑
- [x] AC2 classifyLarkFetch 单测：成功样本（本会话实测 JSON 形态）/token_missing 样本/
      其它 error 样本三分支
- [x] AC3 fetchFeishuDocToMarkdown 结构测试：非 URL 拒绝、ProcessBuilder 参数数组断言
      （防 shell 拼接），超时杀树路径有码可循（不强制计时测试）
- [x] AC4 前端构建通过 + adhoc 相关 Playwright/既有测试零回归
- [x] AC5 现网人工验证（会话内）：真实 wiki 链接走 UI 登记→解析→DONE→md 落盘含正文；
      伪造失效场景（临时改 PATH 令 lark-cli 不可达不算，用文档无权限链接）验证 FAILED 文案
- [x] AC6 提交隔离（无 11-24 WIP 混入）、干净 worktree 打包部署（11-27 spec 新规）

## Definition of Done

* 单测全绿 + 现网冒烟记录写入 journal
* 卡点文案含可直接复制的登录命令
* commit + push + 部署 + L 用户实测

## Out of Scope

- sheets/bitable/minutes 链接：明确 FAILED 提示"暂只支持 docx/wiki 文档"（R5 摘要已覆盖）
- 文档更新自动重同步（首次入库 + 手动重解析足够）
- bot 身份读取（用户身份即小明权限，语义最贴"我能看到的都能入库"）
- 登录流程自动化（后端不代跳 OAuth device flow，只卡点指路）

## Technical Notes

- lark-cli 路径：`C:\Users\yixi.ning\AppData\Roaming\npm\lark-cli`（.cmd 解析复用
  TerminalSession.resolveCommand 同思路或 PATH 直调 lark-cli.cmd）
- Windows 下 npm 全局 CLI 是 .cmd 壳，ProcessBuilder 需 `cmd.exe /c lark-cli.cmd ...`
  （参数仍以数组传递，不经 shell 二次解析用户输入）——实现时实测为准
- 输出编码：CLI stdout UTF-8；读流线程=BlockingIoThreads（12-01 教训自食其果第 0 次）

## 现网冒烟记录（2026-12-02 部署后，smoke-feishu-1202 任务，验毕已删）

- 真 wiki 链接 → STAGED(feishu_doc) → **DONE**，标题自动替换「YoyoOversea 三方文档」，
  产物 `adhoc-11/345-YoyoOversea_三方文档.md` 含来源头+全正文
- 假 docx 链接 → **FAILED**，初版文案"lark-cli 无任何输出"暴露错误 JSON 走 stderr——
  修复 `764cc59` 后文案=`lark-cli 读取失败: api Invalid document_id or document not found…`
  （R5：鉴权卡点/无权限/其它错误三分文案各就各位）
- NEED_LOGIN 现网未演（需真登出），以 12-01 token_missing 实测原文做逐字夹具单测覆盖
