package eclipse;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.system.MemoryUtil.NULL;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.lwjgl.glfw.GLFWCursorPosCallback;
import org.lwjgl.glfw.GLFWErrorCallback;
import org.lwjgl.glfw.GLFWFramebufferSizeCallback;
import org.lwjgl.glfw.GLFWKeyCallback;
import org.lwjgl.glfw.GLFWMouseButtonCallback;
import org.lwjgl.glfw.GLFWScrollCallback;
import org.lwjgl.glfw.GLFWVidMode;
import org.lwjgl.glfw.GLFWWindowSizeCallback;
import org.lwjgl.opengl.EXTTextureFilterAnisotropic;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL30;
import org.lwjgl.stb.STBImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/**
 * Project Eclipse -- native entry point, window and main loop.
 *
 * <p>Responsibilities of this class only:</p>
 * <ul>
 *   <li>Create a 1280x720 GLFW window titled "Project Eclipse" with an
 *       OpenGL 3.3 core-profile context.</li>
 *   <li>Capture raw mouse input ({@link #GLFW_CURSOR_DISABLED} plus
 *       {@link #GLFW_RAW_MOUSE_MOTION} where available) and feed keyboard /
 *       mouse / scroll state into the static {@link Input} state below.</li>
 *   <li>Run a fixed-timestep (60 Hz) update loop with a clamped accumulator,
 *       rendering once per displayed frame. ESC first releases the mouse;
 *       pressing ESC again while the mouse is already free quits.</li>
 *   <li>Shut down cleanly: renderer cleanup, callback release, window
 *       destruction, GLFW termination.</li>
 * </ul>
 *
 * <p><b>Integration contract assumed for the sibling classes in this package</b>
 * (keep changes by the lead confined to {@link #initGameObjects()},
 * {@link #update(float)} and {@link #render()} if a signature differs):</p>
 * <pre>
 *     Player  player = new Player();
 *     player.update(dt, mouseDX, mouseDY,      // once per fixed step;
 *                   forward, back, left, right, jump, sprint);
 *
 *     Bots    bots = new Bots();
 *     bots.update(dt, playerPos, damageCb);    // per fixed step; damageCb
 *                                            // forwards hits to Player.damage(int)
 *
 *     Renderer.init();                         // after GL.createCapabilities()
 *     Renderer.setProjectionMatrix(...);       // per frame, built in render()
 *     Renderer.setViewMatrix(...);             // per frame, built in render()
 *     Renderer.renderGroundGrid();             // meshes drawn via render(mesh, model)
 *     Renderer.render(botMesh, modelMatrix);   // per living bot, per frame
 *     Renderer.cleanup();                      // before GLFW shutdown
 *
 *     GlbLoader.loadOperatorMesh(meshPath);    // once, after Renderer.init()
 *
 *     Audio.init();                            // after GL.createCapabilities()
 *     Audio.setListenerPosition(player.x, player.y, player.z); // per frame
 *     Audio.playShot(); / playHit() / playStep();              // shots/steps
 *     Audio.shutdown();                      // on exit
 *
 *     Hud.init(window);                        // after GL.createCapabilities()
 *     Hud.render(health, wave, botsAlive, fps);
 *     Hud.shutdown();                        // while the GL context is current
 * </pre>
 * <p>{@link GameState} is defined here as a nested class so that Player,
 * Bots, Renderer and Hud all share one object carrying the player, the bots,
 * the framebuffer size, elapsed time and the running flag.</p>
 *
 * <p><b>Input contract:</b> the canonical state lives in {@link Input}
 * ({@code Input.keys[GLFW_KEY_W]}, {@code Input.forward},
 * {@code Input.mouseDX}, ...). The public static mirror fields on
 * {@code Main} itself ({@code Main.keyW}, {@code Main.forward},
 * {@code Main.mouseDX}, {@code Main.moveX}, ...) are kept in sync by the
 * callbacks and may be read as well. Mouse deltas accumulate between fixed
 * steps and are cleared by {@code Main} right after {@code Player.update}
 * (and {@code Bots.update}) has run, so the first fixed step of a frame
 * sees the full delta and subsequent steps in the same frame see zero.
 * {@code Input.consumeMouseDX()} / {@code Input.consumeMouseDY()} are
 * available if Player prefers to consume explicitly.</p>
 */
public class Main {

    // ------------------------------------------------------------------
    // Constants
    // ------------------------------------------------------------------

    /** Initial window width in screen pixels (before HiDPI scaling). */
    public static final int WINDOW_WIDTH = 1280;
    /** Initial window height in screen pixels (before HiDPI scaling). */
    public static final int WINDOW_HEIGHT = 720;
    /** Alias kept short for sibling classes. */
    public static final int WIDTH = WINDOW_WIDTH;
    /** Alias kept short for sibling classes. */
    public static final int HEIGHT = WINDOW_HEIGHT;

    /** Fixed simulation step: 60 updates per second. */
    public static final float FIXED_DT = 1.0f / 60.0f;
    /** Largest frame time fed into the accumulator (avoids a death spiral). */
    public static final float MAX_FRAME_TIME = 0.25f;

    /** Vertical field of view used for the projection matrix. */
    public static final float FOV_Y_DEGREES = 75.0f;
    /** Near / far clip distances for the projection matrix. */
    public static final float NEAR_PLANE = 0.1f;
    public static final float FAR_PLANE = 200.0f;

    /** Seconds between footstep sounds while moving on the ground. */
    private static final float FOOTSTEP_INTERVAL_SECONDS = 0.35f;

    /** Seconds between player bare-fist punches (LMB). */
    private static final float PLAYER_MELEE_COOLDOWN = 0.45f;

    /** Duration of the first-person fist punch-thrust animation. */
    private static final float FIST_ANIM_TIME = 0.35f;

    /** Fraction of the player punch animation at which the blow lands
     *  (fist thrust sin(pi*t/FIST_ANIM_TIME) peaks at its midpoint). */
    private static final float PLAYER_PUNCH_IMPACT_FRACTION = 0.5f;
    /** Duration of the player punch animation the impact fraction applies to. */
    private static final float PLAYER_PUNCH_ANIM_SECONDS = 0.35f;
    /** Seconds from swing start to punch impact (whoosh = swing, thump = here). */
    private static final float PLAYER_PUNCH_IMPACT_DELAY =
            PLAYER_PUNCH_IMPACT_FRACTION * PLAYER_PUNCH_ANIM_SECONDS;


    /**
     * Uniform scale for the skinned human-pack model, measured from the
     * default model (KayKit {@code Knight.glb}, bind/model space): feet at
     * {@code Knight_LegLeft/Right} POSITION ymin = 0.0, top of
     * {@code Knight_Head} POSITION ymax = 2.3145, i.e. authored height
     * 2.3145 units. {@code 1.75 / 2.3145 = 0.756} brings the figure to
     * {@code Bots.BOT_HEIGHT} (1.75 m) feet-on-ground. Only applied on the
     * skinned path; the static placeholder fallback is already authored at
     * bot height.
     */
    private static final float SKINNED_MODEL_SCALE = 0.756f;

    /**
     * Yaw offset (radians) for KayKit human-pack models, whose front faces
     * local <b>+Z</b> in bind space. Evidence from parsing
     * {@code Knight.glb} POSITION data: {@code Knight_Cape} lies entirely at
     * z &lt; 0 (z range -0.386..-0.044, mean -0.312) — a cape hangs on the
     * back, so the back is -Z; the feet's toe verts extend to z = +0.299 vs
     * heel z = -0.131 (toes point +Z); the knee-IK helper nodes sit at
     * z = +0.576 (knees bend forward) while elbow-IK nodes sit at
     * z = -0.589 (elbows bend backward). The bot model matrix is Ry(yaw),
     * which maps local +Z to {@code (sin yaw, 0, cos yaw)}; the shared
     * Player/Bots yaw convention makes {@code (sin yaw, 0, cos yaw)} point
     * <em>away</em> from the player for {@code yaw = atan2(-dx, -dz)}, so
     * adding {@code Math.PI} flips +Z onto the bot&rarr;player direction and
     * the figure faces the player. Applied only to human-pack meshes; the
     * static placeholder operator mesh is modelled facing -Z and gets 0.
     */
    private static final float BOT_YAW_OFFSET = (float) Math.PI;

    // ------------------------------------------------------------------
    // Shared state (mirrors of Input; canonical state is Input itself)
    // ------------------------------------------------------------------

    /** Shared with {@link Input#keys} -- same array object, same contents. */
    public static final boolean[] keys = Input.keys;
    /** Shared with {@link Input#mouseButtons} -- same array object. */
    public static final boolean[] mouseButtons = Input.mouseButtons;

    // Named keys / actions (kept in sync from Input.keys by the callbacks).
    public static boolean keyW, keyA, keyS, keyD;
    public static boolean keySpace, keyEscape;
    public static boolean keyLeftShift, keyRightShift;
    public static boolean forward, back, left, right;
    public static boolean jump, sprint, crouch;
    public static boolean reload, drop, toggleView;
    public static boolean ability1, ability2, ability3, ultimate;

    // Movement axes derived from keys each fixed step:
    //   moveX / strafeAxis : D(+1) - A(-1)
    //   moveY / forwardAxis: W(+1) - S(-1)
    public static float moveX, moveY;
    public static float strafeAxis, forwardAxis;

    // Mouse position (pixels, window coords), per-frame delta and buttons.
    public static double mouseX, mouseY;
    public static double mouseDX, mouseDY;
    public static double mouseDeltaX, mouseDeltaY;
    public static double scrollX, scrollY;
    public static boolean mouseLeft, mouseRight, mouseMiddle;
    /** True while the cursor is captured (GLFW_CURSOR_DISABLED). */
    public static boolean mouseCaptured;
    /** Set when ESC-quit (or any requestQuit) has been issued. */
    public static boolean quitRequested;

    /** The running instance (single-window application). */
    private static Main instance;
    /** The shared game state, also reachable statically for sibling classes. */
    public static GameState gameState;

    // ------------------------------------------------------------------
    // Static input state -- canonical home for all input.
    // ------------------------------------------------------------------

    /**
     * Static input state filled by the GLFW callbacks in {@link Main}.
     * Sibling classes (Player, Hud, ...) read from here; they must not
     * write to it except through the consume* helpers.
     */
    public static final class Input {
        private Input() {
        }

        /** Key state indexed by GLFW key code ({@code GLFW_KEY_*}). */
        public static final boolean[] keys = new boolean[GLFW_KEY_LAST + 1];
        /** Mouse button state indexed by GLFW mouse button code. */
        public static final boolean[] mouseButtons = new boolean[8];

