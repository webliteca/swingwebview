---
generated_at: 2026-12-09T21:00:00-08:00
---

# REASONS Canvas: Give A View Its Own Throwaway Browser Data (015-001)

> Source story: `requirements/[User-story-15]give-a-view-its-own-throwaway-browser-data.md` →
> **[STORY-015-001]**.
> Analysis: `spdd/analysis/GGQPA-XXX-202612092059-[Analysis]-give-a-view-its-own-throwaway-browser-data.md`.
>
> One construct-time choice on the Swing component — **ephemeral data** — carried into new create
> entry points with a flags argument. The old entry points stay and mean "flags = 0", so nothing an
> existing caller does changes. A sibling of [[29-Print-A-Page-To-Pdf]] in its capability-probe
> shape (`PdfPrinting.isAvailable`), and of [[22]] (`clearCache`) and the cookies API, which this
> Canvas re-points at the view's own store on Linux.

## REASONS-Implements

- `src/ca/weblite/webview/EphemeralData.java` — **new**: the create flag, the capability probe,
  the two fixed messages.
- `src/ca/weblite/webview/WebViewNative.java` — **edited**: three native declarations.
- `src/ca/weblite/webview/PasswordDispatcher.java` — **edited**: a `suppressed` flag that every
  automatic save/fill path honours beside `enabled` (D11).
- `src/ca/weblite/webview/EmbeddedWebView.java` — **edited**: `attach(parent, debug, ephemeral)`.
- `src/ca/weblite/webview/OffscreenWebView.java` — **edited**: `create(w, h, debug, ephemeral)`.
- `src/ca/weblite/webview/swing/WebViewComponent.java` — **edited**: `setEphemeral`, `isEphemeral`,
  `isEphemeralDataSupported`, the `isEngineCreated` hook, the password-manager gate.
- `src/ca/weblite/webview/swing/WebViewHeavyweightComponent.java` — **edited**: the hook, the
  probe-then-create at `createPeer`.
- `src/ca/weblite/webview/swing/WebViewLightweightComponent.java` — **edited**: the hook, the
  probe-then-create at `addNotify`.
- `src_c/webkit_loader.h`, `src_c/webkit_shim.h` — **edited**: the optional `WK_OPT_EPHEMERAL` group.
- `src_c/webview_embed.cpp` — **edited**: the GTK offscreen ephemeral view, the cookie and cache
  re-point, the Cocoa non-persistent store, three JNI exports.
- `windows/webview_embed.cc` — **edited**: the throwaway user data folder, its reference-counted
  deletion and start-up sweep, three JNI exports.
- `test/ca/weblite/webview/EphemeralDataTest.java` — **new**.
- `test/ca/weblite/webview/swing/WebViewComponentEphemeralTest.java` — **new**.
- `demos/WebViewEphemeralDemo/` — **new**: the side-by-side demo with an `EPHEMERALDEMO_AUTO=1` check
  run.
- `run-linux-ephemeral-demo.sh`, `run-mac-ephemeral-demo.sh`, `run-windows-ephemeral-demo.bat` —
  **new**.
- `README.md` — **edited**: one section, "Ephemeral (private) views".

## Decisions (resolved here)

- **D1 — The choice is construct-time.** `WebViewComponent.setEphemeral(boolean)` is valid only
  while no engine exists. After that it throws `IllegalStateException(EphemeralData.TOO_LATE)`, and
  the view keeps its store (AC8). There is no live toggle, because no engine can move a view
  between stores.
- **D2 — Never fall back to the shared store.** A component marked ephemeral where
  `EphemeralData.isAvailable(heavyweight)` is false creates **no engine**. Its create step throws
  `IllegalStateException(EphemeralData.NOT_AVAILABLE)` from the same place that already throws on a
  create failure: `createPeer` (heavyweight) or `addNotify` (lightweight) (AC9).
- **D3 — New entry points with flags; old ones delegate.** `webview_embed_create_ex(component,
  debug, flags)` and `webview_offscreen_create_ex(w, h, debug, flags)`, with
  `EphemeralData.FLAG_EPHEMERAL = 1`. The existing `webview_embed_create` and
  `webview_offscreen_create` exports call the same factories with flags 0. Adopt-popup entry points
  are unchanged, because an adopted child's store comes from its opener (D7).
