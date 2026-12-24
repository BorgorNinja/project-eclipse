package eclipse;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Survival-arena bots: wave spawner, chase movement and hitscan fire.
 * Pure logic, no GL/LWJGL — Main/Renderer call this once per frame and read
 * the public {@link Bot} fields to draw.
 *
 * <p><b>Semantics ported from JS</b> ({@code js/combat.js} bot fire/hitscan and
 * {@code js/network.js} BotBrain movement):
 * <ul>
 *   <li>Bot fire interval 0.9 s &plusmn;40% jitter, 0.35 s reaction when the
 *       player first comes in range, 4&deg; aim-error cone, bot damage 10,
 *       player pistol damage 25 (combat.js TUNING/WEAPONS).</li>
 *   <li>JS body was 2&times;5&times;1 studs with a 0.6-stud capsule and
 *       eye 1.8 studs above centre. {@code Player.java} already scaled studs
 *       &rarr; metres by 0.35 (walk 16 &rarr; 5.6 m/s, arena 60&times;60 m), so
 *       the distances/sizes below are the JS numbers &times;0.35: height
 *       1.75 m, bot range 14 m, pistol range 22.4 m. Damage/health are
 *       unitless and carried over unchanged (100 hp).</li>
 * </ul>
 *
 * <p><b>Position convention (important for the integrator):</b> like JS
 * {@code state.position} (combat.js "capsuleOf"), {@link Bot#x}/{@code y}/{@code z}
 * and the {@code playerPos} argument of {@link #update} are the
 * <b>centre of the body AABB</b>, not the eye and not the feet. {@code Player}
 * reports the <i>eye</i>, so Main must pass
 * {@code {player.x, player.y - 0.83f, player.z}} (eye 1.7 m over the feet,
 * centre 0.875 m over the feet). {@link Bot#feetY()} / {@link Bot#eyeY()} give
 * the derived points for rendering.
 *
 * <p><b>Wave flow:</b> {@link #update} auto-spawns the next wave (removing the
 * previous wave's corpses) whenever no bot is alive, on a ring around the
 * player. Call {@link #spawnNextWave} manually instead if Main wants explicit
 * control — auto-spawn then simply does not fire while bots live. Bots move
 * in the XZ plane only (flat-arena slice: a bot's {@code y} never changes),
 * stop at {@link #DEFAULT_STOP_DISTANCE} (8 m gunfight distance) from the
 * player — or, once the player is within
 * {@link #CLOSE_IN_TRIGGER_DISTANCE} (4 m), close in to
 * {@link #CLOSE_IN_STOP_DISTANCE} (~1 m) so they reach point blank —
 * separate from each other so they do not stack (separation still applies
 * on the close-in ring), and shoot hitscan when within
 * {@link #BOT_RANGE}. Line of sight is approximated by that distance check
 * only (no world geometry in this slice), per the subtask spec.
 *
 * <p><b>Melee &amp; animation state (rendering wiring):</b> bare fists are the
 * default weapon at POINT-BLANK range only: a bot within
 * {@link #BOT_MELEE_RANGE} (1.15 m, centre-to-centre) of the player swings
 * instead of shooting and deals {@link #BOT_MELEE_DAMAGE} through the same
 * {@link PlayerDamageCallback}; the player's LMB fist is
 * {@link #tryMelee(float[], float[])} ({@link #PLAYER_MELEE_DAMAGE}) at the
 * separate, unchanged {@link #PLAYER_MELEE_RANGE} (2.2 m ray-to-AABB
 * surface). Bots otherwise keep the stop-distance behaviour above: they
 * shoot on the approach above 1.15 m (including a 3 m encounter), and the
 * 4 m close-in (above) is what carries them the rest of the way to fist
 * range — they no longer hold at 8 m waiting for the player to rush.
 * Every {@link Bot} also carries plain animation fields ({@code animState},
 * {@code animTime}, {@code actualSpeed}, melee/reload/gunfire/hit timers,
 * corpse {@code deathTime}) advanced in {@link #update} from real movement
 * and combat events, so Main/AnimationPlayer can pose one Skeleton per bot
 * without re-deriving anything: death &gt; melee (recent swing) &gt; reload
 * (between volleys) &gt; gunfire (recent shot) &gt; hit (recent damage) &gt;
 * crouch &gt; jump &gt; run (moving, actualSpeed &gt;= 1.0 m/s) / walk
 * (settling, &lt; 1.0 m/s) / idle by actual speed. Dead bots linger as
 * corpses for {@link #CORPSE_LINGER_SECONDS} (death clip + sink in Main)
 * before removal / next-wave auto-spawn.
 *
 * <p>Not thread-safe: game-thread only.
 */
public final class Bots {

    // ---- Tunables (JS values, distances scaled studs->metres by 0.35) ----

    /** AABB half-extent (x/z) of a body in metres; matches Player.PLAYER_RADIUS. */
    public static final float HALF_WIDTH = 0.35f;

    /** Body height in metres (JS 5 studs x 0.35). */
    public static final float BOT_HEIGHT = 1.75f;

    /** Bot eye/muzzle height above the AABB centre (JS 1.8 studs x 0.35 = 0.63). */
    public static final float EYE_OFFSET = 0.63f;

    /** Bot shooting range in metres (JS 40 studs x 0.35). */
    public static final float BOT_RANGE = 14.0f;

    /** Damage one bot hit deals to the player (JS WEAPONS.bot). */
    public static final float BOT_DAMAGE = 10.0f;

    /** Seconds between bot shots (JS TUNING.botFireInterval), &plusmn; jitter. */
    public static final float BOT_FIRE_INTERVAL = 0.9f;

    /** &plusmn; fraction randomised into each bot fire interval (JS 0.4). */
    public static final float BOT_FIRE_JITTER = 0.4f;

    /** Delay before a bot's first shot at a newly in-range player (JS 0.35). */
    public static final float BOT_REACTION = 0.35f;

    /** Half-angle of the bot aim-error cone, degrees (JS 4). */
    public static final float BOT_SPREAD_DEG = 4.0f;

    /** Damage dealt by one successful {@code tryShoot} (JS WEAPONS.pistol). */
    public static final float PLAYER_SHOT_DAMAGE = 25.0f;

    /** Max distance of {@code tryShoot} in metres (JS 64 studs x 0.35). */
    public static final float PLAYER_SHOT_RANGE = 22.4f;

    /** Player bare-fist reach in metres (ray origin to bot AABB surface,
     *  {@link #tryMelee}). Deliberately separate from {@link #BOT_MELEE_RANGE}:
     *  the player ray measures to the surface, bot punches measure
     *  centre-to-centre, so equal numbers would not mean equal reach. */
    public static final float PLAYER_MELEE_RANGE = 2.2f;

    /** Legacy alias for {@link #PLAYER_MELEE_RANGE} (the pre-split shared
     *  constant; Main's javadoc references it). Bot offense uses
     *  {@link #BOT_MELEE_RANGE}, not this. */
    public static final float MELEE_RANGE = PLAYER_MELEE_RANGE;

    /** Bot bare-fist trigger range in metres, centre-to-centre: POINT BLANK
     *  only (1.15 m; AABB surfaces are then 0.45 m apart, half-extents
     *  0.35 + 0.35). Bots shoot at any distance above this, even inside
     *  {@link #PLAYER_MELEE_RANGE} (e.g. a bot 3 m away still gunfires). */
    public static final float BOT_MELEE_RANGE = 1.15f;

    /** Seconds from punch start to fist impact (measured Punch_A hand-forward peak ~0.50 s). */
    public static final float MELEE_IMPACT_DELAY = 0.50f;

    /** Reach re-checked at the impact moment (lets the target step out of point blank). */
    public static final float MELEE_IMPACT_RANGE = 1.35f;

    /** Damage of one landed player punch (above pistol {@link #PLAYER_SHOT_DAMAGE}:
     *  point-blank risk is rewarded; 4 punches kill a wave-1 bot). */
    public static final float PLAYER_MELEE_DAMAGE = 30.0f;

    /** Damage of one landed bot punch (above {@link #BOT_DAMAGE} per shot, but
     *  only at fist range and on a slower cooldown). */
    public static final float BOT_MELEE_DAMAGE = 15.0f;

    /** Seconds between bot punches while in melee range. Gameplay cadence,
     *  deliberately separate from {@link #MELEE_ANIM_TIME}: lengthening the
     *  anim hold does not change punch rate, damage or range. */
    public static final float BOT_MELEE_COOLDOWN = 0.8f;

    /** How long the melee swing pose is held after a punch starts.
     *  The authored Unarmed_Melee_Attack_Punch_A clip is 1.467 s and
     *  Main samples it non-looping at {@code animTime} (= meleeAnimTimer).
     *  The old 0.55 s hold cut the clip around impact (~0.50 s, see
     *  {@link #PUNCH_IMPACT_FRACTION}) and its followthrough; 0.95 s lets
     *  impact + followthrough show while still ending before the clip's
     *  final ~0.52 s of recovery.
     *  Tradeoff: the hold now exceeds {@link #BOT_MELEE_COOLDOWN}
     *  (0.8 s), but cadence is unchanged because the cooldown is a
     *  separate constant -- in continuous melee range the next punch
     *  at 0.8 s resets meleeAnimTimer/animTime to 0 and restarts the
     *  clip exactly (as before), so the 0.80-0.95 s tail only plays
     *  when the bot leaves melee range / stops punching. */
    public static final float MELEE_ANIM_TIME = 0.95f;

    /** Fist-impact point in the authored punch clip, as a fraction of
     *  the Unarmed_Melee_Attack_Punch_A clip duration (1.467 s):
     *  impact at ~0.500 s clip-local (0.34 x 1.467, measured max hand.r
     *  forward extension), i.e. ~0.50 s after punch start / ~53% through
     *  the {@link #MELEE_ANIM_TIME} window, leaving ~0.45 s of
     *  followthrough visible in-window. Main/Audio sync anchor: fire
     *  the hit sound when animTime/meleeAnimTimer crosses this fraction
     *  (x clip duration when the clip is in hand, else the ~0.50 s
     *  absolute offset). */
    public static final float PUNCH_IMPACT_FRACTION = 0.34f;

    /** How long the gunfire pose is held after a shot (recoil window;
     *  the next shot ~0.9 s later re-triggers it via gunAnimTimer).
     *  The authored 1H_Ranged_Shoot clip is 1.07 s, so the clip path
     *  shows its first 0.35 s (raise/fire) per shot; lengthening this
     *  past the fire interval would keep the state in gunfire almost
     *  permanently while volleying and hide crouch/locomotion. */
    public static final float GUNFIRE_ANIM_TIME = 0.35f;

    /** How long the hit-flinch pose is held after a bot takes damage.
     *  Matches AnimationPlayer's procedural hit decay (0.40 s, poseHitImpl);
     *  the old 0.25 s cut the flinch at env=(1-0.25/0.40)^2 ~= 0.14, snapping
     *  out of a still-visible pose. (Authored Hit_A runs 0.67 s; its tail is
     *  recovery toward bind, so exiting at 0.40 s truncates only recovery.) */
    public static final float HIT_ANIM_TIME = 0.40f;

    /** Actual speed (m/s) below which a bot counts as stationary (idle /
     *  crouch selection and the locomotion-clock gate). */
    public static final float LOCOMOTION_MIN_SPEED = 0.15f;

    /** Exponential-smoothing time constant (s) for {@code actualSpeed};
     *  retention exp(-dt/tau) reproduces the old per-call 0.35/0.65 blend
     *  at 60 Hz (exp(-1/60/0.016) ~= 0.35) at any step rate. */
    private static final float SPEED_SMOOTH_TAU_SECONDS = 0.016f;

    /** Shots per volley before a bot reloads (reload pose between volleys). */
    public static final int SHOTS_PER_VOLLEY = 4;

    /** Reload duration in seconds (no firing while reloading).
     *  Gameplay cadence, not an anim hold: the authored
     *  1H_Ranged_Reload clip (1.17 s) ends clamped into its end pose for
     *  the last ~0.4 s under Main's non-looping sampling, while
     *  AnimationPlayer's procedural reload cycle is 1.9 s and is cut at
     *  1.6 s (dip ~84% complete). animTime = elapsed reload either way. */
    public static final float RELOAD_TIME = 1.6f;

    /** Seconds a corpse stays in the list (death clip, then Main sinks it)
     *  before removal / next-wave auto-spawn. Authored Death_A is 0.8 s,
     *  so the clip completes and holds its end pose clamped while Main
     *  sinks the corpse over the final 0.6 s of the linger; the next
     *  wave spawns in the same update that removes the corpse. */
    public static final float CORPSE_LINGER_SECONDS = 1.6f;

    /** Bot speed on wave 1 (m/s). Deliberately below Player.WALK_SPEED (5.6)
     *  so the player can kite; JS bots use full WalkSpeed. */
    public static final float BASE_BOT_SPEED = 4.0f;

    /** Speed cap for later waves: never faster than the player's walk. */
    public static final float MAX_BOT_SPEED = 5.6f;

    /** Nominal walk speed (m/s) the settling-walk {@code animSpeedNorm}
     *  is normalised to (the wave-1 bot speed). No longer the locomotion
     *  clock denominator or the moving gait: see {@link #RUN_AUTHORED_SPEED}. */
    public static final float WALK_NOMINAL_SPEED = BASE_BOT_SPEED;

    /** Nominal run speed (m/s) run {@code animSpeedNorm} is normalised to
     *  (the bot speed cap, 5.6 m/s: {@code actualSpeed / 5.6f} for the
     *  overlay). */
    public static final float RUN_NOMINAL_SPEED = MAX_BOT_SPEED;

    /** Measured authored ground speed of Running_A (m/s, scaled to the
     *  model): the clip cycle is 0.8 s and its stance phase travels
     *  ~3.47 m/s scaled, matching bot speeds 4.0-5.6 m/s when the
     *  locomotion clock scales by {@code actualSpeed / 3.47f}
     *  (locoScale ~1.16 at 4.0 m/s, ~1.30 at 4.5 m/s). This replaces
     *  WALK_NOMINAL_SPEED (4.0) as the clock denominator: Walking_A's
     *  authored stance is only ~0.6 m/s scaled, so playing it at bot
     *  walk speeds 4.0-4.5 m/s foot-skated badly, whereas Running_A
     *  stance-matches at locoScale ~1.16-1.4 over that range. */
    public static final float RUN_AUTHORED_SPEED = 3.47f;

    /** Minimum actual speed (m/s) for the run gait: at/above 1.0 m/s a
     *  moving bot always uses STATE_RUN (Running_A, cadence scaled by
     *  the locomotion clock); below it (but at/above
     *  {@link #LOCOMOTION_MIN_SPEED}) the bot is settling and uses
     *  STATE_WALK. Replaces the former walk/run hysteresis latch
     *  (now removed): there is no latched gait any more, selection is
     *  a pure function of the current smoothed actual speed. */
    public static final float RUN_SELECT_MIN_SPEED = 1.0f;

    /** Wave-1 bot health (JS Humanoid default 100). */
    public static final float BASE_BOT_HEALTH = 100.0f;

    /** Gunfight stop distance (m, horizontal): bots farther than
     *  {@link #CLOSE_IN_TRIGGER_DISTANCE} from the player approach to here
     *  and shoot. {@code setStopDistance} overrides this default. */
    public static final float DEFAULT_STOP_DISTANCE = 8.0f;

    /** Horizontal distance (m) inside which a bot switches from the gunfight
     *  stop to close-in approach (see {@link #CLOSE_IN_STOP_DISTANCE}). */
    public static final float CLOSE_IN_TRIGGER_DISTANCE = 4.0f;

    /** Close-in stop distance (m, horizontal): ~1.0 m, just inside
     *  {@link #BOT_MELEE_RANGE} (1.15 m) so a settled close-in bot is at
     *  point blank and punches rather than shoots. Never widens a custom
     *  gunfight stop already below this (see {@link #effectiveStopDistance}). */
    public static final float CLOSE_IN_STOP_DISTANCE = 1.0f;

    /** Ring radius (m) around the player at which a wave spawns. */
    public static final float DEFAULT_SPAWN_RADIUS = 20.0f;

    /** Spawn/movement clamp half-extent; matches Player.ARENA_HALF (30). */
    public static final float DEFAULT_ARENA_HALF = 30.0f;

    /** Callback for bot hits on the player. The alternative "state" channel
     *  is {@link #getPlayerDamageTaken()}, which accumulates the same damage. */
    @FunctionalInterface
    public interface PlayerDamageCallback {
        /**
         * @param damage   damage dealt by this hit ({@link Bots#BOT_DAMAGE})
         * @param source   the bot that fired
         * @param distance centre-to-centre distance bot&rarr;player at the shot
         */
        void onPlayerDamaged(float damage, Bot source, float distance);
    }

    /** One enemy. Position is the AABB centre; renderer reads x/y/z/yaw. */
    public static final class Bot {
        /** Unique id within this Bots instance, increasing from 1. */
        public final int id;

        /** Wave number (1-based) this bot spawned in. */
        public final int wave;

        /** AABB centre position in metres. Feet are at {@code y - height/2}. */
        public float x;
        public float y;
        public float z;

        /** Current health, 0..maxHealth. Dead at 0 (see {@link #isAlive()}). */
        public float health;

        /** Health this bot spawned with. */
        public final float maxHealth;

        /** Horizontal move speed in m/s. */
        public float speed;

        /** AABB half-extent in x/z (capsule radius, metres). */
        public final float radius = HALF_WIDTH;

        /** AABB full height in metres. */
        public final float height = BOT_HEIGHT;

        /** Facing yaw, Player convention (0 faces -Z; forward is
         *  (-sin yaw, -cos yaw)); updated while chasing. Renderer may need
         *  its own model-forward offset on top of this. */
        public float yaw;

        // ---- Animation state (advanced by Bots.update; Main poses a
        // ---- per-bot Skeleton from these, see AnimationPlayer states) ----

        /** Current animation state: an {@code AnimationPlayer.STATE_*} name. */
        public String animState = AnimationPlayer.STATE_IDLE;

        /** Clip-local seconds for {@link #animState}. Locomotion samples the
         *  continuous speed-scaled gait clock (see {@code locomotionTime}),
         *  one-shot overlays (melee/gunfire/reload/hit) mirror their event
         *  timers so a re-trigger restarts the clip instead of leaving
         *  animTime counting past it, and death mirrors {@link #deathTime}. */
        public float animTime;

        /** Speed normalisation for the current state: 1 = nominal speed
         *  (run: {@code actualSpeed / RUN_NOMINAL_SPEED}, i.e.
         *  {@code actualSpeed / 5.6f}; settling walk:
         *  {@code actualSpeed / WALK_NOMINAL_SPEED}); 0 outside locomotion.
         *  Note animTime is already speed-scaled (AnimationPlayer's clip
         *  contract), so procedural consumers must not scale gait
         *  frequency by this again. */
        public float animSpeedNorm;

        /** Actual horizontal speed in m/s (smoothed displacement per update). */
        public float actualSpeed;

        /** Centre-to-centre distance to the player at the last update. */
        public float distanceToPlayer;

        /** True while this bot is in close-in mode (player within
         *  {@link Bots#CLOSE_IN_TRIGGER_DISTANCE} horizontally at the last
         *  update): advancing to / holding {@link Bots#CLOSE_IN_STOP_DISTANCE}
         *  instead of the gunfight stop. */
        public boolean closingIn;

        /** True while this bot holds position in range (crouch pose). */
        public boolean crouching;

        /** True between volleys while reloading. */
        public boolean reloading;

        /** Seconds of reload remaining (0 when not reloading). */
        public float reloadTimer;

        /** Cooldown until the next bot punch (seconds). */
        public float meleeCooldown;

        /** Seconds until a started punch lands (impact delay); <0 = no pending punch. */
        public float pendingMeleeTimer = -1.0f;

        /** Time since death (corpse linger clock); +infinity while alive/unset. */
        public float deathTime = Float.POSITIVE_INFINITY;

        /** Time since this bot last took damage; +infinity if never hit. */
        public float hitTimer = Float.POSITIVE_INFINITY;

        /** Time since this bot last fired; +infinity if it never shot. */
        public float gunAnimTimer = Float.POSITIVE_INFINITY;

        /** Time since this bot last punched; +infinity if it never punched. */
        public float meleeAnimTimer = Float.POSITIVE_INFINITY;

        /** Airborne flag for the jump pose. The flat arena never lifts bots,
         *  so this stays false (Main maps it to jump if it ever becomes true). */
        public boolean airborne;

        // Combat state, package-private: only Bots drives these.
        float fireCooldown;
        boolean inRange;
        boolean crouchPref;
        int shotsInVolley;
        float prevX;
        float prevZ;
        /** Continuous gait clock (clip-local seconds, speed-scaled):
         *  advances whenever the bot is actually moving, even under
         *  melee/gunfire/reload/hit overlays, so walk/run phase survives
         *  overlay interrupts (previously animTime reset to 0 on every
         *  overlay entry, truncating each walk segment to the gap
         *  between shots). */
        float locomotionTime;
        /** Continuous crouch clock: advances while {@link #crouching}
         *  holds, even under overlays, for the same reason. */
        float crouchTime;

        public Bot(int id, int wave, float x, float y, float z, float health, float speed) {
            this.id = id;
            this.wave = wave;
            this.x = x;
            this.y = y;
            this.z = z;
            this.maxHealth = health > 0.0f ? health : BASE_BOT_HEALTH;
            this.health = this.maxHealth;
            this.speed = speed > 0.0f ? speed : BASE_BOT_SPEED;
            this.yaw = 0.0f;
            this.fireCooldown = 0.0f;
            this.inRange = false;
            this.prevX = x;
            this.prevZ = z;
            // About a third of bots crouch when holding position in range;
            // derived from the id (no RNG draws, so spawn layouts are unchanged).
            this.crouchPref = (id % 3 == 0);
        }

        public Bot(float x, float y, float z, float health, float speed) {
            this(0, 1, x, y, z, health, speed);
        }

        public boolean isAlive() {
            return health > 0.0f;
        }

        /**
         * Applies damage (clamped so health never goes below 0).
         *
         * @return true if this hit killed the bot (it was alive, now at 0)
         */
        public boolean takeDamage(float damage) {
            if (damage <= 0.0f || !isAlive()) {
                return false;
            }
            health = Math.max(0.0f, health - damage);
            hitTimer = 0.0f;
            if (health <= 0.0f) {
                deathTime = 0.0f;
                animState = AnimationPlayer.STATE_DEATH;
                animTime = 0.0f;
                reloading = false;
                crouching = false;
            }
            return health <= 0.0f;
        }

        /** Bottom of the AABB. */
        public float feetY() {
            return y - height * 0.5f;
        }

        /** Muzzle/eye height: centre + {@link Bots#EYE_OFFSET}. */
        public float eyeY() {
            return y + EYE_OFFSET;
        }

        public float minX() { return x - radius; }
        public float maxX() { return x + radius; }
        public float minY() { return feetY(); }
        public float maxY() { return y + height * 0.5f; }
        public float minZ() { return z - radius; }
        public float maxZ() { return z + radius; }

        /** Centre-to-point distance. */
        public float distanceTo(float px, float py, float pz) {
            float dx = px - x;
            float dy = py - y;
            float dz = pz - z;
            return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        }

        public float getHealth() {
            return health;
        }

        public float getMaxHealth() {
            return maxHealth;
        }

        public float getSpeed() {
            return speed;
        }
    }

    /** Result of {@link #tryShoot} / {@link #trace}: hit bot (or null) +
     *  damage actually applied + distance along the normalised ray. */
    public static final class ShotResult {
        /** Bot hit, or null on a miss. */
        public final Bot bot;

        /** Damage applied to {@link #bot} (0 on a miss or a pure trace). */
        public final float damage;

        /** Distance from the ray origin to the hit, or to max range on a miss. */
        public final float distance;

        /** True if this shot reduced the hit bot to 0 health. */
        public final boolean killed;

        public ShotResult(Bot bot, float damage, float distance, boolean killed) {
            this.bot = bot;
            this.damage = damage;
            this.distance = distance;
            this.killed = killed;
        }

        public boolean isHit() {
            return bot != null;
        }

        public Bot hitBot() {
            return bot;
        }

        public float getDamage() {
            return damage;
        }

        public float getDistance() {
            return distance;
        }

        public boolean isKilled() {
            return killed;
        }
    }

    /** One bot firing (hit or miss), for tracers/muzzle flash/sound.
     *  Retrieved with {@link #drainShotEvents()}. */
    public static final class ShotEvent {
        public final Bot shooter;
        /** Muzzle (bot eye) position. */
        public final float fromX;
        public final float fromY;
        public final float fromZ;
        /** End point of the (spread-perturbed) shot ray. */
        public final float toX;
        public final float toY;
        public final float toZ;
        public final boolean hitPlayer;
        /** {@link Bots#BOT_DAMAGE} if hitPlayer, else 0. */
        public final float damage;
        public final float distance;

        public ShotEvent(Bot shooter,
                         float fromX, float fromY, float fromZ,
                         float toX, float toY, float toZ,
                         boolean hitPlayer, float damage, float distance) {
            this.shooter = shooter;
            this.fromX = fromX;
            this.fromY = fromY;
            this.fromZ = fromZ;
            this.toX = toX;
            this.toY = toY;
            this.toZ = toZ;
            this.hitPlayer = hitPlayer;
            this.damage = damage;
            this.distance = distance;
        }
    }

    /** One bot bare-fist swing (hit or miss), for whoosh/hit sound.
     *  Retrieved with {@link #drainMeleeEvents()}. */
    public static final class MeleeEvent {
        public final Bot attacker;
        /** Fist (attacker eye height) position. */
        public final float x;
        public final float y;
        public final float z;
        public final boolean hitPlayer;
        /** {@link Bots#BOT_MELEE_DAMAGE} if hitPlayer, else 0. */
        public final float damage;
        public final float distance;

        public MeleeEvent(Bot attacker,
                          float x, float y, float z,
                          boolean hitPlayer, float damage, float distance) {
            this.attacker = attacker;
            this.x = x;
            this.y = y;
            this.z = z;
            this.hitPlayer = hitPlayer;
            this.damage = damage;
            this.distance = distance;
        }
    }

    // ---- Wave scaling (static so Main/Hud can preview the next wave) ----

    /** Bots in wave {@code wave} (1-based): 3, 5, 7, 9, ... */
    public static int countForWave(int wave) {
        return wave < 1 ? 0 : 3 + (wave - 1) * 2;
    }

    /** Bot health in wave {@code wave}: 100, 120, 140, ... (4 pistol hits on wave 1). */
    public static float healthForWave(int wave) {
        return wave < 1 ? BASE_BOT_HEALTH : BASE_BOT_HEALTH + (wave - 1) * 20.0f;
    }

    /** Bot speed in wave {@code wave}: 4.0 m/s, +0.25/wave, capped at 5.6. */
    public static float speedForWave(int wave) {
        if (wave < 1) {
            return BASE_BOT_SPEED;
        }
        return Math.min(MAX_BOT_SPEED, BASE_BOT_SPEED + (wave - 1) * 0.25f);
    }

    // ---- State ----

    private final List<Bot> bots = new ArrayList<>();
    private final List<ShotEvent> pendingShots = new ArrayList<>();
    private final List<MeleeEvent> pendingMelee = new ArrayList<>();
    private final Random rng;
    private int waveNumber = 0;
    private int nextId = 1;
    private float spawnRadius = DEFAULT_SPAWN_RADIUS;
    private float stopDistance = DEFAULT_STOP_DISTANCE;
    private float arenaHalf = DEFAULT_ARENA_HALF;
    private float playerDamageTaken = 0.0f;

    public Bots() {
        this(new Random());
    }

    public Bots(long seed) {
        this(new Random(seed));
    }

    public Bots(Random rng) {
        this.rng = rng != null ? rng : new Random();
    }

    // ---- Spawning ----

    /**
     * Spawns the next wave on a ring of radius {@link #spawnRadius} around
     * {@code (cx, cy, cz)} (the player AABB centre), clamped inside the arena.
     * Any corpses from the previous wave are removed first.
     *
     * @return the new wave number
     */
    public int spawnNextWave(float cx, float cy, float cz) {
        removeDead();
        waveNumber++;
        int count = countForWave(waveNumber);
        float hp = healthForWave(waveNumber);
        float spd = speedForWave(waveNumber);
        float baseAngle = rng.nextFloat() * (float) (Math.PI * 2.0);
        for (int i = 0; i < count; i++) {
            float angle = baseAngle
                    + (count == 0 ? 0.0f : (float) (i * 2.0 * Math.PI / count))
                    + (rng.nextFloat() * 2.0f - 1.0f) * 0.2f;
            float r = spawnRadius * (0.85f + rng.nextFloat() * 0.3f);
            float sx = clampArena(cx + (float) Math.cos(angle) * r, HALF_WIDTH);
            float sz = clampArena(cz + (float) Math.sin(angle) * r, HALF_WIDTH);
            Bot b = new Bot(nextId++, waveNumber, sx, cy, sz, hp, spd);
            b.fireCooldown = BOT_REACTION + rng.nextFloat() * BOT_FIRE_INTERVAL * 0.5f;
            bots.add(b);
        }
        return waveNumber;
    }

    /** Array form of {@link #spawnNextWave(float, float, float)}. */
    public int spawnNextWave(float[] centre) {
        if (centre == null || centre.length < 3) {
            return waveNumber;
        }
        return spawnNextWave(centre[0], centre[1], centre[2]);
    }

    /** Removes every dead bot from the list; returns how many were removed. */
    public int removeDead() {
        int before = bots.size();
        bots.removeIf(b -> !b.isAlive());
        return before - bots.size();
    }

    /** Clears all bots/events/damage and resets the wave counter to 0
     *  (the next {@link #update} spawns wave 1 again). */
    public void reset() {
        bots.clear();
        pendingShots.clear();
        pendingMelee.clear();
        waveNumber = 0;
        nextId = 1;
        playerDamageTaken = 0.0f;
    }

    // ---- Per-frame update ----

    /**
     * Advances every bot by {@code dt} seconds: chase the player (XZ only)
     * to the gunfight {@code stopDistance} (8 m by default), face them,
     * separate from squad-mates, and fire hitscan (with spread and
     * cooldown) when within {@link #BOT_RANGE} — or, point blank only,
     * punch for {@link #BOT_MELEE_DAMAGE} when within
     * {@link #BOT_MELEE_RANGE} (1.15 m centre-to-centre). Once the player
     * is within {@link #CLOSE_IN_TRIGGER_DISTANCE} (4 m) the effective stop
     * drops to {@link #CLOSE_IN_STOP_DISTANCE} (~1 m, see
     * {@link #effectiveStopDistance}) so bots close to fist range instead
     * of holding the gunfight distance; gunfire above 1.15 m is unchanged.
     * Gunfire pauses for a {@link #RELOAD_TIME} reload
     * every {@link #SHOTS_PER_VOLLEY} shots. Movement and combat events also
     * advance each bot's animation fields (see class doc).
     * If no bot is alive at entry (and no corpse is still lingering for its
     * death pose), the next wave spawns around the player.
     *
     * @param dt          frame delta in seconds (non-positive/non-finite: no-op)
     * @param playerPos   player AABB centre {@code {x, y, z}} (see class doc;
     *                    null/short: no-op)
     * @param onPlayerDamaged called per bot hit (shot or punch), or null to
     *                    rely on {@link #getPlayerDamageTaken()} / shot and
     *                    melee events only. A throwing callback is swallowed
     *                    so it cannot stop the sim.
     */
    public void update(float dt, float[] playerPos, PlayerDamageCallback onPlayerDamaged) {
        if (!(dt > 0.0f) || !Float.isFinite(dt)) {
            return;
        }
        if (playerPos == null || playerPos.length < 3) {
            return;
        }
        float px = playerPos[0];
        float py = playerPos[1];
        float pz = playerPos[2];

        // Corpse clock: advance death timers, then drop corpses whose death
        // linger has elapsed (Main sinks them during the linger).
        for (Bot b : bots) {
            if (!b.isAlive()) {
                b.deathTime = Float.isFinite(b.deathTime) ? b.deathTime + dt : dt;
            }
        }
        bots.removeIf(b -> !b.isAlive() && b.deathTime >= CORPSE_LINGER_SECONDS);

        if (aliveCount() == 0 && !hasLingeringCorpse()) {
            spawnNextWave(px, py, pz);
        }

        for (Bot b : bots) {
            if (!b.isAlive()) {
                continue;
            }
            b.prevX = b.x;
            b.prevZ = b.z;
            b.fireCooldown -= dt;
            if (b.meleeCooldown > 0.0f) {
                b.meleeCooldown -= dt;
            }
            b.gunAnimTimer += dt;
            b.hitTimer += dt;
            b.meleeAnimTimer += dt;
            if (b.reloading) {
                b.reloadTimer -= dt;
                if (b.reloadTimer <= 0.0f) {
                    b.reloading = false;
                    b.reloadTimer = 0.0f;
                    b.shotsInVolley = 0;
                }
            }

            float dx = px - b.x;
            float dy = py - b.y;
            float dz = pz - b.z;
            float dist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            float hd = (float) Math.sqrt(dx * dx + dz * dz);
            b.distanceToPlayer = dist;

            // Dynamic stop: gunfight distance (stopDistance, 8 m default)
            // while the player is far, close-in (~1 m) once the player is
            // within CLOSE_IN_TRIGGER_DISTANCE (4 m). Separation
            // (separateBots, after this pass) still runs at close range, so
            // squad-mates converging on the ~1 m ring push each other apart
            // to >= 1.4 m pairwise instead of stacking on the player; a lone
            // bot settles at 1.0 m, inside BOT_MELEE_RANGE, and punches.
            float effectiveStop = effectiveStopDistance(hd, stopDistance);
            b.closingIn = hd <= CLOSE_IN_TRIGGER_DISTANCE;
            if (hd > 1e-6f) {
                // Player yaw convention: 0 faces -Z, forward (-sin, -cos).
                b.yaw = (float) Math.atan2(-dx, -dz);
                if (hd > effectiveStop) {
                    float step = Math.min(b.speed * dt, hd - effectiveStop);
                    b.x += dx / hd * step;
                    b.z += dz / hd * step;
                }
            }
            b.x = clampArena(b.x, b.radius);
            b.z = clampArena(b.z, b.radius);

            boolean inRange = dist > 0.01f && dist <= BOT_RANGE;
            if (inRange && !b.inRange) {
                b.fireCooldown = Math.max(b.fireCooldown, BOT_REACTION);
            }
            b.inRange = inRange;

            if (b.pendingMeleeTimer >= 0.0f) {
                b.pendingMeleeTimer -= dt;
                if (b.pendingMeleeTimer <= 0.0f) {
                    b.pendingMeleeTimer = -1.0f;
                    if (dist > 0.01f && dist <= MELEE_IMPACT_RANGE) {
                        botMelee(b, dist, onPlayerDamaged);
                    }
                }
            }
            boolean meleeRange = dist > 0.01f && dist <= BOT_MELEE_RANGE;
            if (meleeRange) {
                // Bare fists at point blank only (<= 1.15 m centre-to-centre):
                // start the swing; damage lands only at fist impact
                // (MELEE_IMPACT_DELAY) if still in point-blank reach, so a
                // punch can be dodged by stepping out and never feels ranged.
                // Above this the gunfire branch fires unchanged, even at 2-4 m.
                if (b.meleeCooldown <= 0.0f) {
                    b.meleeCooldown = BOT_MELEE_COOLDOWN;
                    b.meleeAnimTimer = 0.0f;
                    if (b.pendingMeleeTimer < 0.0f) {
                        b.pendingMeleeTimer = MELEE_IMPACT_DELAY;
                    }
                }
            } else if (inRange && !b.reloading && b.fireCooldown <= 0.0f) {
                b.fireCooldown = BOT_FIRE_INTERVAL
                        * (1.0f + (rng.nextFloat() * 2.0f - 1.0f) * BOT_FIRE_JITTER);
                botShoot(b, px, py, pz, dist, onPlayerDamaged);
                b.gunAnimTimer = 0.0f;
                if (++b.shotsInVolley >= SHOTS_PER_VOLLEY) {
                    b.reloading = true;
                    b.reloadTimer = RELOAD_TIME;
                    b.shotsInVolley = 0;
                }
            }
        }
        separateBots();
        updateAnimStates(dt);
    }

    /** True while a dead bot is still within its death-pose linger. */
    private boolean hasLingeringCorpse() {
        for (Bot b : bots) {
            if (!b.isAlive() && b.deathTime < CORPSE_LINGER_SECONDS) {
                return true;
            }
        }
        return false;
    }

    /**
     * One bot bare-fist punch at point-blank range (the centre-to-centre
     * distance is already within {@link #BOT_MELEE_RANGE}, so it connects).
     * Records a {@link MeleeEvent} and, like {@link #botShoot}, accumulates
     * damage state and invokes the callback.
     */
    private void botMelee(Bot b, float dist, PlayerDamageCallback callback) {
        pendingMelee.add(new MeleeEvent(b, b.x, b.eyeY(), b.z,
                true, BOT_MELEE_DAMAGE, dist));
        playerDamageTaken += BOT_MELEE_DAMAGE;
        if (callback != null) {
            try {
                callback.onPlayerDamaged(BOT_MELEE_DAMAGE, b, dist);
            } catch (RuntimeException ignored) {
                // A broken listener must not stop the simulation (cf. combat.js).
            }
        }
    }

    /**
     * Second pass of {@link #update}: derives {@code actualSpeed} from this
     * step's displacement (movement + separation) and picks each bot's
     * animation state. Priority: melee (recent swing) &gt; reload &gt;
     * gunfire (recent shot) &gt; hit (recent damage) &gt; crouch (holding
     * position in range) &gt; jump (airborne; never in the flat arena) &gt;
     * run/walk(settling)/idle by speed; death for corpses.
     *
     * <p>Clocks: walk/run sample the continuous {@code locomotionTime}
     * (advanced whenever the bot moves, scaled by actual speed normalised
     * to RUN_AUTHORED_SPEED -- the measured Running_A stance speed,
     * 3.47 m/s scaled on a 0.8 s cycle -- so the rate is continuous
     * across the walk/run boundary and gait phase survives overlay
     * interrupts);
     * melee/gunfire/hit sample their event timers and reload samples its
     * elapsed time, so re-triggers restart one-shot clips; crouch samples
     * its continuous clock; idle/jump keep time-in-state; death mirrors
     * {@code deathTime} so the corpse-linger clock and the death clip
     * cannot drift apart.
     */
    private void updateAnimStates(float dt) {
        // Frame-rate independent smoothing: retention exp(-dt/tau) equals
        // the old per-call 0.35 at 60 Hz but converges in wall-clock time
        // at any step rate (the old blend was per-call, so actualSpeed --
        // and with it walk/run/idle selection -- depended on step rate).
        float retain = (float) Math.exp(-dt / SPEED_SMOOTH_TAU_SECONDS);
        for (Bot b : bots) {
            if (!b.isAlive()) {
                // Always pose death: takeDamage sets it, but a bot zeroed
                // by directly setting health never went through there and
                // previously kept its last (frozen) state for the whole
                // linger. Sync to deathTime (advanced in update) so the
                // death clip and the corpse removal at
                // CORPSE_LINGER_SECONDS stay in step; update() spawns the
                // next wave only once no corpse is lingering, so this
                // clock cannot be cut short by a wave spawn.
                b.animState = AnimationPlayer.STATE_DEATH;
                b.animTime = Float.isFinite(b.deathTime)
                        ? Math.max(0.0f, b.deathTime) : 0.0f;
                b.animSpeedNorm = 0.0f;
                b.reloading = false;
                b.crouching = false;
                b.closingIn = false;
                continue;
            }
            float dx = b.x - b.prevX;
            float dz = b.z - b.prevZ;
            float instant = dt > 0.0f ? (float) Math.sqrt(dx * dx + dz * dz) / dt : 0.0f;
            // Separation shoves (and teleports) are not gait: cap the
            // measured speed near the bot's own move speed so a one-frame
            // push cannot spike the gait state or the locomotion clock.
            // Legitimate chase displacement is exactly b.speed.
            float instantCap = b.speed * 1.25f + 0.25f;
            if (instant > instantCap) {
                instant = instantCap;
            }
            b.actualSpeed = b.actualSpeed * retain + instant * (1.0f - retain);
            if (b.actualSpeed < 1e-4f) {
                b.actualSpeed = 0.0f;
            }

            // Continuous gait clock, speed-scaled and continuous in
            // actualSpeed across the walk/run boundary: locoScale always
            // divides by RUN_AUTHORED_SPEED (3.47 m/s, the measured
            // Running_A stance speed on its 0.8 s cycle; never the
            // per-state speedNorm below, which is reporting-only), and
            // this runs before overlay selection so
            // melee/gunfire/reload/hit do not reset or freeze it --
            // walk/run phase resumes from locomotionTime after a
            // gunfire overlay ends. (Previously the clock advanced by
            // the per-state speedNorm -- rate dropped crossing
            // 4.4 m/s -- and reset on overlay entry; and dividing by
            // WALK_NOMINAL_SPEED 4.0 played Walking_A, whose authored
            // stance is only ~0.6 m/s scaled, at bot speeds
            // 4.0-4.5 m/s, foot-skating roughly 7x. Running_A stance
            // 3.47 m/s scaled matches at locoScale = actual/3.47,
            // ~1.16 at 4.0 m/s to ~1.4 at ~4.9 m/s, clamped 0.4..2.0.)
            float locoScale = Math.max(0.4f, Math.min(2.0f,
                    b.actualSpeed / RUN_AUTHORED_SPEED));
            if (b.actualSpeed >= LOCOMOTION_MIN_SPEED) {
                b.locomotionTime += dt * locoScale;
            }

            // Crouch: a third of bots (id % 3 == 0) hold a crouching pose
            // when stationary in shooting range. This does trigger: bots
            // stop at the gunfight DEFAULT_STOP_DISTANCE (8 m) < BOT_RANGE
            // (14 m) (or settle at the ~1 m close-in stop, where the melee
            // overlay outranks crouch while punching), and
            // the smoothed speed falls below LOCOMOTION_MIN_SPEED within
            // a few frames of stopping. It is masked while a higher-
            // priority overlay (melee/reload/gunfire/hit) is showing --
            // e.g. a crouching shooter alternates gunfire/reload with
            // crouch in the inter-shot gaps -- but crouchTime keeps
            // advancing underneath so the pose does not restart frozen
            // at phase 0 on every re-entry.
            b.crouching = b.crouchPref && b.inRange
                    && b.actualSpeed < LOCOMOTION_MIN_SPEED;
            if (b.crouching) {
                b.crouchTime += dt;
            }

            String prevState = b.animState;
            String next;
            float speedNorm = 0.0f;
            if (b.meleeAnimTimer < MELEE_ANIM_TIME) {
                next = AnimationPlayer.STATE_MELEE;
            } else if (b.reloading) {
                next = AnimationPlayer.STATE_RELOAD;
            } else if (b.gunAnimTimer < GUNFIRE_ANIM_TIME) {
                next = AnimationPlayer.STATE_GUNFIRE;
            } else if (b.hitTimer < HIT_ANIM_TIME) {
                next = AnimationPlayer.STATE_HIT;
            } else if (b.crouching) {
                next = AnimationPlayer.STATE_CROUCH;
            } else if (b.airborne) {
                next = AnimationPlayer.STATE_JUMP;
            } else if (b.actualSpeed < LOCOMOTION_MIN_SPEED) {
                next = AnimationPlayer.STATE_IDLE;
            } else if (b.actualSpeed >= RUN_SELECT_MIN_SPEED) {
                // Moving (>= 1.0 m/s): always Running_A at every bot
                // move speed (4.0-5.6 m/s wave speeds included); its
                // cadence scales via the locomotion clock above
                // (actual/3.47), so there is no walk gait to foot-skate
                // and no hysteresis latch to flip. Overlay norm is
                // actual/5.6 (RUN_NOMINAL_SPEED).
                next = AnimationPlayer.STATE_RUN;
                speedNorm = b.actualSpeed / RUN_NOMINAL_SPEED;
            } else {
                // Settling only (LOCOMOTION_MIN_SPEED <= actual < 1.0):
                // slowing to a stop still reads as Walking_A briefly.
                next = AnimationPlayer.STATE_WALK;
                speedNorm = b.actualSpeed / WALK_NOMINAL_SPEED;
            }
            b.animSpeedNorm = speedNorm;
            b.animState = next;

            if (AnimationPlayer.STATE_MELEE.equals(next)) {
                b.animTime = Math.max(0.0f, b.meleeAnimTimer);
            } else if (AnimationPlayer.STATE_RELOAD.equals(next)) {
                b.animTime = Math.max(0.0f, RELOAD_TIME - b.reloadTimer);
            } else if (AnimationPlayer.STATE_GUNFIRE.equals(next)) {
                b.animTime = Math.max(0.0f, b.gunAnimTimer);
            } else if (AnimationPlayer.STATE_HIT.equals(next)) {
                b.animTime = Math.max(0.0f, b.hitTimer);
            } else if (AnimationPlayer.STATE_CROUCH.equals(next)) {
                b.animTime = b.crouchTime;
            } else if (AnimationPlayer.STATE_WALK.equals(next)
                    || AnimationPlayer.STATE_RUN.equals(next)) {
                b.animTime = b.locomotionTime;
            } else if (!next.equals(prevState)) {
                b.animTime = 0.0f;
            } else {
                b.animTime += dt;
            }
        }
    }

    /** Convenience overload: no damage callback. */
    public void update(float dt, float[] playerPos) {
        update(dt, playerPos, null);
    }

    /** Primitive-coordinate form of {@link #update(float, float[], PlayerDamageCallback)}. */
    public void update(float dt, float px, float py, float pz, PlayerDamageCallback onPlayerDamaged) {
        update(dt, new float[] {px, py, pz}, onPlayerDamaged);
    }

    /** Nudges overlapping bot pairs apart (XZ) so a wave never stacks on one spot. */
    private void separateBots() {
        for (int i = 0; i < bots.size(); i++) {
            Bot a = bots.get(i);
            if (!a.isAlive()) {
                continue;
            }
            for (int j = i + 1; j < bots.size(); j++) {
                Bot b = bots.get(j);
                if (!b.isAlive()) {
                    continue;
                }
                float dx = b.x - a.x;
                float dz = b.z - a.z;
                float minDist = (a.radius + b.radius) * 2.0f;
                float d2 = dx * dx + dz * dz;
                if (d2 >= minDist * minDist || d2 < 1e-12f) {
                    continue;
                }
                float d = (float) Math.sqrt(d2);
                float push = (minDist - d) * 0.5f / d;
                a.x -= dx * push;
                a.z -= dz * push;
                b.x += dx * push;
                b.z += dz * push;
                a.x = clampArena(a.x, a.radius);
                a.z = clampArena(a.z, a.radius);
                b.x = clampArena(b.x, b.radius);
                b.z = clampArena(b.z, b.radius);
            }
        }
    }

    /**
     * One bot shot at the player centre with the JS 4&deg; cone error
     * (combat.js _botShoot), tested as a ray against the player AABB
     * (same size as a bot's). Records a {@link ShotEvent} either way and,
     * on a hit, accumulates damage state and invokes the callback.
     */
    private void botShoot(Bot b, float px, float py, float pz, float dist,
                            PlayerDamageCallback callback) {
        float ox = b.x;
        float oy = b.eyeY();
        float oz = b.z;
        float dx = px - ox;
        float dy = py - oy;
        float dz = pz - oz;
        float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1e-9f) {
            return;
        }
        dx /= len;
        dy /= len;
        dz /= len;

        // Orthonormal basis around the aim direction (mirrors combat.js).
        float upX = Math.abs(dy) > 0.99f ? 1.0f : 0.0f;
        float upY = Math.abs(dy) > 0.99f ? 0.0f : 1.0f;
        float upZ = 0.0f;
        float rx = dy * upZ - dz * upY;
        float ry = dz * upX - dx * upZ;
        float rz = dx * upY - dy * upX;
        float rLen = (float) Math.sqrt(rx * rx + ry * ry + rz * rz);
        if (rLen < 1e-9f) {
            return;
        }
        rx /= rLen;
        ry /= rLen;
        rz /= rLen;
        // u = r x d
        float ux = ry * dz - rz * dy;
        float uy = rz * dx - rx * dz;
        float uz = rx * dy - ry * dx;

        float s = (float) Math.tan(Math.toRadians(BOT_SPREAD_DEG));
        float a = (rng.nextFloat() * 2.0f - 1.0f) * s;
        float c = (rng.nextFloat() * 2.0f - 1.0f) * s;
        float sx = dx + rx * a + ux * c;
        float sy = dy + ry * a + uy * c;
        float sz = dz + rz * a + uz * c;
        float sLen = (float) Math.sqrt(sx * sx + sy * sy + sz * sz);
        if (sLen < 1e-9f) {
            return;
        }
        sx /= sLen;
        sy /= sLen;
        sz /= sLen;

        float halfH = BOT_HEIGHT * 0.5f;
        float t = rayAabb(ox, oy, oz, sx, sy, sz,
                px - HALF_WIDTH, py - halfH, pz - HALF_WIDTH,
                px + HALF_WIDTH, py + halfH, pz + HALF_WIDTH);
        boolean hit = t <= BOT_RANGE;
        float endT = hit ? t : dist;
        pendingShots.add(new ShotEvent(b, ox, oy, oz,
                ox + sx * endT, oy + sy * endT, oz + sz * endT,
                hit, hit ? BOT_DAMAGE : 0.0f, endT));

        if (hit) {
            playerDamageTaken += BOT_DAMAGE;
            if (callback != null) {
                try {
                    callback.onPlayerDamaged(BOT_DAMAGE, b, dist);
                } catch (RuntimeException ignored) {
                    // A broken listener must not stop the simulation (cf. combat.js).
                }
            }
        }
    }

    // ---- Player shooting ----

    /**
     * Player hitscan: nearest living bot whose AABB the ray crosses within
     * {@link #PLAYER_SHOT_RANGE}; applies {@link #PLAYER_SHOT_DAMAGE} to it.
     * Direction need not be normalised. Invalid input is a clean miss.
     */
    public ShotResult tryShoot(float[] origin, float[] dir) {
        return tryShoot(origin, dir, PLAYER_SHOT_RANGE, PLAYER_SHOT_DAMAGE);
    }

    /** Primitive-coordinate form of {@link #tryShoot(float[], float[])}. */
    public ShotResult tryShoot(float ox, float oy, float oz, float dx, float dy, float dz) {
        return tryShoot(new float[] {ox, oy, oz}, new float[] {dx, dy, dz},
                PLAYER_SHOT_RANGE, PLAYER_SHOT_DAMAGE);
    }

    /**
     * Player bare-fist melee (the default weapon): the same ray-vs-AABB
     * trace as {@link #tryShoot} but capped at {@link #PLAYER_MELEE_RANGE}
     * (2.2 m ray-to-AABB-surface; unchanged by the bot point-blank split —
     * bot punches use the tighter centre-to-centre {@link #BOT_MELEE_RANGE})
     * and dealing {@link #PLAYER_MELEE_DAMAGE}.
     * Direction need not be normalised. Invalid input is a clean miss.
     */
    public ShotResult tryMelee(float[] origin, float[] dir) {
        return tryShoot(origin, dir, PLAYER_MELEE_RANGE, PLAYER_MELEE_DAMAGE);
    }

    /** Primitive-coordinate form of {@link #tryMelee(float[], float[])}. */
    public ShotResult tryMelee(float ox, float oy, float oz, float dx, float dy, float dz) {
        return tryMelee(new float[] {ox, oy, oz}, new float[] {dx, dy, dz});
    }

    /** Full form of {@link #tryShoot(float[], float[])}. */
    public ShotResult tryShoot(float[] origin, float[] dir, float range, float damage) {
        ShotResult hit = trace(origin, dir, range);
        if (hit.bot == null) {
            return hit;
        }
        float dmg = damage > 0.0f && Float.isFinite(damage) ? damage : 0.0f;
        boolean killed = hit.bot.takeDamage(dmg);
        return new ShotResult(hit.bot, dmg, hit.distance, killed);
    }

    /**
     * Non-damaging version of {@link #tryShoot}: nearest living bot along
     * the ray within {@code range} (damage 0, killed false), for crosshair
     * queries. Misses return {@code bot == null}, distance == range.
     */
    public ShotResult trace(float[] origin, float[] dir, float range) {
        float maxRange = range > 0.0f && Float.isFinite(range) ? range : PLAYER_SHOT_RANGE;
        if (origin == null || dir == null || origin.length < 3 || dir.length < 3) {
            return new ShotResult(null, 0.0f, maxRange, false);
        }
        float dx = dir[0];
        float dy = dir[1];
        float dz = dir[2];
        float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1e-9f || !Float.isFinite(len)) {
            return new ShotResult(null, 0.0f, maxRange, false);
        }
        dx /= len;
        dy /= len;
        dz /= len;

        Bot best = null;
        float bestT = Float.POSITIVE_INFINITY;
        for (Bot b : bots) {
            if (!b.isAlive()) {
                continue;
            }
            float t = rayAabb(origin[0], origin[1], origin[2], dx, dy, dz,
                    b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ());
            if (t < bestT && t <= maxRange) {
                best = b;
                bestT = t;
            }
        }
        return best == null
                ? new ShotResult(null, 0.0f, maxRange, false)
                : new ShotResult(best, 0.0f, bestT, false);
    }

    /**
     * Ray vs AABB (slab method).{@code (dx, dy, dz)} is assumed normalised
     * so the returned parameter is a distance. Returns distance to first
     * contact (0 when the origin is inside the box), or +Infinity on a miss.
     */
    private static float rayAabb(float ox, float oy, float oz,
                                 float dx, float dy, float dz,
                                 float minX, float minY, float minZ,
                                 float maxX, float maxY, float maxZ) {
        float tMin = Float.NEGATIVE_INFINITY;
        float tMax = Float.POSITIVE_INFINITY;

        if (Math.abs(dx) < 1e-12f) {
            if (ox < minX || ox > maxX) {
                return Float.POSITIVE_INFINITY;
            }
        } else {
            float t1 = (minX - ox) / dx;
            float t2 = (maxX - ox) / dx;
            if (t1 > t2) {
                float tmp = t1;
                t1 = t2;
                t2 = tmp;
            }
            tMin = Math.max(tMin, t1);
            tMax = Math.min(tMax, t2);
            if (tMax < tMin) {
                return Float.POSITIVE_INFINITY;
            }
        }

        if (Math.abs(dy) < 1e-12f) {
            if (oy < minY || oy > maxY) {
                return Float.POSITIVE_INFINITY;
            }
        } else {
            float t1 = (minY - oy) / dy;
            float t2 = (maxY - oy) / dy;
            if (t1 > t2) {
                float tmp = t1;
                t1 = t2;
                t2 = tmp;
            }
            tMin = Math.max(tMin, t1);
            tMax = Math.min(tMax, t2);
            if (tMax < tMin) {
                return Float.POSITIVE_INFINITY;
            }
        }

        if (Math.abs(dz) < 1e-12f) {
            if (oz < minZ || oz > maxZ) {
                return Float.POSITIVE_INFINITY;
            }
        } else {
            float t1 = (minZ - oz) / dz;
            float t2 = (maxZ - oz) / dz;
            if (t1 > t2) {
                float tmp = t1;
                t1 = t2;
                t2 = tmp;
            }
            tMin = Math.max(tMin, t1);
            tMax = Math.min(tMax, t2);
            if (tMax < tMin) {
                return Float.POSITIVE_INFINITY;
            }
        }

        return tMax < 0.0f ? Float.POSITIVE_INFINITY : Math.max(tMin, 0.0f);
    }

    // ---- Queries / accessors ----

    /** Number of living bots right now. */
    public int aliveCount() {
        int n = 0;
        for (Bot b : bots) {
            if (b.isAlive()) {
                n++;
            }
        }
        return n;
    }

    /** Alias of {@link #aliveCount()}. */
    public int countAlive() {
        return aliveCount();
    }

    /** Current wave number (0 before the first spawn, 1-based after). */
    public int waveNumber() {
        return waveNumber;
    }

    /** Alias of {@link #waveNumber()}. */
    public int getWaveNumber() {
        return waveNumber;
    }

    /** True once a wave has spawned and every bot in it is dead.
     *  Note the next {@link #update} immediately spawns the following wave. */
    public boolean isWaveComplete() {
        return waveNumber > 0 && aliveCount() == 0;
    }

    /** All bots (including one-frame corpses not yet pruned), unmodifiable. */
    public List<Bot> bots() {
        return Collections.unmodifiableList(bots);
    }

    /** Snapshot copy of just the living bots, for rendering. */
    public List<Bot> livingBots() {
        List<Bot> out = new ArrayList<>();
        for (Bot b : bots) {
            if (b.isAlive()) {
                out.add(b);
            }
        }
        return out;
    }

    /** Total bots in the list, including not-yet-pruned corpses. */
    public int size() {
        return bots.size();
    }

    /** Bot shots fired since the last drain (hit and miss), then cleared. */
    public List<ShotEvent> drainShotEvents() {
        List<ShotEvent> out = new ArrayList<>(pendingShots);
        pendingShots.clear();
        return out;
    }

    /** Bot fist swings since the last drain (hit and miss), then cleared. */
    public List<MeleeEvent> drainMeleeEvents() {
        List<MeleeEvent> out = new ArrayList<>(pendingMelee);
        pendingMelee.clear();
        return out;
    }

    /** Cumulative damage dealt to the player by this instance's bot fire
     *  (the polling alternative to the damage callback). Reset by {@link #reset()}. */
    public float getPlayerDamageTaken() {
        return playerDamageTaken;
    }

    public float getSpawnRadius() {
        return spawnRadius;
    }

    /** Ring radius for future spawns. Ignored unless positive/finite. */
    public void setSpawnRadius(float spawnRadius) {
        if (spawnRadius > 0.0f && Float.isFinite(spawnRadius)) {
            this.spawnRadius = spawnRadius;
        }
    }

    public float getStopDistance() {
        return stopDistance;
    }

    /** Gunfight horizontal distance at which bots stop approaching and
     *  shoot (default {@link #DEFAULT_STOP_DISTANCE}). Close-in still
     *  overrides it to ~{@link #CLOSE_IN_STOP_DISTANCE} once the player is
     *  within {@link #CLOSE_IN_TRIGGER_DISTANCE}. Ignored unless &gt;= 0/finite. */
    public void setStopDistance(float stopDistance) {
        if (stopDistance >= 0.0f && Float.isFinite(stopDistance)) {
            this.stopDistance = stopDistance;
        }
    }

    /**
     * Effective horizontal stop distance for a bot whose player is
     * {@code horizontalDistanceToPlayer} metres away (horizontal, XZ):
     * the gunfight stop while the player is farther than
     * {@link #CLOSE_IN_TRIGGER_DISTANCE} (4 m), dropping to
     * {@link #CLOSE_IN_STOP_DISTANCE} (~1 m, point blank) inside it. A
     * custom gunfight stop already below the close-in distance is kept
     * (never widened). Non-finite/negative gunfight stops fall back to
     * {@link #DEFAULT_STOP_DISTANCE}; a non-finite distance reads as "far".
     *
     * @param gunfightStopDistance the configured gunfight stop
     *                             ({@code stopDistance} / {@link #DEFAULT_STOP_DISTANCE})
     */
    public static float effectiveStopDistance(float horizontalDistanceToPlayer,
                                              float gunfightStopDistance) {
        float gunfight = gunfightStopDistance >= 0.0f && Float.isFinite(gunfightStopDistance)
                ? gunfightStopDistance : DEFAULT_STOP_DISTANCE;
        return horizontalDistanceToPlayer <= CLOSE_IN_TRIGGER_DISTANCE
                ? Math.min(gunfight, CLOSE_IN_STOP_DISTANCE)
                : gunfight;
    }

    public float getArenaHalf() {
        return arenaHalf;
    }

    /** Square-arena clamp half-extent for spawns/movement. Ignored unless positive/finite. */
    public void setArenaHalf(float arenaHalf) {
        if (arenaHalf > 0.0f && Float.isFinite(arenaHalf)) {
            this.arenaHalf = arenaHalf;
        }
    }

    private float clampArena(float v, float margin) {
        float lo = -arenaHalf + margin;
        float hi = arenaHalf - margin;
        if (hi < lo) {
            return 0.0f;
        }
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
