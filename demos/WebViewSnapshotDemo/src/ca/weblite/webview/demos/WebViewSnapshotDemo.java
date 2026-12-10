/*
 * MIT License
 *
 * Copyright (c) 2026 Steve Hannah
 */
package ca.weblite.webview.demos;

import ca.weblite.webview.swing.WebViewComponent;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CompletableFuture;
import javax.imageio.ImageIO;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.WindowConstants;

/**
 * Take-a-picture demo (Canvas 40).  Two components show the same solid red
 * page: one at 400 × 300 in the window, one inside a 1 × 1 clipping panel of
 * the same window (as an app parks a hidden view).  "Take pictures" draws
 * each with {@link WebViewComponent#takeSnapshot()} and writes them to
 * {@code ~/webview-snapshot-demo.png} and
 * {@code ~/webview-snapshot-demo-clipped.png}.
 *
 * <p>With {@code -Dsnapshotdemo.auto=true} it takes both pictures once the
 * pages have loaded, plus one of a component that was never shown, and exits
 * 0 only when both pictures are at least 400 × 300 with a red centre and the
 * third failed; 1 otherwise; 2 on a 30 s timeout.
 */
public class WebViewSnapshotDemo {

    private static final String PAGE =
        "<!doctype html><html><head><meta charset='utf-8'><style>"
        + "html, body { margin: 0; height: 100%; background: #ff0000; color: #fff;"
        + "  font: 32px sans-serif }"
        + "</style></head><body><p style='margin:20px'>snapshot</p></body></html>";

    private static JTextArea log;

    public static void main(String[] args) throws IOException {
        final File html = File.createTempFile("webview-snapshot-demo", ".html");
        html.deleteOnExit();
        Files.write(html.toPath(), PAGE.getBytes(StandardCharsets.UTF_8));
        final boolean auto = Boolean.getBoolean("snapshotdemo.auto");
        SwingUtilities.invokeLater(() -> buildUi(html, auto));
    }

    private static void buildUi(File html, boolean auto) {
        JFrame frame = new JFrame("WebView Snapshot Demo");
        frame.setDefaultCloseOperation(WindowConstants.EXIT_ON_CLOSE);
        frame.setSize(700, 600);
        frame.setLocationRelativeTo(null);

        final WebViewComponent shown = WebViewComponent.create();
        shown.setPreferredSize(new Dimension(400, 300));
        JPanel shownHolder = new JPanel();
        shownHolder.add(shown);

        // The clipped view: 400 × 300 itself, inside a 1 × 1 panel (AC2).
        final WebViewComponent clipped = WebViewComponent.create();
        JPanel clip = new JPanel(null);
        clip.setPreferredSize(new Dimension(1, 1));
        clip.add(clipped);
        clipped.setBounds(0, 0, 400, 300);

        final WebViewComponent neverShown = WebViewComponent.create();

        log = new JTextArea(8, 70);
        log.setEditable(false);
        log.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));

        final File home = new File(System.getProperty("user.home"));
        final File shownPng = new File(home, "webview-snapshot-demo.png");
        final File clippedPng = new File(home, "webview-snapshot-demo-clipped.png");

        JButton take = new JButton("Take pictures");
        take.addActionListener(e -> {
            report("shown", shown.takeSnapshot(), shownPng);
            report("clipped", clipped.takeSnapshot(), clippedPng);
        });
        JPanel controls = new JPanel();
        controls.add(take);
        controls.add(clip);

        frame.add(controls, BorderLayout.NORTH);
        frame.add(shownHolder, BorderLayout.CENTER);
        frame.add(new JScrollPane(log), BorderLayout.SOUTH);
        frame.setVisible(true);

        append("Native snapshots supported: " + WebViewComponent.isSnapshotSupported());
        shown.setUrl(html.toURI().toString());
        clipped.setUrl(html.toURI().toString());

        if (!auto) {
            return;
        }
        Timer t = new Timer(4000, e -> {
            CompletableFuture<BufferedImage> f1 = report("shown", shown.takeSnapshot(), shownPng);
            CompletableFuture<BufferedImage> f2 =
                report("clipped", clipped.takeSnapshot(), clippedPng);
            CompletableFuture<BufferedImage> f3 =
                report("never-shown", neverShown.takeSnapshot(), null);
            // Every future completes on the EDT: wait for all three without
            // blocking it.
            CompletableFuture.allOf(f1.handle((x, y) -> null), f2.handle((x, y) -> null),
                    f3.handle((x, y) -> null)).thenRun(() -> {
                boolean ok = !f1.isCompletedExceptionally() && !f2.isCompletedExceptionally()
                    && redCentre(f1.join()) && redCentre(f2.join())
                    && f3.isCompletedExceptionally();
                SwingUtilities.invokeLater(() -> {
                    System.out.println("Snapshot demo " + (ok ? "PASSED" : "FAILED"));
                    System.exit(ok ? 0 : 1);
                });
            });
        });
        t.setRepeats(false);
        t.start();
        Timer watchdog = new Timer(30000, e -> {
            System.out.println("Snapshot demo FAILED: timed out");
            System.exit(2);
        });
        watchdog.setRepeats(false);
        watchdog.start();
    }

    /** At least 400 × 300, with a red centre pixel. */
    private static boolean redCentre(BufferedImage img) {
        if (img == null || img.getWidth() < 400 || img.getHeight() < 300) {
            return false;
        }
        int rgb = img.getRGB(img.getWidth() / 2, img.getHeight() / 2);
        int r = (rgb >> 16) & 0xff, g = (rgb >> 8) & 0xff, b = rgb & 0xff;
        return r > 200 && g < 60 && b < 60;
    }

    private static CompletableFuture<BufferedImage> report(final String label,
            CompletableFuture<BufferedImage> f, final File out) {
        append(label + ": taking a picture ...");
        f.whenComplete((img, err) -> {
            if (err != null) {
                append(label + ": failed - " + err.getMessage());
                return;
            }
            int rgb = img.getRGB(img.getWidth() / 2, img.getHeight() / 2);
            String saved = "";
            if (out != null) {
                try {
                    ImageIO.write(img, "png", out);
                    saved = ", wrote " + out;
                } catch (IOException x) {
                    saved = ", could not write " + out + ": " + x.getMessage();
                }
            }
            append(label + ": " + img.getWidth() + " x " + img.getHeight()
                + ", centre #" + String.format("%06x", rgb & 0xffffff)
                + ", on EDT: " + SwingUtilities.isEventDispatchThread() + saved);
        });
        return f;
    }

    private static void append(String line) {
        System.out.println(line);
        if (log != null) {
            log.append(line + "\n");
        }
    }
}
