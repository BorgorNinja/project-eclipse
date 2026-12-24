package eclipse;

import org.lwjgl.BufferUtils;
import org.lwjgl.nanovg.NVGColor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.lwjgl.glfw.GLFW.glfwGetFramebufferSize;
import static org.lwjgl.glfw.GLFW.glfwGetWindowSize;
import static org.lwjgl.nanovg.NanoVG.*;
import static org.lwjgl.nanovg.NanoVGGL3.*;

/**
 * In-game HUD overlay drawn with NanoVG on top of the GLFW/OpenGL frame.
 *
 * <p>Integration contract (all methods are static; they may equally be called
 * through an instance reference, e.g. {@code hud.init(window)}):
 * <pre>{@code
 * // after glfwMakeContextCurrent(window) and GL.createCapabilities():
 * Hud.init(window);
 *
 * // every frame, after the world has been rendered and before
 * // glfwSwapBuffers(window), on the render thread with the context current:
 * Hud.render(stateView);
 *
 * // before glfwDestroyWindow / glfwTerminate, while the context is current:
 * Hud.shutdown();
 * }</pre>
 *
 * <p>Layout (logical window coordinates, origin at the top-left):
 * <ul>
 *   <li>centre: crosshair with a centre dot;</li>
 *   <li>top-left: profile name + FPS;</li>
 *   <li>top-right: wave number + bots remaining;</li>
 *   <li>bottom-left: health bar (green &gt; 50, amber &gt; 25, red otherwise)
 *       with a numeric readout;</li>
 *   <li>bottom-right: controls hint.</li>
 * </ul>
 *
 * <p>Health is expected on a 0..100 scale (values outside are clamped).
 * If NanoVG context creation fails, or no usable system font is found, HUD
 * drawing degrades gracefully: {@code init} only logs to stderr and
 * {@code render} becomes a no-op (or draws shapes without text) instead of
 * crashing the game.
 */
public final class Hud {

    /** Reusable scratch: NanoVG color setters copy values at call time. */
    private static final NVGColor COLOR_SCRATCH = NVGColor.malloc();

    private static NVGColor rgba(int r, int g, int b, int a) {
        return nvgRGBA((byte) r, (byte) g, (byte) b, (byte) a, COLOR_SCRATCH);
    }

    /**
     * Read-only snapshot of the game state the HUD needs each frame.
     * Implementations can be adapters over the real game state, or use
     * {@link Snapshot} directly.
     */
    public interface GameStateView {
        /** Player health, 0..100 (clamped by the HUD). */
        float getHealth();

        /** Current wave number (shown as-is). */
        int getWave();

        /** Bots still alive / remaining in the current wave. */
        int getBotsAlive();

        /** Current frames per second. */
        float getFps();

        /** Display name shown in the top-left profile block. */
        default String getProfileName() {
            return "Player";
        }
    }

    /** Simple immutable {@link GameStateView} for adapters, tests and tools. */
    public record Snapshot(float health, int wave, int botsAlive, float fps)
            implements GameStateView {
        @Override
        public float getHealth() {
            return health;
        }

        @Override
        public int getWave() {
            return wave;
        }

        @Override
        public int getBotsAlive() {
            return botsAlive;
        }

        @Override
        public float getFps() {
            return fps;
        }
    }

    /**
     * Public constructor so callers may either use the static API
     * ({@code Hud.init(window)}) or hold an instance
     * ({@code var hud = new Hud(); hud.init(window);}) -- both compile,
     * since the state is held statically for the single game window.
     */
    public Hud() {
    }

    // ------------------------------------------------------------------
    // Lifetime / context
    // ------------------------------------------------------------------

    private static final String FONT_NAME = "sans";
    private static final float MARGIN = 16.0f;
    private static final float DEFAULT_WIDTH = 1280.0f;
    private static final float DEFAULT_HEIGHT = 720.0f;

    /** NanoVG context handle; 0 = not created (or creation failed). */
    private static long vg = 0L;
    /** GLFW window the context was created for; 0 = unknown. */
    private static long windowHandle = 0L;
    private static boolean fontReady = false;

    /**
     * Font bytes handed to NanoVG. Kept alive for the whole lifetime of the
     * NanoVG context: {@code nvgCreateFontMem(..., freeData = false)} means
     * NanoVG borrows (does not free) this buffer.
     */
    private static ByteBuffer fontData = null;

    private static final IntBuffer WINDOW_WIDTH = BufferUtils.createIntBuffer(1);
    private static final IntBuffer WINDOW_HEIGHT = BufferUtils.createIntBuffer(1);
    private static final IntBuffer FRAMEBUFFER_WIDTH = BufferUtils.createIntBuffer(1);
    private static final IntBuffer FRAMEBUFFER_HEIGHT = BufferUtils.createIntBuffer(1);