- **D4 — Probe per mode.** `webview_ephemeral_available(heavyweight)` answers:
  - macOS heavyweight → true;
  - Windows heavyweight → true;
  - Linux lightweight → true only if every `WK_OPT_EPHEMERAL` symbol resolved;
  - Linux heavyweight → **false** (out of scope and never verified here, per the repo rule);
  - every other combination → false.

  `EphemeralData.isAvailable(boolean)` catches `Throwable` → false, like `PdfPrinting.isAvailable`.
- **D5 — Linux: an ephemeral view on the default context.** `g_object_new(webkit_web_view_get_type(),
  "is-ephemeral", TRUE, NULL)` replaces `webkit_web_view_new()` for an ephemeral offscreen engine.
  WebKitGTK gives each such view its own in-memory `WebKitWebsiteDataManager` while it stays on the
  default context. So the custom schemes (`gtk_install_schemes_once`), the security-manager
  registrations and the context's `download-started` hook all apply unchanged (AC6), and two
  ephemeral views do not share (AC3). Related views made by `webkit_web_view_new_with_related_view`
  take the opener's data manager (AC5).
- **D6 — Linux: per-view store for cookies and cache.** For a view where `webkit_web_view_is_ephemeral`
  is true:
  - the cookies API reads `webkit_website_data_manager_get_cookie_manager(webkit_web_view_get_website_data_manager(view))`
    instead of the context's cookie manager;
  - `gtk_clear_cache` calls `webkit_website_data_manager_clear(manager, MEMORY_CACHE | DISK_CACHE,
    0, NULL, NULL, NULL)` instead of `webkit_web_context_clear_cache`.

  Ordinary views keep today's calls exactly (AC7). Without this, an ephemeral view's `getCookies`
  would read the user's shared cookies.
- **D7 — Popups inherit; adoption ignores the adopter's flag.** The adopting component's
  `isEphemeral()` reports its own choice. The adopted child lives in its opener's store on every
  platform (documented in Javadoc and the README).
- **D8 — macOS: a fresh non-persistent store per engine.** In `cocoa_create_engine`, immediately
  after `e->config = [WKWebViewConfiguration new]` and before the `WKWebView` is made from it, an
  ephemeral engine calls `setWebsiteDataStore:[WKWebsiteDataStore nonPersistentDataStore]`.
  `nonPersistentDataStore` returns a new store on each call, so ephemeral views do not share (AC3).
  The cookies API and `clearCache` already read `config.websiteDataStore`, so they need no change.
  Popups are created from the configuration WebKit hands the delegate, which carries the opener's
  store. **ON-DEVICE VALIDATION REQUIRED (macOS)** for AC5 on the adopt path.
- **D9 — Windows: a throwaway user data folder per ephemeral engine.**
  - Location: `%TEMP%\swingwebview-ephemeral-<pid>-<seq>-<tick>`, created before
    `CreateCoreWebView2EnvironmentWithOptions` and passed in place of
    `resolve_webview2_user_data_folder`'s answer. `WEBVIEW2_USER_DATA_FOLDER` is ignored for
    ephemeral engines.
  - The same `win_scheme_environment_options()` is passed, so schemes keep working (AC6).
  - If the folder can't be created, creation fails (returns 0). It never falls back to the shared
    folder (D2).
- **D10 — Windows: the folder is reference-counted and deleted after teardown.**
  - Ownership: a `std::shared_ptr<EphemeralFolder>` held by the `Engine`, copied to each retained
    popup and adopted child that shares the opener's environment. Its destructor starts a detached
    thread that deletes the folder recursively (FindFirstFileW / DeleteFileW / RemoveDirectoryW,
    since the build is C++11 and has no `std::filesystem`), retrying 40 times at 250 ms, because
    the browser process exits asynchronously after `Close()` and SDK 0.8.355 has no
    `BrowserProcessExited` event.
  - **Sweep:** the first ephemeral create in a process deletes every `%TEMP%\swingwebview-ephemeral-<pid>-*`
    folder whose `<pid>` is not a running process (`OpenProcess` fails), clearing anything left by
    a crash (AC4, "no temporary folders left behind").
