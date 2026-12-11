# Story Decomposition: Take A Picture Of What A View Shows

## INVEST Analysis

### Abstract Task: "Give Me An Image Of The Page In This WebView"

**Analysis Dimensions**:
- **Core Responsibility**: Let an application ask a `WebViewComponent` for an **image of what it shows**, drawn
  by the engine itself, and be told when it is ready or why not. Applications on this library let an AI agent
  drive a browser tab and "take a picture" of it. On Linux the lightweight component can already paint itself
  into an image; on macOS and Windows the heavyweight component is a native view that Swing cannot paint, and
  a screen capture is no answer: it needs a system permission, and it shows whatever is on the screen, not a
  view that is hidden behind other windows or parked out of sight.
- **Primary Operations**: take a picture of the view; find out whether this build can.
- **Key Constraints**: the engine draws it (never a screen capture, never a permission prompt); it works for a
  view that is in a window but clipped out of sight; asynchronous; a clear, catchable failure for an older
  native, an older runtime or an unsupported mode; the component mode each platform supports (lightweight on
  Linux, heavyweight on macOS and Windows).
- **Technical Complexity**: Medium — two native implementations (WKWebView, WebView2) returning image bytes,
  and a Java-side picture for the lightweight component.
- **Business Complexity**: Low — one operation, no options.

### INVEST Evaluation
- ✅ **Independent**: builds on the existing engine wrappers and Canvas 29's request plumbing pattern.
- ✅ **Negotiable**: full-page pictures, a chosen rectangle or a size are left out.
- ✅ **Valuable**: an agent can see a page on every platform, not only Linux.
- ✅ **Estimable**: one call per engine, about 2 days.
- ✅ **Small**: one story.
- ✅ **Testable**: the image's size and pixels can be checked.

**Conclusion**: **Ready as-is — one story.**

---

## [STORY-016-001] Take a picture of what a view shows

### Background

An application built on this library (the Agentic App Framework) gives AI agents a private research browser
whose tabs are heavyweight views parked in a window, clipped out of sight. Its "take a picture" tool always
fails on macOS: the framework asks the view to paint itself, which a native view cannot do. Each engine can
draw a picture of its own content: WKWebView's `takeSnapshotWithConfiguration:completionHandler:` and
WebView2's `CapturePreview`. This story exposes that as one call.

### Business Value
- Provide **application developers** with a portable, permission-free picture of a WebView's content.
- Let **agents** see the pages they research on macOS and Windows, as they already can on Linux.

### Dependencies and Assumptions
- **Prerequisites**: none.
- **Data assumptions**: the view has been shown in a window at least once and has a size.
- **Integration points**: WKWebView (macOS 10.13+), WebView2 (any runtime this library supports), the
  lightweight component's offscreen engine on Linux.

### Scope In
- `WebViewComponent.takeSnapshot()`, completing on the Swing event thread with a `BufferedImage` of the
  view's visible area, or failing with a sentence.
- `WebViewComponent.isSnapshotSupported()`.
- macOS and Windows: the heavyweight component, drawn by the engine, including a view clipped out of sight
  in its window. Linux: the lightweight component, drawn from its offscreen engine.
- A demo with an automatic check, per platform.

### Scope Out
- A picture of the whole scrollable page, of a rectangle, or at a chosen size.
- The heavyweight component on Linux (refused with a sentence).
- The standalone `WebView` window.

### Acceptance Criteria

- **AC1 — A shown view gives its picture.** Given a heavyweight component on macOS or Windows (or a lightweight
  one on Linux) showing a page with a solid red box filling it, when the application calls `takeSnapshot()`,
  then the future completes on the event thread with an image at least as large as the component and whose
  centre pixel is red.
- **AC2 — A view clipped out of sight still gives its picture.** Given the same view inside a 1 × 1 pixel
  clipping container in a showing window, when `takeSnapshot()` is called, then the image is the page's
  (centre pixel red), not what is on the screen.
- **AC3 — No permission is asked.** Taking a picture never shows a system permission prompt and never captures
  the screen.
- **AC4 — Not shown, not attached.** Given a component that has never been shown (so it has no size), then the
  future fails with "The WebView has no size to draw."; given a sized component with no native peer yet, it fails
  with "The WebView is not attached yet."
- **AC5 — Closed while waiting.** Given a picture in progress, when the component's peer is disposed, then the
  future fails with "The WebView was closed."
- **AC6 — Older native.** Given a native library built before this feature, then `isSnapshotSupported()` is
  false and `takeSnapshot()` fails with "Snapshots are not available in this version of the native library."
  rather than throwing.
- **AC7 — Unsupported mode or runtime.** The heavyweight component on Linux fails with "Snapshots on Linux need
  the lightweight WebView component."; macOS before 10.13 fails with "Snapshots need macOS 10.13 or later.";
  an engine error fails with a sentence naming it.
- **AC8 — Exactly once.** The future completes exactly once; a late native answer is ignored.
