# 002 — Fullscreen close hands the picture back through black, rotation hidden

- **Status**: DONE
- **Commit**: 009e960
- **Severity**: HIGH
- **Category**: Interruptibility, Cohesion & tokens
- **Estimated scope**: `app/src/main/java/labs/rtensor/music/ui/MusicApp.kt` (~3 edit sites)
- **Depends on**: 001-player-sheet.md (expects the full-window overlay + `playerLift`/`playerReturning` idiom from that plan)

## Problem

Exiting fullscreen currently asks for three things in three different places, in the wrong order:

1. `MusicApp.kt:2564–2576` (before this plan):

```kotlin
        var entered by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { entered = true }
        val scrim by animateFloatAsState(if (closing) 1f else if (entered) 0f else 1f,
            tween(if (closing) 160 else 220), label = "fullscreen scrim")
        LaunchedEffect(closing) {
            if (closing) {
                delay(170)
                onExitFullScreen()
            }
        }
```

   The picture dims to black over 160 ms, but the dialog's `onDispose` restores unspecified sensor orientation **only after** the dialog is dismissed. So the user watches:
   - the video fade to black inside the dialog, then
   - the dialog disappear over a **landscape player page** whose inline 16:9 box is a stretched placeholder (because `videoFullScreen=true`), and
   - the activity rotates to portrait **after** the black is gone — visible to the user, with the inline surface reattaching to a black surface for one or two frames.

2. `MusicApp.kt:2552–2556`: orientation is requested at composition and released in `onDispose` (too late / not coordinated with the scrim).

3. The app-level black cover does not exist: after the dialog leaves, the player page has no transition for the reattach frame — the user sees a hard cut to whatever the surface decides to paint.

Net effect: the exit reads as a state flip, not as one deliberate handoff.

## Target

One continuous "fade-through-black" covering both (a) the rotation back to portrait and (b) the inline-surface reattach:

1. On exit request: the chrome and the picture fade to black (≈140 ms) with no motion.
2. Only then does the phone rotate (`UNSPECIFIED` requested); the whole rotation and the player page re-laying-out stay hidden behind black.
3. When `LocalConfiguration` reports portrait, the dialog is dismissed and `videoFullScreen=false`; the inline player view attaches underneath while a full-screen black scrim covers it.
4. The black scrim fades away in 220 ms (`EmphasizedDecelerate`-like curve — this file already uses `tween(…, EmphasizedDecelerate)` for fades), revealing the player page with the video already running.
5. Symmetric entry: entering fullscreen also holds black until the activity is landscape, so the landscape re-layout is never seen mid-rotate; the picture then fades in.
6. Reduced motion: scrim snaps; rotation is still masked; no travel motion anywhere.

## Repo conventions to follow

- The file already owns the fullscreen picture behind a single-black-window dialog (`Dialog(…)` at `MusicApp.kt:2537`). Keep that window.
- `EmphasizedDecelerate` is used for every fade-in in this file; entry already fades the picture in over black. The exit becomes the mirror image.
- `LocalConfiguration` is the file's existing configuration source for orientation-related decisions in Compose (`AndroidView` etc.); we use the value, not a poll keyed to composition.

## Steps

Assumption: plan 001 is merged (the `Box(Modifier.fillMaxSize())` wrapper with the full-window sheet and the `playerLift` idiom exist). If it is not, stop and report.

1. **Add imports** at the top of `MusicApp.kt` with the platform imports:

```kotlin
import android.content.res.Configuration
import androidx.compose.ui.platform.LocalConfiguration
import kotlinx.coroutines.withTimeoutOrNull
```

2. **Gate the fullscreen dialog on orientation** — in `FullScreenVideo(…)` (currently around `MusicApp.kt:2537`), replace:

```kotlin
        var entered by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { entered = true }
        val scrim by animateFloatAsState(if (closing) 1f else if (entered) 0f else 1f,
            tween(if (closing) 160 else 220), label = "fullscreen scrim")
        LaunchedEffect(closing) {
            if (closing) {
                delay(170)
                onExitFullScreen()
            }
        }
```

with:

