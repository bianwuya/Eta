# Official 4.0 with portable backups

Source baseline: `Mangi-11/Eta` main `33be0314b1cbbfdc93504b26425d48f937b9db80`.

The user selected official behavior for all features except backups on 2026-12-02. This branch starts directly from that official commit. Previous personal runtime, GUI, image, compaction, account UI, chat-layout and long-screenshot changes are not included.

The retained addition is the existing portable backup workflow, adapted from personal source `3a3d84cb219a3d7a65cb2d485a26a4d456d5a5cb`:

- Full or selected-category export: data, Skills, custom subagents, settings, image settings and MCP.
- Password encryption for sensitive categories; integrity validation before restoring.
- Preflight checks and rollback before data commit; post-commit failures are reported separately.
- Existing local Codex providers, models and credentials remain outside portable replacement.
- Official JSON import/export keeps its existing default behavior.

Container version 2 reads version 1 and 2. Older version 1 readers reject version 2 explicitly. Legacy settings and personal image-profile payloads imported from an old package are retained as private compatibility data and can be exported again. Retired personal settings are not applied to official runtime behavior. Legacy image connections are not enabled or converted by guessing.

Official image settings are restored disabled, without linked provider IDs or the destination device's prior image keys. Authorization must be configured again. Existing old personal image preferences are not automatically migrated merely by installing this version.

Production changes include the backup repository, portable backup implementation, backup screen and its restore callbacks in `AgentAppRoot`/`AgentAppState`. A subsequent upgrade fix adds a one-time credential-storage adapter at `ProviderCredentialRepository`: the previous personal version stored the selected Codex account in a separate slot, while official 4.0 reads the provider's default slot. The adapter decrypts and re-encrypts only the explicitly selected legacy account after identity checks, keeps all legacy slots and index data, and never replaces an existing official credential. Durable markers prevent later logout or deletion from reviving an old account. Other official behavior, including its single-account UI, remains unchanged.

Build, tests, signing and phone-copy receipts are stored outside this repository under `F:/eta/07-构建与运行日志/eta4-upgrade-20261202/` and `F:/eta/07-构建与运行日志/eta4-codex-migration-20261202/`. This document does not claim those steps have passed.
