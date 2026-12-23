# 临时需求对话：用户上滚查看历史时不自动跳回底部「思考中」

## 现象
「临时需求」详情页对话框（`frontend/src/pages/AdHoc.jsx` ChatPanel）在轮次进行中（PENDING / 思考中，每 2.5s 轮询，进度文字长度变化）会触发 `useEffect` 无条件执行 `bodyRef.current.scrollTop = bodyRef.current.scrollHeight`。用户往上滚动查看历史内容时，过一会又被自动拉回最底部，无法安心看上面的消息。

## 目标行为
1. 自动滚动到底部只在用户本来就位于底部附近（粘底）时发生；用户主动往上滚离开底部后，轮询更新、思考中文字变化、新增消息都不得改变用户当前滚动位置、不得把用户拉回底部。
2. 用户滚动回到底部附近后，恢复粘底跟随，后续更新继续自动滚到底。
3. 用户自己发送消息后，恢复粘底并滚动到底部。
4. 不改轮询/合并逻辑、不改后端、不影响其他页面。

## 验收标准
- [x] AC1 对话区可滚动且处于 PENDING 思考中时，用户向上滚动离开底部后，等待多轮轮询更新，`scrollTop` 保持在用户滚动位置（不跳回 `scrollHeight`）。
- [x] AC2 用户滚回底部附近后，后续更新自动跟随到底部。
- [x] AC3 用户滚上去后自己发送新消息，自动回到底部。
- [x] AC4 新增 Playwright 用例覆盖 AC1/AC2/AC3（真实轮询 + 滚动），`adhoc-chat-select` 等既有前端用例不回归；`npm run build` 通过。

## 实现提示
- 用 ref 记录是否粘底（如 `stickRef`），在 `onScroll` 里按 `scrollHeight - scrollTop - clientHeight <= 阈值` 更新；自动滚动 effect 仅在粘底时执行。
- 不要用 state 导致滚动时频繁重渲染；保持 `MessageBubble` memo 等既有性能措施。

## 交付记录（2026-12-23）
- 改动：
  - `frontend/src/pages/AdHoc.jsx`：`ChatPanel` 新增 `stickRef`（默认粘底）+ `onScroll` 以 32px 阈值更新粘底状态；自动滚动 effect 仅在粘底时执行并纳入 `tick`；发送成功后重置粘底并滚到底；保留用户原文/轮询/merge/MessageBubble memo 不变。
  - 新增 `frontend/tests/adhoc-chat-scroll.spec.js`（AC1/AC2/AC3，真实滚轮 + 2.5s 轮询，无真实外部接口）。
  - `src/main/resources/static` 构建产物同步更新（`index.html` + `assets/index-BvTR8Afz.js`，移除旧 `index-CyL0nStt.js`）。
- 验证：`npm run build` 通过；`npx playwright test tests/adhoc-chat-scroll.spec.js tests/adhoc-chat-select.spec.js` 7 passed；`adhoc-layout/manual-stages/kb-delete` 22 passed；trellis-check 复核 AC1-AC4 通过。