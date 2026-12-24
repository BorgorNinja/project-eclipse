package eclipse;

/**
 * First-person player controller. Pure math only: no GL/LWJGL calls and no
 * dependency on the Input class, so it compiles and can be unit-reasoned
 * about on its own. Main feeds it input once per frame.
 *
 * <p><b>Expected Input contract (to be provided by Main/Input):</b>
 * <ul>
 *   <li>{@code Input.mouseDX}, {@code Input.mouseDY} — {@code float} pixels of
 *       accumulated mouse motion since the previous frame (pointer-lock
 *       movement deltas). They are <i>consumed per frame</i>: Main passes them
 *       to {@link #update} and then resets both to {@code 0}; this class never
 *       zeroes them itself (it cannot see Input).</li>
 *   <li>Held-key booleans for W/A/S/D (move), Space (jump) and Shift (sprint),
 *       passed as the boolean arguments of {@link #update}.</li>
 * </ul>
 * Suggested call site in Main:
 * <pre>{@code
 * player.update(dt, Input.mouseDX, Input.mouseDY,
 *               Input.keyW, Input.keyS, Input.keyA, Input.keyD,
 *               Input.keySpace, Input.keyShift);
 * Input.mouseDX = 0;
 * Input.mouseDY = 0;
 * }</pre>
 *
 * <p><b>Conventions (matching the JS original):</b>
 * <ul>
 *   <li>{@code yaw == 0} faces {@code -Z}. Horizontal forward is
 *       {@code (-sin(yaw), -cos(yaw))} and right is {@code (cos(yaw), -sin(yaw))}
 *       — exactly js/main.js computeInput().</li>
 *   <li>{@code yaw -= mouseDX * MOUSE_SENSITIVITY} and
 *       {@code pitch -= mouseDY * MOUSE_SENSITIVITY}; {@code pitch > 0} looks up.
 *       Mouse right therefore turns right. Same form as js/main.js mousemove.</li>
 *   <li>{@code (x, y, z)} is the <b>eye</b> position, not the feet. The ground
 *       plane is feet {@code y == 0}, so standing eye height is
 *       {@link #EYE_HEIGHT} (= 1.7). Renderer should place the camera at
 *       {@code (x, y, z)} and Hud can read {@link #health} directly.</li>
 *   <li>Arena is 60x60 centred on the origin, so {@code x,z} are AABB-clamped
 *       to [{@code -ARENA_HALF + PLAYER_RADIUS}, {@code ARENA_HALF - PLAYER_RADIUS}].</li>
 * </ul>
 *
 * <p><b>Constants — ported from JS, then scaled studs&rarr;metres.</b> The JS
 * game works in studs (character 2x5x1, js/physics.js stepCharacter defaults),
 * so the raw JS numbers would be absurd at a 1.7&nbsp;m eye height. Scale
 * factor 0.35 (a 5-stud body &asymp; 1.75&nbsp;m):
 * <ul>
 *   <li>{@code MOUSE_SENSITIVITY = 0.0024} — taken verbatim
 *       (js/main.js: {@code cam.yaw -= e.movementX * 0.0024}).</li>
 *   <li>{@code WALK_SPEED = 5.6} m/s = JS speed 16 studs/s &times; 0.35
 *       (js/platformer.js DEFAULT_LEVEL speed 16; js/main.js speedBase 16).</li>
 *   <li>{@code SPRINT_MULTIPLIER = 1.7} — verbatim (js/main.js:
 *       {@code 16 * (sprint ? 1.7 : 1)}).</li>
 *   <li>{@code GRAVITY = 21} m/s&sup2; = JS gravity 60 &times; 0.35
 *       (js/platformer.js DEFAULT_LEVEL; js/physics.js DEFAULT_GRAVITY path).</li>
 *   <li>{@code JUMP_VELOCITY = 7.0} m/s — deliberately <i>not</i> 30 &times; 0.35:
 *       that would give a ~2.6&nbsp;m jump at g=21, far too high/floaty for a
 *       1.7&nbsp;m eye. 7.0 gives a ~1.17&nbsp;m apex, a snappy platformer hop.
 *       (JS jumpPower is 30 in js/platformer.js / js/physics.js.)</li>
 *   <li>{@code MAX_PITCH = 1.54} rad (~88&deg;) symmetric. JS clamps pitch to
 *       [-1.25, 1.35] (js/main.js), which suits its third-person camera; an FPS
 *       needs near-full look-down, hence symmetric &plusmn;1.54.</li>
 * </ul>
 */
