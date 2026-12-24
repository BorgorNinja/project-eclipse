package eclipse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Pure-logic polish tests (JUnit 5, no GL/GLFW): (1) per-bone local scale on
 * {@link Skeleton}, and (2) point-blank bot melee range in {@link Bots}.
 *
 * <p>APIs polled from the current implementations:
 * <ul>
 *   <li>{@code Skeleton.setLocalScale(String, float[])} is public and sets an
 *       <em>absolute</em> xyz scale (Skeleton.java:507); {@code null} restores
 *       the bind scale (Skeleton.java:491-492,524-528). Invalid values
 *       (wrong length, non-finite, or {@code <= 0}) throw and leave the
 *       current scale unchanged (Skeleton.java:495-498,529-539).</li>
 *   <li>{@code Skeleton.getLocalScale(String)} /
 *       {@code getLocalScale(int)} are package-private test helpers
 *       (Skeleton.java:366,378) — reachable here because tests are in the
 *       same {@code eclipse} package. {@code getBindLocalScale(String)} is
 *       the public bind counterpart (Skeleton.java:309).</li>
 *   <li>{@code Skeleton.resetBindPose()} restores translations, quaternions
 *       <em>and scales</em> (Skeleton.java:391-396);
 *       {@code computeJointMatrices(float[])} composes
 *       {@code world * inverseBindMatrix} over the full node tree
 *       (Skeleton.java:567-589) with each local's basis columns scaled by
 *       its scale (Skeleton.java:621-625).</li>
 *   <li>{@code Bots.BOT_MELEE_RANGE = 1.15f} is the bot centre-to-centre
 *       point-blank trigger (Bots.java:122-126 {@code BOT_MELEE_RANGE}),
 *       deliberately separate from {@code PLAYER_MELEE_RANGE = 2.2f}
 *       (Bots.java:111-115) whose legacy alias {@code MELEE_RANGE}
 *       (Bots.java:117-120) measures player-ray-to-AABB-surface. The legacy
 *       alias is therefore <em>not</em> asserted {@code <= 1.2f} here — only
 *       the bot constant is. Bot punches deal {@code BOT_MELEE_DAMAGE}
 *       (Bots.java:134) on a {@code BOT_MELEE_COOLDOWN} cadence
 *       (Bots.java:139) via the melee branch in {@code update}
 *       (Bots.java:792-801), which is an {@code else-if} ahead of gunfire
 *       (Bots.java:802) and uses the distance snapshotted before movement
 *       this frame (Bots.java:758-763,777-781).</li>
 *   <li>{@code Bots.Bot.fireCooldown} is package-private (Bots.java:378) and
 *       {@code meleeCooldown} is public (Bots.java:358-359), so same-package
 *       tests can force the gun channel off to isolate melee damage.</li>
 * </ul>
 *
 * <p>The synthetic rig mirrors {@code SkeletonAnimationTest}'s fixture style
 * (Root -&gt; Hips -&gt; Chest -&gt; Head, Chest -&gt; LeftArm; node index ==
 * joint index; translation-only bind locals with identity quaternions and
 * unit scales; inverse bind matrices computed manually as negated summed
 * bind translations — see SkeletonAnimationTest.java:58-153). Bot positions
 * use the AABB-centre convention of {@code Bots.update} (Bots.java:27-34):
 * player centre {@code {0, 0.875, 0}}, bot centre on the -Z axis.
 */
public class ModelPolishTest {

    private static final float EPS = 1e-5f;

    // ------------------------------------------------------------------
    // (1) Skeleton local scale — synthetic rig (SkeletonAnimationTest style)
    // ------------------------------------------------------------------

    // Node index == joint index in this fixture.
    private static final int JOINT_ROOT = 0;
    private static final int JOINT_HIPS = 1;
    private static final int JOINT_CHEST = 2;
    private static final int JOINT_HEAD = 3;
    private static final int JOINT_LEFT_ARM = 4;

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