    /** Reusable {width, height, pixelRatio} scratch; render-thread only. */
    private static final float[] SIZE = new float[3];

    /**
     * Creates the NanoVG (GL3) context for an already-current GLFW window
     * and loads the default sans font. Idempotent: a second call while a
     * context exists is ignored. Must be called on the render thread while
     * the window's OpenGL context is current (i.e. after
     * {@code glfwMakeContextCurrent} and GL capability creation).
     */
    public static synchronized void init(long window) {
        windowHandle = window;
        if (vg != 0L) {
            return;
        }
        vg = nvgCreate(NVG_ANTIALIAS | NVG_STENCIL_STROKES);
        if (vg == 0L) {
            System.err.println("[Hud] nvgCreate failed; HUD disabled this run.");
            return;
        }
        loadFont();
    }

    /** @return true if a NanoVG context exists and {@code render} will draw. */
    public static boolean isReady() {
        return vg != 0L;
    }

    /**
     * Destroys the NanoVG context. Must be called while the GL context is
     * still current and before the window is destroyed. Safe to call when
     * the HUD was never (successfully) initialised.
     */
    public static synchronized void shutdown() {
        if (vg != 0L) {
            nvgDelete(vg);
            vg = 0L;
        }
        fontReady = false;
        fontData = null;
        windowHandle = 0L;
    }

    /** Alias for {@link #shutdown()}. */
    public static void dispose() {
        shutdown();
    }

    // ------------------------------------------------------------------
    // Font loading (system TTF via nvgCreateFontMem, graceful fallback)
    // ------------------------------------------------------------------

    private static void loadFont() {
        for (String candidate : candidateFontPaths()) {
            try {
                Path path = Path.of(candidate);
                if (!Files.isRegularFile(path)) {
                    continue;
                }
                byte[] bytes = Files.readAllBytes(path);
                if (bytes.length == 0) {
                    continue;
                }
                // freeData=false: NanoVG must not free() this buffer, and we
                // keep the reference in fontData for its lifetime. It MUST
                // be direct: nvgCreateFontMem dereferences the native
                // address, and a heap ByteBuffer segfaults (hs_err 40608).
                ByteBuffer buffer = BufferUtils.createByteBuffer(bytes.length);
                buffer.put(bytes);
                buffer.flip();
                int fontId = nvgCreateFontMem(vg, FONT_NAME, buffer, false);
                if (fontId >= 0) {
                    fontData = buffer;
                    fontReady = true;
                    System.out.println("[Hud] font loaded: " + candidate);
                    return;
                }
                System.err.println("[Hud] nvgCreateFontMem rejected: " + candidate);
            } catch (IOException | RuntimeException e) {
                System.err.println("[Hud] could not read font " + candidate + ": " + e.getMessage());
            }
        }
        // Not fatal: shapes (crosshair, bars, panels) are still drawn,
        // every text call is skipped while fontReady is false.
        System.err.println("[Hud] no usable system sans font found; HUD text disabled.");
    }

    /**
     * System sans-serif TTF candidates, most specific OS first.
     * An explicit {@code eclipse.hudFont} system property, if set, wins.
     */
    private static List<String> candidateFontPaths() {
        List<String> paths = new ArrayList<>();
        String override = System.getProperty("eclipse.hudFont");
        if (override != null && !override.isBlank()) {
            paths.add(override);
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            paths.add("C:/Windows/Fonts/arial.ttf");
            paths.add("C:/Windows/Fonts/segoeui.ttf");
            paths.add("C:/Windows/Fonts/calibri.ttf");
        } else if (os.contains("mac")) {
            paths.add("/System/Library/Fonts/Supplemental/Arial.ttf");
            paths.add("/Library/Fonts/Arial.ttf");
            paths.add("/System/Library/Fonts/Helvetica.ttc");
        } else {
            // Linux (and anything else): DejaVu Sans first, then Liberation/FreeSans.
            paths.add("/usr/share/fonts/TTF/DejaVuSans.ttf");
            paths.add("/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf");
            paths.add("/usr/share/fonts/dejavu/DejaVuSans.ttf");
            paths.add("/usr/share/fonts/TTF/LiberationSans-Regular.ttf");
            paths.add("/usr/share/fonts/truetype/liberation/LiberationSans-Regular.ttf");
            paths.add("/usr/share/fonts/liberation/LiberationSans-Regular.ttf");
            paths.add("/usr/share/fonts/truetype/freefont/FreeSans.ttf");
        }
        return paths;
    }