public class Player {

    // ---- Tunables (see class Javadoc for where each number came from) ----

    /** Standing eye height in metres; the eye rests at this y on the ground. */
    public static final float EYE_HEIGHT = 1.7f;

    /** Half-extent of the player's (square) AABB footprint, in metres. */
    public static final float PLAYER_RADIUS = 0.35f;

    /** Half-size of the square arena: 60x60 centred on the origin. */
    public static final float ARENA_HALF = 30.0f;

    /** Radians per pixel of pointer-lock mouse motion (JS: 0.0024). */
    public static final float MOUSE_SENSITIVITY = 0.0024f;

    /** Symmetric pitch clamp in radians (~88 degrees), positive = looking up. */
    public static final float MAX_PITCH = 1.54f;

    /** Walking speed in m/s (JS 16 studs/s scaled by 0.35). */
    public static final float WALK_SPEED = 5.6f;

    /** Shift sprint multiplier (JS: 1.7). */
    public static final float SPRINT_MULTIPLIER = 1.7f;

    /** Gravity in m/s^2 (JS 60 scaled by 0.35). */
    public static final float GRAVITY = 21.0f;

    /** Initial upward velocity of a jump in m/s; apex ~1.17 m at GRAVITY. */
    public static final float JUMP_VELOCITY = 7.0f;

    /** Terminal fall speed in m/s (keeps long falls sane). */
    public static final float MAX_FALL_SPEED = 40.0f;

    /** Starting/maximum health (JS Humanoid default 100). */
    public static final int MAX_HEALTH = 100;

    /** dt clamp, mirroring js/physics.js stepCharacter ({@code dt > 0.1 -> 0.1}). */
    private static final float MAX_DT = 0.1f;

    /** Integration substep, mirroring js/physics.js (steps at 60 Hz). */
    private static final float SUBSTEP_SECONDS = 1.0f / 60.0f;

    /** Peak vertical camera-bob offset in metres at full (clamped) speed. */
    public static final float CAMERA_BOB_AMPLITUDE = 0.035f;

    /** Peak pitch kick in radians immediately after {@link #addPunchKick()}. */
    public static final float CAMERA_PITCH_KICK_AMPLITUDE = 0.035f;

    /**
     * Bob-phase advance per metre travelled (radians of {@code bobPhase} per
     * metre). {@link #getCameraBobY()} samples {@code sin(bobPhase * 2)}, so
     * one full bob cycle spans {@code PI / BOB_FREQUENCY} metres (~2.6 m, a
     * two-step stride) regardless of speed.
     */
    private static final float BOB_FREQUENCY = 1.2f;

    /** Exponential smoothing time constant (seconds) for bob amplitude. */
    private static final float BOB_SMOOTH_TAU_SECONDS = 0.08f;

    /** Exponential decay time constant (seconds) for the punch pitch kick. */
    private static final float PUNCH_KICK_TAU_SECONDS = 0.12f;

    // ---- State (public fields: Renderer/Hud read these directly) ----

    /** Eye position in metres. {@code y == EYE_HEIGHT} while standing on the ground. */
    public float x;
    public float y;
    public float z;

    /** Facing in radians; {@code 0} faces {@code -Z}, positive turns left (JS convention). */
    public float yaw;

    /** Look pitch in radians; positive looks up, clamped to [-MAX_PITCH, MAX_PITCH]. */
    public float pitch;

    /** Horizontal velocity computed by the last {@link #update} (m/s). */
    public float velX;
    public float velZ;

    /** Vertical velocity (m/s); negative while falling. */
    public float velY;

    /** True when standing on the ground plane (eye at EYE_HEIGHT). */
    public boolean grounded;

