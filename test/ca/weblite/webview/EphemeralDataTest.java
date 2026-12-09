/*
 * MIT License
 *
 * Copyright (c) 2026 Steve Hannah
 */
package ca.weblite.webview;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

/**
 * {@link EphemeralData} (Canvas 39): the create flag, the fixed messages, and
 * a probe that answers rather than throws without a native library.
 */
public class EphemeralDataTest {

    @Test
    public void flagsFollowTheChoice() {
        assertEquals(0, EphemeralData.flags(false));
        assertEquals(EphemeralData.FLAG_EPHEMERAL, EphemeralData.flags(true));
        assertEquals(1, EphemeralData.FLAG_EPHEMERAL);
    }

    @Test
    public void messagesAreExact() {
        assertEquals("Ephemeral browser data is not available in this version of the native library.",
                EphemeralData.NOT_AVAILABLE);
        assertEquals("Ephemeral data must be chosen before the WebView is first displayed.",
                EphemeralData.TOO_LATE);
    }

    @Test
    public void probeAnswersFalseWithoutNatives() {
        // Unit tests run without the native library loaded: the probe must
        // absorb the link error and answer false, for either mode (D4).
        assertFalse(EphemeralData.isAvailable(true));
        assertFalse(EphemeralData.isAvailable(false));
    }
}
