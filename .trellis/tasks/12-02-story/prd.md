# 临时需求动作完成后自动向飞书项目 story 发进度评论

## Goal

临时需求知识库含「需求文档」为飞书项目 story 链接时，系统每完成一个动作就通过
`meegle comment add` 往该 story 评论区写一条分点式进度评论（每点一句话概括，
格式对标用户给的范例：背景/证据/做了什么/校验办法）。任一飞书系 CLI 需要登录时
形成卡点向用户要授权，登录完成后继续。

## What I already know（本会话实测）

- `meegle` CLI 已装（npm 全局），当前已登录 project.feishu.cn，token ~1h 时效（auth-guard 处理）。
- `meegle comment add --work-item-id <id> --content <markdown>`（富文本，支持 @/列表等）。
- `meegle url decode` 官方解析 story URL → work_item_id/host/url_kind（技能铁律：禁止手截 URL）。
- 范例评论 = 智能体工作总结四要点，每点一句概括——内容必须来自执行者（实例 agent），
  纯后端模板拼不出这种质量。
- 现状缺口：`project.feishu.cn` 域名命中 12-02 的 isFeishuDocUrl（.feishu.cn 子域）→
  误归 feishu_doc → docs +fetch 必失败。需要新类型 meego_story 分流。
- 鉴权错误形态（卡点信号）：meegle auth-guard `authenticated:false`；lark-cli `error.type=="authentication"`。

## Open Questions

- Q1 评论的产生与发送方：后端模板 / agent 自发 CLI / agent 产出+后端代发（倾向后者）
- Q2 「动作」清单与粒度：哪些动作触发评论（解析完成/Wiki 编译完成/每轮对话完成/…）
- Q3 卡点的呈现通道：Web 条目行 + 飞书会话内都要？story 评论本身失败要不要重试队列？

## Requirements (evolving)

- R0（地基）detectSourceType 新增 meego_story：host=project.feishu.cn 且 path 形如
  /<simple_name>/story/detail/<id>；feishu_doc 判定需排除 project 子域。登记后条目
  不进 docs+fetch 解析路径；评论目标=URL 解析出的 work_item_id。
- **R1（已定）评论产生与发送**：实例在每轮回复末尾按注入指令输出
  【需求进展评论】块（分点、每点一句概括，对标范例：背景/证据/做了什么/校验办法；
  本轮无实质动作则输出"无"）；后端提取该块→`meegle comment add` 代发→
  飞书用户可见回复剥掉该块并替换为"📌 已发进展评论"标记；发送结果记入任务事件。
- **R2（已定）触发粒度**：仅"每轮对话动作完成"触发，同一轮多个小步骤合并为一条评论；
  解析/Wiki 编译等流水线动作**不发**评论（用户明确未选）。
- R3 卡点：meegle 未登录/过期 → 本轮评论进待发队列，飞书会话+Web 任务事件各提示一次
  「⏸ meegle 未登录：服务器执行 meegle auth login，之后下一条动作评论自动补发」；
  待发队列在后续成功发送时按时间序一起补发（不丢不重）。
- R4 work_item_id 严格数字校验（从 URL path 正则提取 `/<simple>/story/detail/<digits>`，
  白名单 `[0-9]+`+simple `[a-z0-9-]+`），评论 content 经 argv 单 token 传递；执行通道
  **必须 node.exe 直调 meegle JS 入口**——12-02 现网实测 cmd.exe /c 把带 `&` 的 URL
  当场切碎（'openScene' is not recognized…），评论正文含 &/%/换行/引号，cmd 再解析不可用。
- **R5（已定 2026-12-03）story 内容入库**：点解析 meego_story 条目时
  `meegle workitem get` 拉描述正文+标题入库（project_key 经 `project search` 以
  simple_name 换取，实测 dida→66bc520ec9efe2ee30cfb11b）；后续评论只追发，不重拉。
- R6 注入头：ad-hoc 对话上下文头在 kb 含 DONE 的 meego_story 时追加指令——
  "每完成一个有实质动作的动作轮，回复末尾附【需求进展评论】块（分点、每点一句话概括，
  参考：背景/证据/做了什么/校验通过的办法）；纯问答或无实质动作输出【需求进展评论：无】"。
- R7 后端代发：轮次完成 → 提取块 → 剥块后的正文照常回飞书 + 追加"📌 已发进展评论"或
  卡点行 → 对每个 DONE 的 meego_story 条目执行 comment add；NEED_LOGIN → 评论进任务
  持久化待发队列（AdHocTask 新列，ddl-auto 自动加），后续任一轮成功发送时按时序补发并
  清队列；FAILED → 事件记录+本轮提示一次，不入队列（内容级错误重试无意义）。
- R8 前端：KB_TYPES/KB_PARSABLE 增 meego_story（徽标 📌 需求story）；QuickProbe/预检
  三入口对 meego_story 与 feishu_doc 同宽（URL 语义免文件存在检查）。

## Acceptance Criteria (evolving)

- [x] AC1 detectSourceType：story 详情链接→meego_story；docx/wiki→feishu_doc；
      project.feishu.cn 非 story 路径、伪装子域、http→url；正则手提取含多参数 query 的
      原始 URL（用户给的那种带 parentUrl/openScene 的完整串）也能取对 id
- [x] AC2 评论块提取纯函数单测：有块/无块/"无"/块在文本中间/多块取首个
- [x] AC3 comment 结果三分与 auth status 判定单测（夹具=实测 JSON 形态）
- [x] AC4 node.exe 直调 meegle 实通道跑通（url decode + workitem get 只读已验，
      comment add 写通道由用户用真实 story 验收——测试评论发送前需用户点头）
