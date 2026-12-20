# UI skills review B, 2026-12-19

Scope: Android Views UI in the main checkout, `android/app/src/main` (layouts, `values*`, Kotlin screens). Read-only: no Gradle, adb or emulator; nothing was run. Every finding is from reading code and layouts, so anything about how it looks on glass is marked "Not verified".

Note on the code reviewed: this review worktree's base is older than the main checkout (no `strings.xml`, `dimens.xml` or `HeaderScrollView`). I reviewed `/home/sool/unified-messenger/android/...`, the code the previous UI review was run against after its fixes. Paths below are relative to `android/app/src/main/java/dev/quemachine/unifiedmessenger/` (written `K:`) and `android/app/src/main/res/` (written `R:`). Tests named are in `android/app/src/androidTest/.../`; they were read, not run.

Skills invoked, each through the Skill tool: better-ui, better-writing, emil-design-eng, apple-design, break-ui, mobile-native, ask-sonner, codebase-design.

Severity: critical (task blocked or data lost), important (clear defect most users hit), minor, nit.

## 0. Previous reviews: what is still open

Source: `2026-12-19-final-ui-review.md` (ids C1..N6) and `2026-12-19-thermo-review.md` (UI-structure items).

| Old id | Subject | State now | Evidence |
|---|---|---|---|
| C1 | Login forms cannot scroll | Fixed | `K:Ui.kt` `Ui.form` wraps in ScrollView; `K:StepForm.kt` last lines; `R:layout/telegram_login.xml` is a ScrollView; `ScrollSafeTest` |
| C2 | Chat-list header unbounded | Fixed, with a caveat (B7) | `R:layout/chat_list.xml:7` `HeaderScrollView`, cap 35% |
| C3 | RTL off | Fixed | `AndroidManifest.xml:21 supportsRtl`; `RtlTest`; `FlowRow` RTL branch |
| C4 | Raw codes as the whole error | Mostly fixed | `K:Halts.kt` maps codes, adds a "Details:" line. Still raw in 4 places (W2, W3, W9) |
| I1 | Toolbar scrolls sideways | Fixed | `FlowRow` plus "More"/"Less" panel with `stateDescription` |
| I2 | No empty states | Fixed for the chat list (`ChatListController.emptyText`). Open for Scheduled, Suggestions, Log, Search (W9) |
| I3 | "All" twice | Mostly fixed: chip says "Everything", tab says "All". Two tab-like rows still stack (nit) |
| I4 | Composer at 200% font | Fixed for fontScale >= 1.3 (`ThreadComposer.fit()`). Still four words as buttons (A1, A2) |
| I5 | `muted` not solved against accent_container | Not checked (generator, not UI layer). Assume open |
| I6 | Folder rules have no UI | Fixed (`FolderEditor` "Put people in automatically") |
| I7 | Long-press has no cue | Half fixed: screen-reader actions exist (`Ui.longPressAction`). No visible cue. Open (B5) |
| I8 | Reconnect floats loose | Partly: `banner.xml` button is full width but still separate from the banner. Open (nit) |
| I9 | No `strings.xml` | Open: `R:values/strings.xml` holds one plural. Clocks mostly use `Times.hour24` now, four places do not (W6) |
| M1 | Made-up "3 times" | Fixed ("connects again at HH:mm") |
| M2 | "Profile picture" on every row | Fixed |
| M3 | Bubble edge contrast | Open, by decision |
| M4 | Muted count not drawn | Fixed (`+N` span in `FolderTabs`) |
| M5 | Folder dialog title and "chats" | Fixed ("Folders for X", `people_count`) |
| M7 | Smooth scroll ignores reduced motion | Fixed (`Motion.scrollTo`) |
| M8 | Hint-only fields | Mostly fixed (labels, `FieldLabelsTest`). Still hint-only: `K:StepForm.kt:55` PIN, `K:SettingsKit.kt:53` hex fields, `K:WhatsAppLoginActivity.kt:68`, search |
| M9 | "Attach, +" | Fixed |
| N3 | Dialog first-frame flash | Open, Not verified (`Look.factory` + recursive `paintDialogContent`) |
| N6 | Translucency not built | Still not built; nothing to review |
| Thermo 1.2, 1.3, 2.1 | Tree-walk restyle, dialog hack | Addressed by the `Look` factory and `lookKind` attr |
| Thermo 3.1, 3.2 | Chat list and Settings split | Done (`ChatListController`, `SettingsSections`). `ChatListActivity.show/showOthers` still builds views (S4) |
| Thermo 5.3 | Circular assertions | Not checked |

