/*
 * MIT License
 *
 * Copyright (c) 2019 Steve Hannah
 */
package ca.weblite.webview.swing;

import ca.weblite.webview.AsyncJavascriptFunction;
import ca.weblite.webview.ConsoleDispatcher;
import ca.weblite.webview.EditingCommand;
import ca.weblite.webview.EmbeddedWebView;
import ca.weblite.webview.PasswordDispatcher;
import ca.weblite.webview.PopupDispatcher;
import ca.weblite.webview.WebViewDownloadCallback;
import ca.weblite.webview.WebViewPasswordCallback;
import ca.weblite.webview.JavascriptFunction;
import ca.weblite.webview.WebView;
import ca.weblite.webview.WebViewClickCallback;
import ca.weblite.webview.WebViewDialogCallback;
import ca.weblite.webview.ContentRuleSet;
import ca.weblite.webview.WebViewContentRuleCallback;
import ca.weblite.webview.WebViewContentRuleList;
import ca.weblite.webview.WebViewNavigationCallback;
import ca.weblite.webview.WebViewContextMenuCallback;
import ca.weblite.webview.WebViewPermissionCallback;
import ca.weblite.webview.WebViewPopupCallback;
import ca.weblite.webview.WebViewFocusCallback;
import ca.weblite.webview.WebViewAttachListener;
import ca.weblite.webview.WebViewMouseDispatcher;
import java.awt.AWTEvent;
import java.awt.event.AWTEventListener;
import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import javax.swing.text.JTextComponent;

import java.awt.BorderLayout;
import java.awt.Canvas;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Insets;
import java.awt.KeyboardFocusManager;
import java.awt.Point;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.HierarchyEvent;
import java.awt.event.HierarchyBoundsListener;
import java.awt.event.HierarchyListener;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.KeyEventDispatcher;
import javax.swing.MenuSelectionManager;
import javax.swing.SwingUtilities;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Swing component that embeds a native WebView as a heavyweight child of a
 * Swing container.
 *
 * <p>Internally this component is a {@code JComponent} whose layout contains
 * a single {@link Canvas} (heavyweight) to which the native web view is
 * parented via JAWT.  Because the embedded view is a heavyweight native
 * window/view, it will paint above any lightweight Swing components that
 * happen to overlap the same screen region.  This is the appropriate trade
 * to make when fidelity and input handling are more important than mixing
 * cleanly with arbitrary Swing layering -- if the latter is required, use
 * {@link WebViewLightweightComponent} instead.
 *
 * <p>The native peer is created lazily on {@code addNotify()} (when the
 * underlying Canvas first becomes displayable) and torn down on
 * {@code removeNotify()}.  Configuration applied before that point (URL,
 * init scripts, bindings, debug flag) is replayed at attach time.
 */
public class WebViewHeavyweightComponent extends WebViewComponent {

    /**
     * Cached value of {@link Toolkit#getMenuShortcutKeyMask()}.  The mask
     * never changes once the JVM is up, but reading it is a JNI call that
     * we would otherwise repeat for every key event globally.  Static-final
     * keeps the dispatcher hot-path branch-free.
     *
     * <p>The Ex variant ({@code getMenuShortcutKeyMaskEx}) is Java 10+ only
     * and this project targets Java 1.8; the legacy API returns the
     * old-style {@code InputEvent.CTRL_MASK} / {@code META_MASK} that pairs
     * with {@code KeyEvent.getModifiers()}.
     */
    @SuppressWarnings("deprecation")
    private static final int SHORTCUT_MASK =
            Toolkit.getDefaultToolkit().getMenuShortcutKeyMask();

    private final EmbeddedCanvas canvas;
    private EmbeddedWebView embedded;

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
    private PropertyChangeListener focusOwnerListener;
    private AWTEventListener globalMouseListener;
    private JTextComponent suppressedCaretOwner;
    private boolean originalCaretVisible;

    public WebViewHeavyweightComponent() {
        setLayout(new BorderLayout());
        canvas = new EmbeddedCanvas();
        // Avoid Swing trying to paint over the canvas region:
        canvas.setBackground(java.awt.Color.WHITE);
        add(canvas, BorderLayout.CENTER);
    }

    @Override
    public boolean isHeavyweight() {
        return true;
    }

    @Override
    public WebViewComponent setUrl(String url) {
        pendingUrl = url;
        if (embedded != null) {
            // Resolve the User-Agent for this destination before navigating,
            // so the request carries it (Canvas 21, consultation point (b)).
            applyResolvedUserAgentFor(url);
            navigationDispatcher.expectApplicationNavigation(url);   // Canvas 34 D4
            embedded.navigate(url);
        }
        return this;
    }

    @Override
    public String getUrl() {
        return pendingUrl;
    }

