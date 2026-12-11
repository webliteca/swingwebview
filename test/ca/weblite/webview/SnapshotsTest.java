/*
 * MIT License
 *
 * Copyright (c) 2026 Steve Hannah
 */
package ca.weblite.webview;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;

/** The snapshot request (Canvas 40 op 2): decoding, sentences, exactly once. */
public class SnapshotsTest {

    private static final Executor NOW = Runnable::run;

    private static byte[] png(int w, int h) throws IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        img.setRGB(w / 2, h / 2, 0xff0000);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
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

    @Test
    public void testPngCompletesWithItsImage() throws Exception {
        Snapshots.Request r = Snapshots.request(NOW);
        r.callback.onSnapshotFinished(png(40, 30), null);
        BufferedImage img = r.future.get(5, TimeUnit.SECONDS);
        assertEquals(40, img.getWidth());
        assertEquals(30, img.getHeight());
        assertEquals(0xff0000, img.getRGB(20, 15) & 0xffffff);
    }

    @Test
    public void testBadBytesAreUnreadable() throws Exception {
        Snapshots.Request r = Snapshots.request(NOW);
        r.callback.onSnapshotFinished(new byte[] {1, 2, 3}, null);
        assertEquals(Snapshots.UNREADABLE, failure(r.future));
    }

    @Test
    public void testAnErrorFailsWithIt() throws Exception {
        Snapshots.Request r = Snapshots.request(NOW);
        r.callback.onSnapshotFinished(null, "Snapshots need macOS 10.13 or later.");
        assertEquals("Snapshots need macOS 10.13 or later.", failure(r.future));
    }

    @Test
    public void testNoBytesAndNoErrorIsNotDrawn() throws Exception {
        Snapshots.Request r = Snapshots.request(NOW);
        r.callback.onSnapshotFinished(null, null);
        assertEquals("The WebView could not be drawn.", failure(r.future));
    }

    @Test
    public void testASecondAnswerIsIgnored() throws Exception {
        Snapshots.Request r = Snapshots.request(NOW);
        r.callback.onSnapshotFinished(png(4, 4), null);
        r.callback.onSnapshotFinished(null, "late");
        r.fail("later");
        assertEquals(4, r.future.get(5, TimeUnit.SECONDS).getWidth());
    }

    @Test
    public void testCompleteNullIsUnreadable() throws Exception {
        Snapshots.Request r = Snapshots.request(NOW);
        r.complete(null);
        assertEquals(Snapshots.UNREADABLE, failure(r.future));
    }

    @Test
    public void testIsAvailableNeverThrows() {
        Snapshots.isAvailable();
    }
}
