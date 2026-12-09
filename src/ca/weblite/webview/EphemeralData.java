/*
 * MIT License
 *
 * Copyright (c) 2026 Steve Hannah
 */
package ca.weblite.webview;

/**
 * The create flag, capability probe and fixed messages behind ephemeral
 * (private) browser data (Canvas 39).  Internal to the library; applications
 * use {@link ca.weblite.webview.swing.WebViewComponent#setEphemeral(boolean)}.
 */
public final class EphemeralData {

    /** The create flag that asks the native engine for an ephemeral store (Canvas 39 D3). */
    public static final int FLAG_EPHEMERAL = 1;

    /** Displaying an ephemeral view where isolation is impossible (Canvas 39 D2). */
    public static final String NOT_AVAILABLE =
            "Ephemeral browser data is not available in this version of the native library.";

    /** Choosing ephemeral data once the engine exists (Canvas 39 D1). */
    public static final String TOO_LATE =
            "Ephemeral data must be chosen before the WebView is first displayed.";

    private EphemeralData() {
    }

    /**
     * Whether the loaded native library can give a view of this mode an
     * ephemeral store (Canvas 39 D4).  An older native without the entry
     * point, or no native at all, answers {@code false} rather than throwing.
     *
     * @param heavyweight whether the view is the heavyweight component
     */
    public static boolean isAvailable(boolean heavyweight) {
        try {
            return WebViewNative.webview_ephemeral_available(heavyweight ? 1 : 0);
        } catch (Throwable t) {
            return false;
        }
    }

    /** The native create flags for this choice (Canvas 39 D3). */
    public static int flags(boolean ephemeral) {
        return ephemeral ? FLAG_EPHEMERAL : 0;
    }
}