    /**
     * Inverse bind matrices, computed manually: bind locals are
     * translation-only, so each bind world is the pure translation obtained
     * by summing bind translations from the root to the node, and its
     * inverse is the pure translation by the negated sum.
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

    private static Skeleton newSkeleton() {
        int nodes = BONE_NAMES.length;
        int[] jointNodeIndices = new int[nodes];
        for (int i = 0; i < nodes; i++) {
            jointNodeIndices[i] = i; // joint i is node i in this fixture
        }
        Skeleton.Template template = new Skeleton.Template(
                BONE_NAMES,
                jointNodeIndices,
                computeInverseBindMatricesManually(),
                BONE_NAMES,
                NODE_PARENTS,
                BIND_TRANSLATIONS,
                BIND_QUATS_XYZW,
                BIND_SCALES);
        return new Skeleton(template);
    }

    private static float[] computeJointMatrices(Skeleton skeleton) {
        float[] out = new float[skeleton.jointCount() * 16];
        skeleton.computeJointMatrices(out);
        return out;
    }

    private static float[] jointMatrix(float[] allJoints, int joint) {
        return Arrays.copyOfRange(allJoints, joint * 16, joint * 16 + 16);
    }

    /** Length of basis column {@code col} (0,1,2) of a column-major mat4. */
    private static float basisColumnLength(float[] m, int col) {
        int o = col * 4;
        float x = m[o + 0];
        float y = m[o + 1];
        float z = m[o + 2];
        return (float) Math.sqrt(x * x + y * y + z * z);
    }

    private static void assertIdentity(float[] m, String what) {
        assertEquals(16, m.length);
        for (int i = 0; i < 16; i++) {
            // Column-major diagonal entries are 0, 5, 10, 15.
            float expected = (i == 0 || i == 5 || i == 10 || i == 15) ? 1.0f : 0.0f;
            assertEquals(expected, m[i], EPS, what + " bind matrix element [" + i + "]");
        }
    }

    private static void assertScale(float[] expected, float[] actual, String what) {
        assertEquals(3, actual.length, what + " scale length");
        for (int i = 0; i < 3; i++) {
            assertEquals(expected[i], actual[i], EPS, what + " scale[" + i + "]");
        }
    }

    /**
     * Scale Chest uniformly by 0.8: the Chest joint matrix's basis columns
     * shrink to length 0.8 (descendants inherit this), ancestors are
     * untouched, and {@code resetBindPose()} restores identity everywhere.
     *
     * <p>Expected Chest joint matrix, derived by hand: world(Chest) has
     * basis 0.8*I and translation (0, 1.5, 0) (Hips 1.0 + Chest 0.5, its own
     * scale does not move its own origin); IBM(Chest) is the pure
     * translation (0, -1.5, 0). So joint = world * IBM has basis 0.8*I and
     * translation y = 1.5 + 0.8*(-1.5) = 0.3.
     */
    @Test
    void chestLocalScaleScalesJointBasisAndResetBindPoseRestores() {
        Skeleton skeleton = newSkeleton();

        // Bind sanity: unit local scale, identity joint matrices.
        assertScale(new float[] {1f, 1f, 1f}, skeleton.getLocalScale("Chest"),
                "Chest at bind");
        assertScale(skeleton.getBindLocalScale("Chest"), skeleton.getLocalScale("Chest"),
                "Chest current vs bind");
        float[] bind = computeJointMatrices(skeleton);
        for (int j = 0; j < skeleton.jointCount(); j++) {
            assertIdentity(jointMatrix(bind, j), BONE_NAMES[j] + " at bind");
        }

        // Absolute scale (not a multiplier): bind is unit, so 0.8 is both.
        skeleton.setLocalScale("Chest", new float[] {0.8f, 0.8f, 0.8f});
        assertScale(new float[] {0.8f, 0.8f, 0.8f}, skeleton.getLocalScale("Chest"),
                "Chest after setLocalScale(0.8)");

        float[] scaled = computeJointMatrices(skeleton);
        float[] chest = jointMatrix(scaled, JOINT_CHEST);
        for (int col = 0; col < 3; col++) {
            assertEquals(0.8f, basisColumnLength(chest, col), EPS,
                    "Chest basis column " + col + " length after 0.8 scale");
        }
        assertEquals(0.8f, chest[0], EPS, "Chest joint[0][0] diagonal");
        assertEquals(0.8f, chest[5], EPS, "Chest joint[1][1] diagonal");
        assertEquals(0.8f, chest[10], EPS, "Chest joint[2][2] diagonal");
        // Translation column: (0, 0.3, 0) per the hand derivation above.
        assertEquals(0.0f, chest[12], EPS, "Chest joint translation X");
        assertEquals(0.3f, chest[13], EPS, "Chest joint translation Y");
        assertEquals(0.0f, chest[14], EPS, "Chest joint translation Z");

        // Descendants inherit the scaled basis; ancestors do not move.
        float[] head = jointMatrix(scaled, JOINT_HEAD);
        for (int col = 0; col < 3; col++) {
            assertEquals(0.8f, basisColumnLength(head, col), EPS,
                    "Head basis column " + col + " should inherit Chest's 0.8 scale");
        }
        float[] leftArm = jointMatrix(scaled, JOINT_LEFT_ARM);
        assertEquals(0.8f, basisColumnLength(leftArm, 0), EPS,
                "LeftArm basis column 0 should inherit Chest's 0.8 scale");
        assertIdentity(jointMatrix(scaled, JOINT_ROOT), "Root after Chest scale");
        assertIdentity(jointMatrix(scaled, JOINT_HIPS), "Hips after Chest scale");

        // resetBindPose() restores scales (and the whole bind pose).
        skeleton.resetBindPose();
        assertScale(skeleton.getBindLocalScale("Chest"), skeleton.getLocalScale("Chest"),
                "Chest after resetBindPose");
        float[] restored = computeJointMatrices(skeleton);
        for (int j = 0; j < skeleton.jointCount(); j++) {
            assertIdentity(jointMatrix(restored, j), BONE_NAMES[j] + " after resetBindPose");
        }
    }

