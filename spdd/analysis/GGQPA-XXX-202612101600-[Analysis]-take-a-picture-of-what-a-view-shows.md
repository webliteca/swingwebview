# SPDD Analysis: Take A Picture Of What A View Shows

## Original Business Requirement

Source: `requirements/[User-story-16]take-a-picture-of-what-a-view-shows.md` — **[STORY-016-001]**, read in
full. In short: `WebViewComponent.takeSnapshot()` returns, asynchronously and on the event thread, a
`BufferedImage` of what the view shows, drawn by the engine (never a screen capture), including for a view that
is in a window but clipped out of sight; `isSnapshotSupported()` says whether the native library can. macOS and
Windows use the heavyweight component, Linux the lightweight one. ACs AC1–AC8: a shown view, a clipped view, no
permission, not attached, closed while waiting, older native, unsupported mode or runtime, exactly once.

## Domain Concept Identification

### Existing Concepts (from codebase)
- **Swing component** (`swing.WebViewComponent`; `WebViewHeavyweightComponent` on macOS and Windows,
  `WebViewLightweightComponent` on Linux). Canvas 29's print-to-PDF gives the shape to copy: a public method
  returning a `CompletableFuture`, a `protected …OnPeer` hook returning false when there is no peer, a list of
  pending requests failed with "The WebView was closed." on teardown, a `protected …Available()` seam for
  headless tests, and a static `is…Supported()`.
- **Request plumbing** (`PdfPrinting.Request`): a future plus a one-shot callback object the native side answers
  once, completing on a given executor (the EDT for the component).
- **Engine wrappers**: `EmbeddedWebView` (heavyweight) calls the natives through `WebViewNative`, anchoring the
  callback in `heap` until it fires. `OffscreenWebView.snapshot(int[], w, h)` already copies the offscreen
  engine's pixels; the lightweight component paints from it in `paintComponent`.
- **Native upcall pattern**: `PdfJob`/`pdf_finish` in `src_c/webview_embed.cpp` and `windows/webview_embed.cc`
  (global ref, attach/detach, exception clearing, exactly once). macOS answers off AppKit main on a detached
  thread (`cocoa_pdf_finish_async`). Exports live inside the `extern "C"` blocks (Canvas 29 D11). Block literals
  are used in the Cocoa code (`^(id list, id error) {…}`); WebView2 handlers derive from `CallbackBase<…>`.

### New Concepts Required
- **Snapshot request**: a future of `BufferedImage` and a callback `onSnapshotFinished(byte[] png, String error)`.
  The engines hand back PNG bytes; Java decodes them with `ImageIO`, so no pixel layout crosses JNI.
- **Snapshot capability**: `webview_snapshot_available()`, probed inside a catch-all as `PdfPrinting.isAvailable()`.

### Key Business Rules
- The engine draws the picture; no screen capture, no permission prompt.
- Every path answers exactly once; nothing throws into Java.

## Strategic Approach

### Solution Direction
- **macOS**: `-[WKWebView takeSnapshotWithConfiguration:completionHandler:]` (10.13+) with a nil configuration
  (the view's bounds), on AppKit main. WebKit renders the snapshot in the web process, so it does not depend on
  what part of the view is on screen. The `NSImage` becomes PNG through `CGImageForProposedRect:context:hints:`
  → `NSBitmapImageRep initWithCGImage:` → `representationUsingType:properties:` (PNG = 4).
- **Windows**: `ICoreWebView2::CapturePreview(COREWEBVIEW2_CAPTURE_PREVIEW_IMAGE_FORMAT_PNG, stream, handler)` on
  the WebView2 thread, into an `IStream` over an `HGLOBAL` (`CreateStreamOnHGlobal`); the handler reads the
  bytes back (`GetHGlobalFromStream` + `Stat`). Present on the base `ICoreWebView2`: no runtime gate.
- **Linux**: no native call. The lightweight component copies its offscreen engine's pixels on the EDT, as
  `paintComponent` does, into a fresh image. The heavyweight export refuses (the library's Linux support matrix).

### Key Design Decisions
| Decision | Trade-offs | Recommendation |
|----------|------------|----------------|
| PNG bytes vs raw pixels across JNI | Raw pixels avoid an encode/decode, but each engine has its own layout and scale | PNG: both engines produce it natively |
| One call at a time (a queue, like Canvas 29 D12) | Neither engine drops a concurrent capture | No queue |
| Size check in Java | Each engine fails differently on a zero-size view | Java refuses under 2 × 2 with one sentence |

### Alternatives Considered
- Swing `paint` of the heavyweight view: blank, native views are not drawn by Swing.
- `java.awt.Robot`: a screen capture, needs Screen Recording permission on macOS, and shows the screen, not a
  clipped view.

## Risk & Gap Analysis

### Requirement Ambiguities
- "What the view shows" is read as the viewport (the visible area of the page), not the whole document.

### Edge Cases
- A view never shown (no peer), a view of zero size, a peer torn down mid-capture, a native without the entry
  point, macOS older than 10.13, the Linux heavyweight component, a decode failure of the PNG.

### Technical Risks
- WebView2 or WebKit may draw a blank image for a view whose host window is minimised or hidden; a view clipped
  within a showing window (the framework's parking) is the case to verify (AC2), on both platforms, by the demo.
- Retina: WKWebView returns an image at the backing scale, so the picture may be twice the component's size in
  pixels. AC1 asks for "at least as large".

### Acceptance Criteria Coverage
| AC# | Description | Addressable? | Gaps/Notes |
|-----|-------------|--------------|------------|
| AC1 | shown view | Yes | demo auto check on each OS |
| AC2 | clipped view | Yes | demo auto check; native verification on macOS/Windows by the maintainer |
| AC3 | no permission | Yes | by construction: no screen capture API used |
| AC4 | not attached | Yes | unit test |
| AC5 | closed | Yes | unit test |
| AC6 | older native | Yes | unit test (seam) |
| AC7 | unsupported | Yes | native sentences |
| AC8 | exactly once | Yes | unit test |
