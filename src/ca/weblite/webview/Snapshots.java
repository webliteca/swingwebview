/*
 * MIT License
 *
 * Copyright (c) 2026 Steve Hannah
 */
package ca.weblite.webview;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.imageio.ImageIO;

/**
 * The capability probe, messages and request plumbing behind taking a
 * picture of a view (Canvas 40).  Internal to the library; applications use
 * {@link ca.weblite.webview.swing.WebViewComponent#takeSnapshot()}.
 */
public final class Snapshots {

    public static final String NOT_AVAILABLE =
            "Snapshots are not available in this version of the native library.";
    public static final String NOT_ATTACHED = "The WebView is not attached yet.";
    public static final String CLOSED = "The WebView was closed.";
    public static final String NO_SIZE = "The WebView has no size to draw.";
    public static final String UNREADABLE =
            "The picture of the WebView could not be read.";
    public static final String NOT_DRAWN = "The WebView could not be drawn.";

    private Snapshots() {
    }

    /**
     * Whether the loaded native library can draw a heavyweight view's
     * picture.  An older native without the entry point answers
     * {@code false} rather than throwing (Canvas 40 D3).
     */
    public static boolean isAvailable() {
        try {
            return WebViewNative.webview_snapshot_available();
        } catch (Throwable t) {
            return false;
        }
    }

    /** A future that has already failed with {@code reason}. */
    public static CompletableFuture<BufferedImage> failed(String reason) {
        CompletableFuture<BufferedImage> f = new CompletableFuture<BufferedImage>();
        f.completeExceptionally(new IOException(reason));
        return f;
    }

    /** A new request whose future completes on {@code completeOn}. */
    public static Request request(Executor completeOn) {
        return new Request(completeOn);
    }

    /**
     * One snapshot request: the future the caller holds and the callback the
     * native side answers.  The first answer wins; later ones are ignored
     * (Canvas 40 AC8).
     */
    public static final class Request {
        public final CompletableFuture<BufferedImage> future =
                new CompletableFuture<BufferedImage>();
        public final WebViewSnapshotCallback callback;
        private final AtomicBoolean done = new AtomicBoolean();
        private final Executor completeOn;

        Request(Executor completeOn) {
            this.completeOn = completeOn;
            this.callback = new WebViewSnapshotCallback() {
                @Override
                public void onSnapshotFinished(byte[] png, String error) {
                    if (png == null) {
                        fail(error == null || error.isEmpty() ? NOT_DRAWN : error);
                        return;
                    }
                    if (done.get()) {
                        return;
                    }
                    BufferedImage image;
                    try {
                        image = ImageIO.read(new ByteArrayInputStream(png));
                    } catch (IOException | RuntimeException e) {
                        image = null;
                    }
                    complete(image);
                }
            };
        }

        /** Complete with {@code image}; {@code null} fails with {@link #UNREADABLE}. */
        public void complete(BufferedImage image) {
            if (image == null) {
                fail(UNREADABLE);
                return;
            }
            finish(image, null);
        }

        /** Fail with {@code reason}, unless the request already finished. */
        public void fail(String reason) {
            finish(null, reason == null || reason.isEmpty() ? NOT_DRAWN : reason);
        }

        private void finish(final BufferedImage image, final String error) {
            if (!done.compareAndSet(false, true)) {
                return;
            }
            completeOn.execute(new Runnable() {
                @Override
                public void run() {
                    if (image != null) {
                        future.complete(image);
                    } else {
                        future.completeExceptionally(new IOException(error));
                    }
                }
            });
        }
    }
}
