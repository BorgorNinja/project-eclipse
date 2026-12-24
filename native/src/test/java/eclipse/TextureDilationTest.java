package eclipse;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Pure-logic tests for {@link Main#dilateTransparentTexels(byte[], int, int)}
 * (Main.java:761; contract documented at Main.java:738-760). No GL/native
 * state is touched: the helper is a pure {@code byte[]} transform.
 *
 * <p>Contract under test (from the Main.java javadoc and implementation):
 * transparent texels (alpha {@code < 128}, Main.java:781) copy RGB from
 * their nearest opaque neighbour (multi-source BFS, Main.java:790-838),
 * every alpha byte and every opaque texel is left untouched, the input
 * array is never mutated and a new array is returned (Main.java:746-747,
 * 765). Defensive cases: {@code null} input returns {@code null}
 * (Main.java:762-764); non-positive dimensions or a buffer shorter than
 * {@code w*h*4} returns an unchanged copy (Main.java:766-773); an
 * all-transparent image has no source texel and is returned unchanged
 * (Main.java:786-789).
 */
public class TextureDilationTest {

    // ------------------------------------------------------------------
    // Fixture helpers (RGBA8, row-major; values stored as unsigned bytes)
    // ------------------------------------------------------------------

    private static byte[] newImage(int w, int h) {
        return new byte[w * h * 4];
    }

    private static void setPixel(byte[] rgba, int w, int x, int y,
                                 int r, int g, int b, int a) {
        int off = (y * w + x) * 4;
        rgba[off] = (byte) r;
        rgba[off + 1] = (byte) g;
        rgba[off + 2] = (byte) b;
        rgba[off + 3] = (byte) a;
    }

    private static void assertPixel(byte[] rgba, int w, int x, int y,
                                    int r, int g, int b, int a) {
        int off = (y * w + x) * 4;
        String where = "pixel (" + x + "," + y + ")";
        assertEquals(r, rgba[off] & 0xFF, where + " R");
        assertEquals(g, rgba[off + 1] & 0xFF, where + " G");
        assertEquals(b, rgba[off + 2] & 0xFF, where + " B");
        assertEquals(a, rgba[off + 3] & 0xFF, where + " A");
    }

    /** 3x3 image: pure red everywhere except a transparent-black centre. */
    private static byte[] redAroundTransparentBlackCenter() {
        byte[] rgba = newImage(3, 3);
        for (int y = 0; y < 3; y++) {
            for (int x = 0; x < 3; x++) {
                setPixel(rgba, 3, x, y, 255, 0, 0, 255);
            }
        }
        setPixel(rgba, 3, 1, 1, 0, 0, 0, 0); // transparent black centre
        return rgba;
    }

    // ------------------------------------------------------------------
    // (1) Transparent black surrounded by red becomes red, alpha kept
    // ------------------------------------------------------------------

    @Test
    void transparentBlackSurroundedByRedBecomesRedWithAlphaPreserved() {
        byte[] input = redAroundTransparentBlackCenter();

        byte[] out = Main.dilateTransparentTexels(input, 3, 3);

        assertNotNull(out);
        // Centre copies RGB from its (red) neighbours, alpha untouched (0).
        assertPixel(out, 3, 1, 1, 255, 0, 0, 0);
    }

    @Test
    void dilationPropagatesBeyondImmediateNeighbours() {
        // 3x1 row: red | transparent black | transparent black. The far
        // texel is not adjacent to any opaque source, so it can only be
        // filled by propagation through the middle texel (BFS layers).
        byte[] input = newImage(3, 1);
        setPixel(input, 3, 0, 0, 255, 0, 0, 255);
        setPixel(input, 3, 1, 0, 0, 0, 0, 0);
        setPixel(input, 3, 2, 0, 0, 0, 0, 0);

        byte[] out = Main.dilateTransparentTexels(input, 3, 1);

        assertNotNull(out);
        assertPixel(out, 3, 1, 0, 255, 0, 0, 0);
        assertPixel(out, 3, 2, 0, 255, 0, 0, 0);
    }

    // ------------------------------------------------------------------
    // (2) Opaque pixels unchanged; input never mutated; new array returned
    // ------------------------------------------------------------------

    @Test
    void opaquePixelsAreUnchanged() {
        byte[] input = redAroundTransparentBlackCenter();
        byte[] before = Arrays.copyOf(input, input.length);

        byte[] out = Main.dilateTransparentTexels(input, 3, 3);

        assertNotNull(out);
        for (int y = 0; y < 3; y++) {
            for (int x = 0; x < 3; x++) {
                if (x == 1 && y == 1) {
                    continue; // the transparent centre — covered above
                }
                assertPixel(out, 3, x, y, 255, 0, 0, 255);
            }
        }
        // Pure helper (Main.java:746-747): fresh array, input untouched.
        assertNotSame(input, out);
        assertArrayEquals(before, input);
    }

    @Test
    void distinctOpaqueColoursSurviveVerbatim() {
        // 2x2 with three different opaque texels and one transparent black:
        // every opaque texel must come back byte-for-byte identical.
        byte[] input = newImage(2, 2);
        setPixel(input, 2, 0, 0, 10, 20, 30, 255);
        setPixel(input, 2, 1, 0, 200, 100, 50, 128); // alpha 128 == opaque threshold
        setPixel(input, 2, 0, 1, 1, 2, 3, 255);
        setPixel(input, 2, 1, 1, 0, 0, 0, 0); // transparent black

        byte[] out = Main.dilateTransparentTexels(input, 2, 2);

        assertNotNull(out);
        assertPixel(out, 2, 0, 0, 10, 20, 30, 255);
        assertPixel(out, 2, 1, 0, 200, 100, 50, 128);
        assertPixel(out, 2, 0, 1, 1, 2, 3, 255);
        // The transparent corner is filled from a neighbour (exact source
        // is a BFS tie-break detail), but it must no longer be black and
        // its alpha must be preserved.
        int corner = (1 * 2 + 1) * 4;
        assertEquals(0, out[corner + 3] & 0xFF, "transparent corner alpha must be preserved");
        int r = out[corner] & 0xFF;
        int g = out[corner + 1] & 0xFF;
        int b = out[corner + 2] & 0xFF;
        assertTrue((r | g | b) != 0,
                "transparent corner should have inherited non-black RGB, got "
                        + r + "," + g + "," + b);
    }

    @Test
    void alphaBelow128IsTransparentAlpha128IsOpaque() {
        // Threshold is alpha < 128 (Main.java:739,781): a 127-alpha texel
        // next to red is filled (alpha kept), a 128-alpha texel is an
        // opaque source and keeps its own colour.
        byte[] input = newImage(3, 1);
        setPixel(input, 3, 0, 0, 255, 0, 0, 255);       // red, opaque
        setPixel(input, 3, 1, 0, 9, 9, 9, 127);         // transparent (just under)
        setPixel(input, 3, 2, 0, 9, 9, 9, 128);         // opaque (at threshold)

        byte[] out = Main.dilateTransparentTexels(input, 3, 1);

        assertNotNull(out);
        assertPixel(out, 3, 0, 0, 255, 0, 0, 255);
        assertPixel(out, 3, 1, 0, 255, 0, 0, 127);
        assertPixel(out, 3, 2, 0, 9, 9, 9, 128);
    }

    @Test
    void allOpaqueImageIsReturnedUnchanged() {
        byte[] input = newImage(2, 1);
        setPixel(input, 2, 0, 0, 255, 0, 0, 255);
        setPixel(input, 2, 1, 0, 0, 0, 255, 200);

        byte[] out = Main.dilateTransparentTexels(input, 2, 1);

        assertNotNull(out);
        assertArrayEquals(input, out);
        assertNotSame(input, out);
    }

    // ------------------------------------------------------------------
    // (3) All-transparent image: unchanged, no crash
    // ------------------------------------------------------------------

    @Test
    void allTransparentImageIsUnchangedAndDoesNotCrash() {
        // Varied RGB (not just black): with no opaque source anywhere
        // there is nothing to copy from, so every texel — RGB included —
        // must come back exactly as supplied (Main.java:786-789).
        byte[] input = newImage(2, 2);
        setPixel(input, 2, 0, 0, 0, 0, 0, 0);
        setPixel(input, 2, 1, 0, 10, 20, 30, 0);
        setPixel(input, 2, 0, 1, 40, 50, 60, 127);
        setPixel(input, 2, 1, 1, 70, 80, 90, 1);

        byte[] out = Main.dilateTransparentTexels(input, 2, 2);

        assertNotNull(out);
        assertArrayEquals(input, out);
    }

    // ------------------------------------------------------------------
    // (4) Defensive: null / short buffer / bad dimensions
    // ------------------------------------------------------------------

    @Test
    void nullInputReturnsNull() {
        assertNull(Main.dilateTransparentTexels(null, 3, 3));
        assertNull(Main.dilateTransparentTexels(null, 0, 0));
    }

    @Test
    void shortArrayReturnsUnchangedCopyWithoutCrashing() {
        // w*h = 2*2 needs 16 bytes; supplied buffer has only one texel.
        byte[] input = new byte[] {(byte) 255, 0, 0, (byte) 255};

        byte[] out = Main.dilateTransparentTexels(input, 2, 2);

        assertNotNull(out);
        assertArrayEquals(input, out);
        assertNotSame(input, out);
    }

    @Test
    void nonPositiveDimensionsReturnUnchangedCopyWithoutCrashing() {
        byte[] input = newImage(2, 2);
        setPixel(input, 2, 0, 0, 255, 0, 0, 255);
        setPixel(input, 2, 1, 1, 0, 0, 0, 0);

        assertArrayEquals(input, Main.dilateTransparentTexels(input, 0, 2));
        assertArrayEquals(input, Main.dilateTransparentTexels(input, 2, 0));
        assertArrayEquals(input, Main.dilateTransparentTexels(input, -1, 2));
        assertArrayEquals(input, Main.dilateTransparentTexels(input, 2, -3));
    }
}
