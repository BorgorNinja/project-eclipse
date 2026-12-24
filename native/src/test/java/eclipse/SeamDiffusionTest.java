package eclipse;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Pure-logic tests for {@link GlbLoader#diffuseSeamWeights} (GlbLoader.java:1442;
 * full contract in its javadoc at GlbLoader.java:1380-1441). No GL/native state
 * is touched: the method body (GlbLoader.java:1442-1638) is plain Java —
 * a spatial-hash {@link java.util.HashMap}, {@link Arrays} copies and
 * {@link Math} only — and {@code GlbLoader}'s static initializers are just
 * patterns/constants (GlbLoader.java:153,170,175,180,187), so merely
 * class-loading it here pulls in no LWJGL natives.
 *
 * <p>Contract under test:
 * <ul>
 *   <li>Each vertex blends toward its nearest vertex from a <em>different</em>
 *       primitive within {@code SEAM_DIFFUSION_RADIUS = 0.04m}
 *       (GlbLoader.java:187,1391-1393), by
 *       {@code a = 0.5 * smoothstep(1 - dist/0.04)} with
 *       {@code smoothstep(t) = t*t*(3-2t)} (GlbLoader.java:1394-1401,1559):
 *       {@code a = 0.5} at coincidence, falling to 0 at the rim. At the
 *       fixture distance {@code dist = 0.02m}, {@code t = 0.5},
 *       {@code smoothstep(0.5) = 0.5} and therefore {@code a = 0.25}.</li>
 *   <li>The blended vec4 is the union of both vertices' joint sets, pruned
 *       to the top 4 influences by weight and renormalized to sum 1
 *       (GlbLoader.java:1402-1404,1603-1636) — the renderer's vec4 limit.
 *       Positions are never modified (GlbLoader.java:1411-1412).</li>
 *   <li>Blends read a snapshot of the authored weights, so mutually-nearest
 *       seam pairs pull symmetrically (GlbLoader.java:1407-1412,1493-1496).</li>
 *   <li>Guards are no-ops: {@code null} arrays, a {@code primVertStarts}
 *       shorter than one primitive range, non-positive totals, short
 *       attribute arrays, malformed ranges, and single-primitive input
 *       (GlbLoader.java:1443-1464,1421-1426).</li>
 * </ul>
 *
 * <p>Attribute layout is the merged glTF layout used by the loader: positions
 * are 3 floats per vertex, joints/weights are 4 floats per vertex with each
 * weight vec4 summing to 1 (GlbLoader.java:1435-1440; per-primitive
 * normalization at GlbLoader.java:1302-1317). {@code primVertStarts[k]} to
 * {@code primVertStarts[k+1]} delimit primitive {@code k}, with a trailing
 * total-vertex-count entry (GlbLoader.java:1438-1440,680-685).
 */
public class SeamDiffusionTest {

    private static final float EPS = 1e-4f;

    /** Task-required minority floor for a diffused seam vertex. */
    private static final float MINORITY_MIN = 0.05f;

    // ------------------------------------------------------------------
    // Fixture helpers
    // ------------------------------------------------------------------

    /**
     * Two-primitive seam fixture, 6 interleaved merged vertices:
     * <pre>
     *   prim A (verts 0-2, joint 0 / weight 1):
     *     0: (0,    0,   0)  seam edge end 1
     *     1: (0,    0.5, 0)  seam edge end 2
     *     2: (2,    0,   0)  far away
     *   prim B (verts 3-5, joint 1 / weight 1):
     *     3: (0.02, 0,   0)  seam edge end 1, 0.02 m from vert 0
     *     4: (0.02, 0.5, 0)  seam edge end 2, 0.02 m from vert 1
     *     5: (2,    2,   0)  far away (2 m from the far A vert)
     * </pre>
     * Same-primitive seam neighbours are 0.5 m apart, cross-primitive seam
     * partners 0.02 m, and every far vertex is &gt;= 2 m from any
     * opposite-primitive vertex, so each seam vertex's nearest
     * cross-primitive neighbour is unambiguous and the far vertices have
     * none within the 0.04 m radius.
     */
    private static final class SeamFixture {
        final float[] positions;
        final float[] joints;
        final float[] weights;
        final int[] primVertStarts = {0, 3, 6};

        SeamFixture() {
            positions = new float[] {
                0f,    0f,   0f,   // 0 A seam
                0f,    0.5f, 0f,   // 1 A seam
                2f,    0f,   0f,   // 2 A far
                0.02f, 0f,   0f,   // 3 B seam (0.02 m from vert 0)
                0.02f, 0.5f, 0f,   // 4 B seam (0.02 m from vert 1)
                2f,    2f,   0f    // 5 B far
            };
            joints = new float[6 * 4];
            weights = new float[6 * 4];
            for (int v = 0; v < 6; v++) {
                // Single authored influence: joint (v < 3 ? 0 : 1), weight 1.
                joints[v * 4] = (v < 3) ? 0f : 1f;
                weights[v * 4] = 1f;
            }
        }
    }

