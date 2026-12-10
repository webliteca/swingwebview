/*
 * MIT License
 *
 * Copyright (c) 2026 Steve Hannah
 */
package ca.weblite.webview;

import ca.weblite.webview.swing.WebViewComponent;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.SwingUtilities;

/**
 * The {@code WebViewComponent} snapshot contract (Canvas 40 op 5) without a
 * native peer.  A real picture is verified with the demo.
 */
public class WebViewComponentSnapshotTest {

    /** Stub whose "peer" records the request it was handed. */
    private static final class StubComponent extends WebViewComponent {
        volatile boolean attached = false;
        volatile boolean available = true;
        volatile Snapshots.Request last;

        StubComponent() {
            setSize(100, 80);
        }

        @Override protected boolean snapshotAvailable() { return available; }

        @Override protected boolean takeSnapshotOnPeer(Snapshots.Request r) {
            if (!attached) return false;
            last = r;
            return true;
        }

        void close() {
            failPendingSnapshots();
        }

        @Override public WebViewComponent setUrl(String url) { return this; }
        @Override public String getUrl() { return ""; }
        @Override public WebViewComponent setDebug(boolean debug) { return this; }
        @Override public WebViewComponent addOnBeforeLoad(String js) { return this; }
        @Override public WebViewComponent eval(String js) { return this; }
        @Override public CompletableFuture<String> evalAsync(String js) {
            CompletableFuture<String> f = new CompletableFuture<String>();
            f.completeExceptionally(new IllegalStateException("stub"));
            return f;
        }
        @Override public WebViewComponent addJavascriptCallback(
                String name, WebView.JavascriptCallback cb) { return this; }
        @Override public WebViewComponent addJavascriptFunction(
                String name, JavascriptFunction fn) { return this; }
        @Override public WebViewComponent addJavascriptFunction(
                String name, AsyncJavascriptFunction fn) { return this; }
        @Override public WebViewComponent dispatch(Runnable r) { return this; }
        @Override public void dispose() { }
    }

    private static String failure(CompletableFuture<BufferedImage> f) throws Exception {
        try {
            f.get(5, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            assertTrue(e.getCause() instanceof IOException);
            return e.getCause().getMessage();
        }
        fail("expected the snapshot to fail");
        return null;
    }

    private static void drainEdt() throws Exception {
        SwingUtilities.invokeAndWait(() -> { });
    }

    @Test
    public void testNoPeerFailsNotAttached() throws Exception {
        StubComponent c = new StubComponent();
        assertEquals("The WebView is not attached yet.", failure(c.takeSnapshot()));
    }

    @Test
    public void testNotAvailableFails() throws Exception {
        StubComponent c = new StubComponent();
        c.attached = true;
        c.available = false;
        assertEquals("Snapshots are not available in this version of the native library.",
                failure(c.takeSnapshot()));
    }

    @Test
    public void testNoSizeFails() throws Exception {
        StubComponent c = new StubComponent();
        c.attached = true;
        c.setSize(1, 1);
        assertEquals("The WebView has no size to draw.", failure(c.takeSnapshot()));
    }

    @Test
    public void testPeerImageCompletesOnTheEdt() throws Exception {
        StubComponent c = new StubComponent();
        c.attached = true;
        CompletableFuture<BufferedImage> f = c.takeSnapshot();
        final AtomicBoolean onEdt = new AtomicBoolean();
        f.whenComplete((img, err) -> onEdt.set(SwingUtilities.isEventDispatchThread()));
        drainEdt();
        BufferedImage img = new BufferedImage(10, 10, BufferedImage.TYPE_INT_ARGB);
        c.last.complete(img);
        drainEdt();
        assertSame(img, f.getNow(null));
        assertTrue("completes on the EDT", onEdt.get());
    }

    @Test
    public void testClosingFailsPendingSnapshots() throws Exception {
        StubComponent c = new StubComponent();
        c.attached = true;
        CompletableFuture<BufferedImage> f = c.takeSnapshot();
        drainEdt();
        SwingUtilities.invokeAndWait(c::close);
        assertEquals("The WebView was closed.", failure(f));
    }

    @Test
    public void testIsSnapshotSupportedAgreesWithTheProbe() {
        assertEquals(Snapshots.isAvailable(), WebViewComponent.isSnapshotSupported());
    }
}
