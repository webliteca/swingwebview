/*
 * MIT License
 *
 * Copyright (c) 2019 Steve Hannah
 */
package ca.weblite.webview.swing;

import ca.weblite.webview.ConsoleDispatcher;
import ca.weblite.webview.ContentRuleSet;
import ca.weblite.webview.ContextMenuDispatcher;
import ca.weblite.webview.ConsoleListener;
import ca.weblite.webview.DialogDispatcher;
import ca.weblite.webview.DownloadDispatcher;
import ca.weblite.webview.PasswordDispatcher;
import ca.weblite.webview.NavigationDispatcher;
import ca.weblite.webview.PermissionDispatcher;
import ca.weblite.webview.PopupDispatcher;
import ca.weblite.webview.JavaScriptEvalException;
import ca.weblite.webview.PdfOptions;
import ca.weblite.webview.PdfPrinting;
import ca.weblite.webview.WebView;
import ca.weblite.webview.WebViewCredential;
import ca.weblite.webview.WebViewCredentialStore;
import ca.weblite.webview.WebViewContentRuleList;
import ca.weblite.webview.WebViewContentRules;
import ca.weblite.webview.WebViewDialogHandler;
import ca.weblite.webview.WebViewDownloadHandler;
import ca.weblite.webview.WebViewFillPasswordHandler;
import ca.weblite.webview.WebViewNavigationHandler;
import ca.weblite.webview.WebViewPermissionHandler;
import ca.weblite.webview.WebViewPopupHandler;
import ca.weblite.webview.WebViewMouseDispatcher;
import ca.weblite.webview.WebViewMouseListener;
import ca.weblite.webview.WebViewContextMenuContributor;
import ca.weblite.webview.WebViewPdfCallback;
import ca.weblite.webview.WebViewSavePasswordHandler;

import java.io.File;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import javax.swing.SwingUtilities;
import javax.swing.JComponent;

/**
 * Base class for Swing components that host a native WebView.
 *
 * <p>Most callers don't need to think about heavyweight vs lightweight --
 * use the {@link #create()} factory and the right mode for the current
 * platform is picked for you (heavyweight on macOS / Windows, lightweight
 * on Linux).  Override with the {@code ca.weblite.webview.mode} system
 * property if you need a specific mode.
 *
 * <p>Two concrete implementations are provided:
 * <ul>
 *   <li>{@link WebViewHeavyweightComponent} -- the native WebView is embedded
 *       as a child of a heavyweight AWT peer and renders directly over the
 *       Swing hierarchy.  Highest fidelity and best performance, but
 *       interacts with the Z-order in the usual heavyweight-vs-lightweight
 *       manner (it will paint over any Swing components occupying the same
 *       region).</li>
 *   <li>{@link WebViewLightweightComponent} -- the native WebView is rendered
 *       into an off-screen buffer and the pixels are drawn into the Swing
 *       component using {@code Graphics2D}.  Composites cleanly with the
 *       rest of the Swing hierarchy at the cost of additional copy overhead
 *       and the need to forward Swing input events back into the native
 *       engine.</li>
 * </ul>
 *
 * <p>Configuration methods (URL, init scripts, bindings) may be called at any
 * time; pending configuration is applied as soon as the component becomes
 * displayable.  After that, the same methods take effect immediately on the
 * underlying native WebView.
 */
public abstract class WebViewComponent extends JComponent {

    /** Prefix on JS binding names reserved for this library's internal
     *  channels.  Callers passing a name starting with this prefix to
     *  {@link #addJavascriptCallback(String, WebView.JavascriptCallback)}
     *  must be rejected with {@code IllegalArgumentException}. */
    public static final String RESERVED_BINDING_PREFIX = "__webview_";

    /** Per-component console fan-out hub.  Owned by every instance for the
     *  lifetime of the component; survives the native peer's create/destroy
     *  cycle so listeners registered before display still receive messages
     *  once the engine attaches and the JS shim starts feeding them. */
    protected final ConsoleDispatcher consoleDispatcher = new ConsoleDispatcher();

    /** Per-component DOM mouse-event fan-out hub.  Same lifecycle and
     *  buffer-pre-attach semantics as {@link #consoleDispatcher}: listeners
     *  registered before display are remembered and start receiving events
     *  once the native peer attaches and the JS shim is installed. */
    protected final WebViewMouseDispatcher mouseDispatcher = new WebViewMouseDispatcher(this);

    /** Per-component browser-dialog fan-out hub.  Holds the active
     *  {@link WebViewDialogHandler} and marshals each native-side
     *  alert / confirm / prompt / file-picker request onto the Swing
     *  EDT.  Subclasses install a {@link ca.weblite.webview.WebViewDialogCallback}
     *  on their native peer at peer-attach time that delegates to this
     *  dispatcher's {@code dispatch*} methods. */
    protected final DialogDispatcher dialogDispatcher = new DialogDispatcher(this);

    /** Per-component fan-out hub for browser-initiated popups
     *  ({@code window.open}).  Subclasses install a
     *  {@link ca.weblite.webview.WebViewPopupCallback} on their native peer at
     *  peer-attach time that delegates to this dispatcher's {@code dispatch*}
     *  methods. */
    protected final PopupDispatcher popupDispatcher = new PopupDispatcher(this);

    /** Per-component hub for navigation decisions (Canvas 34).  Subclasses
     *  install a {@link ca.weblite.webview.WebViewNavigationCallback} on
     *  their native peer at attach time, before the first navigation, that
     *  delegates to {@link NavigationDispatcher#dispatch}, and call
     *  {@link NavigationDispatcher#expectApplicationNavigation} before each
     *  native navigate they make. */
    protected final NavigationDispatcher navigationDispatcher =
        new NavigationDispatcher(this);

    /** The applied content rule lists (Canvas 37 D6).  Subclasses replay
     *  them to the peer at attach, before the first navigation, and forward
     *  later changes through the {@code contentRule*} hooks. */
    protected final ContentRuleSet contentRules = new ContentRuleSet();

    /** Per-component hub for media-capture permission requests (Canvas 35).
     *  Subclasses install a {@link ca.weblite.webview.WebViewPermissionCallback}
     *  on their native peer at attach time, before the first navigation, that
     *  delegates to {@link PermissionDispatcher#dispatch}, and dispose it with
     *  the component. */
    protected final PermissionDispatcher permissionDispatcher =
        new PermissionDispatcher(this);

    /** Per-component hub for application items in the engine's own
     *  context menu (Canvas 36).  Subclasses install a
     *  {@link ca.weblite.webview.WebViewContextMenuCallback} that forwards
     *  to it at attach. */
    protected final ContextMenuDispatcher contextMenuDispatcher =
        new ContextMenuDispatcher(this, mouseDispatcher);

    /** Per-component fan-out hub for browser-initiated file downloads
     *  ({@code <a download>}, a {@code Content-Disposition: attachment}
     *  response, or a body the engine will not render inline).  Holds the
     *  active {@link WebViewDownloadHandler}, marshals the destination
     *  decision onto the EDT synchronously, coalesces progress, and
     *  guarantees exactly one terminal event per download.  Subclasses
     *  install a {@link ca.weblite.webview.WebViewDownloadCallback} on their
     *  native peer at peer-attach time that delegates to this dispatcher's
     *  {@code dispatch*} methods. */
    protected final DownloadDispatcher downloadDispatcher = new DownloadDispatcher(this);

    /** Per-component hub for the password manager (login-submission
     *  capture + autofill + credential store).  Subclasses inject
     *  {@link PasswordDispatcher#SHIM_JS} and install a
     *  {@link ca.weblite.webview.WebViewPasswordCallback} on their native
     *  peer at peer-attach time that delegates to this dispatcher. */
    protected final PasswordDispatcher passwordDispatcher = new PasswordDispatcher(this);

    /** When non-zero, this component was created via {@link #adoptPopup} and
     *  its peer, at attach time, adopts the pre-existing native popup child
     *  with this engine-assigned id rather than creating a fresh engine.
     *  Zero (the default) means normal, engine-creating construction. */
    protected long pendingAdoptPopupId = 0L;

    /** Implementation mode for {@link #create(Mode)}. */
    public enum Mode {
        /** Native WebView embedded as a heavyweight AWT peer.  Highest
         *  fidelity on macOS and Windows.  On Linux, mouse and rendering
         *  work, but visible text-input feedback is unreliable. */
        HEAVYWEIGHT,
        /** Native WebView rendered offscreen and blitted into a regular
         *  Swing component.  Composites cleanly with other Swing widgets.
         *  Currently fully implemented on Linux only; on macOS and
         *  Windows this falls back silently to an empty component. */
        LIGHTWEIGHT
    }

