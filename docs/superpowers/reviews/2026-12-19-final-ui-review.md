# Final UI review, branch `ui-build` (head 9a66dc7), 2026-12-19

Scope: the Android Views UI under `android/app/src/main` (layouts, tokens, `PaletteGenerator`, chat list, thread, folder tabs and editor, settings, banners, login forms). Read-only: code, layout XML and resources only. No emulator, no screenshots, no gradle. Checked against `plans/2026-12-18-ui-design.md` (decisions 1 to 6 and the accessibility rules) and `plans/2026-12-18-folders.md`.

Skills run: `better-interface` loaded. The other domain skills (accessibility, layout, writing, typography, colors, ui, motion, break-ui, mobile-native) were not invoked separately; their checks were applied by hand from the plan's rules, so none of those domains is marked fully "clear". `mobile-native` is web-only and does not apply.

Project docs found: the two plans above. No CONTRIBUTING, CLAUDE.md or design-system doc was read.

## Verdict

The token layer and the contrast work are strong. Every key pair I computed passes, and the theme, accent, network-mark, badge, delivery-state and unsent-bubble work is careful and not colour-only. The weak points are structural. Screens that cannot scroll, a chat-list header that grows without limit, RTL switched off at the manifest, no empty states, and raw internal strings shown in error banners. Fix the four criticals before calling the UI done.

## Contrast, computed from `values/colors.xml` and `values-night/colors.xml` (WCAG 2.x)

| Pair | Light | Dark | Rule | Result |
|---|---|---|---|---|
| on_surface / surface | 17.05 | 15.43 | 4.5 | pass |
| muted / surface | 6.25 | 7.62 | 4.5 | pass |
| muted / surface_container_high | 5.36 | 5.65 | 4.5 | pass |
| muted / bubble_out (= accent_container) | 4.67 | 4.81 | 4.5 | pass, thin |
| accent / surface (tab, section header, text button) | 6.24 | 7.31 | 4.5 | pass |
| accent / accent_container | 4.67 | 4.62 | 4.5 | pass, thin |
| on_accent / accent (filled button, unread pill) | 6.30 | 7.74 | 4.5 | pass |
| on_accent_container / accent_container | 12.56 | 8.75 | 4.5 | pass |
| on_danger_container / danger_container (banners) | 12.89 | 10.65 | 4.5 | pass |
| danger / surface | 6.79 | 6.61 | 4.5 | pass |
| on_bubble_in / bubble_in | 14.63 | 11.45 | 4.5 | pass |
| outline / surface (control edge) | 3.58 | 4.15 | 3.0 | pass |
| outline / surface_container_high (disabled button, pill edge) | 3.07 | 3.08 | 3.0 | pass, thin |
| network_* / surface (worst: telegram light) | 6.11 | 7.26 | 4.5 | pass |
| network_* / bubble_out (worst: telegram light, messenger dark) | 4.56 | 4.58 | 4.5 | pass, thin |
| bubble_in / surface (bubble edge) | 1.17 | 1.35 | none | no outline, see M3 |

Worst cases from a port of `PaletteGenerator.generate` (same maths, run in a scratch script) for extreme accents:
- Yellow, green, cyan and lime in the dark theme give `muted` / `accent_container` of 3.6 to 3.7. In the light theme green gives 4.43. `muted` is only solved against the four surfaces, not against `accent_container` (which is `bubble_out`).
- `ThreadRows.metaColour` (`ThreadRows.kt:124`) falls back to the bubble text colour, so the thread is safe today. See M1.
- White (light) and black (dark) accents shift by more than 0.5 lightness and are refused, as designed.

## Critical

