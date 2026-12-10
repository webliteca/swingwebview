/*
 * MIT License
 *
 * Copyright (c) 2019 Steve Hannah
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction.
 */
package ca.weblite.webview;

import java.awt.Component;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import javax.swing.SwingUtilities;

/**
 * Low-level wrapper around an embedded WebView native peer.
 *
 * <p>Unlike {@link WebView}, this class does not create or own a top-level
 * window and does not run its own event loop.  Instead, it attaches a native
 * web view as a child of an existing native window owned by another toolkit
 * (typically Swing/AWT via JAWT), and relies on the host's event loop for
 * input dispatch and rendering.
 *
 * <p>Most callers should not use this class directly; use the Swing components
 * in the {@code ca.weblite.webview.swing} package instead.
 *
 * <p><b>Attach lifecycle.</b> The Java factory {@link #attach(Component,
 * boolean)} is synchronous on every platform — it returns a non-null
 * {@code EmbeddedWebView} immediately. On macOS the underlying AppKit-side
 * setup (WKWebView allocation, host-NSView discovery, {@code addSubview:},
 * configuration) runs asynchronously on the AppKit main thread; the
 * returned instance is briefly in {@link AttachState#PENDING} state and
 * transitions to {@link AttachState#ATTACHED} or {@link AttachState#FAILED}
 * once the AppKit-side phase resolves. Callers that need an explicit
 * signal may register a {@link WebViewAttachListener} via
 * {@link #addOnAttachComplete}; pre-attach method calls
 * ({@link #setBounds}, {@link #setVisible}, {@link #navigate},
 * {@link #addOnBeforeLoad}, {@link #eval}, {@link #addJavascriptCallback},
 * etc.) are safe on a {@code PENDING} engine — the macOS dispatch queue
 * preserves FIFO order, so they replay in registration order after the
 * AppKit-side setup completes. On Windows and Linux the engine is in
 * {@link AttachState#ATTACHED} state by the time the factory returns.
 */
public class EmbeddedWebView {

    private long peer;
    private final List<Object> heap = new ArrayList<Object>();

    /** One print at a time on this engine (Canvas 29 D12). */
    private final PdfPrinting.Queue pdfQueue = new PdfPrinting.Queue();
    private final Map<String, WebView.JavascriptCallback> bindings =
            new HashMap<String, WebView.JavascriptCallback>();

    /**
     * Per-engine fan-out hub for {@link #evalAsync(String)}.  Holds the
     * in-flight {@code requestId -> CompletableFuture<String>} map and
     * the dispose drain.  Constructed with {@code marshalToEdt = true}
     * so future continuations land on the Swing EDT, matching the
     * existing {@code ConsoleListener} / {@code WebViewMouseListener}
     * contracts on {@code WebViewComponent}.  Its {@code EvalSink}
     * issues {@code webview_embed_eval} when {@code peer != 0}; the
     * sink-level guard is belt-and-suspenders against a destroy that
     * races a dispatch.
     */
    private final EvalDispatcher evalDispatcher;

    /**
     * Per-engine hub for {@link #addJavascriptFunction} — value-returning
     * JS&rarr;Java functions.  Its {@code FunctionSink} issues
     * {@code webview_embed_eval} / {@code webview_embed_init} when
     * {@code peer != 0}; the sink-level guard is belt-and-suspenders
     * against a destroy that races a dispatch.
     */
    private final FunctionDispatcher functionDispatcher;

    /**
     * Attach lifecycle state.  Reads and writes are confined to the
     * Swing EDT.  Initialised to {@link AttachState#PENDING}; the
     * native attach-completion callback drives the transition to
     * {@link AttachState#ATTACHED} or {@link AttachState#FAILED} via
     * {@link AttachCallback#onResolved}, which marshals onto the EDT
     * before flipping the field.
     */
    private AttachState attachState = AttachState.PENDING;

    /**
     * Failure cause set on the {@code PENDING → FAILED} transition.
     * EDT-only; null in {@code PENDING} and {@code ATTACHED} states.
     */
    private Throwable attachFailure;

    /**
     * Listeners registered via {@link #addOnAttachComplete} while the
     * engine is in {@link AttachState#PENDING}.  Fired in registration
     * order on the EDT once the attach resolves and then cleared.
     * EDT-only.
     */
    private final List<WebViewAttachListener> attachListeners =
            new ArrayList<WebViewAttachListener>();

    /**
     * Native-callable bridge object that receives the attach-completion
     * notification from the native side.  Held in {@link #heap} so the
     * JNI global ref the native side stores stays reachable from Java
     * until the engine is destroyed.
     */
    private final AttachCallback attachCallback = new AttachCallback();

