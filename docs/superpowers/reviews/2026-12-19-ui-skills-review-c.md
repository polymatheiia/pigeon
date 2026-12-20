# UI skills review C: motion and interaction (2026-12-19)

Scope: Android Views app, `android/app/src/main` as in the main checkout (it already has the `More` panel, `Motion.scrollTo` and fading edges that `final-ui-review.md` predates; file:line refer to it). Read-only: no Gradle, adb or emulator, so nothing was seen running. Every "feel" claim is unverified.
Intended motion (`plans/2026-12-18-ui-design.md`, step 7): "only where it explains something (new message, chip switching network, sheets); none on keyboard actions or the list". Decision 2: "reduced motion respected".
Code paths below are under `android/app/src/main/java/dev/quemachine/unifiedmessenger/` (abbreviated) and `android/app/src/main/res/`.

## Motion inventory

| Where | Code | Values | Gate |
|---|---|---|---|
| New message arrives | `ThreadViews.kt:202-208` `ThreadMotion.arrive` | alpha 0->1, translationY 8dp->0, 180 ms, `DecelerateInterpolator()` | `Motion.reduced` |
| Reply chip changes network | `ThreadViews.kt:210-215`, called `ThreadComposer.kt:232` | alpha 0.35->1, 150 ms, Decelerate | `Motion.reduced` |
| Folder tab recentre | `FolderTabs.kt:153-157` | `smoothScrollTo`, system duration | `Motion.reduced` |
| Jump to quoted message | `FolderTabs.kt:60-62` (`Motion.scrollTo`) via `ThreadPaging.kt:45-48` | `smoothScrollToPosition` | gated |
| Ripples | `Ui.kt:62,72,92`, `ChatListViews.kt:187` | platform | platform |
| Dialogs, activity open/close | none set (`styles.xml` has no `windowAnimationStyle`) | platform defaults | platform |
| All else (chips, tabs, banners, composer swap, action bar, media rows, More panel) | `visibility` flips | instant | n/a |

`Motion.reduced` (`FolderTabs.kt:64-66`) is true only when `ANIMATOR_DURATION_SCALE == 0`, which is what "Remove animations" sets.

## Open items from `final-ui-review.md` touching motion or interaction

| FR | Status in current code |
|---|---|
| M7 smooth scroll ignores reduced motion | FIXED (`Motion.scrollTo`). See BM-5 on what "reduced" means |
| I1 strips with no scroll cue | PARTLY FIXED: `FolderTabs.kt:84-86` fading edge, `chat_list.xml:166` chips fade, More panel `ChatListActivity.kt:60-66`. Accent presets row not rechecked |
| I7 actions behind long-press, no cue | OPEN: only a TalkBack action (`ThreadViews.kt:242`). See G-1 |
| I4 composer at 200% font | OPEN (layout). Interaction impact: Send is the highest-frequency button |
| C1 login form cannot scroll with keyboard | OPEN or unverified: blocks interaction with keyboard up |
| C2 header eats the list | PARTLY addressed by More panel; verify |
| N3 `showThemed` first-frame flash (`Ui.kt:155`) | OPEN, unverified |
| M8 hint-only fields | OPEN (not motion) |

---

## 1. better-motion

Right already: arrival 180 ms with decelerate and 8 dp travel, chip 150 ms, nothing animates on keyboard, list, tabs, filters or composer swaps, no `animateLayoutChanges`/`LayoutTransition`/`AnimatorSet`, all four sites gated.

