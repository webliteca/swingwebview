/*
 * MIT License
 *
 * Copyright (c) 2026 Steve Hannah
 */
package ca.weblite.webview.swing;

import ca.weblite.webview.AsyncJavascriptFunction;
import ca.weblite.webview.EphemeralData;
import ca.weblite.webview.JavascriptFunction;
import ca.weblite.webview.WebView;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.concurrent.CompletableFuture;

/**
 * The Java-side rules of ephemeral data (Canvas 39 D1, D11) without a native
 * peer.  Isolation itself is checked by WebViewEphemeralDemo.
 */
public class WebViewComponentEphemeralTest {

    /** A component whose "engine exists" state the test controls. */
    private static final class StubComponent extends WebViewComponent {
        boolean engineCreated;

        @Override protected boolean isEngineCreated() { return engineCreated; }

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

    @Test
    public void defaultIsNotEphemeral() {
        assertFalse(new StubComponent().isEphemeral());
    }

    @Test
    public void choosingBeforeTheEngineExistsWorksAndChains() {
        StubComponent c = new StubComponent();
        assertSame(c, c.setEphemeral(true));
        assertTrue(c.isEphemeral());
        c.setEphemeral(false);
        assertFalse(c.isEphemeral());
    }

    @Test
    public void choosingAfterTheEngineExistsIsRefusedAndKeepsTheStore() {
        StubComponent c = new StubComponent();
        c.engineCreated = true;
        try {
            c.setEphemeral(true);
            fail("expected IllegalStateException");
        } catch (IllegalStateException expected) {
            assertEquals(EphemeralData.TOO_LATE, expected.getMessage());
        }
        assertFalse(c.isEphemeral());
    }

    @Test
    public void passwordManagerIsOffInAnEphemeralView() {
        StubComponent c = new StubComponent();
        c.setPasswordManagerEnabled(true);
        assertTrue(c.isPasswordManagerEnabled());
        c.setEphemeral(true);
        c.setPasswordManagerEnabled(true);
        assertFalse(c.isPasswordManagerEnabled());
        assertTrue(c.passwordDispatcher.isSuppressed());
    }

    @Test
    public void supportProbeAnswersWithoutNatives() {
        assertFalse(new StubComponent().isEphemeralDataSupported());
    }
}