    /** Current health, 0..MAX_HEALTH. Hud displays this. */
    public int health = MAX_HEALTH;

    /** Spawn point (eye x/z); y is always EYE_HEIGHT on (re)spawn. */
    private final float spawnX;
    private final float spawnZ;

    /**
     * Actual horizontal speed (m/s) measured from this frame's displacement
     * in {@link #update} (so arena-wall clamping counts as not moving).
     * Zero before the first update and on zero-dt updates.
     */
    private float actualSpeed;

    /** {@code actualSpeed / WALK_SPEED} clamped to [0,1], exponentially smoothed; drives bob amplitude. */
    private float smoothedSpeedNorm;

    /** Gait phase for camera bob; advances by {@code actualSpeed * dt * BOB_FREQUENCY} while grounded. */
    private float bobPhase;

    /** Punch pitch-kick envelope in [0,1]; set to 1 by {@link #addPunchKick()}, decays in {@link #update}. */
    private float punchKick;

    /** Spawns at the arena centre (0, EYE_HEIGHT, 0) facing -Z. */
    public Player() {
        this(0.0f, 0.0f);
    }

    /** Spawns standing on the ground plane at ({@code spawnX}, EYE_HEIGHT, {@code spawnZ}), facing -Z. */
    public Player(float spawnX, float spawnZ) {
        this.spawnX = clamp(spawnX, minCoord(), maxCoord());
        this.spawnZ = clamp(spawnZ, minCoord(), maxCoord());
        this.x = this.spawnX;
        this.z = this.spawnZ;
        this.y = EYE_HEIGHT;
        this.yaw = 0.0f;
        this.pitch = 0.0f;
        this.velX = 0.0f;
        this.velY = 0.0f;
        this.velZ = 0.0f;
        this.grounded = true;
        this.health = MAX_HEALTH;
    }