**C1. The login step form cannot scroll, so fields and buttons are unreachable at 200% font or with the keyboard open.**
- `LoginActivity.kt:176` adds `Ui.form(...)` straight into `login_container` (`res/layout/login.xml:17-21`, a bare FrameLayout). `res/layout/telegram_login.xml` is a plain LinearLayout with 3 EditTexts, labels and buttons and no ScrollView. `WhatsApp` is the only login that scrolls (`whatsapp_login.xml:17`).
- `Screen.kt:46-49` pads the content by the IME height, so with the keyboard up the available height is about 300 dp or less. A step with 2 to 3 fields plus a submit button at 200% font overflows with no scroll.
- Scenario: Instagram or Messenger step with two fields, font scale 2.0, keyboard open. The submit button is off screen and cannot be reached, so a task is blocked.
- Fix: wrap `login_container`'s child in a `ScrollView` (`fillViewport=true`) inside `Ui.form`. Do the same for `telegram_login.xml`'s root. Also check `new_chat.xml`, `link.xml`, `suggestions.xml` and `scheduled.xml` the same way. Only the ListViews in them scroll.

**C2. The chat-list header grows without limit and is not scrollable, so the list can shrink to nothing.**
- `res/layout/chat_list.xml:7-134`. Above the `ListView` (weight 1, `:214`) sit banners, notice, the toolbar row, up to 5 stacked full-height buttons (`log_in_telegram`, `add_instagram`, `log_in_instagram`, `new_chat_telegram`, `add_whatsapp`, plus runtime `Link X` and `Reconnect X` buttons, `ChatListActivity.kt:279-324`), the search field, folder tabs and the filter chips. The LinearLayout is not in a ScrollView.
- Scenario (fresh install with the Telegram, Instagram and WhatsApp prompts, `allow_background` showing, large font): the header is about 48 dp x 8 plus banners, roughly 450 dp at 100% and past the screen at 200%. The chat list gets zero height. Halted network adds 1 to 3 danger banners on top.
- Fix: put everything above the list into the list's `addHeaderView` (a header scrolls away with the rows), or wrap the setup prompts in a collapsed "Set up" section. At minimum cap the header with a `ScrollView` of `maxHeight` about 40% of the screen.

**C3. RTL is switched off for the whole app, and the thread code assumes it is on.**
- `AndroidManifest.xml:17` `<application>` has no `android:supportsRtl="true"` (grep across `android/` finds none). The default is false, so Arabic or Hebrew locales render left to right.
- Worse, `ThreadViews.kt:92` reads the locale's `layoutDirection` and `radii()` (`:55`) flips the bubble corners for RTL, while `Gravity.END/START` and the views stay LTR. In an RTL locale the tails point the wrong way.
- Also hard left/right: `res/layout/thread.xml:38-39` (`paddingLeft/Right` on `via`), `ChatListViews.kt:56-75` (FlowRow uses `paddingLeft/Right` and a manual RTL branch, fine once RTL is on).
- Fix: add `android:supportsRtl="true"`, change `paddingLeft/Right` to `paddingStart/End`, then screenshot the list, thread and tabs in a pseudo-RTL locale (`en-XB` / `ar`). The decision-2 accessibility rules list RTL, so this is a plan item, not polish.

**C4. Raw engine codes and exception text are shown as the whole error, with no way forward.**
- `Screen.kt:91` shows `"Stopped: $code. Nothing more is sent to $label."`. `code` is an engine string. `Screen.kt:104` shows `error.message ?: error.toString()` (can be a Java class name or a Go error chain). `ChatListActivity.kt:305` does the same per network, and `FolderEditor.kt:302` falls back to `toString()`.
- The halt banner names no action: only Telegram and Instagram have a login button near it. Messenger's recovery (reconnect, log in again) is not named in the text.
- Scenario: a halted Messenger with an unfamiliar code string. The user sees an opaque word and nothing to press.
- Fix: map known codes to a sentence plus the next step ("Messenger needs you to log in again. Tap Log in."), and keep the raw code in a smaller second line or behind the Log screen. Show a generic "Something went wrong. Try again, or open Log for details." for unmapped exceptions.

## Important

**I1. Horizontal strips with no scroll cue hide controls, including Settings and Folders.** (escalation trigger)
- The toolbar row `chat_list.xml:17-77` holds up to 8 wrap_content buttons (about 800 dp wide), scrollbars off. `Folders` and `Settings` are the last two, off screen on any phone. The filter chips (`:141-198`) and `FolderTabBar` (`FolderTabs.kt:74`, 6 or more folders) scroll the same way. The accent presets row (`SettingsActivity.kt:194`) too.
- Fix: for the toolbar, move rarely used actions (Backup, Log, Folders, Settings) behind one "More" or an overflow dialog, and keep New chat and Same person? visible. For the others show a fade or half-clipped last item. A half-visible tab is the cheapest cue: do not pad the end so the last visible item always cuts.

