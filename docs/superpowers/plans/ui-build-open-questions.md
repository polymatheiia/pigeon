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
