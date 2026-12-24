package eclipse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Pure-logic tests for {@link Skeleton} and {@link AnimationPlayer} (no GL/GLFW).
 *
 * <p>Synthetic rig, built by hand here (the same arrays {@code GlbLoader}
 * would supply for a real skin):
 *
 * <pre>
 *   Root(0) -&gt; Hips(1) -&gt; Chest(2) -&gt; Head(3)
 *                        Chest(2) -&gt; LeftArm(4)
 * </pre>
 *
 * <p>Node indices and joint (skin-order) indices coincide in this fixture:
 * node {@code i} is joint {@code i}. Bind locals are translation-only
 * (identity quaternions, unit scales), so a bind world matrix is a pure
 * translation equal to the sum of the bind translations from the root down
 * to that node. The inverse bind matrices below are therefore computed
 * manually in this test as the inverse of those pure translations
 * (identity rotation, negated summed translation) — not by calling into
 * {@code Skeleton}'s own matrix code. Dynamic rotations are still exercised
 * through {@code setLocal} and through an animation clip.
 *
 * <p>Bone names deliberately match {@code AnimationPlayer}'s procedural
 * aliases ({@code Hips}, {@code Chest}, {@code Head}, {@code LeftArm}) so
 * the procedural crouch pose resolves onto this rig.
 *
 * <p>Signatures matched to the implementations:
 * {@code Skeleton.Template(jointBoneNames, jointNodeIndices,
 * inverseBindMatrices, nodeNames, nodeParents, bindTranslations,
 * bindQuatsXyzw, bindScales)} (Skeleton.java:84),
 * {@code new Skeleton(template)} (Skeleton.java:207),
 * {@code setLocal(bone, translationOrNull, quatXyzwOrNull)} — {@code null}
 * restores that component to bind (Skeleton.java:363),
 * {@code computeJointMatrices(float[])} (Skeleton.java:446),
 * {@code AnimationPlayer.Clip.builder(name).channel(node, Path, times,
 * values, Interpolation)} (AnimationPlayer.java:327,361),
 * {@code registerClip} / {@code applyClip(String, time, skeleton)}
 * (AnimationPlayer.java:697,826) and
 * {@code applyState(state, time, speedNorm, skeleton)} (AnimationPlayer.java:973),
 * whose crouch fallback offsets the hips by
 * {@code (0, -0.40 * hipScale, -0.18 * hipScale)} with
 * {@code hipScale = |bindTranslationY(Hips)|}
 * (AnimationPlayer.java:1206,1227; {@code = 1.0} in this fixture).
 */
public class SkeletonAnimationTest {

    private static final float EPS = 1e-5f;

    // Node index == joint index in this fixture.
    private static final int JOINT_ROOT = 0;
    private static final int JOINT_HIPS = 1;
    private static final int JOINT_CHEST = 2;
    private static final int JOINT_HEAD = 3;
    private static final int JOINT_LEFT_ARM = 4;

    private static final int NODE_CHEST = JOINT_CHEST;

    private static final String[] BONE_NAMES = {"Root", "Hips", "Chest", "Head", "LeftArm"};

    /** Node parents: Root; Hips<-Root; Chest<-Hips; Head<-Chest; LeftArm<-Chest. */
    private static final int[] NODE_PARENTS = {-1, 0, 1, 2, 2};

    /** Bind local translations per node (x,y,z triples, node order). */
    private static final float[] BIND_TRANSLATIONS = {
        0.0f, 0.0f, 0.0f,       // Root
        0.0f, 1.0f, 0.0f,       // Hips,  local to Root
        0.0f, 0.5f, 0.0f,       // Chest, local to Hips
        0.0f, 0.4f, 0.0f,       // Head,  local to Chest
        0.35f, 0.3f, 0.0f       // LeftArm, local to Chest
    };

