package eclipse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Pure-logic tests for {@link Player} and {@link Bots} (no GL/GLFW).
 *
 * <p>Signatures matched to the implementations:
 * {@code Player.update(dt, mouseDX, mouseDY, W, S, A, D, jump, sprint)},
 * {@code Bots.spawnNextWave(cx, cy, cz)},
 * {@code Bots.tryShoot(origin, dir)} and
 * {@code Bots.update(dt, playerPosCentre, PlayerDamageCallback)}.
 */
public class PlayerBotsTest {

    private static final float EPS = 1e-4f;
    private static final float FRAME_DT = 0.016f;

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** One Player frame with no mouse motion. */
    private static void step(Player p, float dt, boolean w, boolean s, boolean a, boolean d,
                             boolean jump, boolean sprint) {
        p.update(dt, 0.0f, 0.0f, w, s, a, d, jump, sprint);
    }

    private static void stepNoKeys(Player p, float dt) {
        step(p, dt, false, false, false, false, false, false);
    }

    /** Kills every bot currently in the list (health is a public field). */
    private static void killAll(Bots bots) {
        for (Bots.Bot b : bots.bots()) {
            b.takeDamage(10_000.0f);
        }
    }

    /** Parks every bot except {@code keep} far from the origin / shot line. */
    private static void parkOthers(Bots bots, Bots.Bot keep) {
        List<Bots.Bot> all = bots.bots();
        for (int i = 0; i < all.size(); i++) {
            Bots.Bot b = all.get(i);
            if (b != keep) {
                b.x = 12.0f + i * 3.0f;
                b.y = 0.875f;
                b.z = 12.0f + i * 3.0f;
            }
        }
    }

    // ------------------------------------------------------------------
    // Player: spawn
    // ------------------------------------------------------------------

    @Test
    void playerSpawnsAtEyeHeightWithFullHealth() {
        Player p = new Player();
        assertEquals(0.0f, p.x, EPS);
        assertEquals(Player.EYE_HEIGHT, p.y, EPS);
        assertEquals(1.7f, p.y, EPS);
        assertEquals(0.0f, p.z, EPS);
        assertEquals(Player.MAX_HEALTH, p.health);
        assertEquals(100, p.getHealth());
        assertTrue(p.isAlive());
        assertTrue(p.grounded);
        assertTrue(p.isGrounded());
        assertEquals(0.0f, p.velY, EPS);
    }

    @Test
    void playerCustomSpawnKeepsEyeHeightAndHealth() {
        Player p = new Player(2.0f, -3.0f);
        assertEquals(2.0f, p.x, EPS);
        assertEquals(-3.0f, p.z, EPS);
        assertEquals(Player.EYE_HEIGHT, p.y, EPS);
        assertEquals(Player.MAX_HEALTH, p.getHealth());
        assertTrue(p.grounded);
    }

    // ------------------------------------------------------------------
    // Player: WASD direction from yaw (yaw 0 faces -Z; right is +X)
    // ------------------------------------------------------------------

    @Test
    void wMovesForwardMinusZAtYawZero() {
        Player p = new Player();
        step(p, FRAME_DT, true, false, false, false, false, false);
        assertEquals(0.0f, p.velX, EPS);
        assertEquals(-Player.WALK_SPEED, p.velZ, EPS);
        assertTrue(p.z < 0.0f, "W at yaw 0 should move toward -Z, z=" + p.z);
    }

    @Test
    void sMovesBackwardPlusZAtYawZero() {
        Player p = new Player();
        step(p, FRAME_DT, false, true, false, false, false, false);
        assertEquals(0.0f, p.velX, EPS);
        assertEquals(Player.WALK_SPEED, p.velZ, EPS);
        assertTrue(p.z > 0.0f, "S at yaw 0 should move toward +Z, z=" + p.z);
    }

    @Test
    void dMovesRightPlusXAtYawZero() {
        Player p = new Player();
        step(p, FRAME_DT, false, false, false, true, false, false);
        assertEquals(Player.WALK_SPEED, p.velX, EPS);
        assertEquals(0.0f, p.velZ, EPS);
        assertTrue(p.x > 0.0f, "D at yaw 0 should move toward +X, x=" + p.x);
    }

    @Test
    void aMovesLeftMinusXAtYawZero() {
        Player p = new Player();
        step(p, FRAME_DT, false, false, true, false, false, false);
        assertEquals(-Player.WALK_SPEED, p.velX, EPS);
        assertEquals(0.0f, p.velZ, EPS);
        assertTrue(p.x < 0.0f, "A at yaw 0 should move toward -X, x=" + p.x);
    }

    @Test
    void wDirectionRotatesWithYaw() {
        // yaw = +90 degrees: forward (-sin, -cos) = (-1, 0).
        Player p = new Player();
        p.yaw = (float) (Math.PI / 2.0);
        step(p, FRAME_DT, true, false, false, false, false, false);
        assertEquals(-Player.WALK_SPEED, p.velX, 1e-3f);
        assertEquals(0.0f, p.velZ, 1e-3f);
        assertTrue(p.x < 0.0f, "W at yaw PI/2 should move toward -X, x=" + p.x);
    }

