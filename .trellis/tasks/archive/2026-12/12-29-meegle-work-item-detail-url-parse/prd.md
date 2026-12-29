# 临时需求上传飞书项目工作项链接解析失败（重定向超过 3 跳）

## 现象（2026-12-29，临时需求 adhoc-18，KB 条目 374）

用户上传飞书项目（Meegle）链接：

`https://project.feishu.cn/dida/supplier/detail/7210007295?parentUrl=%2Fdida%2FmultiProjectView%2F27JEE4zvR&openScene=2`

点解析失败：`重定向超过 3 跳: https://project.feishu.cn/dida/supplier/detail/7210007295?...`

## 根因

- `MeegleCli.parseStoryRef` 只识别 `https://project.feishu.cn/<空间>/story/detail/<数字>`，路径中间段写死为 `story`。
- 该链接是飞书项目自定义工作项类型：`/<空间>/<工作项类型>/detail/<工作项id>`，中间段为 `supplier`，因此被判为普通 `url`，走 `DocParser.fetchUrlToMarkdown` 网页抓取；飞书项目页面会不断 302（登录/SPA），3 跳后报「重定向超过 3 跳」。
- 已实测 meegle CLI：`workitem get --work-item-id 7210007295 --project-key dida --fields _all --format json` 正常返回该工作项（标题 `302JTBGMT JTBGMT`，description 字段有正文），说明无需工作项类型参数即可按 id 拉取。

## 修复要求

1. `MeegleCli.parseStoryRef` 放宽路径正则：识别 `^/([a-z0-9][a-z0-9-]*)/([a-z0-9][a-z0-9_-]*)/detail/([0-9]+)/?$`（空间段 + 工作项类型段 + detail + 数字 id），query 仍无视；`simpleName` 仍取第一段、`workItemId` 取数字 id；保留对非 https/非 project.feishu.cn/非法路径的拒绝。
2. `DocParser.detectSourceType` 因此自动把 `/dida/supplier/detail/...` 判为 `meego_story`，走 `SupplierKbService.parseNow` 的 meegle `workitem get` 分支，不再走网页重定向。
3. **兼容存量条目**：`SupplierKbService.parseNow` 在判断类型前，若 `type=="url"` 且 `MeegleCli.parseStoryRef(source)!=null`，自动归一为 `meego_story`（并随 `PARSING` 保存），这样已有 FAILED 条目点「重新解析」也能成功。
4. 更新相关提示/占位符：`SupplierKbService` 的不可识别提示、`DocParser.fetchFeishuDocToMarkdown` 的 story 提示、`AdHoc.jsx` / `Supplier.jsx` 输入框 placeholder 说明支持 `<空间>/<工作项类型>/detail/<id>`。
5. 更新/补充 `MeegleCliStoryTest`：`/dida/supplier/detail/7210007295?...` 判为 `meego_story` 且解析出 `dida`/`7210007295`；原 story 用例、非详情路径、非法路径拒绝保持通过；如可行补存量 url 归一单测。

## 验收标准

- AC1：上述 supplier 链接 `detectSourceType` 返回 `meego_story`，`parseStoryRef` 返回 simpleName=dida、workItemId=7210007295。
- AC2：`MeegleCliStoryTest` 全部通过，无回归。
- AC3：部署后对现有条目 374（adhoc-18）调用 `POST /api/supplier-kb/entries/374/reparse` 成功，状态 DONE，正文包含该工作项描述（error code 迁移），不再报重定向。
- AC4：前端 placeholder 说明已更新并重建静态产物，后端重启生效。
