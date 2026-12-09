# Story Decomposition: Give A View Its Own Throwaway Browser Data

## INVEST Analysis

### Abstract Task: "A WebView That Remembers Nothing And Shares Nothing"

**Analysis Dimensions**:
- **Core Responsibility**: Let an application mark one `WebViewComponent`, before it is first shown,
  as **ephemeral**: everything a site stores in it — cookies, local and session storage, IndexedDB,
  the HTTP cache, service workers — is kept only in memory for that view (and the popups it opens),
  is invisible to every other view, and is gone when the view is disposed. Views that are not marked
  keep today's shared, persistent store, unchanged.
- **Primary Operations**: choose ephemeral data for a view before it is created; ask whether a view
  is ephemeral; ask whether this build and machine support it.
- **Key Constraints**: the choice is fixed once the native view exists (an engine cannot move its
  data to another store); all three engines, in the mode each platform supports (lightweight on
  Linux, heavyweight on macOS and Windows); nothing written to the shared profile on disk by an
  ephemeral view; features already on the component — custom URL schemes, downloads, popups,
  content rules, cookies API, password manager — keep working in an ephemeral view; a clear,
  catchable failure where a platform cannot isolate, never a silent fall-back to the shared store.
- **Technical Complexity**: High — three native implementations, and on Linux and Windows the
  isolated store is a second engine context that the existing per-context setup must also reach.
- **Business Complexity**: Low — one on/off choice per view.

### INVEST Evaluation
- ✅ **Independent**: builds on the existing engine wrappers only.
- ✅ **Negotiable**: whether a named, persistent store comes later; how the choice is spelled.
- ✅ **Valuable**: applications can open untrusted or automated browsing next to the user's own,
  without either seeing the other's sign-ins.
- ✅ **Estimable**: one store per platform, plus re-pointing existing per-context setup.
- ⚠️ **Small**: about 5 days — three engines. One story, because the value is a portable guarantee;
  isolation on one platform only is not something an application can rely on.
- ✅ **Testable**: two views on one local test server can be checked for each other's cookies and
  storage, and the shared profile on disk can be checked for writes.

**Conclusion**: **Ready as-is — one story**, at the upper bound.

### Split Strategy
Not applicable — no split needed. Named persistent stores are explicitly out of scope.

---

## [STORY-015-001] Give a view its own throwaway browser data

### Background

Every `WebViewComponent` in a process today shares one browser profile: a site signed into in one
view is signed into in all of them, and everything persists on disk between runs. That is right for
a user's own browsing, and wrong for browsing an application does on its own behalf — an AI agent
researching public sites, a preview of an untrusted page, a test run. Those need a view that starts
empty, cannot read the user's cookies or storage, cannot leave anything behind in the user's
profile, and forgets everything when it closes: a private window, per view.

The first consumer is the Agentic App Framework, which wants an off-screen "research browser" an
agent can drive without asking permission for every site, precisely because it holds none of the
user's sign-ins.

### Business Value
- Provide **application developers** with a per-view private-browsing mode on Windows, macOS and
  Linux through one call.
- Support **automated or untrusted browsing** alongside the user's own, with no shared sign-ins.
- Enable **agent features** that are safe to run without per-site approval.

### Dependencies and Assumptions
- **Prerequisites**: none.
- **Data assumptions**: the application decides before the component is first displayed.
- **Integration points**: WKWebView (macOS), WebKitGTK (Linux, lightweight component), WebView2
  (Windows).
- **Business constraints**: no new mandatory runtime dependency; the default for every existing
  application is unchanged.

### Scope In
- A way to make a component ephemeral before its native view is created, a way to read the
  choice back, and a way to ask whether ephemeral data is supported by the loaded native library.
- Isolation of cookies, local/session storage, IndexedDB, HTTP cache and service workers from all
  other views — ordinary and ephemeral alike.
- Popups opened by an ephemeral view (adopted or not) share that view's ephemeral data, and are
  just as isolated from everything else.
- Disposal discards the data; nothing from an ephemeral view persists across runs or appears in the
  shared profile on disk.
- Existing component features keep working in an ephemeral view: custom URL schemes, downloads,
  the cookies API, content rules, navigation and permission decisions, print and PDF.
- The password manager is never offered in an ephemeral view.
- A demo showing an ordinary and an ephemeral view side by side.

### Scope Out
- Named or persistent separate stores ("profiles") — a later story if wanted.
- Changing a view between ephemeral and shared after it exists.
- The standalone (non-Swing) `WebView` window.
- The heavyweight component on Linux.
- Proxy, network or address restrictions for ephemeral views (an application concern).

### Acceptance Criteria

#### AC1: An ephemeral view does not see the shared view's cookies
**Given** an ordinary view that has loaded `http://127.0.0.1:<port>/set?name=a` and holds cookie
`session=a`
**When** an ephemeral view loads `http://127.0.0.1:<port>/echo`
**Then** the server receives no cookie from the ephemeral view, and its page reads an empty
`document.cookie`.

#### AC2: The shared view does not see the ephemeral view's data
**Given** an ephemeral view that has set cookie `session=b` and `localStorage["k"]="b"` on the
test origin
**When** an ordinary view loads the same origin
**Then** it does not receive `session=b`, and `localStorage["k"]` is absent.

#### AC3: Two ephemeral views do not share with each other
**Given** two ephemeral views, the first having set `session=c`
**When** the second loads the same origin
**Then** it receives no cookie.

#### AC4: Data is gone after disposal and never reaches disk
**Given** an ephemeral view that set a cookie and a localStorage entry and was then disposed
**When** a new ephemeral view, and after a restart an ordinary view, load the same origin
**Then** neither sees that cookie or entry, and the shared profile on disk holds neither.

#### AC5: Popups stay in the opener's ephemeral data
**Given** an ephemeral view holding `session=d` that opens a popup to the same origin
**When** the popup loads
**Then** the popup receives `session=d`, and no ordinary view does.

#### AC6: Existing features still work in an ephemeral view
**Given** an application that registered a custom URL scheme `app://` and a download handler
**When** an ephemeral view loads `app://index.html` and then triggers a file download
**Then** the page is served by the scheme handler and the download handler is called, as in an
ordinary view.

#### AC7: The default is unchanged
**Given** an application that never asks for ephemeral data
**When** it opens two views
**Then** they share cookies and storage as before, and persist them across runs.

#### AC8: The choice cannot be made too late
**Given** a component that is already displayed
**When** the application asks to make it ephemeral
**Then** it is refused with "Ephemeral data must be chosen before the WebView is first displayed."
and the view keeps the store it has.

#### AC9: An older native library says so rather than sharing silently
**Given** an application running against a native library built before this feature
**When** it asks whether ephemeral data is supported, and then displays a view marked ephemeral
**Then** it is told no, and the view is not created with the shared store — displaying it fails
with "Ephemeral browser data is not available in this version of the native library."

#### AC10: The password manager stays out
**Given** an ephemeral view on a page with a login form and the password manager enabled globally
**When** the user submits the form
**Then** no save is offered and no saved credential is filled.

#### Non-Functional Expectations
- Creating an ephemeral view takes about as long as an ordinary one (on Windows, the first may take
  as long as a first ordinary view, since it starts its own browser process).
- Disposing an ephemeral view leaves no temporary folders behind.
