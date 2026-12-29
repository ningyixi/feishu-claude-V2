# Supplier Context Contract

## 1. Scope / Trigger
Supplier task dispatch, blocked-node resume, evidence capture and codegen prompt generation.
For WIKI jobs, use [Supplier Wiki](./supplier-wiki.md): knowledge strategy selection, immutable published versions and phase entry pages replace raw text delivery. Existing probe/spec/skill/Trellis gates still apply.

## 2. Signatures
- `SupplierKbService.contextText(kbCode, stage)` resolves supplier-scoped text.
- `PUT /api/supplier-kb/entries/{id}/stage` accepts `{stage}`.
- `PUT /api/supplier-jobs/{id}/prep` additionally accepts `promptSkillPath`.
- `POST /api/supplier-jobs/{id}/codegen-prompt/generate` calls the bound instance using company instructions and returns `{prompt}`. The returned `prompt` (model result + `\n\n## 工作台强制附带的原始上下文与任务\n` + context) is capped at `CODEGEN_PROMPT_MAX_CHARS = 20000` UTF-16 code units (`String.length()`); the UI shows `共 N 字（上限 20000）` next to the prompt title.
- New nullable-compatible JPA fields: job.prompt_skill_path, generated_prompt_digest; node.contextStage, deliveryManifest, toolEvidence; kb.context_stage. Existing `ddl-auto:update` creates columns.

## 3. Contracts
Material stages: all/analysis/probe/codegen/archive. Nodes additionally accept auto (legacy title inference); explicitly selected probe nodes require evidence regardless of title. Only archive entries are excluded from unknown/all-stage dispatch. Snapshot files are retained under the supplier KB .deliveries directory. Model-produced prompt archives use archive stage to prevent recursive context growth.

Skill/spec entry files are read on the service host; URL references resolve only through already parsed entries in the same supplier KB. Codegen requires company spec, integration skills, prompt skill, meeting/config preparation, completed probe evidence and an existing target Trellis workflow. Task metadata and immutable snapshots are created under `.trellis/tasks/supplier-<jobId>`; existing PRDs remain intact. JSONL keeps human context references while replacing generated snapshot references.

Meegle/Feishu Project work item links are recognized by `MeegleCli.parseStoryRef` as `https://project.feishu.cn/<space>/<work-item-type>/detail/<digits>` (work-item type segment is not limited to `story`; query ignored), classified as `meego_story` and fetched with `meegle workitem get --work-item-id <id> --project-key <space> --fields _all`. Legacy KB entries stored as `url` whose source matches this pattern are normalized to `meego_story` in `SupplierKbService.parseNow` before parsing, so reparse succeeds.

Re-running a node via `runNode` is incremental: it never clears previously captured `toolEvidence` (new qualifying events append under the existing 500000/1000000-character limits), and when the node already has a non-blank artifact the dispatched prompt appends a `## 该节点现有工件` section so the instance modifies the existing artifact per instruction instead of regenerating from scratch. First runs with a blank artifact omit that section; the 400000-character prompt limit still applies after appending.

