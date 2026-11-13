# 001 — Player collapse as one full-window sheet

- **Status**: DONE
- **Commit**: 009e960
- **Severity**: HIGH
- **Category**: Interruptibility, Cohesion & tokens (Material emphasized curves)
- **Estimated scope**: `app/src/main/java/labs/rtensor/music/ui/MusicApp.kt` (~9 edit sites), one layout shift of `NowScreen`

## Problem

Today the body animates but the chrome does not, so closing the player is three half-related motions plus two hard cuts:

1. `MusicApp.kt:659` — the player is inside `AnimatedContent` used only for the *body*. The top bar and bottom bar (`:563`, `:575`) are outside it and are driven purely by `page`. The moment the close animation begins, `AppHeader` swaps from the player caption/back arrow to Home's search/wordmark instantly, and the dock grows by its height at the same instant (the `Spacer(navigationBarsPadding())` becomes `AnimatedVisibility(MiniPlayer + HumNavigation/…)`). The body's `inset` padding shrinks to match, so the sheet's container jumps **before** it starts sliding.
2. `MusicApp.kt:2298–2311` — the sheet content fades to 0 across the drag (`alpha = 1f - lift / (height * 1.05f)`), so the backdrop is a *transparent hole* while the page underneath is still not part of this composition branch (it is mid-`AnimatedContent`). Between the end of the drag and the destination's entrance you see a brief empty window.
3. `MusicApp.kt:3290–3297` — drag-to-minimize animation conflicts with the screen transition in both directions:

```kotlin
// MusicApp.kt:3290–3299 — release()
if (minimize) memory.motion = scope.launch {
    if (!reduced) animate(lift.floatValue, screenHeight, animationSpec = tween(220, easing = EmphasizedAccelerate)) { v, _ -> lift.floatValue = v }
    else lift.floatValue = screenHeight
    onMinimize()
}
```

Then `screenTransition` starts a second full-height slide from 0:

```kotlin
// MusicApp.kt:949 – 952
from == "now" -> (fadeIn(tween(220, easing = EmphasizedDecelerate)) +
    slideInVertically(tween(300, easing = EmphasizedDecelerate)) { it / 40 } togetherWith
    slideOutVertically(tween(300, easing = EmphasizedAccelerate)) { it })
    .apply { targetContentZIndex = -1f }.using(null)
```

The player content has already faded out and travelled `screenHeight` by the time the second animation runs, so the last visible frames are blank and the destination rushes in behind an empty screen. The header, meanwhile, was already Home's header from frame zero.

The same defects leak into the drag-under-cover gesture: `VideoSurface` and the cover both call `onMinimize()`, which goes through the same double animation.

## Target

The player moves as **one full-window sheet — header, controls, background and the list** — across a destination that is already fully composed (Home/whatever `back` is, scroll position and all). A sheet never fades out mid-slide; the drag carries continuously into the exit.

