# UI build, stage 1 (tokens): open questions

Branch `ui-build` (from `engine-source` fe67e1f). Not pushed.

## Decisions for the owner
1. Default accent is a calm blue `#2F5DA8` (my pick). Change `PaletteGenerator.DEFAULT_ACCENT` and regenerate the two colors.xml files (`PaletteResourcesTest` prints the exact XML when they differ).
2. Refusal rule: an accent that has to change lightness by more than 0.5 (HSL) to be readable is refused; smaller changes are made and reported as `adjusted`. Result: pure white is refused in light, pure black in dark; yellow, mid grey and saturated blue are kept or adjusted. An accent can be fine in one theme and refused in the other, so the settings screen must ask for both and refuse if either refuses (or the owner may prefer a per-theme adjusted accent).
3. Network marks (Messenger, Telegram, Instagram, WhatsApp) have fixed hues (violet, cyan-blue, pink, green) chosen only for contrast; they are not user colours yet. Nothing reads them: the "per-network colours off by default" switch and the text mark come with the chat-list stage.
4. Disabled buttons use muted text on the high container: no contrast rule applies to disabled controls, but they are also not clickable. Say if you want them held to 4.5 anyway.
5. Changed sizes: 11sp text is now 12sp (the floor), 13sp is 14sp, media-name max width 260dp is 280dp, chat row min height stays 64dp, "minWidth 0dp" buttons now have a 48dp minimum width (the thread bar buttons are wider).

6. The five list filter buttons (All, Unread, Snoozed, Requests, Scheduled) share the width, use 14sp text and one height; at large font a label wraps to two lines and the row grows. Alternative: a scrolling chip row (stage 3, with folders).
7. The log screen text is now 12sp (was 11sp), so the log is a little longer.

## Not done on purpose (later stages)
- Views built in Kotlin keep their sizes in px or unscaled values: `StepForm.kt` (padding 32), `ScheduledActivity.kt` (padding 24, textSize 20f), `BackupActivity.kt` (own `dp()` helper, 16/8), `LoginActivity.kt` and `WhatsAppLoginActivity.kt` (textSize 40f, padding 32), `ThreadActivity.kt` (reaction picker 26f, padding 24/12/8). They take the theme colours but not the spacing/type tokens. They belong to the screens that are rebuilt in stages 3 to 5.
- Bubble, folder and settings views; reduced-transparency test (nothing is translucent yet).
- Generator covers only the accent-driven palette; chat background dimming layer for pictures comes with backgrounds.

## Unverified
- No screenshot of the app screens in light and dark: the emulator screens need a logged-in state (the fakes are used only by tests). Contrast is verified by number; look is not checked by eye.
- 48 dp is set by style on buttons and edit texts; the weighted filter buttons and list rows were not measured on the emulator.
- Font scale at 200 percent not exercised.

# UI build, stage 2 (settings screen): open questions

Branch `ui-build`, commits `d284980`..`36df311` (+ this note). Not pushed.

## What exists
- `AppSettings` (prefs file `look`): theme, accent, network colours on/off and one colour per network, text size (85, 100, 115, 130, 150 percent), bubble radius (0-24 dp), list density, chat background (none / colour / picture) with cover percent, launcher icon. Getters never throw on damaged values.
- `SettingsActivity` (button "Settings" on the chat list, `settings_open`). Built in code from the tokens (dimens, TextAppearance, 48 dp rows, headings marked, live-region notes).
- Theme override and text size apply to every screen at creation (`ThemedActivity.attachBaseContext`; `Screen`, `BackupActivity`, `TelegramLoginActivity` extend it). Works from minSdk 29 without a toolkit.
- Accent: `LookChoices.checkAccent` asks the generator for BOTH themes; either refusing refuses it, the screen says "Not used." plus which theme. Network colours: fitted per theme against the surfaces, bubble and the backgrounds; refused or adjusted with a note; every network keeps a letter plus name mark (`LookChoices.MARKS`).
- Backgrounds: six plain colours, offered only if all text colours of the palette stay at 4.5 to 1 on them; picture copied to `filesDir/background.jpg` (scaled to 1600 px, no permission, `ACTION_GET_CONTENT`), covered by a layer in the surface colour of at least `Backgrounds.minimumCover` (worst case black or white pixel). With the system's high contrast text on, the picture is not shown and the cover is 100 percent.
- Icons: four activity aliases (Blue default, Green, Violet, Graphite), exactly one enabled; synced at chat list start.
- Backup: included. `Backup.extras` and `Backup.restoreExtras` now default to `AppSettings.export/import` (the hooks were free). One key `look`, no store or format change. Restore is add-only (a setting already chosen on this install stays). The picture is a file and is not in the backup: a restored picture background becomes none.