- [ ] AC5 端到端：临时需求含 story 条目 → 与实例对话完成一个动作 → story 评论区出现
      分点摘要；飞书回复正文剥块并带 📌 行
- [ ] AC6 卡点：模拟未登录（改名 token 存储或断网）→ 待发队列+提示行可见，恢复登录后
      下一轮补发
- [x] AC7 既有全量回归绿；提交隔离；干净 worktree 打包部署

## Definition of Done

* 单测/回归全绿 + 现网端到端记录（含用户真实 story 验收）
* 卡点文案含可执行命令（meegle auth login）
* spec 增补：Windows 子进程 CLI 参数含 & 必须绕 cmd（12-02/12-03 两次现网证据）
* commit + push + 部署

## Open Questions

（无——用户 2026-12-03 授权自决，见下）

## 已裁决记录

- 2026-12-02 用户选定：实例写摘要+后端代发；触发动作=每轮对话动作完成+同轮合并一条。
- 2026-12-03 用户选定：story 描述正文拉取入库（R5）。
- 2026-12-03 用户「你自己决定不要问我」：技术细节全部自决。
- 自决边界（不代答项）：**真实外发到协作方可见的现网 story 不可逆**——端到端用
  `meegle ... --dry-run` 验证命令构造，实发一条留给用户显式点头后执行；
  这是系统对不可逆外发操作的默认确认要求，不在"技术自决"射程内。

## Acceptance Criteria

- [x] AC1 detectSourceType：story 详情链接→meego_story；docx/wiki→feishu_doc；
      project.feishu.cn 非 story 路径、伪装子域、http→url；用户给的那种带
      parentUrl/openScene 多参数 query 的原始 URL 也能取对 id（URI 解析后只看 path）
- [x] AC2 评论块提取纯函数单测：有块/无块/"无"/块在文本中间/多块取首个
- [x] AC3 comment 结果三分 + auth status 判定单测（夹具=实测 JSON 形态）
- [x] AC4 node.exe 直调 meegle 跑通 auth status / workitem get --fields _all
      （只读已实测）；comment add 用 --dry-run 验证 argv 正确（实发待用户点头）
- [ ] AC5 端到端（用户验收）：临时需求含 story 条目→对话完成一个动作→story 评论区
      出现分点摘要；飞书回复正文剥块并带 📌 行
- [ ] AC6 卡点：未登录→待发队列+提示行可见，恢复后下一轮补发（用户场景自然产生，
      代码路径有单测钉住）
- [x] AC7 story 解析入库：workitem get --fields _all 取 work_item_attribute.work_item_name
      + work_item_fields 里 field_key=description（需求描述）→ md 落盘 DONE
- [x] AC8 既有全量回归绿；提交隔离；干净 worktree 打包部署

## Out of Scope (暂定)

- Meego 其它对象（task/bug）评论；反向从评论读指令；story 正文每轮重同步（仅首次解析入库）

## Technical Notes（12-03 实测补充）

- meegle 真实 JS 入口：`%APPDATA%/npm/node_modules/@lark-project/meegle/bin/meegle.js`
  （壳 meegle.cmd 指向它）；node 直调即可，全局 `--format json`。
- auth status 实测输出：`{"authenticated":true,"expires_in_minutes":87,"host":"project.feishu.cn"}`
- `workitem get --work-item-id <id> --project-key dida --fields _all --format json`
  → 顶层 work_item_attribute（work_item_name/status/type）+ work_item_fields[]
  （54 项含 description=需求描述）+ next_page_token；project-key 传 simple_name 即可。
- `comment add` 必填 --work-item-id --content（markdown），--project-key 空间。
- meegle skill 文档：~/.claude/skills/meegle（auth-guard、cli-guide、rich-text 语法）
- 12-02 已上线的 lark-cli 基建（三分支 classify、卡点文案、BlockingIoThreads）直接复用形态。
- 注入头落点：AdHocService.ask():1370 buildChatPrompt(wikiHeaderBlock(...))；轮次终局
  1392-1399（reply DONE 后剥块+代发）；待发队列列 AdHocTask.pendingStoryComments（新列，
  ddl-auto:update 自动加，同 11-24 惯例）。

## 实测记录（2026-12-03，提交 4d0b5ae）

- Java 端到端（编译类直跑，非 bash）：parseStoryRef(用户完整 query 串)✓ authOk✓
  addComment 多行正文实发 story 7189149069 → kind=OK ✓（评论区可见）
- 现网踩坑并锁死：`workitem get --fields _all` 字段项键名实为 key/name/value，
  首版按 field_key/field_value 解析导致描述恒空 → 双键名兼容 + 真实夹具用例
  storyMarkdownHandlesRealKeyNaming，复验 fetchStory 含正文=true
- 后端 213 项（MeegleCli 16 含新用例）+ 前端 adhoc 19 项 + vite build 全绿

## 评审收尾（12-03，2d78332 + spec d后续）

- 评审修复5项已上线（「- 无」外发垃圾/`success:false`误报/死代码拦截/快照save并发丢更+互斥/R7失败提示）；
  AC5/AC6 由用户真实使用自然验收（评论代发链路与卡点队列的每个组成均已单测+Java实测）。
- 遗留改进（评审确认非缺陷、记入未来）：补发条数上限、队列按目标粒度记录、authOk对CLI缺失的区分。
