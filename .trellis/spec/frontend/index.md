# Frontend Guidelines

Read [Floating UI](./floating-ui.md) before editing application navigation, forms, hints, confirmations, readers or feedback. The frontend uses React 18, React Router's data router, Vite and the shared product tokens in `ProductUI.css`.

Quality checks: production build, Chromium browser scenarios against the compiled preview, mobile overflow checks, and the running Nginx/API smoke. Browser tests mock all HTTP API calls and must not invoke model or Feishu providers.

Read [Glass material](./glass-material.md) before changing surface materials, global appearance preferences, background sampling or SVG backdrop lenses.

Read [Composer & DOM events](./composer-and-events.md) before touching any chat/composer input, keyboard handling, IME composition guards, or writing PRD mechanics for browser behavior.

## Workspace and directory conventions

1. **Scope**. Use the shared navigation for every workspace route. Keep the primary page heading and actions in the page body. Reserve glass for floating surfaces.
2. **Components**. Use Icon for line icons and AgentGlyph with the same numeric id and name on directory rows and Router nodes. Use ProductUI.css roles and GlassMaterial.css dark overrides. Pair brand fills with on-brand foregrounds.
3. **State**. The 820px breakpoint switches the sidebar to a disclosure. Toggle aria-expanded, close on navigation or Escape, and restore focus to the trigger on Escape. Search and filters are local view state. Filter saved instances so a preview edit cannot hide the active row.
4. **Failures**. Keep failed fetches distinct from empty data. Missing local files and a successful KB build can coexist. Show both facts. Never infer a live instance from an avatar, route or diagnostic.
5. **Cases**. Show metadata and connectivity tests on expansion. Keep chat and edit accessible on paused rows. Retain row controls at compact widths.
6. **Checks**. Run the compiled preview against instance-directory, floating-ui, glass-material, kb-catalog and router browser tests. Check both themes and document scroll width using real-length names at 375, 820, 1024 and 1440 pixels.
7. **Pitfall**. A fixed-width mobile navigation strip can expand the whole document. Fix layout at the source and verify keyboard reachability before considering overflow clipping.
