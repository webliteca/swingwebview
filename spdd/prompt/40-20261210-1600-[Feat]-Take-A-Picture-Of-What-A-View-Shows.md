---
generated_at: 2026-12-10T16:00:00-08:00
---

# REASONS Canvas: Take A Picture Of What A View Shows (016-001)

> Source story: `requirements/[User-story-16]take-a-picture-of-what-a-view-shows.md` → **[STORY-016-001]**.
> Analysis: `spdd/analysis/GGQPA-XXX-202612101600-[Analysis]-take-a-picture-of-what-a-view-shows.md`.
>
> One asynchronous engine operation in the shape of [[29-Print-A-Page-To-Pdf]] (a peer hook on
> `WebViewComponent`, a one-shot callback object per request, pending requests failed on teardown, a capability
> probe that absorbs an older native), returning an image: PNG bytes from WKWebView and WebView2, decoded in
> Java; on Linux the lightweight component's own offscreen pixels, with no native call.

## REASONS-Implements

- `src/ca/weblite/webview/WebViewSnapshotCallback.java` — **new**: the one-shot native → Java completion.
- `src/ca/weblite/webview/Snapshots.java` — **new**: the probe, the messages and the request (callback →
  `CompletableFuture<BufferedImage>`).
- `src/ca/weblite/webview/WebViewNative.java` — **edited**: two native declarations.
- `src/ca/weblite/webview/EmbeddedWebView.java` — **edited**: `takeSnapshot()`.
- `src/ca/weblite/webview/swing/WebViewComponent.java` — **edited**: `takeSnapshot`, `isSnapshotSupported`, the
  `takeSnapshotOnPeer` hook, `snapshotAvailable`, pending-request tracking, `failPendingSnapshots`.
- `src/ca/weblite/webview/swing/WebViewHeavyweightComponent.java` — **edited**: the hook; failing pending
  snapshots on peer teardown.
- `src/ca/weblite/webview/swing/WebViewLightweightComponent.java` — **edited**: the hook (its offscreen pixels);
  the same teardown.
- `src_c/webview_embed.cpp` — **edited**: the snapshot job and upcall, the Cocoa implementation, two JNI exports
  inside the existing `extern "C"` block.
- `windows/webview_embed.cc` — **edited**: the snapshot job and upcall, the `CapturePreview` handler, two JNI
  exports.
- `test/ca/weblite/webview/SnapshotsTest.java`, `test/ca/weblite/webview/WebViewComponentSnapshotTest.java` —
  **new**.
- `demos/WebViewSnapshotDemo/…`, `run-linux-snapshot-demo.sh`, `run-mac-snapshot-demo.sh`,
  `run-windows-snapshot-demo.bat` — **new**.
- `README.md` — **edited**: a "Take a picture of a view" section and the demo in the demo list.

## Decisions (resolved here)

- **D1 · `CompletableFuture<BufferedImage>`, on the EDT.** `WebViewComponent.takeSnapshot()` completes with the
  view's visible area as drawn by the engine, or exceptionally with an `IOException` whose message is the
  reason. The image may be larger than the component in pixels (a Retina backing scale).
- **D2 · One callback object per request; PNG across JNI.** `WebViewSnapshotCallback.onSnapshotFinished(byte[]
  png, String error)` is called **exactly once** by the native side (global ref, as Canvas 29 D1). `png` non-null
  means success; Java decodes it with `ImageIO.read`; a null or undecodable image fails with "The picture of the
  WebView could not be read." Both engines produce PNG themselves, so no pixel layout crosses JNI.
- **D3 · Capability = the native answers.** `webview_snapshot_available()` exists only in natives with this
  feature; `Snapshots.isAvailable()` calls it inside `catch (Throwable) → false` (AC6). It answers true on macOS
  and Windows and false on Linux, whose supported path (the lightweight component) needs no native; the
  component's availability seam therefore is "the native answers, or this is a lightweight component".