    // ------------------------------------------------------------------
    // Per-frame rendering
    // ------------------------------------------------------------------

    /**
     * Draws one HUD frame. No-op if {@link #init(long)} was never called or
     * failed. A {@code null} state draws only the crosshair.
     */
    public static void render(GameStateView state) {
        if (vg == 0L) {
            return;
        }

        float[] size = logicalSize();
        float width = size[0];
        float height = size[1];
        float pixelRatio = size[2];

        nvgBeginFrame(vg, width, height, pixelRatio);
        try {
            drawCrosshair(width / 2.0f, height / 2.0f);
            if (state != null) {
                drawProfileAndFps(state);
                drawWaveAndBots(width, state);
                drawHealth(state, height);
                drawControlsHint(width, height);
            }
        } finally {
            nvgEndFrame(vg);
        }
    }

    /** Convenience overload building a {@link Snapshot} from raw values. */
    public static void render(float health, int wave, int botsAlive, float fps) {
        render(new Snapshot(health, wave, botsAlive, fps));
    }

    /**
     * Fills and returns {@link #SIZE} as {windowWidth, windowHeight,
     * pixelRatio}. Falls back to a 1280x720 logical size with ratio 1 when
     * the window handle is unknown or reports a zero size.
     */
    private static float[] logicalSize() {
        SIZE[0] = DEFAULT_WIDTH;
        SIZE[1] = DEFAULT_HEIGHT;
        SIZE[2] = 1.0f;
        if (windowHandle != 0L) {
            glfwGetWindowSize(windowHandle, WINDOW_WIDTH, WINDOW_HEIGHT);
            glfwGetFramebufferSize(windowHandle, FRAMEBUFFER_WIDTH, FRAMEBUFFER_HEIGHT);
            int winW = WINDOW_WIDTH.get(0);
            int winH = WINDOW_HEIGHT.get(0);
            int fbW = FRAMEBUFFER_WIDTH.get(0);
            int fbH = FRAMEBUFFER_HEIGHT.get(0);
            if (winW > 0 && winH > 0) {
                SIZE[0] = winW;
                SIZE[1] = winH;
                float ratio = (float) fbW / (float) winW;
                SIZE[2] = ratio > 0.0f ? ratio : 1.0f;
            } else if (fbW > 0 && fbH > 0) {
                SIZE[0] = fbW;
                SIZE[1] = fbH;
            }
        }
        return SIZE;
    }

    // ------------------------------------------------------------------
    // Elements
    // ------------------------------------------------------------------

    private static void drawCrosshair(float cx, float cy) {
        float gap = 5.0f;
        float len = 11.0f;

        // Dark outline pass first so the white ticks stay readable anywhere.
        drawCrosshairStroke(cx, cy, gap, len, 4.0f, 0, 0, 0, 140);
        drawCrosshairStroke(cx, cy, gap, len, 2.0f, 255, 255, 255, 235);

        nvgBeginPath(vg);
        nvgCircle(vg, cx, cy, 1.6f);
        nvgFillColor(vg, rgba(255, 255, 255, 235));
        nvgFill(vg);
    }

    private static void drawCrosshairStroke(float cx, float cy, float gap, float len,
                                            float strokeWidth, int r, int g, int b, int a) {
        nvgBeginPath(vg);
        nvgMoveTo(vg, cx - gap - len, cy);
        nvgLineTo(vg, cx - gap, cy);
        nvgMoveTo(vg, cx + gap, cy);
        nvgLineTo(vg, cx + gap + len, cy);
        nvgMoveTo(vg, cx, cy - gap - len);
        nvgLineTo(vg, cx, cy - gap);
        nvgMoveTo(vg, cx, cy + gap);
        nvgLineTo(vg, cx, cy + gap + len);
        nvgStrokeWidth(vg, strokeWidth);
        nvgStrokeColor(vg, rgba(r, g, b, a));
        nvgStroke(vg);
    }

    private static void drawProfileAndFps(GameStateView state) {
        float panelW = 216.0f;
        float panelH = 56.0f;
        float x = MARGIN;
        float y = MARGIN;
        panel(x, y, panelW, panelH);

        String profile = state.getProfileName();
        drawText(profile != null && !profile.isBlank() ? profile : "PROJECT ECLIPSE",
                x + 12.0f, y + 9.0f, 17.0f, NVG_ALIGN_LEFT | NVG_ALIGN_TOP,
                240, 244, 255, 255);
        drawText("FPS: " + Math.round(state.getFps()),
                x + 12.0f, y + 33.0f, 13.0f, NVG_ALIGN_LEFT | NVG_ALIGN_TOP,
                170, 182, 205, 255);
    }

