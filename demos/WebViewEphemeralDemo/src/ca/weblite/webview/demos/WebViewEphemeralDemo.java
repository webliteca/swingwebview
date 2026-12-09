package ca.weblite.webview.demos;

import ca.weblite.webview.PopupDisposition;
import ca.weblite.webview.WebViewDownloadEvent;
import ca.weblite.webview.WebViewDownloadHandler;
import ca.weblite.webview.WebViewPopupEvent;
import ca.weblite.webview.WebViewPopupHandler;
import ca.weblite.webview.WebViewSchemeHandler;
import ca.weblite.webview.WebViewSchemeRequest;
import ca.weblite.webview.WebViewSchemeResponder;
import ca.weblite.webview.WebViewSchemeResponse;
import ca.weblite.webview.WebViewSchemes;
import ca.weblite.webview.swing.WebViewComponent;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import java.awt.GridLayout;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Demo and check run for ephemeral (private) views (Canvas 39).
 *
 * <p>Ordinary and ephemeral {@link WebViewComponent}s side by side, against a
 * loopback HTTP server.  Each page reports its {@code document.cookie} and its
 * {@code localStorage["k"]} back to the server; the server also records the
 * {@code Cookie} header it received.  The checks follow STORY-015-001's ACs.
 * Only the demo's own cookie {@code swv_e} is inspected.
 *
 * <p>{@code -Dephemeraldemo.auto=true} prints PASS/FAIL per check and exits 0
 * only when every check passes.
 */
public class WebViewEphemeralDemo {

    private static final String COOKIE = "swv_e";
    private static final long STEP_MS = 20000;

    private static volatile boolean auto;
    private static int port;
    private static JPanel grid;

    /** tag -> what the page reported. */
    private static final Map<String, CompletableFuture<Map<String, String>>> reports =
        new ConcurrentHashMap<String, CompletableFuture<Map<String, String>>>();
    /** tag -> the Cookie header the server received for that page. */
    private static final Map<String, String> cookieHeaders = new ConcurrentHashMap<String, String>();
    private static final CompletableFuture<Long> adoptable = new CompletableFuture<Long>();

    private static final List<String> lines = new ArrayList<String>();
    private static boolean pass = true;

