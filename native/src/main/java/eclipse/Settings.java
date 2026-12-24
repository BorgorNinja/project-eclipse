package eclipse;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Project Eclipse -- persistent user settings backed by a plain
 * {@link Properties} file. No GL / LWJGL dependencies: this class is
 * safe to load and unit-test headlessly.
 *
 * <p><b>Location:</b> {@code ~/.local/share/project-eclipse/settings.properties}
 * by default. Override with the {@code eclipse.settingsPath} system property,
 * e.g. {@code -Declipse.settingsPath=/tmp/eclipse/settings.properties}
 * (a path to an existing directory is also accepted and
 * {@code settings.properties} is appended inside it).</p>
 *
 * <p><b>Stored keys and defaults</b> (defaults are the current game values,
 * referenced from their owning classes so they cannot drift):</p>
 * <table>
 *   <tr><th>Key</th><th>Default</th><th>Meaning</th></tr>
 *   <tr><td>{@code windowWidth}</td><td>{@link #DEFAULT_WINDOW_WIDTH} (1280)</td>
 *       <td>Initial window width, pixels ({@code Main.WINDOW_WIDTH})</td></tr>
 *   <tr><td>{@code windowHeight}</td><td>{@link #DEFAULT_WINDOW_HEIGHT} (720)</td>
 *       <td>Initial window height, pixels ({@code Main.WINDOW_HEIGHT})</td></tr>
 *   <tr><td>{@code mouseSensitivity}</td><td>{@code 1.0} (scale)</td>
 *       <td>Mouse-look sensitivity <em>scale</em>: 1.0 = the game default.
 *           {@link #getMouseSensitivity()} returns the effective absolute
 *           value {@code Player.MOUSE_SENSITIVITY * scale} (radians/pixel),
 *           ready to multiply raw mouse deltas by.</td></tr>
 *   <tr><td>{@code masterVolume}</td><td>{@code 1.0}</td>
 *       <td>Master volume / listener gain, clamped to [0, 1]
 *           (Audio listener default gain is 1.0). The alias key
 *           {@code volume} is also accepted on load.</td></tr>
 *   <tr><td>{@code sprintMultiplier}</td><td>{@link #DEFAULT_SPRINT_MULTIPLIER} (1.7)</td>
 *       <td>Shift-sprint speed multiplier ({@code Player.SPRINT_MULTIPLIER})</td></tr>
 * </table>
 *
 * <p><b>Tolerance:</b> a missing file, an unreadable file, a corrupt file
 * (malformed escape sequences, I/O errors) or an unparsable/non-finite
 * value for an individual key all fall back to defaults instead of
 * throwing. Out-of-range numeric values are clamped to the documented
 * ranges. {@code load()} / {@code save()} never throw for file problems;
 * they log to {@code System.err} and return {@code false}.</p>
 *
 * <p><b>Thread safety:</b> every public method is {@code synchronized}
 * on the class; the backing fields are only touched under that lock
 * (in-memory values are initialised to the defaults, so getters are
 * safe before {@link #load()} is ever called).</p>
 *
 * <p>Typical startup use (lead's integration, not done here):</p>
 * <pre>
 *     Settings.load();
 *     int w = Settings.getWindowWidth();
 *     int h = Settings.getWindowHeight();
 *     // mouseDX * Settings.getMouseSensitivity()  // if Player starts
 *     //                                           // consuming this value
 *     Settings.setVolume(0.8f); Settings.save();   // in a settings menu
 * </pre>
 */
public final class Settings {

    private Settings() {
    }

    // ------------------------------------------------------------------
    // Keys, ranges and defaults
    // ------------------------------------------------------------------

    /** System property overriding the settings file location. */
    public static final String SETTINGS_PATH_PROPERTY = "eclipse.settingsPath";

    public static final String KEY_WINDOW_WIDTH = "windowWidth";
    public static final String KEY_WINDOW_HEIGHT = "windowHeight";
    /** Stores the sensitivity <em>scale</em> (1.0 = {@link #DEFAULT_MOUSE_SENSITIVITY}). */
    public static final String KEY_MOUSE_SENSITIVITY = "mouseSensitivity";
    public static final String KEY_MASTER_VOLUME = "masterVolume";
    /** Accepted alias for {@link #KEY_MASTER_VOLUME} on load. */
    public static final String KEY_VOLUME_ALIAS = "volume";
    public static final String KEY_SPRINT_MULTIPLIER = "sprintMultiplier";

    public static final int DEFAULT_WINDOW_WIDTH = Main.WINDOW_WIDTH;
    public static final int DEFAULT_WINDOW_HEIGHT = Main.WINDOW_HEIGHT;
    /** Absolute default sensitivity, radians per pixel of mouse motion. */
    public static final float DEFAULT_MOUSE_SENSITIVITY = Player.MOUSE_SENSITIVITY;
    /** Scale 1.0 reproduces {@link #DEFAULT_MOUSE_SENSITIVITY} exactly. */
    public static final float DEFAULT_MOUSE_SENSITIVITY_SCALE = 1.0f;
    /** Audio listener default gain is 1.0 (see Audio init). */
    public static final float DEFAULT_VOLUME = 1.0f;
    public static final float DEFAULT_SPRINT_MULTIPLIER = Player.SPRINT_MULTIPLIER;

    public static final int MIN_WINDOW_WIDTH = 320;
    public static final int MAX_WINDOW_WIDTH = 16384;
    public static final int MIN_WINDOW_HEIGHT = 240;
    public static final int MAX_WINDOW_HEIGHT = 16384;
    public static final float MIN_MOUSE_SENSITIVITY_SCALE = 0.05f;
    public static final float MAX_MOUSE_SENSITIVITY_SCALE = 10.0f;
    public static final float MIN_VOLUME = 0.0f;
    public static final float MAX_VOLUME = 1.0f;
    public static final float MIN_SPRINT_MULTIPLIER = 0.5f;
    public static final float MAX_SPRINT_MULTIPLIER = 5.0f;

    // ------------------------------------------------------------------
    // In-memory state (guarded by the class monitor; initialised to
    // defaults so getters work before load() is called).
    // ------------------------------------------------------------------

    private static int windowWidth = DEFAULT_WINDOW_WIDTH;
    private static int windowHeight = DEFAULT_WINDOW_HEIGHT;
    private static float mouseSensitivityScale = DEFAULT_MOUSE_SENSITIVITY_SCALE;
    private static float volume = DEFAULT_VOLUME;
    private static float sprintMultiplier = DEFAULT_SPRINT_MULTIPLIER;

    // ------------------------------------------------------------------
    // Path resolution
    // ------------------------------------------------------------------

    /**
     * The settings file currently in effect: the
     * {@code eclipse.settingsPath} system property if set (a directory
     * gets {@code settings.properties} appended), otherwise
     * {@code ~/.local/share/project-eclipse/settings.properties}.
     * Resolved fresh on every call so tests / late property changes work.
     */
    public static synchronized Path getSettingsPath() {
        String override = System.getProperty(SETTINGS_PATH_PROPERTY);
        if (override != null && !override.isBlank()) {
            Path p = Path.of(override.trim());
            if (Files.isDirectory(p) || override.endsWith("/") || override.endsWith("\\")) {
                return p.resolve("settings.properties");
            }
            return p;
        }
        String home = System.getProperty("user.home");
        Path base = (home != null && !home.isBlank())
                ? Path.of(home)
                : Path.of(".");
        return base.resolve(".local/share/project-eclipse/settings.properties");
    }

    // ------------------------------------------------------------------
    // Load / save
    // ------------------------------------------------------------------

    /**
     * (Re)loads settings from {@link #getSettingsPath()}, starting from
     * defaults so keys removed from the file revert. Never throws:
     * a missing file just leaves the defaults; a corrupt/unreadable
     * file is logged and also leaves the defaults.
     *
     * @return {@code true} if a file was read and applied, {@code false}
     *         if there was no (usable) file
     */
    public static synchronized boolean load() {
        resetToDefaults();

        Path path = getSettingsPath();
        if (!Files.isRegularFile(path)) {
            return false;
        }

        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(path)) {
            props.load(in);
        } catch (IOException | IllegalArgumentException e) {
            // IOException: unreadable. IllegalArgumentException: malformed
            // properties content (e.g. bad unicode escape). Either way the
            // file as a whole is discarded and defaults stand.
            System.err.println("[Settings] ignoring unreadable/corrupt settings file "
                    + path + ": " + e);
            return false;
        }

        windowWidth = parseInt(props.getProperty(KEY_WINDOW_WIDTH),
                DEFAULT_WINDOW_WIDTH, MIN_WINDOW_WIDTH, MAX_WINDOW_WIDTH);
        windowHeight = parseInt(props.getProperty(KEY_WINDOW_HEIGHT),
                DEFAULT_WINDOW_HEIGHT, MIN_WINDOW_HEIGHT, MAX_WINDOW_HEIGHT);
        mouseSensitivityScale = parseFloat(props.getProperty(KEY_MOUSE_SENSITIVITY),
                DEFAULT_MOUSE_SENSITIVITY_SCALE,
                MIN_MOUSE_SENSITIVITY_SCALE, MAX_MOUSE_SENSITIVITY_SCALE);

        String vol = props.getProperty(KEY_MASTER_VOLUME);
        if (vol == null) {
            vol = props.getProperty(KEY_VOLUME_ALIAS);
        }
        volume = parseFloat(vol, DEFAULT_VOLUME, MIN_VOLUME, MAX_VOLUME);

        sprintMultiplier = parseFloat(props.getProperty(KEY_SPRINT_MULTIPLIER),
                DEFAULT_SPRINT_MULTIPLIER, MIN_SPRINT_MULTIPLIER, MAX_SPRINT_MULTIPLIER);
        return true;
    }

    /**
     * Persists the current in-memory values to {@link #getSettingsPath()},
     * creating parent directories as needed. Never throws.
     *
     * @return {@code true} on success, {@code false} if the write failed
     *         (already logged to {@code System.err})
     */
    public static synchronized boolean save() {
        Path path = getSettingsPath();

        Properties props = new Properties();
        props.setProperty(KEY_WINDOW_WIDTH, Integer.toString(windowWidth));
        props.setProperty(KEY_WINDOW_HEIGHT, Integer.toString(windowHeight));
        // Stored as a scale (see class Javadoc): 1.0 = game default.
        props.setProperty(KEY_MOUSE_SENSITIVITY, Float.toString(mouseSensitivityScale));
        props.setProperty(KEY_MASTER_VOLUME, Float.toString(volume));
        props.setProperty(KEY_SPRINT_MULTIPLIER, Float.toString(sprintMultiplier));

        try {
            Path parent = path.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (OutputStream out = Files.newOutputStream(path)) {
                props.store(out, "Project Eclipse settings");
            }
            return true;
        } catch (IOException e) {
            System.err.println("[Settings] failed to save settings to " + path + ": " + e);
            return false;
        }
    }

    /** Restores every value to its game default (in memory only; call {@link #save()} to persist). */
    public static synchronized void resetToDefaults() {
        windowWidth = DEFAULT_WINDOW_WIDTH;
        windowHeight = DEFAULT_WINDOW_HEIGHT;
        mouseSensitivityScale = DEFAULT_MOUSE_SENSITIVITY_SCALE;
        volume = DEFAULT_VOLUME;
        sprintMultiplier = DEFAULT_SPRINT_MULTIPLIER;
    }

    // ------------------------------------------------------------------
    // Getters (defaults even if load() was never called)
    // ------------------------------------------------------------------

    public static synchronized int getWindowWidth() {
        return windowWidth;
    }

    public static synchronized int getWindowHeight() {
        return windowHeight;
    }

    /**
     * Effective absolute mouse sensitivity in radians per pixel:
     * {@code DEFAULT_MOUSE_SENSITIVITY * mouseSensitivityScale}.
     * Multiply raw mouse deltas by this value (instead of
     * {@code Player.MOUSE_SENSITIVITY}) once Main/Player are wired up.
     */
    public static synchronized float getMouseSensitivity() {
        return DEFAULT_MOUSE_SENSITIVITY * mouseSensitivityScale;
    }

    /** Stored sensitivity scale: 1.0 = the {@code Player.MOUSE_SENSITIVITY} default. */
    public static synchronized float getMouseSensitivityScale() {
        return mouseSensitivityScale;
    }

    /** Master volume / listener gain in [0, 1]. */
    public static synchronized float getVolume() {
        return volume;
    }

    /** Alias for {@link #getVolume()}. */
    public static synchronized float getMasterVolume() {
        return volume;
    }

    /** Shift-sprint speed multiplier (1.7 = game default). */
    public static synchronized float getSprintMultiplier() {
        return sprintMultiplier;
    }

    // ------------------------------------------------------------------
    // Setters (clamped to the documented ranges; non-finite ignored)
    // ------------------------------------------------------------------

    public static synchronized void setWindowWidth(int width) {
        windowWidth = clamp(width, MIN_WINDOW_WIDTH, MAX_WINDOW_WIDTH);
    }

    public static synchronized void setWindowHeight(int height) {
        windowHeight = clamp(height, MIN_WINDOW_HEIGHT, MAX_WINDOW_HEIGHT);
    }

    public static synchronized void setWindowSize(int width, int height) {
        setWindowWidth(width);
        setWindowHeight(height);
    }

    /** Sets the sensitivity <em>scale</em> (1.0 = game default). */
    public static synchronized void setMouseSensitivityScale(float scale) {
        if (Float.isFinite(scale)) {
            mouseSensitivityScale = clamp(scale, MIN_MOUSE_SENSITIVITY_SCALE, MAX_MOUSE_SENSITIVITY_SCALE);
        }
    }

    /** Sets sensitivity via its absolute value (radians/pixel); stored as a scale. */
    public static synchronized void setMouseSensitivity(float absoluteSensitivity) {
        if (Float.isFinite(absoluteSensitivity)) {
            setMouseSensitivityScale(absoluteSensitivity / DEFAULT_MOUSE_SENSITIVITY);
        }
    }

    /** Sets master volume / listener gain, clamped to [0, 1]. */
    public static synchronized void setVolume(float newVolume) {
        if (Float.isFinite(newVolume)) {
            volume = clamp(newVolume, MIN_VOLUME, MAX_VOLUME);
        }
    }

    /** Alias for {@link #setVolume(float)}. */
    public static synchronized void setMasterVolume(float newVolume) {
        setVolume(newVolume);
    }

    public static synchronized void setSprintMultiplier(float multiplier) {
        if (Float.isFinite(multiplier)) {
            sprintMultiplier = clamp(multiplier, MIN_SPRINT_MULTIPLIER, MAX_SPRINT_MULTIPLIER);
        }
    }

    // ------------------------------------------------------------------
    // Parsing helpers (null / unparsable / non-finite -> default)
    // ------------------------------------------------------------------

    private static int parseInt(String raw, int fallback, int min, int max) {
        if (raw == null) {
            return fallback;
        }
        try {
            return clamp(Integer.parseInt(raw.trim()), min, max);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static float parseFloat(String raw, float fallback, float min, float max) {
        if (raw == null) {
            return fallback;
        }
        try {
            float value = Float.parseFloat(raw.trim());
            if (!Float.isFinite(value)) {
                return fallback;
            }
            return clamp(value, min, max);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }
}
