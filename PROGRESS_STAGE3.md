# Nexo v2.0 Stage 3 Progress

Scope follows the approved Stage 3 prompt in U1→U6 order. Existing skins, DIY customization, and Stage 2 core paths remain in scope constraints.

## Startup gates

- Stage 2 S1–S6 commits verified in `git log` through `5b6eafe8`.
- Initial tracked worktree was clean before Stage 3 changes. Existing untracked `docs/review/` is preserved and excluded.
- Root `DESIGN.md` added with the Stage 3 UI baseline.

## U1 · Backend safety, toolchain, icon dependency

Status: ready to commit

Changes:
- [x] Conditional Magpie privacy startup key.
- [x] Download foreground notification fallback preserves cancellation and FGS restrictions.
- [x] Snapshot deletion requires explicit evidence, with regression coverage.
- [x] WorkBuddy model catalog merge and fallback refresh.
- [x] File transfer/archive quota audit and streaming changes.
- [x] Prompt system priority adjustment with policy boundary tests.
- [x] Toolchain/Miuix compatibility decision and validation (kept cached Miuix 0.9.4 and current AGP/Kotlin/KSP because the requested RC/toolchain versions are not available in the local dependency cache).
- [x] Architecture/runtime gates and affected tests.
- [x] Local milestone commit: `2355691d`.

Evidence:
- `:core-store:testDebugUnitTest --tests ...ConversationDaoTest` passed.
- `:agent-local-model:testDebugUnitTest --tests ...MagpiePrivacyTest` passed.
- Evidence: WorkBuddy host tests and ARM64 build passed in `F:\NEXO\_safety\stage3\u1-magpie-host.log`; comprehensive Gradle gates passed in the prior verification run (1056 actionable tasks, BUILD SUCCESSFUL). Miuix and material-icons-extended removal remain deferred because the local cache lacks the requested toolchain and the existing 234-file icon surface requires a dedicated compatibility migration.

## U2 · 120Hz rendering and streaming

Status: not started. JVM/Compose and PHY110 visual evidence pending.

- Changes: `ui-markdown/StreamingGfmParser.kt` reuses the latest identical streaming snapshot to avoid duplicate AST/projection/document work. Existing `NexoAnimationGate` foreground/lifecycle and animator-scale gating was reviewed and retained.`n- Evidence: `:ui-markdown:testDebugUnitTest --tests io.github.mangi.nexo.ui.markdown.UiMarkdownModuleTest` passed. JVM evidence only. PHY110 120Hz, glass, wallpaper, particles, and physical performance remain unverified.`n- Local milestone commit: pending.`n`n## U3 · Settings and notification consolidation

Status: not started. JVM/Compose and PHY110 visual evidence pending.

## U4 · Overlay and virtual display

Status: not started. JVM/Compose and PHY110 visual evidence pending.

## U5 · Artifacts, project mode, proactive presentation

Status: not started. JVM/Compose and PHY110 visual evidence pending.

## U6 · Authentication, settings wiring, Stage 2 capability entries

Status: not started. JVM/Compose and PHY110 visual evidence pending.

## Review mailbox

- Before each U1→U2→U3→U4→U5→U6 transition, check F:\NEXO\_safety\stage3\REVIEW_NOTES.md for [OPEN] items and resolve confirmed items before proceeding.

## Evidence policy

JVM, Robolectric, and Compose tests are recorded separately from real-device PHY110 checks. 120Hz behavior, glass rendering, fluid cloud presentation, virtual display appearance, and physical-device performance remain unverified until tested on PHY110.