    private EmbeddedWebView(long peer) {
        this.peer = peer;
        this.evalDispatcher = new EvalDispatcher(new EvalDispatcher.EvalSink() {
            @Override
            public void eval(String js) {
                long p = EmbeddedWebView.this.peer;
                if (p != 0L) {
                    WebViewNative.webview_embed_eval(p, js);
                }
            }
        }, true, "EmbeddedWebView");
        this.functionDispatcher = new FunctionDispatcher(
            new FunctionDispatcher.FunctionSink() {
                @Override
                public void eval(String js) {
                    long p = EmbeddedWebView.this.peer;
                    if (p != 0L) {
                        WebViewNative.webview_embed_eval(p, js);
                    }
                }
                @Override
                public void addOnBeforeLoad(String js) {
                    long p = EmbeddedWebView.this.peer;
                    if (p != 0L) {
                        WebViewNative.webview_embed_init(p, js);
                    }
                }
            }, "EmbeddedWebView");
        // Anchor the attach callback against GC for as long as the engine
        // is alive; the native side holds a JNI global ref but releasing
        // it via the destroy lambda is the only mechanism that drops the
        // anchor on the native side.  Java-side anchor matches every other
        // callback registered through this class.
        heap.add(attachCallback);
    }

    /**
     * Attach a WebView to the displayable parent Component.  The Component
     * must be heavyweight and already displayable (i.e. {@code addNotify()}
     * has been called).
     *
     * <p>On macOS the returned {@code EmbeddedWebView} is briefly in
     * {@link AttachState#PENDING} state while the AppKit-side setup runs
     * asynchronously on the AppKit main thread; on Windows and Linux it
     * is in {@link AttachState#ATTACHED} state by the time the call
     * returns.  In both cases the engine is safe to operate on
     * immediately — pre-attach calls buffer through the platform's
     * native dispatch queue and replay in registration order.  Callers
     * that need an explicit signal may register a
     * {@link WebViewAttachListener} via {@link #addOnAttachComplete}.
     *
     * @param parent a heavyweight, displayable AWT Component to attach to.
     * @param debug enables developer tools on supported platforms.
     */
    public static EmbeddedWebView attach(Component parent, boolean debug) {
        return attach(parent, debug, false);
    }

    /**
     * {@link #attach(Component, boolean)}, optionally with an ephemeral
     * (private, in-memory) browser data store of its own (Canvas 39 D3).
     * An ordinary attach goes through the original native entry point, so a
     * native built before Canvas 39 keeps working for it.
     *
     * @param ephemeral whether the engine gets its own throwaway data store
     */
    public static EmbeddedWebView attach(Component parent, boolean debug, boolean ephemeral) {
        if (parent == null) {
            throw new IllegalArgumentException("parent must not be null");
        }
        if (!parent.isDisplayable()) {
            throw new IllegalStateException(
                "parent is not displayable; addNotify() has not been called.");
        }
        // Canvas 30 D1: the first engine freezes the custom-scheme registry
        // and installs any schemes before the engine that must see them exists.
        WebViewSchemes.freezeForEngine();
        long p = ephemeral
            ? WebViewNative.webview_embed_create_ex(parent, debug ? 1 : 0,
                    EphemeralData.flags(true))
            : WebViewNative.webview_embed_create(parent, debug ? 1 : 0);
        if (p == 0L) {
            throw new IllegalStateException(
                "Native webview_embed_create returned 0; could not obtain a " +
                "native window handle or initialize the embedded WebView.");
        }
        return wrapAndBind(p);
    }

    /**
     * Adopt a browser-initiated popup child that the engine retained (not
     * shown) after a {@link ca.weblite.webview.PopupDisposition#ADOPT}
     * decision, reparenting it into {@code parent}'s realized native surface.
     * Parallels {@link #attach}, but instead of creating a fresh engine it
     * reuses the existing opener-linked child identified by {@code popupId} —
     * preserving that child's in-flight request (POST verb and body) and
     * {@code window.opener} linkage.  The same eval / function / attach
     * bridges as {@code attach} are installed on the adopted engine.
     *
     * @param parent  a displayable heavyweight AWT component (as {@code attach})
     * @param popupId the engine-assigned handle from
     *                {@link ca.weblite.webview.WebViewPopupHandler#popupAdoptable}
     * @param debug   enable developer tools where supported
     * @return the wrapper for the adopted engine
     * @throws IllegalStateException if {@code popupId} is unknown, already
     *         adopted, expired, or adoption is unsupported on this platform
     *         (the native adopt returned 0)
     */
    public static EmbeddedWebView adopt(Component parent, long popupId,
                                        boolean debug) {
        if (parent == null) {
            throw new IllegalArgumentException("parent must not be null");
        }
        if (!parent.isDisplayable()) {
            throw new IllegalStateException(
                "parent is not displayable; addNotify() has not been called.");
        }
        long p = WebViewNative.webview_embed_adopt_popup(
            parent, popupId, debug ? 1 : 0);
        if (p == 0L) {
            throw new IllegalStateException(
                "Native webview_embed_adopt_popup returned 0 for popupId "
                + popupId + "; the retained popup is unknown, already "
                + "adopted, expired, or adoption is unsupported on this "
                + "platform.");
        }
        return wrapAndBind(p);
    }

