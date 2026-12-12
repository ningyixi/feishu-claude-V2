# Apple-inspired workspace refinement

For developers managing agents and supplier work on desktop and mobile, make common actions easy to find and make 18 instances legible at a glance. Preserve React, current routes, active theme controls, glass overlays, focus and draft behavior. No new runtime dependencies. A native rewrite would not improve those interactions.

## Design
System UI (PingFang SC), large 28px page titles, 14px body, 12–13px metadata, tabular numbers, 4px spacing increments. Light surfaces #ffffff with ink #1d1d1f and secondary #606067. Dark surfaces #1c1c1e with #f5f5f7 and #b5b5bd. Blue action accent #0066cc in light and #69b3ff in dark. Tie agent identity across instance list and Router using compact tinted glyphs and legible names. Keep readable opaque work areas and reserve glass for overlays. Respect reduced motion.

Regular [grouped sidebar | page title and primary action / search and filters / agent rows]
Compact [navigation / page title and action / search / stacked agent rows]

## Acceptance
- Compact grouped macOS sidebar and consistent cross-route controls, no duplicate headings or gratuitous emoji. Keyboard and mobile navigation available.
- Scannable agent directory with search/filter, all actions available. Knowledge base index keeps missing files visible, paths in detail. Refined Router topology preserves selection and all drawers.
- Verify compiled desktop/mobile, light/dark, interactions, API mocks, existing browser and Node tests, local Docker deployment. Never call live models or send Feishu messages.

## Verification results
All 67 compiled browser tests and 19 Node tests passed. Verified all ten top-level routes with GET-only local data at 375, 820, 1024 and 1440 pixels with no horizontal document or main-area overflow. The tests use native undo shortcuts on macOS and drag actual text rather than padding. The Vite bundle size advisory remains.