    /** System property to force a specific mode regardless of platform. */
    public static final String MODE_PROPERTY = "ca.weblite.webview.mode";

    /**
     * Create a WebView component using the best mode for the current
     * platform.  The default is:
     * <ul>
     *   <li>macOS, Windows: {@link Mode#HEAVYWEIGHT}</li>
     *   <li>Linux:          {@link Mode#LIGHTWEIGHT}</li>
     * </ul>
     * Override by setting the {@code ca.weblite.webview.mode} system
     * property to {@code "heavyweight"} or {@code "lightweight"} (case
     * insensitive).
     */
    public static WebViewComponent create() {
        return create(resolveDefaultMode());
    }

    /** Create a WebView component using the requested implementation mode. */
    public static WebViewComponent create(Mode mode) {
        switch (mode) {
            case HEAVYWEIGHT: return new WebViewHeavyweightComponent();
            case LIGHTWEIGHT: return new WebViewLightweightComponent();
            default:
                throw new IllegalArgumentException(
                    "Unknown WebViewComponent.Mode: " + mode);
        }
    }

    /**
     * Create a component that <strong>adopts</strong> a browser-initiated
     * popup — the opener-linked child web view the engine retained after a
     * {@link ca.weblite.webview.PopupDisposition#ADOPT} decision — instead of
     * creating its own engine.  Adoption happens when the returned component's
     * peer is realized (it is added to a showing container); the child's
     * in-flight navigation (POST verb and body) and {@code window.opener}
     * linkage are preserved because the engine's own child is reused.
     *
     * <p>Call this on the EDT from {@link
     * ca.weblite.webview.WebViewPopupHandler#popupAdoptable}, passing the
     * {@code popupId} it delivered, then add the component to a container
     * (e.g. a new tab).  Uses the platform-default {@link Mode}.
     *
     * <p>Adopting an unknown / already-adopted / expired {@code popupId}
     * fails when the peer is realized (the native adopt returns no engine),
     * surfaced as an {@link IllegalStateException} from the attach path.
     *
     * @param popupId the engine-assigned handle from {@code popupAdoptable}
     * @return a component that will adopt the popup on realization
     */
    public static WebViewComponent adoptPopup(long popupId) {
        return adoptPopup(resolveDefaultMode(), popupId);
    }

    /** {@link #adoptPopup(long)} with an explicit implementation {@link Mode}. */
    public static WebViewComponent adoptPopup(Mode mode, long popupId) {
        WebViewComponent c = create(mode);
        c.pendingAdoptPopupId = popupId;
        // Canvas 37 D7: start with the opener's content rule lists.
        List<WebViewContentRuleList> inherited = ContentRuleSet.takeForPopup(popupId);
        if (inherited != null) {
            for (WebViewContentRuleList l : inherited) c.contentRules.add(l);
        }
        return c;
    }

    /**
     * @return the mode that {@link #create()} will use right now.  Honors
     *         the {@code ca.weblite.webview.mode} system property if set.
     */
    public static Mode resolveDefaultMode() {
        String override = System.getProperty(MODE_PROPERTY, "")
            .trim().toLowerCase();
        if (!override.isEmpty()) {
            if (override.equals("heavyweight") || override.equals("heavy")) {
                return Mode.HEAVYWEIGHT;
            }
            if (override.equals("lightweight") || override.equals("light")) {
                return Mode.LIGHTWEIGHT;
            }
            System.err.println(
                "[webview] Unrecognized " + MODE_PROPERTY + " value: \"" +
                override + "\" (expected 'heavyweight' or 'lightweight'). " +
                "Falling back to platform default.");
        }
        String os = System.getProperty("os.name", "").toLowerCase();
        // Linux defaults to lightweight: the heavyweight path's visible
        // text-input feedback is unreliable on WebKitGTK reparented under
        // a foreign-toolkit X11 parent (see README for details).
        if (os.contains("linux") || os.contains("nix") || os.contains("nux")) {
            return Mode.LIGHTWEIGHT;
        }
        // macOS, Windows, everything else: heavyweight has full fidelity
        // and works end-to-end.
        return Mode.HEAVYWEIGHT;
    }

    /** @return true if this component embeds the WebView as a heavyweight peer. */
    public boolean isHeavyweight() {
        return false;
    }

    /** Navigate the embedded WebView to the given URL.  May be called before display. */
    public abstract WebViewComponent setUrl(String url);

    /** @return the current (or pending) URL. */
    public abstract String getUrl();

    /** Custom User-Agent override, or {@code null} for the engine default.
     *  Survives the native peer's create/destroy cycle so it is applied to
     *  the first request when the peer attaches. */
    protected String pendingUserAgent = null;

    /**
     * Override the embedded WebView's User-Agent.  Unlike a JavaScript
     * {@code navigator.userAgent} shim, this changes the actual HTTP
     * {@code User-Agent} request header the server sees.
     *
     * <p>Passing {@code null} or the empty string restores the engine
     * default.  May be called before display (stored and applied to the
     * first request when the peer attaches) or after (applied live; it
     * takes effect on the <em>next</em> navigation — engines do not rewrite
     * the in-flight request for the current page).
     *
     * @param ua the User-Agent string, or {@code null} / {@code ""} to reset
     * @return {@code this} for chaining
     */
    public WebViewComponent setUserAgent(String ua) {
        pendingUserAgent = (ua == null || ua.isEmpty()) ? null : ua;
        lastAppliedUserAgentValid = false;
        applyUserAgentToPeer(pendingUserAgent);
        return this;
    }

    // ---------------------------------------------------------------------
    // Ephemeral (private) browser data (Canvas 39).
    // ---------------------------------------------------------------------

    /** Whether this view gets its own throwaway data store (Canvas 39 D1). */
    private volatile boolean ephemeral;

    /**
     * Give this view its own <em>ephemeral</em> browser data store (Canvas
     * 39): cookies, local and session storage, IndexedDB, the HTTP cache and
     * service workers are kept in memory only, shared with nothing but the
     * popups this view opens, and discarded when the view is disposed.  The
     * password manager never offers or fills in an ephemeral view.
     *
     * <p>Must be called before the view is first displayed (D1).  Where the
     * loaded native library cannot isolate a view of this mode (see
     * {@link #isEphemeralDataSupported()}), displaying it fails with
     * {@link ca.weblite.webview.EphemeralData#NOT_AVAILABLE} rather than
     * falling back to the shared store (D2).
     *
     * <p>A popup adopted into this component lives in its opener's store,
     * whatever this flag says (D7).
     *
     * @param e whether the view is ephemeral
     * @return {@code this} for chaining
     * @throws IllegalStateException with
     *         {@link ca.weblite.webview.EphemeralData#TOO_LATE} once the
     *         engine exists; the view keeps the store it has
     */
    public final WebViewComponent setEphemeral(boolean e) {
        if (isEngineCreated()) {
            throw new IllegalStateException(ca.weblite.webview.EphemeralData.TOO_LATE);
        }
        ephemeral = e;
        passwordDispatcher.setSuppressed(e);
        return this;
    }

    /** @return whether this view was given ephemeral data (Canvas 39). */
    public final boolean isEphemeral() {
        return ephemeral;
    }

    /**
     * Whether the loaded native library can give a view of this component's
     * mode an ephemeral store (Canvas 39 D4).  {@code false} on the
     * heavyweight component on Linux, against a native built before the
     * feature, or on WebKitGTK older than 2.16.
     */
    public final boolean isEphemeralDataSupported() {
        return ca.weblite.webview.EphemeralData.isAvailable(isHeavyweight());
    }

    /** Whether the native engine has been created (Canvas 39 D1).  The base
     *  class has none; both real components override this. */
    protected boolean isEngineCreated() {
        return false;
    }

    /** @return the custom User-Agent override, or {@code null} when the
     *  engine default is in force. */
    public String getUserAgent() {
        return pendingUserAgent;
    }

    /** Apply the (possibly {@code null}) User-Agent to the live native peer.
     *  No-op on the base class and when no peer is attached; subclasses
     *  forward to their engine wrapper's {@code setUserAgent}. */
    protected void applyUserAgentToPeer(String ua) {
    }

    /** Per-destination User-Agent resolver, or {@code null} when none is
     *  set.  Survives the peer's create/destroy cycle alongside
     *  {@link #pendingUserAgent}. */
    protected Function<String, String> pendingUserAgentResolver = null;

    /** The User-Agent last pushed to the peer, so an unchanged value is not
     *  re-entered into the engine setter on every navigation. */
    private String lastAppliedUserAgent = null;
    private boolean lastAppliedUserAgentValid = false;