- **D11 — Password manager stays out.** `PasswordDispatcher` decisions for an ephemeral component
  return "don't offer / don't fill", whatever `setPasswordManagerEnabled` says. `isPasswordManagerEnabled()`
  answers false for an ephemeral component (AC10). The programmatic credential-store methods are
  untouched: they act on the application's store, not the page.

## R · Requirements

Implement a per-view private-browsing mode for `WebViewComponent`. An application chooses it before
the view is first displayed. The view then keeps cookies, storage, cache and service workers in
memory only, shares them with nothing but its own popups, discards them on dispose, and never writes
to the shared profile. Applications that don't ask see no change. Where isolation is impossible,
refuse rather than share.

## E · Entities

```mermaid
classDiagram
direction TB

class EphemeralData {
    +int FLAG_EPHEMERAL = 1
    +String NOT_AVAILABLE
    +String TOO_LATE
    +isAvailable(boolean heavyweight) boolean
    +flags(boolean ephemeral) int
}

class WebViewComponent {
    -boolean ephemeral
    +setEphemeral(boolean) WebViewComponent
    +isEphemeral() boolean
    +isEphemeralDataSupported() boolean
    #isEngineCreated() boolean
}

class WebViewHeavyweightComponent
class WebViewLightweightComponent

class EmbeddedWebView {
    +attach(Component, boolean debug, boolean ephemeral) EmbeddedWebView
}
class OffscreenWebView {
    +create(int w, int h, boolean debug, boolean ephemeral) OffscreenWebView
}

class NativeEngine {
    <<native>>
    ephemeral store: macOS nonPersistent / GTK is-ephemeral / WebView2 temp folder
}

class EphemeralFolder {
    <<Windows native>>
    +wstring path
    ~EphemeralFolder() delete with retries
}

WebViewComponent <|-- WebViewHeavyweightComponent
WebViewComponent <|-- WebViewLightweightComponent
WebViewHeavyweightComponent --> EmbeddedWebView : creates
WebViewLightweightComponent --> OffscreenWebView : creates
EmbeddedWebView --> NativeEngine : webview_embed_create_ex
OffscreenWebView --> NativeEngine : webview_offscreen_create_ex
WebViewComponent ..> EphemeralData : probe, messages
NativeEngine "1" --> "0..1" EphemeralFolder : Windows only, shared with popups
```

## A · Approach

1. **Java API**: one boolean on the abstract component, beside the other pre-display settings.
   Each subclass consults the probe and passes the flag at the moment it creates its engine. The
   abstract class owns the rule (D1) through a protected `isEngineCreated()` hook. Messages are
   constants in `EphemeralData`, so tests compare against them.
2. **Native entry points**: `_ex` variants with a flags int (D3), keeping the old signatures. That
   makes the change additive for natives, shaded copies and existing callers. The probe is one
   more export, answering per mode (D4).
3. **Per platform**: the narrowest change that isolates the store without moving the
   infrastructure around it:
   - Linux: an ephemeral view on the shared context (D5, D6);
   - macOS: a store on the per-engine configuration (D8);
   - Windows: a per-engine folder, since each engine already makes its own environment (D9, D10).
4. **Verification**: unit tests for the Java rules with no natives. On Linux, a demo with an
   `*_AUTO=1` check run against a loopback server in lightweight mode under Xvfb, covering AC1–AC7.
   macOS and Windows are validated on-device with the same demo.

## S · Structure

- `WebViewComponent` → `EphemeralData` (probe, messages) and → `PasswordDispatcher` (D11 gate).
- `WebViewHeavyweightComponent.createPeer` → `EmbeddedWebView.attach(canvas, debug, ephemeral)` →
  `WebViewNative.webview_embed_create_ex` → `cocoa_create_engine(…, flags)` /
  `embed_win::create_engine(…, flags)` (Linux heavyweight never reaches it, D4).
- `WebViewLightweightComponent.addNotify` → `OffscreenWebView.create(w, h, debug, ephemeral)` →
  `webview_offscreen_create_ex` → `gtk_off_create_engine(…, flags)`.
- Native cookie and cache helpers branch on the view (GTK) and stay as they are elsewhere.
- Windows `Engine` and `RetainedPopup` each hold `std::shared_ptr<EphemeralFolder>` (null for
  ordinary engines).