- Entry and exit: slide translationY 0 ↔ full sheet height, 300 ms / 280 ms, `EmphasizedDecelerate` / `EmphasizedAccelerate` (existing repo easings, matches `NOW`'s sheet language).
- No crossfade of the sheet content; alpha stays 1.
- Drag: writes directly to the same offset that runs the Sheet in/out, so release → exit is continuous from the current position.
- Reduced motion: no travel, no slide; state just swaps (the sheet's own opacity transition disappears but any state-indication fade may remain 0 ms).

## Repo conventions to follow

- Easing/duration used everywhere else in `MusicApp.kt`:
  - `EmphasizedDecelerate` / `EmphasizedAccelerate` (Motion easing tokens at the top of `MusicApp.kt`).
  - Example of a full-height sheet: `screenTransition`'s `from == "now"` uses the same `EmphasizedAccelerate` 280/300 ms idiom; the new implementation reuses it.
- `AnimatedVisibility` with `slideInVertically`/`slideOutVertically` is already the app's sheet motion (`MiniPlayer` enter/exit at `:583–585`, `UpdateBanner` at `:133`).
- `CoverDeck(…)` receives `lift` + `screenHeight` (`:2298–2311` context); keep the parameter names.

## Steps

Work down this list in order; do not reorder.

1. **Hoist shared state** — in `MusicApp()` next to the existing `rememberReducedMotion`/`val reduced = …` (currently near `MusicApp.kt:494`), after `val cover = …` is declared (currently near `:536`, so `cover` is in scope), add:

```kotlin
// The player is a full-window sheet. Both enter/exit and the drag-to-dismiss share one
// offset, so the drag hands off to the exit at exactly the position the finger left it.
val playerLift = remember { mutableFloatStateOf(0f) }
val playerTones = remember(cover) { cover?.let { playerTones(it.deep) } }
LaunchedEffect(page) { if (page == "now") playerLift.floatValue = 0f }
```

(`playerTones(…)` is the internal helper in `ui/Accent.kt`; it is already imported/used in this file.)

2. **Change the body's content target** — in the `AnimatedContent` at `MusicApp.kt:639–645`, replace:

```kotlin
targetState = if (showResults) "search" else page,
```

with:

```kotlin
targetState = when {
    showResults -> "search"
    page == "now" -> back          // the destination page is already composed under the sheet
    else -> page
},
```

3. **Remove the player from the body transition** — delete line `MusicApp.kt:659`:

```kotlin
"now" -> NowScreen(state, onToggle, onPrevious, onNext, onSeek, onSave, onSkipTo, onProcessing, playbackPosition, onRetryRadio, audioLevels, metering, ::goBack, cover, onLyrics = onLyrics, player = player, onVideoPlayback = onVideoPlayback, onVideoQuality = onVideoQuality)
```

4. **Wrap the Scaffold in a Box and place the full-window sheet after it** — the `SongActionsHost { Scaffold(…) }` block, e.g. around `MusicApp.kt:560–718`. Replace:

```kotlin
SongActionsHost(state, songActions, onSave, onPlay = { play(it, listOf(it)) },
    onArtist = { onQuery(it); onSearch(); page = root }) {
    Scaffold(
```

with:

```kotlin
SongActionsHost(state, songActions, onSave, onPlay = { play(it, listOf(it)) },
    onArtist = { onQuery(it); onSearch(); page = root }) {
    Box(Modifier.fillMaxSize()) {
    Scaffold(
```

…and at the end of that same `SongActionsHost` block, change the final closing `}` (currently `MusicApp.kt:717`) to:

```kotlin
        )        // closes the new Box(Modifier.fillMaxSize())
    }            // closes the Box
}                // closes SongActionsHost
```

5. **Insert the full-window player sheet as the overlay child** — immediately after that closing `Box` constructor, still inside SongActionsHost, add:

```kotlin
        // Full-window player sheet: header, controls and body move as one piece, while
        // the destination page (back) is already on screen underneath.
        AnimatedVisibility(
            visible = page == "now",
            enter = if (reduced) EnterTransition.None else slideInVertically(tween(300, easing = EmphasizedDecelerate)) { it },
            exit  = if (reduced) ExitTransition.None else slideOutVertically(tween(280, easing = EmphasizedAccelerate)) { it },
        ) {
            CompositionLocalProvider(LocalPlayerTones provides playerTones) {
                Column(Modifier.fillMaxSize()
                    .offset { IntOffset(0, playerLift.floatValue.roundToInt()) }
                    .background(playerTones?.top ?: MaterialTheme.colorScheme.background)
                    .navigationBarsPadding()) {
                    OnPlayerTones(Modifier.background(playerTones?.top ?: Color.Transparent)) {
                        AppHeader("now", false, {},
                            onHome = { navigate("home") }, onSettings = { navigate("settings") }, onBack = ::goBack,
                            videoHome = false,
                            recommendationEngine = state.recommendationEngine,
                            spotifyConnected = state.spotifyAccount.connected,
                            onRecommendationEngine = onRecommendationEngine,
                            onConnectSpotify = onConnectSpotify) { }
                    }
                    NowScreen(state, onToggle, onPrevious, onNext, onSeek, onSave, onSkipTo, onProcessing, playbackPosition, onRetryRadio, audioLevels, metering, ::goBack, cover,
                        onLyrics = onLyrics, player = player, onVideoPlayback = onVideoPlayback, onVideoQuality = onVideoQuality,
                        lift = playerLift)
                }
            }
        }
```

Notes:
- `NowScreen`'s existing arguments stay the same through `onVideoQuality`; the new `lift` parameter is appended (see step 7).
- `OnPlayerTones`, `LocalPlayerTones`, `MaterialTheme` are already in scope in this file.
- `playerTones` may be null (not a cover-tone look; the classic look). In that case the sheet falls back to the theme background — identical to what the body did before.

6. **Delete the dead body-transition branches** — in `screenTransition(from, to)` at `MusicApp.kt:940–952`, remove:

```kotlin
        // The player grows out of the mini player at the bottom: a tall lift with a slight scale-up.
        to == "now" -> (slideInVertically(tween(300, easing = EmphasizedDecelerate)) { it / 2 } + scaleIn(tween(300, easing = EmphasizedDecelerate), initialScale = .92f) + fadeIn(tween(220, easing = EmphasizedDecelerate)) togetherWith
            fadeOut(tween(160))).using(null)
        // The player leaves as one opaque sheet: it slides down its full height and reveals the
        // page underneath, which settles up a hair. No shrink and no crossfade, so the sheet never
        // pulls off the edges while fading over the destination.
        from == "now" -> (fadeIn(tween(220, easing = EmphasizedDecelerate)) +
            slideInVertically(tween(300, easing = EmphasizedDecelerate)) { it / 40 } togetherWith
            slideOutVertically(tween(300, easing = EmphasizedAccelerate)) { it })
            .apply { targetContentZIndex = -1f }.using(null)
```

Adjust the function's doc comment (`"…detail pages lift in from below."`) to explain: the player is a full-window sheet and is not handled here.

7. **NowScreen signature: add `lift`** — in `private fun NowScreen(...` at `MusicApp.kt:2268`, change:

```kotlin
    onVideoQuality: (Int) -> Unit = {}) {
```

to:

```kotlin
    onVideoQuality: (Int) -> Unit = {},
    lift: androidx.compose.runtime.MutableFloatState) {
```

Delete the two lines that create the local state (currently `MusicApp.kt:2298–2300`):

```kotlin
    // "Swipe down to minimise" descends the whole player and fades it with it (like iOS), not
    // just the cover card, so the controls sink as one piece instead of snapping away.
    val lift = remember { mutableFloatStateOf(0f) }
```

Leave `val tones`/`ground` untouched (they read `LocalPlayerTones.current`; the value is provided by the overlay's `CompositionLocalProvider`).

Change the outer BoxWithConstraints (currently `MusicApp.kt:2307–2311`) from:

```kotlin
    BoxWithConstraints(Modifier.fillMaxSize().graphicsLayer {
        translationY = lift.floatValue
        // Fade over the same travel, so the player is gone by the time it reaches the bottom.
        alpha = 1f - (lift.floatValue / (size.height.toFloat() * 1.05f)).coerceIn(0f, 1f)
    }) {
```

to:

```kotlin
    BoxWithConstraints(Modifier.fillMaxSize()) {
```

(`screenHeight` stays in use: `CoverDeck(…)` and the gesture code need it.)

8. **Release-to-minimize: hand off immediately, no second animation** — at the end of the cover's touch gesture, find:

```kotlin
                    if (axis == 2) {
                        val velocity = tracker.calculateVelocity().y
                        val minimize = lift.floatValue > dismissAt || (velocity > flick && lift.floatValue > 0f)
                        if (minimize) memory.motion = scope.launch {
                            if (!reduced) animate(lift.floatValue, screenHeight, animationSpec = tween(220, easing = EmphasizedAccelerate)) { v, _ -> lift.floatValue = v }
                            else lift.floatValue = screenHeight
                            onMinimize()
                        } else settleVertical()
                    } else {
```

and replace the minimize branch with:

```kotlin
                        if (minimize) onMinimize()
                        else settleVertical()
```

The sheet now continues to the bottom using `AnimatedVisibility`'s exit animation from the drag's current offset. No content alpha changes — the sheet stays opaque through the whole trip.

9. **Reduced-motion settle** — in the same block, change `settleVertical()`:

```kotlin
fun settleVertical() {
    memory.motion = scope.launch {
        animate(lift.floatValue, 0f, animationSpec = tween(if (reduced) 0 else SwapMs, easing = EmphasizedDecelerate)) { v, _ -> lift.floatValue = v }
    }
}
```

This already respects `reduced` with `tween(0)`. No change required; note it in verification.

10. **Apply the offset to the sheet column** — the `AnimatedVisibility` child added in step 5 already wraps NowScreen in `.offset { IntOffset(0, playerLift.floatValue.roundToInt()) }`. Do NOT duplicate it inside NowScreen (remove nothing in step 7 — there is no `.graphicsLayer` left after step 7).

## Boundaries

- Do NOT move `NowScreen` into a new file, do NOT change its inner layout, cover artwork, queue items, lyrics, or queue rows.
- Do NOT change the open animation's feel (slide-in from the bottom is the design).
- Do NOT change any Scaffold/topBar/bottomBar behavior, insets, or `musicTheme(darkStatusBar = …)` logic.
- Do NOT animate `width`/`height`/`top`/`left`/`padding`; the only motion is `translationY` (Compose `Modifier.offset` / `AnimatedVisibility.slideOutVertically`).
- Do NOT add new easing curves; reuse `EmphasizedDecelerate` / `EmphasizedAccelerate`.
- Do NOT add dependencies.
- This plan covers the player collapse only; the fullscreen-close handoff is plan 002.
- If the code has drifted from the lines cited above, STOP and report the drift rather than improvising.

## Verification

- **Mechanical**: `./gradlew :app:compileDebugKotlin` must succeed. `./gradlew :app:testDebugUnitTest` must pass (keep `AppleLookUiTest.kt` temporarily renamed to `.disabled` only while running, then restore).
- **Feel check** (a human, on device/emulator):
  1. Open the player from Home; the sheet slides up in one piece with its header. Close with the header back button.
  2. Close via the cover's downward drag **past threshold only**, and via a slow drag to 90dp and release past 110dp. At no point should the screen blank out before Home is fully visible.
  3. During the downward drag, the destination's top edge (Home header and top rows) must be visible *above* the moving sheet as soon as the finger passes touch slop — not after release.
  4. The mini player and Home/dock remain static (no slide-in of their own) underneath.
  5. In Settings → Developer options → toggle Reduced motion on; closing and reopening snap with no travel.
  6. Run with window animation scale at 0.5× in Developer options and confirm the cover, header, controls and background move as one block through the same easing (`EmphasizedAccelerate`).
- **Done when**: the header/Home/mini-player snap cannot be observed during a close, the drag-under-cover gesture is one continuous motion, and reduced motion swaps without movement.