    /**
     * Discard a retained-but-unadopted popup child (the ADOPT reclaim path).
     * A no-op for an unknown {@code popupId}.  Used by the owning component's
     * reclaim sink; does not affect this engine's own page.
     *
     * @return {@code this} for chaining
     */
    public EmbeddedWebView discardRetainedPopup(long popupId) {
        checkAlive();
        WebViewNative.webview_embed_discard_popup(peer, popupId);
        return this;
    }

    /**
     * Wrap a freshly-obtained native embed peer (from
     * {@code webview_embed_create} or {@code webview_embed_adopt_popup}) and
     * install the attach / eval / function bridges.  Shared by {@link #attach}
     * and {@link #adopt}.
     */
    private static EmbeddedWebView wrapAndBind(long p) {
        final EmbeddedWebView ewv = new EmbeddedWebView(p);
        // Register the attach-completion callback BEFORE installing the
        // eval bridge or returning.  The native side either fires the
        // callback immediately (Windows/Linux, where attach is
        // synchronous) or stores it for later (macOS, where the AppKit-
        // side epilogue is still in flight).  Both paths marshal the
        // ATTACHED / FAILED transition onto the Swing EDT.
        WebViewNative.webview_embed_set_attach_callback(p, ewv.attachCallback);
        // Install the evalAsync bridge BEFORE returning so the SHIM_JS is
        // in place at document-start for every subsequent navigation, and
        // the __webview_eval_result__ resolver binding is ready before
        // the heavyweight component's createPeer starts replaying user
        // config.  Goes directly through WebViewNative (not through
        // EmbeddedWebView.addJavascriptCallback) so callers can't reroute
        // the binding by registering a colliding name through the
        // public API.
        WebViewNative.webview_embed_init(p, EvalDispatcher.SHIM_JS);
        WebViewNativeCallback evalCb = new WebViewNativeCallback() {
            @Override
            public void invoke(String arg, long wv) {
                ewv.evalDispatcher.dispatch(arg);
            }
        };
        ewv.heap.add(evalCb);
        WebViewNative.webview_embed_bind(p, EvalDispatcher.CHANNEL_NAME, evalCb, p);
        // Install the addJavascriptFunction bridge the same way: SHIM_JS at
        // document-start and the reserved inbound binding that routes page
        // calls into the FunctionDispatcher.  Anchored in heap so the JNI
        // global ref stays reachable.
        WebViewNative.webview_embed_init(p, FunctionDispatcher.SHIM_JS);
        WebViewNativeCallback fnCb = new WebViewNativeCallback() {
            @Override
            public void invoke(String arg, long wv) {
                ewv.functionDispatcher.dispatch(arg);
            }
        };
        ewv.heap.add(fnCb);
        WebViewNative.webview_embed_bind(p, FunctionDispatcher.INBOUND_CHANNEL, fnCb, p);
        return ewv;
    }

    /**
     * @return the native pointer used by the underlying webview implementation.
     *         Returns 0 if this wrapper has already been disposed.
     */
    public long peer() {
        return peer;
    }

    /**
     * Position and size the embedded WebView within its parent.
     */
    public EmbeddedWebView setBounds(int x, int y, int width, int height) {
        checkAlive();
        WebViewNative.webview_embed_set_bounds(peer, x, y, width, height);
        return this;
    }

    /**
     * Show or hide the embedded WebView without destroying the engine.
     * Used to track Swing visibility changes (e.g. when the WebView is
     * inside a JTabbedPane and a different tab is selected).
     */
    public EmbeddedWebView setVisible(boolean visible) {
        checkAlive();
        WebViewNative.webview_embed_set_visible(peer, visible ? 1 : 0);
        return this;
    }

    /**
     * Hand text-input / keyboard focus to the embedded WebView.  When
     * the WebView is hosted inside a Swing heavyweight component the
     * AWT side keeps system keyboard focus until told otherwise, so
     * typing in fields (form inputs, address bars, contenteditable
     * regions) won't reach the embedded engine unless this is called.
     * The Swing wrapper auto-calls this on mouse press and on AWT
     * focus-gained events.
     */
    public EmbeddedWebView requestFocus() {
        checkAlive();
        WebViewNative.webview_embed_request_focus(peer);
        return this;
    }