## 1. better-ui (radii, surfaces, optical alignment, icons, images)

**B1. important. Avatars are square, unframed and pop in.** `K:Pictures.kt:46` does `view.setImageBitmap(bitmap)` into `R:layout/chat_row.xml` `picture` (40dp, `centerCrop`). No rounded or circular clip, no 1px pure-black/white 10% outline: a white-background photo on `surface` (#FBFBFC) loses its edge. The network marks beside it are circles (`MarksDrawable`), so two shapes clash in one row. Fix: `clipToOutline = true` with an outline provider of `radius_m` (or a circle) on `picture`, plus a 1dp inset stroke `0x1A000000` light / `0x1AFFFFFF` dark through `foreground`. Tests: none for shape (`AvatarSilenceTest` covers silence only).

**B2. important. Rows without a picture have a different left edge.** `chat_row.xml` `picture` is `gone`, and `Pictures.show` sets GONE when there is no bitmap (`Pictures.kt:47`). Names start at 16dp or at 16+40+12dp depending on whether a picture has loaded, and rows shift when it arrives (`Pictures.listen` calls `notifyDataSetChanged`). Fix: `INVISIBLE`, plus a letter placeholder so the column is stable.

**B3. important. Press states are missing on three custom-painted controls.** (a) Filter chips: `K:ChatListActivity.kt:343` `chip()` replaces the background with a bare `GradientDrawable`, no `RippleDrawable` (the `Ui.choice` path has one). (b) Folder tabs: `K:FolderTabs.kt` background is a `LayerDrawable` of two `ColorDrawable`s, no ripple. (c) Reaction cells: `K:ThreadMessageMenu.kt` `reactionCell` is a clickable `TextView` with no background. Fix: wrap each in `RippleDrawable(ColorStateList.valueOf(withAlpha(palette.accent, 0x30)), shape, mask)`. Tests: `FolderTabsTest` checks roles and counts, not press state.

**B4. minor. Radius system is consistent with two near-misses.** Tokens 8/12/20dp. Buttons 12 (`Ui.shape`), chips and pills 20 (`ChatListActivity.chip`, `RowPainter.pill`, `Bubbles.pill`), dialogs 20 (`Look.show`). A chip is 48dp tall, so 20dp is neither a pill (24) nor a button (12). Fix: full pill (`touch_min / 2`) or 12. Concentric rule: the quote block in a bubble (`message.xml` `quote`, bar drawn in `Bubbles.style`) is square while the bubble radius is user-set; with a large radius the quote's corner meets the curve. Give the quote a radius of `max(0, bubbleRadius - padding)`.

**B5. important. Long-press is the only route to pin, snooze, folder, react, reply, copy and scheduled send, and nothing shows it.** `K:ChatListViews.kt:188`, `K:ThreadViews.kt` (`longPressAction`), `K:ThreadComposer.kt` (Send). Screen readers are covered; sighted touch users and switch users are not. Only visible hints: the folder editor sentence and the empty-folder text. Fix: `tooltipText = "Hold to send at a chosen time"` on Send, and a one-time hint line under the composer.

**B6. minor. Selected state changes text width.** Chips and tabs swap `DEFAULT` for `DEFAULT_BOLD` (`K:ChatListActivity.kt:349`, `K:FolderTabs.kt:122`). Bold is wider, so the strip reflows on tap. Fix: reserve bold width (`minWidth` from `Paint.measureText` of the bold label) or keep the weight and use the fill/bar for state.

**B7. minor. The 35% header cap uses `displayMetrics.heightPixels`, not the window.** `K:ChatListViews.kt` `HeaderScrollView.onMeasure`. In split-screen the cap is 35% of the display, so up to 70% of a half-height window. Fix: use `MeasureSpec.getSize(heightSpec)`. Not verified in multi-window.

**B8. nit. Icons.** Folder icons are tinted per state (`FolderTabs` `setTintList`) and delivery icons take the meta colour, so one drawable serves every state. Outline only; the bar and bold carry "selected", so no defect.

Shadows and elevation: none in the app; dialogs and bars use tonal surfaces. Deliberate and consistent, so a preference. Hover: not applicable.

## 2. better-writing (every string)

Term inventory. Objects: chat, person, folder, network, account, request. Verbs: "Log in"/"Log out" (consistent), "Delete" (requests, folders, scheduled), "Unsend" (sent messages), "Stop backing up". Sentence case on every button and heading. Good baseline; the findings are departures.

**W1. important. Developer text is shown to the owner.** `K:TelegramLoginActivity.kt:86` "Telegram needs an api_id and api_hash in local.properties. See scripts/build-tdlib.sh." and `:87` "TDLib is not built into this app." Fix: "Telegram is not set up in this build." and keep the build hint in the Log.

**W2. important. Raw engine code on a button and in a status.** `K:ChatListActivity.kt:219` the login button reads "Telegram stopped: $stopped. Log in again" (`stopped` is the engine code); `K:TelegramLoginActivity.kt:161` "Telegram stopped: $reason.". A button is an action: "Log in to Telegram again"; the code belongs on a small second line as `Halts` does. Tests: `HaltBannerLookTest` covers banners, not this button.

**W3. important. A class name leaks.** `K:BackupActivity.kt:258` `"It did not work (${e.javaClass.simpleName})."` This is what `Halts.looksHuman` exists to prevent. Fix: "The backup did not work. Try again, or open Log for details." through `Halts.error`.

**W4. important. Destructive action with no confirm and no undo.** `K:ScheduledActivity.kt:93` "Delete" cancels a scheduled message that holds typed text, straight from a list dialog. Requests, folders and unsend all confirm. Fix: undo for 5 seconds (re-schedule the same body), or confirm "Delete this scheduled message? It will not be sent." with the text shown.

**W5. important. Login choice has no explanation.** `K:LoginActivity.kt:121` two buttons, "From a computer" and "In this app", no heading or sentence. Fix: "Choose how to log in" and one line each. In the code step, "The phone must be online, or the login stops the app." is alarming and vague: "Keep this phone connected until the login finishes." The command `scripts/send-login.py ...` is in a non-selectable label (`Ui.label`); make it selectable.

**W6. minor. Clocks ignore the 12/24-hour setting in four places.** `K:BackupActivity.kt:246` `"d MMM yyyy HH:mm"`, `K:ScheduledActivity.kt:50` `"EEE d MMM HH:mm"`, `K:Organising.kt:64` `"EEE HH:mm"` in the snooze and send-at list (the custom picker in the same file honours `is24HourFormat`). Fix: `Times.weekdayClock(...)`. Tests: `TimesTest` covers `Times`, not these call sites.

**W7. minor. Ellipsis style differs.** "Working…" (U+2026) in `K:LoginActivity.kt:90`, `K:WhatsAppLoginActivity.kt:99`, "Loading older messages…"; three dots in `K:BackupActivity.kt:270` ("Setting up...", "Backing up...", "Restoring..."), `K:NewChatActivity.kt:409`, `K:ShareActivity.kt:317`. Use U+2026.

**W8. minor. Counts and units in copy.** `K:BackupActivity.kt:382` "Restored $chats chats and $messages messages." gives "1 chats"; "$bad pieces" likewise. `K:SettingsSections.kt:61` `"$dp dp corners"` and `"$it percent"` leak a unit ("12 dp" means nothing to most people). Fix: `plurals` in `strings.xml` (it has `people_count`); name the corner steps.

**W9. minor. Empty and zero states vary.** Good: chat list and folders. Bare: `R:layout/scheduled.xml` "Nothing is scheduled." (add "Hold Send in a chat to schedule a message."); Suggestions "Nothing to suggest" (say when it fills); Log `K:LogActivity.kt:28` "No log: ${it.message}" is a raw exception message; search `K:ChatListSearch.kt:63` "Nothing found" does not echo the query, and `:62` "Not searched: a; b" joins raw failure strings with ";". "Nothing is snoozed." can say how.

**W10. minor. Phone prompts differ.** `K:TelegramLoginActivity.kt:231` "Enter the number with the country code"; `K:WhatsAppLoginActivity.kt:79` "Enter the number with its country code, like +48123456789" (the example is better). The WhatsApp error is shown in the top banner, not beside the field.

**W11. minor. PIN form.** `K:StepForm.kt:63` "Submit PIN" stays disabled until six digits with no sentence saying why; "Skip history" does not say what is lost. History buttons are `option.replaceFirstChar(Char::uppercase)` of an engine token (`StepForm.kt:42`), so a Go-side rename changes the UI. `StepForm.kt:78` "This step is not supported." is a dead end: add "Cancel login".

**W12. minor. Dialog titles.** Several confirms have no title and put the question in the message: Unsend (`K:ThreadMessageMenu.kt:110`), Delete request (`K:ThreadActivity.kt:340`), Link (`K:Linking.kt:22`, "Same person?" as first line), Log out (`TelegramLoginActivity.kt:275`). Title names action and object ("Unsend this message?"), body carries the consequence. "Delete folder" with body "Delete the folder X?" repeats; make the title "Delete X?".

**W13. minor. Chip and button labels.**
- Reply chip "No reply" (`K:ThreadComposer.kt:227`) reads as an instruction: "Replies unavailable". A working chip shows just "Telegram" while its contentDescription says "Reply on Telegram"; voice control sees only the visible text. Show "Reply on Telegram".
- Scheduled item dialog "Move" is ambiguous: "Change time".
- Toasts name nothing: "Scheduled" (`K:ThreadComposer.kt:143`) should say when ("Scheduled for Tue 09:00"); "Sent" (`K:ShareActivity.kt:330`) should name the chat.
- "Allow running in the background" (`chat_list.xml`) gives no reason on screen: add "so messages arrive when the app is closed."
- "Encrypted history is not set up." (`chat_list.xml` `notice`) has no action: add one or name Backup.

**What reads well:** `Halts.headline` (sentence, next step, consequence, no blame, no exclamation marks); the backup passphrase warning; the merge confirm; folder delete "The chats stay where they are"; unsend confirm that differs by network; toggles worded for the ON state. British "colour" is used throughout, consistent.

## 3. emil-design-eng (polish, press feedback, motion, perceived speed)

**E1. important. Press feedback:** see B3. Rows have a ripple but with the opaque `accentContainer` (`K:ChatListViews.kt` `RowPainter`), which hides row contents on press; prefer `withAlpha(accent, 0x30)` as buttons do.

**E2. minor. No haptics anywhere** (`grep HapticFeedback|Vibration` finds none). Add `performHapticFeedback(CONFIRM/REJECT)` (API 30+) on send success and failure, `CLOCK_TICK` on tab change, `LONG_PRESS` on recording start. Meaningful events only.

**E3. minor. Motion budget is right and small.** Only message arrival (180ms decelerate, 8dp rise) and the chip fade (150ms), both gated by `Motion.reduced` (`K:ThreadViews.kt` `ThreadMotion`); nothing on keyboard actions or opening. Gaps, both occasional and cheap: the "More" panel snaps open (`showMore`), and the halt banner appearing shifts the whole list at once (`Screen.startLoad`).

**E4. minor. Send long-press is a hidden gesture with no feedback** (B5, E2).

**E5. nit. Dialog surface.** `Look.show` sets `window.setBackgroundDrawable` with a 20dp rounded drawable; the framework's inset around the content can be lost, so content touches the curve. Not verified; check one dialog on a device.

## 4. apple-design (hierarchy, response, system bars, type)

**A1. important. Everything is a filled button.** `R:values/styles.xml` `App.Button` defaults to the accent fill (`lookKind` filled). Chat-list header: up to ten filled buttons (Log in, New chat, New Telegram chat, Same person?, More, plus Link/Reconnect/prompt buttons). Composer: Attach, Voice, Send all `App.Button.Compact`, equally weighted. "Retry" and "Open in Instagram" in bubbles are filled. No action is primary. Fix: one filled button per state (New chat; Send), the rest text or outlined (`Ui.choice(false)` look).

**A2. important. Send is never disabled when empty.** `K:ThreadComposer.kt` `send()` returns silently on blank text. Disable it, and show Voice when the box is empty and Send when it is not (the native pattern), which also frees width at large font.

**A3. minor. Hit feedback timing.** Buttons and rows respond natively on touch-down. No swipe shortcuts (swipe a row to snooze) exist; a preference, not a defect.

**A4. minor. Surfaces.** The message menu is a centred dialog with a reaction row; a bottom sheet would sit nearer the thumb. Preference.

**A5. minor. Type.** One scale (13/14/16/18/20/32sp), all sp; platform tracking. `MarksDrawable` is sized from `text_caption * 1.9`, so at 200% font the mark is about 49sp wide next to caption text. Not verified visually.

**A6. minor. Cutout.** `K:Screen.kt:44` `fitSystemBars` pads by `systemBars() | ime()` only. `displayCutout()` is missing, so in landscape on a notched device (target SDK 37 forces edge-to-edge on Android 15+) content can sit under the cutout. Fix: add `displayCutout()`; see S1 for the one place to do it. Below API 30 the listener is skipped (min SDK 29); fine in a non-edge-to-edge window.

**A7. minor. System bars.** `styles.xml` sets `windowLightStatusBar/NavigationBar` from `@bool/light` with a `values-night` override. With the in-app theme override (`Look.configure`) the `@bool/light` resolution depends on `attachBaseContext` having run before the theme is applied. Not verified: force Dark in Settings on a light system and check the status-bar icons.

**A8. nit.** No translucency or materials (N6 stands). Nothing to fix.

## 5. break-ui (worst-case data walk, reasoned from layouts)

| Field | Drawn in | Limit found |
|---|---|---|
| chat/person name | `chat_row` name, thread title, dialog titles, tab, folder card | none (engine) |
| folder name | `FolderTabBar`, folder card, "Move X up" | unique and non-blank only (`K:FolderEditor.kt:28-30`); no max length |
| preview, message body, sender | `chat_row`, `message.xml` | none |
| counts | tab "(N)", `+N`, "Requests (N)" | unbounded |
| media name | `media_name` | one line, `maxWidth` 260dp |
| error text | banner `error` | `Halts.withDetails` takes 300 chars |

**X1. important. Unbreakable string in a body is not tappable.** `message.xml` `body` wraps at the 85% `BubbleLayout` cap (TextView breaks a long unbroken URL mid-word, so layout holds), but no `autoLink`, so a link cannot be tapped (Instagram links get a button, others do not). Test: `ThreadLayoutTest` covers the long body.

**X2. important. Network line cuts the part that carries meaning.** `chat_row.xml` `network` is `maxLines=1`, ellipsized; `ChatRows.networkText` appends ", snoozed until Tue 09:00" (and the chat adapter `K:ChatListActivity.kt` `ChatAdapter` appends ", pinned"). With a long label or at 200% font the end is cut. Fix: the snooze already has `BadgeKind.SNOOZED`; keep the network line to the network. Test: `ChatRowsTest` covers text, not truncation.

**X3. important. Folder tab with a long name and a count.** `K:FolderTabs.kt` caps width at `content_max_width` 280dp and ellipsizes the whole string, so the unread count "(12)" and the muted `+3` are what is cut first. Fix: ellipsize the name only (separate view or span with its own width), or middle-truncate. Spoken text stays correct. Test: `FolderTabsTest`.

**X4. minor. Empty and one-letter names.** `UNNAMED` is used for rows, search hits, dialogs, scheduled. The thread title is set from the intent name; an empty one gives an empty heading above "via X". No initials code exists, so there is no wrong-initials bug (and no initials placeholder, B2).

**X5. minor. Emoji and surrogates.** `K:Halts.kt` `withDetails` uses `details.take(300)`, which can cut a surrogate pair at the limit. Fix: back off one char if the last is a high surrogate.

**X6. minor. 200% font, media bubble.** `message.xml` puts Action/Cancel/Save/Share (four 48dp buttons) in a horizontal `LinearLayout` with `wrap_content`, inside a bubble capped at 85% width. At 200% the row is wider than the bubble and the last button is clipped. `FlowRow` is already in the code base: use it. Not verified visually; `ThreadLayoutTest` does not cover media at 200%.

**X7. minor. Zero, one, huge.** Zero: handled (chat list, folders, reactions, badges). One: `people_count` is plural-aware; "1 chats" in restore text (W8). Huge: the chat list is a recycling `ListView` with two view types, fine for 1,000+ rows; `ThreadPaging` pages older messages. A 1,284 unread count renders as "(1284)" and widens the tab to the cap (X3). Use `NumberFormat` and cap at "999+".

**X8. minor. RTL.** `supportsRtl=true`, `Start/End` in layouts, `FlowRow` RTL branch, bubble corners flip, compound drawables are `Relative`. Open: `K:WhatsAppLoginActivity.kt:125` writes "WhatsApp > Settings > Linked devices" with a literal `>` that does not mirror. `RtlTest` checks bubble sides and the manifest only.

**What held up:** row name and preview single-line ellipsis; avatar fixed 40dp (no squish); badges in a `FlowRow` (wrap, not clip); header capped and scrolling (`ScrollSafeTest`); composer reflows at fontScale >= 1.3; code fields wrap (`setHorizontallyScrolling(false)`); `LogTail` starts at a character boundary; dialogs are tracked and dismissed with their screen.

## 6. mobile-native (translated to Android)

**M1. important. Insets handled in five copies, without the cutout.** `K:Screen.kt:44`, `K:BackupActivity.kt:166`, `K:SettingsActivity.kt`, `K:FolderEditor.kt`, `K:TelegramLoginActivity.kt:57` each register the same listener and return `CONSUMED`. Gaps: no `displayCutout()` (A6); `CONSUMED` also hides insets from children that might want them.

**M2. minor. IME.** `adjustResize` is declared on Thread, Login, WhatsApp, Telegram, Backup and NewChat (`AndroidManifest.xml`), not on Settings (hex fields), the chat list (search) or Scheduled. On Android 15 the manual IME padding in `Screen` is what works and the flag is ignored; on API 29 the Settings hex field can end up under the keyboard. Add it to those three.

**M3. minor. Input types and actions.** PIN `numberPassword` with autofill off, WhatsApp `TYPE_CLASS_PHONE`, hex fields `NO_SUGGESTIONS`: good. Search has `actionSearch` but no editor-action handler (it searches on text change after 250ms, so the key only closes the keyboard; acceptable). Message field has no `flagNoPersonalizedLearning`; only needed if that is a privacy goal.

**M4. minor. Touch targets.** 48dp is enforced by `Ui.floor`, `touch_min` and `ScreenRules`. The `Spinner` in `new_chat.xml` and the dialog list rows (`Look.paintInDialog`) are covered; the reactions pill in a bubble is display-only. OK.

**M5. minor. Radio and Switch are painted as filled buttons.** `K:SettingsKit.kt:72` and `:88` call `look.paint(..., Look.Kind.FILLED)` on a `RadioButton` and a `Switch`, both subclasses of `Button`, so `Ui.filled` gives them an accent rounded-rectangle background and `onAccent` text. The checked radio dot is tinted `colorControlActivated` (accent) on an accent fill. Not verified on a device; if confirmed the selected state is invisible. `SettingsScreenTest.kt:301` checks size and contrast of these types but would pass either way. Fix: `Kind.TEXT`/`KEEP`, tint the control from the palette (`buttonTintList`, `thumbTintList`).

**M6. nit. Navigation.** Secondary screens have a plain title and no back arrow; gesture and 3-button back both work. Preference.

**M7. nit. Real-device checks, Not verified:** status/navigation bar icons after theme override (A7); landscape cutout (A6); Settings hex field under IME on API 29 (M2); row ripple look (E1); dialog corner clipping (E5); media row at 200% (X6); radio selection visibility (M5).

## 7. ask-sonner

Does not apply: this is an Android Views app; there is no web toast layer and no Sonner. The Android analogue is `Toast` (3 uses): `K:MediaView.kt:408` "Saved", `K:ShareActivity.kt:330` "Sent", `K:ThreadComposer.kt:143` "Scheduled". Fine as confirmations, but none names its object, none can be undone, and Android 12+ draws them in system style (the owner's accent is ignored). If W4 needs an undo, build one in-app bar with an action (the same pattern as a Sonner `action`) at the bottom of `Screen`, callable from anywhere.

## 8. codebase-design (UI layer structure only)

**S1. important. A shallow, duplicated module: insets.** Five copies of the same lines (M1). Deletion test: delete any one and nothing changes, so each is a pass-through that wants one home: a protected `ThemedActivity.fitSystemBars()` applied by `setContentView` overrides. Interface: none to call. Fixes A6 once.

**S2. important. `Look` is a deep module; the painters around it are shallow.** `Ui.filled/text/choice`, `Look.paint`, `ChatListActivity.chip`, `FolderTabBar.show` (background layer), `Bubbles.pill`, `RowPainter.pill` each build their own `GradientDrawable` with their own radius and stroke. B3, B4 and E1 exist because there is no single surface function. Add `Ui.surface(fill, stroke, radius, ripple)` returning a ripple-wrapped shape and use it at the six sites. Test seam: `ScreenRules.problems` can then assert that every clickable view has a `RippleDrawable`.

**S3. minor. The strings seam does not exist.** One plural in `strings.xml`, hundreds of literals in layouts and Kotlin. This review needed a grep over 40 files to see the tone; plurals (W8) and dates (W6) live in the code. Moving copy to `strings.xml` with placeholders gives locality for tone and plural fixes. Tests that match visible text keep passing if the text is unchanged.

**S4. minor. `ChatListActivity.show/showChrome/showOthers`** still mix view lookup with state mapping. `ChatListChrome` (pure) is a good seam; `showOthers` builds banner views and wires Reconnect inside the activity. Move that into a `HeaderView` fed by `ChatListState`.

**S5. nit.** Two idioms per app: XML for chat list, thread, login; code-built views (`SettingsKit`, `Ui.form`, `StepForm`, `BackupActivity`, `FolderEditor`) for the rest, each carrying its own insets code (S1). One idiom per screen holds.

## 9. Ranked list

1. important, data loss path: Scheduled "Delete" has no confirm or undo, `K:ScheduledActivity.kt:93` (W4).
2. important, hierarchy: every action is a filled button; Send never disabled, not primary (A1, A2).
3. important, press feedback: chips, tabs and reaction cells have no ripple (B3, E1, S2).
4. important, copy: raw engine codes and class names in `K:ChatListActivity.kt:219`, `K:TelegramLoginActivity.kt:161`, `K:BackupActivity.kt:258`, `K:LogActivity.kt:28`; developer text at `K:TelegramLoginActivity.kt:86-87` (W1, W2, W3, W9).
5. important, stability: avatars are square, unframed, and shift the column (B1, B2).
6. important, worst-case data: tab count cut first (X3); media button row clips at 200% (X6); snooze text truncated (X2).
7. important: login choice unexplained, command not selectable (W5).
8. important: five copies of the inset code, no `displayCutout()` (M1, A6, S1).
9. important: long-press-only actions without a visible cue (B5, E4).
10. minor, Not verified: Settings radio and switch painted as filled buttons (M5).
11. minor: 12/24-hour inconsistency in Backup, Scheduled, snooze choices (W6).
12. minor: plurals and units in copy (W8).
13. minor: ellipsis style, dialog titles, "No reply", "Move", toast detail (W7, W12, W13).
14. minor: radius near-misses (B4); bold width jump (B6); header cap uses the display (B7).
15. minor: no haptics (E2); no motion on More panel or banner (E3).
16. minor: PIN form and unsupported-step dead end (W11); phone prompts differ (W10).
17. minor: RTL `>` breadcrumb (X8); surrogate cut (X5); missing `adjustResize` on three screens (M2).
18. nit: reconnect button loose from banner; no back arrow; dialog first frame (N3); translucency (N6).

Not verified anywhere: everything visual (B1, B2, B6, E5, X6, M5, A5, A7), multi-window (B7), cutout (A6), the 12-hour paths (W6).

## 10. Skills invoked

better-ui, better-writing, emil-design-eng, apple-design, break-ui, mobile-native, ask-sonner (not applicable, section 7), codebase-design (UI layer only).
