# WebViewAdoptPopupDemo

On-device demo for **popup adoption** (Canvas 18) and **custom User-Agent**
(Canvas 21). Lets you validate the native code for both features on a real
desktop without swingwebbrowser.

## Run

From the repo root:

```bash
./run-mac-adopt-popup-demo.sh
```

It rebuilds `libwebview.dylib` from `src_c/` (so your changes to the native
adoption / UA code are picked up), builds `dist/WebView.jar`, then compiles
and launches the demo.

> The POST/echo checks hit `https://httpbin.org`, so they need network. The
> adoption and opener mechanics work offline too.

## What to exercise

**Popup mode** (top-left combo):

- **Adopt into tab** — `popupDisposition` returns `ADOPT`. The engine keeps
  the opener-linked child and `popupAdoptable` hosts it in a **new tab** via
  `WebViewComponent.adoptPopup(popupId)`.
  - Click **POST → popup**: the new tab shows httpbin's JSON echo containing
    `"form": { "q": "hello" }` — proof the **POST body survived** into the
    adopted tab (not a GET). The echoed `"User-Agent"` header reflects any
    custom UA you set.
  - **window.open → popup** and the **target=_blank** link also open as tabs.
  - **The reported size** (Canvas 18 Op 10.4, the "Adoptable size is the
    request" safeguard). Every popup logs a `[demo] popupDisposition WxH url`
    line and, when adopted, a `[demo] popupAdoptable   WxH url` line. Click
    the **target=_blank** link: both lines show `-1x-1` (the page asked for
    no size). Click **window.open → popup**: both show `520x640`. An
    adoptable line of `500x650` for the link means the native code reported
    the hidden child's frame instead of the request.
  - No native popup window appears at any point.
  - **Teardown of an adopted tab** (Canvas 18 Op 10.3). Select an adopted
    tab and click **Close tab**: the tab is removed and its
    `WebViewComponent` is disposed, which destroys the native engine. The
    button does nothing on the opener tab. Repeat several times with each
    popup kind above. The app must keep running.
  - **window.open → self-closing popup** opens an adopted tab with a
    **window.close()** button. Click it (the page asks to close itself),
    then close the tab with **Close tab**. Repeat several times.
  - Run with `NSZombieEnabled=YES ./run-mac-adopt-popup-demo.sh` so a
    message sent to a freed Objective-C object stops the app at once
    instead of crashing it later.
- **Native window** — the Canvas 15 behaviour: the popup opens in a separate
  native window (POST preserved, opener-linked).
- **Block** — `window.open` returns `null`; the POST form submit is blocked.

**User-Agent** (field + Set / Reset):

- Edit the field (prefilled with a Safari UA) and click **Set UA** — the
  opener reloads. The page's `navigator.userAgent` readout updates, and
  submitting the POST form shows the changed `User-Agent` header in the
  httpbin echo (proving the **HTTP header**, not just the JS value, changed).
- **Reset UA** restores the engine default.

## Notes

- The demo sets `JPopupMenu.setDefaultLightWeightPopupEnabled(false)` and the
  tooltip equivalent, required for heavyweight popups.
## Platform matrix

| Feature | macOS | Linux | Windows |
|---|---|---|---|
| **Adopt into tab** | ✅ | ❌ Canvas 19 (`adoptPopup` throws `IllegalStateException`) | ❌ Canvas 20 (same) |
| **Native window** popup | ✅ | ✅ | ✅ |
| **Block** popup | ✅ | ✅ | ✅ |
| **User-Agent** (Set/Reset) | ✅ | ✅ | ✅ |

So on **Linux / Windows**, test with **Native window** or **Block** mode plus
the **User-Agent** field. **Adopt into tab** is the macOS reference backend
until the Linux (Canvas 19) and Windows (Canvas 20) native reparenting lands —
selecting it there raises `IllegalStateException` from `adoptPopup` by design
(the native adopt bridge returns 0).

Run scripts per platform (each rebuilds the native lib from `src_c/`):
`./run-mac-adopt-popup-demo.sh`, `./run-linux-adopt-popup-demo.sh`
(`WEBVIEW_MODE=heavyweight` to force heavyweight), `run-windows-adopt-popup-demo.bat`.