**I2. No empty states anywhere in the chat list.**
- `ChatListActivity.kt:87-90` sets an adapter and no empty view. `ChatRows.sections` (`ChatRows.kt:329`) returns an empty list. There is no text for: no accounts yet, a folder with nobody in it, filter Unread/Snoozed/Requests with no result, a halted network with no chats.
- `search_note` covers search only ("Nothing found", `ChatListActivity.kt:439`).
- Fix: one `TextView` empty view per case with the next step: "No chats yet. Log in to a network above." / "Nobody is in Work. Long-press a chat and choose Add to folder." / "Nothing unread." Announce it politely.

**I3. "All" appears twice and two rows of tab-like controls stack.**
- Folder tabs begin with "All" (`FolderTabs.kt:45`) and the filter chip row begins with "All" (`chat_list.xml:153-160`). Two tab-style rows, two meanings (folder vs filter), a screen reader reads "All" twice and the sighted user must guess which one scopes the other.
- Fix: rename the chip "Everything" or drop the "All" chip and make a second tap on the active chip clear it; or move the filters into the search field's menu. Give the folder row a visible label only when 2+ folders exist.

**I4. The composer row has no room at 200% font.**
- `thread.xml:170-205`: `+`, a weighted EditText, `Mic` and `Send` as wrap_content text buttons in one row. At 2x with a 360 dp screen the buttons take about 300 dp and the field about 50 dp or less. The `Mic` button is a word, not an icon.
- Fix: stack `Mic` and `Send` icon-first buttons (or let the row wrap at `fontScale > 1.3`), and keep the EditText at least 120 dp wide.

**I5. The 3:1 and 4.5:1 guarantees stop at the generator.** `muted` is not solved against `accent_container`.
- See the table: dark, yellow / green / cyan / lime accents give 3.6 to 3.7. Today only the thread's `metaColour` guards it; any new use of `muted` on `bubble_out` or `accent_container` (the row ripple `ChatListViews.kt:187`, hints, a future pinned strip) fails silently.
- Fix: add `accentContainer` to the `against` list for `muted` in `PaletteGenerator.generate` (`PaletteGenerator.kt`, the `muted = solve(...)` line), then extend `PaletteResourcesTest` with the extreme-accent matrix the plan's step 8 asks for.

**I6. Folder rules from the folders plan have no UI.** The plan (Design 1, 2, 8) specifies rule folders (network, groups only, unread only, requests, exclude muted) and an exclusion flag. `FolderEditor.kt:225-300` has only a name and an icon. If the engine supports rules, they are unreachable. If the owner decided against them, update the plan. Also "Add to folder" is reachable only by long-pressing a row (`ChatListActivity.kt:337-346`), which has no visible cue (see I7).

**I7. Actions hidden behind long-press with no cue.** Row organise (pin, snooze, folder), message menu (`ThreadActivity.kt:1155`), and scheduling by long-pressing Send (`:217`). TalkBack lists long click, but a sighted keyboard-less user has no hint. Fix: an "Actions" custom accessibility action with a label on each, a first-run hint line, and a visible Schedule item in the Send long-press hint (`tooltipText`).

**I8. The halted network's recovery relies on colour and position.** The halt banner is `App.Banner.Danger` bold (`banner.xml:4-11`); it is worded, so colour is not the only sign, which is good. But `Reconnect` (`banner.xml:21-26`) is a free-floating wrap_content button below the banners with no association. Put it inside the banner row, same width, so the stop and its remedy read as one unit. (Item is partially covered by C4.)

