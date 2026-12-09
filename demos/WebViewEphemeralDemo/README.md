# WebViewEphemeralDemo

Demo and check run for **ephemeral (private) views**:
`WebViewComponent.setEphemeral(true)` (Canvas 39, STORY-015-001).

Run it with `./run-mac-ephemeral-demo.sh` (heavyweight, the supported macOS mode),
`./run-linux-ephemeral-demo.sh` (lightweight, the only Linux mode in which ephemeral
views are supported), or `run-windows-ephemeral-demo.bat` (heavyweight, the supported
Windows mode). Set `EPHEMERALDEMO_AUTO=1` to run the checks and exit (0 = every check
passed). Headless on Linux:
`xvfb-run -a env EPHEMERALDEMO_AUTO=1 ./run-linux-ephemeral-demo.sh`.

The demo starts a loopback-only HTTP server on a free port and opens ordinary
and ephemeral views side by side. `/set?v=…` sets the cookie `swv_e` and
`localStorage["k"]`; `/echo` sets nothing. Every page reports its
`document.cookie` and `localStorage["k"]` back to the server, which also records
the `Cookie` header it received. Only `swv_e` is inspected.

## Checks

| Check | Passes when |
|---|---|
| ephemeral data is supported here | `isEphemeralDataSupported()` is true for this mode |
| AC1 | an ephemeral view sends no `swv_e`, and sees no cookie and no `k`, after an ordinary view set them |
| AC2 | after the ephemeral view sets `swv_e=b` and `k=b`, the ordinary view still has `swv_e=a` and `k=a` |
| AC7 | a second ordinary view shares the first one's cookie |
| AC3 | a second ephemeral view sees neither the first ephemeral view's data nor the shared data |
| D6 | `getCookies` on the ephemeral view reads its own store (`b`); on the ordinary view, the shared store (`a`) |
| AC5 | a `window.open` popup of the ephemeral view, adopted into a new component, carries `swv_e=b` |
| AC6 | a custom-scheme page loads in an ephemeral view, and a download from an `<a download>` link reaches its download handler (reported INFO if an ordinary view sees no download either) |
| AC4 | after the first ephemeral view is disposed, a new one sees nothing, and the ordinary view never received `b` |
| AC8 | `setEphemeral` on a displayed view is refused with the fixed message |
| AC10 | the password manager reports off in an ephemeral view |

AC9 (an older native refuses rather than sharing) is covered by the unit tests
`EphemeralDataTest` and `WebViewComponentEphemeralTest`.

## On-device checks (macOS and Windows)

Run the demo with `EPHEMERALDEMO_AUTO=1` and expect `PASS`. On Windows, also check
that no `%TEMP%\swingwebview-ephemeral-*` folder is left a few seconds after the
demo exits. A folder left by a crash is swept by the next run.