    // ------------------------------------------------------------------
    // Player: jump only when grounded
    // ------------------------------------------------------------------

    @Test
    void jumpOnlyWhenGrounded() {
        Player p = new Player();
        assertTrue(p.grounded);

        // No jump held: stays grounded at eye height.
        stepNoKeys(p, FRAME_DT);
        assertTrue(p.grounded);
        assertEquals(Player.EYE_HEIGHT, p.y, EPS);
        assertEquals(0.0f, p.velY, EPS);

        // Jump from the ground: leaves the ground, rising.
        step(p, FRAME_DT, false, false, false, false, true, false);
        assertFalse(p.grounded);
        assertTrue(p.y > Player.EYE_HEIGHT, "jump should raise the eye above EYE_HEIGHT");
        assertEquals(Player.JUMP_VELOCITY - Player.GRAVITY * FRAME_DT, p.velY, EPS);

        // Jump held while airborne: must NOT reset velY to JUMP_VELOCITY;
        // gravity alone applies.
        float velYBefore = p.velY;
        step(p, FRAME_DT, false, false, false, false, true, false);
        assertFalse(p.grounded);
        assertEquals(velYBefore - Player.GRAVITY * FRAME_DT, p.velY, EPS);

        // Let it land, then jumping works again.
        for (int i = 0; i < 200 && !p.grounded; i++) {
            stepNoKeys(p, FRAME_DT);
        }
        assertTrue(p.grounded);
        assertEquals(Player.EYE_HEIGHT, p.y, EPS);
        assertEquals(0.0f, p.velY, EPS);

        step(p, FRAME_DT, false, false, false, false, true, false);
        assertFalse(p.grounded);
        assertTrue(p.y > Player.EYE_HEIGHT);
    }

    // ------------------------------------------------------------------
    // Player: arena clamp
    // ------------------------------------------------------------------

    @Test
    void movementIsClampedInsideArena() {
        float maxCoord = Player.ARENA_HALF - Player.PLAYER_RADIUS;
        float minCoord = -Player.ARENA_HALF + Player.PLAYER_RADIUS;

        Player east = new Player();
        for (int i = 0; i < 200; i++) {
            step(east, 0.1f, false, false, false, true, false, false);
        }
        assertEquals(maxCoord, east.x, EPS);
        assertTrue(east.x <= maxCoord + EPS);

        Player north = new Player();
        for (int i = 0; i < 200; i++) {
            step(north, 0.1f, true, false, false, false, false, false);
        }
        assertEquals(minCoord, north.z, EPS);
        assertTrue(north.z >= minCoord - EPS);
    }

    // ------------------------------------------------------------------
    // Bots: wave spawn counts
    // ------------------------------------------------------------------

    @Test
    void waveSpawnCountsGrowByTwo() {
        assertEquals(0, Bots.countForWave(0));
        assertEquals(3, Bots.countForWave(1));
        assertEquals(5, Bots.countForWave(2));
        assertEquals(7, Bots.countForWave(3));

        Bots bots = new Bots(42L);
        assertEquals(0, bots.waveNumber());
        assertEquals(0, bots.aliveCount());

        assertEquals(1, bots.spawnNextWave(0.0f, 0.875f, 0.0f));
        assertEquals(1, bots.waveNumber());
        assertEquals(Bots.countForWave(1), bots.aliveCount());
        assertEquals(3, bots.aliveCount());

        killAll(bots);
        assertEquals(0, bots.aliveCount());
        assertTrue(bots.isWaveComplete());

        // spawnNextWave prunes the corpses, then spawns the next wave.
        assertEquals(2, bots.spawnNextWave(0.0f, 0.875f, 0.0f));
        assertEquals(2, bots.waveNumber());
        assertEquals(Bots.countForWave(2), bots.aliveCount());
        assertEquals(5, bots.aliveCount());
        assertEquals(5, bots.size());

        killAll(bots);
        assertEquals(3, bots.spawnNextWave(0.0f, 0.875f, 0.0f));
        assertEquals(7, bots.aliveCount());
    }

    @Test
    void updateAutoSpawnsFirstWaveWhenNoneAlive() {
        Bots bots = new Bots(7L);
        assertEquals(0, bots.aliveCount());
        bots.update(FRAME_DT, new float[] {0.0f, 0.875f, 0.0f});
        assertEquals(1, bots.waveNumber());
        assertEquals(3, bots.aliveCount());
    }

    // ------------------------------------------------------------------
    // Bots: player hitscan (tryShoot)
    // ------------------------------------------------------------------

