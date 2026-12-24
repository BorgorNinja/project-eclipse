package eclipse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Pure-logic tests for {@link AnimationPlayer#applyWeightOverlay} (no GL/GLFW).
 *
 * <p>Same hand-built synthetic-rig style as {@code SkeletonAnimationTest}:
 * bind locals are translation-only (identity quaternions, unit scales), so
 * each bind world matrix is a pure translation equal to the sum of the bind
 * translations from the root down to that node, and the inverse bind
 * matrices are computed manually here as the inverse of those pure
 * translations (identity rotation, negated summed translation) rather than
 * by calling into {@code Skeleton}'s own matrix code. Node indices and
 * joint (skin-order) indices coincide: node {@code i} is joint {@code i}.
 *
 * <pre>
 *   Root(0) -&gt; Hips(1) -&gt; Spine(2) -&gt; Chest(3) -&gt; Head(4)
 *                                              Chest(3) -&gt; LeftArm(5)
 *                                              Chest(3) -&gt; RightArm(6) -&gt; RightForearm(7)
 * </pre>
 *
 * <p>Bone names deliberately match {@code AnimationPlayer}'s procedural /
 * overlay aliases ({@code Hips}, {@code Spine}, {@code Chest}, {@code Head},
 * {@code LeftArm}, {@code RightArm}) so the overlay deltas resolve onto
 * this rig. {@code RightForearm} hangs straight down from {@code RightArm}
 * (bind local {@code (0, -0.3, 0)}) so a forward shoulder swing carries its
 * joint with it.
 *
 * <p>Signatures matched to the implementations:
 * {@code applyWeightOverlay(String, float, float, Skeleton)} (void;
 * AnimationPlayer.java:1067) with {@code STATE_RUN} / {@code STATE_MELEE}
 * (AnimationPlayer.java:119,122). The overlay is the additive layer applied
 * AFTER a clip pose (AnimationPlayer.java:1004-1010): it reads each bone's
 * current local quat/translation and right-multiplies its delta on top, so
 * every test here re-samples a clip first (which resets the skeleton to
 * bind, AnimationPlayer.java:857) and only then calls the overlay. Calling
 * the overlay twice without re-sampling would accumulate deltas, so the
 * MELEE helper builds a fresh pose per phase.
 *
 * <p>Phase constants used below are the overlay's assumed clocks
 * (AnimationPlayer.java:990,993): run period 0.8 s, punch window 0.95 s.
 * RUN lean at speedNorm 1 is {@code (0.10 + 0.14) / 2 = 0.12} rad each on
 * spine and chest (AnimationPlayer.java:1090-1092). PUNCH at phase 0.30 is
 * the end of the windup segment (full coil, right arm cocked back) and at
 * phase 0.50 the end of the strike segment (torso snapped through, right
 * arm thrust forward; AnimationPlayer.java:1124-1144).
 */
public class WeightOverlayTest {

    private static final float EPS = 1e-5f;

    // Node index == joint index in this fixture.
    private static final int JOINT_ROOT = 0;
    private static final int JOINT_HIPS = 1;
    private static final int JOINT_SPINE = 2;
    private static final int JOINT_CHEST = 3;
    private static final int JOINT_HEAD = 4;
    private static final int JOINT_LEFT_ARM = 5;
    private static final int JOINT_RIGHT_ARM = 6;
    private static final int JOINT_RIGHT_FOREARM = 7;

    private static final int NODE_CHEST = JOINT_CHEST;

    private static final String[] BONE_NAMES = {
        "Root", "Hips", "Spine", "Chest", "Head", "LeftArm", "RightArm", "RightForearm"
    };

    /** Node parents: Root; Hips<-Root; Spine<-Hips; Chest<-Spine; Head/arms<-Chest; RightForearm<-RightArm. */
    private static final int[] NODE_PARENTS = {-1, 0, 1, 2, 3, 3, 3, 6};

    /** Bind local translations per node (x,y,z triples, node order). */
    private static final float[] BIND_TRANSLATIONS = {
        0.0f, 0.0f, 0.0f,       // Root
        0.0f, 1.0f, 0.0f,       // Hips, local to Root
        0.0f, 0.25f, 0.0f,      // Spine, local to Hips
        0.0f, 0.25f, 0.0f,      // Chest, local to Spine
        0.0f, 0.4f, 0.0f,       // Head, local to Chest
        0.35f, 0.3f, 0.0f,      // LeftArm, local to Chest
        -0.35f, 0.3f, 0.0f,     // RightArm, local to Chest (character right is -X)
        0.0f, -0.3f, 0.0f       // RightForearm, local to RightArm (hangs down)
    };

    /** Bind local rotations: identity (xyzw) for every node. */
    private static final float[] BIND_QUATS_XYZW = {
        0f, 0f, 0f, 1f,
        0f, 0f, 0f, 1f,
        0f, 0f, 0f, 1f,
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
                2, "Spine",
                3, "Chest",
                4, "Head",
                5, "LeftArm",
                6, "RightArm",
                7, "RightForearm");
    }

    /**
     * Player for this rig with bind locals supplied explicitly from the
     * fixture constants (the same data {@link #newTemplate()} is built
     * from), so overlay translation offsets have a known bind base and the
     * overlay's current-local reads resolve through {@code Skeleton}.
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

    /** Registers a constant Chest pitch-about-X rotation clip (same angle at both keys). */
    private static void registerChestRotationClip(
            AnimationPlayer player, String name, float chestPitchRad) {
        float[] q = quatAboutX(chestPitchRad);
        AnimationPlayer.Clip clip = AnimationPlayer.Clip.builder(name)
                .channel(
                        NODE_CHEST,
                        AnimationPlayer.Clip.Path.ROTATION,
                        new float[] {0.0f, 1.0f},
                        new float[] {q[0], q[1], q[2], q[3], q[0], q[1], q[2], q[3]},
                        AnimationPlayer.Clip.Interpolation.LINEAR)
                .build();
        player.registerClip(clip);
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

    /** xyzw quaternion for a rotation of {@code radians} about +X. */
    private static float[] quatAboutX(float radians) {
        float half = radians * 0.5f;
        return new float[]{(float) Math.sin(half), 0.0f, 0.0f, (float) Math.cos(half)};
    }

    // ------------------------------------------------------------------
    // (1) RUN overlay adds spine/chest lean on top of a clip pose
    // ------------------------------------------------------------------

    @Test
    void runOverlayAddsSpineChestLeanOnTopOfClipPose() {
        Skeleton skeleton = newSkeleton();
        AnimationPlayer player = newPlayer();

        // Clip-only pose: Chest pitched 0.30 rad about X, everything else bind.
        // The overlay must ADD its lean on top of this pose, not replace it.
        registerChestRotationClip(player, "runClipFixture", 0.30f);
        assertTrue(player.applyClip("runClipFixture", 0.20f, skeleton));
        float[] clipOnly = computeJointMatrices(skeleton);

        // t = 0.20 s is a quarter of the assumed 0.8 s run period (gait phase
        // pi/2), speedNorm 1: spine+chest each gain 0.12 rad of X pitch.
        player.applyWeightOverlay(AnimationPlayer.STATE_RUN, 0.20f, 1.0f, skeleton);
        float[] overlay = computeJointMatrices(skeleton);

        assertTrue(
                maxAbsDiff(
                                jointMatrix(clipOnly, JOINT_SPINE),
                                jointMatrix(overlay, JOINT_SPINE))
                        > 0.05f,
                "RUN overlay should change the Spine joint matrix");
        assertTrue(
                maxAbsDiff(
                                jointMatrix(clipOnly, JOINT_CHEST),
                                jointMatrix(overlay, JOINT_CHEST))
                        > 0.05f,
                "RUN overlay should change the Chest joint matrix");
        assertTrue(
                maxAbsDiff(
                                jointMatrix(clipOnly, JOINT_HEAD),
                                jointMatrix(overlay, JOINT_HEAD))
                        > 0.05f,
                "RUN overlay lean should also carry its descendant Head");

        // Lean direction: in this fixture every inverse bind matrix has
        // identity rotation, so a joint (skin) matrix's 3x3 rotation part is
        // exactly the joint's world rotation. Element [6] is the Z component
        // of the second column (the image of +Y, the up-vector): a positive
        // increase means an Rx rotation tipping +Y toward +Z, i.e. the torso
        // leaning forward (front = +Z) on top of the clip pitch. The 0.30 rad
        // clip pitch plus 0.24 rad of overlay spine+chest pitch (and the
        // small gait-synced hips rock) grows this element by ~0.26.
        float[] chestClip = jointMatrix(clipOnly, JOINT_CHEST);
        float[] chestOverlay = jointMatrix(overlay, JOINT_CHEST);
        float[] headClip = jointMatrix(clipOnly, JOINT_HEAD);
        float[] headOverlay = jointMatrix(overlay, JOINT_HEAD);
        assertTrue(
                chestOverlay[6] > chestClip[6] + 0.05f,
                "RUN overlay should tip the Chest up-vector toward +Z (forward lean): clip="
                        + chestClip[6] + " overlay=" + chestOverlay[6]);
        assertTrue(
                headOverlay[6] > headClip[6] + 0.05f,
                "RUN overlay should tip the Head up-vector toward +Z (forward lean): clip="
                        + headClip[6] + " overlay=" + headOverlay[6]);
    }

    // ------------------------------------------------------------------
    // (2) MELEE overlay: windup vs impact chest/arm pose
    // ------------------------------------------------------------------

    /**
     * Joint matrices for one punch-overlay phase, built the way the overlay
     * is meant to be used: sample a (neutral) clip first, then apply the
     * MELEE overlay on top. A fresh skeleton/player per call keeps the two
     * phases independent (overlay deltas would otherwise accumulate).
     * The punch branch ignores {@code speedNorm}, passed as 0.
     */
    private static float[] meleePoseJointMatrices(float t) {
        Skeleton skeleton = newSkeleton();
        AnimationPlayer player = newPlayer();
        registerChestRotationClip(player, "neutralClipFixture", 0.0f);
        assertTrue(player.applyClip("neutralClipFixture", 0.0f, skeleton));
        player.applyWeightOverlay(AnimationPlayer.STATE_MELEE, t, 0.0f, skeleton);
        return computeJointMatrices(skeleton);
    }

    @Test
    void meleeOverlayImpactMovesRightArmForwardOfWindup() {
        // Punch window is 0.95 s: t = 0.285 is phase 0.30 (windup fully
        // coiled: torso yaw -0.35 rad total, right arm cocked back, hips
        // shifted back) and t = 0.475 is phase 0.50 (strike landed: torso
        // yaw +0.5 rad, right arm pitched forward, hips driven forward).
        float[] windup = meleePoseJointMatrices(0.285f);
        float[] impact = meleePoseJointMatrices(0.475f);

        assertTrue(
                maxAbsDiff(
                                jointMatrix(windup, JOINT_CHEST),
                                jointMatrix(impact, JOINT_CHEST))
                        > 0.1f,
                "MELEE windup and impact should produce different Chest matrices");
        assertTrue(
                maxAbsDiff(
                                jointMatrix(windup, JOINT_RIGHT_ARM),
                                jointMatrix(impact, JOINT_RIGHT_ARM))
                        > 0.1f,
                "MELEE windup and impact should produce different RightArm matrices");
        assertTrue(
                maxAbsDiff(
                                jointMatrix(windup, JOINT_RIGHT_FOREARM),
                                jointMatrix(impact, JOINT_RIGHT_FOREARM))
                        > 0.1f,
                "MELEE windup and impact should produce different RightForearm matrices");

        // Arm forward displacement from the joint translation column
        // (elements 12,13,14; [14] is Z, forward = +Z on this rig). At
        // impact the +0.5 rad torso yaw carries the right (-X) shoulder
        // toward +Z, the right arm pitches forward off the chest, and the
        // hips shift +Z; at windup all three contributions reverse, so the
        // RightArm skin-matrix Z at impact clears windup by a wide margin
        // (about 1.9 in this fixture, asserted conservatively at 0.5).
        float windupArmZ = jointMatrix(windup, JOINT_RIGHT_ARM)[14];
        float impactArmZ = jointMatrix(impact, JOINT_RIGHT_ARM)[14];
        assertTrue(
                impactArmZ > windupArmZ + 0.5f,
                "MELEE impact should displace the RightArm joint forward (+Z) of windup: windupZ="
                        + windupArmZ + " impactZ=" + impactArmZ);
    }

    // ------------------------------------------------------------------
    // (3) Unknown / unsupported overlay state is a safe no-op
    // ------------------------------------------------------------------

    @Test
    void unknownOverlayStateIsNoOp() {
        Skeleton skeleton = newSkeleton();
        AnimationPlayer player = newPlayer();
        registerChestRotationClip(player, "neutralClipFixture", 0.0f);
        assertTrue(player.applyClip("neutralClipFixture", 0.0f, skeleton));
        float[] clipOnly = computeJointMatrices(skeleton);

        // Unknown states canonicalise to idle, which has no overlay branch:
        // the clip pose must come through completely untouched.
        player.applyWeightOverlay("xyzzyNoSuchState", 0.20f, 1.0f, skeleton);
        assertEquals(
                0.0f,
                maxAbsDiff(clipOnly, computeJointMatrices(skeleton)),
                EPS,
                "unknown overlay state should leave every joint matrix unchanged");

        // Null and idle are likewise safe no-ops (canonicalState maps both
        // to idle instead of throwing).
        player.applyWeightOverlay(null, 0.20f, 1.0f, skeleton);
        assertEquals(
                0.0f,
                maxAbsDiff(clipOnly, computeJointMatrices(skeleton)),
                EPS,
                "null overlay state should leave every joint matrix unchanged");
        player.applyWeightOverlay(AnimationPlayer.STATE_IDLE, 0.20f, 1.0f, skeleton);
        assertEquals(
                0.0f,
                maxAbsDiff(clipOnly, computeJointMatrices(skeleton)),
                EPS,
                "idle overlay state should leave every joint matrix unchanged");
    }
}
