# Router A2A

## Scope
Router answers unaddressed questions directly. Explicit or inferred targets must be saved in routerTargets. Both the Router and target must be enabled for a real turn.

## Signatures
- GET /api/router returns saved routerTargets and targetOptions (non-Router instances, including paused ones).
- PUT /api/router persists the existing newline-separated ID and optional alias format.
- POST /api/router/a2a-check accepts a JSON object with a positive integer targetId and returns ok and brief.
- Private POST /a2a/instances/{id} uses an ephemeral loopback port. This endpoint is internal to the JVM.

## Contract
Use the synchronous A2A 0.3 JSON-RPC 2.0 message/send subset in IBM ContextForge 0506b67be, mcpgateway/services/a2a_protocol.py. Set A2A-Version to 0.3. Pass one user text part in params.message. Expect a direct agent Message with a fresh messageId and one text part in result. Correlate the RPC id. Credentials are single-use and tied to a target path and RPC id. Keep sender, session lane, attachment paths, model and working directory server-side.

## Validation and errors
Invalid diagnostic IDs return HTTP 400. Missing targets and Router IDs fail the check. Reject unauthorized requests before model execution. Reject blank text, RPC errors including HTTP 200 errors, mismatched IDs, and unsupported message shapes. Preserve one QA outcome per actual question. Never retry an ambiguous model call.

## Examples
A saved enabled target may answer a routed question. A paused instance may return a protocol pong only. A removed target must fail even if it was enabled when dispatch started.

## Tests
RouterA2aTransportTest covers wire shape and rejection. RouterDispatchServiceTest covers consent, lane isolation, attachments and diagnostics. RouterDmPollerTest covers delivery. Run the compiled Router browser suite at desktop and mobile sizes with mocked APIs. Live diagnostics must leave enabled flags and QA untouched.

## Common mistake
A successful protocol check only verifies local transport. Derive topology status from saved configuration and enabled flags. Never mark a paused target ready after a pong or a draft edit.