    /** Total weight a vertex carries on {@code joint}, summed over its slots. */
    private static float weightOf(float[] joints, float[] weights, int vert, int joint) {
        float sum = 0f;
        for (int slot = 0; slot < 4; slot++) {
            if (Math.round(joints[vert * 4 + slot]) == joint) {
                sum += weights[vert * 4 + slot];
            }
        }
        return sum;
    }

    /** Number of influence slots with a non-(near-)zero weight. */
    private static int nonzeroInfluences(float[] weights, int vert) {
        int count = 0;
        for (int slot = 0; slot < 4; slot++) {
            if (Math.abs(weights[vert * 4 + slot]) > 1e-6f) {
                count++;
            }
        }
        return count;
    }

    private static void assertAllWeightsSumToOne(float[] weights, int vertCount) {
        for (int v = 0; v < vertCount; v++) {
            float sum = weights[v * 4] + weights[v * 4 + 1]
                    + weights[v * 4 + 2] + weights[v * 4 + 3];
            assertEquals(1f, sum, EPS, "vert " + v + " weights must sum to 1, got " + sum);
        }
    }

    private static void assertVertUnchanged(float[] beforeJoints, float[] beforeWeights,
                                            float[] joints, float[] weights, int vert,
                                            String what) {
        assertArrayEquals(
                Arrays.copyOfRange(beforeJoints, vert * 4, vert * 4 + 4),
                Arrays.copyOfRange(joints, vert * 4, vert * 4 + 4),
                what + " (vert " + vert + " joints)");
        assertArrayEquals(
                Arrays.copyOfRange(beforeWeights, vert * 4, vert * 4 + 4),
                Arrays.copyOfRange(weights, vert * 4, vert * 4 + 4),
                what + " (vert " + vert + " weights)");
    }

    // ------------------------------------------------------------------
    // (1) Seam vertices gain both joints; expected split derived by hand:
    //     dist 0.02 -> t = 1 - 0.02/0.04 = 0.5 -> a = 0.5*smoothstep(0.5)
    //     = 0.25 towards the partner, so {0.75 own, 0.25 partner}
    //     (GlbLoader.java:1551-1559). Symmetric in both directions because
    //     blends read the pre-diffusion snapshot (GlbLoader.java:1493-1496).
    // ------------------------------------------------------------------

    @Test
    void seamVerticesGainBothJointsWithMinorityAboveThreshold() {
        SeamFixture f = new SeamFixture();

        GlbLoader.diffuseSeamWeights(f.positions, f.joints, f.weights, f.primVertStarts);

        // Both ends of the shared seam edge, from both sides.
        int[][] seamPairs = {{0, 3}, {1, 4}};
        for (int[] pair : seamPairs) {
            int aVert = pair[0]; // primitive A, authored joint 0
            int bVert = pair[1]; // primitive B, authored joint 1

            float aOwn = weightOf(f.joints, f.weights, aVert, 0);
            float aOther = weightOf(f.joints, f.weights, aVert, 1);
            assertTrue(aOther > MINORITY_MIN,
                    "A seam vert " + aVert + " must gain joint 1 above " + MINORITY_MIN
                            + ", got " + aOther);
            assertEquals(0.25f, aOther, EPS,
                    "A seam vert " + aVert + " joint-1 weight at dist 0.02 m");
            assertEquals(0.75f, aOwn, EPS,
                    "A seam vert " + aVert + " keeps joint-0 weight 0.75");

            float bOwn = weightOf(f.joints, f.weights, bVert, 1);
            float bOther = weightOf(f.joints, f.weights, bVert, 0);
            assertTrue(bOther > MINORITY_MIN,
                    "B seam vert " + bVert + " must gain joint 0 above " + MINORITY_MIN
                            + ", got " + bOther);
            assertEquals(0.25f, bOther, EPS,
                    "B seam vert " + bVert + " joint-0 weight at dist 0.02 m");
            assertEquals(0.75f, bOwn, EPS,
                    "B seam vert " + bVert + " keeps joint-1 weight 0.75");
        }
    }

    // ------------------------------------------------------------------
    // (2) Invariants over the whole fixture after one diffusion pass:
    //     weights sum to 1 per vertex, at most 4 nonzero influences,
    //     positions untouched.
    // ------------------------------------------------------------------

