# SPDD Analysis: Give A View Its Own Throwaway Browser Data

## Original Business Requirement

Source: `requirements/[User-story-15]give-a-view-its-own-throwaway-browser-data.md` — **[STORY-015-001]**,
read in full. Its essentials, verbatim:

> Let an application mark one `WebViewComponent`, before it is first shown, as **ephemeral**:
> everything a site stores in it — cookies, local and session storage, IndexedDB, the HTTP cache,
> service workers — is kept only in memory for that view (and the popups it opens), is invisible to
> every other view, and is gone when the view is disposed. Views that are not marked keep today's
> shared, persistent store, unchanged.

Scope In: a way to make a component ephemeral before its native view is created, read the choice
back, and ask whether the loaded native library supports it; isolation from all other views,
ordinary and ephemeral; popups share the opener's ephemeral data; disposal discards it and nothing
reaches the shared profile on disk; custom URL schemes, downloads, the cookies API, content rules,
navigation and permission decisions, print and PDF keep working; the password manager is never
offered; a side-by-side demo.

Scope Out: named or persistent separate stores; switching after creation; the standalone `WebView`
window; the heavyweight component on Linux; network restrictions.

ACs AC1–AC10 as written in the story (cookie isolation both ways, between two ephemeral views,
gone after disposal and never on disk, popups inherit, schemes and downloads still work, default
unchanged, too-late refusal, older-native refusal rather than silent sharing, password manager
stays out).

## Domain Concept Identification

### Existing Concepts (from codebase)
- **Swing component** (`swing.WebViewComponent`, abstract; `WebViewHeavyweightComponent` on macOS
  and Windows, `WebViewLightweightComponent` on Linux): holds "pending" settings (init scripts,
  bindings, User-Agent, resolver, content rules) and replays them onto the engine wrapper when it
  is created at display time. This is where a pre-creation choice already lives.
- **Engine wrappers** (`EmbeddedWebView` for heavyweight, `OffscreenWebView` for lightweight):
  created by `webview_embed_create(parent, debug)` / `webview_offscreen_create(w, h, debug)`. The
  offscreen engine exists on Linux only; macOS and Windows have no offscreen engine.
- **Browser data store** — today implicit and shared:
  - *Linux*: every view is made by `webkit_web_view_new()` on the default `WebKitWebContext`
    (`gtk_off_create_engine`, `src_c/webview_embed.cpp`). The default context also carries the
    custom URL schemes (`gtk_install_schemes_once`) and the `download-started` hook. The cookies API
    (`webkit_web_context_get_cookie_manager`) and `clearCache` (`webkit_web_context_clear_cache`)
    both address the **context**, not the view.
  - *macOS*: each engine makes its own `WKWebViewConfiguration` and leaves its `websiteDataStore`
    at the default. The cookies API and `clearCache` already read the store **from the engine's
    configuration**, and popups are created from the opener's configuration.
  - *Windows*: each engine calls `CreateCoreWebView2EnvironmentWithOptions` with the one user data
    folder from `resolve_webview2_user_data_folder` (overridable by `WEBVIEW2_USER_DATA_FOLDER`), so
    all engines share one profile and browser process. Popups are made from `e->environment`.
    Schemes are declared on the environment options (`win_scheme_environment_options`). Built
    against WebView2 SDK 0.8.355.
- **Capability probe** pattern (`PdfPrinting.isAvailable()` → `webview_pdf_available()`, false on
  `UnsatisfiedLinkError`), and the fixed-message convention (`NOT_AVAILABLE`, `NOT_ATTACHED`).
- **Popups** (adopt and native window): Linux children are created with
  `webkit_web_view_new_with_related_view(opener)`; macOS children from the configuration WebKit
  hands the delegate; Windows from the opener's environment.
- **Password manager** (Canvas 27): opt-in per component via `setPasswordManagerEnabled`.

### New Concepts Required
- **Ephemeral data choice**: a per-component, construct-time flag. Once the engine exists it is
  fixed. It travels to the native create call; it is never a setter on a live engine.
- **Ephemeral store (per platform)**: macOS a fresh non-persistent `WKWebsiteDataStore` per engine;
  Linux an ephemeral `WebKitWebView` (`is-ephemeral`), which WebKitGTK gives its own in-memory data
  manager while it stays on the default context; Windows a fresh, uniquely named temporary user
  data folder, which is a separate profile and browser process.
- **Ephemeral capability probe**: whether the loaded native supports the choice.
- **Throwaway folder lifecycle** (Windows only): created at engine creation, deleted after the
  engine and its browser process are gone, and swept at next start if deletion failed.

### Key Business Rules
- **Never fall back silently to the shared store**: an ephemeral request that cannot be honoured
  fails creation with a message (AC9). It is a privacy guarantee, not a preference.
- **Fixed at creation**: asking after display is refused, and the view keeps its store (AC8).
- **One store per ephemeral view, shared with its popups only** (AC3, AC5).
- **Default untouched**: no code path for an ordinary view changes behaviour (AC7).
- **Per-view APIs must address the view's store, not the shared one**: the cookies API and
  `clearCache` on Linux currently address the shared context, so for an ephemeral view they would
  read or clear the user's store. That is an implicit rule the requirement depends on.
- **Password manager is off** for an ephemeral view, whatever the application set (AC10).

## Strategic Approach