- **BM-1 (minor)** `ThreadViews.kt:286-288`: own sent messages also start at `alpha 0` and rise for 180 ms. Send is the most frequent action; the owner's own bubble should not wait. Fix: call `ThreadMotion.arrive` only when `!message.fromMe`, else `rest(view)`.
- **BM-2 (minor)** `ThreadViews.kt:207,214`: `DecelerateInterpolator()` (factor 1) is weak. Use `PathInterpolator(0.2f, 0f, 0f, 1f)` (the skill's stand-in curve) held in one `ThreadMotion.EASE_OUT`. Durations 180/150 ms stay.
- **BM-3 (nit)** No press scale on buttons: correct for this app (ripple is the platform idiom; plan forbids motion on frequent actions). Leave.
- **BM-5 (minor)** `ThreadViews.kt:204`: under reduced motion the arrival cue disappears entirely. The skill asks for a cross-fade, not nothing. Fix: when reduced, `alpha = 0.6f` then `animate().alpha(1f).setDuration(100)`, no translation. Also cache `Motion.reduced` (`Settings.Global` read on the main thread per fresh bubble, `ThreadViews.kt:287`) and refresh it in `onResume` (nit).

## 2. animate

Gate per motion: arrival (tens/day while a thread is open; state indication) keep; chip (occasional; state indication) keep; tab recentre (each tab tap; spatial consistency) keep but see I-2; dialogs/sheets platform, leave. Tool choice is correct: `ViewPropertyAnimator` on `alpha` and `translationY` (RenderThread, no layout). No ObjectAnimator, MotionLayout or spring is warranted. Missed bridging motion: section 8.

## 3. animate-expo (transferable principles only)

- **A-1 (important)** Press feedback on press-down: chips (`ChatListActivity.kt:345-350`, `GradientDrawable` replaces the ripple) and folder tabs (`FolderTabs.kt:134`, `LayerDrawable`) have no pressed state at all. With I-1 the tap feels dropped. Fix: chip body becomes `Ui.choice(button, chosen, palette)` (`Ui.kt:86-97`, already a ripple over outline); tabs add `foreground = RippleDrawable(ColorStateList.valueOf(Ui.withAlpha(palette.accent, 0x30)), null, ColorDrawable(0xFF000000.toInt()))` next to `isClickable = true`. No animation code.
- 48 dp targets are enforced (`FolderTabs.kt:103-104`).
- Haptics: none. Long-press already gets the system haptic. **A-2 (nit, optional)** `HapticFeedbackConstants.CONFIRM` (API 30) on a send that succeeded, never on arrival.
- Keyboard-tracking UI: see FL-3.

## 4. animation-performance

Animated properties are `alpha` and `translationY` only. No animated size, margin, shadow or blur. Good. The real jank risks are main-thread rebinds around the animations:

- **P-1 (important)** `Pictures.kt:56-59` + `ChatListActivity.kt:84` (and `Linking.kt:44`): each decoded avatar calls `chats.notifyDataSetChanged()`. `RowPainter.paint` builds a `RippleDrawable`, `MarksDrawable`, pills and `GradientDrawable`s per row (`ChatListViews.kt:187-235`). 30 chats means up to 30 full rebinds while the owner scrolls. Fix: coalesce to one per frame (`if (!pending) { pending = true; list.postOnAnimation { pending = false; chats.notifyDataSetChanged() } }`); better, repaint only rows whose key matches.
- **P-2 (important)** `ThreadActivity.kt:366-378` `display()`: `clear()`, `addAll()`, `ThreadRows.build(...)` and `notifyDataSetChanged()` on every non-progress engine event (`Screen.kt:30-31`). Every visible bubble rebinds (listeners, text, `Bubbles.style`) in the frame an arrival starts. Fix: return early when the new list equals the old one (ids, status, reaction summary).
- **P-4 (minor)** `ThreadAttachments.kt:41-44` 250 ms ticker: confirm `main.removeCallbacks(tick)` runs in `discardRecording`/finish; a leaked ticker keeps laying out `recording_time`.
- Decode is off the main thread (`MediaView.kt:289-294`, `Pictures.kt:52`, `BackgroundPicture.kt:75`). Search is debounced 250 ms (`ChatListSearch.kt:44-50`).
- Needs a device: Perfetto FrameTimeline during first avatar load and during an arrival at 120 Hz.

## 5. animation-vocabulary

Arrival = **Slide in** + **Fade in**, **Ease-out**. Chip = **Fade in**. Missing highlight after a jump = **Pulse**-like one-shot cue. Avatar/photo popping into place = a layout shift, not an animation. Tab bar underline = hard swap, not a **Continuity transition** (correct for tab content, which should change instantly). Reply bar appearing = **Preventing a jarring change**.

## 6. review-animations

The Skill tool refused it (user-invocation only). Skipped; its checks are covered by sections 1, 7 and 10.

## 7. improve-animations

Recon: Views only, `ViewPropertyAnimator` only, 4 motion sites, no tokens (literals inline). Frequency: thread open and send (very high), tab/chip taps (high), arrival (high while open), dialogs (low).

| # | Sev | Cat | Location | Finding | Fix |
|---|---|---|---|---|---|
| 1 | HIGH | Perf | `Pictures.kt:56-59` | N avatar loads, N full list rebinds | P-1 |
| 2 | HIGH | Layout | `Pictures.kt:46-47`, `chat_row.xml:17` | avatar slot `GONE` until loaded; text shifts 52 dp | FL-1 |
| 3 | HIGH | Layout | `MediaView.kt:526,563`, `message.xml:76-83` | photo slot 0 then up to 240 dp | FL-2 |
| 4 | MED | Interrupt | `ChatListActivity.kt:362-366` | tab tap waits for engine reload | I-1 |
| 5 | MED | Interrupt | `FolderTabs.kt:99,153-157` | rebuild and recentre on every refresh | I-2 |
| 6 | MED | Feedback | `ChatListActivity.kt:345`, `FolderTabs.kt:134` | no pressed state | A-1 |
| 7 | MED | Perf | `ThreadActivity.kt:366-378` | rebuild on every event | P-2 |
| 8 | MED | A11y | `ThreadViews.kt:204` | reduced motion drops cue entirely | BM-5 |
| 9 | LOW | Cohesion | `ThreadViews.kt:207,214` | weak curve, no shared token | BM-2 |

Settled decisions not reported: plan step 7 (no motion on keyboard/list); translucency unbuilt (FR N6).

## 8. find-animation-opportunities

Survivors of the four-question gate:

1. **Highlight the target row after "jump to quoted message" and after opening a search hit** (`ThreadPaging.kt:45-48`; `ThreadActivity.kt:290-297` uses `setSelection` with no cue). Purpose: spatial consistency. Frequency: occasional. Motion: row background `accentContainer` alpha 0.25 -> 0 over 600 ms, `PathInterpolator(0.2f,0f,0f,1f)`, once, after the scroll settles; reduced: static tint for 600 ms then clear. Highest leverage.
2. **Reply/edit bar appears** (`ThreadComposer.kt:192`): the list shifts up one bar height. Do not animate height. Fade the bar's alpha 0->1 over 120 ms ease-out, accept the instant list resize. Purpose: preventing a jarring change. Optional.

Rejected: tab/filter content swaps and list rows (100+/day), keyboard open/close, send box <-> recording box swap (instant is right), More panel toggle (tens/day), banners (reserve space instead, FL-6), activity transitions (platform predictive back, targetSdk 37 `build.gradle.kts:21`).

Verdict: the app needs almost no more motion; only item 1 is worth building.

## 9. remove-animations (read-only: what to remove or reduce)

| # | Location | Was | Verdict | Branch |
|---|---|---|---|---|
| 1 | `ThreadViews.kt:286-288` | 180 ms rise on the owner's own sent message | Remove for `fromMe` | high-frequency action |
| 2 | `FolderTabs.kt:153-157` | `smoothScrollTo` on every `show()` | Reduce: no scroll unless selection changed; instant when the tab is already fully visible | fires on refresh, not on tap |
| 3 | `FolderTabs.kt:60-62` | `smoothScrollToPosition` over long distances | Reduce: `setSelection` when `abs(index - firstVisiblePosition) > 15` | long scroll costs more than it explains |

Hazards: no `onAnimationEnd`, no hidden start states (a recycled row is reset by `rest()` at `ThreadViews.kt:195-199`), no orphan code. Kept: incoming arrival, chip fade.

## 10. interrupt-ui

| Where | Interrupted by | What happens | Verdict |
|---|---|---|---|
| Arrival | second message in one `display()` | each row `rest()`s then animates; `fresh` cleared per id | OK |
| Arrival on recycled row | scroll | `rest()` cancels and resets (`ThreadViews.kt:195-199`) | OK |
| Arrival | next engine event within 180 ms | row is rebound as non-fresh and `rest()` snaps it to alpha 1 (`ThreadViews.kt:289`), cutting the animation | **I-3 (minor)** skip `rest` while `view.alpha < 1f` and the tag equals `message.id`; P-2 mostly removes the cause |
| Chip fade | two network changes quickly | `rest` then set 0.35 in the same frame, no visible flash | OK (nit: could continue from current alpha) |
| Tab tap | second tap before reload | `refresh()` coalesces (`Screen.kt:72-79`), last tap wins | logic OK |
| Tab tap | none | nothing visible changes until the engine load returns | **I-1 (important)** `ChatListActivity.kt:362-366`: after setting `model.folderId`, repaint the bar (`showFolderTabs(palette)`) and the list from the cached model (`chats.show(model.items())`) before calling `refresh()`. If `model.items()` cannot work from cache, repaint the bar at least |
| Tab bar | finger scrolling it when any event refreshes | `show()` does `removeAllViews` (`FolderTabs.kt:99`) and a `post { smoothScrollTo }` every time; `paint` runs on every refresh (`ChatListActivity.kt:335`) | **I-2 (important)** the bar snaps back to centre mid-gesture and cancels flings. Fix: keep the last `selected` and tab list; if the list is unchanged update text and colours in place; scroll only when `selected` changed |
| Search | fast typing | `seq` + `removeCallbacksAndMessages` (`ChatListSearch.kt:44-50`) | OK, exemplary |
| `smoothScrollToPosition` | touch | platform stops | OK |

No `isAnimating` guard or disabled trigger exists anywhere. Nothing waits for an animation before acting, and the keyboard is never delayed (the only delay is the 250 ms search debounce, `ChatListSearch.kt:50`, which is not an animation).

## 11. choreograph

Only one element moves per event. Cast: lead = the bubble; the sender, quote, reactions and status are inside the same row view, so they are carried, which is right. Arrival vs autoscroll (`thread.xml:92` `transcriptMode="normal"`): list jump and rise start together, no sequencing needed. Reply bar vs list resize: Together, the list resizes instantly (opportunity 2 fades only the bar). Tab change: bar colour, chips and list change in one frame, no stagger on a high-frequency surface. No exits are animated, which is the right simultaneous exit. Do not add stagger anywhere (rows, tabs and banners are high-frequency). Feel check on a recording: two arrivals 100 ms apart.

## 12. gestures

Gestures present: long-press chat row (organise), long-press message (`ThreadViews.kt:241`), long-press Send (`ThreadComposer.kt:88`), pull-at-top to load older (`ThreadPaging.kt:131-139`), horizontal tab/chip scroll. Tracking is native scrolling, so 1:1 and velocity handoff are met. No drag-reorder (buttons by design), no sheets.

- **G-1 (important, FR I7 open)** Core actions have no visible cue. Fix without motion: `send.tooltipText = "Hold to schedule"` and `Ui.longPressAction(send, "Schedule") { scheduleFromSend() }` (`Ui.kt:35`, `ThreadComposer.kt:88`); `Ui.longPressAction(row, "Pin, snooze, add to folder")` on chat rows; one dismissible first-run hint line in the thread.
- **G-2 (important)** `ThreadPaging.kt:131-139`: loads older on ACTION_UP when `event.y - downY > touchSlop` (about 8 dp) at the top. A tiny drag then release loads a page; dragging back does not cancel; no feedback. Fix: threshold 72 dp measured at ACTION_UP (so dragging back below it cancels), and one `performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)` when first crossing it. The visible `load_older` button stays the primary route.
- **G-3 (minor, optional)** Message long-press (about 400 ms) gives no visual before the menu. Optional press-down scale 0.98 over 120 ms on the bubble, cancelled on UP/CANCEL, gated by `Motion.reduced`. Test against scroll cancel on device before shipping; skip if it jitters.

## 13. fix-layout-shift

Android reading: a visible view's bounds change when data arrives or visibility flips while the owner reads or aims. Severity: Mis-tap > Jump > Jitter.

- **FL-1 (Jump, important)** `chat_row.xml:10-18` avatar `visibility="gone"`; `Pictures.kt:46-47` sets GONE with no bitmap. When each decodes, that row's text moves right 52 dp (40 dp + 12 dp margin) and ellipsis recomputes. Fix: `INVISIBLE` instead of GONE (and keep a tinted placeholder circle). Leave search results pictureless on purpose (`ChatListActivity.kt:412`).
- **FL-2 (Jump / Mis-tap, important)** `message.xml:76-83` `ImageView` wrap_content, GONE (`MediaView.kt:526`) until decode (`MediaView.kt:553-563`), then up to `photo_max_size` 240 dp. `Media` already carries `width`/`height` (`Models.kt:77-86`). With `stackFromBottom` + `transcriptMode=normal` the content under the thumb moves and the Save/Share/Download buttons below move at tap time. Also `bind()` calls `photo.setImageDrawable(null)` for a recycled row (`MediaView.kt:459`), so scrolling back collapses and re-expands each photo. Fix in `showPhoto`: when w and h > 0 set `lp.width/height = (w*s, h*s)` with `s = min(240dp/w, 240dp/h, 1f)` before decode, keep it VISIBLE with a `surface_container_high` placeholder; if unknown reserve 160 dp square. Do not fade the image in while it changes size.
- **FL-3 (Jump, minor, unverified)** `Screen.kt:44-52` applies the IME inset as padding in one step, with no `WindowInsetsAnimation` callback: composer snaps while the keyboard slides, list resizes in one frame. Optional: `setWindowInsetsAnimationCallback(...DISPATCH_MODE_CONTINUE_ON_SUBTREE)` and set bottom padding in `onProgress`. Check on device first; never delay input for it.
- **FL-4 (Mis-tap, minor, unverified)** `ThreadAttachments.kt:106-107` swaps `send_box` and `recording_box`, `ThreadComposer.kt:192` toggles `action_bar`. Verify equal heights of the two boxes (`thread.xml:170-230`) or the list jumps when recording starts.
- **FL-5 (Jitter, nit)** `thread.xml:217` `recording_time` updates 4x/s with proportional digits; add `android:fontFeatureSettings="tnum"` (the list time already has it, `ChatListViews.kt:214`).
- **FL-6 (Mis-tap, minor)** Async banners and setup buttons appear above the list (`ChatListActivity.kt:271`) and push rows down under the finger. Put them in `ListView.addHeaderView` so they scroll with content, or reserve their height until the first load completes.
- **FL-7 (Mis-tap, minor)** `ChatListViews.kt:155` `getItemId = position`. A re-sort between touch-down and click opens another chat (`ChatListActivity.kt:88-98` reads by position). Fix: stable ids (person/chat id hash) and `hasStableIds() = true`.
- **FL-8 (nit)** Thread title unlimited lines (`thread.xml:15-22`): `maxLines="2"`, `ellipsize="end"`.
- **FL-10 (nit, unverified)** Paging prepends well (`ThreadPaging.kt:150-157` `setSelectionFromTop`). `history_state` toggles GONE/VISIBLE (`ThreadPaging.kt:163-167`); if it is above the list, use INVISIBLE while loading is possible.

Needs a device recording at 1.0x and 2.0x font scale: FL-1 first launch, FL-2 with 10 photos, FL-3 keyboard open, FL-6 banner timing.

## 14. apple-design

- Response: ripples do it; chips and tabs do not (A-1) and the tab commits only after an engine round trip (I-1).
- Interruptibility: platform animators retarget from the live value; the code resets to fixed starts only for the chip (harmless).
- Springs, momentum projection, rubber-banding: not applicable, nothing is gesture-driven beyond native scrolling.
- Spatial consistency: arrival rises from the bottom where messages come from. Good.
- Reduced motion: honoured at scale 0 only; use a short alpha cue instead of nothing (BM-5). Reduced transparency: moot, translucency not built.
- Multimodal: if haptics are added, same frame as the cause (G-2 threshold tick, A-2 send), never on arrival.
- Craft: restraint is this app's motion identity; do not add more than opportunity 1.

## Ranked findings

1. FL-2 (important) photo rows collapse/expand on decode: reserve box (`MediaView.kt:459,526,553-563`, `message.xml:76`).
2. FL-1 (important) avatar slot GONE shifts text 52 dp (`Pictures.kt:46-47`).
3. P-1 (important) one full-list rebind per avatar (`Pictures.kt:56-59`, `ChatListActivity.kt:84`, `Linking.kt:44`).
4. I-1 (important) tab tap shows nothing until reload (`ChatListActivity.kt:362-366`).
5. I-2 (important) tab bar rebuilds and re-scrolls on every refresh (`FolderTabs.kt:99,153-157`).
6. A-1 (important) chips and tabs have no pressed feedback.
7. G-1 (important, FR I7 open) hidden long-press actions.
8. G-2 (important) pull-to-load-older has no threshold or cancel (`ThreadPaging.kt:131-139`).
9. P-2 (important) whole-thread rebuild on every event (`ThreadActivity.kt:366-378`), causes I-3.
10. FL-7, FL-6 (minor) stable ids; banners pushing the list.
11. FL-3 (minor) IME inset animation callback (device check first).
12. BM-1, BM-5, I-3 (minor) no rise on own messages; alpha cue under reduced motion; arrival cut by rebind.
13. FL-4, FL-10, BM-2, remove-3 (minor) equal composer boxes; reserved history line; `PathInterpolator(0.2,0,0,1)`; instant jump for far scrolls.
14. Opportunity 1 (optional delight): row highlight after jump.
15. Nits: FL-5, FL-8, A-2, G-3, P-4, cache `Motion.reduced`.

Nothing is critical: no animation blocks or delays the keyboard or a frequent action.

Do not: add page, tab, list or dialog animations; add `animateLayoutChanges`/`LayoutTransition` to `chat_list.xml` or `thread.xml` (they turn layout shifts into slow jumps; reserve space instead); fade photos or avatars while their size changes; add MotionLayout, springs or shared-element transitions.

## Skills invoked

better-motion, animate, animate-expo, animation-performance, animation-vocabulary, improve-animations, find-animation-opportunities, remove-animations, interrupt-ui, choreograph, gestures, fix-layout-shift, apple-design. `review-animations` was refused by the Skill tool (user-invocation only) and skipped.

Not verified (no device): all feel claims, FL-3, FL-4, FL-10, frame times (P-1, P-2), mid-fling behaviour (I-2), whether `model.items()` can repaint from cache for I-1.
