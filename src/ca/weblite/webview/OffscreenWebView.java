/*
 * MIT License
 *
 * Copyright (c) 2019 Steve Hannah
 */
package ca.weblite.webview;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Low-level wrapper around an offscreen (lightweight) WebView native peer.
 *
 * <p>Unlike {@link EmbeddedWebView}, the native engine here renders into
 * a private offscreen surface (a {@code GtkOffscreenWindow} on Linux) and
 * never touches the user's screen.  Java owns the paint cycle: pull
 * pixels via {@link #snapshot} into a {@code BufferedImage}, render them
 * into a {@code JComponent}.
 *
 * <p>Exposes the same JS-interaction surface as {@link EmbeddedWebView}:
 * {@link #eval}, {@link #addOnBeforeLoad}, {@link #addJavascriptCallback}
 * (which appears as {@code window.<name>} inside the page), and
 * {@link #dispatch} for marshaling work onto the native UI thread.  The
 * {@code window.<name>(...)} shim and round-trip envelope are shared
 * verbatim with the embed engine so page authors see an identical
 * contract in both modes.
 *
 * <p>Currently Linux only -- macOS / Windows entry points are stubs that
 * return 0 from create, so {@link #create} returns {@code null} on those
 * platforms.
 *
 * <p>Most callers should not use this class directly; use
 * {@link ca.weblite.webview.swing.WebViewLightweightComponent}.
 */
public class OffscreenWebView {

    private long peer;
    private final List<Object> heap = new ArrayList<Object>();

    /** One print at a time on this engine (Canvas 29 D12). */
    private final PdfPrinting.Queue pdfQueue = new PdfPrinting.Queue();
    private final Map<String, WebView.JavascriptCallback> bindings =
            new LinkedHashMap<String, WebView.JavascriptCallback>();

    /**
     * Per-engine fan-out hub for {@link #evalAsync(String)}.  Holds the
     * in-flight {@code requestId -> CompletableFuture<String>} map and
     * the dispose drain.  Constructed with {@code marshalToEdt = true}
     * so future continuations land on the Swing EDT, matching the
     * existing {@code ConsoleListener} / {@code WebViewMouseListener}
     * contracts on {@code WebViewComponent}.  Its {@code EvalSink}
     * issues {@code webview_offscreen_eval} when {@code peer != 0}; the
     * sink-level guard is belt-and-suspenders against a destroy that
     * races a dispatch.
     */
    private final EvalDispatcher evalDispatcher;

    /**
     * Per-engine hub for {@link #addJavascriptFunction} — value-returning
     * JS&rarr;Java functions.  Mirrors the offscreen {@code evalDispatcher}
     * wiring; the {@code FunctionSink} issues {@code webview_offscreen_eval}
     * / {@code webview_offscreen_init} when {@code peer != 0}.
     */
    private final FunctionDispatcher functionDispatcher;

    private OffscreenWebView(long peer) {
        this.peer = peer;
        this.evalDispatcher = new EvalDispatcher(new EvalDispatcher.EvalSink() {
            @Override
            public void eval(String js) {
                long p = OffscreenWebView.this.peer;
                if (p != 0L) {
                    WebViewNative.webview_offscreen_eval(p, js);
                }
            }
        }, true, "OffscreenWebView");
        this.functionDispatcher = new FunctionDispatcher(
            new FunctionDispatcher.FunctionSink() {
                @Override
                public void eval(String js) {
                    long p = OffscreenWebView.this.peer;
                    if (p != 0L) {
                        WebViewNative.webview_offscreen_eval(p, js);
                    }
                }
                @Override
                public void addOnBeforeLoad(String js) {
                    long p = OffscreenWebView.this.peer;
                    if (p != 0L) {
                        WebViewNative.webview_offscreen_init(p, js);
                    }
                }
            }, "OffscreenWebView");
    }

    /**
     * Create the offscreen engine with the given initial pixel dimensions.
     * Returns null on unsupported platform or native failure.
     */
    public static OffscreenWebView create(int width, int height, boolean debug) {
        return create(width, height, debug, false);
    }

    /**
     * {@link #create(int, int, boolean)}, optionally with an ephemeral
     * (private, in-memory) browser data store of its own (Canvas 39 D3).
     * An ordinary create goes through the original native entry point.
     * Returns null on unsupported platform or native failure -- for an
     * ephemeral request, never a view on the shared store.
     */
    public static OffscreenWebView create(int width, int height, boolean debug,
                                          boolean ephemeral) {
        // Canvas 30 D1: freeze the custom-scheme registry before the engine exists.
        WebViewSchemes.freezeForEngine();
        long p = ephemeral
            ? WebViewNative.webview_offscreen_create_ex(
                Math.max(1, width), Math.max(1, height), debug ? 1 : 0,
                EphemeralData.flags(true))
            : WebViewNative.webview_offscreen_create(
                Math.max(1, width), Math.max(1, height), debug ? 1 : 0);
        if (p == 0L) return null;
        return wrapAndInstallBridges(p);
    }

    /**
     * Adopt a browser-initiated popup child that the offscreen engine
     * retained (not shown) after a
     * {@link ca.weblite.webview.PopupDisposition#ADOPT} decision, reusing it
     * inside a fresh {@code GtkOffscreenWindow}.  The offscreen counterpart of
     * {@link EmbeddedWebView#adopt}: instead of creating a fresh engine it
     * reuses the existing opener-linked child identified by {@code popupId} —
     * preserving that child's in-flight request (POST verb and body) and
     * {@code window.opener} linkage — and installs the SAME evalAsync /
     * addJavascriptFunction bridges as {@link #create}.
     *
     * <p>The retained child lives in the SAME native registry regardless of
     * whether the opener was a heavyweight or lightweight component, so a
     * popup raised by either can be adopted into a lightweight component.
     *
     * @param width   initial offscreen viewport width in pixels
     * @param height  initial offscreen viewport height in pixels
     * @param popupId the engine-assigned handle from
     *                {@link ca.weblite.webview.WebViewPopupHandler#popupAdoptable}
     * @param debug   enable developer tools where supported
     * @return the wrapper for the adopted offscreen engine
     * @throws IllegalStateException if {@code popupId} is unknown, already
     *         adopted, expired, or adoption is unsupported on this platform
     *         (the native adopt returned 0 — e.g. macOS / Windows, where the
     *         offscreen engine is a stub)
     */
    public static OffscreenWebView adopt(int width, int height, long popupId,
                                         boolean debug) {
        long p = WebViewNative.webview_offscreen_adopt_popup(
            Math.max(1, width), Math.max(1, height), popupId, debug ? 1 : 0);
        if (p == 0L) {
            throw new IllegalStateException(
                "no retained popup to adopt for popupId " + popupId
                + "; it is unknown, already adopted, expired, or the "
                + "offscreen engine is unsupported on this platform.");
        }
        return wrapAndInstallBridges(p);
    }

    /**
     * Wrap a freshly-obtained offscreen peer (from
     * {@code webview_offscreen_create} or {@code webview_offscreen_adopt_popup})
     * and install the evalAsync + addJavascriptFunction bridges.  Shared by
     * {@link #create} and {@link #adopt} so an adopted wrapper is
     * indistinguishable from a created one.
     */
    private static OffscreenWebView wrapAndInstallBridges(long p) {
        final OffscreenWebView ow = new OffscreenWebView(p);
        // Install the evalAsync bridge BEFORE returning so the SHIM_JS is
        // in place at document-start for every subsequent navigation, and
        // the __webview_eval_result__ resolver binding is ready before
        // the lightweight component's addNotify starts replaying user
        // config.  Goes directly through WebViewNative (not through
        // OffscreenWebView.addJavascriptCallback) so callers can't reroute
        // the binding by registering a colliding name through the
        // public API.
        WebViewNative.webview_offscreen_init(p, EvalDispatcher.SHIM_JS);
        WebViewNativeCallback evalCb = new WebViewNativeCallback() {
            @Override
            public void invoke(String arg, long wv) {
                ow.evalDispatcher.dispatch(arg);
            }
        };
        ow.heap.add(evalCb);
        WebViewNative.webview_offscreen_bind(p, EvalDispatcher.CHANNEL_NAME, evalCb, p);
        // Install the addJavascriptFunction bridge the same way.
        WebViewNative.webview_offscreen_init(p, FunctionDispatcher.SHIM_JS);
        WebViewNativeCallback fnCb = new WebViewNativeCallback() {
            @Override
            public void invoke(String arg, long wv) {
                ow.functionDispatcher.dispatch(arg);
            }
        };
        ow.heap.add(fnCb);
        WebViewNative.webview_offscreen_bind(p, FunctionDispatcher.INBOUND_CHANNEL, fnCb, p);
        return ow;
    }

    /**
     * Discard a retained-but-unadopted popup child (the ADOPT reclaim path).
     * The offscreen counterpart of
     * {@link EmbeddedWebView#discardRetainedPopup}.  A no-op for an unknown
     * {@code popupId}.  Used by the owning lightweight component's reclaim
     * sink; does not affect this engine's own page.  The native side converges
     * on the same shared reclaim as the heavyweight discard.
     *
     * @return {@code this} for chaining
     */
    public OffscreenWebView discardRetainedPopup(long popupId) {
        checkAlive();
        WebViewNative.webview_offscreen_discard_popup(peer, popupId);
        return this;
    }

    /** @return the native peer pointer, or 0 if disposed. */
    public long peer() {
        return peer;
    }

    /** Resize the offscreen viewport. */
    public OffscreenWebView setSize(int width, int height) {
        checkAlive();
        WebViewNative.webview_offscreen_resize(peer,
            Math.max(1, width), Math.max(1, height));
        return this;
    }

    /** Navigate to a URL. */
    public OffscreenWebView navigate(String url) {
        checkAlive();
        WebViewNative.webview_offscreen_navigate(peer, url);
        return this;
    }

    /**
     * Copy the current pixel contents into the given Java int[].  The
     * array is expected to hold at least {@code w*h} pixels in
     * 0xAARRGGBB layout (matches {@code BufferedImage.TYPE_INT_ARGB}).
     */
    public void snapshot(int[] pixels, int width, int height) {
        checkAlive();
        WebViewNative.webview_offscreen_snapshot(peer, pixels, width, height);
    }

    /**
     * Inject a mouse button press / release into the offscreen WebView.
     * GDK modifier bits live in {@link GdkInput#GDK_SHIFT_MASK} etc.
     */
    public void mouseButton(boolean press, int x, int y, int button,
                            int modifiers, int clickCount) {
        checkAlive();
        WebViewNative.webview_offscreen_mouse_button(
            peer, press ? 1 : 0, x, y, button, modifiers, clickCount);
    }

    /**
     * Tell the engine where its Swing component's top-left corner is on
     * screen (Canvas 36 D9), so the engine's own context menu opens at the
     * pointer.  Ignored by an older native library.
     */
    public void setScreenOrigin(int x, int y) {
        checkAlive();
        try {
            WebViewNative.webview_offscreen_set_screen_origin(peer, x, y);
        } catch (UnsatisfiedLinkError ule) {
            // Native library predates Canvas 36.
        }
    }

    /** Inject a mouse-move event. */
    public void mouseMotion(int x, int y, int modifiers) {
        checkAlive();
        WebViewNative.webview_offscreen_mouse_motion(peer, x, y, modifiers);
    }

    /** Inject a smooth-scroll event. */
    public void mouseScroll(int x, int y, double dx, double dy, int modifiers) {
        checkAlive();
        WebViewNative.webview_offscreen_mouse_scroll(peer, x, y, dx, dy,
                                                    modifiers);
    }

    /** Inject a key event (press={@code true} for press, {@code false}
     *  for release).  See {@link GdkInput} for keyval translation. */
    public void keyEvent(boolean press, int keyval, int modifiers,
                         boolean isModifierKey) {
        checkAlive();
        WebViewNative.webview_offscreen_key_event(
            peer, press ? 1 : 0, keyval, modifiers,
            isModifierKey ? 1 : 0);
    }

    /**
     * Add a script to be evaluated at the start of every new document.
     */
    public OffscreenWebView addOnBeforeLoad(String js) {
        checkAlive();
        WebViewNative.webview_offscreen_init(peer, js);
        return this;
    }

    /**
     * Evaluate javascript in the current document.
     */
    public OffscreenWebView eval(String js) {
        checkAlive();
        WebViewNative.webview_offscreen_eval(peer, js);
        return this;
    }

    /**
     * Evaluate JavaScript in the current document and return a future
     * that completes with the JSON-stringified result.  See
     * {@link EvalDispatcher#evalAsync(String)} for the full contract.
     *
     * <p>Unlike {@link #eval(String)} this method does NOT call
     * {@code checkAlive} and does NOT throw on dispose — lifecycle
     * failures surface as exceptional future completions instead, so
     * callers never have to wrap {@code evalAsync} in try/catch.  When
     * {@code peer == 0L} (disposed) returns an already-failed future
     * carrying
     * {@code IllegalStateException("OffscreenWebView has been disposed.")}
     * without touching the dispatcher; otherwise delegates to
     * {@link EvalDispatcher#evalAsync(String)}.
     *
     * <p>Future continuations complete on the Swing EDT.
     *
     * @param js the JS snippet; must not be null.
     * @return a future that resolves to the JSON-stringified result.
     * @throws NullPointerException if {@code js} is null.
     */
    public CompletableFuture<String> evalAsync(String js) {
        if (js == null) throw new NullPointerException("js");
        if (peer == 0L) {
            CompletableFuture<String> f = new CompletableFuture<String>();
            f.completeExceptionally(
                new IllegalStateException("OffscreenWebView has been disposed."));
            return f;
        }
        return evalDispatcher.evalAsync(js);
    }

    /**
     * Bind a Java callback under {@code window.<name>} in the offscreen
     * page.  Structurally identical to
     * {@link EmbeddedWebView#addJavascriptCallback}: the native side
     * round-trips through the same {@code {name, seq, args}} envelope.
     */
    public OffscreenWebView addJavascriptCallback(final String name,
                                                  final WebView.JavascriptCallback cb) {
        checkAlive();
        bindings.put(name, cb);
        WebViewNativeCallback fn = new WebViewNativeCallback() {
            @Override
            public void invoke(String arg, long wv) {
                WebView.JavascriptCallback c = bindings.get(name);
                if (c != null) {
                    c.run(arg);
                }
            }
        };
        heap.add(fn);
        WebViewNative.webview_offscreen_bind(peer, name, fn, peer);
        return this;
    }

    /**
     * Register a synchronous Java-backed JavaScript function under
     * {@code window.<name>}.  See {@link JavascriptFunction}.
     */
    public OffscreenWebView addJavascriptFunction(String name, JavascriptFunction fn) {
        checkAlive();
        functionDispatcher.registerSync(name, fn);
        return this;
    }

    /**
     * Register an asynchronous Java-backed JavaScript function under
     * {@code window.<name>}.  See {@link AsyncJavascriptFunction}.
     */
    public OffscreenWebView addJavascriptFunction(String name, AsyncJavascriptFunction fn) {
        checkAlive();
        functionDispatcher.registerAsync(name, fn);
        return this;
    }

    /**
     * Dispatch a Runnable onto the offscreen WebView's native UI thread.
     */
    public OffscreenWebView dispatch(final Runnable r) {
        checkAlive();
        final Runnable wrapper = new Runnable() {
            @Override
            public void run() {
                try {
                    r.run();
                } finally {
                    heap.remove(this);
                }
            }
        };
        heap.add(wrapper);
        WebViewNative.webview_offscreen_dispatch(peer, wrapper);
        return this;
    }

    /**
     * Open the WebKitGTK Web Inspector for the offscreen WebView in a
     * separate OS window.  Returns {@code true} if opened, {@code false}
     * if developer-extras was not enabled at create time or the engine
     * has no inspector.
     */
    public boolean openDevTools() {
        checkAlive();
        return WebViewNative.webview_offscreen_open_devtools(peer) == 1;
    }

    /**
     * Execute a platform editing command (Cut / Copy / Paste / Select-All)
     * against the offscreen WebView's current focused element.  The native
     * call marshals to the GTK pump thread on its own, so this is safe to
     * invoke from the EDT without blocking.  No-op on macOS / Windows
     * (the offscreen engine is Linux-only).
     *
     * @param cmd the editing command to perform; must not be null.
     */
    public OffscreenWebView executeEditingCommand(EditingCommand cmd) {
        if (cmd == null) {
            throw new NullPointerException("cmd");
        }
        checkAlive();
        WebViewNative.webview_offscreen_execute_editing_command(
            peer, cmd.getNativeId());
        return this;
    }

    /**
     * Register (or clear, by passing {@code null}) a callback invoked for
     * each JS-initiated UI dialog ({@code alert} / {@code confirm} /
     * {@code prompt}) or {@code <input type="file">} click inside the
     * offscreen WebView.  Unlike {@code setFocusCallback} /
     * {@code setClickCallback} on {@link EmbeddedWebView}, dialog
     * callbacks RETURN VALUES to the engine synchronously: the native
     * UI thread is suspended while waiting for the answer.
     * Implementations MUST marshal to the EDT (the library-provided
     * implementation routes through {@link DialogDispatcher} which uses
     * {@code SwingUtilities.invokeAndWait}).
     *
     * <p>Anchoring the callback in {@code heap} is required so the JVM
     * does not garbage-collect the lambda while the native side holds
     * a global ref.
     *
     * <p>On macOS / Windows, where the offscreen engine itself is a
     * stub, this method has no effect — the native stub is a no-op.
     * Linux is the only platform where the offscreen path actually
     * dispatches dialog requests, and STORY-004-002 implements the GTK
     * signal-handler side.
     */
    public OffscreenWebView setDialogCallback(WebViewDialogCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        WebViewNative.webview_offscreen_set_dialog_callback(peer, cb);
        return this;
    }

    /**
     * Register the password-manager callback (login-submission / autofill)
     * on the offscreen engine.  Anchored in {@link #heap} so the JVM does
     * not collect it while the native side holds a global ref, mirroring
     * {@link #setDialogCallback}.  On macOS / Windows, where the offscreen
     * engine is a stub, this has no effect; Linux lightweight wires the GTK
     * script-message handler in Canvas 27.  {@code cb == null} clears the
     * registration.
     */
    public OffscreenWebView setPasswordCallback(WebViewPasswordCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        WebViewNative.webview_offscreen_set_password_callback(peer, cb);
        return this;
    }

    /**
     * Offscreen counterpart to
     * {@link EmbeddedWebView#setPopupCallback} — bridges
     * {@code window.open} popup requests in the offscreen engine to the
     * per-component {@link PopupDispatcher}.
     *
     * <p>Anchoring the callback in {@code heap} is required so the JVM does
     * not garbage-collect the adapter while the native side holds a global
     * ref.
     *
     * <p>On macOS / Windows, where the offscreen engine itself is a stub,
     * this method has no effect — the native stub is a no-op.  Linux is the
     * only platform where the offscreen path actually dispatches popup
     * requests (WebKitGTK {@code create} signal).
     *
     * @return {@code this} for chaining
     */
    public OffscreenWebView setPopupCallback(WebViewPopupCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        WebViewNative.webview_offscreen_set_popup_callback(peer, cb);
        return this;
    }


    /**
     * Register the context-menu callback (Canvas 36 D6): the engine asks it,
     * synchronously on its UI thread, for application items just before it
     * opens its own menu, and calls it when the user chooses one.  Anchors
     * {@code cb} in {@link #heap}.  An older native library without the
     * feature leaves the menu unchanged;
     * {@code WebViewComponent.isContextMenuContributionSupported()} says so.
     *
     * @return {@code this} for chaining
     */
    public OffscreenWebView setContextMenuCallback(WebViewContextMenuCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        try {
            WebViewNative.webview_offscreen_set_context_menu_callback(peer, cb);
        } catch (UnsatisfiedLinkError ule) {
            // Native library predates Canvas 36.
        }
        return this;
    }

    /**
     * Register the navigation callback (Canvas 34 D5): the engine calls it
     * synchronously, on its UI thread, before each navigation of the view
     * or its frames, and refuses the navigation when it answers
     * {@code false}.  Anchors {@code cb} in {@link #heap} so the JVM does
     * not collect the adapter while the native side holds a global ref.  An
     * older native library without the feature leaves navigation
     * undecided; {@code WebViewComponent.isNavigationHandlerSupported()}
     * says so.
     *
     * @return {@code this} for chaining
     */
    public OffscreenWebView setNavigationCallback(WebViewNavigationCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        try {
            WebViewNative.webview_offscreen_set_navigation_callback(peer, cb);
        } catch (UnsatisfiedLinkError ule) {
            // Native library predates Canvas 34.
        }
        return this;
    }

    /**
     * Register the media-capture permission callback (Canvas 35 D5): the
     * engine calls it on its UI thread for each camera, microphone or
     * screen-capture request, and it answers at once or later through
     * {@code WebViewNative.webview_permission_respond}.  Anchors {@code cb}
     * in {@link #heap} so the JVM does not collect the adapter while the
     * native side holds a global ref.  An older native library without the
     * feature leaves requests to the engine;
     * {@code WebViewComponent.isPermissionHandlerSupported()} says so.
     *
     * @return {@code this} for chaining
     */
    public OffscreenWebView setPermissionCallback(WebViewPermissionCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        try {
            WebViewNative.webview_offscreen_set_permission_callback(peer, cb);
        } catch (UnsatisfiedLinkError ule) {
            // Native library predates Canvas 35.
        }
        return this;
    }
    /**
     * Register the download callback for browser-initiated file
     * downloads.  Anchors {@code cb} in {@link #heap} so the JVM does not
     * collect the adapter while the native side holds a global ref — a
     * download can outlive the page and the navigation that started it,
     * so this anchoring matters more here than for any other callback.
     *
     * <p>Delivery is per-platform: macOS adopts {@code WKDownloadDelegate}
     * and answers {@code WKNavigationResponsePolicyDownload}; Linux
     * connects WebKitGTK's {@code download-started} on the web context and
     * then {@code decide-destination} / {@code received-data} /
     * {@code finished} / {@code failed} on the download; Windows registers
     * {@code ICoreWebView2_4::add_DownloadStarting} and the operation's
     * {@code add_BytesReceivedChanged} / {@code add_StateChanged}.
     *
     * <p>{@code onDownloadRequested} is answered synchronously — the
     * native engine's thread is blocked awaiting the destination — while
     * {@code onDownloadProgress} and {@code onDownloadCompleted} are
     * fire-and-forget.  Application code should install a
     * {@link WebViewDownloadHandler} via
     * {@link ca.weblite.webview.swing.WebViewComponent#setDownloadHandler}
     * rather than calling this directly.
     */
    public OffscreenWebView setDownloadCallback(WebViewDownloadCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        WebViewNative.webview_offscreen_set_download_callback(peer, cb);
        return this;
    }

    /**
     * Override the WebView's User-Agent (changes the HTTP {@code User-Agent}
     * header).  {@code null} or empty restores the engine default.  Takes
     * effect on the next navigation.  Linux only; a native-side no-op where
     * the offscreen engine is a stub.
     *
     * @return {@code this} for chaining
     */
    public OffscreenWebView setUserAgent(String ua) {
        checkAlive();
        WebViewNative.webview_offscreen_set_user_agent(peer, ua);
        return this;
    }

    /**
     * Install a per-destination User-Agent resolver: a function from the URL a
     * navigation is about to load to the User-Agent to present for it.  A
     * {@code null} or blank return falls through to the static
     * {@link #setUserAgent(String)} value.
     *
     * <p>Only the engine-driven pop-up path upcalls this natively (a pop-up
     * child's UA is keyed on the child's own target URL); navigations Java
     * drives are resolved on the Java side before {@code navigate}.  The
     * upcall runs on the engine UI thread, so the resolver must be fast and
     * must not block; one that throws is treated as a {@code null} return.
     *
     * @param resolver the resolver, or {@code null} to clear it
     * @return {@code this} for chaining
     */
    public OffscreenWebView setUserAgentResolver(java.util.function.Function<String, String> resolver) {
        checkAlive();
        if (resolver != null) {
            heap.add(resolver);
        }
        WebViewNative.webview_offscreen_set_user_agent_resolver(peer, resolver);
        return this;
    }

    /**
     * Purge the offscreen engine's HTTP resource cache (disk + memory),
     * keeping cookies and other site data.  Runs on the engine UI thread;
     * trigger a navigation afterwards to refetch from the network.
     *
     * @return {@code this} for chaining
     */
    public OffscreenWebView clearCache() {
        checkAlive();
        WebViewNative.webview_offscreen_clear_cache(peer);
        return this;
    }

    /**
     * Read all cookies applicable to {@code url}, including HttpOnly cookies.
     * The result is formatted as an HTTP {@code Cookie} request header and its
     * completion is delivered on the Swing event-dispatch thread.
     */
    public CompletableFuture<String> getCookies(String url) {
        checkAlive();
        if (url == null) throw new NullPointerException("url");
        final CompletableFuture<String> future = new CompletableFuture<String>();
        try {
            WebViewNative.webview_offscreen_get_cookies(peer, url,
                new WebViewCookieCallback() {
                    @Override
                    public void completed(final String cookieHeader,
                                          final String error) {
                        javax.swing.SwingUtilities.invokeLater(new Runnable() {
                            @Override public void run() {
                                if (error != null && !error.isEmpty()) {
                                    future.completeExceptionally(
                                        new IllegalStateException(error));
                                } else {
                                    future.complete(cookieHeader == null
                                        ? "" : cookieHeader);
                                }
                            }
                        });
                    }
                });
        } catch (UnsatisfiedLinkError ule) {
            // Native library predates getCookies.
            future.completeExceptionally(new UnsupportedOperationException(
                "The loaded native library does not support getCookies"));
        }
        return future;
    }

    /**
     * Print the page this WebView shows to a PDF file, with no dialog
     * (Canvas 29).  The future completes with {@code out} when the file is
     * written, or exceptionally with an {@link java.io.IOException} naming
     * the reason.  It completes on the engine UI thread: chain further work
     * with the {@code …Async} variants.
     *
     * @param out     the PDF file to write; its folder must exist
     * @param options page size, margins and backgrounds; {@code null} means
     *                {@link PdfOptions#letter()}
     */
    public CompletableFuture<java.io.File> printToPdf(java.io.File out,
                                                      PdfOptions options) {
        checkAlive();
        final PdfOptions o = options == null ? PdfOptions.letter() : options;
        String reason = PdfPrinting.precheck(out, o);
        if (reason != null) {
            return PdfPrinting.failed(reason);
        }
        final PdfPrinting.Request request = PdfPrinting.request(out,
                new java.util.concurrent.Executor() {
                    @Override
                    public void execute(Runnable r) {
                        r.run();
                    }
                });
        // Anchor the callback until it fires (Canvas 29 D1).
        final WebViewPdfCallback anchored = new WebViewPdfCallback() {
            @Override
            public void onPdfFinished(boolean ok, String error) {
                heap.remove(this);
                request.callback.onPdfFinished(ok, error);
            }
        };
        heap.add(anchored);
        final String path = out.getAbsolutePath();
        pdfQueue.submit(cb -> {
            long p = peer;
            if (p == 0L) {
                cb.onPdfFinished(false, PdfPrinting.CLOSED);
                return;
            }
            WebViewNative.webview_offscreen_print_to_pdf(p, path,
                    o.getPageWidth(), o.getPageHeight(), o.getMarginTop(),
                    o.getMarginRight(), o.getMarginBottom(), o.getMarginLeft(),
                    o.isPrintBackgrounds(), cb);
        }, anchored);
        return request.future;
    }

    /**
     * Show the engine's own print dialog for the page this WebView shows
     * (Canvas 38 D2).  The future completes with how the dialog ended, or
     * exceptionally with an {@link java.io.IOException} naming the reason
     * (Canvas 38 D1).  It completes on the engine thread: chain further work
     * with the {@code …Async} variants.
     */
    public CompletableFuture<PrintOutcome> showPrintDialog() {
        checkAlive();
        if (!PrintDialogs.isAvailable()) {
            return PrintDialogs.failed(PrintDialogs.NOT_AVAILABLE);
        }
        long p = peer;
        if (p == 0L) {
            return PrintDialogs.failed(PrintDialogs.NOT_ATTACHED);
        }
        final PrintDialogs.Request request = PrintDialogs.request(
                new java.util.concurrent.Executor() {
                    @Override
                    public void execute(Runnable r) {
                        r.run();
                    }
                });
        // Anchor the callback until it fires, as Canvas 29 D1 does.
        final WebViewPrintCallback anchored = new WebViewPrintCallback() {
            @Override
            public void onPrintFinished(int outcome, String error) {
                heap.remove(this);
                request.callback.onPrintFinished(outcome, error);
            }
        };
        heap.add(anchored);
        try {
            WebViewNative.webview_offscreen_print_dialog(p, anchored);
        } catch (UnsatisfiedLinkError ule) {
            anchored.onPrintFinished(-1, PrintDialogs.NOT_AVAILABLE);
        }
        return request.future;
    }

    /**
     * Register the callback the engine calls when the page runs
     * {@code window.print()} (Canvas 38 D6).  Anchors {@code cb} in
     * {@link #heap} while the native side holds a global ref.  An older
     * native library without the feature leaves {@code window.print()} to
     * the engine.
     *
     * @return {@code this} for chaining
     */
    public OffscreenWebView setPrintRequestCallback(WebViewPrintRequestCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        try {
            WebViewNative.webview_offscreen_set_print_request_callback(peer, cb);
        } catch (UnsatisfiedLinkError ule) {
            // Native library predates Canvas 38.
        }
        return this;
    }

    /** Release native resources. */
    public void dispose() {
        if (peer != 0L) {
            long p = peer;
            // Drain pending evalAsync futures FIRST so callers waiting
            // on .get() wake up with IllegalStateException rather than
            // hanging forever, and the dispatcher's disposed flag flips
            // so subsequent evalAsync calls return an already-failed
            // future without touching the engine.  Runs before the
            // heap clear / native destroy so the resolver-binding
            // callback (anchored in heap) is still reachable if a late
            // JS-side callback fires during the destroy sequence — but
            // the drain ensures such a late callback finds an empty
            // pending map and silently drops.
            evalDispatcher.disposeAllPending();
            functionDispatcher.disposeAll();
            pdfQueue.failWaiting(PdfPrinting.CLOSED);
            peer = 0L;
            WebViewNative.webview_offscreen_destroy(p);
            heap.clear();
            bindings.clear();
        }
    }

    // ------------------------------------------------------------------
    // Canvas 37: content rule lists (Linux offscreen engine)
    // ------------------------------------------------------------------

    /**
     * Apply a compiled content rule list (Canvas 37 D5).  Runs on the GTK
     * thread in FIFO order, so a list added before {@link #navigate} governs
     * the first request.  An older native library leaves the view unfiltered.
     *
     * @return {@code this} for chaining
     */
    public OffscreenWebView addContentRuleList(WebViewContentRuleList list) {
        checkAlive();
        try {
            WebViewNative.webview_offscreen_add_content_rule_list(peer,
                list.storeDirectory().getAbsolutePath(), list.identifier());
        } catch (UnsatisfiedLinkError ule) {
            // Native library predates Canvas 37.
        }
        return this;
    }

    /** Remove an applied content rule list by identifier (Canvas 37 D5). */
    public OffscreenWebView removeContentRuleList(WebViewContentRuleList list) {
        checkAlive();
        try {
            WebViewNative.webview_offscreen_remove_content_rule_list(peer,
                list.storeDirectory().getAbsolutePath(), list.identifier());
        } catch (UnsatisfiedLinkError ule) {
            // Native library predates Canvas 37.
        }
        return this;
    }

    /** Remove every applied content rule list (Canvas 37 D5). */
    public OffscreenWebView removeAllContentRuleLists() {
        checkAlive();
        try {
            WebViewNative.webview_offscreen_remove_all_content_rule_lists(peer);
        } catch (UnsatisfiedLinkError ule) {
            // Native library predates Canvas 37.
        }
        return this;
    }

    private void checkAlive() {
        if (peer == 0L) {
            throw new IllegalStateException(
                "OffscreenWebView has been disposed.");
        }
    }
}