```kotlin
        var entered by remember { mutableStateOf(false) }
        val orientation = LocalConfiguration.current.orientation
        val inPortrait by rememberUpdatedState(orientation == Configuration.ORIENTATION_PORTRAIT)
        val inLandscape by rememberUpdatedState(orientation == Configuration.ORIENTATION_LANDSCAPE)
        // Hold black until the rotation in the other direction has landed, or for at most
        // 900 ms / 1 s — never strand the user on a black window because the device refuses to rotate.
        LaunchedEffect(Unit) { withTimeoutOrNull(900) { while (!inLandscape) delay(16) }; entered = true }
        val scrim by animateFloatAsState(if (closing) 1f else if (entered) 0f else 1f,
            tween(if (reduced) 0 else if (closing) 140 else 200), label = "fullscreen scrim")
        LaunchedEffect(closing) {
            if (!closing) return@LaunchedEffect
            delay(if (reduced) 0 else 150)               // scrim reaches black
            host?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            withTimeoutOrNull(1_000) { while (!inPortrait) delay(16) }
            onExitFullScreen()                            // dismiss; player page is already portrait behind black
        }
```

Keep `DisposableEffect(host)` that sets and restores `UNSPECIFIED` — it is now a harmless fallback.

3. **Hold a full-screen black scrim while the inline surface reattaches** — in the `SongActionsHost { Box { Scaffold(…) … AnimatedVisibility(…) } }` area from plan 001, next to `playerLift`, hoist:

```kotlin
        val playerHandoff = remember { Animatable(0f) }
        var playerReturning by remember { mutableStateOf(false) }
        LaunchedEffect(playerReturning) {
            if (!playerReturning) return@LaunchedEffect
            playerHandoff.snapTo(1f)          // mount the black cover at 100% before anything re-lays-out
            playerReturning = false
            playerHandoff.animateTo(0f, tween(if (reduced) 0 else 220, easing = EmphasizedDecelerate))
        }
```

In the `Box(Modifier.fillMaxSize())`, **after** the `AnimatedVisibility` block added by plan 001, add:

```kotlin
        if (playerHandoff.value > 0f) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = playerHandoff.value)))
        }
```

4. **Thread the return event from NowScreen to the cover** — in `private fun NowScreen(…` add a parameter after `onVideoQuality: (Int) -> Unit = {},` (before the `lift` parameter from plan 001):

```kotlin
    onReturnFromFullScreen: () -> Unit = {},
```

Change the fullscreen dialog call in NowScreen (currently around `MusicApp.kt:2461–2470`) from:

```kotlin
        if (videoFullScreen && state.videoPlayback && player != null && state.recommendationEngine == RecommendationEngine.YOUTUBE_VIDEO) {
            FullScreenVideo(player,
                            host = LocalContext.current as? Activity,
                            …
                            onExitFullScreen = { videoFullScreen = false },
                            …)
        }
```

to:

```kotlin
                            onExitFullScreen = { videoFullScreen = false; onReturnFromFullScreen() },
```

5. **Wire the callback at the overlay call site** (inside the `Column` added by plan 001, same call that passes `lift = playerLift`):

```kotlin
                    NowScreen(…
                        onVideoQuality = onVideoQuality,
                        lift = playerLift,
                        onReturnFromFullScreen = { playerReturning = true })
```

6. **Entry scrim timing** — the picture-in now starts only after the activity reports landscape (step 2). No other change is required for entry; the existing fade-in of the picture from black now reads as a deliberate reveal instead of a black flash.

## Boundaries

- Do NOT use a `Dialog`-window alpha animation to fade the whole window; the cover must stay in the activity window so it also sits above the player page and its header.
- Do NOT change the inline surface's `RESIZE_MODE_ZOOM`/`RESIZE_MODE_FIT` behavior or the fullscreen `AndroidView`'s mode.
- Do NOT restore normal sensor orientation before the scrim is fully black (`delay(150)`); do NOT dismiss before portrait is confirmed (or the 1 s timeout hits).
- Do NOT add a new Easing; reuse `EmphasizedDecelerate` and existing `tween`.
- Do NOT commit under this skill.

## Verification

- **Mechanical**: `./gradlew :app:compileDebugKotlin` passes.
- **Feel check** (a human, on device):
  1. From a playing video in portrait, open fullscreen: black holds briefly, the picture fades in already in landscape — no intermediate portrait-stretched frame, no rotation of a half-visible video.
  2. Leave fullscreen via the exit arrow, via the swipe-down drag, and via system Back: in all three you see black through the whole rotation; the player page re-appears **only** after its contents are portrait again, with the video already running; the 220 ms fade from black into the player page is the only reveal.
  3. Drop `200 ms` to `0` temporarily on a build and observe that reduced motion works identically minus the fade.
  4. While holding the phone sideways, force a close and note whether portrait is restored (if the device is literally locked to landscape, the 1 s timeout prevents an infinite black screen).
- **Done when**: no frame of the exit shows a landscape-layout player page or a black 16:9 placeholder box behind the dialog; every exit path (arrow/button/swipe/Back) looks identical.