    @Test
    void weightsSumToOneAndStayWithinFourInfluencesAndPositionsUntouched() {
        SeamFixture f = new SeamFixture();
        float[] positionsBefore = f.positions.clone();

        GlbLoader.diffuseSeamWeights(f.positions, f.joints, f.weights, f.primVertStarts);

        assertAllWeightsSumToOne(f.weights, 6);
        for (int v = 0; v < 6; v++) {
            int nonzero = nonzeroInfluences(f.weights, v);
            assertTrue(nonzero <= 4,
                    "vert " + v + " must carry at most 4 nonzero influences, got " + nonzero);
            assertTrue(nonzero >= 1, "vert " + v + " must keep at least one influence");
        }
        // Positions are never modified (GlbLoader.java:1411-1412).
        assertArrayEquals(positionsBefore, f.positions, "diffusion must not move vertices");
    }

    // ------------------------------------------------------------------
    // (3) Far-apart vertices (no cross-primitive neighbour within 0.04 m)
    //     are left exactly as authored.
    // ------------------------------------------------------------------

    @Test
    void farApartVerticesAreUnchanged() {
        SeamFixture f = new SeamFixture();
        float[] jointsBefore = f.joints.clone();
        float[] weightsBefore = f.weights.clone();

        GlbLoader.diffuseSeamWeights(f.positions, f.joints, f.weights, f.primVertStarts);

        assertVertUnchanged(jointsBefore, weightsBefore, f.joints, f.weights, 2,
                "far A vert must be untouched");
        assertVertUnchanged(jointsBefore, weightsBefore, f.joints, f.weights, 5,
                "far B vert must be untouched");
        // And they still carry only their authored joint at weight 1.
        assertEquals(1f, weightOf(f.joints, f.weights, 2, 0), EPS, "far A vert joint 0");
        assertEquals(0f, weightOf(f.joints, f.weights, 2, 1), EPS, "far A vert joint 1");
        assertEquals(1f, weightOf(f.joints, f.weights, 5, 1), EPS, "far B vert joint 1");
        assertEquals(0f, weightOf(f.joints, f.weights, 5, 0), EPS, "far B vert joint 0");
    }

    // ------------------------------------------------------------------
    // (4) Pruning: a union of more than 4 distinct joints is cut to the
    //     top 4 by blended weight and renormalized
    //     (GlbLoader.java:1603-1636). Hand-derived, dist 0.02 -> a = 0.25:
    //       A side: joints 0-3 at .75*{.4,.3,.2,.1} = {.30,.225,.15,.075}
    //               plus B's joints 4-7 at .25*{.4,.3,.2,.1}
    //               = {.10,.075,.05,.025}; top 4 = {0,1,2,4}, sum .775.
    //       B side: symmetric, top 4 = {4,5,6,0}, same sum.
    // ------------------------------------------------------------------

    @Test
    void unionBeyondFourJointsIsPrunedToTopFourAndRenormalized() {
        float[] positions = {0f, 0f, 0f, 0.02f, 0f, 0f};
        float[] joints = {
            0f, 1f, 2f, 3f,   // vert 0 (prim A)
            4f, 5f, 6f, 7f    // vert 1 (prim B)
        };
        float[] weights = {
            0.4f, 0.3f, 0.2f, 0.1f,
            0.4f, 0.3f, 0.2f, 0.1f
        };
        int[] primVertStarts = {0, 1, 2};
        float keptSum = 0.775f; // .30 + .225 + .15 + .10 (see derivation above)

        GlbLoader.diffuseSeamWeights(positions, joints, weights, primVertStarts);

        assertAllWeightsSumToOne(weights, 2);
        assertEquals(4, nonzeroInfluences(weights, 0), "A vert must be pruned to 4 influences");
        assertEquals(4, nonzeroInfluences(weights, 1), "B vert must be pruned to 4 influences");

        // Kept joints, strongest first (slots are sorted descending,
        // GlbLoader.java:1628-1636), with renormalized weights.
        int[] expectedAJoints = {0, 1, 2, 4};
        float[] expectedAWeights = {0.30f / keptSum, 0.225f / keptSum, 0.15f / keptSum, 0.10f / keptSum};
        int[] expectedBJoints = {4, 5, 6, 0};
        float[] expectedBWeights = {0.30f / keptSum, 0.225f / keptSum, 0.15f / keptSum, 0.10f / keptSum};
        for (int slot = 0; slot < 4; slot++) {
            assertEquals(expectedAJoints[slot], Math.round(joints[slot]),
                    "A vert slot " + slot + " joint");
            assertEquals(expectedAWeights[slot], weights[slot], EPS,
                    "A vert slot " + slot + " renormalized weight");
            assertEquals(expectedBJoints[slot], Math.round(joints[4 + slot]),
                    "B vert slot " + slot + " joint");
            assertEquals(expectedBWeights[slot], weights[4 + slot], EPS,
                    "B vert slot " + slot + " renormalized weight");
        }

        // Pruned joints carry no weight on either vertex.
        for (int pruned : new int[] {3, 5, 6, 7}) {
            assertEquals(0f, weightOf(joints, weights, 0, pruned), EPS,
                    "A vert must not carry pruned joint " + pruned);
        }
        for (int pruned : new int[] {1, 2, 3, 7}) {
            assertEquals(0f, weightOf(joints, weights, 1, pruned), EPS,
                    "B vert must not carry pruned joint " + pruned);
        }
    }