## O · Operations

### 1. `EphemeralData` (**new**, `ca.weblite.webview`)
- `public static final int FLAG_EPHEMERAL = 1;`
- `NOT_AVAILABLE = "Ephemeral browser data is not available in this version of the native library."`
- `TOO_LATE = "Ephemeral data must be chosen before the WebView is first displayed."`
- `static boolean isAvailable(boolean heavyweight)`: `try { return
  WebViewNative.webview_ephemeral_available(heavyweight ? 1 : 0); } catch (Throwable t) { return
  false; }`
- `static int flags(boolean ephemeral)`: `ephemeral ? FLAG_EPHEMERAL : 0`.
- Final class, private constructor, Javadoc citing Canvas 39.

### 2. `WebViewNative` (**edited**)
- `native static long webview_embed_create_ex(java.awt.Component parent, int debug, int flags);`
- `native static long webview_offscreen_create_ex(int w, int h, int debug, int flags);`
- `native static boolean webview_ephemeral_available(int heavyweight);`
- Each has a comment block in the file's style, naming D3 and D4.

### 3. `EmbeddedWebView` / `OffscreenWebView` (**edited**)
- `EmbeddedWebView.attach(Component parent, boolean debug, boolean ephemeral)`: same checks as
  `attach(parent, debug)`, then `webview_embed_create_ex(parent, debug?1:0,
  EphemeralData.flags(ephemeral))`. `attach(parent, debug)` delegates with `false`.
- `OffscreenWebView.create(int w, int h, boolean debug, boolean ephemeral)`: same, through
  `webview_offscreen_create_ex`. `create(w, h, debug)` delegates with `false`.
- Delegation with `false` calls the `_ex` export only when `ephemeral` is true, and otherwise the
  original export, so a native without `_ex` keeps working for ordinary views (AC7).

### 4. `WebViewComponent` (**edited**)
- Field `private volatile boolean ephemeral;`
- `public final WebViewComponent setEphemeral(boolean e)`: if `isEngineCreated()`, throw
  `new IllegalStateException(EphemeralData.TOO_LATE)`; else set and return `this`.
- `public final boolean isEphemeral()`.
- `public final boolean isEphemeralDataSupported()`: `EphemeralData.isAvailable(isHeavyweight())`.
- `protected boolean isEngineCreated()`, answering `false` on the base class (so the existing test
  doubles that subclass it need no change); both real components override it.
- `setEphemeral(e)` also calls `passwordDispatcher.setSuppressed(e)`. `PasswordDispatcher` gains
  `private volatile boolean suppressed` with `setSuppressed`/`isSuppressed`, and each automatic
  path's `if (disposed || !enabled) return;` becomes `if (disposed || !enabled || suppressed)
  return;`. `isPasswordManagerEnabled()` returns `!ephemeral && passwordDispatcher.isEnabled()`
  (D11).

### 5. Heavyweight / lightweight (**edited**)
- Both implement `isEngineCreated()` as `embedded != null` / `engine != null`.
- Heavyweight `createPeer`, non-adopt branch: if `isEphemeral() &&
  !EphemeralData.isAvailable(true)`, throw `IllegalStateException(EphemeralData.NOT_AVAILABLE)` with
  `embedded` left null. Otherwise `EmbeddedWebView.attach(canvas, debug, isEphemeral())`.
- Lightweight `addNotify`, non-adopt branch: the same check with `isAvailable(false)`, throwing
  before `OffscreenWebView.create(w, h, debug, isEphemeral())`.
- Adopt branches are unchanged (D7).

### 6. Linux native (**edited**, `src_c/webkit_loader.h`, `src_c/webkit_shim.h`, `src_c/webview_embed.cpp`)
- Loader: `#if WEBKIT_CHECK_VERSION(2, 16, 0)`, `WK_OPT_EPHEMERAL(X)` =
  `webkit_web_view_get_type`, `webkit_web_view_is_ephemeral`,
  `webkit_web_view_get_website_data_manager`, `webkit_website_data_manager_get_cookie_manager`,
  `webkit_website_data_manager_clear`. Added to `WK_WEBKIT_OPT_SYMS`. Shim: the five redirects
  under an "optional — test WK_HAS" comment. The `WEBKIT_WEB_VIEW` cast neutralisation stays, and
  `webkit_web_view_get_type` is called only through the table.
