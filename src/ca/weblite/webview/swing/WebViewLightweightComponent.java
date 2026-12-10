/*
 * MIT License
 *
 * Copyright (c) 2019 Steve Hannah
 */
package ca.weblite.webview.swing;

import ca.weblite.webview.AsyncJavascriptFunction;
import ca.weblite.webview.ConsoleDispatcher;
import ca.weblite.webview.EditingCommand;
import ca.weblite.webview.GdkInput;
import ca.weblite.webview.JavascriptFunction;
import ca.weblite.webview.OffscreenWebView;
import ca.weblite.webview.PasswordDispatcher;
import ca.weblite.webview.PopupDispatcher;
import ca.weblite.webview.WebViewDownloadCallback;
import ca.weblite.webview.WebViewPasswordCallback;
import ca.weblite.webview.WebView;
import ca.weblite.webview.WebViewDialogCallback;
import ca.weblite.webview.WebViewContentRuleList;
import ca.weblite.webview.WebViewNavigationCallback;
import ca.weblite.webview.WebViewContextMenuCallback;
import ca.weblite.webview.WebViewPermissionCallback;
import ca.weblite.webview.WebViewPopupCallback;
import ca.weblite.webview.WebViewMouseDispatcher;

import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.KeyEventDispatcher;
import java.awt.KeyboardFocusManager;
import java.awt.Toolkit;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseMotionAdapter;
import java.awt.event.MouseWheelEvent;
import java.awt.event.MouseWheelListener;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

/**
 * Swing component that renders an embedded WebView entirely on the Java
 * side: the native engine renders into an offscreen surface, this
 * component periodically copies the latest pixels and paints them via
 * {@code paintComponent}.  Unlike {@link WebViewHeavyweightComponent} it
 * doesn't put a native window into the Swing hierarchy, so it composites
 * cleanly with arbitrary Swing widgets (popups, Z-order, JLayer, etc.).
 *
 * <p><strong>Input.</strong> AWT mouse and keyboard events are
 * translated to GDK events and injected into WebKit, so clicks, drags,
 * scroll, typing, and the common edit keys (Backspace, Delete, arrows,
 * Home/End, modifiers) all work.  IME / CJK composition is currently
 * not available -- the WebKit input-method context is disabled because
 * all input arrives already-decoded from AWT.
 *
 * <p><strong>JS interaction.</strong> {@link #eval},
 * {@link #addOnBeforeLoad}, {@link #addJavascriptCallback}, and
 * {@link #dispatch} delegate to the offscreen engine.  Init scripts and
 * bindings registered before the component is displayable are buffered
 * and replayed when {@code addNotify} creates the engine.  The
 * {@code window.<name>(...)} contract for bound callbacks is identical
 * to {@link WebViewHeavyweightComponent}.
 *
 * <p><strong>Platform support.</strong> Linux only at the moment.  On
 * macOS and Windows the underlying native entry points are stubs that
 * return 0 from create, so this component will silently fail to attach
 * and show its empty Swing background; the JS-interaction methods
 * remain no-ops there alongside the rendering path.  Use
 * {@link WebViewHeavyweightComponent} on those platforms.
 */
public class WebViewLightweightComponent extends WebViewComponent {

    private static final int REPAINT_INTERVAL_MS = 33; // ~30fps

    /**
     * Cached value of {@link Toolkit#getMenuShortcutKeyMask()}.  The Ex
     * variant is Java 10+ and this project targets Java 1.8 in
     * {@code pom.xml}; the legacy API pairs with
     * {@code KeyEvent.getModifiers()}.
     */
    @SuppressWarnings("deprecation")
    private static final int SHORTCUT_MASK =
            Toolkit.getDefaultToolkit().getMenuShortcutKeyMask();

    private OffscreenWebView engine;
    private BufferedImage buffer;
    private int[] pixelArray;
    private Timer repaintTimer;

    private String pendingUrl = "about:blank";
    private boolean debug;
    private final List<String> pendingInit = new ArrayList<String>();
    private final Map<String, WebView.JavascriptCallback> pendingBindings =
            new LinkedHashMap<String, WebView.JavascriptCallback>();
    private final Map<String, JavascriptFunction> pendingSyncFunctions =
            new LinkedHashMap<String, JavascriptFunction>();
    private final Map<String, AsyncJavascriptFunction> pendingAsyncFunctions =
            new LinkedHashMap<String, AsyncJavascriptFunction>();
    private KeyEventDispatcher editingShortcutDispatcher;

