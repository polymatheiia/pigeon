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