    private static void drawWaveAndBots(float width, GameStateView state) {
        float panelW = 216.0f;
        float panelH = 56.0f;
        float x = width - MARGIN - panelW;
        float y = MARGIN;
        panel(x, y, panelW, panelH);

        float right = x + panelW - 12.0f;
        drawText("WAVE " + state.getWave(),
                right, y + 9.0f, 18.0f, NVG_ALIGN_RIGHT | NVG_ALIGN_TOP,
                255, 214, 120, 255);
        int bots = Math.max(0, state.getBotsAlive());
        drawText("BOTS REMAINING: " + bots,
                right, y + 34.0f, 13.0f, NVG_ALIGN_RIGHT | NVG_ALIGN_TOP,
                220, 228, 245, 255);
    }

    private static void drawHealth(GameStateView state, float height) {
        float panelW = 284.0f;
        float panelH = 58.0f;
        float x = MARGIN;
        float y = height - MARGIN - panelH;
        panel(x, y, panelW, panelH);

        float health = clamp(state.getHealth(), 0.0f, 100.0f);
        float frac = health / 100.0f;

        drawText("HEALTH", x + 12.0f, y + 9.0f, 13.0f, NVG_ALIGN_LEFT | NVG_ALIGN_TOP,
                170, 182, 205, 255);
        drawText(Integer.toString(Math.round(health)),
                x + panelW - 12.0f, y + 8.0f, 14.0f, NVG_ALIGN_RIGHT | NVG_ALIGN_TOP,
                240, 244, 255, 255);

        float barX = x + 12.0f;
        float barY = y + 32.0f;
        float barW = panelW - 24.0f;
        float barH = 16.0f;

        // Bar background + border.
        nvgBeginPath(vg);
        nvgRoundedRect(vg, barX, barY, barW, barH, 4.0f);
        nvgFillColor(vg, rgba(24, 32, 46, 220));
        nvgFill(vg);
        nvgStrokeWidth(vg, 1.0f);
        nvgStrokeColor(vg, rgba(255, 255, 255, 60));
        nvgStroke(vg);

        // Fill portion, colour-graded by health level.
        float fillW = barW * frac;
        if (fillW > 0.5f) {
            int r;
            int g;
            int b;
            if (health > 50.0f) {
                r = 74;
                g = 222;
                b = 128;
            } else if (health > 25.0f) {
                r = 250;
                g = 204;
                b = 60;
            } else {
                r = 248;
                g = 113;
                b = 113;
            }
            nvgBeginPath(vg);
            nvgRoundedRect(vg, barX + 1.0f, barY + 1.0f,
                    Math.max(0.0f, fillW - 2.0f), barH - 2.0f, 3.0f);
            nvgFillColor(vg, rgba(r, g, b, 255));
            nvgFill(vg);
        }
    }

    private static void drawControlsHint(float width, float height) {
        float panelW = 348.0f;
        float panelH = 48.0f;
        float x = width - MARGIN - panelW;
        float y = height - MARGIN - panelH;
        panel(x, y, panelW, panelH);

        float right = x + panelW - 12.0f;
        drawText("WASD Move - Space Jump - Shift Sprint",
                right, y + 8.0f, 12.0f, NVG_ALIGN_RIGHT | NVG_ALIGN_TOP,
                190, 200, 220, 255);
        drawText("Q/E/C Abilities - X Ultimate - R Reload",
                right, y + 26.0f, 12.0f, NVG_ALIGN_RIGHT | NVG_ALIGN_TOP,
                150, 162, 188, 255);
    }

    // ------------------------------------------------------------------
    // Primitives
    // ------------------------------------------------------------------

    /** Translucent rounded panel with a faint border. */
    private static void panel(float x, float y, float w, float h) {
        nvgBeginPath(vg);
        nvgRoundedRect(vg, x, y, w, h, 8.0f);
        nvgFillColor(vg, rgba(8, 12, 20, 150));
        nvgFill(vg);
        nvgStrokeWidth(vg, 1.0f);
        nvgStrokeColor(vg, rgba(255, 255, 255, 45));
        nvgStroke(vg);
    }

    /** Single text draw; skipped entirely when no font was loaded. */
    private static void drawText(String text, float x, float y, float size, int align,
                                 int r, int g, int b, int a) {
        if (!fontReady || text == null || text.isEmpty()) {
            return;
        }
        nvgFontFace(vg, FONT_NAME);
        nvgFontSize(vg, size);
        nvgTextAlign(vg, align);
        nvgFillColor(vg, rgba(r, g, b, a));
        nvgText(vg, x, y, text);
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }
}