    /**
     * Install a <b>per-destination</b> User-Agent resolver: a function from
     * the URL a navigation is about to load to the User-Agent to present for
     * it.  This lets one embedded browser show a different UA per destination
     * host — useful when two sites want opposite things (one rejects the
     * engine's own UA as an unsupported browser, another penalises the
     * mainstream UA the first one demands).
     *
     * <p><b>Precedence.</b>  The resolver's answer wins when it is non-null
     * and non-blank; otherwise the static {@link #setUserAgent(String)} value
     * applies; otherwise the engine default.  A {@code null} or blank return
     * therefore means <em>fall through</em>, not "use the engine default" — a
     * resolver can never force the engine default over a static override.
     *
     * <p><b>When it is consulted.</b>  At exactly three points, each a
     * navigation that is about to start and that this library controls:
     * before a view's initial navigation, before any Java-initiated
     * {@link #setUrl(String)} on a live view, and before a browser-initiated
     * pop-up child's first navigation (keyed on the pop-up's own target URL,
     * so an OAuth sign-in opened from a UA-spoofing site can present a
     * different UA than its opener).
     *
     * <p><b>Limitation.</b>  This is not per-request switching: a server-side
     * redirect that crosses hosts <em>during</em> a navigation keeps the UA
     * that navigation started with.
     *
     * <p><b>Threading.</b>  The resolver is invoked on the engine UI thread
     * immediately before the navigation it governs, so it must be fast and
     * must not block.  A resolver that throws is swallowed and treated as a
     * {@code null} return — it can never break a navigation.
     *
     * @param resolver the resolver, or {@code null} to clear it
     * @return {@code this} for chaining
     */
    public WebViewComponent setUserAgentResolver(Function<String, String> resolver) {
        pendingUserAgentResolver = resolver;
        lastAppliedUserAgentValid = false;
        applyUserAgentResolverToPeer(resolver);
        return this;
    }

    /** @return the per-destination User-Agent resolver, or {@code null}. */
    public Function<String, String> getUserAgentResolver() {
        return pendingUserAgentResolver;
    }

    /**
     * Run the User-Agent precedence chain for a navigation to {@code url}:
     * the resolver's answer when non-null and non-blank, else the static
     * {@link #pendingUserAgent}, else {@code null} (engine default).  Never
     * throws — a resolver that fails falls through to the static value.
     */
    protected String resolveUserAgentFor(String url) {
        Function<String, String> r = pendingUserAgentResolver;
        if (r != null && url != null && url.trim().length() > 0) {
            try {
                String ua = r.apply(url);
                if (ua != null && ua.trim().length() > 0) {
                    return ua;
                }
            } catch (Throwable ignored) {
                // A resolver must never be able to break a navigation.
            }
        }
        return pendingUserAgent;
    }

    /**
     * Resolve and apply the User-Agent for an imminent navigation to
     * {@code url}.  Applied only when it differs from the value last pushed
     * to the peer, so an unchanged UA does not re-enter the engine setter on
     * every navigation.  Called from the attach path (before the first
     * navigate) and from each subclass's {@link #setUrl(String)}.
     */
    protected void applyResolvedUserAgentFor(String url) {
        String ua = resolveUserAgentFor(url);
        if (lastAppliedUserAgentValid
                && (ua == null ? lastAppliedUserAgent == null : ua.equals(lastAppliedUserAgent))) {
            return;
        }
        applyUserAgentToPeer(ua);
        lastAppliedUserAgent = ua;
        lastAppliedUserAgentValid = true;
    }

    /** Push the (possibly {@code null}) resolver down to the live native peer
     *  so the engine-driven pop-up path can consult it.  No-op on the base
     *  class and when no peer is attached; subclasses forward to their engine
     *  wrapper's {@code setUserAgentResolver}. */
    protected void applyUserAgentResolverToPeer(Function<String, String> resolver) {
    }

    /**
     * Purge the embedded WebView's <b>HTTP resource cache</b> (the network
     * process's on-disk + in-memory cache) so the next navigation — a fresh
     * {@link #setUrl(String)} or an {@code eval("location.reload()")} — re-fetches
     * its resources from the network instead of replaying a stale (possibly
     * poisoned) cached response.
     *
     * <p>This clears the resource cache <em>only</em>: cookies, local storage,
     * IndexedDB, and service-worker registrations are left intact, so a user
     * who reached a site through a logged-in link stays logged in.  It reaches
     * a cache that page JavaScript ({@code caches.delete()} /
     * service-worker unregister) cannot.
     *
     * <p>The native purge is asynchronous and runs on the engine's UI thread;
     * trigger a navigation after it (re-{@code setUrl} or
     * {@code eval("location.reload()")}) to force the refetch.  A no-op when no
     * native peer is attached (a fresh engine has no cache) — safe to call
     * headless.
     *
     * @return {@code this} for chaining
     */
    public WebViewComponent clearCache() {
        clearCacheOnPeer();
        return this;
    }

    /**
     * Read all cookies applicable to {@code url} from the platform browser,
     * including HttpOnly cookies. The result uses HTTP {@code Cookie} header
     * syntax and completes on the Swing event-dispatch thread.
     *
     * <p>Subclasses backed by a live native engine override this method. The
     * base implementation returns an already-failed future.
     */
    public CompletableFuture<String> getCookies(String url) {
        CompletableFuture<String> f = new CompletableFuture<String>();
        f.completeExceptionally(
            new IllegalStateException("WebViewComponent not displayed"));
        return f;
    }

    /** Purge the live native peer's HTTP resource cache.  No-op on the base
     *  class and when no peer is attached; subclasses forward to their engine
     *  wrapper's {@code clearCache}. */
    protected void clearCacheOnPeer() {
    }

    /** Print requests not yet answered, failed with {@link PdfPrinting#CLOSED}
     *  when the peer goes away (Canvas 29 D6).  EDT-confined. */
    private final List<PdfPrinting.Request> pendingPdf =
            new ArrayList<PdfPrinting.Request>();

    /** Whether {@link #preloadNatives()} has loaded the natives (Canvas 29 D15). */
    private static volatile boolean nativesPreloaded;

    /**
     * On macOS, load the native library now (Canvas 29 D15).  Loading it on
     * the EDT once a window is showing deadlocks: the load holds the JVM's
     * library lock and waits on the AppKit thread, which is waiting for that
     * lock to initialise {@code java.awt.event.MouseEvent} for the window's
     * first mouse-entered event.  Components are constructed before they are
     * shown, so loading here happens before AppKit delivers window events.
     */
    protected WebViewComponent() {
        preloadNatives();
    }

    private static void preloadNatives() {
        if (nativesPreloaded
                || !System.getProperty("os.name", "").startsWith("Mac")) {
            return;
        }
        try {
            Class.forName("ca.weblite.webview.WebViewNative", true,
                    WebViewComponent.class.getClassLoader());
            nativesPreloaded = true;
        } catch (Throwable t) {
            // A missing native keeps isPdfPrintingSupported() false.
        }
    }

    /**
     * Print the page this component shows to a PDF file on US Letter pages
     * with zero margins and backgrounds.
     *
     * @see #printToPdf(File, PdfOptions)
     */
    public CompletableFuture<File> printToPdf(File out) {
        return printToPdf(out, PdfOptions.letter());
    }

    /**
     * Print the page this component shows to a PDF file, with no print
     * dialog (Canvas 29).  The engine's own headers and footers are off and
     * the scale is 1, so the PDF is the page as laid out — wait for the
     * page's own layout to finish before calling.
     *
     * <p>The future completes on the Swing event thread with {@code out} once
     * the file is written, or exceptionally with an {@link java.io.IOException}
     * whose message says why not: the folder does not exist, the native
     * library or engine runtime cannot print to PDF, the component is not
     * attached yet, or it was closed before the print finished.
     *
     * @param out     the PDF file to write; its folder must exist
     * @param options page size, margins and backgrounds; {@code null} means
     *                {@link PdfOptions#letter()}
     */
    public CompletableFuture<File> printToPdf(File out, PdfOptions options) {
        final PdfOptions o = options == null ? PdfOptions.letter() : options;
        String reason = PdfPrinting.precheck(out, o, pdfPrintingAvailable());
        if (reason != null) {
            PdfPrinting.Request failed = PdfPrinting.request(out, EDT);
            failed.fail(reason);
            return failed.future;
        }
        final PdfPrinting.Request request = PdfPrinting.request(out, EDT);
        onEdt(new Runnable() {
            @Override
            public void run() {
                pendingPdf.add(request);
            }
        });
        request.future.whenComplete((f, t) -> pendingPdf.remove(request));
        onEdt(new Runnable() {
            @Override
            public void run() {
                if (request.future.isDone()) {
                    return;
                }
                if (!printToPdfOnPeer(out, o, request.callback)) {
                    request.fail(PdfPrinting.NOT_ATTACHED);
                }
            }
        });
        return request.future;
    }