    public WebViewLightweightComponent() {
        setOpaque(true);
        setBackground(Color.WHITE);
        setFocusable(true);
        addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(ComponentEvent e) {
                resizeNative();
            }
        });
        installMouseListeners();
        installKeyListener();
    }

    private void installMouseListeners() {
        MouseAdapter ma = new MouseAdapter() {
            // Canvas 36 D9b: a held secondary-button press, forwarded at
            // release.  While the button is down the X server's implicit
            // grab belongs to this window, so GTK could not grab the pointer
            // for WebKit's own context menu and would skip it.
            private MouseEvent heldSecondaryPress;

            @Override public void mousePressed(MouseEvent e) {
                if (engine == null) return;
                requestFocusInWindow();
                reportScreenOrigin();
                if (e.getButton() == MouseEvent.BUTTON3) {
                    heldSecondaryPress = e;
                    return;
                }
                engine.mouseButton(true, e.getX(), e.getY(),
                    GdkInput.translateButton(e.getButton()),
                    GdkInput.translateModifiers(e.getModifiersEx()),
                    e.getClickCount());
            }
            @Override public void mouseReleased(MouseEvent e) {
                if (engine == null) return;
                if (e.getButton() == MouseEvent.BUTTON3) {
                    MouseEvent p = heldSecondaryPress;
                    heldSecondaryPress = null;
                    if (p == null) return;
                    engine.mouseButton(true, p.getX(), p.getY(),
                        GdkInput.translateButton(p.getButton()),
                        GdkInput.translateModifiers(p.getModifiersEx()),
                        p.getClickCount());
                }
                engine.mouseButton(false, e.getX(), e.getY(),
                    GdkInput.translateButton(e.getButton()),
                    GdkInput.translateModifiers(e.getModifiersEx()),
                    e.getClickCount());
            }
        };
        addMouseListener(ma);
        addMouseMotionListener(new MouseMotionAdapter() {
            @Override public void mouseMoved(MouseEvent e) {
                if (engine == null) return;
                engine.mouseMotion(e.getX(), e.getY(),
                    GdkInput.translateModifiers(e.getModifiersEx()));
            }
            @Override public void mouseDragged(MouseEvent e) {
                if (engine == null) return;
                engine.mouseMotion(e.getX(), e.getY(),
                    GdkInput.translateModifiers(e.getModifiersEx()));
            }
        });
        addMouseWheelListener(new MouseWheelListener() {
            @Override public void mouseWheelMoved(MouseWheelEvent e) {
                if (engine == null) return;
                // Java's wheel rotation is integer units (+ down / - up).
                // GTK's smooth scroll wants pixel-ish deltas; multiply by
                // a small step so a single notch scrolls a sensible
                // amount.  Hold Shift to scroll horizontally to match
                // GTK/web convention.
                double step = 40.0;
                double rot = e.getPreciseWheelRotation();
                double dx = 0, dy = 0;
                if (e.isShiftDown()) dx = rot * step;
                else                  dy = rot * step;
                engine.mouseScroll(e.getX(), e.getY(), dx, dy,
                    GdkInput.translateModifiers(e.getModifiersEx()));
            }
        });
    }

    /**
     * Canvas 36 D9: tell the offscreen engine where this component is on
     * screen before forwarding a press, so the engine's own context menu
     * (which WebKitGTK would anchor to its parked, off-screen window) opens
     * at the pointer.  EDT only.
     */
    private void reportScreenOrigin() {
        OffscreenWebView e = engine;
        if (e == null || !isShowing()) return;
        try {
            java.awt.Point p = getLocationOnScreen();
            e.setScreenOrigin(p.x, p.y);
        } catch (RuntimeException ignored) {
            // Not on screen (IllegalComponentStateException) or peer gone.
        }
    }

    private void installKeyListener() {
        // Don't traverse focus on Tab/Shift-Tab -- let WebKit see them
        // so the user can tab through form fields inside the page.
        setFocusTraversalKeysEnabled(false);
        addKeyListener(new KeyAdapter() {
            @Override public void keyPressed(KeyEvent e)  { forward(true,  e); }
            @Override public void keyReleased(KeyEvent e) { forward(false, e); }

            private void forward(boolean press, KeyEvent e) {
                if (engine == null) return;
                int keyval = GdkInput.translateKeyCode(
                    e.getKeyCode(), e.getKeyChar());
                if (keyval == 0) return;
                if (press) reportScreenOrigin();
                engine.keyEvent(press, keyval,
                    GdkInput.translateModifiers(e.getModifiersEx()),
                    GdkInput.isModifierKey(e.getKeyCode()));
            }
        });
    }

    @Override
    public Dimension getPreferredSize() {
        Dimension d = super.getPreferredSize();
        if (d == null || (d.width <= 0 && d.height <= 0)) {
            return new Dimension(800, 600);
        }
        return d;
    }

    @Override
    protected void applyUserAgentToPeer(String ua) {
        OffscreenWebView e = engine;
        if (e != null) {
            e.setUserAgent(ua);
        }
    }

    @Override
    protected void applyUserAgentResolverToPeer(java.util.function.Function<String, String> resolver) {
        OffscreenWebView e = engine;
        if (e != null) {
            e.setUserAgentResolver(resolver);
        }
    }

    @Override
    protected void clearCacheOnPeer() {
        OffscreenWebView e = engine;
        if (e != null) {
            e.clearCache();
        }
    }

    /** Canvas 38 op 6: the engine's print dialog, relayed to {@code cb}. */
    @Override
    protected boolean printOnPeer(final ca.weblite.webview.WebViewPrintCallback cb) {
        OffscreenWebView e = engine;
        if (e == null) {
            return false;
        }
        e.showPrintDialog().whenComplete((o, t) -> cb.onPrintFinished(
                t == null ? o.ordinal() : -1,
                t == null ? null
                        : (t instanceof java.util.concurrent.CompletionException
                                && t.getCause() != null ? t.getCause() : t).getMessage()));
        return true;
    }

    /** Canvas 40 D3: the lightweight component needs no native to take a
     *  picture. */
    @Override
    protected boolean snapshotAvailable() {
        return true;
    }

    /** Canvas 40 D7: a copy of the offscreen engine's own pixels, as
     *  {@link #paintComponent} draws them.  EDT. */
    @Override
    protected boolean takeSnapshotOnPeer(ca.weblite.webview.Snapshots.Request r) {
        OffscreenWebView e = engine;
        if (e == null) {
            return false;
        }
        BufferedImage b = buffer;
        if (b == null || pixelArray == null) {
            r.fail(ca.weblite.webview.Snapshots.NO_SIZE);
            return true;
        }
        e.snapshot(pixelArray, b.getWidth(), b.getHeight());
        BufferedImage copy = new BufferedImage(b.getWidth(), b.getHeight(),
                BufferedImage.TYPE_INT_ARGB);
        java.awt.Graphics2D g = copy.createGraphics();
        try {
            g.drawImage(b, 0, 0, null);
        } finally {
            g.dispose();
        }
        r.complete(copy);
        return true;
    }

    @Override
    protected boolean printToPdfOnPeer(java.io.File out,
                                       ca.weblite.webview.PdfOptions o,
                                       final ca.weblite.webview.WebViewPdfCallback cb) {
        OffscreenWebView e = engine;
        if (e == null) {
            return false;
        }
        // The component owns the caller's future; the wrapper's future only
        // relays the outcome to cb (Canvas 29 op 7).
        e.printToPdf(out, o).whenComplete((f, t) -> cb.onPdfFinished(t == null,
                t == null ? null
                        : (t instanceof java.util.concurrent.CompletionException
                                && t.getCause() != null ? t.getCause() : t).getMessage()));
        return true;
    }

    /** Canvas 39 D1. */
    @Override
    protected boolean isEngineCreated() {
        return engine != null;
    }

    @Override
    public void addNotify() {
        super.addNotify();
        if (engine != null) return;
        int w = Math.max(1, getWidth());
        int h = Math.max(1, getHeight());
        if (pendingAdoptPopupId != 0L) {
            // Canvas 19 (lightweight/offscreen coverage): adopt the retained
            // popup child into THIS offscreen component instead of creating a
            // fresh engine.  The adopted child reuses the opener-linked
            // WebKitGTK view inside a GtkOffscreenWindow, preserving its
            // in-flight (POST) navigation + window.opener linkage.  The
            // retained child lives in the shared native registry, so a popup
            // raised by either a heavyweight or lightweight opener can be
            // adopted here.  A 0 native peer (unknown/consumed id or
            // unsupported platform) surfaces as IllegalStateException from
            // OffscreenWebView.adopt.
            engine = OffscreenWebView.adopt(w, h, pendingAdoptPopupId, debug);
        } else {
            // Canvas 39 D2: never fall back to the shared store.
            if (isEphemeral()
                    && !ca.weblite.webview.EphemeralData.isAvailable(false)) {
                throw new IllegalStateException(
                    ca.weblite.webview.EphemeralData.NOT_AVAILABLE);
            }
            engine = OffscreenWebView.create(w, h, debug, isEphemeral());
        }
        if (engine == null) {
            // Unsupported platform or native failure -- leave the
            // engine null so subsequent ops are no-ops.  paintComponent
            // will fall back to the default Swing background.  Still
            // install the editing-shortcut dispatcher so its install
            // path is uniform across platforms; its engine-null
            // short-circuit makes it a no-op here.
            installEditingShortcutDispatcher();
            return;
        }
        // Install the console bridge BEFORE replaying user config so the
        // shim observes every user init script.  Goes directly through
        // `engine` rather than this component's addJavascriptCallback,
        // which would reject the reserved-prefix name.
        engine.addOnBeforeLoad(ConsoleDispatcher.SHIM_JS);
        engine.addJavascriptCallback("__webview_console__",
            new WebView.JavascriptCallback() {
                @Override
                public void run(String arg) {
                    consoleDispatcher.dispatch(arg);
                }
            });
        // Install the DOM mouse-event bridge: parallel to console capture,
        // separate reserved channel.  Skipped implicitly when engine is
        // null (non-Linux short-circuit above).
        engine.addOnBeforeLoad(WebViewMouseDispatcher.SHIM_JS);
        engine.addJavascriptCallback(WebViewMouseDispatcher.CHANNEL_NAME,
            new WebView.JavascriptCallback() {
                @Override
                public void run(String arg) {
                    mouseDispatcher.dispatch(arg);
                }
            });
        mouseDispatcher.attachFlagSink(new WebViewMouseDispatcher.FlagSink() {
            @Override
            public void eval(String js) {
                OffscreenWebView e = engine;
                if (e == null) return;
                try { e.eval(js); } catch (IllegalStateException ignored) {}
            }
            @Override
            public void addOnBeforeLoad(String js) {
                OffscreenWebView e = engine;
                if (e == null) return;
                try { e.addOnBeforeLoad(js); } catch (IllegalStateException ignored) {}
            }
        });
        // Install the dialog bridge so JS alert/confirm/prompt and
        // <input type=file> route to the per-component
        // WebViewDialogHandler.  Anchored in OffscreenWebView.heap by
        // setDialogCallback.  STORY-004-002 wires the native
        // WebKitGTK signal handlers on Linux; on macOS / Windows the
        // offscreen engine is a stub and this setDialogCallback call
        // is a native-side no-op.
        engine.setDialogCallback(new WebViewDialogCallback() {
            @Override
            public void onAlert(String message, String pageUrl, String frameUrl) {
                dialogDispatcher.dispatchAlert(message, pageUrl, frameUrl);
            }
            @Override
            public boolean onConfirm(String message, String pageUrl, String frameUrl) {
                return dialogDispatcher.dispatchConfirm(message, pageUrl, frameUrl);
            }
            @Override
            public String onPrompt(String message, String defaultValue,
                                   String pageUrl, String frameUrl) {
                return dialogDispatcher.dispatchPrompt(
                    message, defaultValue, pageUrl, frameUrl);
            }
            @Override
            public String[] onFilePicker(boolean multiple, String[] mimeTypes,
                                         String[] extensions, String pageUrl,
                                         String frameUrl) {
                return dialogDispatcher.dispatchFilePicker(
                    multiple, mimeTypes, extensions, pageUrl, frameUrl);
            }
        });
        // Install the password-manager bridge: inject the shared
        // detection/fill script and route native login-submission /
        // fill-request messages to the PasswordDispatcher.  Canvas 27 wires
        // the native WebKitGTK __webview_pw__ script-message handler on the
        // offscreen engine; until then this setPasswordCallback call is a
        // native-side no-op.
        engine.addOnBeforeLoad(PasswordDispatcher.SHIM_JS);
        engine.setPasswordCallback(new WebViewPasswordCallback() {
            @Override
            public void onLoginSubmitted(String frameUrl, String b64User,
                                         String b64Pass) {
                passwordDispatcher.dispatchLoginSubmitted(frameUrl, b64User, b64Pass);
            }
            @Override
            public void onFillRequested(String frameUrl) {
                passwordDispatcher.dispatchFillRequested(frameUrl);
            }
        });
        // Install the popup bridge (window.open) on the offscreen engine.
        // Linux dispatches via the WebKitGTK create signal; on macOS /
        // Windows the offscreen engine is a stub and this call is a
        // native-side no-op.
        engine.setPopupCallback(new WebViewPopupCallback() {
            @Override
            public boolean onPopupRequested(String targetUrl, String targetName,
                                            boolean userGesture, int width,
                                            int height, String pageUrl) {
                return popupDispatcher.dispatchPopupRequested(
                    targetUrl, targetName, userGesture, width, height, pageUrl);
            }
            @Override
            public int onPopupDisposition(String targetUrl, String targetName,
                                          boolean userGesture, int width,
                                          int height, String pageUrl) {
                return popupDispatcher.dispatchPopupDisposition(
                    targetUrl, targetName, userGesture, width, height, pageUrl);
            }
            @Override
            public void onPopupAdoptable(long popupId, String targetUrl,
                                         String targetName, boolean userGesture,
                                         int width, int height, String pageUrl) {
                popupDispatcher.dispatchPopupAdoptable(
                    popupId, targetUrl, targetName, userGesture, width, height,
                    pageUrl);
            }
            @Override
            public void onPopupOpened(long popupId, String targetUrl,
                                      String targetName, boolean userGesture,
                                      int width, int height, String pageUrl) {
                popupDispatcher.dispatchPopupOpened(
                    popupId, targetUrl, targetName, userGesture, width, height,
                    pageUrl);
            }
            @Override
            public void onPopupClosed(long popupId, String targetUrl,
                                      String pageUrl) {
                popupDispatcher.dispatchPopupClosed(popupId, targetUrl, pageUrl);
            }
        });
        // Install the download bridge on the offscreen engine.  Linux
        // dispatches via WebKitGTK's download-started signal on the shared web
        // context; on macOS / Windows the offscreen engine is a stub and this
        // call is a native-side no-op.  onDownloadRequested is answered
        // synchronously (the dispatcher does the EDT hop with invokeAndWait);
        // onDownloadProgress and onDownloadCompleted are async notifications
        // the dispatcher coalesces and marshals via invokeLater.
        engine.setDownloadCallback(new WebViewDownloadCallback() {
            @Override
            public String onDownloadRequested(long id, String url,
                                              String suggestedFileName,
                                              String mimeType, long totalBytes,
                                              String pageUrl) {
                return downloadDispatcher.dispatchDownloadRequested(
                    id, url, suggestedFileName, mimeType, totalBytes, pageUrl);
            }
            @Override
            public void onDownloadProgress(long id, long receivedBytes,
                                           long totalBytes) {
                downloadDispatcher.dispatchDownloadProgress(
                    id, receivedBytes, totalBytes);
            }
            @Override
            public void onDownloadCompleted(long id, boolean success,
                                            String failureReason,
                                            long receivedBytes) {
                downloadDispatcher.dispatchDownloadCompleted(
                    id, success, failureReason, receivedBytes);
            }
        });
        // Let the dispatcher discard retained-but-unadopted popup children
        // (PopupDisposition.ADOPT reclaim) through this offscreen engine.
        // Mirrors WebViewHeavyweightComponent's reclaim sink; the native side
        // converges on the same shared gtk_discard_popup.
        popupDispatcher.setReclaimSink(new PopupDispatcher.ReclaimSink() {
            @Override
            public void discard(long popupId) {
                OffscreenWebView e = engine;
                if (e == null) return;
                try {
                    e.discardRetainedPopup(popupId);
                } catch (RuntimeException ignored) {
                    // Reclaim is best-effort; teardown must not fail on it.
                }
            }
        });
        for (String js : pendingInit) {
            engine.addOnBeforeLoad(js);
        }
        for (Map.Entry<String, WebView.JavascriptCallback> ent : pendingBindings.entrySet()) {
            engine.addJavascriptCallback(ent.getKey(), ent.getValue());
        }
        for (Map.Entry<String, JavascriptFunction> ent : pendingSyncFunctions.entrySet()) {
            engine.addJavascriptFunction(ent.getKey(), ent.getValue());
        }
        for (Map.Entry<String, AsyncJavascriptFunction> ent : pendingAsyncFunctions.entrySet()) {
            engine.addJavascriptFunction(ent.getKey(), ent.getValue());
        }
        allocateBuffer(w, h);
        // Apply any custom User-Agent BEFORE the first navigate so the
        // initial request carries it.  With no resolver installed this
        // resolves to pendingUserAgent, i.e. the pre-1.5.0 behaviour.
        String initialUa = resolveUserAgentFor(pendingUrl);
        if (initialUa != null) {
            engine.setUserAgent(initialUa);
        }
        // Push the resolver down so the engine-driven popup path can key a
        // child's UA off the child's own target URL (consultation point (c)).
        if (pendingUserAgentResolver != null) {
            engine.setUserAgentResolver(pendingUserAgentResolver);
        }
        // Canvas 34 D5: the navigation bridge, installed before the first
        // navigate so no navigation of this view escapes the decision.  It
        // answers synchronously on the native UI thread (no EDT hop).
        // Canvas 37 D6: the applied content rule lists, replayed before the
        // first navigate so they govern its first request.
        for (WebViewContentRuleList l : contentRules.lists()) {
            engine.addContentRuleList(l);
        }
        engine.setNavigationCallback(new WebViewNavigationCallback() {
            @Override
            public boolean onNavigationRequested(String url, String currentUrl,
                                                 int cause) {
                return navigationDispatcher.dispatch(url, currentUrl, cause);
            }
        });
        // Canvas 36 D6: the context-menu bridge.  The engine asks it, on its
        // UI thread, for application items just before it opens its own
        // menu, and calls it when the user chooses one.
        engine.setContextMenuCallback(new WebViewContextMenuCallback() {
            @Override
            public String[] onContextMenuRequested(int flags, String linkUrl,
                    String imageUrl, String mediaUrl, String selectionText,
                    int x, int y) {
                return contextMenuDispatcher.requested(flags, linkUrl, imageUrl,
                    mediaUrl, selectionText, x, y);
            }
            @Override
            public void onContextMenuItemSelected(long token, int index) {
                contextMenuDispatcher.selected(token, index);
            }
        });
        // Canvas 35 D5: the media-capture permission bridge, installed with
        // the navigation bridge so the first page's requests are routed.  It
        // answers at once (no handler: the engine decides) or PENDING, and
        // the handler runs later on the EDT.
        engine.setPermissionCallback(new WebViewPermissionCallback() {
            @Override
            public int onPermissionRequested(long id, String origin,
                                             String url, int kinds) {
                return permissionDispatcher.dispatch(id, origin, url, kinds);
            }
        });
        // Canvas 38 D6: the page's window.print(), decided on the EDT.
        engine.setPrintRequestCallback(url -> dispatchPrintRequest(url));
        // An adopted popup already carries the engine's own in-flight
        // navigation (the original request WebKit drove into the child, POST
        // body intact); navigating pendingUrl here would clobber it.  Only
        // navigate for the normal engine-creating path — mirrors
        // WebViewHeavyweightComponent's adopt guard.
        if (pendingAdoptPopupId == 0L) {
            navigationDispatcher.expectApplicationNavigation(pendingUrl);   // Canvas 34 D4
            engine.navigate(pendingUrl);
        }
        repaintTimer = new Timer(REPAINT_INTERVAL_MS, e -> repaint());
        repaintTimer.setRepeats(true);
        repaintTimer.start();
        installEditingShortcutDispatcher();
    }

    // Canvas 37 D6: forward content-rule changes once the engine exists.
    @Override
    protected void contentRuleListAdded(WebViewContentRuleList list) {
        OffscreenWebView e = engine;
        if (e == null) return;
        try { e.addContentRuleList(list); } catch (IllegalStateException ignored) {}
    }

    @Override
    protected void contentRuleListRemoved(WebViewContentRuleList list) {
        OffscreenWebView e = engine;
        if (e == null) return;
        try { e.removeContentRuleList(list); } catch (IllegalStateException ignored) {}
    }

    @Override
    protected void contentRuleListsCleared() {
        OffscreenWebView e = engine;
        if (e == null) return;
        try { e.removeAllContentRuleLists(); } catch (IllegalStateException ignored) {}
    }

    @Override
    public void removeNotify() {
        if (editingShortcutDispatcher != null) {
            KeyboardFocusManager
                .getCurrentKeyboardFocusManager()
                .removeKeyEventDispatcher(editingShortcutDispatcher);
            editingShortcutDispatcher = null;
        }
        if (repaintTimer != null) {
            repaintTimer.stop();
            repaintTimer = null;
        }
        // Flip the dispatcher's disposed flag BEFORE tearing down the
        // native peer so any in-flight dialog event arriving from the
        // native side mid-teardown returns the safe fallback without
        // invoking the handler against a half-disposed component.
        dialogDispatcher.disposeAll();
        popupDispatcher.disposeAll();
        navigationDispatcher.disposeAll();
        contextMenuDispatcher.dispose();
        permissionDispatcher.disposeAll();
        downloadDispatcher.disposeAll();
        passwordDispatcher.disposeAll();
        failPendingPdf();
        failPendingSnapshots();   // Canvas 40 D9
        failPendingPrint();   // Canvas 38 D5
        if (engine != null) {
            OffscreenWebView ow = engine;
            engine = null;
            ow.dispose();
        }
        buffer = null;
        pixelArray = null;
        super.removeNotify();
    }

    private void installEditingShortcutDispatcher() {
        if (editingShortcutDispatcher != null) return;
        editingShortcutDispatcher = new KeyEventDispatcher() {
            @Override
            public boolean dispatchKeyEvent(KeyEvent e) {
                return handleEditingShortcut(e);
            }
        };
        KeyboardFocusManager
            .getCurrentKeyboardFocusManager()
            .addKeyEventDispatcher(editingShortcutDispatcher);
    }

    private boolean handleEditingShortcut(KeyEvent e) {
        if (e.getID() != KeyEvent.KEY_PRESSED) {
            return false;
        }
        if ((e.getModifiers() & SHORTCUT_MASK) != SHORTCUT_MASK) {
            return false;
        }
        EditingCommand cmd;
        switch (e.getKeyCode()) {
            case KeyEvent.VK_C: cmd = EditingCommand.COPY;       break;
            case KeyEvent.VK_V: cmd = EditingCommand.PASTE;      break;
            case KeyEvent.VK_X: cmd = EditingCommand.CUT;        break;
            case KeyEvent.VK_A: cmd = EditingCommand.SELECT_ALL; break;
            default: return false;
        }
        if (engine == null) {
            return false;
        }
        if (!isShowing()) {
            return false;
        }
        java.awt.Window myWindow = SwingUtilities.getWindowAncestor(this);
        if (myWindow == null || !myWindow.isFocused()) {
            return false;
        }
        // Default to deferring to Swing.  Only dispatch to the WebView
        // when AWT focus is actually inside this component -- the
        // lightweight requestFocusInWindow() on mouse-press means
        // focusOwner reliably reflects user intent here.  Any other
        // focus state (sibling Swing component, JFrame content pane,
        // null during a focus transition) means the user is not
        // interacting with the WebView and the shortcut should go to
        // its Swing target unchanged.
        Component focusOwner = KeyboardFocusManager
            .getCurrentKeyboardFocusManager()
            .getFocusOwner();
        boolean focusInWebView = focusOwner != null
            && (focusOwner == this
                || SwingUtilities.isDescendingFrom(focusOwner, this));
        if (!focusInWebView) {
            return false;
        }
        if (Boolean.getBoolean("ca.weblite.webview.debugShortcut")) {
            System.err.println(
                "[webview-editing-shortcut] lightweight dispatch cmd="
                + cmd + " focusOwner="
                + (focusOwner == null ? "null" : focusOwner.getClass().getName()));
        }
        engine.executeEditingCommand(cmd);
        return true;
    }

    @Override
    protected void paintComponent(Graphics g) {
        if (engine == null || buffer == null || pixelArray == null) {
            super.paintComponent(g);
            return;
        }
        engine.snapshot(pixelArray, buffer.getWidth(), buffer.getHeight());
        g.drawImage(buffer, 0, 0, null);
    }

    private void allocateBuffer(int w, int h) {
        buffer = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        pixelArray =
            ((DataBufferInt) buffer.getRaster().getDataBuffer()).getData();
    }

    private void resizeNative() {
        if (engine == null) return;
        int w = Math.max(1, getWidth());
        int h = Math.max(1, getHeight());
        if (buffer == null || buffer.getWidth() != w || buffer.getHeight() != h) {
            allocateBuffer(w, h);
        }
        engine.setSize(w, h);
    }

    // ----- WebViewComponent API ------------------------------------------

    @Override
    public WebViewComponent setUrl(String url) {
        pendingUrl = url;
        if (engine != null) {
            // Resolve the User-Agent for this destination before navigating,
            // so the request carries it (Canvas 21, consultation point (b)).
            applyResolvedUserAgentFor(url);
            navigationDispatcher.expectApplicationNavigation(url);   // Canvas 34 D4
            engine.navigate(url);
        }
        return this;
    }

    @Override
    public String getUrl() {
        return pendingUrl;
    }

    @Override
    public WebViewComponent setDebug(boolean debug) {
        if (engine != null) {
            throw new IllegalStateException(
                "setDebug must be called before the component is displayed.");
        }
        this.debug = debug;
        return this;
    }

    @Override
    public WebViewComponent addOnBeforeLoad(String js) {
        pendingInit.add(js);
        if (engine != null) {
            engine.addOnBeforeLoad(js);
        }
        return this;
    }

    @Override
    public WebViewComponent eval(String js) {
        if (engine != null) {
            engine.eval(js);
        }
        return this;
    }

    @Override
    public CompletableFuture<String> evalAsync(String js) {
        if (js == null) throw new NullPointerException("js");
        OffscreenWebView e = engine;
        if (e == null) {
            CompletableFuture<String> f = new CompletableFuture<String>();
            f.completeExceptionally(
                new IllegalStateException("WebViewComponent not displayed"));
            return f;
        }
        return e.evalAsync(js);
    }

    @Override
    public CompletableFuture<String> getCookies(String url) {
        OffscreenWebView e = engine;
        if (e == null) {
            CompletableFuture<String> f = new CompletableFuture<String>();
            f.completeExceptionally(
                new IllegalStateException("WebViewComponent not displayed"));
            return f;
        }
        return e.getCookies(url);
    }

    @Override
    public WebViewComponent addJavascriptCallback(String name,
                                                  WebView.JavascriptCallback cb) {
        if (name != null && name.startsWith(RESERVED_BINDING_PREFIX)) {
            throw new IllegalArgumentException(
                "name is reserved for internal use: names starting with \""
                + RESERVED_BINDING_PREFIX + "\" are not allowed (got \""
                + name + "\")");
        }
        pendingBindings.put(name, cb);
        if (engine != null) {
            engine.addJavascriptCallback(name, cb);
        }
        return this;
    }

    @Override
    public WebViewComponent addJavascriptFunction(String name, JavascriptFunction fn) {
        if (name != null && name.startsWith(RESERVED_BINDING_PREFIX)) {
            throw new IllegalArgumentException(
                "name is reserved for internal use: names starting with \""
                + RESERVED_BINDING_PREFIX + "\" are not allowed (got \""
                + name + "\")");
        }
        pendingSyncFunctions.put(name, fn);
        if (engine != null) {
            engine.addJavascriptFunction(name, fn);
        }
        return this;
    }

    @Override
    public WebViewComponent addJavascriptFunction(String name, AsyncJavascriptFunction fn) {
        if (name != null && name.startsWith(RESERVED_BINDING_PREFIX)) {
            throw new IllegalArgumentException(
                "name is reserved for internal use: names starting with \""
                + RESERVED_BINDING_PREFIX + "\" are not allowed (got \""
                + name + "\")");
        }
        pendingAsyncFunctions.put(name, fn);
        if (engine != null) {
            engine.addJavascriptFunction(name, fn);
        }
        return this;
    }

    @Override
    public WebViewComponent dispatch(Runnable r) {
        if (engine != null) {
            engine.dispatch(r);
        }
        return this;
    }

    @Override
    public boolean openDevTools() {
        if (engine == null) return false;
        return engine.openDevTools();
    }

    @Override
    public void dispose() {
        if (repaintTimer != null) {
            repaintTimer.stop();
            repaintTimer = null;
        }
        failPendingPdf();
        failPendingSnapshots();   // Canvas 40 D9
        failPendingPrint();   // Canvas 38 D5
        if (engine != null) {
            OffscreenWebView ow = engine;
            engine = null;
            ow.dispose();
        }
    }
}
