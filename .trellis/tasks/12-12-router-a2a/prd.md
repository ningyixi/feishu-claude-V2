# Router Super Agent

Display saved connections and available instances in a responsive tree with Super Agent above them. Give configuration, tests and history their own controls. Support selecting targets by name and preserve aliases, credentials, drafts and existing Feishu gates. Show paused and unconfigured connections honestly. No site-wide redesign.

Use IBM ContextForge 0506b67be mcpgateway/services/a2a_protocol.py and test_a2a_v03_task_state_e2e.py as the reference for synchronous A2A 0.3 message/send over private loopback HTTP JSON-RPC. Keep instances in the same JVM, with no required external gateway or public execution endpoint. Preserve routing, lane isolation, attachments, knowledge, error handling and QA. Verify the wire with mock Claude, no real messages. Test compiled UI at desktop and mobile. Review KB provenance and only remove confirmed test fixtures with backups.

## Verification
The protocol-only diagnostic sends a local ping to an existing non-Router ID. Include paused instances without activating them. Assert the configuration and QA count remain unchanged. Test missing IDs and the Router itself.
