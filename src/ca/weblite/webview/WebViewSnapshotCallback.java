/*
 * MIT License
 *
 * Copyright (c) 2026 Steve Hannah
 */
package ca.weblite.webview;

/**
 * Internal JNI bridge interface invoked by the native engine when a picture
 * of a view (a snapshot) is ready or has failed (Canvas 40 D2).
 *
 * <p><strong>Not part of the public application API.</strong>
 * Application code takes pictures through
 * {@link ca.weblite.webview.swing.WebViewComponent#takeSnapshot()}, which
 * returns a future; this interface is the underlying bridge.  It is
 * {@code public} only because the JNI bridge in
 * {@code src_c/webview_embed.cpp} and {@code windows/webview_embed.cc} needs
 * to call it.
 *
 * <p>The native side calls {@link #onSnapshotFinished} exactly once per
 * request, from the engine UI thread or a helper thread.
 */
public interface WebViewSnapshotCallback {

    /**
     * @param png   the picture as PNG bytes, or {@code null} when it failed
     * @param error the reason it failed, when {@code png} is {@code null}
     */
    void onSnapshotFinished(byte[] png, String error);
}