    @Test
    void tryShootHitsBotInFrontAndDealsDamage() {
        Bots bots = new Bots(42L);
        bots.spawnNextWave(0.0f, 0.875f, 0.0f);
        Bots.Bot target = bots.bots().get(0);
        parkOthers(bots, target);

        // Bot directly in front (-Z) of the player eye at (0, 1.7, 0).
        target.x = 0.0f;
        target.y = 0.875f;
        target.z = -5.0f;
        float healthBefore = target.health;

        Bots.ShotResult result = bots.tryShoot(
                new float[] {0.0f, 1.7f, 0.0f},
                new float[] {0.0f, 0.0f, -1.0f});

        assertTrue(result.isHit());
        assertSame(target, result.bot);
        assertSame(target, result.hitBot());
        assertTrue(result.damage > 0.0f, "hit in front should deal damage > 0");
        assertEquals(Bots.PLAYER_SHOT_DAMAGE, result.damage, EPS);
        assertEquals(healthBefore - Bots.PLAYER_SHOT_DAMAGE, target.health, EPS);
        assertFalse(result.killed);
        // Near face of the AABB is at z = -5 + HALF_WIDTH -> distance 4.65.
        assertEquals(5.0f - Bots.HALF_WIDTH, result.distance, 1e-3f);
    }

    @Test
    void tryShootMissesBotBehindPlayer() {
        Bots bots = new Bots(42L);
        bots.spawnNextWave(0.0f, 0.875f, 0.0f);
        Bots.Bot target = bots.bots().get(0);
        parkOthers(bots, target);

        // Bot behind the player (+Z) while aiming -Z (in front).
        target.x = 0.0f;
        target.y = 0.875f;
        target.z = 5.0f;
        float healthBefore = target.health;

        Bots.ShotResult result = bots.tryShoot(
                new float[] {0.0f, 1.7f, 0.0f},
                new float[] {0.0f, 0.0f, -1.0f});

        assertFalse(result.isHit());
        assertNull(result.bot);
        assertEquals(0.0f, result.damage, EPS);
        assertEquals(healthBefore, target.health, EPS);
        assertEquals(Bots.PLAYER_SHOT_RANGE, result.distance, EPS);
    }

    // ------------------------------------------------------------------
    // Bots: bot fire -> PlayerDamageCallback reduces Player health
    // ------------------------------------------------------------------

    @Test
    void botDamageCallbackReducesPlayerHealthViaUpdateNearPlayer() {
        Player player = new Player();
        assertEquals(Player.MAX_HEALTH, player.getHealth());

        Bots bots = new Bots(12345L);
        bots.spawnNextWave(player.x, 0.875f, player.z);
        Bots.Bot shooter = bots.bots().get(0);
        parkOthers(bots, shooter);

        // Shooter 3 m in front of the player centre, inside stop distance
        // (so it does not move) and well inside BOT_RANGE. At 3 m the 4-degree
        // spread cone cannot miss the player AABB, so the first shot hits.
        shooter.x = player.x;
        shooter.y = 0.875f;
        shooter.z = player.z - 3.0f;
        shooter.fireCooldown = 0.0f;
        shooter.inRange = false;

        // Bots want the player AABB centre, Player reports the eye.
        float[] playerCentre = {player.x, player.y - 0.83f, player.z};

        int[] calls = {0};
        float[] totalDamage = {0.0f};
        float[] lastDistance = {0.0f};
        Bots.Bot[] lastSource = {null};
        Bots.PlayerDamageCallback callback = (damage, source, distance) -> {
            calls[0]++;
            totalDamage[0] += damage;
            lastDistance[0] = distance;
            lastSource[0] = source;
            player.damage((int) damage);
        };

        // Reaction delay is 0.35 s, then bots fire roughly every 0.9 s;
        // 200 x 0.05 s = 10 s of simulation is ample for the first hit.
        for (int i = 0; i < 200 && calls[0] == 0; i++) {
            bots.update(0.05f, playerCentre, callback);
        }

        assertTrue(calls[0] > 0, "nearby bot should shoot the player via update()");
        assertEquals(Bots.BOT_DAMAGE, totalDamage[0], EPS);
        assertSame(shooter, lastSource[0]);
        // Close-in behavior (player within 4m): the bot advances toward the
        // 1.0m stop during its reaction delay, so the first gun hit lands
        // well under the 3.0m start distance but above melee range.
        assertTrue(lastDistance[0] > Bots.BOT_MELEE_RANGE && lastDistance[0] < 3.0f,
                "expected close-in gun hit between melee range and 3m, got " + lastDistance[0]);
        // The callback's damage actually reduced the player's health.
        assertEquals(Player.MAX_HEALTH - (int) Bots.BOT_DAMAGE, player.getHealth());
        assertTrue(player.getHealth() < Player.MAX_HEALTH);
        // Polling channel accumulates the same damage.
        assertEquals(Bots.BOT_DAMAGE, bots.getPlayerDamageTaken(), EPS);
    }
}
