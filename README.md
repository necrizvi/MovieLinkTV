# MovieLinkBD TV — Android TV Streaming & Media Browser

Lightweight Android TV app (Kotlin, minSdk 21 / Android 5.0) that dynamically
resolves and scrapes the MovieLinkBD network (`movielinkbd.one` + rotating
mirrors) and plays streams in a built-in Media3 (ExoPlayer) player with full
D-pad navigation.

## Features

- **Dynamic entry + failover**: hub (`movielinkbd.one`) → dynamic apex
  (`movielinkbd.cx`, redirects to the live rotating subdomain) → proxy and
  secondary mirrors, each candidate validated with a real catalog fetch before
  use. Manual domain override via the top-bar **Server / Domain** button.
- **Exact pagination (v1.1.8)**: "Page X of Y" label, PREV/NEXT disabled and
  dimmed at the boundaries, windowed numbered pills (1 … around current … last),
  and a D-pad numeric page-jump dialog (OK on the label) that preserves the
  category/search filter.
- **Stream extraction**: detail page → `iframe#mlbdHdFrame` (`/p/<token>`) →
  player page → `window.__PD2` JSON → per-episode HLS + MP4 → Media3 with
  automatic HLS↔MP4 failover. Sandboxed ad-blocked WebView player as fallback.
- **Silent recovery everywhere**: mirror TTL (15 min), cookie clear + mirror
  re-resolution on failures, relative link storage that survives domain
  rotation, and mid-playback stream-token refresh (resume at position − 2 s).
- **Old-device safety**: TLS 1.2 forced on API ≤ 24, relaxed trust fallback,
  persistent cookie jar, core-library desugaring, bounded memory (15 % heap
  image cache, RGB_565, capped grids), global crash handler + D-pad crash
  screen, Robolectric startup tests on API 21/24/25.

## Building from source

```bash
# Requirements: JDK 17+, Android SDK (compileSdk 34, build-tools 34.0.0)
./gradlew assembleRelease       # signed release APK
./gradlew assembleDebug         # debug variant (applicationId .debug)
./gradlew testDebugUnitTest     # Robolectric + JVM unit tests
```

Release signing uses environment variables (no credentials are committed):

```bash
export MLBD_KEYSTORE_PATH=/path/to/mlbd-release.keystore
export MLBD_KEYSTORE_PASSWORD=...
export MLBD_KEY_ALIAS=mlbdtv
export MLBD_KEY_PASSWORD=...
./gradlew assembleRelease
```

The binary assets (`gradle/wrapper/gradle-wrapper.jar` and the mipmap PNG
icons) are not present in this text-only import — download them from the
Gradle wrapper distribution / regenerate icons, or copy them from the source
ZIP before building.

## How dynamic entry & failover works (no hardcoded rotating subdomains)

1. **Hub** — `https://movielinkbd.one/` is fetched with a browser UA; the app
   extracts the active catalog URL from `a.mlbd-cta--main` and the proxy URL
   from `a.mlbd-cta--proxy`.
2. **Dynamic apex** — if the hub is Cloudflare-challenged, the app fetches
   `https://movielinkbd.cx/`, which redirects to the *current* rotating
   subdomain.
3. **Proxy & mirrors** — the extracted proxy, then
   `movielinkbd.tv/.com/.shop/.work`.
4. **Cache** — the last-known-good base URL is persisted (SharedPreferences)
   with a 15-minute TTL; a manual override always wins.

Every candidate must pass validation (HTTP 200 + real catalog marker + not a
challenge page) before use. The attempt list is finite and de-duplicated —
no infinite loops, 8 s connect timeout each.

## Ad blocking

The app never executes site JavaScript (Jsoup parse-only), so
`data-mlbd-click-ad` handlers, ad scripts and redirect overlays are inert.
Card links are additionally filtered to same-site hosts, and the WebView
fallback intercepts and drops every non-allow-listed/ad request.

## TV (D-pad) navigation

- Top bar: search box, Search, **Server / Domain** — all focusable.
- Category pills row (parsed live from `a.cat-btn`; minimal real-path
  fallback only if the dynamic nav is missing).
- Home rails (TOP 10 / NEW & POPULAR / MOVIES …) and catalog grids.
- Poster cards: emerald `#1FD196` focus ring; pills cyan `#37D9EE`.
- Pagination: PREV/NEXT + numbered pills + OK-on-label page jump.
- Player: OK = OSD controls, ←/→ = ±10 s silent seek, ↑/↓ = open OSD,
  BACK = hide/exit, aspect toggle (Fit/Fill/Zoom), audio/subtitle/quality
  track chooser; double-tap seeks with tap accumulation on touch devices.

## Memory discipline (1 GB RAM / Android 5.0)

- Coil: 15 % RAM cache, RGB_565 bitmaps, decode-size bounds, 64 MB disk cache.
- RecyclerViews: `itemAnimator = null`, small view cache.
- Grid caps: 120 cards per grid, 20 per rail; HTML bodies capped at 3 MB.
- Player: bounded LoadControl (~6 MB target buffer), small back buffer,
  player released in `onDestroy`, paused (decoders freed) in `onStop`.
- OkHttp: single client, 5-connection pool, per-request timeouts.
