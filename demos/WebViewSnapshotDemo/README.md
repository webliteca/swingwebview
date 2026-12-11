# WebViewSnapshotDemo

Demo for **take a picture of a view** (Canvas 40, STORY-016-001).

Run it with `./run-linux-snapshot-demo.sh` (lightweight, the supported Linux
mode), `./run-mac-snapshot-demo.sh` or `run-windows-snapshot-demo.bat`
(heavyweight, the supported macOS and Windows mode).

Two components show the same solid red page: one at 400 × 300 in the window,
and one, 400 × 300 itself, inside a **1 × 1 clipping panel** of the same
window, so it is out of sight (as an app parks a hidden view). **Take
pictures** draws each with `WebViewComponent.takeSnapshot()`, writes
`~/webview-snapshot-demo.png` and `~/webview-snapshot-demo-clipped.png`, and
logs each picture's size, centre colour and whether the future completed on
the EDT.

**Automatic mode.** `SNAPSHOTDEMO_AUTO=1` (or `-Dsnapshotdemo.auto=true`)
waits four seconds for the pages, takes both pictures plus one of a component
that was never shown (which must fail), and exits 0 only when both pictures are at least
400 × 300 with a red centre and the third failed; 1 otherwise; 2 after 30 s.

## Acceptance checklist

- [ ] **AC1**: `shown: … centre #ff0000` (or very near), at least 400 × 300
      (800 × 600 on a Retina display).
- [ ] **AC2**: `clipped: … centre #ff0000` — the page, not what is on the
      screen behind the 1 × 1 panel.
- [ ] **AC3**: no permission prompt appears (macOS: no Screen Recording
      request), and covering the window with another one does not change the
      pictures.
- [ ] **AC4**: automatic mode logs `never-shown: failed - The WebView has no
      size to draw.` (a never-shown component has no size); a sized component
      with no peer is covered by `WebViewComponentSnapshotTest`.
- [ ] **AC5**, **AC8**: covered by `WebViewComponentSnapshotTest` and
      `SnapshotsTest`.
- [ ] **AC6**: against a native library built before this feature, macOS and
      Windows log `Native snapshots supported: false` and a picture fails with
      "Snapshots are not available in this version of the native library."
- [ ] **AC7**: macOS 10.12 fails with "Snapshots need macOS 10.13 or later."

Verified in automatic mode, AC1, AC2 and AC4:
- Linux (WebKitGTK 2.52, Xvfb, lightweight): both pictures 400 × 300, red.
- macOS (Apple Silicon, Retina, heavyweight, JDK 8): both pictures 800 × 600,
  red — the 1 × 1 clipped view included.
- Windows (heavyweight, WebView2, Visual Studio 2022, JDK 8): both pictures
  400 × 300, red — the 1 × 1 clipped view included.