    /**
     * Non-uniform scale hits each basis column independently, and
     * {@code setLocalScale(bone, null)} restores just that bone's bind scale
     * (Skeleton.java:491-492) without needing a full reset.
     */
    @Test
    void chestNonUniformScaleScalesEachBasisColumnAndNullRestoresBindScale() {
        Skeleton skeleton = newSkeleton();

        skeleton.setLocalScale("Chest", new float[] {0.8f, 0.5f, 1.25f});
        assertScale(new float[] {0.8f, 0.5f, 1.25f}, skeleton.getLocalScale("Chest"),
                "Chest after non-uniform setLocalScale");

        float[] chest = jointMatrix(computeJointMatrices(skeleton), JOINT_CHEST);
        assertEquals(0.8f, basisColumnLength(chest, 0), EPS, "basis X scaled by 0.8");
        assertEquals(0.5f, basisColumnLength(chest, 1), EPS, "basis Y scaled by 0.5");
        assertEquals(1.25f, basisColumnLength(chest, 2), EPS, "basis Z scaled by 1.25");
        // Identity bind rotations in this fixture, so diagonals match columns.
        assertEquals(0.8f, chest[0], EPS, "Chest joint[0][0]");
        assertEquals(0.5f, chest[5], EPS, "Chest joint[1][1]");
        assertEquals(1.25f, chest[10], EPS, "Chest joint[2][2]");

        skeleton.setLocalScale("Chest", null);
        assertScale(skeleton.getBindLocalScale("Chest"), skeleton.getLocalScale("Chest"),
                "Chest after setLocalScale(null)");
        assertIdentity(jointMatrix(computeJointMatrices(skeleton), JOINT_CHEST),
                "Chest after null-scale restore");
    }

    /**
     * Invalid scales (zero/negative/non-finite/wrong length) are rejected
     * and leave the previously set scale untouched (Skeleton.java:529-539).
     */
    @Test
    void invalidChestScaleRejectedAndLeavesScaleUnchanged() {
        Skeleton skeleton = newSkeleton();
        skeleton.setLocalScale("Chest", new float[] {0.8f, 0.8f, 0.8f});

        assertThrows(IllegalArgumentException.class,
                () -> skeleton.setLocalScale("Chest", new float[] {0.0f, 1.0f, 1.0f}),
                "zero scale component must throw");
        assertThrows(IllegalArgumentException.class,
                () -> skeleton.setLocalScale("Chest", new float[] {-0.8f, 1.0f, 1.0f}),
                "negative scale component must throw");
        assertThrows(IllegalArgumentException.class,
                () -> skeleton.setLocalScale("Chest", new float[] {Float.NaN, 1.0f, 1.0f}),
                "non-finite scale component must throw");
        assertThrows(IllegalArgumentException.class,
                () -> skeleton.setLocalScale("Chest", new float[] {0.8f, 0.8f}),
                "wrong-length scale must throw");

        assertScale(new float[] {0.8f, 0.8f, 0.8f}, skeleton.getLocalScale("Chest"),
                "Chest scale after rejected calls");
    }

    // ------------------------------------------------------------------
    // (2) Bots point-blank melee range
    // ------------------------------------------------------------------

