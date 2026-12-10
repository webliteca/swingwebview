/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */
package ca.weblite.webview;

import ca.weblite.webview.nativelib.NativeLoader;
import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 *
 * @author shannah
 */
public class WebViewNative {
    
    static {
        try {
            // WebView2Loader is now statically linked into webview.dll on
            // Windows (via WebView2LoaderStatic.lib), so we no longer need
            // to extract+load a separate WebView2Loader.dll.
            // Make sure libjawt is in the process before our dylib is bound.
            // The embed engine references JAWT_GetAWT and AWT does not pull
            // libjawt in transitively on macOS, so without this the first
            // JAWT call would dereference an unresolved symbol and SIGSEGV
            // at PC=0 (the dyld lazy-binding stub never resolved it).
            //
            // Canvas 8 Op 4: initialize AWT FIRST.  libjawt pulls in
            // libawt_lwawt, whose JNI_OnLoad dereferences AWT state that
            // only Toolkit.getDefaultToolkit() sets up; loaded before AWT it
            // SIGSEGVs (macOS, Corretto 8 arm64).  This class can be reached
            // before any Swing component exists (WebViewContentRules,
            // Canvas 37), so AWT may not be running yet.  Headless JVMs skip
            // it, and any failure is ignored so loading proceeds as before.
            try {
                if (!java.awt.GraphicsEnvironment.isHeadless()) {
                    java.awt.Toolkit.getDefaultToolkit();
                }
            } catch (Throwable ignored) {
                // AWT could not start; the preload below behaves as it did.
            }
            try {
                System.loadLibrary("jawt");
            } catch (UnsatisfiedLinkError ignored) {
                // Some JDK distributions don't ship libjawt as a standalone
                // loadable library, or AWT has already pulled it in.  In
                // either case we can proceed; the symbol will resolve when
                // the webview library is loaded next.
            }
            NativeLoader.loadLibrary("webview");
        } catch (IOException ex) {
            Logger.getLogger(WebViewNative.class.getName()).log(Level.SEVERE, null, ex);
        }
    }
     // Creates a new webview instance. If debug is non-zero - developer tools will
// be enabled (if the platform supports them). Window parameter can be a
// pointer to the native window handle. If it's non-null - then child WebView
// is embedded into the given parent window. Otherwise a new window is created.
// Depending on the platform, a GtkWindow, NSWindow or HWND pointer can be
// passed here.
native static long webview_create(int debug, long window);

// Destroys a webview and closes the native window.
native static void webview_destroy(long w);

// Runs the main loop until it's terminated. After this function exits - you
// must destroy the webview.
native static void webview_run(long w);

// Stops the main loop. It is safe to call this function from another other
// background thread.
native static void webview_terminate(long w);

// Posts a function to be executed on the main thread. You normally do not need
// to call this function, unless you want to tweak the native window.
native static void
webview_dispatch(long w, Runnable callback, long arg);

// Returns a native window handle pointer. When using GTK backend the pointer
// is GtkWindow pointer, when using Cocoa backend the pointer is NSWindow
// pointer, when using Win32 backend the pointer is HWND pointer.
native static long webview_get_window(long w);

// Updates the title of the native window. Must be called from the UI thread.
native static void webview_set_title(long w, String title);

// Updates native window position and size.
// TODO: implement x/y and describe possible flags.
native static void webview_set_bounds(long w, int x, int y, int width,
                                    int height, int flags);



// Navigates webview to the given URL. URL may be a data URI, i.e.
// "data:text/text,<html>...</html>". It is often ok not to url-encode it
// properly, webview will re-encode it for you.
native static void webview_navigate(long w, String url);

// Injects JavaScript code at the initialization of the new page. Every time
// the webview will open a the new page - this initialization code will be
// executed. It is guaranteed that code is executed before window.onload.
native static void webview_init(long w, String js);

// Evaluates arbitrary JavaScript code. Evaluation happens asynchronously, also
// the result of the expression is ignored. Use RPC bindings if you want to
// receive notifications about the results of the evaluation.
native static void webview_eval(long w, String js);

// Binds a native C callback so that it will appear under the given name as a
// global JavaScript function. Internally it uses webview_init(). Callback
// receives a request string and a user-provided argument pointer. Request
// string is a JSON array of all the arguments passed to the JavaScript
// function.
native static void webview_bind(long w, String name,
                              WebViewNativeCallback fn, long arg);


// --------------------------------------------------------------------------
// Swing / embedding API.
//
// These entry points allow a WebView to be created as a child of an existing
// native window owned by another toolkit (typically Swing/AWT, via JAWT), so
// the WebView can be embedded inside a heavyweight Component instead of
// creating its own top-level window.  The host application is responsible
// for driving its own UI event loop -- webview_run() is NOT called for
// embedded WebViews.
// --------------------------------------------------------------------------

// Returns the native window handle of a Swing/AWT heavyweight Component, or 0.
// Intended for diagnostics and advanced integrations; the embedded WebView
// creation path resolves the handle internally and does not require this.
// The handle is interpreted as:
//   - Linux:   an X11 Window (XID) cast to a jlong.
//   - macOS:   a pointer to a JAWT SurfaceLayers id cast to a jlong (only
//              valid while the JAWT drawing surface is locked, which is not
//              the case after this method returns -- use with care).
//   - Windows: an HWND cast to a jlong.
// The component must be displayable (addNotify() called) before invoking this.
native static long jawt_get_window_handle(java.awt.Component c);

// Creates a WebView attached to the given AWT Component.  The component must
// be heavyweight and already displayable.  Returns an opaque pointer that
// must be passed to the remaining webview_embed_* methods, or 0 on failure.
native static long webview_embed_create(java.awt.Component parent, int debug);

// Canvas 39 D3: webview_embed_create with create flags.  flags & 1
// (EphemeralData.FLAG_EPHEMERAL) gives the engine its own in-memory browser
// data store (macOS, Windows).  flags 0 is exactly webview_embed_create.
// Returns 0 when the flag cannot be honoured (Linux heavyweight) -- never a
// view on the shared store.  Present only in natives built with the feature.
native static long webview_embed_create_ex(java.awt.Component parent, int debug, int flags);

// Positions and resizes the embedded WebView within its parent.  Coordinates
// are in the parent's local coordinate space, in pixels.
native static void webview_embed_set_bounds(long w, int x, int y, int width, int height);

// Pumps one iteration of the platform UI loop for the embedded WebView.
// If waitForEvent is non-zero, the call blocks until at least one event has
// been processed.  Otherwise it returns immediately after processing any
// events that are already available.  This is only required on platforms
// whose UI loop is not already being driven by the host (notably Linux/GTK,
// where the GTK main loop is independent of AWT's X11 event loop).
// On macOS and Windows this is a no-op when the host's event loop is already
// running.
native static int webview_embed_pump(long w, int waitForEvent);

// Releases the resources associated with an embedded WebView and detaches it
// from its native parent.  Equivalent to webview_destroy for embedded
// instances but ensures any pump thread is stopped first.
native static void webview_embed_destroy(long w);

// The remaining embed entry points mirror their non-embedded counterparts but
// operate on the opaque pointer returned by webview_embed_create.  They are
// kept distinct so the embed engine implementation can evolve independently
// from the legacy top-level WebView engine.
native static void webview_embed_navigate(long w, String url);
native static void webview_embed_init(long w, String js);
native static void webview_embed_eval(long w, String js);
native static void webview_embed_bind(long w, String name,
                                      WebViewNativeCallback fn, long arg);
native static void webview_embed_dispatch(long w, Runnable callback);

// Show or hide the embedded WebView in-place.  Used to track Swing
// visibility changes -- e.g., JTabbedPane tab switches, parent setVisible.
// visible != 0 makes the native view visible; 0 hides it (without
// destroying the engine).
native static void webview_embed_set_visible(long w, int visible);

// Hand keyboard / text-input focus to the embedded WebView.  On Linux
// this calls XSetInputFocus on the embedded popup's X11 window so the
// X server delivers key events to our GTK widget tree rather than to
// the AWT top-level frame; on macOS it calls makeFirstResponder on the
// WKWebView; on Windows it brings the WebView2 child HWND into focus.
// Without this, keyboard input typed while the pointer is over the
// WebView region goes nowhere because the AWT frame still holds
// system focus.
native static void webview_embed_request_focus(long w);

// Open the platform's native DevTools / Web Inspector in a separate OS
// window.  Returns 1 if an inspector window was actually opened (or
// re-focused, on platforms that focus an existing one), 0 if
// unsupported, disabled (debug was not enabled at create time), or the
// underlying SDK call failed.  Never throws via JNI.
//
// Per-platform behaviour:
//   - Linux:   webkit_web_inspector_show on the engine's WebKitWebView.
//              Returns 0 if developer-extras is FALSE on the engine's
//              WebKitSettings.
//   - macOS:   returns 0 unconditionally.  No public WKWebView API
//              programmatically pops the inspector; the inspector is
//              reachable via right-click -> Inspect Element or via the
//              Safari Develop menu when developerExtrasEnabled and
//              isInspectable were set at create time.
//   - Windows: ICoreWebView2::OpenDevToolsWindow on the WebView2 worker
//              thread.  Returns 0 if AreDevToolsEnabled is FALSE.
native static int webview_embed_open_devtools(long w);

// Execute a platform editing command (Cut / Copy / Paste / Select-All)
// against the embedded WebView's current focused element.  cmdId is the
// stable integer from {@link EditingCommand#getNativeId()}; the contract
// is 1=CUT, 2=COPY, 3=PASTE, 4=SELECT_ALL.  Never throws via JNI -- bad
// cmdIds or null engines fall through silently.
//
// Per-platform behaviour:
//   - macOS:   [NSApp sendAction:@selector(cut:|copy:|paste:|selectAll:)
//              to:nil from:webview] on the AppKit main thread.  to:nil
//              resolves against the first responder, which under a
//              focused contentEditable or <input> is the inner DOM
//              element.
//   - Linux:   webkit_web_view_execute_editing_command on the GTK main
//              thread.
//   - Windows: webview->ExecuteScript("document.execCommand(...)") on
//              the WebView2 worker thread.
native static void webview_embed_execute_editing_command(long w, int cmdId);

// Returns 1 if the engine's WKWebView (or one of its inner views) is the
// current first responder of its NSWindow, 0 otherwise.  macOS only;
// Linux / Windows return 0 unconditionally.  Used by the editing-shortcut
// dispatcher to override the JTextComponent-deferral when the user has
// clicked into the WebView but AWT focus stayed on a sibling text widget.
native static int webview_embed_is_native_first_responder(long w);

// Register (or clear, by passing null) a callback to be invoked when the
// engine's WKWebView becomes / resigns first responder.  Used by the
// heavyweight component to drive visual focus cooperation -- suppress and
// restore Swing JTextComponent carets as the user shifts interaction
// between Swing widgets and the WebView.  Linux / Windows: stub (no-op).
native static void webview_embed_set_focus_callback(long w, WebViewFocusCallback cb);

// Register (or clear, by passing null) a callback invoked once per native
// mouse-button press inside the embedded WebView's surface.  Used by the
// heavyweight component to close any open Swing JPopupMenu when the user
// clicks into the WebView -- the native peer receives clicks directly
// from the OS and AWT's MouseGrabber AWTEventListener never sees them,
// so without this hook open popups stay open inconsistently with the
// rest of the Swing UI.  Fires for left / right / middle buttons.  The
// callback is invoked on a native thread; the Java implementation must
// marshal to the EDT before touching Swing state.  Per-platform event
// source: Linux extends the existing gtk-gesture pressed handler; macOS
// swizzles WKWebView mouseDown:/rightMouseDown:/otherMouseDown:; Windows
// hooks WM_PARENTNOTIFY on the parent HWND.  Never throws via JNI; bad
// inputs fall through silently.
native static void webview_embed_set_click_callback(long w, WebViewClickCallback cb);

// Force Win32 keyboard focus back to the AWT-owned parent HWND, so
// subsequent keystrokes route to AWT instead of the WebView2 child
// HWND.  Called from the Java-side global focus-owner listener when
// AWT moves its focus owner to a Swing component outside the WebView.
// macOS / Linux: no-op (AppKit / X11 focus handling is already
// adequate on those platforms).  Never throws via JNI.
native static void webview_embed_release_native_focus(long w);

// Register a one-shot attach-completion callback for the engine.
// The callback object MUST have a method
// {@code void onResolved(boolean ok, String failureMessage)} that the
// native side invokes once the engine's attach resolves — with
// (true, null) on success, or (false, "<step description>") on
// failure. macOS attach is asynchronous: the callback fires later,
// from the AppKit main thread, when the WKWebView setup completes.
// Windows and Linux attach is synchronous: the callback fires
// immediately inside this call (still routed through the EDT via
// SwingUtilities.invokeLater in the Java handler).  Never throws via
// JNI; null callback clears any prior registration.  Used by
// {@link EmbeddedWebView} to drive the {@link AttachState} state
// machine and fire {@link WebViewAttachListener} callbacks on the
// Swing EDT.
native static void webview_embed_set_attach_callback(long w, Object cb);

// Register (or clear, by passing null) a callback invoked for each
// JS-initiated UI dialog (alert / confirm / prompt) or
// <input type=file> click inside the embedded WebView.  The callback
// returns the answer synchronously, releasing the native UI thread
// once Java has the value.  Implementations route through
// DialogDispatcher which marshals to the Swing EDT via
// SwingUtilities.invokeAndWait.  Per-platform delivery:
//   - macOS:   WKUIDelegate selectors on the WKWebView (STORY-004-001).
//   - Linux:   script-dialog and run-file-chooser signals on
//              WebKitWebView (STORY-004-002).
//   - Windows: ICoreWebView2::add_ScriptDialogOpening event handler
//              plus put_AreDefaultScriptDialogsEnabled(FALSE)
//              (STORY-004-003); file picker remains OS-native.
// cb may be null to clear the registration.  Passing 0 for w is a
// silent no-op.  Never throws via JNI.
native static void webview_embed_set_dialog_callback(long w, WebViewDialogCallback cb);

// Register (or clear, by passing null) a callback invoked when the
// embedded page's injected password-manager script reports a login
// submission or requests autofill.  The callback's frameUrl argument is
// the committed frame URL read natively from the engine (the trusted
// origin source); the username/password are base64url strings decoded in
// Java.  The callback methods are void (non-blocking): the library
// marshals the save prompt to the EDT via invokeLater and runs store I/O
// on a worker.  Per-platform delivery:
//   - macOS:   a dedicated WKScriptMessageHandler named "__webview_pw__"
//              on the WKUserContentController (Canvas 26).
//   - Linux:   script-message-received::__webview_pw__ on the
//              WebKitUserContentManager (Canvas 27).
//   - Windows: the __webview_pw__: branch of the WebView2
//              WebMessageReceived handler (Canvas 28).
// cb may be null to clear the registration.  Passing 0 for w is a
// silent no-op.  Never throws via JNI.
native static void webview_embed_set_password_callback(long w, WebViewPasswordCallback cb);

// Register (or clear, by passing null) a callback invoked when the
// embedded page requests a popup (window.open / target=_blank).  The
// callback's onPopupRequested returns the allow/deny decision
// synchronously on the native UI thread; onPopupOpened / onPopupClosed
// are async notifications the library marshals to the EDT via
// SwingUtilities.invokeLater.  When a popup is allowed the native engine
// creates the child web view LINKED to the opener and hosts it in a
// native top-level window it owns.  Per-platform delivery:
//   - macOS:   WKUIDelegate createWebViewWithConfiguration: +
//              webViewDidClose: on the WKWebView.
//   - Linux:   create / ready-to-show / close signals on WebKitWebView
//              (child created via webkit_web_view_new_with_related_view).
//   - Windows: ICoreWebView2::add_NewWindowRequested (put_NewWindow with
//              a controller from the same environment) plus the child's
//              add_WindowCloseRequested.
// cb may be null to clear the registration.  Passing 0 for w is a
// silent no-op.  Never throws via JNI.
native static void webview_embed_set_popup_callback(long w, WebViewPopupCallback cb);

// Register (or clear, by passing null) a callback invoked when the embedded
// page starts a file download -- an <a download> click, a navigation whose
// response carries Content-Disposition: attachment, or a navigation to a body
// the engine will not render inline.
//
// onDownloadRequested returns the absolute destination path SYNCHRONOUSLY on
// the native UI thread; the engine's thread is blocked awaiting it and the
// native side MUST NOT marshal it to the EDT itself (the library's
// DownloadDispatcher does that with SwingUtilities.invokeAndWait).  Returning
// null refuses the download, and the native side must then CANCEL the
// transfer rather than falling back to the platform's own default
// destination.  onDownloadProgress and onDownloadCompleted are async
// notifications the library marshals to the EDT via invokeLater.
//
// Per-platform delivery:
//   - macOS:   WKDownloadDelegate (decideDestinationUsingResponse: /
//              didWriteData: / downloadDidFinish: / didFailWithError:),
//              reached by answering WKNavigationResponsePolicyDownload.
//              Requires macOS 11.3+; a no-op on older systems.
//   - Linux:   download-started on the WebKitWebContext, then
//              decide-destination / received-data / finished / failed on the
//              WebKitDownload.  Covers heavyweight, offscreen, and popups.
//   - Windows: ICoreWebView2_4::add_DownloadStarting plus the operation's
//              add_BytesReceivedChanged / add_StateChanged.  Requires a
//              runtime exposing ICoreWebView2_4; a no-op on older runtimes.
//
// cb may be null to clear the registration.  Passing 0 for w is a silent
// no-op.  Never throws via JNI.
native static void webview_embed_set_download_callback(long w, WebViewDownloadCallback cb);

// Override the embedded WebView's User-Agent (changes the actual HTTP
// User-Agent request header).  ua == null (or empty) clears the override and
// restores the engine default.  Takes effect on the next navigation.  Per
// platform: macOS -[WKWebView setCustomUserAgent:]; Linux
// webkit_settings_set_user_agent; Windows ICoreWebView2Settings2::put_UserAgent.
// Passing 0 for w is a silent no-op.  Never throws via JNI.
native static void webview_embed_set_user_agent(long w, String ua);

// Install a per-destination User-Agent resolver on the embedded WebView.  The
// resolver is invoked as java.util.function.Function#apply(Object)Object with
// the URL a navigation is about to load, and returns the User-Agent to present
// for it (null or empty => fall through to the static setUserAgent value).
// Held as a JNI global reference until replaced or the engine is destroyed;
// resolver == null clears it.  Only the engine-driven popup-child path upcalls
// it -- navigations Java drives resolve on the Java side.  The upcall runs on
// the engine UI thread, attaches that thread to the JVM when needed, and clears
// any pending exception, so a throwing resolver falls through instead of
// propagating.  Passing 0 for w is a silent no-op.  Never throws via JNI.
native static void webview_embed_set_user_agent_resolver(long w, Object resolver);

// Purge the embedded WebView's HTTP resource cache (disk + memory) so the
// next navigation re-fetches from the network.  Clears the resource cache
// ONLY: cookies, local storage, and service-worker registrations are left
// intact (an active login survives).  Per platform: macOS
// -[WKWebsiteDataStore removeDataOfTypes:modifiedSince:completionHandler:]
// for the disk+memory cache types; Linux webkit_web_context_clear_cache;
// Windows ICoreWebView2Profile2::ClearBrowsingData(DISK_CACHE).  Runs on the
// engine UI thread; the purge is asynchronous.  Passing 0 for w is a silent
// no-op.  Never throws via JNI.
native static void webview_embed_clear_cache(long w);

// Read every cookie applicable to url, including HttpOnly cookies, from the
// native engine's cookie store. Completion is asynchronous on all platforms;
// callback.completed receives an HTTP Cookie-header value and null error on
// success. Passing a dead peer or invalid URL completes with an error.
native static void webview_embed_get_cookies(long w, String url,
                                             WebViewCookieCallback callback);

// Canvas 29: whether this native library can print to PDF.  Present only in
// natives built with the feature; PdfPrinting.isAvailable() absorbs the
// UnsatisfiedLinkError an older native raises.
native static boolean webview_pdf_available();

// Canvas 40 D3: whether this native can draw a heavyweight view's picture
// (macOS and Windows).  Snapshots.isAvailable() absorbs the
// UnsatisfiedLinkError an older native raises.
native static boolean webview_snapshot_available();

// Canvas 40: a picture of the embedded WebView's visible area, drawn by the
// engine (never a screen capture): macOS
// -[WKWebView takeSnapshotWithConfiguration:completionHandler:], Windows
// ICoreWebView2::CapturePreview.  Calls cb.onSnapshotFinished(png, error)
// exactly once; never throws via JNI.
native static void webview_embed_take_snapshot(long w, WebViewSnapshotCallback cb);

// Canvas 39 D4: whether this native can give a view of the given mode
// (heavyweight != 0) an ephemeral store.  EphemeralData.isAvailable absorbs
// the UnsatisfiedLinkError an older native raises.
native static boolean webview_ephemeral_available(int heavyweight);

// Canvas 30: custom URL schemes.  webview_scheme_available is present only in
// natives built with the feature (WebViewSchemes.isSupported() absorbs the
// UnsatisfiedLinkError an older native raises).  webview_scheme_install hands
// native the frozen scheme names and the SchemeDispatcher it upcalls
// (onSchemeRequest / onSchemeCancelled), once, before the first engine;
// webview_scheme_respond answers one request by id, from any thread.
native static boolean webview_scheme_available();
native static void webview_scheme_install(String[] schemes, Object dispatcher);
native static void webview_scheme_respond(long id, int status, String[] headerPairs, byte[] body);

// Canvas 29: print the embedded WebView's page to a PDF file at `path`
// (absolute), with the page size and margins in inches and backgrounds on or
// off, no dialog, engine headers/footers off.  Runs on the engine UI thread
// and calls cb.onPdfFinished(ok, error) exactly once.  Per platform: Windows
// ICoreWebView2_7::PrintToPdf; Linux WebKitPrintOperation to GTK's "Print to
// File" printer; macOS -[WKWebView printOperationWithPrintInfo:] run modally
// on the view's window.  Never throws via JNI.
native static void webview_embed_print_to_pdf(long w, String path,
        double pageWidth, double pageHeight, double marginTop,
        double marginRight, double marginBottom, double marginLeft,
        boolean backgrounds, WebViewPdfCallback cb);

// Adopt a browser-initiated popup child that was retained (not shown) after
// an ADOPT disposition, reparenting it into `parent`'s realized native
// surface and returning an opaque engine pointer for it (as
// webview_embed_create would), or 0 when `popupId` is unknown / already
// adopted / expired.  The reused child preserves its in-flight request (POST
// verb + body) and window.opener linkage.  Delivery per platform: macOS
// reparents the WKWebView via addSubview: into the parent NSView; Linux
// (Canvas 19) and Windows (Canvas 20) land their reparent in follow-up
// canvases (this build returns 0 on those platforms).  Never throws via JNI.
native static long webview_embed_adopt_popup(java.awt.Component parent,
                                             long popupId, int debug);

// Discard a retained-but-unadopted popup child (the ADOPT reclaim path):
// tear down its native view + child engine without ever showing a window.
// `w` is any live embed peer from the same process (the opener's).  Unknown
// popupId is a silent no-op.  Never throws via JNI.
native static void webview_embed_discard_popup(long w, long popupId);


// ---------------------------------------------------------------------------
// Lightweight / offscreen API (currently Linux-only).
//
// The native engine renders the WebView into a GtkOffscreenWindow that
// never touches the screen; Java pulls pixels via snapshot() and paints
// them itself.  Bypasses all the AWT/GTK/X11 focus and frame-clock
// negotiation that the heavyweight embed path has to fight on Linux.
// ---------------------------------------------------------------------------

// Create the offscreen engine with the given initial pixel dimensions.
// Returns an opaque pointer (jlong) or 0 on unsupported platform / failure.
native static long webview_offscreen_create(int w, int h, int debug);

// Canvas 39 D3: webview_offscreen_create with create flags (Linux).  flags & 1
// makes the view ephemeral; 0 when that is unsupported.  Present only in
// natives built with the feature.
native static long webview_offscreen_create_ex(int w, int h, int debug, int flags);

// Tear down the offscreen engine.
native static void webview_offscreen_destroy(long peer);

// Resize the offscreen WebView's viewport.  Pixel size; the WebView will
// re-layout to fit.
native static void webview_offscreen_resize(long peer, int w, int h);

// Navigate the offscreen WebView to the given URL.
native static void webview_offscreen_navigate(long peer, String url);

// Copy the current pixel contents of the offscreen WebView into the given
// Java int[] (assumed to hold at least w*h pixels in ARGB / 0xAARRGGBB
// format, matching BufferedImage.TYPE_INT_ARGB).
native static void webview_offscreen_snapshot(long peer, int[] pixels,
                                              int w, int h);

// Inject a mouse button press / release into the offscreen WebView.
// press: 1 for press, 0 for release.
// (x, y): pixel coords relative to the WebView.
// button: 1 = primary, 2 = middle, 3 = secondary.
// modifiers: bitmask of GDK modifier constants (GDK_SHIFT_MASK=1,
//   GDK_CONTROL_MASK=4, GDK_MOD1_MASK=8 (alt), GDK_META_MASK=0x10000000).
// click_count: 1 single, 2 double, 3+ triple.
native static void webview_offscreen_mouse_button(long peer, int press,
                                                  int x, int y, int button,
                                                  int modifiers,
                                                  int click_count);

// Inject a mouse-move event.  Same coord / modifier semantics as
// mouse_button.
native static void webview_offscreen_mouse_motion(long peer, int x, int y,
                                                  int modifiers);

// Inject a smooth-scroll event.  dx/dy are scroll deltas in pixel-ish
// units (GDK_SCROLL_SMOOTH semantics).
native static void webview_offscreen_mouse_scroll(long peer, int x, int y,
                                                  double dx, double dy,
                                                  int modifiers);

// Inject a key press / release into the offscreen WebView.
// press: 1 for press, 0 for release.
// keyval: a GDK keysym (printable ASCII characters use the char value
//   directly; special keys use the GDK_KEY_xxx constants from
//   gdk/gdkkeysyms.h, see ca.weblite.webview.GdkInput).
// modifiers: bitmask of GDK modifier constants.
// is_modifier_key: 1 if the keyval is itself a modifier (Shift, Ctrl,
//   Alt, etc.) so WebKit can track modifier-up/down state.
native static void webview_offscreen_key_event(long peer, int press,
                                               int keyval, int modifiers,
                                               int is_modifier_key);

// Install a JavaScript snippet that runs at the start of every new
// document loaded into the offscreen WebView.  Mirrors webview_embed_init.
// No-op on macOS/Windows (where the offscreen engine itself is a stub).
native static void webview_offscreen_init(long peer, String js);

// Inject a JavaScript snippet into the current document of the offscreen
// WebView.  Evaluation is asynchronous and the result is ignored -- use a
// binding (webview_offscreen_bind) to round-trip values back from JS.
// No-op on macOS/Windows.
native static void webview_offscreen_eval(long peer, String js);

// Bind a Java callback so it appears as a global JavaScript function
// window.<name>(arg) inside the offscreen WebView.  The native engine
// round-trips invocations through the same {name, seq, args} envelope as
// the embed engine so page authors see an identical contract.
// No-op on macOS/Windows.
native static void webview_offscreen_bind(long peer, String name,
                                          WebViewNativeCallback fn, long arg);

// Marshal a Runnable onto the offscreen engine's UI (GTK) thread.
// Mirrors webview_embed_dispatch.
native static void webview_offscreen_dispatch(long peer, Runnable callback);

// Open the WebKitGTK Web Inspector for the offscreen WebView in a
// separate OS window.  Returns 1 if opened, 0 if developer-extras was
// not enabled at create time, the engine has no inspector, or this
// platform doesn't support the offscreen engine.  Never throws via JNI.
native static int webview_offscreen_open_devtools(long peer);

// Execute a platform editing command (Cut / Copy / Paste / Select-All)
// against the offscreen WebView's current focused element.  cmdId is the
// stable integer from {@link EditingCommand#getNativeId()} -- the same
// 1=CUT, 2=COPY, 3=PASTE, 4=SELECT_ALL ABI as
// webview_embed_execute_editing_command.  Linux only; macOS / Windows
// stubs no-op.  Never throws via JNI.
native static void webview_offscreen_execute_editing_command(long peer, int cmdId);

// Offscreen counterpart to webview_embed_set_dialog_callback.  Used by
// WebViewLightweightComponent on Linux to bridge JS-initiated dialogs
// in the offscreen engine to the per-component DialogDispatcher.
// macOS / Windows native binaries provide a no-op stub (the offscreen
// engine on those platforms is itself a stub).  Never throws via JNI.
native static void webview_offscreen_set_dialog_callback(long peer, WebViewDialogCallback cb);

// Offscreen counterpart to webview_embed_set_password_callback.  A native
// no-op stub on macOS / Windows (offscreen is itself a stub there); Linux
// lightweight wires the GTK script-message handler in Canvas 27.  cb may
// be null to clear.  Never throws via JNI.
native static void webview_offscreen_set_password_callback(long peer, WebViewPasswordCallback cb);

// Offscreen counterpart to webview_embed_set_popup_callback.  Used by
// WebViewLightweightComponent on Linux to bridge window.open requests in
// the offscreen engine to the per-component PopupDispatcher.  macOS /
// Windows native binaries provide a no-op stub (the offscreen engine on
// those platforms is itself a stub).  Never throws via JNI.
native static void webview_offscreen_set_popup_callback(long peer, WebViewPopupCallback cb);

// Canvas 34: navigation decisions.  webview_navigation_available is present
// only in natives built with the feature (WebViewComponent.
// isNavigationHandlerSupported() absorbs the UnsatisfiedLinkError an older
// native raises).  The set_navigation_callback bridges hand the engine a
// WebViewNavigationCallback it calls synchronously, on its UI thread, before
// each navigation of the view or its frames; null removes it.  The offscreen
// bridge is a no-op on macOS and Windows, which have no offscreen engine.
native static boolean webview_navigation_available();
native static void webview_embed_set_navigation_callback(long w, WebViewNavigationCallback cb);
native static void webview_offscreen_set_navigation_callback(long peer, WebViewNavigationCallback cb);

// Canvas 36: application items in the engine's own context menu.
// webview_context_menu_available is present only in natives built with the
// feature (WebViewComponent.isContextMenuContributionSupported() absorbs the
// UnsatisfiedLinkError an older native raises).  The set_context_menu_callback
// bridges hand the engine a WebViewContextMenuCallback it asks, synchronously
// on its UI thread, for items just before it opens its menu, and calls when
// the user chooses one; null removes it.  set_screen_origin tells the Linux
// offscreen engine where its Swing component is on screen, so the engine's
// menu opens at the pointer.  The offscreen bridges are no-ops on macOS and
// Windows, which have no offscreen engine.
native static boolean webview_context_menu_available();
native static void webview_embed_set_context_menu_callback(long w, WebViewContextMenuCallback cb);
native static void webview_offscreen_set_context_menu_callback(long peer, WebViewContextMenuCallback cb);
native static void webview_offscreen_set_screen_origin(long peer, int x, int y);

// Canvas 35: media-capture permission requests.  webview_permission_available
// is present only in natives built with the feature (WebViewComponent.
// isPermissionHandlerSupported() absorbs the UnsatisfiedLinkError an older
// native raises).  The set_permission_callback bridges hand the engine a
// WebViewPermissionCallback it calls on its UI thread for each camera,
// microphone or screen-capture request; it answers at once or PENDING, and a
// pending request is answered later, from any thread, through
// webview_permission_respond(id, PermissionDecision ordinal), which the engine
// applies on its own thread (an unknown id is ignored).  The offscreen bridge
// is a no-op on macOS and Windows, which have no offscreen engine.
native static boolean webview_permission_available();
native static void webview_permission_respond(long id, int decision);
native static void webview_embed_set_permission_callback(long w, WebViewPermissionCallback cb);
native static void webview_offscreen_set_permission_callback(long peer, WebViewPermissionCallback cb);

// Canvas 35 D13: the MediaCaptureKind bits (CAMERA, MICROPHONE) whose
// Info.plist usage description -- NSCameraUsageDescription,
// NSMicrophoneUsageDescription -- the process's main bundle lacks.  The macOS
// native answers from [NSBundle mainBundle] and, when the process was not
// launched by launchd, from its responsible ancestor's Info.plist (the app TCC
// attributes it to); every other native answers 0.
// Called only on macOS (PermissionDispatcher.missingMacUsageDescriptions()),
// which absorbs the UnsatisfiedLinkError of a native that predates it.
native static int webview_mac_missing_usage_descriptions();

// Offscreen (lightweight) twin of webview_embed_set_download_callback.  Same
// contract; Linux-only in practice, since the offscreen engine exists only on
// the GTK backend.  Passing 0 for peer is a silent no-op.
native static void webview_offscreen_set_download_callback(long peer, WebViewDownloadCallback cb);

// Offscreen counterpart to webview_embed_set_user_agent.  Linux sets the
// WebKitGTK settings user-agent; macOS / Windows offscreen engines are stubs
// and this is a native-side no-op.  ua == null clears the override.  Never
// throws via JNI.
native static void webview_offscreen_set_user_agent(long peer, String ua);

// Offscreen counterpart to webview_embed_set_user_agent_resolver.  Same
// contract; Linux only, a native-side no-op where the offscreen engine is a
// stub.
native static void webview_offscreen_set_user_agent_resolver(long peer, Object resolver);

// Offscreen counterpart to webview_embed_clear_cache.  Linux purges the
// WebKitGTK context's HTTP resource cache; macOS / Windows offscreen engines
// are stubs and this is a native-side no-op.  Passing 0 for peer is a silent
// no-op.  Never throws via JNI.
native static void webview_offscreen_clear_cache(long peer);

// Offscreen counterpart to webview_embed_get_cookies. Linux only in practice;
// unsupported platform stubs complete with an error rather than hanging.
native static void webview_offscreen_get_cookies(long peer, String url,
                                                 WebViewCookieCallback callback);

// Offscreen counterpart to webview_embed_print_to_pdf (Canvas 29).  Linux
// prints the offscreen WebKitWebView; macOS / Windows have no offscreen
// engine and finish with "The WebView is not attached yet.".
native static void webview_offscreen_print_to_pdf(long peer, String path,
        double pageWidth, double pageHeight, double marginTop,
        double marginRight, double marginBottom, double marginLeft,
        boolean backgrounds, WebViewPdfCallback cb);

// Canvas 38: the engine's own print dialog.  webview_print_dialog_available is
// present only in natives built with the feature (PrintDialogs.isAvailable()
// absorbs the UnsatisfiedLinkError an older native raises).  The print_dialog
// calls show the dialog for the page and answer cb.onPrintFinished(outcome,
// error) exactly once: macOS -[WKWebView printOperationWithPrintInfo:] with its
// panels on, run as a sheet; Windows ICoreWebView2_16::ShowPrintUI; Linux
// (offscreen) webkit_print_operation_run_dialog.  The set_print_request_callback
// bridges hand the engine the callback it calls when the page runs
// window.print() (macOS private UI-delegate selectors, the GTK `print` signal;
// a no-op on Windows).  Never throw via JNI.
native static boolean webview_print_dialog_available();
native static void webview_embed_print_dialog(long w, WebViewPrintCallback cb);
native static void webview_offscreen_print_dialog(long peer, WebViewPrintCallback cb);
native static void webview_embed_set_print_request_callback(long w, WebViewPrintRequestCallback cb);
native static void webview_offscreen_set_print_request_callback(long peer, WebViewPrintRequestCallback cb);

// Offscreen counterpart to webview_embed_adopt_popup (Canvas 19).  Adopt a
// browser-initiated popup child that was retained (not shown) after an ADOPT
// disposition, reusing it inside a fresh GtkOffscreenWindow (OffEngine) and
// returning an opaque offscreen peer pointer (as webview_offscreen_create
// would), or 0 when `popupId` is unknown / already adopted / expired, or on an
// unsupported platform (macOS / Windows offscreen engines are stubs).  The
// reused child preserves its in-flight request (POST verb + body) and
// window.opener linkage.  Claims from the SAME retained-popup registry as the
// heavyweight webview_embed_adopt_popup.  Never throws via JNI.
native static long webview_offscreen_adopt_popup(int width, int height,
                                                 long popupId, int debug);

// Offscreen counterpart to webview_embed_discard_popup (Canvas 19).  Discard a
// retained-but-unadopted popup child (the ADOPT reclaim path): tear down its
// native view + child engine without ever showing a window.  Converges on the
// SAME shared native reclaim (gtk_discard_popup) as the heavyweight bridge, so
// `peer` is unused (kept for signature symmetry with the heavyweight bridge).
// Unknown popupId is a silent no-op.  Never throws via JNI.
native static void webview_offscreen_discard_popup(long peer, long popupId);


// ---------------------------------------------------------------------------
// Process-global credential store (password manager, Canvas 26+).
//
// These primitives are NOT tied to a WebView engine — the OS-native secret
// store is process-global.  `service` is the library namespace constant
// isolating these items; `origin` is the canonical scheme+host+port key.
// The stored value blob encodes `savedAtMillis + "\n" + password` so recency
// ordering is uniform across platforms regardless of native metadata.
// Per platform: macOS Keychain (SecItem*, Canvas 26); Linux libsecret
// (Canvas 27); Windows Credential Manager (Canvas 28).  On a platform whose
// backend is not yet wired, these return false / an empty array (graceful).
// Never throw via JNI.
// ---------------------------------------------------------------------------

// Insert or overwrite the credential for {service, origin, username}.
// Returns whether the write succeeded.
native static boolean webview_cred_store_save(String service, String origin,
                                              String username, String password,
                                              long savedAtMillis);

// Return every credential for {service, origin} as flat triples
// [username, savedAtMillisString, password, ...], most-recently-saved first
// (Java re-sorts regardless).  Empty array when none / unavailable.
native static String[] webview_cred_store_find(String service, String origin);

// Return every credential under {service} across all origins as flat quads
// [origin, username, savedAtMillisString, password, ...] (Java re-sorts).
// Empty array when none / unavailable.  Backs enumerate-all (getAllCredentials).
native static String[] webview_cred_store_find_all(String service);

// Remove the credential for {service, origin, username}.  Returns whether a
// credential was actually removed.
native static boolean webview_cred_store_delete(String service, String origin,
                                                String username);

// Whether the platform secret store is usable (always true on macOS /
// Windows; meaningful on Linux where the Secret Service may be absent).
native static boolean webview_cred_store_available();

// Canvas 37: content rule lists.  webview_content_rules_available is present
// only in natives built with the feature (WebViewContentRules.isSupported()
// absorbs the UnsatisfiedLinkError an older native raises); on Linux it also
// needs WebKitGTK 2.24+.  The store natives (macOS and Linux; D4) compile,
// look up and remove a list under (dir, id) and call cb exactly once, later,
// on a native thread.  The apply natives (D5) run on the engine's UI thread
// in its FIFO dispatch, so an add issued before navigate governs the first
// request.  Windows uses none of these but the probe: there the component
// installs a per-request WebViewContentRuleCallback (D9) and a cosmetic
// document-created script (D11) instead.  Offscreen bridges are no-ops on
// macOS and Windows, which have no offscreen engine.
native static boolean webview_content_rules_available();
native static void webview_content_rules_compile(String dir, String id, String json,
                                                 WebViewContentRuleListCallback cb);
native static void webview_content_rules_lookup(String dir, String id,
                                                WebViewContentRuleListCallback cb);
native static void webview_content_rules_remove(String dir, String id,
                                                WebViewContentRuleListCallback cb);
native static void webview_embed_add_content_rule_list(long w, String dir, String id);
native static void webview_embed_remove_content_rule_list(long w, String dir, String id);
native static void webview_embed_remove_all_content_rule_lists(long w);
native static void webview_offscreen_add_content_rule_list(long peer, String dir, String id);
native static void webview_offscreen_remove_content_rule_list(long peer, String dir, String id);
native static void webview_offscreen_remove_all_content_rule_lists(long peer);
native static void webview_embed_set_content_rule_callback(long w, WebViewContentRuleCallback cb);
native static void webview_embed_set_content_rule_script(long w, String js);

}
