# UI skills review A: interface, accessibility, layout, typography, colours (2026-12-19)

Source: reviewer agent af91413ee53c78b4a (sonnet, read-only, reviewed the main checkout at about 8e85c42). Its report was blocked by the usage limit; this file is rebuilt from its hand-back message, so file:line references are the agent's and were not rechecked. Nothing was run on a device.

Skills invoked: better-interface, better-accessibility, better-layout, better-typography, better-colors.

## Contrast (recomputed from colors.xml and values-night/colors.xml)
All pairs the palette generator protects pass WCAG: on_surface 15.4-17.1; muted 5.4-7.6; on_accent on accent 6.3-7.7.
Thin: muted on accent_container 4.67 light / 4.81 dark; accent on accent_container 4.62 dark; network marks on bubble_out 4.56-4.58.
FAIL: accent_container on surface 1.34 light / 1.58 dark. It is the default focus highlight, so it is no focus cue.

## Earlier findings now fixed
Login forms scroll; chat-list header capped at 35% of screen height and toolbar wraps; RTL on in manifest; `Halts.kt` maps most raw engine codes; empty states on chat list, suggestions, scheduled; composer stacks buttons at font scale 1.3+; muted solved against accent_container; folder rules UI exists.

## Earlier findings still open or partial
- Raw engine text remains: `Notifier.kt:184`, `ChatListActivity.kt:219`, `TelegramLoginActivity.kt:102`, `BackupActivity.kt:258`, `ScheduledActivity.kt:55-57`.
- Hard-coded strings; `BackupActivity.kt:246`, `ScheduledActivity.kt:50`, `Organising.kt:64` ignore the 12/24 h setting.
- Long-press actions have TalkBack custom actions but no cue for sighted users.
- "All" tab and "Everything" chip overlap.
- Several fields hint-only.
- Sender names reuse network colours.
- Theming is painted by an inflater factory, not a theme attribute.

## New findings, most important first
1. A1 `SettingsKit.kt:72,88`: radios and switches painted as filled accent buttons; selected state probably invisible (not verified by screenshot).
2. A2 No pressed or focus state on chips, folder tabs, icon choices, reaction cells (`ChatListActivity.kt:345`, `FolderTabs.kt:388`, `FolderEditor.kt:185,370`, `ThreadMessageMenu.kt:82`); keyboard focus falls back to the 1.3:1 highlight.
3. I-5 `ScheduledActivity.kt:87,93`: deleting a scheduled message has no confirmation and no undo.
4. A4 No live regions on backup status, Telegram login status/error, login progress, recording timer, search note.
5. A3 `SettingsKit.kt:54` sets contentDescription on EditTexts, so TalkBack never reads typed hex values.
6. A5 Four fields without accessible name: `ScheduledActivity.kt:99`, `ThreadPersonMenu.kt:168`, `StepForm.kt:55` (PIN), chat search.
7. I-1 `chat_list.xml:37-132`: up to eight identical filled accent buttons, no primary action.
8. C2/L9 XML text and window colours come from the default palette, so most screens mismatch a custom accent.
9. L1 Window insets ignore the display cutout; code copied in four places.
10. L2/L3 No width caps for landscape/tablet; header scroller has no scroll cue.
11. L4 `message.xml:347-378`: media button row clips inside a bubble at larger fonts.
12. T1 No line height set anywhere; one edit in `type.xml` covers every screen.
13. I-3 Every screen announces "Unified messenger" as its window title.
14. I-2 Accent preset buttons all look the same.
15. C3 The red preset has the same hue as `danger`.

About 15 minor and 5 nit items (dialog titles, label-in-name mismatch, small tap targets, heading marks, spacing, tabular numbers, typographic punctuation) were mentioned but not listed in the hand-back.

Not verified: TalkBack reading order, RTL appearance, landscape behaviour, visuals of findings 1-2.
