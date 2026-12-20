# Nexo UI Design Baseline

This document records the Stage 3 read-only design baseline. It is a constraint
for later UI work, not permission to reskin existing screens. Changes stay within
the requested page and component scope, preserve current behavior, and keep both
existing skins available.

## Controls and touch targets

- Reuse the existing design tokens and components before adding a new style.
- Keep the established button height and hit area consistent across a page. The
  visible button may be compact, but the interactive hit target must remain at
  least the platform touch minimum (48 dp where a new target is needed).
- Keep icon-only actions as icon buttons with a tooltip/content description. Do
  not replace familiar icons with text-only rounded controls.
- Use `tnum` for numeric values, counters, prices, timestamps, and other columns
  that need stable digit alignment.
- Use `NexoSingleLineText` for labels that must stay on one line. Provide an
  ellipsis or another existing overflow treatment rather than allowing text to
  change the control's height.

## Dialogs

Nexo uses five dialog purposes. New dialogs must choose one purpose and follow
the existing component, action order, dismissal, and state-restoration behavior:

1. **Confirm**: a short, reversible decision with explicit cancel and confirm.
2. **Destructive confirm**: an irreversible or high-impact action with explicit
   risk wording and a distinct destructive action.
3. **Input**: a small, focused value entry with validation and an explicit save
   or apply action.
4. **Selection**: choose one option from a bounded set, preserving the current
   value and closing after a valid choice.
5. **Progress/status**: show an in-flight or completed operation, with cancel,
   retry, or close only when that operation supports it.

Do not use a dialog as a substitute for a page, nest dialogs, or silently treat
an error as success. Dialogs must remain isolated to the owning route/session.

## Notifications and refresh

- All user-visible notifications leave through the app's existing notification
  outlet. Feature code emits a semantic event/state; it does not create an
  unrelated toast, notification channel, or duplicate delivery path.
- Notification content must respect the current conversation/session and the
  selected quiet or do-not-disturb policy. Deduplication and expiry remain the
  responsibility of the existing outlet.
- A background completion may update the owning screen through its state flow,
  but must not write directly into the primary chat transcript.

## Motion and refresh-rate policy

- 120 Hz-specific motion is gated by the device/display capability and the
  existing power/performance policy. Unsupported displays use the same behavior
  at a lower refresh rate.
- Do not force 120 Hz, keep an always-on animation loop, or add a new polling
  timer merely for visual polish. Prefer state-driven and lifecycle-aware
  animation with cancellation on pause/disposal.
- Performance changes must preserve content, touch behavior, accessibility, and
  the current skin.

## Skins and customization

- Keep both existing Nexo skins functional and selectable. A new component must
  resolve colors, typography, shapes, and elevation from the active skin tokens.
- Preserve the existing DIY slider/customization path. Do not replace it with a
  fixed preset, remove its value persistence, or make it depend on one skin.
- Do not perform a global icon replacement, broad typography rewrite, or
  unrelated screen restyling as part of a local feature change.

## Scope and verification

Before merging a Stage 3 UI change, check the affected route in both skins and
at narrow and normal widths. Verify loading, empty, error, disabled, long-text,
dialog, notification, and back/restore states where applicable. Confirm that
button heights and hit areas remain stable, numeric columns use `tnum`,
single-line labels do not reflow controls, and any 120 Hz path is capability
gated.

## Stage 3 UI module ownership (Route A)

- New shared design-system primitives belong in `:ui-foundation` only. This includes the `NexoIcons` facade, `NexoSingleLineText`, the 28/32/40 dp button primitives with their touch targets, right-aligned `tnum` columns, the five compact floating dialog patterns, and the shared Toast/Snackbar host. Do not add shared foundation controls under `:app/ui`.
- New or substantially rebuilt business UI panels belong in their responsibility-matched `:ui-*` module. Artifacts preview, project-mode three-tab workbench, in-chat browser trace stage, proactive rich-media presentation, provider right-aligned rows, incremental Markdown, and metrics views use `:ui-chat`, `:ui-providers`, `:ui-automation`, `:ui-terminal`, `:ui-capabilities`, `:ui-markdown`, `:ui-metrics`, or `:ui-foundation` as appropriate. `:app/ui` remains a thin shell for state-flow wiring and callback injection.
- Existing legacy pages under `:app/ui` are changed in place only for the requested focused correction or slimming. Stage 3 does not trigger a broad move or file split. The final Stage 3 review must show a net decrease in `:app/ui` source lines and zero new `checkNexoArchitecture` exemptions.

## Milestone review mailbox

Before moving from one Stage 3 milestone to the next, perform a read-only check of `F:\NEXO\_safety\stage3\REVIEW_NOTES.md`. If it exists and contains an `[OPEN]` item, verify that item against the source, fix confirmed issues, and annotate the same item with `[FIXED <commit>]` before continuing. A missing file or a file with no `[OPEN]` items allows normal progression.