    // ------------------------------------------------------------------
    // (5) Null / empty / malformed inputs are safe no-ops: no throw, and
    //     any non-null arrays are left untouched
    //     (GlbLoader.java:1443-1464).
    // ------------------------------------------------------------------

    @Test
    void nullInputsAreSafeNoOps() {
        SeamFixture f = new SeamFixture();
        float[] jointsBefore = f.joints.clone();
        float[] weightsBefore = f.weights.clone();

        assertDoesNotThrow(() -> GlbLoader.diffuseSeamWeights(null, null, null, null),
                "all-null call must not throw");
        assertDoesNotThrow(
                () -> GlbLoader.diffuseSeamWeights(null, f.joints, f.weights, f.primVertStarts),
                "null positions must not throw");
        assertDoesNotThrow(
                () -> GlbLoader.diffuseSeamWeights(f.positions, null, f.weights, f.primVertStarts),
                "null joints must not throw");
        assertDoesNotThrow(
                () -> GlbLoader.diffuseSeamWeights(f.positions, f.joints, null, f.primVertStarts),
                "null weights must not throw");
        assertDoesNotThrow(
                () -> GlbLoader.diffuseSeamWeights(f.positions, f.joints, f.weights, null),
                "null primVertStarts must not throw");

        assertArrayEquals(jointsBefore, f.joints, "null-arg calls must not touch joints");
        assertArrayEquals(weightsBefore, f.weights, "null-arg calls must not touch weights");
    }

    @Test
    void emptyAndDegenerateInputsAreSafeNoOps() {
        // Empty attribute arrays with a zero total.
        assertDoesNotThrow(() -> GlbLoader.diffuseSeamWeights(
                new float[0], new float[0], new float[0], new int[] {0, 0}),
                "empty arrays / zero total must not throw");
        // primVertStarts with fewer than one primitive range.
        assertDoesNotThrow(() -> GlbLoader.diffuseSeamWeights(
                new float[0], new float[0], new float[0], new int[0]),
                "empty primVertStarts must not throw");
        assertDoesNotThrow(() -> GlbLoader.diffuseSeamWeights(
                new float[0], new float[0], new float[0], new int[] {0}),
                "single-entry primVertStarts must not throw");

        SeamFixture f = new SeamFixture();
        float[] jointsBefore = f.joints.clone();
        float[] weightsBefore = f.weights.clone();

        // Single primitive: no different primitive exists to blend with
        // (GlbLoader.java:1461-1464), even though seam pairs sit 0.02 m apart.
        assertDoesNotThrow(() -> GlbLoader.diffuseSeamWeights(
                f.positions, f.joints, f.weights, new int[] {0, 6}),
                "single-primitive call must not throw");
        assertArrayEquals(jointsBefore, f.joints, "single-primitive call must not touch joints");
        assertArrayEquals(weightsBefore, f.weights, "single-primitive call must not touch weights");

        // Ranges claiming more vertices than the arrays hold: no-op rather
        // than half-diffused output (GlbLoader.java:1451-1455).
        assertDoesNotThrow(() -> GlbLoader.diffuseSeamWeights(
                f.positions, f.joints, f.weights, new int[] {0, 3, 99}),
                "over-claiming primVertStarts must not throw");
        assertArrayEquals(jointsBefore, f.joints, "short-array call must not touch joints");
        assertArrayEquals(weightsBefore, f.weights, "short-array call must not touch weights");

        // Non-monotonic ranges: no-op (GlbLoader.java:1456-1460).
        assertDoesNotThrow(() -> GlbLoader.diffuseSeamWeights(
                f.positions, f.joints, f.weights, new int[] {0, 4, 3, 6}),
                "non-monotonic primVertStarts must not throw");
        assertArrayEquals(jointsBefore, f.joints, "malformed-range call must not touch joints");
        assertArrayEquals(weightsBefore, f.weights, "malformed-range call must not touch weights");
    }
}
