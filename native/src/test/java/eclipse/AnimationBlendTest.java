package eclipse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Pure-logic tests for {@code AnimationPlayer.capturePose} /
 * {@code AnimationPlayer.blendPose} pose crossfading (no GL/GLFW).
 *
 * <p>Same synthetic rig as {@code SkeletonAnimationTest}, built by hand here:
 *
 * <pre>
 *   Root(0) -&gt; Hips(1) -&gt; Chest(2) -&gt; Head(3)
 *                        Chest(2) -&gt; LeftArm(4)
 * </pre>
 *
 * <p>Node indices and joint (skin-order) indices coincide in this fixture:
 * node {@code i} is joint {@code i}. Bind locals are translation-only
 * (identity quaternions, unit scales), so a bind world matrix is a pure
 * translation and the inverse bind matrices below are computed manually as
 * the inverse of those pure translations (identity rotation, negated summed
 * translation) — not by calling into {@code Skeleton}'s own matrix code.
 * Dynamic rotations are exercised through {@code setLocal}.
 *
 * <p>Signatures matched to the implementations:
 * {@code AnimationPlayer.PoseSnapshot} (AnimationPlayer.java:1020),
 * {@code capturePose(Skeleton)} (AnimationPlayer.java:1120) and
 * {@code blendPose(Skeleton, PoseSnapshot, float)} (AnimationPlayer.java:1224)
 * — both instance methods on {@code AnimationPlayer}. Documented blend
 * semantics (AnimationPlayer.java:1194-1197,1225-1231): per bone the result
 * is {@code lerp/slerp(from, current, alpha)} with {@code alpha} clamped to
 * [0,1] (NaN is a no-op), {@code alpha == 0} copies {@code from} exactly,
 * {@code alpha == 1} is a no-op fast path, and a {@code null} snapshot (or
 * skeleton) is a no-op. Write-back goes through the player's
 * {@code nodeToBone} map (AnimationPlayer.java:1234), so the fixture player
 * is built with that map for every node, exactly like
 * {@code SkeletonAnimationTest.newPlayer()}.
 *
 * <p>Each alpha probe re-poses the chest first: {@code blendPose} mutates the
 * skeleton in place and always blends the snapshot toward whatever pose is
 * current at call time, so probes must not chain off a previous blend.
 */
public class AnimationBlendTest {