    /**
     * Start printing the live peer's page to {@code out}, answering
     * {@code cb} exactly once.  Returns {@code false} when no peer is
     * attached.  Called on the EDT.  The base class has no peer.
     */
    protected boolean printToPdfOnPeer(File out, PdfOptions o,
                                       WebViewPdfCallback cb) {
        return false;
    }

    /** Whether this component's native library can print to PDF.  Defaults
     *  to {@link PdfPrinting#isAvailable()}; a test double without natives
     *  overrides it. */
    protected boolean pdfPrintingAvailable() {
        return PdfPrinting.isAvailable();
    }

    /** Fail every unanswered print request with {@link PdfPrinting#CLOSED}.
     *  Subclasses call this before disposing their engine.  EDT-only. */
    protected void failPendingPdf() {
        for (PdfPrinting.Request r : new ArrayList<PdfPrinting.Request>(pendingPdf)) {
            r.fail(PdfPrinting.CLOSED);
        }
    }

    /**
     * Whether the loaded native library can print to PDF.  {@code false}
     * against a native built before the feature, or without natives at all.
     */
    public static boolean isPdfPrintingSupported() {
        return PdfPrinting.isAvailable();
    }

    // ---------------------------------------------------------------------
    // A picture of what the view shows (Canvas 40).
    // ---------------------------------------------------------------------

    /** Snapshot requests not yet answered, failed with
     *  {@link ca.weblite.webview.Snapshots#CLOSED} when the peer goes away
     *  (Canvas 40 D9).  EDT-confined. */
    private final List<ca.weblite.webview.Snapshots.Request> pendingSnapshots =
            new ArrayList<ca.weblite.webview.Snapshots.Request>();

    /**
     * A picture of this component's visible area, drawn by the engine
     * (Canvas 40).  Never a screen capture: no permission is asked, and a
     * view clipped out of sight in a showing window still gives its page
     * (AC2).  On macOS and Windows the heavyweight engine draws it; on Linux
     * the lightweight component copies its offscreen engine's pixels.
     *
     * <p>The future completes on the Swing event thread with the image —
     * which may be larger than the component in pixels on a high-density
     * display (D1) — or exceptionally with an {@link java.io.IOException}
     * whose message says why not: the component has no size (D8), is not
     * attached yet or was closed (D9), or this native library, runtime or
     * component mode cannot take pictures.
     */
    public CompletableFuture<java.awt.image.BufferedImage> takeSnapshot() {
        final ca.weblite.webview.Snapshots.Request request =
                ca.weblite.webview.Snapshots.request(EDT);
        if (!snapshotAvailable()) {
            request.fail(ca.weblite.webview.Snapshots.NOT_AVAILABLE);
            return request.future;
        }
        onEdt(new Runnable() {
            @Override
            public void run() {
                if (request.future.isDone()) {
                    return;
                }
                if (getWidth() < 2 || getHeight() < 2) {
                    request.fail(ca.weblite.webview.Snapshots.NO_SIZE);
                    return;
                }
                pendingSnapshots.add(request);
                request.future.whenComplete((img, t) -> pendingSnapshots.remove(request));
                if (!takeSnapshotOnPeer(request)) {
                    request.fail(ca.weblite.webview.Snapshots.NOT_ATTACHED);
                }
            }
        });
        return request.future;
    }

    /**
     * Start drawing the live peer's picture, answering {@code r} exactly
     * once.  Returns {@code false} when no peer is attached.  Called on the
     * EDT.  The base class has no peer.
     */
    protected boolean takeSnapshotOnPeer(ca.weblite.webview.Snapshots.Request r) {
        return false;
    }

    /** Whether this component can take pictures.  Defaults to
     *  {@link ca.weblite.webview.Snapshots#isAvailable()}; the lightweight
     *  component, which needs no native, and headless test doubles override
     *  it (Canvas 40 D3). */
    protected boolean snapshotAvailable() {
        return ca.weblite.webview.Snapshots.isAvailable();
    }

    /** Fail every unanswered snapshot with
     *  {@link ca.weblite.webview.Snapshots#CLOSED}.  Subclasses call this
     *  before disposing their engine.  EDT-only. */
    protected void failPendingSnapshots() {
        for (ca.weblite.webview.Snapshots.Request r
                : new ArrayList<ca.weblite.webview.Snapshots.Request>(pendingSnapshots)) {
            r.fail(ca.weblite.webview.Snapshots.CLOSED);
        }
    }

    /**
     * Whether the loaded native library can draw a heavyweight view's
     * picture (macOS and Windows).  {@code false} against a native built
     * before the feature, without natives, and on Linux — where the
     * lightweight component takes pictures whatever this answers.
     */
    public static boolean isSnapshotSupported() {
        return ca.weblite.webview.Snapshots.isAvailable();
    }

    // ---------------------------------------------------------------------
    // The engine's own print dialog (Canvas 38).
    // ---------------------------------------------------------------------

    /** The print dialog not yet answered, or null (Canvas 38 D4).  EDT-confined. */
    private ca.weblite.webview.PrintDialogs.Request pendingPrint;

    /** Decides the page's own print requests; null = allow (Canvas 38 D6). */
    private volatile ca.weblite.webview.WebViewPrintHandler printHandler;

    /**
     * Show the platform's own print dialog for the page this component shows
     * (Canvas 38): a preview of every page, the printer, page range, copies,
     * paper, orientation and scale, and Save as PDF — whatever the platform's
     * dialog offers.  The whole document prints, whatever the scroll position.
     *
     * <p>The future completes on the Swing event thread with
     * {@link ca.weblite.webview.PrintOutcome#PRINTED PRINTED},
     * {@link ca.weblite.webview.PrintOutcome#CANCELLED CANCELLED}, or — on
     * Windows, whose dialog reports nothing more —
     * {@link ca.weblite.webview.PrintOutcome#OPENED OPENED}; or exceptionally
     * with an {@link java.io.IOException} whose message says why not: the
     * native library cannot show the dialog, the component is not attached,
     * a print is already in progress, or it was closed first.  Never waits on
     * the calling thread.  Any thread.
     */
    public CompletableFuture<ca.weblite.webview.PrintOutcome> print() {
        final ca.weblite.webview.PrintDialogs.Request request =
                ca.weblite.webview.PrintDialogs.request(EDT);
        if (!printDialogAvailable()) {
            request.fail(ca.weblite.webview.PrintDialogs.NOT_AVAILABLE);
            return request.future;
        }
        onEdt(new Runnable() {
            @Override
            public void run() {
                if (pendingPrint != null) {
                    request.fail(ca.weblite.webview.PrintDialogs.BUSY);
                    return;
                }
                pendingPrint = request;
                request.future.whenComplete((o, t) -> {
                    if (pendingPrint == request) {
                        pendingPrint = null;
                    }
                });
                if (!printOnPeer(request.callback)) {
                    request.fail(ca.weblite.webview.PrintDialogs.NOT_ATTACHED);
                }
            }
        });
        return request.future;
    }

    /**
     * Show the live peer's print dialog, answering {@code cb} exactly once.
     * Returns {@code false} when no peer is attached.  Called on the EDT.  The
     * base class has no peer.
     */
    protected boolean printOnPeer(ca.weblite.webview.WebViewPrintCallback cb) {
        return false;
    }

    /** Whether this component's native library can show the print dialog.
     *  A test double without natives overrides it. */
    protected boolean printDialogAvailable() {
        return ca.weblite.webview.PrintDialogs.isAvailable();
    }

    /** Fail the unanswered print with {@code CLOSED} (Canvas 38 D5).
     *  Subclasses call this before disposing their engine.  EDT-only. */
    protected void failPendingPrint() {
        ca.weblite.webview.PrintDialogs.Request r = pendingPrint;
        if (r != null) {
            r.fail(ca.weblite.webview.PrintDialogs.CLOSED);
        }
    }

    /**
     * Whether the loaded native library can show the print dialog (Canvas 38
     * D3).  {@code false} against a native built before the feature, or
     * without natives at all.
     */
    public static boolean isPrintDialogSupported() {
        return ca.weblite.webview.PrintDialogs.isAvailable();
    }