### Solution Direction
- Add a pre-creation choice on the Swing component, beside the existing pending settings. Pass it
  into new create entry points that carry a flags argument, and keep the old ones as "flags = 0" so
  existing callers and adopt-popup paths are unchanged.
- Native per platform:
  - macOS: put a non-persistent data store on the engine's configuration before the `WKWebView` is
    created from it.
  - Linux: construct the view as ephemeral on the default context, and re-point the cookies API and
    `clearCache` at the view's own data manager.
  - Windows: a fresh temp user data folder for that engine's environment, the same scheme
    environment options, and deletion after teardown.
- Probe through a new `available` entry point, following the PDF pattern.
- Prove it with a demo and an `*_AUTO=1` smoke run on Linux, in lightweight mode, against a local
  cookie server, as `WebViewCookieDemo` already does.

### Key Design Decisions
- **Linux: ephemeral view on the default context vs a separate ephemeral context.** A separate
  `webkit_web_context_new_ephemeral()` would need the schemes, the security-manager registrations
  and the `download-started` hook re-installed on it, and every "default context" assumption
  revisited. An `is-ephemeral` view stays on the default context, so schemes and downloads keep
  working untouched, and WebKitGTK gives each such view its own in-memory data manager. Related
  views (popups) inherit the opener's. → **Ephemeral view on the default context.**
- **Windows: InPrivate vs separate folder.** InPrivate needs controller options from a newer SDK
  than the vendored 0.8.355, and an SDK upgrade is its own change. A separate folder works with the
  current SDK, at the cost of a second browser process and folder clean-up. → **Separate temp
  folder**; InPrivate is noted as a later improvement.
- **Linux heavyweight**: out of scope and never verified here (repo rule). → It refuses the
  ephemeral choice with the "not available" message rather than shipping an untested path.
- **API shape**: a construct-time choice (a setter valid only before display, or a factory) rather
  than a live toggle. → Decided in the Canvas, following the existing `setUserAgent`-before-display
  idiom.

### Alternatives Considered
- **Clearing the shared store on close**: deletes the user's own data and is not isolation.
  Rejected.
- **A per-process "private mode" switch**: makes every view ephemeral, so the user's own browsing
  can't live beside it. Rejected.
- **Named persistent profiles now**: more API, plus on-disk lifecycle questions on three engines.
  Deferred by the user's choice (ephemeral only).

## Risk & Gap Analysis

### Requirement Ambiguities
- **"Service workers" on an ephemeral view**: engines allow them in memory, discarded with the
  store. Read the story as "isolated and discarded", not "disabled".
- **`WEBVIEW2_USER_DATA_FOLDER` set by the host**: an ephemeral view must ignore it (otherwise it
  is shared). The Canvas should state that.
- **Older-native detection**: Java and natives ship in one jar, so AC9 mainly guards mismatched
  shaded copies (the lockstep hazard downstream). The probe is cheap and keeps the guarantee honest.

### Edge Cases
- **Adopted popup of an ephemeral opener** keeps the opener's store on all three platforms. Linux
  and Windows by construction; macOS via the configuration WebKit hands the delegate. Needs an
  explicit check (AC5).
- **`getCookies` and `clearCache` on a Linux ephemeral view** currently hit the shared context: a
  privacy leak if not re-pointed.
- **Two ephemeral views created concurrently on Windows** need distinct folders (a unique name per
  engine).
- **Windows folder deletion** fails while the browser process still holds files; process exit is
  asynchronous and the old SDK has no exit event. Retry after teardown, and sweep leftover folders
  matching the library's prefix at the next start.
- **Crash or kill**: macOS and Linux leave nothing (memory only). Windows leaves a folder until the
  next sweep.

### Technical Risks
- **WebKitGTK minimum version**: `is-ephemeral` and per-view data manager accessors need WebKitGTK
  2.16 or later. The loader resolves symbols at runtime, so the new symbols must be optional, with
  the probe answering false when they are missing.
- **macOS and Windows unverifiable in this environment**: only Linux lightweight can be run here.
  macOS and Windows code must be written to compile by inspection and verified on-device, as other
  Canvases flag "ON-DEVICE VALIDATION REQUIRED".
- **Windows second browser process**: memory cost per ephemeral view. Acceptable for a research
  browser; noted in the docs.
- **Lockstep downstream**: consumers that shade the library (webview-run) must ship the matching
  natives. Outside this repo, but the probe protects against it.

### Acceptance Criteria Coverage
| AC# | Description | Addressable? | Gaps/Notes |
|-----|-------------|--------------|------------|
| 1 | Ephemeral view doesn't see shared cookies | Yes | Verified on Linux by demo; macOS/Windows on-device |
| 2 | Shared view doesn't see ephemeral data | Yes | Same |
| 3 | Two ephemeral views isolated | Yes | Per-view store on all three |
| 4 | Gone after disposal, never on disk | Yes | Windows needs folder deletion + sweep |
| 5 | Popups inherit opener's store | Yes | macOS adopt path needs on-device check |
| 6 | Schemes and downloads still work | Yes | Linux by staying on the default context; Windows by reusing scheme options |
| 7 | Default unchanged | Yes | Old create entry points delegate with flags 0 |
| 8 | Too-late choice refused | Yes | Java-side check |
| 9 | Older native refuses rather than shares | Yes | Probe + creation refusal |
| 10 | Password manager stays out | Yes | Java-side gate on the component |