**I9. Hard-coded English everywhere, no `strings.xml`.** `res/values/` has no strings file; every label is a literal in layouts or Kotlin (`android:text="Log in"`, `"Stopped: $code"`, …). No localisation, no pluralisation (`"$unread unread"`, `"1 chat"`/`"N chats"` hand-rolled), time uses `Locale.US` `HH:mm` (`ChatListActivity.kt:255,310`) regardless of the user's 12/24-hour setting. Not a blocker for a personal app, but the plan's RTL goal implies translation. Fix: extract to `strings.xml` with plurals, and use `DateFormat.getTimeFormat(context)`.

## Minor

**M1. Error banner states a made-up number.** `ChatListActivity.kt:256` says "It connected 3 times in the last hour." as a constant, whatever happened. If this is the throttle limit, say "Messenger limits reconnects to 3 an hour." Otherwise take the real count from the state.

**M2. Row image always says "Profile picture".** `chat_row.xml:15` gives every avatar the same description. It repeats on every row in TalkBack. Set `importantForAccessibility="no"` (the name is next to it).

**M3. Bubble boundary relies on position, not contrast.** `bubble_in` / `surface` is 1.17 light, 1.35 dark; `bubble_out` / `surface` 1.34 and 1.58. Text is readable and from-me/from-them is told by side, so this passes WCAG 1.4.11 (text identifies the container). Only unsent bubbles get an outline. Consider a 1 dp `outline`-tinted edge for `bubble_in` in light mode if bubbles look washed out on a picture background (unverified).

**M4. Folder tab shows the unread count, never the muted count.** `FolderTabs.kt:53` visible text is `Name (3)`; muted-only counts are spoken but not drawn (`:51`). Sighted users cannot see them. Draw a muted "(+2)" in `muted`, or drop the muted count from the spoken name for parity.

**M5. "Add to folder" dialog title when unticking.** `ChatListActivity.kt:361` titles the dialog "Add X to a folder" but each tick can also remove. Use "Folders for X". `FolderEditor.kt:120-123` counts people but labels them "chats" (the plan says membership is per person): "1 person" / "N people".

**M6. Move up/down disabled buttons are dimmed with an outline only.** `FolderEditor.kt:165-186`: a disabled button is muted text on `surface` plus a `surface_container_high` stroke (1.17 against the page). It reads as "no button" which is acceptable, but a screen reader says "dimmed" only; fine. Consider hiding the first Move up instead of dimming (nit-level).

**M7. Smooth scroll ignores reduced motion.** `ThreadActivity.kt:605` `list.smoothScrollToPosition(index)` (jump to a quoted message) is not gated by `Motion.reduced`, unlike the tab bar (`FolderTabs.kt:143`) and thread arrivals. `Motion.reduced` (`FolderTabs.kt:59`) only checks `ANIMATOR_DURATION_SCALE == 0`, which is what the system "Remove animations" switch sets. Use `setSelection(index)` when reduced.

**M8. Hint-only fields.** `telegram_login.xml:37-58`, `new_chat.xml:55,92`, `chat_list.xml:130` rely on `hint`, so the label vanishes while typing. The plan's `Ui.form` login fields too. Add a visible label above each, or use a floating label. The search field is the one acceptable case.

**M9. `contentDescription` that differs from the visible word.** `thread.xml:180` "Attach, +" and `:197` "Mic, record a voice message". These contain the visible text (so Voice Access works) but "Attach, +" reads badly. Use "Attach a file" and put the words in `text`.

## Nit

- N1. Sender colour in groups (`ThreadRows.kt:116-121`) picks from the accent and the four network colours by name hash. With network colours off, a sender can look "Telegram blue" in a WhatsApp chat. Pick from a neutral set when `networkColours` is off.
- N2. Candidate set for sender colour changes size per bubble ground (`candidates.size`), so a name can change colour between the light/dark themes or after a background change. Hash into the full list first, then fall back.
- N3. `ChatListActivity.kt:366` / `FolderEditor.kt` use `AlertDialog` with `showThemed` (a workaround that repaints twice, `Ui.kt:342-359`); the first frame can flash the default dialog surface (unverified).
- N4. Spacing: `chat_list.xml:126-133` search field and `:200` note have no horizontal margin, so the field runs edge to edge while chips have `space_s`. Align the left edge (16 dp).
- N5. `type.xml` has `Caption` at 12 sp as a floor and row network line, time and badges all use it. At 200% that is 24 sp, fine; at 100% it is the smallest text in the app carrying meaning (network name). Consider 13 sp.
- N6. Translucency (plan decision 1, "a little translucency on bars and sheets") is not built (`grep` for blur or alpha finds none in layouts). Nothing to fall back from, but also no depth; the reduced-transparency rule needs no code today. Remove the line from the plan or build it with the fallback.