    /**
     * The bot fist trigger is point blank ({@code <= 1.2f} m centre-to-centre).
     * Name adapted to the polled implementation: {@code BOT_MELEE_RANGE}
     * (Bots.java:126, currently 1.15f). The pre-split {@code MELEE_RANGE}
     * name now aliases the <em>player's</em> 2.2f ray range
     * (Bots.java:115,120), so it is asserted distinct — never {@code <= 1.2f}.
     * A missing/renamed {@code BOT_MELEE_RANGE} field fails via reflection
     * rather than silently falling back to the player constant.
     */
    @Test
    void botMeleeRangeIsPointBlankNotPlayerMeleeRange() throws Exception {
        Field field = Bots.class.getField("BOT_MELEE_RANGE");
        assertTrue(Modifier.isPublic(field.getModifiers()), "BOT_MELEE_RANGE should be public");
        assertTrue(Modifier.isStatic(field.getModifiers()), "BOT_MELEE_RANGE should be static");
        assertTrue(Modifier.isFinal(field.getModifiers()), "BOT_MELEE_RANGE should be final");
        assertEquals(float.class, field.getType(), "BOT_MELEE_RANGE should be a float");

        float botRange = field.getFloat(null);
        assertEquals(Bots.BOT_MELEE_RANGE, botRange, EPS,
                "reflected BOT_MELEE_RANGE should match the compile-time constant");
        assertTrue(botRange > 0.0f, "BOT_MELEE_RANGE must be positive, got " + botRange);
        assertTrue(botRange <= 1.2f,
                "bot melee must be point blank (<= 1.2f m centre-to-centre), got " + botRange);

        // The 2.2f range users felt as "not point blank" is the player's.
        assertEquals(Bots.PLAYER_MELEE_RANGE, Bots.MELEE_RANGE, EPS,
                "legacy MELEE_RANGE aliases PLAYER_MELEE_RANGE (Bots.java:120)");
        assertTrue(Bots.BOT_MELEE_RANGE < Bots.PLAYER_MELEE_RANGE,
                "bot point-blank range must stay tighter than the player ray range");
        assertTrue(Bots.BOT_MELEE_RANGE < Bots.MELEE_RANGE,
                "bot punches must not reuse the 2.2f player alias");
    }

    /** Player AABB centre used by every bot scenario below (Bots.java:29-34). */
    private static final float[] PLAYER_CENTRE = {0.0f, 0.875f, 0.0f};

    /**
     * Spawns wave 1, parks every bot but {@code bots().get(0)} far away
     * (same pattern as PlayerBotsTest.parkOthers), places bot 0 on the -Z
     * axis at {@code |signedZ|} metres from the player centre, and forces
     * its gun channel off ({@code fireCooldown = 10} — package-private
     * field, Bots.java:378) with {@code meleeCooldown = 0} so any damage in
     * the next single {@code update} can only come through the melee branch.
     * Parked bots sit beyond {@code BOT_RANGE} (14f) and cannot interfere
     * in one 0.016s step.
     */
    private static Bots.Bot placeLoneBotForMelee(Bots bots, float signedZ) {
        bots.spawnNextWave(PLAYER_CENTRE[0], PLAYER_CENTRE[1], PLAYER_CENTRE[2]);
        Bots.Bot target = bots.bots().get(0);
        List<Bots.Bot> all = bots.bots();
        for (int i = 0; i < all.size(); i++) {
            Bots.Bot b = all.get(i);
            if (b != target) {
                b.x = 12.0f + i * 3.0f;
                b.y = 0.875f;
                b.z = 12.0f + i * 3.0f;
                b.fireCooldown = 10.0f;
            }
        }
        target.x = 0.0f;
        target.y = 0.875f;
        target.z = signedZ;
        target.fireCooldown = 10.0f;
        target.meleeCooldown = 0.0f;
        target.inRange = false;
        return target;
    }

    /** Damage-callback capture, mirroring PlayerBotsTest's callback style. */
    private static final class DamageCapture implements Bots.PlayerDamageCallback {
        int calls;
        float totalDamage;
        float lastDistance = -1.0f;
        Bots.Bot lastSource;

        @Override
        public void onPlayerDamaged(float damage, Bots.Bot source, float distance) {
            calls++;
            totalDamage += damage;
            lastDistance = distance;
            lastSource = source;
        }
    }