    /**
     * Install the handler that decides the page's own print requests — its
     * {@code window.print()} (Canvas 38 D6).  Without one, every request opens
     * the print dialog.  See {@link ca.weblite.webview.WebViewPrintHandler}
     * for the Windows caveat.
     *
     * @return {@code this} for chaining
     */
    public final WebViewComponent setPrintHandler(
            ca.weblite.webview.WebViewPrintHandler handler) {
        printHandler = handler;
        if (handler != null) {
            onPrintHandlerInstalled();
        }
        return this;
    }

    /** @return the installed print handler, or {@code null} (allow every request). */
    public final ca.weblite.webview.WebViewPrintHandler getPrintHandler() {
        return printHandler;
    }

    /** Called when a non-null print handler is installed (Canvas 38 D6).
     *  No-op here; the heavyweight component installs its Windows script. */
    protected void onPrintHandlerInstalled() {
    }

    /**
     * The page asked to print (Canvas 38 D6).  On the EDT: dropped while a
     * print is in progress; else asks the handler (none = allow, a throw =
     * deny) and opens the dialog when allowed.  Any thread.
     */
    protected final void dispatchPrintRequest(final String url) {
        onEdt(new Runnable() {
            @Override
            public void run() {
                if (pendingPrint != null) {
                    return;
                }
                ca.weblite.webview.WebViewPrintHandler h = printHandler;
                boolean allow = true;
                if (h != null) {
                    try {
                        allow = h.allowPrint(WebViewComponent.this,
                                url == null ? "" : url);
                    } catch (Throwable t) {
                        System.err.println("[webview] print: the print handler failed: " + t);
                        allow = false;
                    }
                }
                if (!allow) {
                    return;
                }
                print().whenComplete((o, t) -> {
                    if (t != null) {
                        Throwable cause = t instanceof java.util.concurrent.CompletionException
                                && t.getCause() != null ? t.getCause() : t;
                        System.err.println("[webview] print: " + cause.getMessage());
                    }
                });
            }
        });
    }

    private static final java.util.concurrent.Executor EDT =
            SwingUtilities::invokeLater;

    private static void onEdt(Runnable r) {
        if (SwingUtilities.isEventDispatchThread()) {
            r.run();
        } else {
            SwingUtilities.invokeLater(r);
        }
    }

    /** Toggle developer tools (where supported).  Must be called before display. */
    public abstract WebViewComponent setDebug(boolean debug);

    /**
     * Add javascript to be evaluated at the start of every new document.
     * May be called before display; cached entries are replayed on attach.
     */
    public abstract WebViewComponent addOnBeforeLoad(String js);

    /**
     * Evaluate javascript on the currently loaded document.  No-op until
     * the component is displayable.
     */
    public abstract WebViewComponent eval(String js);

    /**
     * Evaluate JavaScript on the currently loaded document and return a
     * future that completes with the JSON-stringified result.  The user
     * snippet must use {@code return} to yield a value (the wrapper
     * wraps it in an IIFE; a bare expression on its own line is NOT
     * the IIFE's return value).  {@code undefined} maps to
     * {@code "null"}; returned {@code Promise}s are awaited.  JS-side
     * failures (synchronous throw, Promise rejection, or
     * {@code JSON.stringify} {@code TypeError}) complete the future
     * exceptionally with a {@link JavaScriptEvalException} wrapping
     * the JS-side message.
     *
     * <p>Returns an already-failed future carrying
     * {@code IllegalStateException("WebViewComponent not displayed")}
     * when called before the component is displayed (or, in the
     * lightweight case, when running on a platform where the offscreen
     * engine is a stub).  No native call is issued in that case.
     *
     * <p>Threading: future continuations
     * ({@code .thenAccept}/{@code .thenApply}/{@code .exceptionally}/{@code .handle})
     * complete on the Swing EDT, matching the existing
     * {@code ConsoleListener} and {@code WebViewMouseListener}
     * contracts.  Safe to call from any Java thread.  Cancellation
     * ({@code future.cancel(true)}) marks the future cancelled but
     * does NOT abort the in-page JS.
     *
     * @param js the JS snippet; must not be null.
     * @return a future that resolves to the JSON-stringified result.
     */
    public abstract CompletableFuture<String> evalAsync(String js);

    /**
     * Bind a Java callback that will appear as a global javascript function
     * {@code window.<name>(arg)}.  May be called before display; cached
     * bindings are replayed on attach.
     */
    public abstract WebViewComponent addJavascriptCallback(String name,
                                                           WebView.JavascriptCallback cb);

    /**
     * Register a synchronous Java-backed JavaScript function. In the page it
     * appears as a global returning a Promise: {@code const r = await
     * window.<name>(arg)}. The handler runs on a background thread (never the
     * engine UI thread), so it can do blocking work without freezing the UI
     * or deadlocking; its returned {@code String} resolves the Promise and a
     * thrown exception rejects it. May be called before display; the
     * page-side wrapper is installed once the component is displayable.
     *
     * <p>This is the deadlock-free, Java-only way to return a value to
     * JavaScript — no JavaScript glue and no synchronous round trip. See
     * {@link ca.weblite.webview.JavascriptFunction}.
     *
     * @throws IllegalArgumentException if {@code name} starts with
     *         {@link #RESERVED_BINDING_PREFIX} or is not a valid JS
     *         identifier.
     */
    public abstract WebViewComponent addJavascriptFunction(String name,
                                                           ca.weblite.webview.JavascriptFunction fn);

    /**
     * Register an asynchronous Java-backed JavaScript function whose handler
     * returns a {@code CompletableFuture<String>}. The page-side Promise
     * resolves/rejects when the future completes. See
     * {@link ca.weblite.webview.AsyncJavascriptFunction}.
     *
     * @throws IllegalArgumentException if {@code name} starts with
     *         {@link #RESERVED_BINDING_PREFIX} or is not a valid JS
     *         identifier.
     */
    public abstract WebViewComponent addJavascriptFunction(String name,
                                                           ca.weblite.webview.AsyncJavascriptFunction fn);

    /**
     * Dispatch a {@code Runnable} onto the native WebView's UI thread.  No-op
     * until the component is displayable -- transient work is not buffered.
     */
    public abstract WebViewComponent dispatch(Runnable r);

    /**
     * Release the native resources held by this component.  After calling
     * this method the component should not be used.  This is also called
     * automatically when the component is removed from its parent and its
     * peer is destroyed.
     */
    public abstract void dispose();

    // ---------------------------------------------------------------------
    // DevTools + console-capture API.
    //
    // openDevTools() defaults to returning false; subclasses override to
    // delegate to their native peer's open-devtools call.  The four
    // console-listener methods delegate to the per-component
    // ConsoleDispatcher and therefore work uniformly across all subclasses
    // without each one having to re-implement them.
    // ---------------------------------------------------------------------

    /**
     * Open the platform's native DevTools / Web Inspector in a separate OS
     * window.
     *
     * <p>Default implementation returns {@code false}.  First-party
     * subclasses override to delegate to their native peer:
     * <ul>
     *   <li>On Linux (heavyweight or lightweight), opens the WebKitGTK Web
     *       Inspector and returns {@code true}.</li>
     *   <li>On Windows (heavyweight), opens the Chromium DevTools window
     *       via {@code ICoreWebView2::OpenDevToolsWindow} and returns
     *       {@code true}.</li>
     *   <li>On macOS (heavyweight), returns {@code false} — no public
     *       WKWebView API exists to programmatically pop the Web Inspector.
     *       When {@code setDebug(true)} was called before display, the
     *       inspector is still reachable via right-click &rarr; Inspect
     *       Element or via the Safari Develop menu (on macOS 13.3+).</li>
     * </ul>
     *
     * <p>Returns {@code false} when {@code setDebug(true)} was not called
     * before display, when the component has not yet been displayed, or
     * when the native call otherwise reports unsupported.
     *
     * <p>Safe to call from the EDT; the underlying native call is marshaled
     * to the appropriate native UI thread by the subclass implementation
     * and does not block the EDT beyond a normal native UI dispatch.
     *
     * <p>Idempotent — repeated calls while the inspector is already open
     * are safe; the platform either focuses the existing window (Linux,
     * Windows) or no-ops (macOS).
     */
    public boolean openDevTools() {
        return false;
    }

    /**
     * Register a listener to receive each {@code console.*} call captured
     * from the embedded page.  The listener is invoked on the Swing Event
     * Dispatch Thread so it may touch Swing state directly.
     *
     * <p>Listeners registered before the component is displayed are
     * remembered and start receiving messages as soon as the native peer
     * is created and the JS shim takes effect.
     *
     * <p>The same listener instance may be registered multiple times; it
     * will then receive each message multiple times.  Each
     * {@link #removeConsoleListener(ConsoleListener)} call removes one
     * occurrence.
     *
     * @throws NullPointerException if {@code listener} is {@code null}.
     */
    public void addConsoleListener(ConsoleListener listener) {
        consoleDispatcher.addListener(listener);
    }

