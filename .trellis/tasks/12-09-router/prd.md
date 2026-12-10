# 侧边栏 Router：公共 AI 入口机器人（群里 @我 + /ai 即代答）

## Goal
用户原话：「侧边栏新增 router，点进去是一个实例的配置；我会在飞书开发者平台创建一个新的
机器人实例，把配置放这里。后续在飞书里，别人只要 @我 并且加上 "/ai" 后面说的话，就转发给这个
router，由它直接把返回消息发到 @我 的那个会话里」。

## 架构决定（用户已授权全自决）
- **Router = 打了标记的 BotInstance**（role 复用，非新表）：新增列 router_mode +
  router_owner_open_id。整套 WS 连接/EventDispatcher/replyText/ClaudeCodeService/状态页
  全部白嫖既有链路，改动面最小。Router 页对该行做单人化编辑（固定名 "Router"，upsert）。
- **群触发条件（纯函数 decideRouterGate，可单测）**：router_mode && chatType=group &&
  sender 非机器人 && message.getMentions() 含 ownerOpenId && 去@后正文非空 → 转发正文；
  不满足则**静默忽略**（router 实例对群内普通消息零反应；只@不说话了也不回——避免骚扰）。
- **授权语义**：群路径的授权 = "@了主人 + 写了 /ai" 本身（跳过 decideAccess 的
  authorized_open_id 严格匹配——否则同事全被 S1 门禁拒死）；p2p 维持现状语义不变；
  机器人互聊防环（botLoopGuard）继续生效；/ai 后为空 → 回一句指引不白跑。
- **回复形态（用户 2026-12-09 明确）**：**以主人账号身份**在原会话回复（reply 引用式回复
  原提问），每条正文结尾固定追加"（ai自动回复）"。通道=后端直调 `lark-cli im +messages-reply
  --message-id om_x --markdown … --as user`（node 直调 @larksuite/cli/scripts/run.js 入口，
  绕 cmd 元字符——12-02/12-03 两次教训；token 由 lark-cli 维护，本机现登录态 needs_refresh
  自动续期，refresh 有效期至 12-10，届时用户需重新 auth login=天然卡点场景）。
  用户身份发送失败（未登录/过期）→ **卡点回退**：router bot 身份兜底发出正文 +
  一行"⏸ lark-cli 用户身份失效，请在服务器执行 lark-cli auth login 恢复代答身份"。
- 执行上下文：router 实例自己的 workingDir/claudeModel/沙箱在页面上直接配（就是"一个实例的配置"）；
  会话走 router 自身主 session（群共享上下文，够用）。

## Requirements
- R1 BotInstance 列 router_mode(bool)、router_owner_open_id(varchar)；getter 归一。
- R2 GET /api/router（不存在返回空壳结构）、PUT /api/router（upsert：appId/secret 必填校验、
  ownerOpenId 须 ou_ 前缀、exec 字段透传；保存后立即 connectRouter 重连）；Instances 列表
  **过滤掉 router_mode 行**（不污染实例管理页），状态徽章页照常可见（可选显示）。
- R3 FeishuBotService.handleMessage：router_mode 实例进入 decideRouterGate 分支（群）/
  既有分支（p2p）；通过后的 query 走原 Claude 链路；replyText 前加提问者 <at> + 〔Router 代答〕。
- R4 前端 Router.jsx 新页 + 侧边栏项：机器人 app 凭证、主人 open_id、工作目录/模型/沙箱、
  启用开关、保存、连接状态展示（复用 /api/instance-statuses 里该实例的条目）。
- R5 测试：decideRouterGate 全分支单测（owner@+有/ai/无/ai、非owner@、bot发送方、/ai在句中、
  /ai后无正文、非router实例、p2p）；/api/router round-trip 单测；Playwright Router 页渲染/保存 body。

## Acceptance Criteria
- [x] AC1 纯函数单测全分支绿
- [ ] AC2 群内普通消息 router 零反应；@宁亦锡+/ai 触发代答（需用户建好真实 bot 后人工验收——
      用户尚未提供新机器人凭证，页面先交付，端到端留给用户配置后实测）
- [x] AC3 实例管理页不再显示 Router 行；Router 页唯一入口
- [x] AC4 全量回归+部署（服务重启照惯例执行）

## Out of Scope
- user_access_token 以个人号身份发言（升级项，需独立 OAuth 维护）；
- 多 router 并存；按提问者可配置的权限名单；私聊也强制 @ 语义。

## Technical Notes
- mentions 字段：lark-oapi Message.getMentions()（key ↔ "@_user_N" 占位，userId.openId）——
  编译验证，若 SDK 无此 getter 则退化为 rawContent 占位比对 + name 匹配，PRD 实现时定稿。
- 现网既有事实：群内全量消息事件各实例都收得到（11-30 @_all 广播日志证实）→ 无需新增订阅权限。