    /** Bind local rotations: identity (xyzw) for every node. */
    private static final float[] BIND_QUATS_XYZW = {
        0f, 0f, 0f, 1f,
        0f, 0f, 0f, 1f,
        0f, 0f, 0f, 1f,
        0f, 0f, 0f, 1f,
        0f, 0f, 0f, 1f
    };

    /** Bind local scales: unit for every node. */
    private static final float[] BIND_SCALES = {
        1f, 1f, 1f,
        1f, 1f, 1f,
        1f, 1f, 1f,
        1f, 1f, 1f,
        1f, 1f, 1f
    };

    // ------------------------------------------------------------------
    // Fixture construction (manual bind worlds / inverse bind matrices)
    // ------------------------------------------------------------------

    /**
     * Inverse bind matrices, computed manually: bind locals are
     * translation-only, so each bind world is the pure translation obtained
     * by summing bind translations from the root to the node, and its
     * inverse is the pure translation by the negated sum (column-major
     * identity rotation with {@code -worldTranslation} in column 3).
     */
    private static float[] computeInverseBindMatricesManually() {
        int joints = BONE_NAMES.length;
        float[] ibm = new float[joints * 16];
        for (int node = 0; node < joints; node++) {
            float worldX = 0.0f;
            float worldY = 0.0f;
            float worldZ = 0.0f;
            for (int cur = node; cur >= 0; cur = NODE_PARENTS[cur]) {
                worldX += BIND_TRANSLATIONS[cur * 3 + 0];
                worldY += BIND_TRANSLATIONS[cur * 3 + 1];
                worldZ += BIND_TRANSLATIONS[cur * 3 + 2];
            }
            int off = node * 16;
            ibm[off + 0] = 1.0f;
            ibm[off + 5] = 1.0f;
            ibm[off + 10] = 1.0f;
            ibm[off + 15] = 1.0f;
            ibm[off + 12] = -worldX;
            ibm[off + 13] = -worldY;
            ibm[off + 14] = -worldZ;
        }
        return ibm;
    }

    private static Skeleton.Template newTemplate() {
        int nodes = BONE_NAMES.length;
        int[] jointNodeIndices = new int[nodes];
        for (int i = 0; i < nodes; i++) {
            jointNodeIndices[i] = i; // joint i is node i in this fixture
        }
        return new Skeleton.Template(
                BONE_NAMES,
                jointNodeIndices,
                computeInverseBindMatricesManually(),
                BONE_NAMES,
                NODE_PARENTS,
                BIND_TRANSLATIONS,
                BIND_QUATS_XYZW,
                BIND_SCALES);
    }

    private static Skeleton newSkeleton() {
        return new Skeleton(newTemplate());
    }

    private static Map<Integer, String> nodeToBone() {
        return Map.of(
                0, "Root",
                1, "Hips",
                2, "Chest",
                3, "Head",
                4, "LeftArm");
    }

    /**
     * Player for this rig with bind locals supplied explicitly from the
     * fixture constants (the same data {@link #newTemplate()} is built
     * from), so procedural translation offsets have a known bind base.
     */
    private static AnimationPlayer newPlayer() {
        AnimationPlayer player = new AnimationPlayer(nodeToBone());
        for (int i = 0; i < BONE_NAMES.length; i++) {
            player.setBindLocalTranslation(
                    BONE_NAMES[i],
                    Arrays.copyOfRange(BIND_TRANSLATIONS, i * 3, i * 3 + 3));
            player.setBindLocalQuat(
                    BONE_NAMES[i],
                    Arrays.copyOfRange(BIND_QUATS_XYZW, i * 4, i * 4 + 4));
        }
        return player;
    }

    // ------------------------------------------------------------------
    // Matrix helpers (column-major float[16] per joint)
    // ------------------------------------------------------------------

    private static float[] computeJointMatrices(Skeleton skeleton) {
        float[] out = new float[skeleton.jointCount() * 16];
        skeleton.computeJointMatrices(out);
        return out;
    }

    private static float[] jointMatrix(float[] allJoints, int joint) {
        return Arrays.copyOfRange(allJoints, joint * 16, joint * 16 + 16);
    }