    @Override
    public WebViewComponent setDebug(boolean debug) {
        if (embedded != null) {
            throw new IllegalStateException(
                "setDebug must be called before the component is displayed.");
        }
        this.debug = debug;
        return this;
    }

    @Override
    public WebViewComponent addOnBeforeLoad(String js) {
        pendingInit.add(js);
        if (embedded != null) {
            embedded.addOnBeforeLoad(js);
        }
        return this;
    }

    @Override
    public WebViewComponent eval(String js) {
        if (embedded != null) {
            embedded.eval(js);
        }
        return this;
    }

    @Override
    public CompletableFuture<String> evalAsync(String js) {
        if (js == null) throw new NullPointerException("js");
        EmbeddedWebView e = embedded;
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
        EmbeddedWebView e = embedded;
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
        if (embedded != null) {
            embedded.addJavascriptCallback(name, cb);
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
        if (embedded != null) {
            embedded.addJavascriptFunction(name, fn);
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
        if (embedded != null) {
            embedded.addJavascriptFunction(name, fn);
        }
        return this;
    }

    @Override
    public WebViewComponent dispatch(Runnable r) {
        if (embedded != null) {
            embedded.dispatch(r);
        }
        return this;
    }

    @Override
    public boolean openDevTools() {
        if (embedded == null) return false;
        return embedded.openDevTools();
    }

    @Override
    public void dispose() {
        // Flip the dispatcher's disposed flag BEFORE tearing down the
        // native peer so any in-flight dialog event arriving from the
        // native side mid-teardown returns the safe fallback (void /
        // false / null / empty) without invoking the handler against
        // a half-disposed component.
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
        if (embedded != null) {
            EmbeddedWebView e = embedded;
            embedded = null;
            contentRuleCallbackInstalled = false;   // Canvas 37 D9: a new peer starts bare
            e.dispose();
        }
    }

    @Override
    public Dimension getPreferredSize() {
        Dimension d = super.getPreferredSize();
        if (d == null || (d.width <= 0 && d.height <= 0)) {
            return new Dimension(800, 600);
        }
        return d;
    }

    /**
     * A web view has no intrinsic minimum size -- it renders at
     * whatever size it is given -- so this reports an empty one.
     *
     * <p>Without the override the answer comes from the embedded
     * {@link Canvas}: a peered AWT canvas reports its <em>current</em>
     * size as its minimum size on every platform
     * ({@code LWCanvasPeer.getMinimumSize} on macOS,
     * {@code WComponentPeer.getMinimumSize} on Windows,
     * {@code XComponentPeer.getMinimumSize} on X11), and this
     * component's {@code BorderLayout} passes that on as its own.  The
     * component then claims it can never be narrower or shorter than it
     * happens to be, which is untrue and which breaks callers that
     * consult minimum sizes.  The sharpest case: a {@code JSplitPane}
     * computes its divider's drag range from its children's minimums,
     * once, when the drag begins -- so with such a child on each side
     * the range collapses onto the divider's current position and the
     * split cannot be resized by dragging at all, however faithfully
     * the mouse events arrive.
     *
     * <p>An explicit {@code setMinimumSize} by the application still
     * wins; only the peer's accidental answer is shadowed.  Preferred
     * sizing is deliberately left alone, so ordinary layout is
     * unaffected -- this changes only how far the component says it may
     * be shrunk.  {@link WebViewLightweightComponent} hosts no canvas
     * and already answers this way, so the two modes now agree.
     */
    @Override
    public Dimension getMinimumSize() {
        if (isMinimumSizeSet()) {
            return super.getMinimumSize();
        }
        return new Dimension(0, 0);
    }

    @Override
    public void addNotify() {
        super.addNotify();
        if (editingShortcutDispatcher == null) {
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
        if (focusOwnerListener == null) {
            focusOwnerListener = new PropertyChangeListener() {
                @Override
                public void propertyChange(PropertyChangeEvent evt) {
                    handleFocusOwnerChange(evt.getNewValue());
                }
            };
            KeyboardFocusManager
                .getCurrentKeyboardFocusManager()
                .addPropertyChangeListener("focusOwner", focusOwnerListener);
        }
        // Belt-and-suspenders mouse listener: PropertyChangeListener on
        // focusOwner may not fire on Windows when Win32 keyboard focus is
        // on a foreign HWND (WebView2's child HWND) -- AWT's internal
        // focus tracking can desync.  An AWTEventListener for mouse
        // events fires for every mouse press in the JVM regardless of
        // focus state, so it can reliably trigger the native focus
        // release when the user clicks outside the WebView.
        if (globalMouseListener == null) {
            globalMouseListener = new AWTEventListener() {
                @Override
                public void eventDispatched(AWTEvent event) {
                    handleGlobalMouseEvent(event);
                }
            };
            Toolkit.getDefaultToolkit().addAWTEventListener(
                globalMouseListener, AWTEvent.MOUSE_EVENT_MASK);
        }
    }

    @Override
    public void removeNotify() {
        if (globalMouseListener != null) {
            Toolkit.getDefaultToolkit()
                .removeAWTEventListener(globalMouseListener);
            globalMouseListener = null;
        }
        if (focusOwnerListener != null) {
            KeyboardFocusManager
                .getCurrentKeyboardFocusManager()
                .removePropertyChangeListener("focusOwner", focusOwnerListener);
            focusOwnerListener = null;
        }
        if (editingShortcutDispatcher != null) {
            KeyboardFocusManager
                .getCurrentKeyboardFocusManager()
                .removeKeyEventDispatcher(editingShortcutDispatcher);
            editingShortcutDispatcher = null;
        }
        super.removeNotify();
    }

    private void handleGlobalMouseEvent(AWTEvent event) {
        if (embedded == null) return;
        if (event.getID() != java.awt.event.MouseEvent.MOUSE_PRESSED) return;
        Object src = event.getSource();
        if (!(src instanceof Component)) return;
        Component target = (Component) src;
        boolean debug = Boolean.getBoolean("ca.weblite.webview.debugShortcut");
        // Click landed inside the WebView -- WebView2 is taking focus
        // legitimately, no native release needed.
        if (target == this || SwingUtilities.isDescendingFrom(target, this)) {
            if (debug) System.err.println(
                "[webview-focus] mouse-press ignored (inside WebView): "
                + target.getClass().getName());
            return;
        }
        Window myWindow = SwingUtilities.getWindowAncestor(this);
        Window targetWindow = SwingUtilities.getWindowAncestor(target);
        if (myWindow == null || targetWindow != myWindow) {
            if (debug) System.err.println(
                "[webview-focus] mouse-press ignored (different window): "
                + target.getClass().getName());
            return;
        }
        if (debug) System.err.println(
            "[webview-focus] mouse-press releaseNativeFocus on target="
            + target.getClass().getName());
        embedded.releaseNativeFocus();
        // Also restore the suppressed caret in case the native LostFocus
        // event won't fire reliably -- WebView2 only fires LostFocus when
        // its hosted content (an inner DOM element) loses focus.  If the
        // user clicked the page background without selecting anything,
        // no inner element ever held focus, so LostFocus never fires when
        // we forcibly release Win32 focus via SetFocus.  Restoring here
        // makes the path independent of the native event.
        restoreSuppressedCaret();
    }

    private void handleFocusOwnerChange(Object newOwner) {
        boolean debug = Boolean.getBoolean("ca.weblite.webview.debugShortcut");
        if (embedded == null) {
            if (debug) System.err.println(
                "[webview-focus] focusOwner change ignored: embedded == null");
            return;
        }
        if (!(newOwner instanceof Component)) {
            if (debug) System.err.println(
                "[webview-focus] focusOwner change ignored: newOwner not Component ("
                + (newOwner == null ? "null" : newOwner.getClass().getName()) + ")");
            return;
        }
        Component owner = (Component) newOwner;
        // Focus moved INTO the WebView -- no native release needed.
        if (owner == this || SwingUtilities.isDescendingFrom(owner, this)) {
            if (debug) System.err.println(
                "[webview-focus] focusOwner change ignored: focus moved into WebView ("
                + owner.getClass().getName() + ")");
            return;
        }
        // Focus moved to an unrelated top-level window -- not our problem.
        Window myWindow = SwingUtilities.getWindowAncestor(this);
        Window ownerWindow = SwingUtilities.getWindowAncestor(owner);
        if (myWindow == null || ownerWindow != myWindow) {
            if (debug) System.err.println(
                "[webview-focus] focusOwner change ignored: different window ("
                + owner.getClass().getName() + ")");
            return;
        }
        if (debug) System.err.println(
            "[webview-focus] releaseNativeFocus on focusOwner="
            + owner.getClass().getName());
        // AWT moved focus to a Swing component in our window that isn't
        // part of the WebView.  On Windows, Win32 keyboard focus may still
        // be on the WebView2 child HWND; force it back to the AWT parent
        // HWND so the new Swing focus owner actually receives keystrokes.
        // No-op on macOS / Linux.
        embedded.releaseNativeFocus();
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
        if (embedded == null) {
            return false;
        }
        if (!isShowing()) {
            return false;
        }
        Window myWindow = SwingUtilities.getWindowAncestor(this);
        if (myWindow == null || !myWindow.isFocused()) {
            return false;
        }
        // Default to deferring to Swing.  Only dispatch to the WebView
        // when we have positive evidence the user is interacting with
        // it: either AWT focus is inside the component (Linux
        // lightweight / sometimes Windows), or the native WebView is
        // first responder (macOS, where AWT focus stays on the previously
        // focused Swing component while WKWebView holds AppKit focus).
        Component focusOwner = KeyboardFocusManager
            .getCurrentKeyboardFocusManager()
            .getFocusOwner();
        boolean focusInWebView = focusOwner != null
            && (focusOwner == this
                || SwingUtilities.isDescendingFrom(focusOwner, this));
        boolean nativeFocusOnWebView = embedded.isNativeFirstResponder();
        if (!focusInWebView && !nativeFocusOnWebView) {
            return false;
        }
        if (Boolean.getBoolean("ca.weblite.webview.debugShortcut")) {
            System.err.println(
                "[webview-editing-shortcut] heavyweight dispatch cmd="
                + cmd + " focusOwner="
                + (focusOwner == null ? "null" : focusOwner.getClass().getName())
                + " focusInWebView=" + focusInWebView
                + " nativeFR=" + nativeFocusOnWebView);
        }
        embedded.executeEditingCommand(cmd);
        return true;
    }

    @Override
    protected void applyUserAgentToPeer(String ua) {
        EmbeddedWebView e = embedded;
        if (e != null) {
            e.setUserAgent(ua);
        }
    }

    @Override
    protected void applyUserAgentResolverToPeer(java.util.function.Function<String, String> resolver) {
        EmbeddedWebView e = embedded;
        if (e != null) {
            e.setUserAgentResolver(resolver);
        }
    }

    @Override
    protected void clearCacheOnPeer() {
        EmbeddedWebView e = embedded;
        if (e != null) {
            e.clearCache();
        }
    }

    /** Canvas 38 op 6: the engine's print dialog, relayed to {@code cb}. */
    @Override
    protected boolean printOnPeer(final ca.weblite.webview.WebViewPrintCallback cb) {
        EmbeddedWebView e = embedded;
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

    /** Whether the Windows {@code window.print} script is installed (Canvas 38 D6). */
    private boolean windowsPrintScriptInstalled;

    /**
     * Canvas 38 D6: WebView2 reports no event for {@code window.print()}, so
     * while a print handler is installed each new document's
     * {@code window.print} calls back into the component.  Once per component.
     */
    @Override
    protected void onPrintHandlerInstalled() {
        if (windowsPrintScriptInstalled
                || !System.getProperty("os.name", "").toLowerCase().startsWith("windows")) {
            return;
        }
        windowsPrintScriptInstalled = true;
        Runnable install = () -> {
            pendingBindings.put(ca.weblite.webview.PrintDialogs.CALLBACK_NAME,
                    arg -> dispatchPrintRequest(ca.weblite.webview.PrintDialogs.firstStringArg(arg)));
            if (embedded != null) {
                embedded.addJavascriptCallback(ca.weblite.webview.PrintDialogs.CALLBACK_NAME,
                        pendingBindings.get(ca.weblite.webview.PrintDialogs.CALLBACK_NAME));
            }
            addOnBeforeLoad(ca.weblite.webview.PrintDialogs.WINDOWS_SCRIPT);
        };
        if (javax.swing.SwingUtilities.isEventDispatchThread()) {
            install.run();
        } else {
            javax.swing.SwingUtilities.invokeLater(install);
        }
    }

    /** Canvas 40 op 6: the engine draws it; the outcome is relayed into the
     *  component's request. */
    @Override
    protected boolean takeSnapshotOnPeer(final ca.weblite.webview.Snapshots.Request r) {
        EmbeddedWebView e = embedded;
        if (e == null) {
            return false;
        }
        e.takeSnapshot().whenComplete((img, t) -> {
            if (t == null) {
                r.complete(img);
            } else {
                r.fail((t instanceof java.util.concurrent.CompletionException
                        && t.getCause() != null ? t.getCause() : t).getMessage());
            }
        });
        return true;
    }

    @Override
    protected boolean printToPdfOnPeer(java.io.File out,
                                       ca.weblite.webview.PdfOptions o,
                                       final ca.weblite.webview.WebViewPdfCallback cb) {
        EmbeddedWebView e = embedded;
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

    // ------------------------------------------------------------------
    // Canvas 37: content rule lists
    // ------------------------------------------------------------------

    /** Canvas 37 D9: whether the Windows request callback is installed. */
    private boolean contentRuleCallbackInstalled;

    private void replayContentRules(EmbeddedWebView e) {
        if (ContentRuleSet.usesJavaMatcher()) {
            if (!contentRules.isEmpty()) syncWindowsContentRules(e);
            return;
        }
        for (WebViewContentRuleList l : contentRules.lists()) {
            e.addContentRuleList(l);
        }
    }

    /** Canvas 37 D9, D11: install or clear the request callback and replace
     *  the cosmetic script to match the current set. */
    private void syncWindowsContentRules(EmbeddedWebView e) {
        if (contentRules.isEmpty()) {
            if (contentRuleCallbackInstalled) {
                e.setContentRuleCallback(null);
                contentRuleCallbackInstalled = false;
            }
            e.setContentRuleScript("");
            return;
        }
        if (!contentRuleCallbackInstalled) {
            e.setContentRuleCallback(new WebViewContentRuleCallback() {
                @Override
                public int onResourceRequested(String url, String pageUrl, int type) {
                    return contentRules.decide(url, pageUrl, type);
                }
            });
            contentRuleCallbackInstalled = true;
        }
        e.setContentRuleScript(contentRules.cosmeticScript());
    }

    @Override
    protected void contentRuleListAdded(WebViewContentRuleList list) {
        EmbeddedWebView e = embedded;
        if (e == null) return;
        try {
            if (ContentRuleSet.usesJavaMatcher()) syncWindowsContentRules(e);
            else e.addContentRuleList(list);
        } catch (IllegalStateException ignored) {
            // disposed concurrently
        }
    }

    @Override
    protected void contentRuleListRemoved(WebViewContentRuleList list) {
        EmbeddedWebView e = embedded;
        if (e == null) return;
        try {
            if (ContentRuleSet.usesJavaMatcher()) syncWindowsContentRules(e);
            else e.removeContentRuleList(list);
        } catch (IllegalStateException ignored) {
            // disposed concurrently
        }
    }

    @Override
    protected void contentRuleListsCleared() {
        EmbeddedWebView e = embedded;
        if (e == null) return;
        try {
            if (ContentRuleSet.usesJavaMatcher()) syncWindowsContentRules(e);
            else e.removeAllContentRuleLists();
        } catch (IllegalStateException ignored) {
            // disposed concurrently
        }
    }

    /** Canvas 39 D1. */
    @Override
    protected boolean isEngineCreated() {
        return embedded != null;
    }

    private void createPeer() {
        if (embedded != null || !canvas.isDisplayable()) {
            return;
        }
        try {
            if (pendingAdoptPopupId != 0L) {
                // Adopt a retained popup child (PopupDisposition.ADOPT) into
                // this component's surface instead of creating a fresh engine.
                embedded = EmbeddedWebView.adopt(
                    canvas, pendingAdoptPopupId, debug);
            } else {
                // Canvas 39 D2: never fall back to the shared store.
                if (isEphemeral()
                        && !ca.weblite.webview.EphemeralData.isAvailable(true)) {
                    throw new IllegalStateException(
                        ca.weblite.webview.EphemeralData.NOT_AVAILABLE);
                }
                embedded = EmbeddedWebView.attach(canvas, debug, isEphemeral());
            }
        } catch (RuntimeException ex) {
            embedded = null;
            throw ex;
        }
        // Install the console bridge BEFORE replaying user config so the
        // shim observes every subsequent init script's console output,
        // including any user init script that itself calls console.* at
        // document-start.  Goes directly through `embedded` rather than
        // through this component's addJavascriptCallback, which would
        // reject the reserved-prefix name.
        embedded.addOnBeforeLoad(ConsoleDispatcher.SHIM_JS);
        embedded.addJavascriptCallback("__webview_console__",
            new WebView.JavascriptCallback() {
                @Override
                public void run(String arg) {
                    consoleDispatcher.dispatch(arg);
                }
            });
        // Install the DOM mouse-event bridge alongside the console bridge:
        // same pattern, separate channel.  The flag sink wraps eval and
        // addOnBeforeLoad in try/catch so a late state-change call during
        // teardown can't propagate IllegalStateException out of the
        // dispatcher.
        embedded.addOnBeforeLoad(WebViewMouseDispatcher.SHIM_JS);
        embedded.addJavascriptCallback(WebViewMouseDispatcher.CHANNEL_NAME,
            new WebView.JavascriptCallback() {
                @Override
                public void run(String arg) {
                    mouseDispatcher.dispatch(arg);
                }
            });
        mouseDispatcher.attachFlagSink(new WebViewMouseDispatcher.FlagSink() {
            @Override
            public void eval(String js) {
                EmbeddedWebView e = embedded;
                if (e == null) return;
                try { e.eval(js); } catch (IllegalStateException ignored) {}
            }
            @Override
            public void addOnBeforeLoad(String js) {
                EmbeddedWebView e = embedded;
                if (e == null) return;
                try { e.addOnBeforeLoad(js); } catch (IllegalStateException ignored) {}
            }
        });
        for (String js : pendingInit) {
            embedded.addOnBeforeLoad(js);
        }
        for (Map.Entry<String, WebView.JavascriptCallback> e : pendingBindings.entrySet()) {
            embedded.addJavascriptCallback(e.getKey(), e.getValue());
        }
        for (Map.Entry<String, JavascriptFunction> e : pendingSyncFunctions.entrySet()) {
            embedded.addJavascriptFunction(e.getKey(), e.getValue());
        }
        for (Map.Entry<String, AsyncJavascriptFunction> e : pendingAsyncFunctions.entrySet()) {
            embedded.addJavascriptFunction(e.getKey(), e.getValue());
        }
        // Apply any custom User-Agent BEFORE the first navigate so the
        // initial request carries it.  With no resolver installed this
        // resolves to pendingUserAgent, i.e. the pre-1.5.0 behaviour.
        String initialUa = resolveUserAgentFor(pendingUrl);
        if (initialUa != null) {
            embedded.setUserAgent(initialUa);
        }
        // Push the resolver down so the engine-driven popup path can key a
        // child's UA off the child's own target URL (consultation point (c)).
        if (pendingUserAgentResolver != null) {
            embedded.setUserAgentResolver(pendingUserAgentResolver);
        }
        // Canvas 37 D6: the applied content rule lists, replayed before the
        // first navigate so they govern its first request.
        replayContentRules(embedded);
        // Canvas 34 D5: the navigation bridge, installed before the first
        // navigate so no navigation of this view escapes the decision.  It
        // answers synchronously on the native UI thread (no EDT hop).
        embedded.setNavigationCallback(new WebViewNavigationCallback() {
            @Override
            public boolean onNavigationRequested(String url, String currentUrl,
                                                 int cause) {
                return navigationDispatcher.dispatch(url, currentUrl, cause);
            }
        });
        // Canvas 36 D6: the context-menu bridge.  The engine asks it, on its
        // UI thread, for application items just before it opens its own
        // menu, and calls it when the user chooses one.
        embedded.setContextMenuCallback(new WebViewContextMenuCallback() {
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
        embedded.setPermissionCallback(new WebViewPermissionCallback() {
            @Override
            public int onPermissionRequested(long id, String origin,
                                             String url, int kinds) {
                return permissionDispatcher.dispatch(id, origin, url, kinds);
            }
        });
        // Canvas 38 D6: the page's window.print(), decided on the EDT.
        embedded.setPrintRequestCallback(url -> dispatchPrintRequest(url));
        // An adopted popup already carries the engine's own in-flight
        // navigation (the original request WebKit drove into the child, POST
        // body intact); navigating pendingUrl here would clobber it.  Only
        // navigate for the normal engine-creating path.
        if (pendingAdoptPopupId == 0L) {
            navigationDispatcher.expectApplicationNavigation(pendingUrl);   // Canvas 34 D4
            embedded.navigate(pendingUrl);
        }
        sizeNative();
        // On macOS the WKWebView attaches asynchronously: the sizeNative()
        // above runs before the native view exists and is a no-op, and a
        // frame that never receives a later AWT resize would leave the
        // WebView at a zero/stale frame (blank).  Re-run sizeNative() once
        // the attach resolves.  The listener fires on the EDT (immediately
        // on the next tick on Windows/Linux, where attach is synchronous).
        embedded.addOnAttachComplete(new WebViewAttachListener() {
            @Override
            public void onAttached(EmbeddedWebView webView) {
                sizeNative();
            }
            @Override
            public void onAttachFailed(EmbeddedWebView webView, Throwable cause) {
                // Engine is unusable; existing teardown paths discard it.
            }
        });
        // Install the native focus callback so we can mirror WKWebView's
        // first-responder state into Swing's visual focus indicators.
        // The lambda is anchored in EmbeddedWebView.heap via
        // setFocusCallback so the JVM doesn't collect it while the
        // native side holds a global ref.
        embedded.setFocusCallback(new WebViewFocusCallback() {
            @Override
            public void invoke(boolean became) {
                SwingUtilities.invokeLater(new Runnable() {
                    @Override
                    public void run() {
                        handleNativeFocusChange(became);
                    }
                });
            }
        });
        // Install the native click callback so a press inside the
        // WebView's native surface can drive Swing's outside-click popup
        // dismissal -- AWT's MouseGrabber AWTEventListener never sees
        // these presses because the heavyweight peer receives them
        // directly from the OS.  The lambda is anchored in
        // EmbeddedWebView.heap via setClickCallback so the JVM does not
        // collect it while the native side holds a global ref.
        embedded.setClickCallback(new WebViewClickCallback() {
            @Override
            public void invoke() {
                SwingUtilities.invokeLater(new Runnable() {
                    @Override
                    public void run() {
                        handleNativeClick();
                    }
                });
            }
        });
        // Install the dialog bridge so JS alert/confirm/prompt and
        // <input type=file> route to the per-component
        // WebViewDialogHandler.  Anchored in EmbeddedWebView.heap by
        // setDialogCallback so the JVM does not collect the lambda
        // while the native side holds a global ref.  Each method
        // delegates to dialogDispatcher.dispatch*, which does the
        // EDT hop via SwingUtilities.invokeAndWait and returns the
        // handler's answer to the native completion handler.
        embedded.setDialogCallback(new WebViewDialogCallback() {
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
        // detection/fill script at document-start and route its native
        // login-submission / fill-request messages to the per-component
        // PasswordDispatcher.  The frameUrl arg is the native-stamped
        // trusted origin.  Anchored in EmbeddedWebView.heap by
        // setPasswordCallback so the JVM does not collect the lambda while
        // the native side holds a global ref.
        embedded.addOnBeforeLoad(PasswordDispatcher.SHIM_JS);
        embedded.setPasswordCallback(new WebViewPasswordCallback() {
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
        // Install the popup bridge so window.open / target=_blank route to
        // the per-component WebViewPopupHandler.  onPopupRequested returns
        // the allow/deny decision synchronously on the native UI thread (no
        // EDT hop); onPopupOpened / onPopupClosed are async notifications the
        // dispatcher marshals to the EDT via invokeLater.
        embedded.setPopupCallback(new WebViewPopupCallback() {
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
        // Install the download bridge so a page-initiated download routes to
        // the per-component WebViewDownloadHandler.  onDownloadRequested is
        // answered synchronously (the dispatcher does the EDT hop with
        // invokeAndWait and hands the destination back to the native engine,
        // which is blocked waiting for it); onDownloadProgress and
        // onDownloadCompleted are async notifications the dispatcher
        // coalesces and marshals to the EDT via invokeLater.
        embedded.setDownloadCallback(new WebViewDownloadCallback() {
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
        // (PopupDisposition.ADOPT reclaim) through this engine.
        popupDispatcher.setReclaimSink(new PopupDispatcher.ReclaimSink() {
            @Override
            public void discard(long popupId) {
                EmbeddedWebView e = embedded;
                if (e == null) return;
                try {
                    e.discardRetainedPopup(popupId);
                } catch (RuntimeException ignored) {
                    // Reclaim is best-effort; teardown must not fail on it.
                }
            }
        });
        // Seed the peer's initial visibility from the component's current
        // showing state.  The HierarchyListener (see EmbeddedCanvas) only
        // fires on SHOWING_CHANGED *transitions*, and any hide-transition
        // that occurred before `embedded` was assigned was dropped (the
        // listener early-returns while embedded == null).  Without this
        // seed a peer created while its Swing region is not showing -- e.g.
        // the component is built inside a not-selected JTabbedPane tab or
        // other not-showing nested container -- would default to visible
        // and paint over whatever region is actually showing.  On macOS
        // the native attach is asynchronous and the dispatch queue is
        // FIFO, so this setVisible(false) is ordered after the attach
        // epilogue's addSubview: and reliably hides the WKWebView even
        // when the attach completes after the tab has been deselected.
        embedded.setVisible(isShowing());
    }

    private void handleNativeClick() {
        // Close any open Swing popup (JPopupMenu, JMenu, JComboBox
        // dropdown, tooltip).  Standard Swing dismisses popups when the
        // user clicks outside them via BasicPopupMenuUI's MouseGrabber
        // AWTEventListener -- but that listener only sees mouse events
        // that flow through AWT's event queue, and the heavyweight
        // native peer receives clicks directly from the OS.  Forwarding
        // the dismiss action here restores the expected behaviour.
        // clearSelectedPath() is a no-op when no popup is selected, so
        // it is safe to call on every click without checking first.
        MenuSelectionManager.defaultManager().clearSelectedPath();
    }

    private void handleNativeFocusChange(boolean became) {
        if (became) {
            if (suppressedCaretOwner != null) {
                // Already suppressed a caret in a prior transition; the
                // native first-responder state can flip during page
                // navigation or transient widget focus inside the page,
                // and we don't want to overwrite the saved restore state.
                return;
            }
            Component owner = KeyboardFocusManager
                .getCurrentKeyboardFocusManager()
                .getFocusOwner();
            if (owner instanceof JTextComponent) {
                JTextComponent jtc = (JTextComponent) owner;
                suppressedCaretOwner = jtc;
                if (jtc.getCaret() != null) {
                    originalCaretVisible = jtc.getCaret().isVisible();
                    jtc.getCaret().setVisible(false);
                }
            }
        } else {
            restoreSuppressedCaret();
        }
    }

    private void restoreSuppressedCaret() {
        if (suppressedCaretOwner == null) return;
        JTextComponent jtc = suppressedCaretOwner;
        suppressedCaretOwner = null;
        if (jtc.getCaret() != null) {
            jtc.getCaret().setVisible(true);
        }
        // setVisible(true) sets the field, but DefaultCaret only restarts
        // its blink timer on a focusGained event.  In the AWT-vs-Win32
        // focus-desync scenario (Win32 focus moved to WebView2 while
        // AWT's focus owner stayed on the JTextField), AWT never fired
        // a focusLost/focusGained pair on the JTextField, so DefaultCaret
        // believes it never lost focus -- but its blink state may be
        // dead anyway.  Dispatch a synthetic FOCUS_GAINED to retrigger
        // DefaultCaret.focusGained, which restarts the blink timer.
        jtc.dispatchEvent(new java.awt.event.FocusEvent(
            jtc, java.awt.event.FocusEvent.FOCUS_GAINED));
    }

    private void sizeNative() {
        if (embedded == null) {
            return;
        }
        Dimension d = canvas.getSize();
        if (d.width <= 0 || d.height <= 0) {
            return;
        }
        // Send the canvas's position in the AWT Window's content-pane
        // coordinates (top-left origin).  The native side translates into
        // its host NSView's coordinate space; when the host is
        // NSWindow.contentView this is what positions the WKWebView so it
        // overlays only the canvas region, not the entire window.
        int x = 0, y = 0;
        Window window = SwingUtilities.getWindowAncestor(canvas);
        if (window != null) {
            Point inWindow = SwingUtilities.convertPoint(canvas, 0, 0, window);
            Insets insets = window.getInsets();
            x = inWindow.x - insets.left;
            y = inWindow.y - insets.top;
        }
        embedded.setBounds(x, y, d.width, d.height);
    }

    private final class EmbeddedCanvas extends Canvas {

        private volatile boolean peerAttached = false;

        EmbeddedCanvas() {
            ComponentAdapter ca = new ComponentAdapter() {
                @Override
                public void componentResized(ComponentEvent e) {
                    sizeNative();
                }
                @Override
                public void componentMoved(ComponentEvent e) {
                    sizeNative();
                }
            };
            addComponentListener(ca);

            // Fix 3: follow the canvas when an ancestor moves or resizes.
            // The native view is positioned in window-content coordinates,
            // but dragging an ancestor (a JInternalFrame across a
            // JDesktopPane, a split pane's divider moving our container)
            // changes where the canvas sits in the window without moving it
            // within its parent -- so AWT fires no componentMoved on it, and
            // on macOS the WKWebView would stay where it was.
            addHierarchyBoundsListener(new HierarchyBoundsListener() {
                @Override
                public void ancestorMoved(HierarchyEvent e) {
                    if (isShowing()) sizeNative();
                }
                @Override
                public void ancestorResized(HierarchyEvent e) {
                    if (isShowing()) sizeNative();
                }
            });

            // Track visibility transitions so the native WebView hides when
            // its tab in a JTabbedPane is deselected, when an ancestor is
            // hidden, etc.  The native view is parented to NSWindow's
            // contentView (not into Swing's layout) so without this it
            // would happily paint over whatever Swing tab is active.
            addHierarchyListener(new HierarchyListener() {
                @Override
                public void hierarchyChanged(HierarchyEvent e) {
                    if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) == 0) {
                        return;
                    }
                    if (embedded == null) return;
                    boolean showing = isShowing();
                    embedded.setVisible(showing);
                    if (showing) {
                        sizeNative();
                    }
                }
            });

            // Note: there used to be AWT mouse/focus listeners here that
            // forwarded clicks/focus-gained to embedded.requestFocus().
            // They are removed because on Linux they appeared to cause AWT
            // to alter the canvas's X11 event-mask setup in a way that
            // broke rendering of the embedded popup.  Click-to-focus is
            // now handled entirely native-side (a button-press-event hook
            // on the WebKitWebView calls XSetInputFocus on the popup).
            // For programmatic focus from Java code, call
            // EmbeddedWebView.requestFocus() directly.
        }

        @Override
        public void removeNotify() {
            peerAttached = false;
            dispose();
            super.removeNotify();
        }

        @Override
        public void paint(java.awt.Graphics g) {
            // The native peer creation has to happen *after* the underlying
            // platform window/view has been instantiated, which on macOS is
            // an async hop from EDT to the AppKit main thread inside Canvas.
            // addNotify().  Hooking into the first paint gives us a moment
            // when both the EDT view tree and the AppKit-side NSView are
            // guaranteed to exist, so the JAWT lock can succeed.
            if (!peerAttached) {
                peerAttached = true;
                createPeer();
            }
            // Otherwise no-op -- the native webview paints over this Canvas.
        }

        @Override
        public void update(java.awt.Graphics g) {
            paint(g);
        }
    }
}