- **D4 · The engine draws it; never a screen capture.** No `Robot`, no `CGWindowListCreateImage`, no
  `PrintWindow`/`BitBlt` of a window: nothing that asks for a permission or shows what is on the screen (AC3).
- **D5 · macOS: `takeSnapshotWithConfiguration:completionHandler:`.** On AppKit main, with a nil configuration
  (the view's bounds). WebKit draws it in the web process, so a view clipped out of sight in its window still
  gives its page (AC2). The handler receives `(NSImage *image, NSError *error)`: an image becomes PNG through
  `CGImageForProposedRect:context:hints:` (NULL rect, nil context and hints) → `NSBitmapImageRep initWithCGImage:`
  → `representationUsingType:properties:` with `NSBitmapImageFileTypePNG` (4) and an empty dictionary. The answer
  goes to Java from a detached thread, as `cocoa_pdf_finish_async` does. Gaps: destroyed or no view → "The WebView
  is not attached yet."; no selector → "Snapshots need macOS 10.13 or later."; an error →
  "The WebView could not be drawn: ‹localizedDescription›."; no image or no PNG → "The WebView could not be
  drawn."
- **D6 · Windows: `ICoreWebView2::CapturePreview`.** On the WebView2 thread (`dispatch_to_thread`), PNG format,
  into a stream from `CreateStreamOnHGlobal(NULL, TRUE, …)`. A `CapturePreviewHandler :
  CallbackBase<ICoreWebView2CapturePreviewCompletedHandler>` holds the job and the stream; on success it reads the
  stream's bytes (`GetHGlobalFromStream`, `Stat` for the size, `GlobalLock`/`GlobalUnlock`) and answers with
  them; a failed `errorCode` or a synchronous failure answers "The WebView could not be drawn (HRESULT 0x‹hex›)."
  A failed stream creation answers the same way. No runtime gate: the method is on the base interface.
- **D7 · Linux: the lightweight component's own pixels.** `WebViewLightweightComponent.takeSnapshotOnPeer` copies
  the offscreen engine's pixels on the EDT (as `paintComponent` does, `engine.snapshot` into its pixel array),
  into a new `TYPE_INT_ARGB` image of the buffer's size, and completes the request with it. No native call. The
  heavyweight export on Linux refuses with "Snapshots on Linux need the lightweight WebView component." (the
  library's support matrix, Canvas 29 D13).
- **D8 · No size, no picture.** A component narrower or shorter than 2 pixels fails at once with "The WebView has
  no size to draw." — checked in Java before any engine is asked, so every engine fails the same way. It comes
  before D9's peer check, so a component that was never shown (size 0 × 0) answers this sentence (AC4).
- **D9 · No peer, no picture; closed while waiting.** No peer → "The WebView is not attached yet." (AC4); a peer
  torn down with snapshots outstanding fails them with "The WebView was closed." (AC5), from the component's own
  pending list, so it never depends on the engine.
- **D10 · No queue.** Neither engine drops a concurrent capture; each request is its own job.
- **D11 · JNI exports inside the existing `extern "C"` blocks** (Canvas 29 D11).

## R · Requirements

- Give an application a picture of what a WebView shows, drawn by the engine, on macOS and Windows (heavyweight
  component) and Linux (lightweight component), including a view clipped out of sight in its window.
- Deliver it asynchronously, exactly once, as a future completing on the EDT.
- Say clearly when this native, this runtime or this component cannot take one.

## E · Entities

```mermaid
classDiagram
class WebViewSnapshotCallback {
  <<interface>>
  +onSnapshotFinished(byte[] png, String error)
}
class Snapshots {
  +NOT_AVAILABLE$ String
  +NOT_ATTACHED$ String
  +CLOSED$ String
  +NO_SIZE$ String
  +UNREADABLE$ String
  +isAvailable()$ boolean
  +request(Executor completeOn)$ Request
  +failed(String reason)$ CompletableFuture~BufferedImage~
}
class Request {
  +CompletableFuture~BufferedImage~ future
  +WebViewSnapshotCallback callback
  +complete(BufferedImage image)
  +fail(String reason)
}
class WebViewComponent {
  +takeSnapshot() CompletableFuture~BufferedImage~
  +isSnapshotSupported()$ boolean
  #takeSnapshotOnPeer(Request r) boolean
  #snapshotAvailable() boolean
  #failPendingSnapshots()
}
class EmbeddedWebView {
  +takeSnapshot() CompletableFuture~BufferedImage~
}
Snapshots ..> Request
Request --> WebViewSnapshotCallback
WebViewComponent ..> Snapshots
WebViewHeavyweightComponent --|> WebViewComponent
WebViewLightweightComponent --|> WebViewComponent
WebViewHeavyweightComponent ..> EmbeddedWebView
EmbeddedWebView ..> WebViewSnapshotCallback
```

## A · Approach

1. **Java**: `Snapshots.request(executor)` builds a future and a callback that decodes the PNG and completes the
   future once (an `AtomicBoolean`) on the executor; `complete(image)` and `fail(reason)` go through the same
   once-guard. The component uses the EDT executor, checks size (D8) and availability, records the request as
   pending, and asks its peer through the hook; no peer → not attached.
2. **Heavyweight**: the hook calls `EmbeddedWebView.takeSnapshot()` and relays its outcome into the component's
   request, as Canvas 29 op 7 relays a print. The wrapper calls the native with a callback anchored in `heap`.
3. **Lightweight**: the hook draws the offscreen pixels into a new image and completes the request (D7).
4. **Native**: each export takes a global ref to the callback, dispatches to the engine UI thread, starts the
   engine's capture, and on completion upcalls `onSnapshotFinished` with a `byte[]` or a reason (attach/detach,
   exception clearing), then deletes the ref. Every early exit answers too.

## S · Structure

- Public API: `WebViewComponent.takeSnapshot()` / `isSnapshotSupported()`, `EmbeddedWebView.takeSnapshot()`.
  Internal bridge: `WebViewSnapshotCallback`, `Snapshots`, the `WebViewNative` declarations.
- Native: per translation unit, `struct SnapJob { JavaVM *jvm; jobject cb; bool done; }`, `snap_new_job(JNIEnv*,
  jobject)` and `snap_finish(SnapJob*, const unsigned char *png, size_t len, const char *err)`; one capture
  function per platform; two exports per platform.

## O · Operations

### 1. `WebViewSnapshotCallback` (**new**, `ca.weblite.webview`)
`void onSnapshotFinished(byte[] png, String error);` Javadoc: internal bridge, called once from an engine or
helper thread; `png` non-null is success.

### 2. `Snapshots` (**new**)
- Constants: `NOT_AVAILABLE = "Snapshots are not available in this version of the native library."`,
  `NOT_ATTACHED = "The WebView is not attached yet."`, `CLOSED = "The WebView was closed."`,
  `NO_SIZE = "The WebView has no size to draw."`, `UNREADABLE = "The picture of the WebView could not be read."`,
  `NOT_DRAWN = "The WebView could not be drawn."`.
- `static boolean isAvailable()`: `try { return WebViewNative.webview_snapshot_available(); } catch (Throwable t)
  { return false; }`.
- `static CompletableFuture<BufferedImage> failed(String reason)`: already failed with an `IOException`.
- `static Request request(Executor completeOn)`.
- `static final class Request`: public `future` and `callback`; the callback, given non-null `png`, decodes it
  with `ImageIO.read(new ByteArrayInputStream(png))` (an exception or null → `UNREADABLE`) and completes; given
  null `png`, fails with `error` (null or empty → `NOT_DRAWN`). `complete(BufferedImage)` (null → `UNREADABLE`)
  and `fail(String)`. All three go through one `AtomicBoolean`: the first answer wins, later ones are ignored
  (AC8). Completion runs on `completeOn`.

### 3. `WebViewNative` (**edited**)
- `native static boolean webview_snapshot_available();`
- `native static void webview_embed_take_snapshot(long w, WebViewSnapshotCallback cb);`
Both with a comment citing Canvas 40.

### 4. `EmbeddedWebView.takeSnapshot()` (**edited**)
`checkAlive()`; `Snapshots.isAvailable()` false → `Snapshots.failed(NOT_AVAILABLE)`; else a `Request` completing
on the calling native thread (`Runnable::run`); a callback anchored in `heap` that removes itself and forwards
to the request's callback; `peer == 0` → the anchored callback answers `(null, CLOSED)`; else
`WebViewNative.webview_embed_take_snapshot(peer, anchored)`. Returns the future. Javadoc: completes on the engine
UI thread or a helper thread; chain with `…Async`.

### 5. `WebViewComponent` (**edited**)
- A private EDT-confined `List<Snapshots.Request> pendingSnapshots`.
- `public CompletableFuture<BufferedImage> takeSnapshot()`: a `Request` completing on the EDT; when
  `!snapshotAvailable()` → fail `NOT_AVAILABLE` and return; on the EDT: if done, return; width or height under 2
  → fail `NO_SIZE`; else add to `pendingSnapshots` (removed when the future completes) and
  `if (!takeSnapshotOnPeer(request)) request.fail(NOT_ATTACHED)`.
- `protected boolean takeSnapshotOnPeer(Snapshots.Request r)`: base returns false.
- `protected boolean snapshotAvailable()`: `Snapshots.isAvailable()`; the lightweight component overrides it to
  true (D3); a headless test double overrides it.
- `protected void failPendingSnapshots()`: fail every pending request with `CLOSED`. EDT-only.
- `public static boolean isSnapshotSupported()`: `Snapshots.isAvailable()`. Javadoc: on Linux the lightweight
  component takes pictures whatever this answers.
Javadoc of `takeSnapshot` names AC1, AC2, D1, D8, D9.

### 6. `WebViewHeavyweightComponent` (**edited**)
- Override `takeSnapshotOnPeer`: `embedded` null → false; else `embedded.takeSnapshot().whenComplete(...)`:
  success → `r.complete(image)`, failure → `r.fail(cause message)` (unwrapping `CompletionException`); true.
- Where it calls `failPendingPdf()` before disposing its engine, also call `failPendingSnapshots()`.

### 7. `WebViewLightweightComponent` (**edited**)
- Override `snapshotAvailable()` → true.
- Override `takeSnapshotOnPeer`: `engine` null → false; `buffer` or `pixelArray` null → `r.fail(NO_SIZE)`, true;
  else `engine.snapshot(pixelArray, w, h)`, copy `buffer` into a new `TYPE_INT_ARGB` image of the same size
  (draw it), `r.complete(copy)`, true.
- At both places it calls `failPendingPdf()`, also call `failPendingSnapshots()`.

### 8. macOS and Linux native (`src_c/webview_embed.cpp`, **edited**)
- Beside `PdfJob`: `SnapJob`, `snap_new_job`, `snap_finish` (upcall `onSnapshotFinished([BLjava/lang/String;)V`
  once: success → a new `jbyteArray` holding the bytes and a null string; failure → null array and the reason;
  attach/detach; clear exceptions; delete the ref and the job).
- Cocoa section, after the print-to-PDF code: `cocoa_snap_finish_async(SnapJob*, std::vector<unsigned char>,
  std::string err)` (a detached thread, as `cocoa_pdf_finish_async`), and `cocoa_take_snapshot(Engine*, SnapJob*)`
  per D5, via `cocoa_run_on_main_async`, with a block literal `^(id image, id error)` as the completion handler.
  The PNG bytes are copied out of the `NSData` (`bytes`, `length`) inside the block.
- Exports inside the `extern "C"` block, after the PDF ones: `webview_snapshot_available` → true on Cocoa, false
  otherwise; `webview_embed_take_snapshot(env, cls, w, cb)`: job; `w == 0` → not attached; GTK → the D7 refusal;
  Cocoa → `cocoa_take_snapshot`; otherwise → `NOT_AVAILABLE`'s sentence.

### 9. Windows native (`windows/webview_embed.cc`, **edited**)
- Beside `PdfJob`: `SnapJob`, `snap_new_job`, `snap_finish` (as op 8), `snap_finish_hr(SnapJob*, HRESULT)` with
  "The WebView could not be drawn (HRESULT 0x%08lX).".
- `CapturePreviewHandler : CallbackBase<ICoreWebView2CapturePreviewCompletedHandler>` holding the job and an
  `IStream*` (AddRef'd), with `take()` as `PrintToPdfHandler`; `Invoke(HRESULT)` reads the stream's bytes per D6
  and finishes; releases the stream.
- Exports: `webview_snapshot_available` → true; `webview_embed_take_snapshot`: job; no engine → not attached;
  `dispatch_to_thread`: no webview → not attached; `CreateStreamOnHGlobal` failure → `snap_finish_hr`;
  `e->webview->CapturePreview(COREWEBVIEW2_CAPTURE_PREVIEW_IMAGE_FORMAT_PNG, stream, handler)`; a synchronous
  failure → `snap_finish_hr(handler->take(), hr)`; release the handler and the local stream reference. A dispatch
  that cannot be posted (the engine thread is gone) answers "The WebView is not attached yet.", since its lambda never runs.

### 10. Tests (**new**)
- `SnapshotsTest`: a valid PNG (encoded with `ImageIO` in the test) completes with an image of its size; bad
  bytes → `UNREADABLE`; null bytes with an error → that error; null bytes and no error → `NOT_DRAWN`; a second
  answer is ignored; `complete(null)` → `UNREADABLE`; `isAvailable()` never throws.
- `WebViewComponentSnapshotTest` (headless stub component overriding `takeSnapshotOnPeer` and
  `snapshotAvailable`, sized 100 × 80, beside `WebViewComponentPrintToPdfTest`): no peer → `NOT_ATTACHED`; not
  available → `NOT_AVAILABLE`; size 1 × 1 → `NO_SIZE`; the peer answering with an image completes with it on
  the EDT; `failPendingSnapshots()` fails a pending request with `CLOSED`; `isSnapshotSupported()` never throws
  and agrees with `Snapshots.isAvailable()`.

### 11. Demo, run scripts, README (**new**/**edited**)
- `demos/WebViewSnapshotDemo/src/ca/weblite/webview/demos/WebViewSnapshotDemo.java`: a window with two
  components showing the same page (a solid red `#ff0000` body with the text "snapshot"): one at 400 × 300, one
  inside a 1 × 1 clipping panel of the same window (sized 400 × 300 itself). After both load, take a picture of
  each, write them to `~/webview-snapshot-demo.png` and `~/webview-snapshot-demo-clipped.png`, and log size and
  centre pixel. `-Dsnapshotdemo.auto=true`: also check a never-shown component fails (with `NO_SIZE`, D8), then
  exit 0 only when both pictures are at least 400 × 300 with a red centre (R > 200, G and B < 60) and the third
  failed; else exit 1. A 30 s watchdog exits 2.
- `demos/WebViewSnapshotDemo/README.md`: the AC checklist.
- `run-linux-snapshot-demo.sh` (lightweight only), `run-mac-snapshot-demo.sh`, `run-windows-snapshot-demo.bat`
  (heavyweight), copied from the PDF demo's scripts with the demo name, property and env var
  (`SNAPSHOTDEMO_AUTO`) changed.
- README: a "Take a picture of a view" section (API, platforms, sentences) and the demo in the demo list.

## N · Norms
- Mirror Canvas 29's shape; comments cite `Canvas 40 Dn`.
- Every native path finishes the job exactly once; no native call throws into Java.
- Java 8 source level; no new dependency.

## S · Safeguards
- Both exports are inside the `extern "C"` blocks (D11).
- No screen capture API anywhere in this Canvas (D4).
- The future completes exactly once; later answers are ignored.
- On macOS, the answer reaches Java off AppKit main.
- The Linux loader list gains no symbol.