    /**
     * Unregister a previously-registered listener.  Silently does nothing
     * if the listener was not registered.
     */
    public void removeConsoleListener(ConsoleListener listener) {
        consoleDispatcher.removeListener(listener);
    }

    /**
     * Redirect each captured console message, formatted via
     * {@link ca.weblite.webview.ConsoleMessage#toString()}, to the given
     * {@code PrintStream}.  Passing {@code null} clears the redirect.
     *
     * <p>The stream's existing character encoding is respected — the
     * dispatcher writes through {@code PrintStream.println(String)} and
     * does not impose a charset.  IO failures on the stream do not
     * propagate out of the dispatch path; {@code PrintStream} itself
     * swallows {@code IOException}.
     *
     * <p>Calling this method while a previous stream is set replaces it;
     * the previous stream is not flushed or closed.
     */
    public void setConsoleOutput(PrintStream stream) {
        consoleDispatcher.setOutputStream(stream);
    }

    /**
     * @return the {@code PrintStream} currently set via
     *         {@link #setConsoleOutput(PrintStream)}, or {@code null} if
     *         no stream is set.
     */
    public PrintStream getConsoleOutput() {
        return consoleDispatcher.getOutputStream();
    }

    // ---------------------------------------------------------------------
    // DOM mouse-event listener API.
    //
    // Registering at least one listener auto-suppresses the platform's
    // built-in context menu while the listener is registered; the explicit
    // override below can re-enable the platform default.  Callbacks fire on
    // the Swing EDT; exceptions thrown from listeners are caught by the
    // dispatcher and forwarded to the JVM default uncaught-exception
    // handler.
    //
    // These methods are concrete on the base class because they don't
    // depend on subclass state — they delegate to the per-instance
    // dispatcher.  Subclasses install the dispatcher's bridge (JS shim +
    // reserved binding + flag sink) in their peer-bring-up paths.
    // ---------------------------------------------------------------------

    /**
     * Register a listener for DOM mouse events observed in the embedded
     * page.  As of this release the only event kind fired is
     * {@code contextmenu} (right-click).  Registering any listener
     * auto-suppresses the platform's default context menu unless
     * {@link #setDefaultContextMenuEnabled(boolean)} has been used to
     * explicitly re-enable it.  Listeners registered before the component
     * is displayed are remembered and start receiving events when the
     * native peer attaches.
     *
     * <p>Callbacks are invoked on the Swing EDT.  Exceptions thrown from
     * the listener are caught and forwarded to
     * {@link Thread#getDefaultUncaughtExceptionHandler()}; they do not
     * propagate to other listeners or to the native engine.
     *
     * @throws NullPointerException if {@code listener} is {@code null}.
     */
    public final WebViewComponent addWebViewMouseListener(WebViewMouseListener listener) {
        mouseDispatcher.addListener(listener);
        return this;
    }

    /**
     * Unregister a previously-registered listener.  Silently does nothing
     * if the listener was not registered.  Removing the last listener
     * restores the platform's default context menu (unless
     * {@link #setDefaultContextMenuEnabled(boolean)} has independently
     * disabled it).
     */
    public final WebViewComponent removeWebViewMouseListener(WebViewMouseListener listener) {
        mouseDispatcher.removeListener(listener);
        return this;
    }

    /**
     * Explicitly override the default-context-menu policy.  By default the
     * platform menu is on while no listener is registered and off while at
     * least one is.  Calling {@code setDefaultContextMenuEnabled(true)}
     * forces the platform menu on even when listeners are registered (the
     * listeners still fire).  Calling {@code setDefaultContextMenuEnabled(false)}
     * forces the menu off; with no listeners this means right-click does
     * nothing visible.
     *
     * <p>The setting persists across page navigations within the same
     * component lifetime.
     *
     * <p>Asynchronous note: the platform engines apply the suppression flag
     * via an async {@code eval}; a right-click within the sub-ms window
     * between this setter returning and the flag actually propagating uses
     * the old value.  Practically irrelevant given human gesture latency
     * but documented here for completeness.
     */
    public final WebViewComponent setDefaultContextMenuEnabled(boolean enabled) {
        mouseDispatcher.setDefaultEnabled(enabled);
        return this;
    }

    /**
     * @return the effective default-context-menu-enabled state &mdash;
     * "if a right-click happened right now, would the platform default
     * menu appear?".  When the caller has used
     * {@link #setDefaultContextMenuEnabled(boolean)}, that value is
     * returned verbatim.  Otherwise the auto-suppress policy applies:
     * returns {@code true} when no listener is registered (default menu
     * would show) and {@code false} when at least one listener is
     * registered (default menu would be suppressed).
     */
    public final boolean isDefaultContextMenuEnabled() {
        return mouseDispatcher.isDefaultEnabled();
    }

    // ---------------------------------------------------------------------
    // Application items in the engine's own context menu (Canvas 36).
    // ---------------------------------------------------------------------

    /**
     * Add items to the engine's <em>own</em> right-click menu (Canvas 36
     * D1).  The engine keeps every item it shows anyway; the contributor's
     * items are appended after them, below one separator.  Contributors are
     * asked in registration order, on the engine's UI thread, off the EDT
     * (see {@link WebViewContextMenuContributor}); the chosen item's action
     * runs on the EDT.
     *
     * <p>While a {@link WebViewMouseListener} suppresses the engine menu
     * (Canvas 9's replace model), no engine menu opens and contributors are
     * not asked; call {@link #setDefaultContextMenuEnabled(boolean)
     * setDefaultContextMenuEnabled(true)} to have both.  May be called
     * before or after the component is displayed.
     *
     * @param contributor the contributor; non-null
     * @return {@code this}
     * @throws NullPointerException if {@code contributor} is null
     * @see #isContextMenuContributionSupported()
     */
    public final WebViewComponent addContextMenuContributor(
            WebViewContextMenuContributor contributor) {
        contextMenuDispatcher.add(contributor);
        return this;
    }

    /**
     * Remove a contributor added with
     * {@link #addContextMenuContributor}; {@code null} is ignored.  Takes
     * effect from the next right-click.
     *
     * @return {@code this}
     */
    public final WebViewComponent removeContextMenuContributor(
            WebViewContextMenuContributor contributor) {
        contextMenuDispatcher.remove(contributor);
        return this;
    }

    /**
     * Whether the loaded native library can add application items to the
     * engine's context menu (Canvas 36 D8).  {@code false} against a native
     * built before the feature, or without natives at all.  On Windows a
     * WebView2 runtime older than 1.0.1185 still shows its menu unchanged.
     */
    public static boolean isContextMenuContributionSupported() {
        return ContextMenuDispatcher.isAvailable();
    }

    // ---------------------------------------------------------------------
    // Browser-initiated UI dialog handler API.
    //
    // The handler covers `window.alert`, `window.confirm`,
    // `window.prompt`, and `<input type="file">` clicks.  Default
    // behaviour shows Swing dialogs anchored on the host JFrame.
    // Callers replace it wholesale via setDialogHandler; passing null
    // installs an internal drop handler that suppresses all dialogs
    // without UI (useful for headless tests).  See WebViewDialogHandler
    // for the full contract.
    //
    // Concrete (not abstract) on the base class — the dispatcher does
    // not depend on subclass state.  Subclasses install a
    // WebViewDialogCallback adapter on their native peer at
    // peer-attach time that bridges native dialog events into this
    // dispatcher's dispatch* methods.
    //
    // Platform coverage (this iteration):
    //   - macOS heavyweight (WKWebView): wired in this story.
    //   - Linux WebKitGTK and Windows WebView2: handler reference is
    //     stored but the native callback is not yet bridged; the
    //     embedded engine continues to use its built-in dialogs.
    //     STORY-004-002 and STORY-004-003 complete the coverage.
    // ---------------------------------------------------------------------