    /**
     * Bot at 1.0f m centre-to-centre (inside BOT_MELEE_RANGE, and exactly
     * the close-in stop Bots.java:262): with the gun cooldown forced high,
     * the fist lands at impact (MELEE_IMPACT_DELAY after swing start) for
     * {@code BOT_MELEE_DAMAGE} — through the callback, the polling total,
     * and a hit MeleeEvent.
     */
    @Test
    void botAtOneMetreMeleeDamagesPlayerInSingleUpdate() {
        Bots bots = new Bots(42L);
        Bots.Bot target = placeLoneBotForMelee(bots, -1.0f);
        DamageCapture capture = new DamageCapture();

        for (int i = 0; i < 40 && capture.calls == 0; i++) {
            bots.update(0.05f, PLAYER_CENTRE, capture);
        }

        assertEquals(1, capture.calls,
                "bot at 1.0f m should punch exactly once, at fist impact");
        assertEquals(Bots.BOT_MELEE_DAMAGE, capture.totalDamage, EPS,
                "point-blank damage should be BOT_MELEE_DAMAGE, not gun BOT_DAMAGE");
        assertEquals(target, capture.lastSource, "damage source should be the lone bot");
        assertEquals(1.0f, capture.lastDistance, 1e-3f,
                "melee callback distance should be the 1.0f m centre distance");
        assertEquals(Bots.BOT_MELEE_DAMAGE, bots.getPlayerDamageTaken(), EPS,
                "polling channel should accumulate the same melee damage");

        List<Bots.MeleeEvent> melee = bots.drainMeleeEvents();
        assertEquals(1, melee.size(), "exactly one melee event expected");
        assertEquals(target, melee.get(0).attacker, "melee event attacker");
        assertTrue(melee.get(0).hitPlayer, "point-blank swing should connect");
        assertEquals(Bots.BOT_MELEE_DAMAGE, melee.get(0).damage, EPS, "melee event damage");
        assertEquals(1.0f, melee.get(0).distance, 1e-3f, "melee event distance");
        assertTrue(bots.drainShotEvents().isEmpty(),
                "gun was forced on cooldown, so no shot event should exist");

        // Punch stamped its cooldown at swing start (now ticking down).
        assertTrue(target.meleeCooldown > 0.0f
                && target.meleeCooldown < Bots.BOT_MELEE_COOLDOWN,
                "a landed punch should have stamped BOT_MELEE_COOLDOWN, got "
                        + target.meleeCooldown);
        assertEquals(AnimationPlayer.STATE_MELEE, target.animState,
                "a landed punch should select the melee anim state");
    }

    /**
     * Bot at 1.6f m centre-to-centre (outside BOT_MELEE_RANGE = 1.15f):
     * a single update must NOT melee-damage it. The gun cooldown is forced
     * high, so this isolates the range gate — in live play the gun branch
     * (Bots.java:802) would still fire at 1.6f m once its cooldown expires;
     * only the fist is asserted absent here. The bot does close in this
     * frame, but the melee check uses the pre-move distance snapshot
     * (Bots.java:761-763 vs movement at 777-781), so closing to ~1.54f m
     * still cannot punch until a later frame inside 1.15f m.
     */
    @Test
    void botAtOnePointSixMetresDoesNotMeleeDamageInSingleUpdate() {
        Bots bots = new Bots(42L);
        Bots.Bot target = placeLoneBotForMelee(bots, -1.6f);
        DamageCapture capture = new DamageCapture();

        bots.update(0.016f, PLAYER_CENTRE, capture);

        assertEquals(0, capture.calls,
                "bot at 1.6f m must not deal any damage in a single update "
                        + "(gun forced onto cooldown, melee out of range)");
        assertEquals(0.0f, capture.totalDamage, EPS, "no damage at 1.6f m");
        assertEquals(0.0f, bots.getPlayerDamageTaken(), EPS,
                "polling total must stay zero at 1.6f m");
        assertTrue(bots.drainMeleeEvents().isEmpty(),
                "no melee swing event may fire from 1.6f m");
        assertTrue(bots.drainShotEvents().isEmpty(),
                "forced-high gun cooldown must also suppress the shot this frame");
        assertEquals(0.0f, target.meleeCooldown, EPS,
                "no punch was thrown, so no melee cooldown should be stamped");

        // It closed in (4.0 m/s * 0.016s = 0.064m toward the player), and
        // the stored distance is still the pre-move 1.6f snapshot.
        assertEquals(1.6f, target.distanceToPlayer, 1e-3f,
                "distanceToPlayer should be the pre-move 1.6f snapshot");
        float after = (float) Math.hypot(target.x - PLAYER_CENTRE[0],
                target.z - PLAYER_CENTRE[2]);
        assertTrue(after < 1.6f,
                "bot should have closed in slightly this frame, after=" + after);
        assertTrue(after > Bots.BOT_MELEE_RANGE,
                "one 0.016s step from 1.6f m must remain outside BOT_MELEE_RANGE, after=" + after);
    }
}