## Decisions for the owner
1. Accent and per-network colours are saved and checked but NOT yet applied to the other screens: colours are still static resources (`colors.xml`). `LookChoices.resolved(settings, dark)` returns the full palette (accent, networks) for any screen. Applying it means the views read colours from it in code (stage 3-5) or a runtime resource overlay. Until then only theme override, text size, icon and the settings screen's own previews change anything. Say if you prefer a different mechanism.
2. Bubble radius, list density and the chat background (colour or picture, cover) are Settings values only; stage 3 (list: `Density.percent` 80/100/125 of the row min height) and stage 4 (thread: `bubbleRadiusDp`, `Backgrounds.cover`, `BackgroundPicture.load`) must read them. Picture kind may be set with no file (the user picked Picture, then did not choose): consumers must check `BackgroundPicture.exists`.
3. Text size multiplies the system font scale (system 1.15 and 130 percent gives 1.5). Largest option is 150 percent of the system value, so with the system at 200 percent it is 300 percent. Maybe cap the product at 2.0?
4. "Reduced transparency" has no Android API. I used the system's "High contrast text" switch (`high_text_contrast_enabled`, an undocumented Secure setting that may not exist on all devices) as the trigger for a solid background. Alternatives: an own switch in settings.
5. An accent can be fine in one theme and adjusted in the other (the default blue is lightened in dark); the note says "lightened or darkened a little in one theme". The owner may prefer per-theme accent picks.
6. The launcher entries moved from `ChatListActivity` to `.IconBlue` etc. aliases; `ChatListActivity` stays exported without a launcher filter. A launcher may drop the home screen shortcut when the icon is changed (some do, DONT_KILL_APP is used).
7. Plain background colours are tinted greys/pastels (Slate, Sky, Mint, Sand, Rose, Lilac), not free colours; free choice would need the same check as the accent. Easy to add.

## Unverified
- By eye: no screenshot of the settings screen (it cannot be started from adb: not exported; the tests drive it). Look, spacing, the horizontal accent preset row, and RadioGroup styling are checked by view tests only (48 dp heights, 12 sp floor, headings).
- 200 percent system font on the settings screen not exercised (130 percent via the setting is).
- Real picture choice through the gallery (`ACTION_GET_CONTENT`) is not driven: the copy is tested with a file Uri, the intent result path is not.
- Launcher icon change was checked through PackageManager (one enabled, one LAUNCHER entry), not on a real launcher; the adaptive icons were not looked at.
- Theme override for activities declaring `configChanges` uiMode (the logins): they pick it up at creation only.
- Contrast in the settings preview boxes is by the palette numbers, not measured on screen.

# UI build, stage 3 (chat list and folders): open questions

Branch `ui-build`, commits `b186046`, `0803cbf`, `92c6570`, `9a80cc5` (+ this note). Not pushed.