- Helper `static bool gtk_ephemeral_supported()`: `WK_HAS` of all five.
- `gtk_off_create_engine(JNIEnv*, int, int, jint debug, GtkWidget *existing_web = nullptr, int
  flags = 0)`: when `!existing_web && (flags & 1)`, call `e->web = GTK_WIDGET(g_object_new(
  webkit_web_view_get_type(), "is-ephemeral", TRUE, NULL))`. Otherwise keep today's line. If the
  flag is set but `!gtk_ephemeral_supported()`, return nullptr (Java has already refused; this is
  belt and braces).
- Cookie query (`webkit_web_context_get_cookie_manager` site): if `gtk_ephemeral_supported() &&
  webkit_web_view_is_ephemeral(view)`, take the manager from the view's data manager (D6).
- `gtk_clear_cache`: the same branch, calling `webkit_website_data_manager_clear` with
  `(WebKitWebsiteData)(WEBKIT_WEBSITE_DATA_MEMORY_CACHE | WEBKIT_WEBSITE_DATA_DISK_CACHE)`,
  timespan 0, and no callback.
- Exports, inside the `extern "C"` block just before "Print to PDF — Canvas 29". The JNI header
  does not declare them, so outside that block they would get C++-mangled names the JVM cannot
  resolve:
  - `webview_1offscreen_1create_1ex` → GTK `gtk_off_create_engine(env, w, h, debug, nullptr,
    flags)`, else 0;
  - `webview_1embed_1create_1ex` → GTK: flags 0 → `gtk_create_engine` as today, flags ≠ 0 → 0
    (D4); Cocoa → `cocoa_create_engine(env, component, 0, debug, flags)`;
  - `webview_1ephemeral_1available(jint heavyweight)` → GTK: `!heavyweight &&
    gtk_ephemeral_supported()`; Cocoa: `heavyweight != 0`; else false.

### 7. macOS native (**edited**, Cocoa section of `src_c/webview_embed.cpp`)
- `cocoa_create_engine` gains a trailing `int flags = 0`. After `e->config = …new`, if `flags & 1`:
  `id store = msg(objc_cls("WKWebsiteDataStore"), sel("nonPersistentDataStore"));
  msg<void, id>(e->config, sel("setWebsiteDataStore:"), store);` before `cocoa_install_schemes`.
- Existing callers pass nothing, so flags default to 0.

### 8. Windows native (**edited**, `windows/webview_embed.cc`)
- `struct EphemeralFolder { std::wstring path; ~EphemeralFolder(); }`. The destructor copies `path`
  into a detached `std::thread` that calls `win_delete_tree(path)` up to 40 times, 250 ms apart,
  stopping on success.
- `static bool win_delete_tree(const std::wstring&)`: recursive FindFirstFileW/FindNextFileW,
  clears `FILE_ATTRIBUTE_READONLY` before DeleteFileW, then RemoveDirectoryW. True when the root is
  gone.
- `static std::shared_ptr<EphemeralFolder> win_make_ephemeral_folder()`: `GetTempPathW` + `L"swingwebview-ephemeral-"`
  + pid + `-` + an atomic sequence + `-` + `GetTickCount64()`. `CreateDirectoryW`, returning null on
  failure. On the first call in the process (static once-flag), run `win_sweep_ephemeral_folders()`
  first.
- `win_sweep_ephemeral_folders()`: enumerate `%TEMP%\swingwebview-ephemeral-*`. Parse the pid. If
  `OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid)` fails, call `win_delete_tree` once;
  otherwise close the handle and skip.
- `Engine` gains `std::shared_ptr<EphemeralFolder> ephemeral;`. The retained-popup record gains the
  same field, copied from the opener when it is retained and moved onto the adopted engine.
- `create_engine(JNIEnv*, jobject, int debug, int flags = 0)`: when `flags & 1`, set `e->ephemeral =
  win_make_ephemeral_folder()`. If that is null, fail creation (return nullptr, after the JAWT checks
  and before starting the thread). `engine_thread` uses `e->ephemeral->path` in place of
  `resolve_webview2_user_data_folder` when `e->ephemeral` is set. Scheme options are unchanged.