        // Action aliases derived from keys (WASD/Space/Shift per handoff section 5).
        public static boolean forward, back, left, right;
        public static boolean jump, sprint, crouch;
        public static boolean reload, drop, toggleView;
        public static boolean ability1, ability2, ability3, ultimate;
        public static boolean escape;

        // Raw key aliases.
        public static boolean keyW, keyA, keyS, keyD;
        public static boolean keySpace, keyEscape;
        public static boolean keyLeftShift, keyRightShift;

        // Derived axes: D-A and W-S, refreshed before every fixed update.
        public static float moveX, moveY;
        public static float strafeAxis, forwardAxis;

        // Cursor position and accumulated per-step delta.
        public static double mouseX, mouseY;
        public static double lastMouseX, lastMouseY;
        public static double mouseDX, mouseDY;
        public static double mouseDeltaX, mouseDeltaY;
        public static double scrollX, scrollY;

        public static boolean mouseLeft, mouseRight, mouseMiddle;
        public static boolean mouseCaptured;
        /** Suppresses the position jump on (re-)capture. */
        public static boolean firstMouse = true;

        public static boolean isKeyDown(int glfwKey) {
            return glfwKey >= 0 && glfwKey < keys.length && keys[glfwKey];
        }

        public static boolean isMouseDown(int glfwMouseButton) {
            return glfwMouseButton >= 0 && glfwMouseButton < mouseButtons.length
                    && mouseButtons[glfwMouseButton];
        }

        /** Strafe axis: +1 for D, -1 for A, 0 otherwise. */
        public static float getMoveX() {
            return (isKeyDown(GLFW_KEY_D) ? 1.0f : 0.0f)
                    - (isKeyDown(GLFW_KEY_A) ? 1.0f : 0.0f);
        }

        /** Forward axis: +1 for W, -1 for S, 0 otherwise. */
        public static float getMoveY() {
            return (isKeyDown(GLFW_KEY_W) ? 1.0f : 0.0f)
                    - (isKeyDown(GLFW_KEY_S) ? 1.0f : 0.0f);
        }

        /** Returns the accumulated X mouse delta and zeroes it. */
        public static double consumeMouseDX() {
            double value = mouseDX;
            mouseDX = 0.0;
            syncMouseMirrors();
            return value;
        }

        /** Returns the accumulated Y mouse delta and zeroes it. */
        public static double consumeMouseDY() {
            double value = mouseDY;
            mouseDY = 0.0;
            syncMouseMirrors();
            return value;
        }

        /** Returns the accumulated vertical scroll and zeroes it. */
        public static double consumeScrollY() {
            double value = scrollY;
            scrollY = 0.0;
            syncMouseMirrors();
            return value;
        }

        /**
         * Clears the per-step mouse delta and scroll accumulated since the
         * last fixed update. Called by Main after Player/Bots have updated;
         * also safe (and intended) to call from Player after consuming.
         */
        public static void clearFrameMouse() {
            mouseDX = 0.0;
            mouseDY = 0.0;
            scrollX = 0.0;
            scrollY = 0.0;
            syncMouseMirrors();
        }
    }

    // ------------------------------------------------------------------
    // Shared game state passed to Renderer / Hud (and reachable by Player).
    // ------------------------------------------------------------------

    /**
     * Minimal shared state object. {@code width}/{@code height} are the
     * current <em>framebuffer</em> size (what the renderer draws to);
     * {@code windowWidth}/{@code windowHeight} are the window size, which
     * differ on HiDPI displays.
     */
    public static class GameState {
        public Player player;
        public Bots bots;
        public boolean running = true;

        /** Seconds of simulation time elapsed (accumulated fixed steps). */
        public float elapsedTime;
        /** Delta of the most recent fixed step (normally {@link #FIXED_DT}). */
        public float dt;
        /** Number of fixed steps executed so far. */
        public long frame;

        public int width, height;
        public int framebufferWidth, framebufferHeight;
        public int windowWidth, windowHeight;

        public GameState(Player player, Bots bots, int framebufferWidth, int framebufferHeight) {
            this.player = player;
            this.bots = bots;
            this.framebufferWidth = framebufferWidth;
            this.framebufferHeight = framebufferHeight;
            this.width = framebufferWidth;
            this.height = framebufferHeight;
            this.windowWidth = WINDOW_WIDTH;
            this.windowHeight = WINDOW_HEIGHT;
        }

        public Player getPlayer() {
            return player;
        }

        public Bots getBots() {
            return bots;
        }

        public boolean isRunning() {
            return running;
        }

        public float getElapsedTime() {
            return elapsedTime;
        }

        public float getDt() {
            return dt;
        }

        public long getFrame() {
            return frame;
        }

        public int getWidth() {
            return width;
        }

        public int getHeight() {
            return height;
        }

        public int getFramebufferWidth() {
            return framebufferWidth;
        }

        public int getFramebufferHeight() {
            return framebufferHeight;
        }
    }

    // ------------------------------------------------------------------
    // Instance / window state
    // ------------------------------------------------------------------

    private long window = NULL;
    private boolean glfwInitialized;
    private boolean rendererInitialized;
    private boolean hudInitialized;
    private boolean audioInitialized;
    private boolean cleanedUp;
    private String inspectOutDir;

    Player player;
    Bots bots;
    /**
     * Mesh drawn for every bot; null if it failed to load. This is the
     * skinned human-pack mesh when one loaded (see {@link #skinnedModel}),
     * otherwise the static placeholder operator mesh.
     */
    Renderer.Mesh botMesh;
    /** Skinned human model (mesh + skeleton template), or null on the static fallback path. */
    GlbLoader.SkinnedModel skinnedModel;
    /** Bind-pose skeleton template of {@link #skinnedModel}; null on the static fallback path. */
    Skeleton skeletonTemplate;
    /**
     * True when {@link #botMesh} is a KayKit human-pack mesh (facing local
     * +Z, see {@link #BOT_YAW_OFFSET}); false for the placeholder operator
     * mesh (facing -Z). Set on both human load paths in {@link #loadBotMesh}.
     */
    boolean botMeshIsHuman;
    /**
     * GL texture id of the skinned human model's embedded base-color PNG
     * (see {@link GlbLoader.SkinnedModel#baseColorPng()}), uploaded once in
     * {@link #loadBotMesh()}; 0 = none (Renderer's built-in white texture).
     * Bound via {@link Renderer#setActiveTexture(int)} before each skinned
     * bot draw and deleted in {@link #cleanup()}.
     */
    int botTextureId;
    /** Clip player for the human pack (real clips, procedural fallback per state). */
    AnimationPlayer animationPlayer;
    /** Reused joint-matrix buffer, {@code jointCount * 16} when a skeleton is loaded. */
    float[] jointMatrices = new float[0];
    /** One poseable Skeleton instance per bot (identity-keyed: Bot has no equals). */
    private final Map<Bots.Bot, Skeleton> botSkeletons = new IdentityHashMap<>();
    /**
     * Pose captured just BEFORE a bot's anim-state change was posed (the last
     * frame's final pose), kept stable for the whole crossfade window; entry
     * removed once the blend reaches alpha 1 or the bot leaves the list.
     */
    private final Map<Bots.Bot, AnimationPlayer.PoseSnapshot> prevPoseByBot =
            new IdentityHashMap<>();
    /** Last anim state posed per bot (identity-keyed), for transition detection. */
    private final Map<Bots.Bot, String> lastAnimStateByBot = new IdentityHashMap<>();
    /** {@link System#nanoTime()} of each bot's last anim-state change. */
    private final Map<Bots.Bot, Long> stateSinceNanosByBot = new IdentityHashMap<>();
    /** Last rendered animTime per bot, to detect same-state retriggers. */
    private final Map<Bots.Bot, Float> lastAnimTimeByBot = new IdentityHashMap<>();
    /** Crossfade duration after an anim-state change: 0.12 s. */
    private static final long POSE_BLEND_NANOS = 120_000_000L;
    /** Procedural box used for the first-person fist viewmodel; null if creation failed. */
    Renderer.Mesh fistMesh;
    /** Reused scratch model matrix for the fist viewmodel draw. */
    private final float[] fistModelMatrix = new float[16];
    /** Scratch matrices for the per-bot held-gun prop (unit cube via fistMesh). */
    private final float[] gunModelMatrix = new float[16];
    private final float[] gunLocalMatrix = new float[16];
    private final float[] handWorldMatrix = new float[16];
    private final float[] gunOffsetMatrix = new float[16];
    /** Countdown to the next player punch; 0 = punch ready. */
    private float playerMeleeCooldown;
    /** Seconds since the last player punch (drives the thrust animation). */
    private float fistAnimTimer = Float.POSITIVE_INFINITY;
    /** Seconds until the pending player punch lands; negative = none pending. */
    private float playerPunchImpactTimer = -1.0f;
    /** Whether the pending player punch connected (raycast at swing start). */
    private boolean playerPunchImpactHit;

    private float currentFps;
    /** Reused AABB-centre array handed to Bots.update each step. */
    private final float[] playerPos = new float[3];
    private final float[] viewMatrix = new float[16];
    private final float[] projectionMatrix = new float[16];
    /** Reused scratch model matrix for drawing bots. */
    private final float[] botModelMatrix = new float[16];
    /** Reused scratch model matrix for a bot's contact-shadow blob. */
    private final float[] botShadowMatrix = new float[16];
    /** Reused scratch ray for player shooting (origin = eye, dir = look forward). */
    private final float[] shootOrigin = new float[3];
    private final float[] shootDirection = new float[3];
    /** Countdown to the next footstep sound; 0 = step as soon as movement resumes. */
    private float footstepTimer;

    private int windowWidth = WINDOW_WIDTH;
    private int windowHeight = WINDOW_HEIGHT;
    int framebufferWidth = WINDOW_WIDTH;
    int framebufferHeight = WINDOW_HEIGHT;

    // Callbacks must be freed explicitly before glfwDestroyWindow.
    private GLFWErrorCallback errorCallback;
    private GLFWKeyCallback keyCallback;
    private GLFWCursorPosCallback cursorPosCallback;
    private GLFWMouseButtonCallback mouseButtonCallback;
    private GLFWScrollCallback scrollCallback;
    private GLFWFramebufferSizeCallback framebufferSizeCallback;
    private GLFWWindowSizeCallback windowSizeCallback;

    /** Owning instance, for sibling classes that need window services. */
    public static Main getInstance() {
        return instance;
    }

    public long getWindow() {
        return window;
    }