    public static void main(String[] args) throws Exception {
        auto = Boolean.getBoolean("ephemeraldemo.auto");
        if (auto) exitAfter(240000, 2, "FAIL: the check run did not finish");
        startServers();
        System.out.println("[ephemeral-demo] serving http://localhost:" + port + "/");
        final boolean schemes = WebViewSchemes.isSupported();
        if (schemes) {
            // Registered before the first engine exists (Canvas 30 D1).
            WebViewSchemes.register("ephdemo", new WebViewSchemeHandler() {
                @Override
                public void handle(WebViewSchemeRequest request, WebViewSchemeResponder responder) {
                    responder.respond(WebViewSchemeResponse.ok("text/html; charset=utf-8",
                        page("scheme", false).getBytes(StandardCharsets.UTF_8)));
                }
            });
        }
        SwingUtilities.invokeAndWait(new Runnable() {
            @Override
            public void run() {
                JFrame frame = new JFrame("WebView Ephemeral Demo");
                frame.setDefaultCloseOperation(WindowConstants.EXIT_ON_CLOSE);
                frame.setSize(1200, 700);
                grid = new JPanel(new GridLayout(2, 3));
                frame.setContentPane(grid);
                frame.setVisible(true);
            }
        });
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    runChecks(schemes);
                } catch (Throwable t) {
                    check("check run completed", false, rootMessage(t));
                }
                for (String l : lines) System.out.println(l);
                System.out.println(pass ? "PASS" : "FAIL");
                if (auto) exitAfter(500, pass ? 0 : 1, null);
            }
        }, "ephemeral-checks").start();
    }

    // -----------------------------------------------------------------------
    // The checks (STORY-015-001)
    // -----------------------------------------------------------------------

    private static void runChecks(boolean schemes) throws Exception {
        final WebViewComponent a = view(false, "ordinary A");
        WebViewComponent probe = a;
        check("ephemeral data is supported here", onEdt(() -> probe.isEphemeralDataSupported()),
            "mode " + (probe.isHeavyweight() ? "heavyweight" : "lightweight"));

        // A sets swv_e=a and localStorage k=a.
        load(a, "/set?v=a&tag=A1", "A1");

        // AC1: an ephemeral view does not see the shared view's data.
        final WebViewComponent e1 = view(true, "ephemeral E1");
        Map<String, String> r = load(e1, "/echo?tag=E1", "E1");
        check("AC1 ephemeral sends no shared cookie", !hasCookie(cookieHeaders.get("E1")),
            "Cookie header " + names(cookieHeaders.get("E1")));
        check("AC1 ephemeral page sees no shared cookie", !hasCookie(r.get("dc")), "document.cookie " + names(r.get("dc")));
        check("AC1 ephemeral page sees no shared localStorage", r.get("ls").isEmpty(), "k=" + r.get("ls"));

        // E1 sets swv_e=b and k=b.
        load(e1, "/set?v=b&tag=E1set", "E1set");

        // AC2: the shared view does not see the ephemeral view's data.
        r = load(a, "/echo?tag=A2", "A2");
        check("AC2 shared view keeps its own cookie", "a".equals(cookieValue(cookieHeaders.get("A2"))),
            "swv_e=" + cookieValue(cookieHeaders.get("A2")));
        check("AC2 shared view does not see ephemeral localStorage", "a".equals(r.get("ls")), "k=" + r.get("ls"));

        // AC7: two ordinary views still share.
        final WebViewComponent b = view(false, "ordinary B");
        load(b, "/echo?tag=B", "B");
        check("AC7 ordinary views share cookies", "a".equals(cookieValue(cookieHeaders.get("B"))),
            "swv_e=" + cookieValue(cookieHeaders.get("B")));

        // AC3: two ephemeral views do not share.
        final WebViewComponent e2 = view(true, "ephemeral E2");
        r = load(e2, "/echo?tag=E2", "E2");
        check("AC3 second ephemeral view sends no cookie", !hasCookie(cookieHeaders.get("E2")),
            "Cookie header " + names(cookieHeaders.get("E2")));
        check("AC3 second ephemeral view sees no localStorage", r.get("ls").isEmpty(), "k=" + r.get("ls"));

        // D6: getCookies on each view reads that view's own store.
        String url = "http://localhost:" + port + "/";
        String ce1 = e1.getCookies(url).get(STEP_MS, TimeUnit.MILLISECONDS);
        String ca = a.getCookies(url).get(STEP_MS, TimeUnit.MILLISECONDS);
        check("D6 getCookies on the ephemeral view reads its own store", "b".equals(cookieValue(ce1)),
            "swv_e=" + cookieValue(ce1));
        check("D6 getCookies on the shared view is unchanged", "a".equals(cookieValue(ca)),
            "swv_e=" + cookieValue(ca));

        // AC5: a popup of an ephemeral view stays in its store.
        onEdt(() -> {
            e1.setPopupHandler(new WebViewPopupHandler() {
                @Override public PopupDisposition popupDisposition(WebViewPopupEvent ev) {
                    return PopupDisposition.ADOPT;
                }
                @Override public void popupAdoptable(WebViewPopupEvent ev, long popupId) {
                    adoptable.complete(popupId);
                }
            });
            return null;
        });
        CompletableFuture<Map<String, String>> popupReport = expect("P");
        e1.eval("window.open('/echo?tag=P', '_blank', 'width=400,height=300');");
        Long popupId = null;
        try {
            popupId = adoptable.get(STEP_MS, TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            check("AC5 popup offered for adoption", false, "no popupAdoptable: " + rootMessage(ex));
        }
        if (popupId != null) {
            final long id = popupId;
            onEdt(() -> {
                WebViewComponent p = WebViewComponent.adoptPopup(id);
                addToGrid(p, "popup of E1");
                return null;
            });
            popupReport.get(STEP_MS, TimeUnit.MILLISECONDS);
            check("AC5 popup carries the opener's ephemeral cookie",
                "b".equals(cookieValue(cookieHeaders.get("P"))),
                "swv_e=" + cookieValue(cookieHeaders.get("P")));
        }

        // AC6: custom schemes and downloads still work in an ephemeral view.
        if (schemes) {
            r = load(e2, "ephdemo://app/index.html", "scheme");
            check("AC6 custom scheme served in an ephemeral view", r != null, "page reported");
        } else {
            info("AC6 custom scheme", "not available in this native; skipped");
        }
        // Downloads: an ordinary view first, as the baseline; then the
        // ephemeral one.  Triggered as the download demo does, by a
        // <a download> link (clicked by script).
        String baseline = downloadFrom(b, "B");
        if (baseline == null) {
            info("AC6 download", "no download observed in an ordinary view either; not checkable here");
        } else {
            String name = downloadFrom(e2, "E2");
            check("AC6 download handler called in an ephemeral view", "ephdemo.txt".equals(name), "file " + name);
        }

        // AC4: disposed ephemeral data is gone.
        onEdt(() -> {
            grid.remove(e1.getParent());
            e1.dispose();
            grid.revalidate();
            return null;
        });
        final WebViewComponent e3 = view(true, "ephemeral E3");
        r = load(e3, "/echo?tag=E3", "E3");
        check("AC4 a new ephemeral view does not see disposed data", !hasCookie(cookieHeaders.get("E3")),
            "Cookie header " + names(cookieHeaders.get("E3")));
        r = load(a, "/echo?tag=A3", "A3");
        check("AC4 the shared view never received the ephemeral cookie", "a".equals(cookieValue(cookieHeaders.get("A3"))),
            "swv_e=" + cookieValue(cookieHeaders.get("A3")));

        // AC8: too late.
        String msg = onEdt(() -> {
            try {
                a.setEphemeral(true);
                return "no exception";
            } catch (IllegalStateException ex) {
                return ex.getMessage();
            }
        });
        check("AC8 choosing after display is refused",
            "Ephemeral data must be chosen before the WebView is first displayed.".equals(msg), msg);
        check("AC10 password manager off in an ephemeral view",
            onEdt(() -> !e2.isPasswordManagerEnabled()), "isPasswordManagerEnabled");
    }

    // -----------------------------------------------------------------------
    // Views, pages and the server
    // -----------------------------------------------------------------------

    private interface EdtCall<T> { T call() throws Exception; }

    private static <T> T onEdt(final EdtCall<T> c) throws Exception {
        final AtomicReference<T> out = new AtomicReference<T>();
        final AtomicReference<Exception> err = new AtomicReference<Exception>();
        SwingUtilities.invokeAndWait(new Runnable() {
            @Override public void run() {
                try {
                    out.set(c.call());
                } catch (Exception e) {
                    err.set(e);
                }
            }
        });
        if (err.get() != null) throw err.get();
        return out.get();
    }

    private static WebViewComponent view(final boolean ephemeral, final String label) throws Exception {
        return onEdt(() -> {
            WebViewComponent wv = WebViewComponent.create();
            wv.setEphemeral(ephemeral);
            addToGrid(wv, label);
            return wv;
        });
    }

    private static void addToGrid(WebViewComponent wv, String label) {
        JPanel cell = new JPanel(new java.awt.BorderLayout());
        cell.add(new javax.swing.JLabel(label), java.awt.BorderLayout.NORTH);
        cell.add(wv, java.awt.BorderLayout.CENTER);
        grid.add(cell);
        grid.revalidate();
        grid.repaint();
    }

    /** Click a download link in {@code wv}; the suggested name, or null on timeout. */
    private static String downloadFrom(final WebViewComponent wv, String tag) throws Exception {
        final CompletableFuture<String> got = new CompletableFuture<String>();
        onEdt(() -> {
            wv.setDownloadHandler(new WebViewDownloadHandler() {
                @Override public File downloadRequested(WebViewDownloadEvent ev) {
                    got.complete(ev.suggestedFileName());
                    try {
                        File f = File.createTempFile("ephdemo", ".txt");
                        f.deleteOnExit();
                        return f;
                    } catch (IOException ioe) {
                        return null;
                    }
                }
            });
            return null;
        });
        load(wv, "/dlpage?tag=" + tag + "dl", tag + "dl");
        wv.eval("document.getElementById('dl').click();");
        try {
            return got.get(STEP_MS, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException te) {
            return null;
        }
    }

    private static CompletableFuture<Map<String, String>> expect(String tag) {
        CompletableFuture<Map<String, String>> f = new CompletableFuture<Map<String, String>>();
        reports.put(tag, f);
        return f;
    }

    private static Map<String, String> load(WebViewComponent wv, String path, String tag) throws Exception {
        CompletableFuture<Map<String, String>> f = expect(tag);
        final String url = path.startsWith("/") ? "http://localhost:" + port + path : path;
        onEdt(() -> {
            wv.setUrl(url);
            return null;
        });
        return f.get(STEP_MS, TimeUnit.MILLISECONDS);
    }

    /** A page that reports document.cookie and localStorage["k"] for its tag. */
    private static String page(String tag, boolean setStorage) {
        return "<!doctype html><html><head><meta charset=\"utf-8\"></head><body>"
            + "<h3>" + tag + "</h3><pre id=o></pre><script>\n"
            + "var ls=''; try { " + (setStorage ? "localStorage.setItem('k', new URLSearchParams(location.search).get('v'));" : "")
            + " ls = localStorage.getItem('k') || ''; } catch (e) { ls = ''; }\n"
            + "document.getElementById('o').textContent = 'cookie: ' + document.cookie + '\\nk: ' + ls;\n"
            + "new Image().src = 'http://localhost:" + port + "/report?tag=" + tag
            + "&dc=' + encodeURIComponent(document.cookie) + '&ls=' + encodeURIComponent(ls);\n"
            + "</script></body></html>";
    }

    private static void startServers() throws IOException {
        List<HttpServer> servers = new ArrayList<HttpServer>();
        HttpServer v4 = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        port = v4.getAddress().getPort();
        servers.add(v4);
        try {
            servers.add(HttpServer.create(new InetSocketAddress(InetAddress.getByName("::1"), port), 0));
        } catch (IOException ignored) {
            // No IPv6 loopback.
        }
        for (HttpServer s : servers) {
            s.createContext("/", WebViewEphemeralDemo::handle);
            s.start();
        }
    }

    private static void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        Map<String, String> q = query(ex.getRequestURI().getRawQuery());
        String tag = q.get("tag");
        String cookie = ex.getRequestHeaders().getFirst("Cookie");
        ex.getResponseHeaders().add("Cache-Control", "no-store");
        if (path.equals("/set")) {
            cookieHeaders.put(tag, cookie == null ? "" : cookie);
            ex.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + q.get("v") + "; Path=/");
            send(ex, 200, "text/html; charset=utf-8", page(tag, true));
        } else if (path.equals("/echo")) {
            cookieHeaders.put(tag, cookie == null ? "" : cookie);
            send(ex, 200, "text/html; charset=utf-8", page(tag, false));
        } else if (path.equals("/report")) {
            CompletableFuture<Map<String, String>> f = reports.get(tag);
            Map<String, String> m = new HashMap<String, String>();
            m.put("dc", q.containsKey("dc") ? q.get("dc") : "");
            m.put("ls", q.containsKey("ls") ? q.get("ls") : "");
            send(ex, 204, null, null);
            if (f != null) f.complete(m);
        } else if (path.equals("/dlpage")) {
            send(ex, 200, "text/html; charset=utf-8", page(tag, false).replace("<pre id=o></pre>",
                "<a id=dl href=\"/download\" download=\"ephdemo.txt\">ephdemo.txt</a><pre id=o></pre>"));
        } else if (path.equals("/download")) {
            ex.getResponseHeaders().add("Content-Disposition", "attachment; filename=\"ephdemo.txt\"");
            send(ex, 200, "application/octet-stream", "ephemeral demo download\n");
        } else {
            send(ex, 404, "text/plain", "not found");
        }
    }

    private static Map<String, String> query(String raw) throws IOException {
        Map<String, String> m = new HashMap<String, String>();
        if (raw == null) return m;
        for (String p : raw.split("&")) {
            int eq = p.indexOf('=');
            if (eq > 0) m.put(p.substring(0, eq), URLDecoder.decode(p.substring(eq + 1), "UTF-8"));
        }
        return m;
    }

    private static void send(HttpExchange ex, int status, String type, String body) throws IOException {
        if (body == null) {
            ex.sendResponseHeaders(status, -1);
            ex.close();
            return;
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", type);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private static String cookieValue(String header) {
        if (header == null) return null;
        for (String pair : header.split(";")) {
            String p = pair.trim();
            if (p.startsWith(COOKIE + "=")) return p.substring(COOKIE.length() + 1);
        }
        return null;
    }

    private static boolean hasCookie(String header) {
        return cookieValue(header) != null;
    }

    private static List<String> names(String header) {
        List<String> out = new ArrayList<String>();
        if (header == null) return out;
        for (String pair : header.split(";")) {
            String p = pair.trim();
            int eq = p.indexOf('=');
            if (eq > 0) out.add(p.substring(0, eq));
        }
        return out;
    }

    private static synchronized void check(String name, boolean ok, String detail) {
        lines.add("  " + (ok ? "PASS" : "FAIL") + "  " + name + "  [" + detail + "]");
        if (!ok) pass = false;
    }

    private static synchronized void info(String name, String detail) {
        lines.add("  INFO  " + name + "  [" + detail + "]");
    }

    private static String rootMessage(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }

    private static void exitAfter(final long ms, final int status, final String message) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(ms);
                } catch (InterruptedException ignored) {
                }
                if (message != null) {
                    for (String l : lines) System.out.println(l);
                    System.out.println(message);
                }
                System.exit(status);
            }
        }, "demo-exit");
        t.setDaemon(true);
        t.start();
    }
}