    /**
     * Navigate the WebView to the given URL.
     */
    public EmbeddedWebView navigate(String url) {
        checkAlive();
        WebViewNative.webview_embed_navigate(peer, url);
        return this;
    }

    /**
     * Add a script to be evaluated each time a new document is created.
     */
    public EmbeddedWebView addOnBeforeLoad(String js) {
        checkAlive();
        WebViewNative.webview_embed_init(peer, js);
        return this;
    }

    /**
     * Evaluate javascript in the current document.
     */
    public EmbeddedWebView eval(String js) {
        checkAlive();
        WebViewNative.webview_embed_eval(peer, js);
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
     * {@code IllegalStateException("EmbeddedWebView has been disposed.")}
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
                new IllegalStateException("EmbeddedWebView has been disposed."));
            return f;
        }
        return evalDispatcher.evalAsync(js);
    }

    /**
     * Bind a Java callback under {@code window.<name>} in the embedded page.
     */
    public EmbeddedWebView addJavascriptCallback(final String name,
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
        WebViewNative.webview_embed_bind(peer, name, fn, peer);
        return this;
    }

    /**
     * Register a synchronous Java-backed JavaScript function under
     * {@code window.<name>}.  See {@link JavascriptFunction}.  The handler
     * runs on a background thread; the page calls
     * {@code await window.<name>(arg)}.
     */
    public EmbeddedWebView addJavascriptFunction(String name, JavascriptFunction fn) {
        checkAlive();
        functionDispatcher.registerSync(name, fn);
        return this;
    }

    /**
     * Register an asynchronous Java-backed JavaScript function under
     * {@code window.<name>}.  See {@link AsyncJavascriptFunction}.
     */
    public EmbeddedWebView addJavascriptFunction(String name, AsyncJavascriptFunction fn) {
        checkAlive();
        functionDispatcher.registerAsync(name, fn);
        return this;
    }

    /**
     * Dispatch a Runnable onto the WebView's native UI thread.
     */
    public EmbeddedWebView dispatch(final Runnable r) {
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
        WebViewNative.webview_embed_dispatch(peer, wrapper);
        return this;
    }

    /**
     * Pump one iteration of the platform UI loop.  On platforms where the
     * host (Swing/AWT) loop already drives the WebView's events, this is a
     * no-op.  See {@link WebViewNative#webview_embed_pump} for details.
     *
     * @param waitForEvent if true, blocks until at least one event has been
     *                     processed.
     * @return non-zero if events were processed.
     */
    public int pumpEvents(boolean waitForEvent) {
        checkAlive();
        return WebViewNative.webview_embed_pump(peer, waitForEvent ? 1 : 0);
    }

    /**
     * Open the platform's native DevTools / Web Inspector in a separate OS
     * window.  Returns {@code true} if an inspector window was actually
     * opened (or focused-existing), {@code false} otherwise.  See
     * {@link WebViewNative#webview_embed_open_devtools} for the per-platform
     * semantics.
     */
    public boolean openDevTools() {
        checkAlive();
        return WebViewNative.webview_embed_open_devtools(peer) == 1;
    }

    /**
     * Execute a platform editing command (Cut / Copy / Paste / Select-All)
     * against the embedded WebView's current focused element.  The native
     * call marshals to the correct UI thread (AppKit main / GTK main /
     * WebView2 worker) on its own, so this is safe to invoke from the EDT
     * without blocking.
     *
     * @param cmd the editing command to perform; must not be null.
     */
    public EmbeddedWebView executeEditingCommand(EditingCommand cmd) {
        if (cmd == null) {
            throw new NullPointerException("cmd");
        }
        checkAlive();
        WebViewNative.webview_embed_execute_editing_command(peer, cmd.getNativeId());
        return this;
    }

    /**
     * @return {@code true} if the native WebView (or one of its inner views) is
     * the current first responder of its window.  macOS-specific; Linux /
     * Windows always return {@code false}.  Returns {@code false} after dispose
     * without throwing.
     */
    public boolean isNativeFirstResponder() {
        if (peer == 0L) return false;
        return WebViewNative.webview_embed_is_native_first_responder(peer) == 1;
    }

    /**
     * Register (or clear, by passing {@code null}) a callback invoked when the
     * native WebView becomes / resigns first responder.  The callback runs on
     * a native thread; implementations must marshal to the EDT before touching
     * Swing state.
     */
    public EmbeddedWebView setFocusCallback(WebViewFocusCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        WebViewNative.webview_embed_set_focus_callback(peer, cb);
        return this;
    }

    /**
     * Register (or clear, by passing {@code null}) a callback invoked once per
     * native mouse-button press inside the embedded WebView's surface.  Used
     * by the heavyweight component to dismiss any open Swing popup when the
     * user clicks into the WebView -- the native peer takes clicks directly
     * from the OS so AWT's {@code BasicPopupMenuUI.MouseGrabber} listener
     * never fires for them.  Fires for left / right / middle buttons.  The
     * callback runs on a native thread; implementations must marshal to the
     * EDT before touching Swing state.
     */
    public EmbeddedWebView setClickCallback(WebViewClickCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        WebViewNative.webview_embed_set_click_callback(peer, cb);
        return this;
    }

    /**
     * Register (or clear, by passing {@code null}) a callback invoked
     * for each JS-initiated UI dialog ({@code alert} / {@code confirm}
     * / {@code prompt}) or {@code <input type="file">} click inside the
     * embedded WebView.  Unlike {@link #setFocusCallback} /
     * {@link #setClickCallback}, dialog callbacks RETURN VALUES to the
     * engine synchronously: the native UI thread is suspended while
     * waiting for the answer.  Implementations MUST marshal to the
     * EDT (the library-provided implementation routes through
     * {@link DialogDispatcher} which uses
     * {@code SwingUtilities.invokeAndWait}).
     *
     * <p>Anchoring the callback in {@code heap} is required so the JVM
     * does not garbage-collect the lambda while the native side holds
     * a global ref.
     *
     * <p>Per-platform delivery:
     * <ul>
     *   <li><b>macOS</b>: {@code WKUIDelegate} selectors on the
     *       {@code WKWebView} — wired in STORY-004-001 (this story).</li>
     *   <li><b>Linux heavyweight</b>: {@code script-dialog} and
     *       {@code run-file-chooser} signals on {@code WebKitWebView} —
     *       wired in STORY-004-002.</li>
     *   <li><b>Windows</b>: {@code ICoreWebView2::add_ScriptDialogOpening}
     *       event handler — wired in STORY-004-003 (file picker remains
     *       OS-native; {@code <input type="file">} is not interceptable
     *       in WebView2).</li>
     * </ul>
     */
    public EmbeddedWebView setDialogCallback(WebViewDialogCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        WebViewNative.webview_embed_set_dialog_callback(peer, cb);
        return this;
    }

    /**
     * Register the password-manager callback invoked when the embedded
     * page's injected detection/fill script reports a login submission or
     * requests autofill.  Anchored in {@link #heap} so the JVM does not
     * collect it while the native side holds a global ref, mirroring
     * {@link #setDialogCallback}.  {@code cb == null} clears the
     * registration.  On macOS the native side is a dedicated
     * {@code __webview_pw__} script-message handler (Canvas 26); Linux and
     * Windows wire theirs in the follow-up canvases.
     */
    public EmbeddedWebView setPasswordCallback(WebViewPasswordCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        WebViewNative.webview_embed_set_password_callback(peer, cb);
        return this;
    }

    /**
     * Register the popup callback for browser-initiated popups
     * ({@code window.open}, {@code target="_blank"}).  Anchors {@code cb} in
     * {@link #heap} so the JVM does not collect the adapter while the native
     * side holds a global ref.  Delivery is per-platform: macOS installs a
     * {@code WKUIDelegate createWebViewWithConfiguration:} +
     * {@code webViewDidClose:} pair; Linux connects the WebKitGTK
     * {@code create} / {@code ready-to-show} / {@code close} signals; Windows
     * registers {@code ICoreWebView2::add_NewWindowRequested} and the child's
     * {@code add_WindowCloseRequested}.  When allowed, the native engine
     * opens and owns the popup window (linked to the opener).
     *
     * @return {@code this} for chaining
     */
    public EmbeddedWebView setPopupCallback(WebViewPopupCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        WebViewNative.webview_embed_set_popup_callback(peer, cb);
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
    public EmbeddedWebView setContextMenuCallback(WebViewContextMenuCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        try {
            WebViewNative.webview_embed_set_context_menu_callback(peer, cb);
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
    public EmbeddedWebView setNavigationCallback(WebViewNavigationCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        try {
            WebViewNative.webview_embed_set_navigation_callback(peer, cb);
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
    public EmbeddedWebView setPermissionCallback(WebViewPermissionCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        try {
            WebViewNative.webview_embed_set_permission_callback(peer, cb);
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
    public EmbeddedWebView setDownloadCallback(WebViewDownloadCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        WebViewNative.webview_embed_set_download_callback(peer, cb);
        return this;
    }

    /**
     * Override the WebView's User-Agent (changes the HTTP {@code User-Agent}
     * header).  {@code null} or empty restores the engine default.  Takes
     * effect on the next navigation.
     *
     * @return {@code this} for chaining
     */
    public EmbeddedWebView setUserAgent(String ua) {
        checkAlive();
        WebViewNative.webview_embed_set_user_agent(peer, ua);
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
    public EmbeddedWebView setUserAgentResolver(java.util.function.Function<String, String> resolver) {
        checkAlive();
        if (resolver != null) {
            // Anchored so the JNI global ref never outlives a collectable
            // Java object (mirrors setDownloadCallback).
            heap.add(resolver);
        }
        WebViewNative.webview_embed_set_user_agent_resolver(peer, resolver);
        return this;
    }

    /**
     * Purge the engine's HTTP resource cache (disk + memory), keeping cookies
     * and other site data so an active login survives.  The purge runs on the
     * engine UI thread; trigger a navigation afterwards to refetch from the
     * network.
     *
     * @return {@code this} for chaining
     */
    public EmbeddedWebView clearCache() {
        checkAlive();
        WebViewNative.webview_embed_clear_cache(peer);
        return this;
    }

    /**
     * Read all cookies applicable to {@code url} from the native browser cookie
     * store, including cookies marked {@code HttpOnly}. The returned string is
     * formatted for use as an HTTP {@code Cookie} request header.
     *
     * <p>Completion is delivered on the Swing event-dispatch thread.
     */
    public CompletableFuture<String> getCookies(String url) {
        checkAlive();
        if (url == null) throw new NullPointerException("url");
        final CompletableFuture<String> future = new CompletableFuture<String>();
        try {
            WebViewNative.webview_embed_get_cookies(peer, url,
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
            WebViewNative.webview_embed_print_to_pdf(p, path,
                    o.getPageWidth(), o.getPageHeight(), o.getMarginTop(),
                    o.getMarginRight(), o.getMarginBottom(), o.getMarginLeft(),
                    o.isPrintBackgrounds(), cb);
        }, anchored);
        return request.future;
    }

    /**
     * A picture of this WebView's visible area, drawn by the engine — never a
     * screen capture, so it asks for no permission and works for a view
     * clipped out of sight in its window (Canvas 40 D4, D5, D6).  The future
     * completes with the image, or exceptionally with an
     * {@link java.io.IOException} naming the reason.  It completes on the
     * engine UI thread or a helper thread: chain further work with the
     * {@code …Async} variants.
     */
    public CompletableFuture<java.awt.image.BufferedImage> takeSnapshot() {
        checkAlive();
        if (!Snapshots.isAvailable()) {
            return Snapshots.failed(Snapshots.NOT_AVAILABLE);
        }
        final Snapshots.Request request = Snapshots.request(
                new java.util.concurrent.Executor() {
                    @Override
                    public void execute(Runnable r) {
                        r.run();
                    }
                });
        // Anchor the callback until it fires (Canvas 40 D2).
        final WebViewSnapshotCallback anchored = new WebViewSnapshotCallback() {
            @Override
            public void onSnapshotFinished(byte[] png, String error) {
                heap.remove(this);
                request.callback.onSnapshotFinished(png, error);
            }
        };
        heap.add(anchored);
        long p = peer;
        if (p == 0L) {
            anchored.onSnapshotFinished(null, Snapshots.CLOSED);
        } else {
            WebViewNative.webview_embed_take_snapshot(p, anchored);
        }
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
            WebViewNative.webview_embed_print_dialog(p, anchored);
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
    public EmbeddedWebView setPrintRequestCallback(WebViewPrintRequestCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        try {
            WebViewNative.webview_embed_set_print_request_callback(peer, cb);
        } catch (UnsatisfiedLinkError ule) {
            // Native library predates Canvas 38.
        }
        return this;
    }

    /**
     * Windows-only: force Win32 keyboard focus back to the AWT-owned parent
     * HWND, so subsequent keystrokes route to AWT instead of the WebView2
     * child HWND.  Used by the Java-side global focus-owner listener when
     * AWT moves its focus owner to a Swing component outside the WebView.
     * macOS / Linux: no-op.
     */
    public EmbeddedWebView releaseNativeFocus() {
        checkAlive();
        WebViewNative.webview_embed_release_native_focus(peer);
        return this;
    }

    /**
     * Read the current attach lifecycle state.  EDT-only.
     *
     * @return one of {@link AttachState#PENDING}, {@link AttachState#ATTACHED},
     *         or {@link AttachState#FAILED}.
     */
    public AttachState getAttachState() {
        return attachState;
    }

    /**
     * Register a {@link WebViewAttachListener} to be notified when the
     * native peer's attach resolves.  May be called at any point during
     * the engine's lifetime — including after attach has already
     * resolved, in which case the appropriate callback fires on the
     * next EDT tick.  Callbacks never fire inline on the calling
     * thread, even when attach is already resolved.
     *
     * <p>Multiple listeners are supported; they fire in registration
     * order on the EDT.  Listener-thrown exceptions propagate to AWT's
     * uncaught-exception handler.
     *
     * @param listener the listener to register; must not be null.
     * @return {@code this} for chaining.
     */
    public EmbeddedWebView addOnAttachComplete(WebViewAttachListener listener) {
        if (listener == null) {
            throw new NullPointerException("listener");
        }
        if (attachState == AttachState.PENDING) {
            attachListeners.add(listener);
        } else {
            // Already resolved — schedule the callback on the next EDT
            // tick so the call does not fire inline on the registering
            // thread.  Capture state at registration time in case a
            // subsequent transition somehow occurred (defence in depth;
            // ATTACHED and FAILED are terminal in normal operation).
            final WebViewAttachListener captured = listener;
            final boolean attachedNow = (attachState == AttachState.ATTACHED);
            final Throwable cause = attachFailure;
            SwingUtilities.invokeLater(new Runnable() {
                @Override
                public void run() {
                    if (attachedNow) {
                        captured.onAttached(EmbeddedWebView.this);
                    } else {
                        captured.onAttachFailed(EmbeddedWebView.this, cause);
                    }
                }
            });
        }
        return this;
    }

    /**
     * EDT-only.  Flip the attach state and fire every registered
     * listener.  Called from {@link AttachCallback#onResolved} after
     * the native side has notified Java that the AppKit-side setup
     * has resolved.
     */
    private void resolveAttachOnEdt(boolean ok, String failureMessage) {
        if (attachState != AttachState.PENDING) {
            // Idempotent: native side should only fire once, but be
            // defensive against a stray re-fire.
            return;
        }
        if (ok) {
            attachState = AttachState.ATTACHED;
            attachFailure = null;
        } else {
            attachState = AttachState.FAILED;
            attachFailure = new IllegalStateException(
                failureMessage != null ? failureMessage
                    : "EmbeddedWebView attach failed");
        }
        // Snapshot then clear so any callback that itself calls
        // addOnAttachComplete (which would now hit the resolved
        // branch) sees a clean PENDING-listener list.
        List<WebViewAttachListener> snapshot =
                new ArrayList<WebViewAttachListener>(attachListeners);
        attachListeners.clear();
        Throwable cause = attachFailure;
        boolean attachedNow = ok;
        for (WebViewAttachListener l : snapshot) {
            try {
                if (attachedNow) {
                    l.onAttached(this);
                } else {
                    l.onAttachFailed(this, cause);
                }
            } catch (RuntimeException ex) {
                // Let AWT's uncaught-exception handler observe it;
                // do not let one listener's throw stop the others
                // from firing.
                Thread t = Thread.currentThread();
                t.getUncaughtExceptionHandler().uncaughtException(t, ex);
            }
        }
    }

    /**
     * Bridge object the native side calls to signal attach completion.
     * Held in {@link #heap} (anti-GC) and registered with the native
     * engine via {@link WebViewNative#webview_embed_set_attach_callback}
     * inside {@link #attach}.  The native side invokes
     * {@link #onResolved} from whatever thread completed the AppKit-side
     * setup; this implementation marshals the work onto the Swing EDT
     * before mutating any state.
     */
    final class AttachCallback {
        /**
         * Invoked by the native side; safe to call from any thread.
         * @param ok true on success, false on failure.
         * @param failureMessage human-readable failure description;
         *                       only meaningful when {@code ok} is false.
         */
        public void onResolved(final boolean ok, final String failureMessage) {
            SwingUtilities.invokeLater(new Runnable() {
                @Override
                public void run() {
                    resolveAttachOnEdt(ok, failureMessage);
                }
            });
        }
    }

    /**
     * Release the native resources and detach from the parent.
     */
    public void dispose() {
        if (peer != 0L) {
            long p = peer;
            // Drain any pending evalAsync futures FIRST so callers
            // waiting on .get() wake up with IllegalStateException
            // rather than hanging forever, and the dispatcher's
            // disposed flag flips so subsequent evalAsync calls
            // return an already-failed future without touching the
            // engine.  Runs before the heap clear / native destroy so
            // the resolver-binding callback (anchored in heap) is
            // still reachable in case a late JS-side callback fires
            // during the destroy sequence — but the drain ensures
            // such a late callback finds an empty pending map and
            // silently drops.
            evalDispatcher.disposeAllPending();
            functionDispatcher.disposeAll();
            // Clear any native focus callback BEFORE we hand off to destroy,
            // so the swizzled responder hooks never fire into a freed Java
            // global ref.  checkAlive would still pass here since peer is
            // not yet zero.
            try {
                WebViewNative.webview_embed_set_focus_callback(p, null);
            } catch (Throwable ignored) {
                // Don't let a clear-callback failure prevent destroy.
            }
            // Same reasoning for the click callback: the native click hook
            // (gtk gesture pressed handler on Linux, swizzled mouseDown:
            // on macOS, WM_PARENTNOTIFY on Windows) can fire any time the
            // user has the pointer over the WebView, including races
            // against teardown.  Clearing the global ref here guarantees
            // a late press lands on a null callback field and silently
            // no-ops instead of invoking JNI on a freed ref.
            try {
                WebViewNative.webview_embed_set_click_callback(p, null);
            } catch (Throwable ignored) {
                // Don't let a clear-callback failure prevent destroy.
            }
            // Same reasoning for the popup callback: a late window.open /
            // webViewDidClose / NewWindowRequested event racing teardown must
            // land on a null callback field, not a freed global ref.
            try {
                WebViewNative.webview_embed_set_popup_callback(p, null);
            } catch (Throwable ignored) {
                // Don't let a clear-callback failure prevent destroy.
            }
            pdfQueue.failWaiting(PdfPrinting.CLOSED);
            peer = 0L;
            WebViewNative.webview_embed_destroy(p);
            heap.clear();
            bindings.clear();
        }
    }

    // ------------------------------------------------------------------
    // Canvas 37: content rule lists
    // ------------------------------------------------------------------

    /**
     * Apply a compiled content rule list (Canvas 37 D5) on macOS and Linux.
     * Runs on the engine's UI thread in FIFO order, so a list added before
     * {@link #navigate} governs the first request.  An older native library
     * leaves the view unfiltered.
     *
     * @return {@code this} for chaining
     */
    public EmbeddedWebView addContentRuleList(WebViewContentRuleList list) {
        checkAlive();
        try {
            WebViewNative.webview_embed_add_content_rule_list(peer,
                list.storeDirectory().getAbsolutePath(), list.identifier());
        } catch (UnsatisfiedLinkError ule) {
            // Native library predates Canvas 37.
        }
        return this;
    }

    /** Remove an applied content rule list by identifier (Canvas 37 D5). */
    public EmbeddedWebView removeContentRuleList(WebViewContentRuleList list) {
        checkAlive();
        try {
            WebViewNative.webview_embed_remove_content_rule_list(peer,
                list.storeDirectory().getAbsolutePath(), list.identifier());
        } catch (UnsatisfiedLinkError ule) {
            // Native library predates Canvas 37.
        }
        return this;
    }

    /** Remove every applied content rule list (Canvas 37 D5). */
    public EmbeddedWebView removeAllContentRuleLists() {
        checkAlive();
        try {
            WebViewNative.webview_embed_remove_all_content_rule_lists(peer);
        } catch (UnsatisfiedLinkError ule) {
            // Native library predates Canvas 37.
        }
        return this;
    }

    /**
     * Windows: register the per-request content-rule callback (Canvas 37 D9).
     * The engine calls it synchronously on the WebView2 thread for every
     * http(s) and ws(s) request; {@code null} makes the hook inert.  Anchors
     * {@code cb} in {@link #heap}.  A no-op on macOS and Linux natives.
     */
    public EmbeddedWebView setContentRuleCallback(WebViewContentRuleCallback cb) {
        checkAlive();
        if (cb != null) {
            heap.add(cb);
        }
        try {
            WebViewNative.webview_embed_set_content_rule_callback(peer, cb);
        } catch (UnsatisfiedLinkError ule) {
            // Native library predates Canvas 37.
        }
        return this;
    }

    /**
     * Windows: replace the cosmetic document-created script (Canvas 37 D11);
     * an empty string removes it.  A no-op on macOS and Linux natives.
     */
    public EmbeddedWebView setContentRuleScript(String js) {
        checkAlive();
        try {
            WebViewNative.webview_embed_set_content_rule_script(peer, js == null ? "" : js);
        } catch (UnsatisfiedLinkError ule) {
            // Native library predates Canvas 37.
        }
        return this;
    }

    private void checkAlive() {
        if (peer == 0L) {
            throw new IllegalStateException("EmbeddedWebView has been disposed.");
        }
    }
}