    public Player getPlayer() {
        return player;
    }

    public Bots getBots() {
        return bots;
    }

    public static GameState getGameState() {
        return gameState;
    }

    // ------------------------------------------------------------------
    // Entry point
    // ------------------------------------------------------------------

    public static void main(String[] args) {
        Main main = new Main();
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                if ("--inspect".equals(args[i])) {
                    main.inspectOutDir = (i + 1 < args.length && !args[i + 1].startsWith("--"))
                            ? args[++i]
                            : "build/inspect";
                } else if (args[i].startsWith("--inspect=")) {
                    main.inspectOutDir = args[i].substring("--inspect=".length());
                }
            }
        }
        main.run();
    }

    private void run() {
        instance = this;
        try {
            init();
            if (inspectOutDir != null) {
                ModelInspector.run(this, inspectOutDir);
            } else {
                loop();
            }
        } finally {
            cleanup();
        }
        instance = null;
    }

    // ------------------------------------------------------------------
    // Initialisation
    // ------------------------------------------------------------------

    private void init() {
        // Error reporting straight to stderr before anything else.
        errorCallback = GLFWErrorCallback.createPrint(System.err);
        glfwSetErrorCallback(errorCallback);

        if (!glfwInit()) {
            throw new IllegalStateException("Unable to initialize GLFW");
        }
        glfwInitialized = true;

        // OpenGL 3.3 core context, window hidden until the context exists.
        glfwDefaultWindowHints();
        glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
        glfwWindowHint(GLFW_RESIZABLE, GLFW_TRUE);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 3);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 3);
        glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
        // Required on macOS for a core-profile context; harmless elsewhere.
        glfwWindowHint(GLFW_OPENGL_FORWARD_COMPAT, GLFW_TRUE);

        window = glfwCreateWindow(WINDOW_WIDTH, WINDOW_HEIGHT, "Project Eclipse", NULL, NULL);
        if (window == NULL) {
            throw new IllegalStateException("Failed to create the GLFW window");
        }

        // Shared state object exists before callbacks can fire.
        gameState = new GameState(null, null, framebufferWidth, framebufferHeight);

        setupCallbacks();
        centreWindow();

        glfwMakeContextCurrent(window);
        glfwSwapInterval(1); // VSync
        if (inspectOutDir == null) {
            glfwShowWindow(window);
        }

        // Framebuffer size may differ from window size on HiDPI displays.
        queryFramebufferSize();
        syncGameStateSize();

        // LWJGL: load the OpenGL function pointers for this context.
        GL.createCapabilities();

        GL11.glViewport(0, 0, framebufferWidth, framebufferHeight);

        // Raw mouse capture for FPS look behaviour.
        if (inspectOutDir == null) {
            setMouseCaptured(true);
        }

        initGameObjects();
    }

    /** Centre the window on the primary monitor, if that is queryable. */
    private void centreWindow() {
        GLFWVidMode vidmode = glfwGetVideoMode(glfwGetPrimaryMonitor());
        if (vidmode != null) {
            glfwSetWindowPos(
                    window,
                    (vidmode.width() - WINDOW_WIDTH) / 2,
                    (vidmode.height() - WINDOW_HEIGHT) / 2);
        }
    }

    private void queryFramebufferSize() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer width = stack.mallocInt(1);
            IntBuffer height = stack.mallocInt(1);
            glfwGetFramebufferSize(window, width, height);
            framebufferWidth = width.get(0);
            framebufferHeight = height.get(0);
        }
    }

    private void initGameObjects() {
        player = new Player();
        bots = new Bots();
        if (gameState != null) {
            gameState.player = player;
            gameState.bots = bots;
        }

        Renderer.init();
        rendererInitialized = true;
        loadBotMesh();
        createFistMesh();
        Hud.init(window);
        hudInitialized = true;
        // After GL.createCapabilities() (in init(), before this runs).
        // Audio.init() never throws: on failure every play method is a no-op.
        Audio.init();
        audioInitialized = true;
    }

    /**
     * Loads the bot mesh once, on the GL thread after {@code Renderer.init()}
     * (the mesh constructor creates GL objects). Prefers the human GLB
     * {@code Knight.glb} under {@code <eclipse.assetsDir>/humans-cc0/**}
     * (recursive search), then {@code Rogue.glb}, then the first GLB in
     * path-sorted order, loaded via
     * {@link GlbLoader#loadSkinnedModel(String)}: its {@link Skeleton} becomes
     * the template for one {@link Skeleton#instantiate()} instance per bot,
     * and its embedded animation clips are registered on an
     * {@link AnimationPlayer}. Any failure (no pack, no skin, too many
     * joints for the skinned shader, corrupt file) falls back to the static
     * placeholder operator mesh at
     * {@code <eclipse.assetsDir>/operators/placeholder/placeholder.glb}
     * (relative {@code ../assets/...} when the property is unset and the
     * working directory is {@code native/}), drawn exactly as before.
     * A missing/corrupt mesh must not take the game down: bots simply are
     * not drawn.
     */
    private void loadBotMesh() {
        String assetsDir = System.getProperty("eclipse.assetsDir");
        boolean hasAssetsDir = assetsDir != null && !assetsDir.isBlank();
        Path humanRoot = hasAssetsDir
                ? Paths.get(assetsDir, "humans-cc0")
                : Paths.get("../assets/humans-cc0");
        Path humanGlb = findNamedGlb(humanRoot, "Knight.glb");
        if (humanGlb == null) {
            humanGlb = findNamedGlb(humanRoot, "Rogue.glb");
        }
        if (humanGlb == null) {
            humanGlb = findFirstGlb(humanRoot);
        }
        if (humanGlb != null) {
            try {
                GlbLoader.SkinnedModel loaded =
                        GlbLoader.loadSkinnedModel(humanGlb.toString());
                if (loaded != null && loaded.mesh() != null && loaded.mesh().skinned
                        && loaded.skeleton() != null
                        && loaded.skeleton().jointCount() > 0
                        && loaded.skeleton().jointCount() <= Renderer.MAX_JOINTS) {
                    skinnedModel = loaded;
                    // doubleSided/alphaCutoff: GlbLoader already applied the
                    // material flags to the merged mesh (the values mirrored
                    // by SkinnedModel.doubleSided()/alphaCutoff()), so there
                    // is nothing to propagate here.
                    botMesh = loaded.mesh();
                    botMeshIsHuman = true;
                    skeletonTemplate = loaded.skeleton();
                    jointMatrices = new float[skeletonTemplate.jointCount() * 16];
                    animationPlayer = buildAnimationPlayer(humanGlb, skeletonTemplate);
                    botTextureId = uploadBotBaseColorTexture(
                            loaded.hasBaseColorPng() ? loaded.baseColorPng() : null, humanGlb);
                    System.out.println("[Main] loaded skinned human model: " + humanGlb
                            + " (" + skeletonTemplate.jointCount() + " joints, "
                            + (animationPlayer != null ? animationPlayer.clipCount() : 0)
                            + " clips)");
                    return;
                }
                // Loaded but not usable as skinned (no skin / joint cap):
                // draw that same mesh statically rather than discarding it.
                if (loaded != null && loaded.mesh() != null) {
                    botMesh = loaded.mesh();
                    botMeshIsHuman = true;
                    System.err.println("[Main] human model " + humanGlb
                            + " has no usable skin; drawing it statically");
                    return;
                }
                System.err.println("[Main] human model " + humanGlb + " loaded empty; "
                        + "falling back to the placeholder mesh");
            } catch (IOException | RuntimeException e) {
                System.err.println("[Main] could not load skinned human model " + humanGlb
                        + ": " + e.getMessage() + "; falling back to the placeholder mesh");
            }
        }

        Path meshPath = hasAssetsDir
                ? Paths.get(assetsDir, "operators", "placeholder", "placeholder.glb")
                : Paths.get("../assets/operators/placeholder/placeholder.glb");
        try {
            botMesh = GlbLoader.loadOperatorMesh(meshPath.toString());
            System.out.println("[Main] loaded bot mesh: " + meshPath);
        } catch (IOException | RuntimeException e) {
            botMesh = null;
            System.err.println("[Main] could not load bot mesh " + meshPath
                    + ": " + e.getMessage() + "; bots will not be drawn");
        }
    }

    /**
     * First regular file named {@code fileName} (case-insensitive) under
     * {@code root} (recursive, path-sorted), or null.
     */
    private static Path findNamedGlb(Path root, String fileName) {
        if (root == null || !Files.isDirectory(root)) {
            return null;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().equalsIgnoreCase(fileName))
                    .sorted(Comparator.comparing((Path p) -> p.toString()))
                    .findFirst()
                    .orElse(null);
        } catch (IOException | RuntimeException e) {
            System.err.println("[Main] could not scan human models under " + root
                    + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Fills the RGB of transparent texels (alpha &lt; 128) from their nearest
     * opaque neighbour, leaving every alpha byte (and every opaque texel)
     * untouched. Atlas padding / unused texels frequently store black RGB
     * with alpha 0; when the GPU averages them into mipmaps they bleed
     * dark halos into the visible islands (dark seams, near-black head),
     * so the colour is dilated outward before upload instead.
     *
     * <p>Pure helper: no GL/native state, the input array is never mutated
     * and a new array is returned. Multi-source BFS: every opaque texel is
     * a distance-0 source enqueued first (in scan order, which also breaks
     * ties), then each frontier texel copies RGB from the texel that
     * reached it, so colours propagate layer by layer from the nearest
     * source. Defensive: {@code null} input returns {@code null};
     * non-positive dimensions or a buffer shorter than {@code w*h*4}
     * returns an unchanged copy; an all-transparent image has no source
     * and is also returned unchanged (as a copy).</p>
     *
     * @param rgba RGBA8 texels, row-major, length at least {@code w*h*4}
     * @param w    image width in texels
     * @param h    image height in texels
     * @return a new array with dilated RGB, or {@code null} for null input
     */
    static byte[] dilateTransparentTexels(byte[] rgba, int w, int h) {
        if (rgba == null) {
            return null;
        }
        byte[] out = rgba.clone();
        if (w <= 0 || h <= 0) {
            return out;
        }
        long pixelCountLong = (long) w * (long) h;
        if (pixelCountLong > Integer.MAX_VALUE
                || rgba.length < pixelCountLong * 4L) {
            return out;
        }
        int pixelCount = (int) pixelCountLong;
        // FIFO queue holding each pixel at most once (marked when enqueued).
        int[] queue = new int[pixelCount];
        boolean[] filled = new boolean[pixelCount];
        int qHead = 0;
        int qTail = 0;
        for (int i = 0; i < pixelCount; i++) {
            if ((out[i * 4 + 3] & 0xFF) >= 128) {
                filled[i] = true;
                queue[qTail++] = i;
            }
        }
        if (qTail == 0 || qTail == pixelCount) {
            // No opaque source to copy from, or nothing transparent to fill.
            return out;
        }
        while (qHead < qTail) {
            int idx = queue[qHead++];
            int x = idx % w;
            int y = idx / w;
            int src = idx * 4;
            byte r = out[src];
            byte g = out[src + 1];
            byte b = out[src + 2];
            if (x > 0) {
                int n = idx - 1;
                if (!filled[n]) {
                    filled[n] = true;
                    out[n * 4] = r;
                    out[n * 4 + 1] = g;
                    out[n * 4 + 2] = b;
                    queue[qTail++] = n;
                }
            }
            if (x + 1 < w) {
                int n = idx + 1;
                if (!filled[n]) {
                    filled[n] = true;
                    out[n * 4] = r;
                    out[n * 4 + 1] = g;
                    out[n * 4 + 2] = b;
                    queue[qTail++] = n;
                }
            }
            if (y > 0) {
                int n = idx - w;
                if (!filled[n]) {
                    filled[n] = true;
                    out[n * 4] = r;
                    out[n * 4 + 1] = g;
                    out[n * 4 + 2] = b;
                    queue[qTail++] = n;
                }
            }
            if (y + 1 < h) {
                int n = idx + w;
                if (!filled[n]) {
                    filled[n] = true;
                    out[n * 4] = r;
                    out[n * 4 + 1] = g;
                    out[n * 4 + 2] = b;
                    queue[qTail++] = n;
                }
            }
        }
        return out;
    }

    /**
     * Decodes the human model's embedded base-color PNG with STBImage and
     * uploads it as one GL texture (SRGB8_ALPHA8, mipmapped, repeat wrap), flipped
     * vertically on load because glTF UVs are top-left origin and
     * {@link Renderer} passes UVs through unmodified. Transparent-texel RGB
     * is dilated before upload (see {@link #dilateTransparentTexels}) and
     * {@code GL_TEXTURE_MAX_LEVEL} is capped at 3 so deep mips cannot bleed
     * across atlas islands; anisotropic filtering (up to 8x, guarded) keeps
     * grazing-angle texels sharp. Called once from
     * {@link #loadBotMesh()} on the GL thread. Never throws: any failure
     * (no bytes, decode error, missing STB natives) returns 0 and the bots
     * keep rendering with Renderer's built-in white texture.
     *
     * @return the new GL texture id, or 0 if no texture was uploaded
     */
    static int uploadBotBaseColorTexture(byte[] png, Path source) {
        if (png == null || png.length == 0) {
            return 0;
        }
        int texId = 0;
        ByteBuffer pngBuffer = null;
        ByteBuffer pixels = null;
        ByteBuffer dilatedBuffer = null;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer width = stack.mallocInt(1);
            IntBuffer height = stack.mallocInt(1);
            IntBuffer channels = stack.mallocInt(1);
            pngBuffer = MemoryUtil.memAlloc(png.length);
            pngBuffer.put(png);
            pngBuffer.flip();
            STBImage.stbi_set_flip_vertically_on_load(false); // glTF UV origin is top-left; flipping samples atlas filler greys (black-looking head)
            pixels = STBImage.stbi_load_from_memory(pngBuffer, width, height, channels, 4);
            if (pixels == null) {
                System.err.println("[Main] could not decode base-color texture from "
                        + source + ": " + STBImage.stbi_failure_reason()
                        + "; continuing untextured");
                return 0;
            }
            int texW = width.get(0);
            int texH = height.get(0);
            if (texW <= 0 || texH <= 0) {
                System.err.println("[Main] decoded base-color texture from " + source
                        + " has bad dimensions " + texW + "x" + texH
                        + "; continuing untextured");
                return 0;
            }
            // Copy out of the STB-owned buffer, dilate transparent RGB so
            // mips do not bleed black atlas padding, then re-upload from a
            // MemoryUtil direct buffer. Dilation failure falls back to the
            // undilated decoded texels rather than losing the texture.
            ByteBuffer decodedCopy = pixels.duplicate();
            byte[] decoded = new byte[decodedCopy.remaining()];
            decodedCopy.get(decoded);
            byte[] toUpload = decoded;
            try {
                byte[] dilated = dilateTransparentTexels(decoded, texW, texH);
                if (dilated != null && dilated.length == decoded.length) {
                    toUpload = dilated;
                }
            } catch (RuntimeException e) {
                System.err.println("[Main] could not dilate transparent texels of "
                        + "base-color texture from " + source + ": " + e.getMessage()
                        + "; uploading undilated texels");
            }
            dilatedBuffer = MemoryUtil.memAlloc(toUpload.length);
            dilatedBuffer.put(toUpload);
            dilatedBuffer.flip();
            texId = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER,
                    GL11.GL_LINEAR_MIPMAP_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            // Cap mip levels at 3 (was 2): one extra level softens distant
            // blockiness, while still stopping deeper mips averaging whole
            // atlas islands (and their padding) together across seams.
            // (Constant lives in GL12 in LWJGL 3.3.3; glTexParameteri is GL11.)
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 3);
            // Anisotropic filtering (up to 8x) so grazing-angle texels stay
            // sharp instead of smearing along the view direction at range.
            // Guarded: EXT_texture_filter_anisotropic (0x84FE, present in
            // LWJGL 3.3.3 as EXTTextureFilterAnisotropic) is not guaranteed
            // on every GL 3.3 driver, so query the hardware maximum first
            // and silently fall back to plain mip filtering (above) if the
            // query returns nothing usable.
            try {
                float maxAniso = GL11.glGetFloat(
                        EXTTextureFilterAnisotropic.GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT);
                if (maxAniso > 1.0f) {
                    GL11.glTexParameterf(GL11.GL_TEXTURE_2D,
                            EXTTextureFilterAnisotropic.GL_TEXTURE_MAX_ANISOTROPY_EXT,
                            Math.min(8.0f, maxAniso));
                }
            } catch (RuntimeException e) {
                // No anisotropy support: the MAX_LEVEL-capped mip filter
                // set above still applies.
            }
            // SRGB8_ALPHA8 internal format (0x8C43): the GPU converts sRGB
            // texels to linear on sample; Renderer gamma-encodes on output.
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_SRGB8_ALPHA8,
                    texW, texH, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, dilatedBuffer);
            GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            System.out.println("[Main] uploaded bot base-color texture "
                    + texW + "x" + texH + " from " + source);
            return texId;
        } catch (RuntimeException | LinkageError e) {
            if (texId != 0) {
                GL11.glDeleteTextures(texId);
            }
            System.err.println("[Main] could not upload base-color texture from "
                    + source + ": " + e.getMessage() + "; continuing untextured");
            return 0;
        } finally {
            if (dilatedBuffer != null) {
                MemoryUtil.memFree(dilatedBuffer);
            }
            if (pixels != null) {
                STBImage.stbi_image_free(pixels);
            }
            if (pngBuffer != null) {
                MemoryUtil.memFree(pngBuffer);
            }
        }
    }

    /** First regular {@code *.glb} under {@code root} (recursive, path-sorted), or null. */
    private static Path findFirstGlb(Path root) {
        if (root == null || !Files.isDirectory(root)) {
            return null;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".glb"))
                    .sorted(Comparator.comparing((Path p) -> p.toString()))
                    .findFirst()
                    .orElse(null);
        } catch (IOException | RuntimeException e) {
            System.err.println("[Main] could not scan human models under " + root
                    + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Builds the {@link AnimationPlayer} for a loaded human GLB: node&rarr;bone
     * mapping from the skin's joints (clip channels are node-indexed), all
     * embedded clips registered, and bind locals captured from an instance
     * so the procedural fallback poses (e.g. crouch, which the KayKit pack
     * has no clip for) compose over the bind pose. Never throws: on failure
     * an empty player is returned and every state uses the procedural pose.
     */
    static AnimationPlayer buildAnimationPlayer(Path glb, Skeleton template) {
        AnimationPlayer player = new AnimationPlayer();
        try {
            byte[] bytes = Files.readAllBytes(glb);
            player.setNodeToBone(AnimationPlayer.parseGlbJointBoneNames(bytes));
            player.registerClips(AnimationPlayer.parseGlbAnimations(bytes));
            if (template != null) {
                player.captureBindPose(template.instantiate());
            }
        } catch (IOException | RuntimeException e) {
            System.err.println("[Main] could not load animation clips from " + glb
                    + ": " + e.getMessage() + "; using procedural poses");
        }
        return player;
    }

    /**
     * Builds the unit-cube mesh for the first-person fist viewmodel (drawn
     * twice per frame: knuckle box + forearm, scaled differently in the
     * model matrix). Normals are left null so {@link Renderer.Mesh}
     * computes them. Failure only costs the viewmodel, never the game.
     */
    private void createFistMesh() {
        try {
            float s = 0.5f;
            float[] pos = {
                    -s, -s, -s,   s, -s, -s,   s,  s, -s,  -s,  s, -s,
                    -s, -s,  s,   s, -s,  s,   s,  s,  s,  -s,  s,  s,
            };
            // Outward-facing winding (CCW from outside) so computeNormals
            // yields outward normals and back-face culling keeps exteriors.
            int[] idx = {
                    0, 2, 1, 0, 3, 2,
                    4, 5, 6, 4, 6, 7,
                    0, 5, 4, 0, 1, 5,
                    3, 6, 2, 3, 7, 6,
                    0, 7, 3, 0, 4, 7,
                    1, 6, 5, 1, 2, 6,
            };
            fistMesh = new Renderer.Mesh(pos, null, idx);
        } catch (RuntimeException e) {
            fistMesh = null;
            System.err.println("[Main] could not create fist viewmodel mesh: "
                    + e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // GLFW callbacks -> Input state
    // ------------------------------------------------------------------

    private void setupCallbacks() {
        keyCallback = glfwSetKeyCallback(window, (win, key, scancode, action, mods) -> {
            if (key >= 0 && key < Input.keys.length) {
                Input.keys[key] = action != GLFW_RELEASE;
            }
            refreshNamedKeys();

            if (key == GLFW_KEY_ESCAPE && action == GLFW_PRESS) {
                if (Input.mouseCaptured) {
                    // First ESC: hand the cursor back (e.g. to open a menu).
                    setMouseCaptured(false);
                } else {
                    // Second ESC (mouse already free): quit.
                    requestQuit();
                }
            }
        });

        cursorPosCallback = glfwSetCursorPosCallback(window, (win, xpos, ypos) -> {
            if (Input.mouseCaptured) {
                if (!Input.firstMouse) {
                    Input.mouseDX += xpos - Input.lastMouseX;
                    Input.mouseDY += ypos - Input.lastMouseY;
                } else {
                    Input.firstMouse = false;
                }
            }
            Input.mouseX = xpos;
            Input.mouseY = ypos;
            Input.lastMouseX = xpos;
            Input.lastMouseY = ypos;
            syncMouseMirrors();
        });

        mouseButtonCallback = glfwSetMouseButtonCallback(window, (win, button, action, mods) -> {
            boolean wasMouseCaptured = Input.mouseCaptured;
            if (button >= 0 && button < Input.mouseButtons.length) {
                Input.mouseButtons[button] = action != GLFW_RELEASE;
            }
            syncMouseMirrors();

            // Clicking the window while uncaptured re-captures the mouse;
            // that click must not also fire a shot (wasMouseCaptured is false).
            if (action == GLFW_PRESS && !Input.mouseCaptured) {
                setMouseCaptured(true);
            } else if (action == GLFW_PRESS && wasMouseCaptured
                    && button == GLFW_MOUSE_BUTTON_LEFT) {
                tryPlayerMelee();
            }
        });

        scrollCallback = glfwSetScrollCallback(window, (win, xoffset, yoffset) -> {
            Input.scrollX += xoffset;
            Input.scrollY += yoffset;
            syncMouseMirrors();
        });

        framebufferSizeCallback = glfwSetFramebufferSizeCallback(window, (win, width, height) -> {
            framebufferWidth = width;
            framebufferHeight = height;
            if (width > 0 && height > 0) {
                GL11.glViewport(0, 0, width, height);
            }
            syncGameStateSize();
        });

        windowSizeCallback = glfwSetWindowSizeCallback(window, (win, width, height) -> {
            windowWidth = width;
            windowHeight = height;
            syncGameStateSize();
        });
    }

    /** Rebuild every named key/action alias (Input and Main mirrors) from keys[]. */
    private static void refreshNamedKeys() {
        Input.forward = Input.keyW = (keyW = Input.keys[GLFW_KEY_W]);
        Input.back = Input.keyS = (keyS = Input.keys[GLFW_KEY_S]);
        Input.left = Input.keyA = (keyA = Input.keys[GLFW_KEY_A]);
        Input.right = Input.keyD = (keyD = Input.keys[GLFW_KEY_D]);
        Input.jump = Input.keySpace = (keySpace = Input.keys[GLFW_KEY_SPACE]);
        Input.escape = Input.keyEscape = (keyEscape = Input.keys[GLFW_KEY_ESCAPE]);
        Input.keyLeftShift = (keyLeftShift = Input.keys[GLFW_KEY_LEFT_SHIFT]);
        Input.keyRightShift = (keyRightShift = Input.keys[GLFW_KEY_RIGHT_SHIFT]);
        Input.sprint = (sprint = Input.keyLeftShift || Input.keyRightShift);
        Input.crouch = (crouch = Input.keys[GLFW_KEY_LEFT_CONTROL]
                || Input.keys[GLFW_KEY_RIGHT_CONTROL]);
        Input.reload = (reload = Input.keys[GLFW_KEY_R]);
        Input.drop = (drop = Input.keys[GLFW_KEY_G]);
        Input.toggleView = (toggleView = Input.keys[GLFW_KEY_V]);
        Input.ability1 = (ability1 = Input.keys[GLFW_KEY_Q]);
        Input.ability2 = (ability2 = Input.keys[GLFW_KEY_E]);
        Input.ability3 = (ability3 = Input.keys[GLFW_KEY_C]);
        Input.ultimate = (ultimate = Input.keys[GLFW_KEY_X]);
        syncDerivedAxes();
    }

    /** Recompute move axes from keys[] and mirror them onto Main and Input. */
    private static void syncDerivedAxes() {
        float strafe = Input.getMoveX();
        float fwd = Input.getMoveY();
        Input.moveX = Input.strafeAxis = strafe;
        Input.moveY = Input.forwardAxis = fwd;
        Main.moveX = Main.strafeAxis = strafe;
        Main.moveY = Main.forwardAxis = fwd;
    }

    /** Copy scalar mouse state from Input (canonical) onto both Input aliases and Main mirrors. */
    private static void syncMouseMirrors() {
        Input.mouseDeltaX = Input.mouseDX;
        Input.mouseDeltaY = Input.mouseDY;
        Input.mouseLeft = Input.mouseButtons[GLFW_MOUSE_BUTTON_LEFT];
        Input.mouseRight = Input.mouseButtons[GLFW_MOUSE_BUTTON_RIGHT];
        Input.mouseMiddle = Input.mouseButtons[GLFW_MOUSE_BUTTON_MIDDLE];

        Main.mouseX = Input.mouseX;
        Main.mouseY = Input.mouseY;
        Main.mouseDX = Input.mouseDX;
        Main.mouseDY = Input.mouseDY;
        Main.mouseDeltaX = Input.mouseDX;
        Main.mouseDeltaY = Input.mouseDY;
        Main.scrollX = Input.scrollX;
        Main.scrollY = Input.scrollY;
        Main.mouseLeft = Input.mouseLeft;
        Main.mouseRight = Input.mouseRight;
        Main.mouseMiddle = Input.mouseMiddle;
        Main.mouseCaptured = Input.mouseCaptured;
    }

    private void syncGameStateSize() {
        if (gameState != null) {
            gameState.framebufferWidth = framebufferWidth;
            gameState.framebufferHeight = framebufferHeight;
            gameState.width = framebufferWidth;
            gameState.height = framebufferHeight;
            gameState.windowWidth = windowWidth;
            gameState.windowHeight = windowHeight;
        }
    }

    /**
     * Captures or releases the mouse. Capture also enables raw motion
     * (unaccelerated mouse look) where the platform supports it.
     */
    public void setMouseCaptured(boolean captured) {
        Input.mouseCaptured = captured;
        // Swallow the accumulated delta so (re-)capture causes no jump.
        Input.mouseDX = 0.0;
        Input.mouseDY = 0.0;
        Input.firstMouse = true;
        syncMouseMirrors();

        if (window != NULL) {
            glfwSetInputMode(window, GLFW_CURSOR,
                    captured ? GLFW_CURSOR_DISABLED : GLFW_CURSOR_NORMAL);
            if (captured) {
                glfwSetInputMode(window, GLFW_RAW_MOUSE_MOTION, GLFW_TRUE);
            }
        }
    }

    /** Asks the loop to stop and asks GLFW to close the window. */
    public void requestQuit() {
        quitRequested = true;
        if (gameState != null) {
            gameState.running = false;
        }
        if (window != NULL) {
            glfwSetWindowShouldClose(window, true);
        }
    }

    // ------------------------------------------------------------------
    // Main loop: fixed-timestep updates, one render per frame
    // ------------------------------------------------------------------

    private void loop() {
        double lastTime = glfwGetTime();
        float accumulator = 0.0f;

        while (!glfwWindowShouldClose(window) && gameState != null && gameState.running) {
            glfwPollEvents();

            double now = glfwGetTime();
            double frameTime = now - lastTime;
            lastTime = now;
            if (frameTime < 0.0) {
                frameTime = 0.0;
            }

            // Minimised / zero-sized window: draw nothing, accrue nothing.
            if (framebufferWidth <= 0 || framebufferHeight <= 0) {
                accumulator = 0.0f;
                continue;
            }

            accumulator += (float) Math.min(frameTime, MAX_FRAME_TIME);

            while (accumulator >= FIXED_DT && gameState.running) {
                update(FIXED_DT);
                accumulator -= FIXED_DT;
            }
            if (gameState == null || !gameState.running || glfwWindowShouldClose(window)) {
                break;
            }

            render();

            if (frameTime > 0.0) {
                float instantFps = (float) (1.0 / frameTime);
                currentFps = currentFps <= 0.0f
                        ? instantFps
                        : currentFps * 0.9f + instantFps * 0.1f;
            }
        }
    }

    private void update(float dt) {
        if (gameState != null) {
            gameState.dt = dt;
            gameState.elapsedTime += dt;
            gameState.frame++;
        }

        // Axes must reflect the key state as of this step.
        refreshNamedKeys();

        float prevPlayerX = 0.0f;
        float prevPlayerZ = 0.0f;
        boolean hasPrevPlayerPos = false;
        if (player != null) {
            prevPlayerX = player.x;
            prevPlayerZ = player.z;
            hasPrevPlayerPos = true;
            // Player consumes the accumulated mouse delta and the named
            // Input keys; Main zeroes the delta right after this (below).
            player.update(dt,
                    (float) Input.mouseDX, (float) Input.mouseDY,
                    Input.forward, Input.back, Input.left, Input.right,
                    Input.jump, Input.sprint);
        }
        if (bots != null && player != null) {
            // Bots target the player's AABB centre; Player tracks the eye,
            // roughly half an eye-height above the centre when standing.
            playerPos[0] = player.x;
            playerPos[1] = player.y - Player.EYE_HEIGHT * 0.5f;
            playerPos[2] = player.z;
            bots.update(dt, playerPos, (damage, source, distance) -> {
                if (player != null) {
                    player.damage(Math.round(damage));
                }
            });
            // Bot fire sounds at the shooter's (positional) muzzle position.
            // Draining also keeps Bots' pending shot list from growing forever.
            for (Bots.ShotEvent shot : bots.drainShotEvents()) {
                Audio.playShot(shot.fromX, shot.fromY, shot.fromZ);
            }
            // Bot fist swings: positional whoosh plus the hit-confirm beep
            // on a connect.
            for (Bots.MeleeEvent swing : bots.drainMeleeEvents()) {
                Audio.playThump(swing.x, swing.y, swing.z);
                if (swing.hitPlayer) {
                    Audio.playHit(swing.x, swing.y, swing.z);
                }
            }
        }
        if (player != null && !player.isAlive()) {
            player.respawn();
        }
        // Fist-melee clocks: punch cooldown and the viewmodel thrust timer.
        if (playerMeleeCooldown > 0.0f) {
            playerMeleeCooldown = Math.max(0.0f, playerMeleeCooldown - dt);
        }
        fistAnimTimer += dt;
        updatePlayerPunchImpact(dt);
        updateFootsteps(dt, prevPlayerX, prevPlayerZ, hasPrevPlayerPos);

        // Mouse delta / scroll are per-step quantities: the first fixed
        // step of a frame consumed them above, later steps see zero. If a
        // frame ran zero steps, the delta simply carries to the next step.
        Input.clearFrameMouse();
    }

    /**
     * One player bare-fist punch (the default weapon), fired from the
     * mouse-button callback on a left-button press while the mouse is
     * captured (GLFW callbacks run on this thread via {@code glfwPollEvents},
     * so {@link Audio} stays on its init thread). The ray starts at the
     * player eye and follows the look direction derived from yaw/pitch:
     * {@code (-sin yaw * cos pitch, sin pitch, -cos yaw * cos pitch)}
     * (exactly {@code Player.getForwardX/Y/Z()} and the forward vector in
     * {@link #buildViewMatrix(float[], Player)}), resolved by
     * {@code Bots.tryMelee} (ray vs bot AABBs within
     * {@code Bots.MELEE_RANGE}, {@code Bots.PLAYER_MELEE_DAMAGE} damage).
     * Punches are rate-limited by {@link #PLAYER_MELEE_COOLDOWN} and start
     * the fist viewmodel thrust every swing; {@code Audio.playWhoosh()} plays
     * at swing start and {@code Audio.playThump()} lands at the impact
     * fraction ({@link #PLAYER_PUNCH_IMPACT_DELAY} after the swing) only if
     * the punch connected, together with the camera pitch kick.
     */
    private void tryPlayerMelee() {
        if (player == null || bots == null || !player.isAlive()
                || playerMeleeCooldown > 0.0f) {
            return;
        }
        playerMeleeCooldown = PLAYER_MELEE_COOLDOWN;
        fistAnimTimer = 0.0f;

        shootOrigin[0] = player.x;
        shootOrigin[1] = player.y;
        shootOrigin[2] = player.z;
        shootDirection[0] = player.getForwardX();
        shootDirection[1] = player.getForwardY();
        shootDirection[2] = player.getForwardZ();

        Bots.ShotResult result = bots.tryMelee(shootOrigin, shootDirection);
        // Whoosh at swing start; thump + camera kick deferred to impact.
        Audio.playWhoosh();
        playerPunchImpactHit = result != null && result.isHit();
        playerPunchImpactTimer = PLAYER_PUNCH_IMPACT_DELAY;
    }

    /**
     * Player punch impact timer: at {@link #PLAYER_PUNCH_IMPACT_DELAY} after
     * the swing, plays the thump if the punch connected and kicks the camera
     * pitch via {@link Player#addPunchKick()} (read back in
     * {@link #buildViewMatrix} through {@link Player#getCameraPitchKick()}).
     */
    private void updatePlayerPunchImpact(float dt) {
        if (playerPunchImpactTimer < 0.0f) {
            return;
        }
        playerPunchImpactTimer -= dt;
        if (playerPunchImpactTimer > 0.0f) {
            return;
        }
        playerPunchImpactTimer = -1.0f;
        boolean hit = playerPunchImpactHit;
        playerPunchImpactHit = false;
        if (hit) {
            Audio.playThump();
        }
        if (player != null) {
            player.addPunchKick();
        }
    }

    /**
     * Footstep timer: plays a speed-scaled
     * {@link Audio#playFootstepThump(float)} every
     * {@link #FOOTSTEP_INTERVAL_SECONDS} while the player is grounded and
     * actually displaced this step (position delta, so pushing against the
     * arena wall or a respawn teleport does not count as moving). The timer
     * resets to 0 while airborne/stationary, so the first step plays at once.
     * {@code speedNorm} is {@link Player#getSpeedNorm()} (actual speed over
     * walk speed, clamped 0..1; {@link Audio} clamps again internally).
     */
    private void updateFootsteps(float dt, float prevX, float prevZ, boolean hasPrevPos) {
        if (player == null || !hasPrevPos || !(dt > 0.0f)) {
            footstepTimer = 0.0f;
            return;
        }
        float dx = player.x - prevX;
        float dz = player.z - prevZ;
        float distSq = dx * dx + dz * dz;
        // > 1e-8: moved at all. <= 1: not a teleport (max real step here is
        // sprint 9.52 m/s * FIXED_DT ~= 0.16 m).
        boolean movingGrounded = player.grounded && distSq > 1e-8f && distSq <= 1.0f;
        if (!movingGrounded) {
            footstepTimer = 0.0f;
            return;
        }
        footstepTimer -= dt;
        if (footstepTimer <= 0.0f) {
            Audio.playFootstepThump(player.getSpeedNorm());
            footstepTimer = FOOTSTEP_INTERVAL_SECONDS;
        }
    }

    void render() {
        syncGameStateSize();

        // Hud.render() (NanoVG) disables GL_DEPTH_TEST at frame end; ensure
        // depth writes and depth testing are active before clearing and 3D draws.
        GL11.glEnable(GL11.GL_DEPTH_TEST);
        GL11.glDepthMask(true);
        GL11.glClearColor(0.05f, 0.07f, 0.10f, 1.0f);
        GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);

        float aspect = framebufferHeight > 0
                ? (float) framebufferWidth / (float) framebufferHeight
                : (16.0f / 9.0f);
        buildProjectionMatrix(projectionMatrix, aspect);
        Renderer.setProjectionMatrix(projectionMatrix);

        if (player != null) {
            buildViewMatrix(viewMatrix, player);
            Renderer.setViewMatrix(viewMatrix);
        } else {
            Renderer.setViewMatrix(Renderer.identityMatrix());
        }
        Renderer.renderGroundGrid();

        // Each living bot once per frame, on the ground, facing the player.
        // Skinned path: pose the bot's own Skeleton from its Bots-side
        // animation state and draw with renderSkinned. Dead bots linger
        // briefly (death clip, then sinking) while Bots keeps them listed.
        // Contact shadows: per alive bot, a soft blob is drawn at its feet
        // (Renderer.renderShadowBlob) BEFORE the bot's own draw below, so
        // the bot grounds onto the grid instead of floating. The blob's
        // matrix is a plain translate/scale (see buildShadowBlobMatrix);
        // Renderer restores all GL state it overrides, so the bot and fist
        // draws after it are unaffected.
        if (botMesh != null && bots != null) {
            if (skeletonTemplate != null) {
                // Drop per-bot state of bots that have left the list (new wave),
                // pruned by identity set (Bot keys are identity-keyed above).
                Set<Bots.Bot> presentBots =
                        Collections.newSetFromMap(new IdentityHashMap<>());
                presentBots.addAll(bots.bots());
                botSkeletons.keySet().removeIf(b -> !presentBots.contains(b));
                prevPoseByBot.keySet().removeIf(b -> !presentBots.contains(b));
                lastAnimStateByBot.keySet().removeIf(b -> !presentBots.contains(b));
                stateSinceNanosByBot.keySet().removeIf(b -> !presentBots.contains(b));
                lastAnimTimeByBot.keySet().removeIf(b -> !presentBots.contains(b));
            }
            for (Bots.Bot bot : bots.bots()) {
                if (!bot.isAlive() && (skeletonTemplate == null
                        || bot.deathTime >= Bots.CORPSE_LINGER_SECONDS)) {
                    continue;
                }
                // Contact shadow at the feet, before this bot's draw (alive
                // bots only: a sinking corpse should not keep a ground blob).
                if (bot.isAlive()) {
                    buildShadowBlobMatrix(botShadowMatrix, bot);
                    Renderer.renderShadowBlob(botShadowMatrix);
                }
                float modelScale = skeletonTemplate != null ? SKINNED_MODEL_SCALE : 1.0f;
                float yawOffset = botMeshIsHuman ? BOT_YAW_OFFSET : 0.0f;
                buildBotModelMatrix(botModelMatrix, bot, player, modelScale, yawOffset);
                if (skeletonTemplate != null) {
                    Skeleton skeleton = botSkeletons.computeIfAbsent(bot,
                            b -> skeletonTemplate.instantiate());
                    String state = bot.animState != null
                            ? bot.animState : AnimationPlayer.STATE_IDLE;
                    // Pose crossfade on state transitions (avoids pops): on the
                    // frame a bot's state changes, capture its skeleton BEFORE
                    // posing (it still holds last frame's final, possibly blended,
                    // pose) as the blend-from snapshot, and keep that snapshot
                    // stable for the whole 0.12 s window (capturePose is intended
                    // per-transition, not per frame). First sighting of a bot is
                    // not a transition: no snapshot, no blend from bind pose.
                    long nowNanos = System.nanoTime();
                    String lastState = lastAnimStateByBot.get(bot);
                    Float lastAnimTime = lastAnimTimeByBot.get(bot);
                    // Same-state retrigger (re-punch / re-shot): animTime
                    // regresses when the one-shot restarts - blend from the
                    // held end pose instead of snapping to the clip start.
                    boolean retriggered = lastAnimTime != null
                            && bot.animTime < lastAnimTime - 0.05f
                            && (AnimationPlayer.STATE_MELEE.equals(state)
                                || AnimationPlayer.STATE_GUNFIRE.equals(state)
                                || AnimationPlayer.STATE_HIT.equals(state)
                                || AnimationPlayer.STATE_DEATH.equals(state));
                    boolean stateChanged = lastState != null && !lastState.equals(state);
                    if ((stateChanged || retriggered) && animationPlayer != null) {
                        prevPoseByBot.put(bot, animationPlayer.capturePose(skeleton));
                    }
                    if (!state.equals(lastState) || retriggered) {
                        lastAnimStateByBot.put(bot, state);
                        stateSinceNanosByBot.put(bot, nowNanos);
                    }
                    lastAnimTimeByBot.put(bot, bot.animTime);
                    applyAnimState(state, bot.animTime, bot.animSpeedNorm, skeleton);
                    if (animationPlayer != null) {
                        AnimationPlayer.PoseSnapshot fromPose = prevPoseByBot.get(bot);
                        Long sinceNanos = stateSinceNanosByBot.get(bot);
                        if (fromPose != null && sinceNanos != null) {
                            float alpha = (nowNanos - sinceNanos) / (float) POSE_BLEND_NANOS;
                            alpha = Math.max(0.0f, Math.min(1.0f, alpha));
                            if (alpha < 1.0f) {
                                animationPlayer.blendPose(skeleton, fromPose, alpha);
                            } else {
                                prevPoseByBot.remove(bot);
                            }
                        }
                    }
                    skeleton.computeJointMatrices(jointMatrices);
                    Renderer.setActiveTexture(botTextureId);
                    Renderer.renderSkinned(botMesh, skeleton, jointMatrices,
                            botModelMatrix, 1.0f, 1.0f, 1.0f);
                    // Held-gun prop while firing/reloading/crouched: attached to
                    // the posed right handslot/hand bone when available so it tracks
                    // the arm instead of floating across the head.
                    if (bot.isAlive() && fistMesh != null
                            && (AnimationPlayer.STATE_GUNFIRE.equals(state)
                                || AnimationPlayer.STATE_RELOAD.equals(state)
                                || AnimationPlayer.STATE_CROUCH.equals(state))) {
                        buildBotGunModelMatrix(skeleton, botModelMatrix,
                                handWorldMatrix, gunOffsetMatrix, gunLocalMatrix, gunModelMatrix);
                        Renderer.setActiveTexture(0);
                        Renderer.render(fistMesh, gunModelMatrix, 0.16f, 0.16f, 0.18f);
                        if (botTextureId != 0) {
                            Renderer.setActiveTexture(botTextureId);
                        }
                    }
                } else {
                    Renderer.render(botMesh, botModelMatrix);
                }
            }
            // Restore the default texture so later draws (fist viewmodel)
            // do not sample the bot texture.
            if (botTextureId != 0) {
                Renderer.setActiveTexture(0);
            }
        }

        // First-person bare fist, bottom-right of the camera.
        if (player != null) {
            renderFistViewmodel(player);
        }

        if (player != null) {
            Audio.setListenerPosition(player.x, player.y, player.z);
        }

        Hud.render(player != null ? player.health : 100.0f,
                bots != null ? bots.waveNumber() : 0,
                bots != null ? bots.aliveCount() : 0,
                currentFps);
        glfwSwapBuffers(window);
    }

    /** Standard OpenGL perspective matrix, column-major float[16]. */
    static void buildProjectionMatrix(float[] m, float aspect) {
        float f = (float) (1.0 / Math.tan(Math.toRadians(FOV_Y_DEGREES * 0.5)));
        Arrays.fill(m, 0.0f);
        m[0] = f / aspect;
        m[5] = f;
        m[10] = (FAR_PLANE + NEAR_PLANE) / (NEAR_PLANE - FAR_PLANE);
        m[11] = -1.0f;
        m[14] = (2.0f * FAR_PLANE * NEAR_PLANE) / (NEAR_PLANE - FAR_PLANE);
    }

    /**
     * View matrix (column-major float[16]) for the face-style camera Player
     * describes: eye at (x, y, z), yaw 0 facing -Z, forward XZ =
     * (-sin yaw, -cos yaw), right XZ = (cos yaw, -sin yaw), positive pitch
     * looking up. Rows are right / up = right x forward / -forward, with
     * the usual -axis.x-eye translation column. Camera weight comes from
     * Player: {@link Player#getCameraBobY()} is added to the eye height and
     * {@link Player#getCameraPitchKick()} (a downward dip, kicked in at
     * punch impact by {@link #updatePlayerPunchImpact}) is added to pitch.
     */
    private static void buildViewMatrix(float[] m, Player p) {
        float eyeY = p.y + p.getCameraBobY();
        float pitch = p.pitch + p.getCameraPitchKick();
        float sinYaw = (float) Math.sin(p.yaw);
        float cosYaw = (float) Math.cos(p.yaw);
        float sinPitch = (float) Math.sin(pitch);
        float cosPitch = (float) Math.cos(pitch);

        // Forward (unit), right (unit, horizontal), up = right x forward.
        float fx = -sinYaw * cosPitch;
        float fy = sinPitch;
        float fz = -cosYaw * cosPitch;
        float rx = cosYaw;
        float ry = 0.0f;
        float rz = -sinYaw;
        float ux = ry * fz - rz * fy;
        float uy = rz * fx - rx * fz;
        float uz = rx * fy - ry * fx;

        m[0] = rx;  m[1] = ux;  m[2] = -fx; m[3] = 0.0f;
        m[4] = ry;  m[5] = uy;  m[6] = -fy; m[7] = 0.0f;
        m[8] = rz;  m[9] = uz;  m[10] = -fz; m[11] = 0.0f;
        m[12] = -(rx * p.x + ry * eyeY + rz * p.z);
        m[13] = -(ux * p.x + uy * eyeY + uz * p.z);
        m[14] = fx * p.x + fy * eyeY + fz * p.z;
        m[15] = 1.0f;
    }

    /**
     * Model matrix (column-major float[16]) for one bot: translation to the
     * bot's feet ({@code bot.x, bot.feetY(), bot.z} — {@code Bot.x/y/z} is the
     * AABB centre, and the placeholder mesh origin is at its feet, y in
     * [0, ~1.77], so this puts it on the ground) composed with a yaw rotation
     * that faces the player. The yaw is recomputed from bot&rarr;player here
     * (same atan2 form {@code Bots.update} uses to maintain {@code bot.yaw},
     * which is the fallback when there is no player or the bot coincides
     * with the player). Rotation about Y by yaw maps a mesh modelled facing
     * -Z onto forward {@code (-sin yaw, -cos yaw)} and right
     * {@code (cos yaw, -sin yaw)} — the shared Player/Bots yaw convention
     * (yaw 0 faces -Z). {@code yawOffset} is added before building the
     * matrix: human-pack meshes face local +Z (see {@link #BOT_YAW_OFFSET}),
     * so they pass {@code Math.PI}, which maps local +Z
     * {@code (sin yawTotal, 0, cos yawTotal)} onto the bot&rarr;player
     * direction; the -Z-facing placeholder passes 0 and is unchanged.
     */
    static void buildBotModelMatrix(float[] m, Bots.Bot bot, Player target,
                                            float modelScale, float yawOffset) {
        float yaw = bot.yaw;
        if (target != null) {
            float dx = target.x - bot.x;
            float dz = target.z - bot.z;
            if (dx * dx + dz * dz > 1e-12f) {
                yaw = (float) Math.atan2(-dx, -dz);
            }
        }
        yaw += yawOffset;
        float sinYaw = (float) Math.sin(yaw);
        float cosYaw = (float) Math.cos(yaw);
        float feetY = bot.feetY();
        if (!bot.isAlive() && Float.isFinite(bot.deathTime)) {
            // Death linger: hold the death pose, then sink the corpse into
            // the ground over the last stretch of the linger (Bots removes
            // it at CORPSE_LINGER_SECONDS, i.e. once fully sunk).
            float t = (bot.deathTime - 1.0f) / 0.6f;
            t = t < 0.0f ? 0.0f : Math.min(t, 1.0f);
            float smooth = t * t * (3.0f - 2.0f * t);
            feetY -= smooth * Bots.BOT_HEIGHT;
        }

        m[0] = cosYaw * modelScale;  m[1] = 0.0f;               m[2] = -sinYaw * modelScale; m[3] = 0.0f;
        m[4] = 0.0f;                 m[5] = modelScale;         m[6] = 0.0f;                 m[7] = 0.0f;
        m[8] = sinYaw * modelScale;  m[9] = 0.0f;               m[10] = cosYaw * modelScale; m[11] = 0.0f;
        m[12] = bot.x;               m[13] = feetY;             m[14] = bot.z;               m[15] = 1.0f;
    }

    /**
     * Builds the world model matrix for a bot's held-gun box, attached to
     * {@code handslot.r} (barrel along +X in KayKit handslot space) when
     * present on {@code skeleton}, otherwise placed at chest/hand height.
     */
    static void buildBotGunModelMatrix(Skeleton skeleton, float[] botModelMatrix,
                                       float[] handWorldScratch, float[] offsetScratch,
                                       float[] localScratch, float[] outModelMatrix) {
        if (skeleton != null && skeleton.copyWorldMatrix("handslot.r", handWorldScratch)) {
            Arrays.fill(offsetScratch, 0.0f);
            offsetScratch[0] = 0.48f;
            offsetScratch[5] = 0.11f;
            offsetScratch[10] = 0.08f;
            offsetScratch[12] = 0.16f;
            offsetScratch[13] = 0.04f;
            offsetScratch[14] = 0.0f;
            offsetScratch[15] = 1.0f;
            Skeleton.multiply(handWorldScratch, 0, offsetScratch, 0, localScratch, 0);
            Skeleton.multiply(botModelMatrix, 0, localScratch, 0, outModelMatrix, 0);
            return;
        }
        Arrays.fill(localScratch, 0.0f);
        localScratch[0] = 0.08f;
        localScratch[5] = 0.11f;
        localScratch[10] = 0.48f;
        localScratch[12] = -0.27f;
        localScratch[13] = 0.96f;
        localScratch[14] = 0.56f;
        localScratch[15] = 1.0f;
        Skeleton.multiply(botModelMatrix, 0, localScratch, 0, outModelMatrix, 0);
    }

    /**
     * Column-major model matrix for a bot's contact-shadow blob:
     * {@code translate(bot.x, 0.02, bot.z) · scale(1.2, 1, 1.2)}.
     * Renderer’s blob quad is 1×1 m in XZ centred at the origin, so the
     * 1.2 scale makes a ~1.2 m ground blob under the bot; the fixed
     * y = 0.02 (just above the y = 0 ground grid, avoiding z-fighting)
     * keeps the blob on the ground regardless of the bot’s feetY, and the
     * blob is radially symmetric so no yaw is needed.
     */
    static void buildShadowBlobMatrix(float[] m, Bots.Bot bot) {
        float s = 1.2f;
        m[0] = s;     m[1] = 0.0f;  m[2] = 0.0f;  m[3] = 0.0f;
        m[4] = 0.0f;  m[5] = 1.0f;  m[6] = 0.0f;  m[7] = 0.0f;
        m[8] = 0.0f;  m[9] = 0.0f;  m[10] = s;    m[11] = 0.0f;
        m[12] = bot.x; m[13] = 0.02f; m[14] = bot.z; m[15] = 1.0f;
    }

    /**
     * Poses {@code skeleton} for one bot animation {@code state} (a Bots-side
     * {@code AnimationPlayer.STATE_*} name, already selected and clocked by
     * {@code Bots.update}). Prefers the human pack's authored clips by their
     * exact clip names (several, e.g. {@code Unarmed_Melee_Attack_Punch_A} and
     * {@code 1H_Ranged_Shoot}, do not fuzzy-match the canonical state names);
     * anything without a matching clip falls through to
     * {@link AnimationPlayer#applyState} (canonical clip lookup, then the
     * procedural pose — crouch has no pack clip, so it is procedural).
     * Looping states sample cyclically; one-shot states clamp at the end.
     * After a successful clip/applyState pose, run/walk/melee states get the
     * weight overlay ({@code AnimationPlayer.applyWeightOverlay}) so locomotion
     * and punch poses carry extra body weight on top of the sampled pose.
     *
     * @return true if a clip was sampled, false for a procedural pose
     */
    boolean applyAnimState(String state, float time, float speedNorm,
                                   Skeleton skeleton) {
        return applyAnimStateWithPlayer(animationPlayer, state, time, speedNorm, skeleton);
    }

    static boolean applyAnimStateWithPlayer(AnimationPlayer player, String state,
                                            float time, float speedNorm,
                                            Skeleton skeleton) {
        if (player == null || skeleton == null || state == null) {
            return false;
        }
        String[] candidates;
        boolean loop;
        switch (state) {
            case AnimationPlayer.STATE_MELEE -> {
                candidates = new String[] {
                        "Unarmed_Melee_Attack_Punch_A", "Unarmed_Melee_Attack_Punch_B",
                        AnimationPlayer.STATE_MELEE};
                loop = false;
            }
            case AnimationPlayer.STATE_GUNFIRE -> {
                candidates = new String[] {
                        "1H_Ranged_Shoot", "1H_Ranged_Shooting",
                        AnimationPlayer.STATE_GUNFIRE};
                loop = false;
            }
            case AnimationPlayer.STATE_RELOAD -> {
                candidates = new String[] {
                        "1H_Ranged_Reload", AnimationPlayer.STATE_RELOAD};
                loop = false;
            }
            case AnimationPlayer.STATE_DEATH -> {
                candidates = new String[] {
                        "Death_A", "Death_B", AnimationPlayer.STATE_DEATH};
                loop = false;
            }
            case AnimationPlayer.STATE_HIT -> {
                candidates = new String[] {"Hit_A", "Hit_B", AnimationPlayer.STATE_HIT};
                loop = false;
            }
            case AnimationPlayer.STATE_JUMP -> {
                candidates = new String[] {
                        "Jump_Full_Short", "Jump_Idle", AnimationPlayer.STATE_JUMP};
                loop = false;
            }
            case AnimationPlayer.STATE_IDLE -> {
                candidates = new String[] {
                        "Idle", "Unarmed_Idle", AnimationPlayer.STATE_IDLE};
                loop = true;
            }
            case AnimationPlayer.STATE_WALK -> {
                candidates = new String[] {
                        "Walking_A", "Walking_B", "Walking_C", AnimationPlayer.STATE_WALK};
                loop = true;
            }
            case AnimationPlayer.STATE_RUN -> {
                candidates = new String[] {
                        "Running_A", "Running_B", AnimationPlayer.STATE_RUN};
                loop = true;
            }
            default -> {
                // Crouch and anything unforeseen: canonical lookup inside
                // applyState, then the procedural pose.
                candidates = new String[] {state};
                loop = true;
            }
        }
        for (String name : candidates) {
            AnimationPlayer.Clip clip = player.getClip(name);
            if (clip != null) {
                boolean posed = player.applyClip(clip, time, skeleton, loop);
                if (posed) {
                    applyWeightOverlayIfNeeded(player, state, time, speedNorm, skeleton);
                }
                return posed;
            }
        }
        boolean posed = player.applyState(state, time, speedNorm, skeleton);
        // applyState poses either way (clip or procedural); false only means
        // the pose was procedural, so the overlay still applies on top of it.
        applyWeightOverlayIfNeeded(player, state, time, speedNorm, skeleton);
        return posed;
    }

    /**
     * Weight overlay for the locomotion/punch states, applied on top of the
     * pose just sampled by {@link #applyAnimState}. Other states are untouched.
     */
    private static void applyWeightOverlayIfNeeded(AnimationPlayer player, String state,
                                                   float time, float speedNorm,
                                                   Skeleton skeleton) {
        if (AnimationPlayer.STATE_RUN.equals(state)
                || AnimationPlayer.STATE_WALK.equals(state)
                || AnimationPlayer.STATE_MELEE.equals(state)) {
            player.applyWeightOverlay(state, time, speedNorm, skeleton);
        }
    }

    /**
     * Draws the first-person bare fist: a knuckle box plus a longer forearm
     * box behind/below it, both aligned to the camera basis (same
     * forward/right/up derivation as {@link #buildViewMatrix}) and anchored
     * bottom-right, {@code ~0.38 m} ahead of the eye. The boxes are scaled
     * ~0.65x and the anchor sits further right/down toward the bottom edge
     * than a centred viewmodel, so the knuckle box spans well under 12% of
     * screen width at 16:9 (was a large bottom-right block). A punch starts a thrust
     * ({@link #fistAnimTimer} reset by {@link #tryPlayerMelee}): the fist
     * lunges forward and slightly inward, peaking mid-animation, then
     * settles back. A tiny breathing bob keeps it alive at rest. No depth
     * separation trick is used, so the fist can clip geometry at very close
     * range — acceptable for this placeholder viewmodel.
     */
    private void renderFistViewmodel(Player p) {
        if (fistMesh == null || p == null || !p.isAlive()) {
            return;
        }
        float sinYaw = (float) Math.sin(p.yaw);
        float cosYaw = (float) Math.cos(p.yaw);
        float sinPitch = (float) Math.sin(p.pitch);
        float cosPitch = (float) Math.cos(p.pitch);
        float fx = -sinYaw * cosPitch;
        float fy = sinPitch;
        float fz = -cosYaw * cosPitch;
        float rx = cosYaw;
        float ry = 0.0f;
        float rz = -sinYaw;
        float ux = ry * fz - rz * fy;
        float uy = rz * fx - rx * fz;
        float uz = rx * fy - ry * fx;

        float thrust = 0.0f;
        if (fistAnimTimer < FIST_ANIM_TIME) {
            float t = fistAnimTimer / FIST_ANIM_TIME;
            thrust = (float) Math.sin(Math.PI * Math.max(0.0f, Math.min(1.0f, t))) * 0.17f;
        }
        float bob = (float) Math.sin(gameState != null ? gameState.elapsedTime * 2.2f : 0.0f)
                * 0.004f;
        // Camera-space anchor: right / up / forward offsets from the eye.
        // Further right and down than before (0.30 / -0.26), tucking the
        // fist toward the bottom-right corner; combined with the ~0.65x
        // box sizes below the knuckle spans ~7% of screen width at rest.
        float rightOff = 0.44f - thrust * 0.35f;
        float upOff = -0.34f + bob + thrust * 0.25f;
        // 0.38 m ahead (was 0.50 m): closer to the eye so the knuckle box is
        // less likely to intersect world geometry when the player is backed
        // against a wall. Still safely beyond NEAR_PLANE (0.1 m): at rest the
        // box centre is 0.38 m ahead, its near face ~0.30 m ahead. Depth is
        // deliberately unchanged by the size polish: moving closer would
        // grow the fist's angular size and cancel the 0.65x scale-down.
        float fwdOff = 0.38f + thrust;
        float ox = p.x + rx * rightOff + ux * upOff + fx * fwdOff;
        float oy = p.y + ry * rightOff + uy * upOff + fy * fwdOff;
        float oz = p.z + rz * rightOff + uz * upOff + fz * fwdOff;

        // Knuckles: stubby box pointing along the view direction, ~0.65x the
        // old 0.11 x 0.10 x 0.17 m, in a flat skin tone.
        buildCameraAlignedBox(fistModelMatrix,
                rx, ry, rz, ux, uy, uz, fx, fy, fz,
                ox, oy, oz, 0.055f, 0.05f, 0.085f);
        Renderer.render(fistMesh, fistModelMatrix, 0.85f, 0.62f, 0.45f);

        // Forearm box removed: its long trailing box reached to ~0.13 m
        // from the eye and perspective blew it into a huge clipped wedge
        // dominating the corner. The knuckle box alone reads as the fist.
    }

    /** Column-major box model matrix aligned to a camera basis: columns are
     *  right*sx, up*sy, (-forward)*sz (the box is symmetric, so the sign of
     *  the forward column only matters for normals), translation = centre. */
    private static void buildCameraAlignedBox(float[] m,
            float rx, float ry, float rz,
            float ux, float uy, float uz,
            float fx, float fy, float fz,
            float cx, float cy, float cz,
            float sx, float sy, float sz) {
        m[0] = rx * sx;   m[1] = ry * sx;   m[2] = rz * sx;   m[3] = 0.0f;
        m[4] = ux * sy;   m[5] = uy * sy;   m[6] = uz * sy;   m[7] = 0.0f;
        m[8] = -fx * sz;  m[9] = -fy * sz;  m[10] = -fz * sz; m[11] = 0.0f;
        m[12] = cx;       m[13] = cy;       m[14] = cz;       m[15] = 1.0f;
    }

    // ------------------------------------------------------------------
    // Shutdown
    // ------------------------------------------------------------------

    private void cleanup() {
        if (cleanedUp) {
            return;
        }
        cleanedUp = true;

        if (audioInitialized) {
            try {
                Audio.shutdown();
            } finally {
                audioInitialized = false;
            }
        }

        // Bot mesh and Hud/Renderer next, while the GL context is still current.
        if (fistMesh != null) {
            try {
                fistMesh.close();
            } finally {
                fistMesh = null;
            }
        }
        if (botTextureId != 0) {
            GL11.glDeleteTextures(botTextureId);
            botTextureId = 0;
        }
        if (botMesh != null) {
            try {
                botMesh.close();
            } finally {
                botMesh = null;
            }
        }
        if (hudInitialized) {
            try {
                Hud.shutdown();
            } finally {
                hudInitialized = false;
            }
        }
        if (rendererInitialized) {
            try {
                Renderer.cleanup();
            } finally {
                rendererInitialized = false;
            }
        }

        if (keyCallback != null) {
            keyCallback.free();
            keyCallback = null;
        }
        if (cursorPosCallback != null) {
            cursorPosCallback.free();
            cursorPosCallback = null;
        }
        if (mouseButtonCallback != null) {
            mouseButtonCallback.free();
            mouseButtonCallback = null;
        }
        if (scrollCallback != null) {
            scrollCallback.free();
            scrollCallback = null;
        }
        if (framebufferSizeCallback != null) {
            framebufferSizeCallback.free();
            framebufferSizeCallback = null;
        }
        if (windowSizeCallback != null) {
            windowSizeCallback.free();
            windowSizeCallback = null;
        }

        if (window != NULL) {
            glfwDestroyWindow(window);
            window = NULL;
        }

        if (glfwInitialized) {
            glfwTerminate();
            glfwInitialized = false;
        }

        if (errorCallback != null) {
            errorCallback.free();
            errorCallback = null;
        }
    }
}