`generateCodegenPrompt` contracts:
- Standblock detection (`【卡点】`) in the model result is fence-aware (`hasStandblockOutsideFences`): lines inside Markdown fenced code blocks (backtick/tilde fences, CommonMark closing rules, 4-column indented code excluded) are examples, not blockers. `❌`, blank output, and `【卡点】` outside fences still fail. Other existing `STANDBLOCK` uses outside prompt generation are unchanged.
- 20000-char hard cap: `suffix = "\n\n## 工作台强制附带的原始上下文与任务\n" + context`; `budget = 20000 - suffix.length()`. If `budget <= 0`, reject with 400 (`原始上下文…已达到或超过提示词上限 20000 字符`) rather than truncating mandatory context. The prompt instructs the instance to keep its body within `budget` chars (including `suffix.length()` in the stated total). If `result.length() > budget`, run at most one compression round on the same instance main session (`nodeId="prompt-generation"`, stage `codegen`, same `measuredChat`/pack/workingDir); adopt the compressed text only if non-blank, not containing `❌`, and fence-aware no standblock, otherwise keep original. Finally `truncateCodegenResult(result, budget)` hard-truncates with `CODEGEN_TRUNCATION_MARKER = "\n\n…（已按 20000 字符上限截断）"` (counted in budget, short fallback if marker doesn't fit, never splits a UTF-16 high surrogate). `finalPrompt = truncated + suffix` is always `<= 20000`, archived as `generated-prompt`, and `generatedPromptDigest` remains the digest of `original` (`codegenPrompt(jobId)`), not `finalPrompt`.

## 4. Validation & Error Matrix
- Selected RAW/FAILED/unreadable/empty entry -> 400 before RUNNING.
- Knowledge >120000 chars / company instructions >60000 / codegen >240000 -> 400.
- Missing upstream artifact -> 400; never silently truncate.
- Missing spec/skills/Trellis/probe evidence -> 400 before codegen.
- Generated prompt body over budget -> one compression round; still over -> hard truncation with marker; no branch may return `prompt.length() > 20000`.
- Mandatory suffix itself >= 20000 chars -> 400, never truncate mandatory context.
- Generated result containing `❌`, blank, or `【卡点】` outside fences -> 400 `提示词 Skill 执行未完成`; `【卡点】` inside a fenced code block is ignored.
- Development execution/completion without a current generated-prompt fingerprint -> 400; source changes invalidate generation.
- GET codegen-prompt previews context without creating task files; POST generate prepares task files and invokes the bound instance.
- Probe completion without observed execution evidence -> 400.
- MCP SUCCESS alone is insufficient: evidence must contain request method+URL and HTTP status 100..599 with body/stream. Capture limits are 500000 chars per input/output and 1000000 chars aggregate; oversized events do not qualify.

## 5. Good/Base/Bad Cases
Good: codegen stage receives common plus codegen documents, full company instructions and observed probe results.
Good: the prompt-skill output wraps a copied skill template with an example `【卡点】/待拍板项…` line inside a ``` fence -> accepted; if the model overruns 20000 chars -> one compression round, or truncation marker when compression still overruns.
Base: legacy node auto-infers scope from title, unknown titles receive all active material.
Bad: a prose-only “tests passed” report cannot complete a probe; a Postman collection listing cannot create execution evidence. A global standblock regex that matches fenced template examples drops a valid generated prompt; returning a >20000-char prompt or truncating mandatory context is forbidden.

## 6. Tests Required
SupplierContextTest: actual text, cross-supplier isolation, stage exclusion, unresolved/missing/oversized failures and delivery snapshots.
SupplierReferenceContextTest: company entrypoint resolution, fingerprints and missing-source failures.
SupplierProbeEvidenceTest: executable tool names and actual request/response structure.
SupplierWorkflowGateTest: prose-only probe cannot complete; verified evidence is archived; source changes require prompt regeneration.
SupplierSharedSessionTest: instruction rerun keeps prior toolEvidence, includes the existing artifact as modification base, and first runs with blank artifact omit that section.
SupplierPromptGenerationTest: fenced examples accepted; unclosed/plain-text standblock and `❌` rejected; CommonMark fence edge cases; 30000-char output triggers one compression round and final `<= 20000` with intact suffix; compression still too long -> hard truncation marker; suffix >= 20000 rejected; truncation pure function with surrogate pairs.
Frontend Playwright `frontend/tests/supplier-codegen-feedback.spec.js` (mocked `/api/**`): generating button label/disabled + `data-codegen-generating` elapsed timer, rapid clicks send one POST, delayed success shows prompt + length label, 400/network failure restores button and shows toast.
SupplierTrellisContextTest: task creation, immutable snapshots, PRD preservation, latest JSONL references.
Live smoke: MySQL-backed stack, entry CRUD/readback, persisted mode/stage/prep values, node audit fields, bad stage and missing-evidence errors. H2 remains an explicit legacy profile and migration source.

## 7. Wrong vs Correct
Wrong: include only file paths and ask the agent to remember to read them; accept its prose as test evidence. Also wrong: clear toolEvidence on every runNode dispatch or omit the existing artifact on an instruction rerun, forcing the instance to redo work and silently losing prior live-test proof. Also wrong: global `STANDBLOCK.matcher(result).find()` on fenced prompt output; setting a prompt-length rule only in the model instruction without a server-side hard cap.
Correct: resolve configured text before dispatch, retain an exact request snapshot, use observed tool execution to gate probe completion, and treat reruns as incremental edits that preserve captured evidence and carry the existing artifact forward. For generated prompts, judge `【卡点】` only outside code fences and enforce the 20000-char cap in code (budget -> one compression round -> surrogate-safe truncation marker), never exceeding the cap on any return path. Do not claim that text delivery proves comprehension or that one observed request proves complete endpoint coverage.