## What exists
- `ChatRows` (plain data, tested): badges in words (Unread, Muted, Pinned, Snoozed, Request), network marks (letter and name always, colour only if network colours are on), time (clock today, weekday for 6 days, date, year if another year), sections (Reminders, Pinned, Chats; "Message requests" in the Requests filter; a heading only where there is more than one section), density scaling (compact row 51 dp, so still above 48).
- Row: picture, name, network line (the exact text the old tests read: "Messenger, pinned") with a drawn ring-and-letter mark beside it per network, preview, badges (a wrapping `FlowRow`, no clipping at large font), time at the right with tabular digits. Unread badge is filled with the accent, the others are outlined, so the fill is not the only sign. Pinned and snoozed badges are hidden from screen readers because the network line already says it.
- The chat list screen is painted from `LookChoices.resolved(settings, dark)`: window background, row texts, ripple, badges, chips, tabs, headings, marks. Density is `Density.percent`. Network colours show on the marks only if switched on.
- Folder tab bar (`FolderTabBar`, `folder_tabs`): hidden while there are no folders; All first (folder 0, never a real folder, no buttons), then the folders; "Work (3)" visible and "Work, 3 unread, 2 more unread in muted chats" spoken; role "Tab", selected, item i of n, container is a single-selection collection named "Folders". Scrolls sideways, one line per tab, 48 dp, long names cut at 280 dp (the spoken name is whole). A bar under the chosen tab and bold type as well as the accent.
- The five filter buttons keep their ids and texts and are now chips in a sideways scroll (chosen: accent fill and bold; others: outline). The old `alpha = 0.5` for the unchosen is gone (it lowered contrast). The filters apply inside the chosen folder.
- Long press: "Add to folder" lists the folders as checkboxes (ticked if any chat of the person is in it), each tick is one call (`addChatToFolder` / `removeChatFromFolder` by the row's first chat, so groups work as chats). "Edit folders" in the same dialog.
- `FolderEditorActivity` (button "Folders" on the chat list, `folders_open`): All shown first as fixed; per folder Move up, Move down (disabled at the ends), Edit, Delete (asks first); New folder; name refused if blank, "All" or taken, said in the form (the engine's refusal is said there too); icon from the fixed set of 8 (star, heart, home, people, briefcase, book, bell, chat) or none.

## Decisions for the owner
1. Folder tabs show only when at least one folder exists (an "All" tab alone has nothing to choose). Say if you want it always shown.
2. Within a folder the Unread/Snoozed/Requests chips filter that folder's rows, and the "Requests (n)" count is that folder's. A hand-made folder never lists requests (the engine's rule); a folder with the Requests rule does.
3. Row layout is four lines when a row has badges (name, network, preview, badges), three when not. The network line is text because the old tests and screen readers read it; the ring-and-letter mark is drawn beside it. If you prefer the marks on the picture corner, it is a change in `MarksDrawable` and the row layout only.
4. Tab names show the unread count as "Work (3)" like "Requests (1)"; muted-only unread is not in the visible count (spoken only), as the engine counts it apart.
5. Drag to reorder: NOT built. Move up and down are the way (the plan said drag is optional).
6. Rules are not editable in the folder editor: the engine has `setFolderRules`, and the contract covers it, but the form has only name and icon. Folders made here are by-hand folders; a folder with rules (made by something else, such as a restored backup) keeps its rules when renamed. Say if the editor should offer the four rules, and the networks.
7. Buttons elsewhere on the chat list (Log in, New chat, Backup...) still use the static `button_filled` accent, so with a changed accent they stay on the default blue. Only the parts built in code are on the resolved palette. Fix is the same mechanism for all screens (decision 1 of stage 2).
8. The filter chips, tabs and the editor read `Settings.Global.ANIMATOR_DURATION_SCALE` through `Motion.reduced`: with animations off the tab bar jumps instead of scrolling smoothly. Nothing else on this screen moves.

## Missing in EngineFolders (listed, Go not changed)
- A folder's people for the current list in one call with their unread flags is fine, but "which folders is this chat in" has no call: the Add to folder dialog asks `folderPeople` once per folder and compares chats. Fine for a few folders; a `foldersOfChat(network, chatID)` would be one call.
- Drag reordering would want `moveFolderTo(id, position)`; with only up/down a long drag is many calls.
- Nothing returns a folder's people count excluding requests/archived separately; `people` is enough for the editor's "n chats".

## Unverified
- No screenshot by eye of the chat list, tabs, chips, the Add to folder dialog or the editor (the emulator has no logged-in account; the fakes are used by tests only). Layout is checked by view tests: heights at least 48 dp, text at least 12 sp (compared with `TypedValue.applyDimension`, since Android 14 scales large fonts non-linearly and `scaledDensity` is wrong for that), one line per tab and chip at 150 percent.
- Real TalkBack was not run. The tab list is checked through `AccessibilityNodeInfo` (role description "Tab", selected, collection item and collection info, spoken name with counts), not by what TalkBack says.
- 200 percent system font on this screen not exercised (150 percent via the setting is).
- Reduced motion: the code path exists (`Motion.reduced`) but no test sets the animation scale to 0.
- The dialogs (Add to folder, folder form, delete) use the platform AlertDialog and its colours, not the resolved palette.
- Search results still use the old simple rows (no badges, time or marks).

# UI build, stage 4 (thread screen): open questions

Branch `ui-build`, commits `cb7efbf`, `a0ff4e1`, `19d0607`, `0791655`, `ed6d517` (+ this note). Not pushed.

## What exists
- `ThreadRows` (plain data, tested): runs by sender (same side, same sender, same chat, same day, within 5 minutes), day headings (Today, Yesterday, weekday, date), delivery word plus icon, status line ("sent · edited" as before), logical corners, sender and meta colours checked at 4.5 to 1, `ThreadBackground.of` (plain colour / picture with cover / solid).
- Bubbles (`message.xml`, `BubbleLayout`, `Bubbles.style`): in and out colours and their text colours from `LookChoices.resolved`, corner radius from `AppSettings.bubbleRadiusDp`. Joined sides keep a 4 dp corner, the last bubble of a run a 2 dp tail corner (both capped by the radius; radius 0 is square). Corners are logical (start/end), mirrored in a right-to-left layout. Max width 85 percent of the row. Day heading is a pill and an accessibility heading. Sender name only on the first bubble of a run of someone else's, coloured from accent and network colours that read on the bubble and the background (else the plain text colour). Network chip in a merged thread keeps its exact text and gets the ring-and-letter mark. Quote: a start bar (accent if 3:1 on the bubble, else the text colour) and the old texts. Reactions: a pill (outline, thicker and bold if one is yours), the old spoken text. Unsent: outline, no fill, italic. Time in its own view with tabular figures (`time`), delivery as `status` with a drawn icon (sent, sending, failed, unknown) and the word; the word is also what the old tests read.
- Chat background: `thread_area` holds the colour; a picture is an `ImageView` plus a cover in the surface colour (never below `Backgrounds.minimumCover`); no file, or high contrast text, is the plain surface. Reread on resume, so a change in Settings shows when you come back.
- Composer: the Reply on chip now sits on its own line above the box (a large font could squeeze the box to nothing on one line); Attach, Mic, Send use the compact button style; at system font 200 percent the box keeps at least a quarter of the row (tested).
- Accessibility: `load_older` ("Load older messages", 48 dp, shown while there may be older ones and the network runs) calls the same `loadOlder` as the pull; the chip's description is "Reply on <network>" and follows the chip; "Attach, +" and "Mic, record a voice message" contain the visible label.
- Reaction picker (Kotlin-built): wrapping `FlowRow`, 48 dp cells, emoji size is the new `text_emoji` token (26 sp), focusable, padding from the spacing tokens.
- Motion: a new message that arrives while the thread is open rises 8 dp and fades in (180 ms, decelerate); the chip fades in when it changes network (150 ms). Nothing on first display, paging back, scrolling, keyboard or the menu. `Motion.reduced` (system animation scale 0) makes both instant.

## Decisions for the owner
1. A sender name is now shown only on the first bubble of a run (it was on every incoming message). Joined bubbles are 5 minutes apart at most, an arbitrary number.
2. The delivery word "pending" is shown as "sending". "sent", "failed", "unknown" are unchanged; any other word the source sends is shown as it is with the question-mark icon.
3. Day headings are English words ("Today", "Yesterday"), like the rest of the strings (no translation layer exists).
4. The Reply on chip moved to its own row above the composer; say if you prefer the old one-row layout at normal font sizes.
5. Attach and Mic keep their visible words but their spoken names are "Attach, +" and "Mic, record a voice message" (label in name); changing the visible "+" to a word would need space at 200 percent.
6. Cover over a picture is the owner's dimming but at least the minimum for worst-case pixels; a dark picture in a light theme is covered more than it needs to be. Same rule as the settings preview.

## Not done
- "Sheets": the long-press menu and the Reply on list are platform `AlertDialog`s with the platform's own animation and window colours; they are not on the resolved palette and carry no motion of mine. Rebuilding them as bottom sheets was not asked for and would be a new component.
- Unsend/edit of a message does not animate (it is not a new message).
- Swipe to reply is still not built.
- `loadOlderOnPullAtTop` is kept as the touch way; no scroll-listener auto load.

## Unverified
- By eye: no screenshot of the thread (the emulator has no logged-in account; the tests use the fakes). Colours, corner shapes, spacing and the picture over cover are checked by numbers and view properties only.
- Right-to-left: the corner mirroring is tested as a function (`Bubbles.radii`), not on a screen run in an RTL locale.
- High contrast text (`high_text_contrast_enabled`) is tested through `ThreadBackground.of(solid = true)`; the secure setting itself was not switched on in a test (needs a system permission).
- The reduced-motion screen test sets the system animation scale to 0 by shell; with the scale at 0 the platform's animator would end at once anyway, so that test alone does not prove `Motion.reduced` is consulted. The pure tests (`arrive(reduced = true)`) cover the branch.
- TalkBack was not run; the heading, descriptions and focusable button are checked as properties.
- 200 percent system font: composer and picker are exercised; the bubble rows at 200 percent were not.
- Instagram "Open in Instagram", the media buttons and the retry button inside a bubble keep the platform button styles on the bubble colour; their contrast on the in and out bubbles was not measured.
- The old `quote_background.xml` drawable is deleted; nothing else used it.

# UI build, stage 5 (secondary screens) and flake triage: open questions

Branch `ui-build`, commits from `642787c` to the flake commit (see `git log 12b2b28..`). Not pushed.

## What exists
- `Ui` (new): dp/sp conversions, the owner's resolved palette per context, `filled` / `text` / `choice` buttons, `restyle` (every `ThemedActivity` restyles its buttons when content is set, so every button in every layout is on the chosen accent; `android:tag="text"` marks text buttons, `"keep"` marks buttons a screen paints itself), `label`/`code`/`form` for Kotlin-built screens, and `showThemed()` for platform `AlertDialog`s (window in the container colour, text and buttons from the palette, 48 dp list rows, accent check marks).
- Screens, one commit each, test first: new chat (mode told by fill, bold and state, not by fading), suggestions and the link picker, scheduled (now with the banners, so a halt shows there), backup, logins (WhatsApp, Instagram/Messenger, step form; Telegram layout), halt/connection/error banners (announced as polite live regions), search results (chat list row look: time, network mark, "Chat"/"Message"/"Group"/"From you" in words).
- Buttons inside a bubble (media, retry, Open in Instagram) are text buttons chosen by contrast on the bubble (accent if 4.5 to 1, else the bubble's text colour): tested for an amber accent.
- Backup review item 1: busy state and the end of an action live in `BackupWork`, not the activity. Rotation keeps Restore disabled and the restore's needs-confirm dialog appears on the new screen; if no screen is up when the engine asks to confirm, a line says "This phone already has chats. Open Backup and restore again to merge the backup in." (the passphrase is not kept for later). Key, settings and schedule are saved whether or not a screen exists.

## Decisions for the owner
1. A restore that needs confirming after the screen is gone does not wait for the passphrase: the owner starts it again. The alternative is to keep the passphrase in memory until a screen returns; not done, because the passphrase is not meant to be kept.
2. Suggestions' "Not the same" is a text button next to a filled "Same person".
3. The login code is 32 sp bold monospace, selectable, and wraps (the old 40 px/`40f` was neither a token nor safe at large fonts).
4. The Stop button of Backup is a text button.

## Not done
- Sheet motion for dialogs: not done (the platform dialog's own animation stays). The date and time pickers (`TimePickerDialog`, `DatePickerDialog` in Snooze/Schedule) are platform pickers and not painted.
- The share screen (`ShareActivity`) still lists chats with the old simple rows (not asked for), though its buttons and dialog are on the palette.
- `Screen`'s halt text and the chat list's connection text keep their wording; the hard-coded "It connected 3 times in the last hour." (android review item 17) is untouched.
- Android review items 19 (dialogs dismissed on destroy) is done only for BackupActivity's merge dialog.

## Flake triage
- Full suite on `3af0761` (code before any test fix): run 1 = 813 tests, 0 failures; run 2 = 813, 0 failures. The ten stage 4 failures (ChatListTest.offersReconnectOnlyWhenReconnectable, InboxTest.aRowSendsToItsOwnNetwork, five in OneThreadTest, ScheduledTest.aFailedActionIsShown, ThreadLayoutTest.theChipSaysInWordsWhichNetworkAReplyGoesTo, LoginScreenTest.aBusyPageLeavesNoCookie) did not fail in either run, so none fails in both. After each full run I looked at what the emulator was left in.
- Cause found, not a failure of those tests but the likely source: `ThreadLayoutTest`, `ThreadPickerTest`, `ThreadMotionTest` and `SettingsScreenTest` changed system settings (font scale 2.0, animator scale 0, high-contrast text) with `executeShellCommand(...).close()`, which does not wait for the command. After run 1 the emulator was left with `animator_duration_scale = 0.0` (the restore did not land), and `ThreadMotionTest` reads the scale before it starts, so a leaked 0.0 is "restored" as 0.0 for ever. A font scale put back late would be what the next test runs under. Also `FolderEditorTest` left the `text` look setting behind (found by the new listener).
- Fixes: `shell()` and `putSetting()` in `Support.kt` wait for the command and for the value to read back (and for the app's font scale); the four tests use them; `FolderEditorTest` clears settings in `@After`; `CleanSlate` (a `RunListener` registered through the runner argument `listener`) checks, before every test, the look preferences, the background picture, the launcher alias and the five system settings, logs what it found dirty (tag `CleanSlate`) and resets it. Run 3 with it: 813 tests, 0 failures, and one line logged (FolderEditorTest, fixed after).
- Honest limit: no failure of the ten was reproduced, so the connection between the leak and those ten is a hypothesis; the old stage 4 failures happened when the emulator was in whatever state earlier agents left it.

## Unverified
- By eye: no screenshot of any of these screens (no logged-in account on the emulator; tests use fakes).
- TalkBack not run; state descriptions ("Selected") and live regions are checked as properties. `stateDescription` needs API 30; on API 29 the mode buttons only have `isSelected`.
- 200 percent font on the new screens not exercised except the login code wrapping check at normal size.
- Dialog contrast measured for the accent text on the dialog surface in the current theme (tests also cover the extremes of accent for both themes by the palette, not each dialog).