    /**
     * Advances the controller by one frame.
     *
     * @param dt        frame delta in seconds; clamped to [0, 0.1] like the JS
     *                  physics step (non-finite/negative treated as 0)
     * @param mouseDX   accumulated horizontal mouse motion this frame, pixels
     *                  (positive = mouse moved right); caller zeroes it afterwards
     * @param mouseDY   accumulated vertical mouse motion this frame, pixels
     *                  (positive = mouse moved down); caller zeroes it afterwards
     * @param forward   W held
     * @param back      S held
     * @param left      A held
     * @param right     D held
     * @param jump      Space held (holding it re-jumps on landing, as in JS,
     *                  where jump is gated only by {@code grounded})
     * @param sprint    Shift held (walkspeed &times; {@link #SPRINT_MULTIPLIER})
     */
    public void update(float dt, float mouseDX, float mouseDY,
                       boolean forward, boolean back, boolean left, boolean right,
                       boolean jump, boolean sprint) {
        if (!Float.isFinite(dt) || dt < 0.0f) {
            dt = 0.0f;
        } else if (dt > MAX_DT) {
            dt = MAX_DT;
        }
        if (!Float.isFinite(mouseDX)) {
            mouseDX = 0.0f;
        }
        if (!Float.isFinite(mouseDY)) {
            mouseDY = 0.0f;
        }

        // --- Actual-speed tracking: displacement over this update, measured
        // from the pre-integration position to the post-clamp position below.
        float startX = x;
        float startZ = z;

        // --- Look (once per frame, from the consumed deltas) ---
        yaw -= mouseDX * MOUSE_SENSITIVITY;
        pitch -= mouseDY * MOUSE_SENSITIVITY;
        // Wrap yaw into [-PI, PI] so Renderer trig stays well-behaved forever.
        yaw = (float) Math.atan2(Math.sin(yaw), Math.cos(yaw));
        pitch = clamp(pitch, -MAX_PITCH, MAX_PITCH);

        // --- Desired horizontal velocity (JS computeInput: normalise diagonals) ---
        float f = (forward ? 1.0f : 0.0f) - (back ? 1.0f : 0.0f);
        float r = (right ? 1.0f : 0.0f) - (left ? 1.0f : 0.0f);
        float len = (float) Math.sqrt(f * f + r * r);
        if (len > 1.0f) {
            f /= len;
            r /= len;
        }
        float speed = sprint ? WALK_SPEED * SPRINT_MULTIPLIER : WALK_SPEED;
        float sin = (float) Math.sin(yaw);
        float cos = (float) Math.cos(yaw);
        // Camera forward XZ = (-sin, -cos); right XZ = (cos, -sin)  [js/main.js]
        velX = (-sin * f + cos * r) * speed;
        velZ = (-cos * f - sin * r) * speed;

        // --- Vertical + arena integration, substepped at 60 Hz like JS physics ---
        int steps = Math.max(1, (int) Math.ceil(dt / SUBSTEP_SECONDS));
        float h = dt / steps;
        for (int i = 0; i < steps; i++) {
            if (i == 0 && jump && grounded) {
                velY = JUMP_VELOCITY;
                grounded = false;
            }
            velY -= GRAVITY * h;
            if (velY < -MAX_FALL_SPEED) {
                velY = -MAX_FALL_SPEED;
            }

            y += velY * h;
            if (y <= EYE_HEIGHT) {
                y = EYE_HEIGHT;
                velY = 0.0f;
                grounded = true;
            } else {
                grounded = false;
            }

            x += velX * h;
            z += velZ * h;
            // Simple AABB clamp: the square player footprint stays inside the arena.
            x = clamp(x, minCoord(), maxCoord());
            z = clamp(z, minCoord(), maxCoord());
        }

        // --- Actual horizontal speed + camera-bob / punch-kick clocks ---
        if (dt > 0.0f) {
            float dx = x - startX;
            float dz = z - startZ;
            actualSpeed = (float) Math.sqrt(dx * dx + dz * dz) / dt;
            if (!Float.isFinite(actualSpeed)) {
                actualSpeed = 0.0f;
            }
        } else {
            actualSpeed = 0.0f;
        }

        float targetSpeedNorm = grounded
                ? clamp(actualSpeed / WALK_SPEED, 0.0f, 1.0f)
                : 0.0f;
        if (dt > 0.0f) {
            float retain = (float) Math.exp(-dt / BOB_SMOOTH_TAU_SECONDS);
            smoothedSpeedNorm = smoothedSpeedNorm * retain
                    + targetSpeedNorm * (1.0f - retain);
            if (targetSpeedNorm == 0.0f && smoothedSpeedNorm < 1.0e-4f) {
                smoothedSpeedNorm = 0.0f;
            }
            punchKick *= (float) Math.exp(-dt / PUNCH_KICK_TAU_SECONDS);
            if (punchKick < 1.0e-4f) {
                punchKick = 0.0f;
            }
        }

        if (grounded && actualSpeed > 0.0f && dt > 0.0f) {
            bobPhase += actualSpeed * dt * BOB_FREQUENCY;
            // sin(bobPhase * 2) has period PI in bobPhase; wrapping keeps
            // float precision over long sessions without changing the value.
            bobPhase %= (float) Math.PI;
        }
    }

    // ---- Convenience accessors for Renderer / Hud ----

    /** Eye x position in metres. */
    public float getX() {
        return x;
    }

    /** Eye y position in metres (EYE_HEIGHT when standing on the ground). */
    public float getY() {
        return y;
    }

    /** Eye z position in metres. */
    public float getZ() {
        return z;
    }

    /** Facing yaw in radians (0 faces -Z). */
    public float getYaw() {
        return yaw;
    }

    /** Look pitch in radians (positive = up). */
    public float getPitch() {
        return pitch;
    }

    /** Horizontal forward component: {@code -sin(yaw) * cos(pitch)}. */
    public float getForwardX() {
        return -sin(yaw) * cos(pitch);
    }

    /** Vertical forward component: {@code sin(pitch)} (positive = looking up). */
    public float getForwardY() {
        return sin(pitch);
    }

    /** Horizontal forward component: {@code -cos(yaw) * cos(pitch)}. */
    public float getForwardZ() {
        return -cos(yaw) * cos(pitch);
    }