## 需求追加（2026-12-09 用户两条中途消息）
1. **私聊触发路径**：别人私聊 yixi 本人（非 bot）时不用 @，正文以 "/ai" 开头即转发 Router，
   同样以 yixi 账号代答。实现=RouterDmPoller 以 lark-cli **用户身份轮询**（im +chat-list
   --types=p2p → 逐会话 +chat-messages-list；数据形态已实测：messages[].{message_id,sender
   {id,id_type},msg_type,create_time,deleted,content}）。要点：
   - 仅 target_type=user 的会话（跳过 bot 私聊）；sender=id_type open_id 且 ≠yixi；
   - msg_type=text 且 content 以 "/ai" 开头（剥前缀，空正文→回用法提示）；
   - **seen 集合（LRU 2000，首扫种子化）**=至多一次语义：处理前先记 seen，失败不重试
     （宁缺毋滥，不双发）；create_time 超过 10 分钟的迟到消息只标记不回话；
   - 代答执行：chatInLane("router-dm:"+sender)（每提问者一条 lane，上下文连续且
     不污染 yixi 自己主会话）→ LarkUserSend.replyMarkdown(msgId, 回复+"（ai自动回复）")；
   - 登录失效：记 lastError 快照展示在 Router 页（卡点=页面可见+每轮自动重试，恢复即续）；
   - 轮询线程=BlockingIoThreads 平台守护线程（12-01 教训），周期 10s，每轮最多 8 会话。
2. **称谓**：注释与用户可见文案一律用 "yixi"，不用"主人"。

## 交付记录（2026-12-09，fe5210e）

- 后端 158 项 + 前端 router.spec/kb-catalog 绿；AC10 并发 flaky 单跑 2 绿（既有环境问题，非本次）。
- 现网事故与修复：首版 routerMode 用 primitive boolean，ddl-auto 给存量 bot_instance 行加列为
  NULL → Hibernate 装载抛 "Can not set boolean field to null" → Spring ready 事件失败 → 优雅关闭
  （Tomcat 起来 1 秒即退，两次复现）。改 Boolean + isRouterMode()=Boolean.TRUE.equals 归一后
  重启成功：http 稳定、15 实例重连、私聊轮询线程运行。AC2（真实群/私聊端到端）待用户建好机器人后实测。
- 教训进 spec：本项目无 Flyway，新加 NOT NULL 语义列一律用包装类型（Integer/Boolean）+ null 归一 getter。

## 真实私聊漏答修复（2026-12-10）

- 范围：继续支持其他真人私聊 yixi，以 `/ai` 或 `/AI` 开头触发，在原私聊引用提问并追加「（ai自动回复）」。
- 读入口：`im +chat-list --types=p2p --sort active_time --page-size 100 --page-all --as user --format json`。分页结果以 `data.chats` 为准，过滤 `p2p_target_type=user` 后，每轮优先扫最活跃的 4 个，其余轮转 4 个。
- 时间边界：`im +chat-messages-list --chat-id … --start <UTC ISO 8601> --order asc --page-all --no-reactions --as user --format json`。下界为启动时间与过去 10 分钟取较晚者。读取成功以退出码 0、`ok:true` 且 `data.messages` 为数组为准。
- 错误状态：`GET /api/router` 的 `dmPoll.lastError` 同时保留读取和发送错误。发送进程必须明确确认成功才增加送达计数。队列满时保留下一轮扫描重试资格，已入队的消息按 `message_id` 去重。
- 验收用例：首次出现的会话有新指令时能回复；重复扫描只回复一次；首批 8 个之外的会话进入轮转；自己、机器人和 AI 代理发来的消息不触发；失败原因可见。
- 飞书只读实测：返回 111 个 p2p 会话，其中 58 个是人对人；消息列表中 `create_time` 只有分钟精度，`--start` 由 CLI 转成 API 秒级时间戳。空时间窗返回 `messages:[]`，有历史记录的时间窗返回消息。
- 实现约束：早期的逐会话首扫种子化会吞掉首次提问。使用飞书服务端时间边界和本地消息 ID 去重。Unix 通过 PATH 调用原生 CLI，Windows 保留 Node 入口和参数转义。

## 多实例转发（2026-12-10）

- 入口与回复：群里按原规则 @yixi，私聊以 `/ai` 开头。Router 让选中的实例生成回答，再以原路径回复原消息。Router 模拟提问也走同一个分发服务。
- 配置：Router 页面每行保存一个实例 ID，或 `实例 ID: 别名, 另一个别名`。可一次将已启用的实例加到草稿里，确认后保存。实例名称自动加入匹配，常见「供应商开发」等前后缀会剥离。例如 `Yoyo - 供应商开发` 可用 `Yoyo` 命中。实例 ID 来自当前运行环境。存量 Router 的空值表示只使用 Router 自身。分发判断在 Java 进程内完成。
- 接口：`GET /api/router` 返回 `routerTargets` 和 `targetOptions`。`PUT /api/router` 可提交 `routerTargets`，旧调用未传该字段时保留原值。非文本、格式错误、重复指向不同实例的别名与无效目标返回 400。
- 匹配示例：`/ai [采购助手] 查报价` 明确指定目标；`/ai 问一下采购助手报价` 匹配称呼。多目标、未知显式别名或已停用实例时回提示，不执行实例。简称相同的供应商可用完整实例名称区分。普通问题继续由 Router 自身回答。
- 执行边界：从已配置目标取模型、沙箱、工作目录和知识库，按 Router、通道、会话、发件人、目标实例划分独立 Claude 会话。目标机器人无需在原会话中；发送使用原消息 ID。
- 验证：`RouterDispatchServiceTest` 验证选择和会话隔离，`RouterDmPollerTest` 验证将目标回复写回原私聊消息，`router.spec.js` 验证配置回显和保存。显式别名优先于称呼匹配；句中偶然提到的别名不单独作为转发指令。

## 追加交付（12-10）：问答账 b627a6b
- 新表 router_qa_log，落账点在 RouterDispatchService.answer 唯一收口（三渠道全记，拦截也记 answered=false）；
- GET/DELETE /api/router/qa + Router页📜记录卡；落账异常吞掉不断代答（双用例钉死）；
- 现网验证：simulate 一问后端到端出现在 /api/router/qa。