- `destroy_engine`: `e->ephemeral.reset()` after the controller is closed and the worker is told to
  quit, which happens before `delete e`.
- Exports, inside the `extern "C"` block just before "Print to PDF — Canvas 29 D10" (same
  reason): `webview_1embed_1create_1ex` → `embed_win::create_engine(env, component, debug, flags)`;
  `webview_1offscreen_1create_1ex` → 0; `webview_1ephemeral_1available(jint heavyweight)` →
  `heavyweight != 0`.

### 9. Tests, demo, README (**new**/**edited**)
- `EphemeralDataTest`: `flags`; the messages' exact text; `isAvailable` is false (not throwing)
  with no natives loaded.
- `WebViewComponentEphemeralTest` (a test-double subclass of `WebViewComponent` with a settable
  `isEngineCreated`, in the style of `WebViewComponentUserAgentTest`):
  - default false;
  - set before creation works and chains;
  - set after creation throws `TOO_LATE` and leaves the value;
  - `isPasswordManagerEnabled()` is false when ephemeral, even after `setPasswordManagerEnabled(true)`.
- `demos/WebViewEphemeralDemo`: a loopback server (pattern of `WebViewCookieDemo`) with `/set?v=`,
  `/echo` and `/ls` pages, and two components side by side, ordinary and ephemeral. With
  `EPHEMERALDEMO_AUTO=1` it checks AC1, AC2, AC3 (a second ephemeral view), AC4 (dispose and
  recreate), AC5 (a `window.open` popup adopted into a third component), AC6 (a custom-scheme
  page, and a download from an `<a download>` link, with an ordinary view downloading first as the
  baseline: if that baseline sees no download, the check is reported INFO rather than FAIL), AC7 (two ordinary views share), and `getCookies` on the ephemeral view not
  returning the shared cookie. Prints `PASS`/`FAIL` per check and exits 0 only if every check
  passes.
- `run-linux-ephemeral-demo.sh` (lightweight only), `run-mac-ephemeral-demo.sh`,
  `run-windows-ephemeral-demo.bat`, in the shape of the cookie-demo scripts.
- README: "Ephemeral (private) views": the call, what is isolated, popups, the Windows second
  browser process and temp folder, Linux heavyweight not supported, WebKitGTK ≥ 2.16.

## N · Norms

1. Javadoc on every new public member cites "Canvas 39 Dn". Native comments cite the same.
2. Messages are constants in `EphemeralData`; nowhere else spells them.
3. JNI exports live in the existing `extern "C"` blocks. They never throw into Java and answer 0 or
   false on unsupported paths.
4. New GTK symbols are optional (`WK_OPT_*` + `WK_HAS`). A missing symbol must not fail library load.
5. Existing signatures are kept. New parameters are trailing with defaults (C++) or overloads (Java).
6. Linux verification is lightweight only, under Xvfb. macOS and Windows code is marked
   "ON-DEVICE VALIDATION REQUIRED" where it can't be exercised here.

## S · Safeguards

1. **No silent sharing**: an ephemeral request never produces a view on the shared store, whether
   the native is old, the symbols are missing, the folder can't be created, or it's Linux
   heavyweight (D2, D4, D9).
2. **Default untouched**: with `setEphemeral` never called, every native call path is byte-for-byte
   today's: old exports, `webkit_web_view_new`, the context cookie manager, the shared folder (AC7).
3. **Per-view APIs address the view's store**: an ephemeral view's `getCookies` and `clearCache`
   never read or clear the shared store (D6).
4. **No residue**: macOS and Linux keep ephemeral data in memory only. On Windows the folder is
   deleted after the last engine using it is torn down, and leftovers from dead processes are swept
   (D10).
5. **Popups**: a popup of an ephemeral view never lands in the shared store (D5, D7, D8, D10).
6. **Password manager**: never offers or fills in an ephemeral view (D11).
7. **Threading**: the GTK work runs on the GtkPump thread, Cocoa on the AppKit path already used by
   `cocoa_create_engine`, and Windows deletion off the worker thread. Nothing blocks the EDT longer
   than creation does today.
8. **Compatibility**: C++11 on all platforms. No new link-time dependency. WebView2 SDK 0.8.355
   unchanged.