    private static float maxAbsDiff(float[] a, float[] b) {
        assertEquals(a.length, b.length, "matrix length mismatch");
        float max = 0.0f;
        for (int i = 0; i < a.length; i++) {
            max = Math.max(max, Math.abs(a[i] - b[i]));
        }
        return max;
    }

    private static void assertIdentity(float[] m, String what) {
        assertEquals(16, m.length);
        for (int i = 0; i < 16; i++) {
            // Column-major diagonal entries are 0, 5, 10, 15.
            float expected = (i == 0 || i == 5 || i == 10 || i == 15) ? 1.0f : 0.0f;
            assertEquals(expected, m[i], EPS, what + " bind matrix element [" + i + "]");
        }
    }

    /** xyzw quaternion for a rotation of {@code radians} about +X. */
    private static float[] quatAboutX(float radians) {
        float half = radians * 0.5f;
        return new float[]{(float) Math.sin(half), 0.0f, 0.0f, (float) Math.cos(half)};
    }

    // ------------------------------------------------------------------
    // (1) Bind pose: every joint matrix is identity
    // ------------------------------------------------------------------

    @Test
    void bindPoseJointMatricesAreIdentity() {
        Skeleton skeleton = newSkeleton();
        assertEquals(BONE_NAMES.length, skeleton.jointCount());
        assertEquals("Chest", skeleton.boneNames()[JOINT_CHEST]);

        float[] joints = computeJointMatrices(skeleton);
        for (int j = 0; j < skeleton.jointCount(); j++) {
            assertIdentity(jointMatrix(joints, j), BONE_NAMES[j]);
        }
    }

    // ------------------------------------------------------------------
    // (2) setLocal rotation on Chest: Chest (and descendants) move, Root does not
    // ------------------------------------------------------------------

    @Test
    void setLocalRotationOnChestChangesChestButNotRoot() {
        Skeleton skeleton = newSkeleton();
        float[] bind = computeJointMatrices(skeleton);

        // Rotate Chest 90 degrees about X; null translation keeps bind translation.
        skeleton.setLocal("Chest", null, quatAboutX((float) (Math.PI / 2.0)));
        float[] after = computeJointMatrices(skeleton);

        assertTrue(
                maxAbsDiff(jointMatrix(bind, JOINT_CHEST), jointMatrix(after, JOINT_CHEST)) > 0.1f,
                "rotating Chest should change the Chest joint matrix");
        assertTrue(
                maxAbsDiff(jointMatrix(bind, JOINT_HEAD), jointMatrix(after, JOINT_HEAD)) > 0.1f,
                "rotating Chest should also move its descendant Head");
        assertEquals(
                0.0f,
                maxAbsDiff(jointMatrix(bind, JOINT_ROOT), jointMatrix(after, JOINT_ROOT)),
                EPS,
                "rotating Chest must not change its ancestor Root");
        assertEquals(
                0.0f,
                maxAbsDiff(jointMatrix(bind, JOINT_HIPS), jointMatrix(after, JOINT_HIPS)),
                EPS,
                "rotating Chest must not change its ancestor Hips");
    }

    // ------------------------------------------------------------------
    // (3a) AnimationPlayer clip: LINEAR rotation at t=0 vs mid-clip
    // ------------------------------------------------------------------