    /**
     * Install (or replace) the {@link WebViewDialogHandler} that
     * receives JS-initiated alert / confirm / prompt / file-picker
     * events.  Passing {@code null} does NOT reset to the framework
     * default — it installs an internal drop handler that returns the
     * JS-spec cancel values without UI ({@code alert} no-op,
     * {@code confirm} false, {@code prompt} null, file picker empty
     * list).  To reset to the stock Swing-dialog default, pass
     * {@link WebViewDialogHandler#DEFAULT} explicitly.
     *
     * <p>Safe to call before the component is displayed.  Safe to
     * call from any thread.  Replacement is atomic; the next
     * dispatch picks up the new handler.
     *
     * <p>See {@link WebViewDialogHandler} for the full contract,
     * including the Swing EDT threading rules and the
     * {@code evalAsync(...).get()} self-deadlock hazard.
     */
    public final WebViewComponent setDialogHandler(WebViewDialogHandler handler) {
        dialogDispatcher.setHandler(handler);
        return this;
    }

    /**
     * @return the active {@link WebViewDialogHandler}.  Never returns
     * {@code null} — returns {@link WebViewDialogHandler#DEFAULT} when
     * no caller has installed one, and returns the internal drop
     * singleton when caller passed {@code null} to
     * {@link #setDialogHandler}.
     */
    public final WebViewDialogHandler getDialogHandler() {
        return dialogDispatcher.getHandler();
    }

    /**
     * Install the handler for browser-initiated popups
     * ({@code window.open}, {@code target="_blank"}).  When a popup is
     * allowed the native engine opens it in a separate native window linked
     * to the opener (so OAuth "sign-in with popup" flows work).
     *
     * <p>Passing {@code null} installs an internal drop handler that blocks
     * all popups ({@code window.open} returns {@code null}) — the pre-feature
     * behaviour, available as an explicit opt-out.  To reset to the framework
     * default (allow all), pass {@link WebViewPopupHandler#DEFAULT}
     * explicitly.
     *
     * <p>See {@link WebViewPopupHandler} for the full contract, including the
     * native-owned-window model and the threading rules
     * ({@code popupRequested} runs on the native UI thread; notifications run
     * on the EDT).
     *
     * @return {@code this} for chaining
     */
    public final WebViewComponent setPopupHandler(WebViewPopupHandler handler) {
        popupDispatcher.setHandler(handler);
        return this;
    }

    /**
     * @return the active {@link WebViewPopupHandler}.  Never returns
     * {@code null} — returns {@link WebViewPopupHandler#DEFAULT} when no
     * caller has installed one, and returns the internal drop singleton when
     * caller passed {@code null} to {@link #setPopupHandler}.
     */
    public final WebViewPopupHandler getPopupHandler() {
        return popupDispatcher.getHandler();
    }

    // ---------------------------------------------------------------------
    // Navigation decisions (Canvas 34).
    // ---------------------------------------------------------------------

    /**
     * Install the handler that decides whether a page may navigate: every
     * navigation of this component's view and of its frames is put to it
     * before the engine sends any request, and a refused one never starts
     * (Canvas 34 D1).  Passing {@code null} installs
     * {@link WebViewNavigationHandler#DEFAULT}, which allows everything —
     * the behaviour without a handler.
     *
     * <p>See {@link WebViewNavigationHandler} for the contract: the handler
     * runs on the native UI thread, synchronously, off the EDT.  Check
     * {@link #isNavigationHandlerSupported()} before relying on it to keep
     * an untrusted page in place.
     *
     * @return {@code this} for chaining
     */
    public final WebViewComponent setNavigationHandler(WebViewNavigationHandler handler) {
        navigationDispatcher.setHandler(handler);
        return this;
    }

    /**
     * @return the active {@link WebViewNavigationHandler}; never
     * {@code null} — {@link WebViewNavigationHandler#DEFAULT} when none was
     * installed.
     */
    public final WebViewNavigationHandler getNavigationHandler() {
        return navigationDispatcher.getHandler();
    }

    /**
     * Whether the loaded native library can decide navigations (Canvas 34
     * D6).  {@code false} against a native built before the feature, or
     * without natives at all: an application that relies on a navigation
     * handler to keep an untrusted page in place should not show that page.
     */
    public static boolean isNavigationHandlerSupported() {
        return NavigationDispatcher.isAvailable();
    }

    // ---------------------------------------------------------------------
    // Content rule lists (Canvas 37).
    // ---------------------------------------------------------------------

    /**
     * Apply a compiled content rule list to this component's view (Canvas 37
     * D6): every request its pages make, in every frame, is refused before it
     * is sent when the list blocks it, and the elements its
     * {@code css-display-none} rules select are hidden.  Lists apply in the
     * order added; adding an identifier already applied moves it to the end.
     *
     * <p>Before the component is displayed this only records the list; it is
     * applied before the first navigation.  Afterwards it governs the next
     * request (already-loaded resources are not re-evaluated; reload to see
     * the effect on the current page).  Popups opened by this view are
     * governed by the same lists, and a popup adopted with
     * {@link #adoptPopup(long)} starts with them.
     *
     * <p>On Linux an adopted popup shares its opener's WebKit content
     * manager, so removing a list from either removes it from both.  On an
     * engine without support ({@link #isContentRuleListSupported()} false)
     * the list is recorded and nothing else happens.  May be called from any
     * thread.
     *
     * @param list a list from {@link WebViewContentRules#compile} or
     *             {@link WebViewContentRules#lookup}
     * @return {@code this} for chaining
     */
    public final WebViewComponent addContentRuleList(WebViewContentRuleList list) {
        if (list == null) throw new NullPointerException("list");
        contentRules.add(list);
        contentRuleListAdded(list);
        return this;
    }

    /**
     * Remove the applied content rule list with this identifier (Canvas 37
     * D6).  Governs the next request.  A no-op when none is applied.
     *
     * @return {@code this} for chaining
     */
    public final WebViewComponent removeContentRuleList(String identifier) {
        if (identifier == null) throw new NullPointerException("identifier");
        WebViewContentRuleList removed = null;
        for (WebViewContentRuleList l : contentRules.lists()) {
            if (l.identifier().equals(identifier)) removed = l;
        }
        if (removed != null && contentRules.remove(identifier)) {
            contentRuleListRemoved(removed);
        }
        return this;
    }

    /**
     * Remove every applied content rule list (Canvas 37 D6).
     *
     * @return {@code this} for chaining
     */
    public final WebViewComponent removeAllContentRuleLists() {
        if (!contentRules.isEmpty()) {
            contentRules.clear();
            contentRuleListsCleared();
        }
        return this;
    }

    /** @return the applied content rule lists, in order (unmodifiable) */
    public final List<WebViewContentRuleList> getContentRuleLists() {
        return contentRules.lists();
    }

    /**
     * Whether the loaded native library can apply content rule lists (Canvas
     * 37 D3): false for an older native, and on Linux for WebKitGTK older
     * than 2.24.
     */
    public static boolean isContentRuleListSupported() {
        return WebViewContentRules.isSupported();
    }

    /** Subclass hook: forward an added list to the peer if attached. */
    protected void contentRuleListAdded(WebViewContentRuleList list) {
    }

    /** Subclass hook: forward a removed list to the peer if attached. */
    protected void contentRuleListRemoved(WebViewContentRuleList list) {
    }

    /** Subclass hook: forward the removal of every list to the peer if attached. */
    protected void contentRuleListsCleared() {
    }

    // ---------------------------------------------------------------------
    // Camera, microphone and screen-capture requests (Canvas 35).
    // ---------------------------------------------------------------------

    /**
     * Install the handler that decides the page's camera, microphone and
     * screen-capture requests (Canvas 35 D1).  It runs on the EDT and answers
     * through the {@link ca.weblite.webview.WebViewPermissionRequest} — now,
     * or later from any thread.  Passing {@code null} removes it: requests
     * then go to the engine exactly as without this feature (WebKitGTK
     * refuses; WebView2 and WKWebView show their own prompts).
     *
     * <p>See {@link WebViewPermissionHandler} for the contract, and
     * {@link #isPermissionHandlerSupported()} for whether the loaded native
     * library routes requests at all.  On macOS the host application must
     * declare {@code NSCameraUsageDescription} and
     * {@code NSMicrophoneUsageDescription} in its Info.plist.
     *
     * @return {@code this} for chaining
     */
    public final WebViewComponent setPermissionHandler(WebViewPermissionHandler handler) {
        permissionDispatcher.setHandler(handler);
        return this;
    }

    /** @return the installed {@link WebViewPermissionHandler}, or
     *  {@code null} when none is (the engine decides). */
    public final WebViewPermissionHandler getPermissionHandler() {
        return permissionDispatcher.getHandler();
    }

    /**
     * Whether the loaded native library routes media-capture requests to a
     * {@link WebViewPermissionHandler} (Canvas 35 D6).  {@code false} against
     * a native built before the feature, or without natives at all.
     */
    public static boolean isPermissionHandlerSupported() {
        return PermissionDispatcher.isAvailable();
    }

