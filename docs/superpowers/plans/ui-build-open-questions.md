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