    private static final float EPS = 1e-5f;
    /** Looser tolerance for comparisons involving a computed slerp. */
    private static final float MIDPOINT_EPS = 1e-4f;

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
     * Player for this rig. The {@code nodeToBone} map for every node is what
     * {@code blendPose}'s primary write-back path iterates
     * (AnimationPlayer.java:1234), so every fixture joint is blended.
     * Bind locals are supplied explicitly from the fixture constants (the
     * same data {@link #newTemplate()} is built from), mirroring
     * {@code SkeletonAnimationTest.newPlayer()}.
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
    // Matrix / pose helpers (column-major float[16] per joint)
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

    private static void assertAllJointsEqual(float[] expected, float[] actual, String what) {
        for (int j = 0; j < BONE_NAMES.length; j++) {
            assertEquals(
                    0.0f,
                    maxAbsDiff(jointMatrix(expected, j), jointMatrix(actual, j)),
                    EPS,
                    BONE_NAMES[j] + ": " + what);
        }
    }

    /** xyzw quaternion for a rotation of {@code radians} about +X. */
    private static float[] quatAboutX(float radians) {
        float half = radians * 0.5f;
        return new float[]{(float) Math.sin(half), 0.0f, 0.0f, (float) Math.cos(half)};
    }

    /** Poses only the Chest rotation about +X; null translation keeps bind. */
    private static void poseChest(Skeleton skeleton, float radiansAboutX) {
        skeleton.setLocal("Chest", null, quatAboutX(radiansAboutX));
    }

    /**
     * Rotation angle about +X carried by a joint matrix. In this fixture the
     * Chest joint rotation block is a pure RotX (ancestors are
     * rotation-identity and every inverse bind matrix is
     * rotation-identity), stored column-major, so {@code m[5] = cos(angle)}
     * and {@code m[6] = sin(angle)} (Skeleton.composeLocal,
     * Skeleton.java:501-502).
     */
    private static float angleAboutX(float[] jointMatrix) {
        return (float) Math.atan2(jointMatrix[6], jointMatrix[5]);
    }

    // ------------------------------------------------------------------
    // (1a) alpha=0 restores the captured pose exactly
    // ------------------------------------------------------------------

    @Test
    void blendPoseAlphaZeroRestoresCapturedPose() {
        Skeleton skeleton = newSkeleton();
        AnimationPlayer player = newPlayer();
        float[] bind = computeJointMatrices(skeleton);

        // Capture the bind pose, then pose the Chest 90 degrees about X.
        AnimationPlayer.PoseSnapshot snapshot = player.capturePose(skeleton);
        poseChest(skeleton, (float) (Math.PI / 2.0));
        float[] posed = computeJointMatrices(skeleton);
        assertTrue(
                maxAbsDiff(jointMatrix(bind, JOINT_CHEST), jointMatrix(posed, JOINT_CHEST)) > 0.1f,
                "sanity: posing Chest 90 degrees should change its joint matrix");

        player.blendPose(skeleton, snapshot, 0.0f);

        // alpha=0 copies `from` exactly: every joint is back at bind.
        float[] restored = computeJointMatrices(skeleton);
        assertAllJointsEqual(bind, restored, "alpha=0 must restore the captured pose");
        float[] chestQuat = skeleton.getLocalQuat("Chest");
        assertEquals(0.0f, chestQuat[0], EPS, "restored Chest quat x");
        assertEquals(0.0f, chestQuat[1], EPS, "restored Chest quat y");
        assertEquals(0.0f, chestQuat[2], EPS, "restored Chest quat z");
        assertEquals(1.0f, chestQuat[3], EPS, "restored Chest quat w");
    }

    // ------------------------------------------------------------------
    // (1b) alpha=1 is a no-op (fast path keeps the current pose)
    // ------------------------------------------------------------------

    @Test
    void blendPoseAlphaOneIsNoOp() {
        Skeleton skeleton = newSkeleton();
        AnimationPlayer player = newPlayer();

        AnimationPlayer.PoseSnapshot snapshot = player.capturePose(skeleton);
        poseChest(skeleton, (float) (Math.PI / 2.0));
        float[] before = computeJointMatrices(skeleton);

        player.blendPose(skeleton, snapshot, 1.0f);

        float[] after = computeJointMatrices(skeleton);
        assertAllJointsEqual(before, after, "alpha=1 must keep the current pose untouched");
        assertEquals(
                Math.PI / 2.0,
                angleAboutX(jointMatrix(after, JOINT_CHEST)),
                0.01,
                "alpha=1 must leave the Chest at the posed 90 degrees");
    }

    // ------------------------------------------------------------------
    // (1c) alpha=0.5 is the halfway pose (slerp midpoint)
    // ------------------------------------------------------------------

    @Test
    void blendPoseAlphaHalfIsSlerpMidpoint() {
        Skeleton skeleton = newSkeleton();
        AnimationPlayer player = newPlayer();
        float[] bind = computeJointMatrices(skeleton);

        AnimationPlayer.PoseSnapshot snapshot = player.capturePose(skeleton);
        poseChest(skeleton, (float) (Math.PI / 2.0));
        float[] at90 = computeJointMatrices(skeleton);

        player.blendPose(skeleton, snapshot, 0.5f);
        float[] half = computeJointMatrices(skeleton);
        float[] chestHalf = jointMatrix(half, JOINT_CHEST);

        // The midpoint differs from BOTH endpoints.
        assertTrue(
                maxAbsDiff(jointMatrix(bind, JOINT_CHEST), chestHalf) > 0.1f,
                "alpha=0.5 Chest matrix must differ from the captured (0 degree) pose");
        assertTrue(
                maxAbsDiff(jointMatrix(at90, JOINT_CHEST), chestHalf) > 0.1f,
                "alpha=0.5 Chest matrix must differ from the current (90 degree) pose");
        // ... specifically by half the angle: 45 degrees.
        assertEquals(
                Math.PI / 4.0,
                angleAboutX(chestHalf),
                0.01,
                "alpha=0.5 slerp midpoint angle must be approx half of 90 degrees");

        // And it equals a skeleton posed directly at 45 degrees.
        Skeleton direct = newSkeleton();
        poseChest(direct, (float) (Math.PI / 4.0));
        float[] directHalf = jointMatrix(computeJointMatrices(direct), JOINT_CHEST);
        assertEquals(
                0.0f,
                maxAbsDiff(chestHalf, directHalf),
                MIDPOINT_EPS,
                "alpha=0.5 Chest matrix must equal the direct 45-degree pose");

        // Descendants inherit the halfway rotation.
        assertTrue(
                maxAbsDiff(jointMatrix(bind, JOINT_HEAD), jointMatrix(half, JOINT_HEAD)) > 0.1f,
                "alpha=0.5 must also move descendant Head away from bind");
        assertTrue(
                maxAbsDiff(jointMatrix(at90, JOINT_HEAD), jointMatrix(half, JOINT_HEAD)) > 0.1f,
                "alpha=0.5 Head must differ from its 90-degree pose too");
    }

    // ------------------------------------------------------------------
    // Translations are lerped (alpha=0.5 halfway, alpha=0 restores)
    // ------------------------------------------------------------------

    @Test
    void blendPoseLerpsTranslations() {
        Skeleton skeleton = newSkeleton();
        AnimationPlayer player = newPlayer();

        // Captured Chest local translation is the bind (0, 0.5, 0).
        AnimationPlayer.PoseSnapshot snapshot = player.capturePose(skeleton);

        // Move only the Chest local translation: (0, 0.5, 0) -> (0.5, 0.5, 0);
        // null quat restores/keeps the bind (identity) rotation.
        skeleton.setLocal("Chest", new float[] {0.5f, 0.5f, 0.0f}, null);

        player.blendPose(skeleton, snapshot, 0.5f);
        float[] halfway = skeleton.getLocalTranslation("Chest");
        assertEquals(0.25f, halfway[0], EPS, "alpha=0.5 Chest translation x must be lerped halfway");
        assertEquals(0.5f, halfway[1], EPS, "alpha=0.5 Chest translation y");
        assertEquals(0.0f, halfway[2], EPS, "alpha=0.5 Chest translation z");

        // Re-pose, then alpha=0 copies the captured translation exactly.
        skeleton.setLocal("Chest", new float[] {0.5f, 0.5f, 0.0f}, null);
        player.blendPose(skeleton, snapshot, 0.0f);
        float[] restored = skeleton.getLocalTranslation("Chest");
        assertEquals(0.0f, restored[0], EPS, "alpha=0 Chest translation x must restore captured");
        assertEquals(0.5f, restored[1], EPS, "alpha=0 Chest translation y must restore captured");
        assertEquals(0.0f, restored[2], EPS, "alpha=0 Chest translation z must restore captured");
    }

    // ------------------------------------------------------------------
    // (2) Null safety: null snapshot / null skeleton / NaN alpha are no-ops
    // ------------------------------------------------------------------

    @Test
    void blendPoseNullAndNaNAreSafeNoOps() {
        Skeleton skeleton = newSkeleton();
        AnimationPlayer player = newPlayer();

        AnimationPlayer.PoseSnapshot snapshot = player.capturePose(skeleton);
        poseChest(skeleton, (float) (Math.PI / 2.0));
        float[] before = computeJointMatrices(skeleton);

        assertDoesNotThrow(() -> player.blendPose(skeleton, null, 0.5f));
        assertDoesNotThrow(() -> player.blendPose(skeleton, null, 0.0f));
        assertDoesNotThrow(() -> player.blendPose(null, snapshot, 0.5f));
        assertDoesNotThrow(() -> player.blendPose(skeleton, snapshot, Float.NaN));

        float[] after = computeJointMatrices(skeleton);
        assertAllJointsEqual(before, after, "null/NaN blendPose calls must not change the pose");
    }

    // ------------------------------------------------------------------
    // Alpha outside [0,1] is clamped (documented contract)
    // ------------------------------------------------------------------

    @Test
    void blendPoseClampsAlphaToRange() {
        Skeleton skeleton = newSkeleton();
        AnimationPlayer player = newPlayer();
        float[] bind = computeJointMatrices(skeleton);

        AnimationPlayer.PoseSnapshot snapshot = player.capturePose(skeleton);
        poseChest(skeleton, (float) (Math.PI / 2.0));
        float[] at90 = computeJointMatrices(skeleton);

        // alpha > 1 clamps to 1: no-op.
        player.blendPose(skeleton, snapshot, 2.0f);
        assertAllJointsEqual(at90, computeJointMatrices(skeleton), "alpha>1 must clamp to 1 (no-op)");

        // alpha < 0 clamps to 0: captured pose restored.
        player.blendPose(skeleton, snapshot, -1.0f);
        assertAllJointsEqual(bind, computeJointMatrices(skeleton), "alpha<0 must clamp to 0 (restore)");
    }

    // ------------------------------------------------------------------
    // The snapshot is independent of later skeleton mutation
    // ------------------------------------------------------------------

    @Test
    void capturePoseSnapshotUnaffectedByLaterMutation() {
        Skeleton skeleton = newSkeleton();
        AnimationPlayer player = newPlayer();

        AnimationPlayer.PoseSnapshot snapshot = player.capturePose(skeleton);

        // Mutate the source skeleton after capture; the (opaque, immutable)
        // snapshot must still hold the bind locals it captured.
        poseChest(skeleton, (float) (Math.PI / 2.0));
        skeleton.setLocal("Chest", new float[] {0.5f, 0.5f, 0.0f}, null);

        assertEquals(BONE_NAMES.length, snapshot.nodeCount(), "snapshot node count");
        assertEquals(BONE_NAMES.length, snapshot.jointCount(), "snapshot joint count");

        float[] capturedQuat = snapshot.quatForBone("Chest");
        assertNotNull(capturedQuat, "snapshot should contain the Chest joint");
        assertEquals(0.0f, capturedQuat[0], EPS, "captured Chest quat x");
        assertEquals(0.0f, capturedQuat[1], EPS, "captured Chest quat y");
        assertEquals(0.0f, capturedQuat[2], EPS, "captured Chest quat z");
        assertEquals(1.0f, capturedQuat[3], EPS, "captured Chest quat w");

        float[] capturedTrans = snapshot.translationForNode(NODE_CHEST);
        assertEquals(0.0f, capturedTrans[0], EPS, "captured Chest node translation x");
        assertEquals(0.5f, capturedTrans[1], EPS, "captured Chest node translation y");
        assertEquals(0.0f, capturedTrans[2], EPS, "captured Chest node translation z");
    }
}