## What passes (checked, no finding)

- Tokens: `colors.xml` and the night file are generated and tied to `PaletteGenerator` by `PaletteResourcesTest`. Spacing, radii, `touch_min` 48 dp and a type scale in sp exist and layouts use them (no stray dp/sp literals in layouts apart from the tokens).
- 48 dp: base `App.Button`, `App.Chip`, folder tabs (`FolderTabs.kt:103-104`), radios, switch, icon picker, folder editor buttons and `Ui.floor` all enforce it.
- Colour never alone: unread is bold plus an "Unread" pill; network is a letter plus the name; chosen chip is filled and bold with `stateDescription`; chosen tab has a 3 dp bar plus bold; delivery state is icon plus word; unsent is an outline plus a word; disabled buttons are outlined and muted.
- Large text: row badges wrap (`FlowRow`), the code is 32 sp and wraps, thread bubbles cap at 85% width, folder editor buttons wrap in a `FlowRow`, `window insets` are applied (`Screen.kt:46`).
- Motion: only the new-message arrival and chip fade (`ThreadViews.kt:185-214`), both gated by `Motion.reduced`; none on keyboard actions or the list, as plan step 7 says.
- Banners are live regions (`banner.xml`), the folder tab list has collection and tab roles, the unread count is in the spoken name, and reordering has non-drag buttons, as the folders plan requires.
- Delete folder asks first (`FolderEditor.kt:206-211`) and says the chats stay.

## Worst-case data walk

- Very long name: row name is 1 line, ellipsised, full name only in the thread title (acceptable). Tab name capped at 280 dp, ellipsised, spoken in full. Folder editor card wraps. Thread title (`thread.xml:15-22`) has no `maxLines` and wraps, which could push the list down; cap at 2 lines.
- No folders: tab bar hidden (`ChatListActivity.kt:495`); chips and list work. No empty text (I2).
- Many folders: scrolls, auto-centres the chosen tab, no cue (I1).
- Halted network: banners stack (C2), raw code (C4), danger banner is bold with words (good).
- RTL: off (C3).
- 200% font: C1, C2, I4 break first; row, badges, tabs and buttons hold.
- One-letter or empty names: `UNNAMED` fallback exists (`ChatListViews.kt:166`). Emoji and non-Latin names are left to the platform.

## Unverified: needs a device screenshot or a run

1. Real height of the chat-list header on a 360 x 640 dp screen at 1.0x, 1.5x and 2.0x font, with the logged-out prompts showing (C2).
2. Whether the login step form scrolls anywhere I could not see (a `ScrollView` set in `LoginActivity` before line 176) and the IME case (C1).
3. RTL rendering: list, thread tails, tab bar, FlowRow, compound-drawable side (C3).
4. Composer width at 2.0x font (I4); thread title and "More" button at 2.0x.
5. Light-mode bubble separation on a picture background and with the dimming layer (M3).
6. Network marks (ring and letter) legibility at 12 sp against `surface_container_high`, with network colours on and with a custom colour near the limit.
7. Dialog first-frame flash (N3) and the dialog list painting under `showThemed`.
8. TalkBack reading order of a row (avatar, name, network line, preview, badges, time) and the tab list announcement "Work, 3 unread, Tab, selected, 2 of 4".
9. What `code` strings the Go engine can emit in the halt banner (C4); I did not read the Go side.
10. Dark and light status and navigation bar icon colours on the real device (`windowLightStatusBar` via `bools.xml`).
11. Whether any instrumented test already covers the extremes the plan's step 8 names (accent matrix for `muted` on `accent_container`; reduced transparency has nothing to test yet).