    /**
     * The Info.plist usage-description keys ({@code NSCameraUsageDescription},
     * {@code NSMicrophoneUsageDescription}) that this process lacks on macOS,
     * camera key first (Canvas 35 D13).
     *
     * <p>macOS's privacy system checks the <em>responsible</em> process.  A
     * process launched through LaunchServices (Finder, the Dock, {@code open},
     * an installed jDeploy or jpackage app) is its own, so its main bundle
     * counts.  A process started from a terminal or an IDE is attributed to
     * that app, so the app's Info.plist must carry the keys as well; the
     * library approximates the responsible app by the topmost ancestor below
     * launchd and reports what either lacks.
     *
     * <p>macOS terminates a process that opens the camera or microphone
     * without the matching key, so the library denies such a request — with
     * or without a {@link WebViewPermissionHandler}, which is not asked — and
     * logs one line to stderr; the page sees {@code NotAllowedError}.  Check
     * this at start-up to warn, or to hide video features.
     *
     * @return an unmodifiable list; empty when not on macOS, when every key is
     *         present, or when the loaded native predates the check.  Any
     *         thread.
     */
    public static List<String> missingMacUsageDescriptions() {
        return PermissionDispatcher.missingMacUsageDescriptions();
    }

    // ---------------------------------------------------------------------
    // Browser-initiated download handler API.
    //
    // The handler covers downloads the page starts: a click on
    // `<a href="..." download>`, a navigation whose response carries
    // `Content-Disposition: attachment`, and a navigation to a body the
    // engine will not render inline.  Default behaviour shows a Swing
    // save dialog anchored on the host JFrame; the two notification
    // methods do nothing.  Callers replace the handler wholesale via
    // setDownloadHandler; passing null installs an internal drop handler
    // that refuses every download without UI (useful for headless
    // tests).  See WebViewDownloadHandler for the full contract.
    //
    // Concrete (not abstract) on the base class -- the dispatcher does
    // not depend on subclass state.  Subclasses install a
    // WebViewDownloadCallback adapter on their native peer at
    // peer-attach time that bridges native download events into this
    // dispatcher's dispatch* methods.
    //
    // Platform coverage:
    //   - macOS heavyweight and lightweight (WKDownload): wired.
    //     Requires macOS 11.3+; on older systems the engine keeps its
    //     current behaviour and the handler is not invoked.
    //   - Linux WebKitGTK, heavyweight, lightweight, and popups: wired.
    //   - Windows WebView2: wired.  Requires a runtime exposing
    //     ICoreWebView2_4; on an older runtime the engine keeps its
    //     built-in download handling and the handler is not invoked.
    // ---------------------------------------------------------------------

    /**
     * Install (or replace) the {@link WebViewDownloadHandler} that
     * decides where a browser-initiated download is written and
     * observes its progress and outcome.  Passing {@code null} does NOT
     * reset to the framework default — it installs an internal drop
     * handler that refuses every download with no UI and no file.  To
     * reset to the stock save dialog, pass
     * {@link WebViewDownloadHandler#DEFAULT} explicitly.
     *
     * <p>Safe to call before the component is displayed.  Safe to call
     * from any thread.  Replacement is atomic; the next dispatch picks
     * up the new handler.
     *
     * <p>See {@link WebViewDownloadHandler} for the full contract,
     * including the EDT threading split (the destination decision
     * blocks the engine; progress and completion do not), the
     * {@code evalAsync(...).get()} self-deadlock hazard, the
     * coalesced-progress and exactly-once-completion guarantees, and
     * the filename-sanitisation guarantee.
     *
     * @return {@code this} for chaining
     */
    public final WebViewComponent setDownloadHandler(
            WebViewDownloadHandler handler) {
        downloadDispatcher.setHandler(handler);
        return this;
    }

    /**
     * @return the active {@link WebViewDownloadHandler}.  Never returns
     * {@code null} — returns {@link WebViewDownloadHandler#DEFAULT} when
     * no caller has installed one, and returns the internal drop
     * singleton when caller passed {@code null} to
     * {@link #setDownloadHandler}.
     */
    public final WebViewDownloadHandler getDownloadHandler() {
        return downloadDispatcher.getHandler();
    }

    // ---------------------------------------------------------------------
    // Password manager (Canvas 26+).  The manager auto-detects login
    // submissions and offers to save them, and auto-fills a stored
    // credential on page load.  Credentials are keyed by page origin
    // (scheme+host+port) and matched exact-origin only.  Passwords live
    // only in the OS-native secret store (Keychain on macOS this
    // iteration; libsecret / Credential Manager to follow).  This
    // iteration wires the capture/fill on macOS heavyweight; on Linux /
    // Windows the API works but automatic capture/fill activate in the
    // follow-up canvases.
    // ---------------------------------------------------------------------

    /**
     * Enable or disable the automatic save-prompt and autofill.  Enabled
     * by default.  When disabled, no prompt appears and no autofill fires,
     * but the programmatic methods below still work.
     *
     * @return {@code this} for chaining
     */
    public final WebViewComponent setPasswordManagerEnabled(boolean enabled) {
        passwordDispatcher.setEnabled(enabled);
        return this;
    }

    /** @return whether the automatic password manager is enabled.  Always
     *  {@code false} for an ephemeral view (Canvas 39 D11). */
    public final boolean isPasswordManagerEnabled() {
        return !ephemeral && passwordDispatcher.isEnabled();
    }

    /**
     * Replace the credential store.  Passing {@code null} reinstalls the
     * default {@link ca.weblite.webview.NativeCredentialStore} (the OS
     * secret store).
     *
     * @return {@code this} for chaining
     */
    public final WebViewComponent setCredentialStore(WebViewCredentialStore store) {
        passwordDispatcher.setStore(store);
        return this;
    }

    /** @return the active credential store; never {@code null}. */
    public final WebViewCredentialStore getCredentialStore() {
        return passwordDispatcher.getStore();
    }

    /**
     * Replace the save-password policy.  Passing {@code null} reinstalls
     * the default {@link WebViewSavePasswordHandler#DEFAULT} (the Swing
     * "Save password?" prompt).
     *
     * @return {@code this} for chaining
     */
    public final WebViewComponent setSavePasswordHandler(WebViewSavePasswordHandler handler) {
        passwordDispatcher.setHandler(handler);
        return this;
    }

    /** @return the active save-password policy; never {@code null}. */
    public final WebViewSavePasswordHandler getSavePasswordHandler() {
        return passwordDispatcher.getHandler();
    }

    /**
     * Replace the autofill-consent policy.  Passing {@code null} reinstalls
     * the default {@link WebViewFillPasswordHandler#DEFAULT} (autofill
     * unconditionally).  Install {@link WebViewFillPasswordHandler#CONFIRM}
     * for a browser-style "use saved password?" confirmation, or a custom
     * handler that performs an OS biometric / re-authentication check
     * before autofill.  The handler is consulted only on the automatic
     * page-load autofill path; the programmatic read methods are never
     * gated by it.
     *
     * @return {@code this} for chaining
     */
    public final WebViewComponent setFillPasswordHandler(WebViewFillPasswordHandler handler) {
        passwordDispatcher.setFillHandler(handler);
        return this;
    }

    /** @return the active autofill-consent policy; never {@code null}. */
    public final WebViewFillPasswordHandler getFillPasswordHandler() {
        return passwordDispatcher.getFillHandler();
    }

    /**
     * Programmatically store a credential (bypasses the save prompt).
     * Overwrites any existing password for the same {@code {origin,
     * username}}.
     */
    public final void saveCredential(WebViewCredential credential) {
        passwordDispatcher.saveCredential(credential);
    }

    /**
     * @return the most-recently-saved credential for {@code origin}, or
     *         empty if none is stored.
     */
    public final Optional<WebViewCredential> getCredential(String origin) {
        return passwordDispatcher.getCredential(origin);
    }

    /**
     * @return every credential stored for {@code origin},
     *         most-recently-saved first (empty when none).
     */
    public final List<WebViewCredential> getCredentials(String origin) {
        return passwordDispatcher.getCredentials(origin);
    }

    /**
     * @return every credential stored across all origins,
     *         most-recently-saved first (empty when none). The primitive
     *         a host uses to build a "manage saved passwords" UI.
     */
    public final List<WebViewCredential> getAllCredentials() {
        return passwordDispatcher.getAllCredentials();
    }

    /**
     * Delete the stored credential for {@code {origin, username}}.
     *
     * @return whether a credential was actually removed
     */
    public final boolean deleteCredential(String origin, String username) {
        return passwordDispatcher.deleteCredential(origin, username);
    }
}