    /** Right-hand component x: {@code cos(yaw)}. */
    public float getRightX() {
        return cos(yaw);
    }

    /** Right-hand component z: {@code -sin(yaw)}. */
    public float getRightZ() {
        return -sin(yaw);
    }

    /** True while standing on the ground plane. */
    public boolean isGrounded() {
        return grounded;
    }

    /** Current health, 0..MAX_HEALTH. */
    public int getHealth() {
        return health;
    }

    /** True while health &gt; 0. */
    public boolean isAlive() {
        return health > 0;
    }

    /**
     * Actual horizontal speed in m/s from the last {@link #update}: the
     * horizontal displacement during that update divided by its (clamped)
     * dt, so pressing into an arena wall reads ~0 rather than the intended
     * velocity. Zero before the first update / after a zero-dt update.
     */
    public float getActualSpeed() {
        return actualSpeed;
    }

    /** {@link #getActualSpeed()} normalised by {@link #WALK_SPEED}, clamped to [0, 1] (sprint saturates at 1). */
    public float getSpeedNorm() {
        return clamp(actualSpeed / WALK_SPEED, 0.0f, 1.0f);
    }

    /**
     * Vertical camera-bob offset in metres for the renderer to add to eye Y:
     * {@code sin(bobPhase * 2) * 0.035 * smoothedSpeedNorm}. Exactly 0 while
     * airborne or stationary; the smoothed speed norm ramps the amplitude
     * up smoothly when movement starts.
     */
    public float getCameraBobY() {
        if (!grounded || actualSpeed <= 0.0f) {
            return 0.0f;
        }
        return (float) Math.sin(bobPhase * 2.0f)
                * CAMERA_BOB_AMPLITUDE * smoothedSpeedNorm;
    }

    /**
     * Triggers the punch pitch kick: sets the kick envelope to 1, so
     * {@link #getCameraPitchKick()} immediately reads
     * {@code -CAMERA_PITCH_KICK_AMPLITUDE} and then decays with a 0.12 s
     * time constant in {@link #update}. Re-calling restarts the kick.
     */
    public void addPunchKick() {
        punchKick = 1.0f;
    }

    /**
     * Punch pitch-kick offset in radians to add to look pitch:
     * {@code -0.035 * punchKick}. Zero until {@link #addPunchKick()} is
     * called and again once the kick has decayed.
     */
    public float getCameraPitchKick() {
        return -CAMERA_PITCH_KICK_AMPLITUDE * punchKick;
    }

    // ---- Health / respawn (pure math; combat logic lives elsewhere) ----

    /** Reduces health by {@code amount} (ignored if &le; 0), clamped at 0. */
    public void damage(int amount) {
        if (amount <= 0) {
            return;
        }
        health = Math.max(0, health - amount);
    }

    /** Raises health by {@code amount} (ignored if &le; 0), clamped at MAX_HEALTH. */
    public void heal(int amount) {
        if (amount <= 0) {
            return;
        }
        health = Math.min(MAX_HEALTH, health + amount);
    }

    /**
     * Teleports back to the spawn point standing on the ground, zeroes all
     * velocity and restores full health. Yaw/pitch are left unchanged.
     */
    public void respawn() {
        x = spawnX;
        z = spawnZ;
        y = EYE_HEIGHT;
        velX = 0.0f;
        velY = 0.0f;
        velZ = 0.0f;
        grounded = true;
        health = MAX_HEALTH;
        actualSpeed = 0.0f;
        smoothedSpeedNorm = 0.0f;
        bobPhase = 0.0f;
        punchKick = 0.0f;
    }

    // ---- Small internal helpers ----

    /** Lowest legal eye coordinate on an axis (arena wall minus player radius). */
    private static float minCoord() {
        return -ARENA_HALF + PLAYER_RADIUS;
    }

    /** Highest legal eye coordinate on an axis (arena wall minus player radius). */
    private static float maxCoord() {
        return ARENA_HALF - PLAYER_RADIUS;
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static float sin(float v) {
        return (float) Math.sin(v);
    }

    private static float cos(float v) {
        return (float) Math.cos(v);
    }
}
