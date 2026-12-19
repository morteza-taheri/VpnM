# Repository conventions

## Mandatory physical Auto Connect protocol testing

Before performing, delegating, or reporting any physical VPN protocol test through Auto Connect, read and follow both documents:

1. **Mandatory gate:** [docs/AUTOCONNECT_PROTOCOL_TEST_MANDATE.md](docs/AUTOCONNECT_PROTOCOL_TEST_MANDATE.md)
2. **Detailed test procedure:** [docs/PHYSICAL_AUTOCONNECT_PROTOCOL_TEST_PLAN.md](docs/PHYSICAL_AUTOCONNECT_PROTOCOL_TEST_PLAN.md)

The protocol-selection requirement is strict: before testing OpenVPN UDP, explicitly select/enable OpenVPN UDP in Auto Connect's own protocol-selection/priority settings. Before testing OpenVPN TCP, explicitly select/enable OpenVPN TCP there. Apply the same rule to SSTP, SoftEther, and every other protocol. Isolate non-target protocols where the UI permits it, capture the settings, and verify the actual protocol used on every attempt. A fallback to another protocol is not a pass for the requested protocol. Never substitute manual server/profile selection for the app's real Auto Connect flow.

## Commit messages

- Documentation-only changes (plan docs, AGENTS.md, README, etc.) in the **parent (root) repo** must have a `[skip ci]` prefix in the commit subject, e.g. `[skip ci] Update SoftEtherClient submodule: ...`.
- This applies to commits that update the `SoftEtherClient` submodule pointer when the submodule change is doc-only. Doc-only commits inside the `SoftEtherClient` submodule itself may also use `[skip ci]` when they would otherwise trigger CI.
- Code changes must NOT use `[skip ci]`.

## Prompt files

- When asked to create a prompt file for copy/paste purposes (e.g. a kick-off prompt to feed to another agent), place it in a **temp folder** (`/tmp/opencode`), not in the repo.