    @Test
    void applyClipRotatesChestBetweenStartAndMidClip() {
        Skeleton skeleton = newSkeleton();
        AnimationPlayer player = newPlayer();

        // One-channel LINEAR rotation clip on the Chest node:
        // identity at t=0, 90 degrees about X at t=1.
        float sqrtHalf = (float) (Math.sqrt(2.0) / 2.0);
        AnimationPlayer.Clip clip = AnimationPlayer.Clip.builder("rotTest")
                .channel(
                        NODE_CHEST,
                        AnimationPlayer.Clip.Path.ROTATION,
                        new float[] {0.0f, 1.0f},
                        new float[] {
                            0.0f, 0.0f, 0.0f, 1.0f,
                            sqrtHalf, 0.0f, 0.0f, sqrtHalf
                        },
                        AnimationPlayer.Clip.Interpolation.LINEAR)
                .build();
        assertEquals(1, clip.channelCount());
        assertEquals(1.0f, clip.duration, EPS);

        player.registerClip(clip);
        assertTrue(player.hasClip("rotTest"));

        assertTrue(player.applyClip("rotTest", 0.0f, skeleton));
        float[] atStart = computeJointMatrices(skeleton);
        // t=0 key is the bind rotation itself, so every joint is back at identity.
        assertIdentity(jointMatrix(atStart, JOINT_CHEST), "Chest at t=0");

        assertTrue(player.applyClip("rotTest", 0.5f, skeleton));
        float[] atMid = computeJointMatrices(skeleton);

        assertTrue(
                maxAbsDiff(jointMatrix(atStart, JOINT_CHEST), jointMatrix(atMid, JOINT_CHEST)) > 0.1f,
                "mid-clip (t=0.5, slerped 45 degrees) should change the Chest joint matrix");
        assertTrue(
                maxAbsDiff(jointMatrix(atStart, JOINT_HEAD), jointMatrix(atMid, JOINT_HEAD)) > 0.1f,
                "mid-clip Chest rotation should also move its descendant Head");
        assertEquals(
                0.0f,
                maxAbsDiff(jointMatrix(atStart, JOINT_ROOT), jointMatrix(atMid, JOINT_ROOT)),
                EPS,
                "the clip only channels Chest, so Root should be unchanged");
    }

    // ------------------------------------------------------------------
    // (3b) Procedural crouch via applyState drops the Hips translation
    // ------------------------------------------------------------------

    @Test
    void applyStateCrouchProceduralDropsHips() {
        Skeleton skeleton = newSkeleton();
        // No clips registered: applyState("crouch", ...) must fall back to
        // the procedural pose and report that (return false).
        AnimationPlayer player = newPlayer();
        assertFalse(player.hasClip("crouch"));

        float[] bind = computeJointMatrices(skeleton);
        float[] hipsBind = jointMatrix(bind, JOINT_HIPS);
        assertIdentity(hipsBind, "Hips at bind");

        boolean usedClip = player.applyState("crouch", 0.0f, 0.0f, skeleton);
        assertFalse(usedClip, "with no crouch clip, applyState should use the procedural pose");

        float[] after = computeJointMatrices(skeleton);
        float[] hipsAfter = jointMatrix(after, JOINT_HIPS);

        // Column-major translation column is elements 12,13,14. At bind the
        // Hips joint matrix is identity (translation 0); the procedural
        // crouch offsets the Hips bind translation by
        // (0, -0.40 * hipScale, -0.18 * hipScale) where hipScale is the
        // captured |bind Y| of Hips (AnimationPlayer.hipsBindHeight /
        // poseCrouchImpl) — 1.0 in this fixture, whose Hips bind local
        // translation is (0, 1, 0) and which is supplied explicitly via
        // setBindLocalTranslation in newPlayer(). Under an identity Root
        // the Hips joint translation therefore moves by exactly that offset.
        float hipScale = 1.0f; // |bindTranslationY("Hips")| in this fixture
        assertEquals(hipsBind[12], hipsAfter[12], EPS, "crouch should not shift Hips in X");
        assertEquals(
                hipsBind[13] - 0.40f * hipScale,
                hipsAfter[13],
                EPS,
                "crouch should drop Hips in Y by 0.40 * hipScale");
        assertEquals(
                hipsBind[14] - 0.18f * hipScale,
                hipsAfter[14],
                EPS,
                "crouch should shift Hips in Z by -0.18 * hipScale");
        assertTrue(
                maxAbsDiff(hipsBind, hipsAfter) > 0.1f,
                "crouch should change the Hips joint matrix");
    }
}
