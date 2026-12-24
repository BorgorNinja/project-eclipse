package eclipse;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.Random;

import org.lwjgl.openal.AL;
import org.lwjgl.openal.ALC;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.AL11;
import org.lwjgl.openal.ALC10;
import org.lwjgl.openal.ALCapabilities;
import org.lwjgl.openal.ALCCapabilities;
import org.lwjgl.system.MemoryUtil;

/**
 * Procedural sound effects via OpenAL (LWJGL 3.3.x). No audio asset files:
 * seven short 16-bit mono PCM buffers are synthesised in {@link #init()} —
 * a gunshot noise burst, a hit-confirm beep, a footstep tick, a
 * wave-start tone, a whoosh sweep, a thump and a footstep thump —
 * and played through a small round-robin source pool.
 *
 * <p>API: {@code init()}, {@code playShot()}, {@code playHit()},
 * {@code playStep()}, {@code playWave()}, {@code playWhoosh()},
 * {@code playThump()}, {@code playFootstepThump(float)},
 * {@code shutdown()}. Each play
 * method also has a positional overload taking world coordinates
 * {@code (x, y, z)}; move the listener with
 * {@link #setListenerPosition(float, float, float)} (call it every frame
 * with the player position). Coordinates use the game/OpenGL convention
 * (+X right, +Y up, -Z forward), which is also OpenAL's default listener
 * orientation, so no axis conversion is needed.</p>
 *
 * <p>Failure handling: if no audio device exists (headless box, muted VM,
 * missing OpenAL), {@code init()} logs to stderr and returns normally;
 * every play method then becomes a no-op and {@code shutdown()} is safe
 * to call. The game must never crash because audio is unavailable.
 * {@link #isAvailable()} reports whether sound is actually live.</p>
 *
 * <p>Threading: OpenAL contexts are current per-thread. Call all methods
 * from the same thread that called {@code init()} (the game loop thread).</p>
 */
public final class Audio {

    private Audio() {
    }

    /** All procedural buffers are generated at this rate: 44.1 kHz mono16. */
    private static final int SAMPLE_RATE = 44_100;

    /** Number of pooled OpenAL sources; short SFX rarely overlap beyond this. */
    private static final int POOL_SIZE = 16;

    private static final Random RANDOM = new Random();

    // OpenAL handles; 0 == AL_NONE / NULL == "not created".
    private static long device;
    private static long context;
    private static boolean initialized;

    private static int shotBuffer;
    private static int hitBuffer;
    private static int stepBuffer;
    private static int waveBuffer;
    private static int whooshBuffer;
    private static int thumpBuffer;
    private static int footstepThumpBuffer;

    private static final int[] SOURCES = new int[POOL_SIZE];
    private static int nextSource;

    /** Reused scratch for alGetSourcei queries; allocated in init(), freed in shutdown(). */
    private static IntBuffer sourceStateScratch;

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    /**
     * Opens the default OpenAL device, creates a context, makes it current
     * and synthesises the seven SFX buffers. Idempotent. On any failure
     * (no device, no context, LWJGL native load problem, ...) logs to
     * stderr, cleans up whatever was created and returns with audio
     * disabled — it never throws.
     */
    public static synchronized void init() {
        if (initialized) {
            return;
        }
        try {
            // Default device: alcOpenDevice() with no name picks the
            // platform default (ALC_DEFAULT_DEVICE_SPECIFIER equivalent).
            device = ALC10.alcOpenDevice((ByteBuffer) null);
            if (device == MemoryUtil.NULL) {
                System.err.println("[Audio] no OpenAL device available; audio disabled");
                device = 0;
                return;
            }
            String deviceName = ALC10.alcGetString(device, ALC10.ALC_DEVICE_SPECIFIER);
            System.out.println("[Audio] OpenAL device: " + deviceName);

            ALCCapabilities deviceCaps = ALC.createCapabilities(device);
            if (deviceCaps == null) {
                System.err.println("[Audio] ALC.createCapabilities returned null; audio disabled");
                cleanup();
                return;
            }

            context = ALC10.alcCreateContext(device, (IntBuffer) null);
            if (context == MemoryUtil.NULL) {
                System.err.println("[Audio] alcCreateContext failed (ALC error "
                        + ALC10.alcGetError(device) + "); audio disabled");
                cleanup();
                return;
            }

            if (!ALC10.alcMakeContextCurrent(context)) {
                System.err.println("[Audio] alcMakeContextCurrent failed (ALC error "
                        + ALC10.alcGetError(device) + "); audio disabled");
                cleanup();
                return;
            }

            // Populates AL10 (and AL11 if the implementation supports it)
            // function pointers for the now-current context.
            ALCapabilities caps = AL.createCapabilities(deviceCaps);
            if (caps == null) {
                System.err.println("[Audio] AL.createCapabilities returned null; audio disabled");
                cleanup();
                return;
            }

            // Listener defaults: full gain, at origin, no velocity. The game
            // updates the position per frame via setListenerPosition(...).
            AL10.alListenerf(AL10.AL_GAIN, 1.0f);
            AL10.alListener3f(AL10.AL_POSITION, 0.0f, 0.0f, 0.0f);
            AL10.alListener3f(AL10.AL_VELOCITY, 0.0f, 0.0f, 0.0f);
            checkOpenAlError("setting listener defaults");

            sourceStateScratch = MemoryUtil.memAllocInt(1);

            shotBuffer = createBuffer(makeGunshot(), "gunshot");
            hitBuffer = createBuffer(makeHitBeep(), "hit");
            stepBuffer = createBuffer(makeFootstep(), "footstep");
            waveBuffer = createBuffer(makeWaveStartTone(), "wave-start");
            whooshBuffer = createBuffer(makeWhoosh(), "whoosh");
            thumpBuffer = createBuffer(makeThump(), "thump");
            footstepThumpBuffer = createBuffer(makeFootstepThump(), "footstep-thump");

            createSourcePool();

            initialized = true;
            System.out.println("[Audio] OpenAL ready (44.1 kHz mono, procedural SFX)");
        } catch (Throwable t) {
            // Audio is optional: a missing device/native library must
            // degrade to silence, never take the game down.
            System.err.println("[Audio] init failed, audio disabled: " + t);
            cleanup();
        }
    }

    /** @return true if OpenAL is initialised and SFX will actually play. */
    public static boolean isAvailable() {
        return initialized;
    }

    /**
     * Deletes the source pool and buffers, destroys the context and closes
     * the device. Safe to call when init() failed or was never called,
     * and safe to call more than once.
     */
    public static synchronized void shutdown() {
        cleanup();
    }

    /**
     * Best-effort teardown of everything created so far. Every step is
     * individually guarded so a half-initialised state (e.g. context
     * created but never made current) cannot throw out of here.
     */
    private static void cleanup() {
        boolean wasInitialized = initialized;
        initialized = false;

        if (sourceStateScratch != null) {
            try {
                MemoryUtil.memFree(sourceStateScratch);
            } catch (Throwable ignored) {
                // Nothing sensible to do while tearing down.
            }
            sourceStateScratch = null;
        }

        if (wasInitialized) {
            deleteSources(SOURCES);
            deleteBuffers(new int[] {shotBuffer, hitBuffer, stepBuffer, waveBuffer,
                    whooshBuffer, thumpBuffer, footstepThumpBuffer});
        }
        Arrays.fill(SOURCES, 0);
        shotBuffer = 0;
        hitBuffer = 0;
        stepBuffer = 0;
        waveBuffer = 0;
        nextSource = 0;

        if (context != MemoryUtil.NULL) {
            try {
                ALC10.alcMakeContextCurrent(MemoryUtil.NULL);
            } catch (Throwable ignored) {
                // The context may never have been made current on this thread.
            }
            try {
                ALC10.alcDestroyContext(context);
            } catch (Throwable ignored) {
                // Best effort only.
            }
            context = 0;
        }
        if (device != MemoryUtil.NULL) {
            try {
                ALC10.alcCloseDevice(device);
            } catch (Throwable ignored) {
                // Best effort only.
            }
            device = 0;
        }
    }

    // ------------------------------------------------------------------
    // Listener
    // ------------------------------------------------------------------

    /**
     * Moves the OpenAL listener to the player position. Call every frame
     * (or whenever the player moves) so positional sounds pan/attenuate
     * correctly. No-op when audio is unavailable.
     */
    public static void setListenerPosition(float x, float y, float z) {
        if (!initialized) {
            return;
        }
        AL10.alListener3f(AL10.AL_POSITION, x, y, z);
        AL10.alListener3f(AL10.AL_VELOCITY, 0.0f, 0.0f, 0.0f);
    }

    /**
     * Moves the listener and sets its orientation. {@code forwardX/Y/Z} is
     * the direction the player is looking (unit vector, OpenGL convention:
     * -Z when facing "into" the screen) and {@code upX/Y/Z} is the player's
     * up vector. OpenAL's AL_ORIENTATION takes (at - listener, up - listener),
     * i.e. direction vectors, not eye/target points.
     */
    public static void setListenerPosition(float x, float y, float z,
                                           float forwardX, float forwardY, float forwardZ,
                                           float upX, float upY, float upZ) {
        if (!initialized) {
            return;
        }
        setListenerPosition(x, y, z);
        FloatBuffer orientation = MemoryUtil.memAllocFloat(6);
        try {
            orientation.put(forwardX).put(forwardY).put(forwardZ);
            orientation.put(upX).put(upY).put(upZ);
            orientation.flip();
            AL10.alListenerfv(AL10.AL_ORIENTATION, orientation);
        } finally {
            MemoryUtil.memFree(orientation);
        }
    }

    // ------------------------------------------------------------------
    // Playback
    // ------------------------------------------------------------------

    /** Gunshot: short noise burst with a low thump. Plays at the listener. */
    public static void playShot() {
        play(shotBuffer, 0.9f, 0.92f + RANDOM.nextFloat() * 0.16f, 0.0f, 0.0f, 0.0f, true);
    }

    /** Gunshot at a world position (e.g. a distant enemy firing). */
    public static void playShot(float x, float y, float z) {
        play(shotBuffer, 0.9f, 0.92f + RANDOM.nextFloat() * 0.16f, x, y, z, false);
    }

    /** Hit-confirm beep. Plays at the listener. */
    public static void playHit() {
        play(hitBuffer, 0.6f, 1.0f, 0.0f, 0.0f, 0.0f, true);
    }

    /** Hit-confirm beep at a world position. */
    public static void playHit(float x, float y, float z) {
        play(hitBuffer, 0.6f, 1.0f, x, y, z, false);
    }

    /** Footstep tick. Plays at the listener (the player's own feet). */
    public static void playStep() {
        play(stepBuffer, 0.45f, 0.9f + RANDOM.nextFloat() * 0.2f, 0.0f, 0.0f, 0.0f, true);
    }

    /** Footstep tick at a world position (e.g. an enemy approaching). */
    public static void playStep(float x, float y, float z) {
        play(stepBuffer, 0.45f, 0.9f + RANDOM.nextFloat() * 0.2f, x, y, z, false);
    }

    /** Rising wave-start tone. Plays at the listener (a HUD-style cue). */
    public static void playWave() {
        play(waveBuffer, 0.8f, 1.0f, 0.0f, 0.0f, 0.0f, true);
    }

    /** Rising wave-start tone at a world position. */
    public static void playWave(float x, float y, float z) {
        play(waveBuffer, 0.8f, 1.0f, x, y, z, false);
    }

    /** Whoosh: 0.18 s filtered-noise sweep with a downward chirp. Plays at the listener. */
    public static void playWhoosh() {
        play(whooshBuffer, 0.7f, 0.94f + RANDOM.nextFloat() * 0.12f, 0.0f, 0.0f, 0.0f, true);
    }

    /** Whoosh at a world position (e.g. a punch swung by a nearby bot). */
    public static void playWhoosh(float x, float y, float z) {
        play(whooshBuffer, 0.7f, 0.94f + RANDOM.nextFloat() * 0.12f, x, y, z, false);
    }

    /** Thump: 0.14 s low sine pitch drop (110&rarr;45 Hz) plus a short noise click. Plays at the listener. */
    public static void playThump() {
        play(thumpBuffer, 0.85f, 0.96f + RANDOM.nextFloat() * 0.08f, 0.0f, 0.0f, 0.0f, true);
    }

    /** Thump at a world position (e.g. a punch landing on / near a bot). */
    public static void playThump(float x, float y, float z) {
        play(thumpBuffer, 0.85f, 0.96f + RANDOM.nextFloat() * 0.08f, x, y, z, false);
    }

    /**
     * Footstep thump scaled by {@code speedNorm} (e.g. horizontal speed
     * divided by run speed): clamped to {@code 0.3..1.5} (non-finite
     * values are treated as {@code 1.0}), then gain is
     * {@code 0.20 + 0.35 * clamped} and pitch is
     * {@code (0.75 + 0.25 * clamped)} with a small random jitter, so
     * {@code speedNorm == 1.0} is neutral. Plays at the listener.
     */
    public static void playFootstepThump(float speedNorm) {
        float clamped = clampSpeedNorm(speedNorm);
        float gain = 0.20f + 0.35f * clamped;
        float pitch = (0.75f + 0.25f * clamped) * (0.97f + RANDOM.nextFloat() * 0.06f);
        play(footstepThumpBuffer, gain, pitch, 0.0f, 0.0f, 0.0f, true);
    }

    /**
     * Footstep thump at a world position; {@code speedNorm} is scaled
     * and clamped exactly as in {@link #playFootstepThump(float)}.
     */
    public static void playFootstepThump(float speedNorm, float x, float y, float z) {
        float clamped = clampSpeedNorm(speedNorm);
        float gain = 0.20f + 0.35f * clamped;
        float pitch = (0.75f + 0.25f * clamped) * (0.97f + RANDOM.nextFloat() * 0.06f);
        play(footstepThumpBuffer, gain, pitch, x, y, z, false);
    }

    /** Clamps a normalised speed to {@code 0.3..1.5}; non-finite input becomes 1.0. */
    private static float clampSpeedNorm(float speedNorm) {
        if (!Float.isFinite(speedNorm)) {
            return 1.0f;
        }
        return Math.max(0.3f, Math.min(1.5f, speedNorm));
    }

    /**
     * Core playback: grabs the next free pooled source, binds the buffer
     * and (re)starts it. Relative sources ({@code relative == true}) are
     * positioned at the listener and ignore distance attenuation, which is
     * what own-shots, hit beeps and HUD tones want; positional sources use
     * OpenAL's default inverse-distance-clamped model.
     */
    private static void play(int buffer, float gain, float pitch,
                             float x, float y, float z, boolean relative) {
        if (!initialized || buffer == 0) {
            return;
        }
        int source = acquireSource();
        if (source == 0) {
            return;
        }

        AL10.alSourceStop(source);
        AL10.alSourceRewind(source);
        AL10.alSourcei(source, AL10.AL_BUFFER, buffer);
        AL10.alSourcei(source, AL10.AL_LOOPING, AL10.AL_FALSE);
        AL10.alSourcef(source, AL10.AL_GAIN, gain);
        AL10.alSourcef(source, AL10.AL_PITCH, pitch);
        if (relative) {
            AL10.alSourcei(source, AL10.AL_SOURCE_RELATIVE, AL10.AL_TRUE);
            AL10.alSource3f(source, AL10.AL_POSITION, 0.0f, 0.0f, 0.0f);
        } else {
            AL10.alSourcei(source, AL10.AL_SOURCE_RELATIVE, AL10.AL_FALSE);
            AL10.alSource3f(source, AL10.AL_POSITION, x, y, z);
            AL10.alSourcef(source, AL10.AL_REFERENCE_DISTANCE, 8.0f);
            AL10.alSourcef(source, AL10.AL_ROLLOFF_FACTOR, 1.0f);
        }
        AL10.alSourcePlay(source);
        checkOpenAlError("playing source");
    }

    /**
     * Finds the next non-playing source in round-robin order. If every
     * source is busy, the oldest cursor slot is returned anyway (the
     * caller restarts it) — for sub-second SFX that is preferable to
     * dropping the sound entirely.
     */
    private static int acquireSource() {
        if (sourceStateScratch == null) {
            return 0;
        }
        for (int attempt = 0; attempt < POOL_SIZE; attempt++) {
            int index = (nextSource + attempt) % POOL_SIZE;
            int source = SOURCES[index];
            if (source == 0) {
                continue;
            }
            sourceStateScratch.clear();
            AL10.alGetSourcei(source, AL10.AL_SOURCE_STATE, sourceStateScratch);
            int state = sourceStateScratch.get(0);
            if (state != AL10.AL_PLAYING) {
                nextSource = (index + 1) % POOL_SIZE;
                return source;
            }
        }
        int index = nextSource;
        nextSource = (index + 1) % POOL_SIZE;
        return SOURCES[index];
    }

    // ------------------------------------------------------------------
    // OpenAL object helpers (IntBuffer forms: the core 3.3.x signatures)
    // ------------------------------------------------------------------

    private static void createSourcePool() {
        IntBuffer ids = MemoryUtil.memAllocInt(POOL_SIZE);
        try {
            AL11.alGenSources(ids);
            for (int i = 0; i < POOL_SIZE; i++) {
                SOURCES[i] = ids.get(i);
            }
        } finally {
            MemoryUtil.memFree(ids);
        }
        for (int source : SOURCES) {
            if (source != 0) {
                AL10.alSourcei(source, AL10.AL_BUFFER, 0);
                AL10.alSourcei(source, AL10.AL_LOOPING, AL10.AL_FALSE);
                AL10.alSourcei(source, AL10.AL_SOURCE_RELATIVE, AL10.AL_TRUE);
                AL10.alSource3f(source, AL10.AL_POSITION, 0.0f, 0.0f, 0.0f);
                AL10.alSourcef(source, AL10.AL_GAIN, 1.0f);
                AL10.alSourcef(source, AL10.AL_PITCH, 1.0f);
            }
        }
        checkOpenAlError("creating source pool");
    }

    /**
     * Uploads one synthesised PCM buffer as AL_FORMAT_MONO16.
     * @return the buffer id, or 0 on error (logged, never thrown).
     */
    private static int createBuffer(short[] pcm, String name) {
        int[] idHolder = new int[1];
        IntBuffer ids = MemoryUtil.memAllocInt(1);
        try {
            AL11.alGenBuffers(ids);
            idHolder[0] = ids.get(0);
        } finally {
            MemoryUtil.memFree(ids);
        }
        int buffer = idHolder[0];
        if (buffer == 0) {
            System.err.println("[Audio] alGenBuffers failed for " + name);
            return 0;
        }

        ByteBuffer data = MemoryUtil.memAlloc(pcm.length * 2);
        try {
            data.order(ByteOrder.nativeOrder());
            for (short sample : pcm) {
                data.putShort(sample);
            }
            data.flip();
            AL11.alBufferData(buffer, AL10.AL_FORMAT_MONO16, data, SAMPLE_RATE);
        } finally {
            MemoryUtil.memFree(data);
        }
        if (checkOpenAlError("uploading " + name + " buffer")) {
            deleteBuffers(new int[] {buffer});
            return 0;
        }
        return buffer;
    }

    private static void deleteSources(int[] ids) {
        int count = 0;
        for (int id : ids) {
            if (id != 0) {
                count++;
            }
        }
        if (count == 0) {
            return;
        }
        IntBuffer buffer = MemoryUtil.memAllocInt(count);
        try {
            for (int id : ids) {
                if (id != 0) {
                    buffer.put(id);
                }
            }
            buffer.flip();
            AL11.alDeleteSources(buffer);
        } finally {
            MemoryUtil.memFree(buffer);
        }
    }

    private static void deleteBuffers(int[] ids) {
        int count = 0;
        for (int id : ids) {
            if (id != 0) {
                count++;
            }
        }
        if (count == 0) {
            return;
        }
        IntBuffer buffer = MemoryUtil.memAllocInt(count);
        try {
            for (int id : ids) {
                if (id != 0) {
                    buffer.put(id);
                }
            }
            buffer.flip();
            AL11.alDeleteBuffers(buffer);
        } finally {
            MemoryUtil.memFree(buffer);
        }
    }

    /** Logs (once) and clears a pending OpenAL error, if any. */
    private static boolean checkOpenAlError(String where) {
        int error = AL10.alGetError();
        if (error == AL10.AL_NO_ERROR) {
            return false;
        }
        System.err.println("[Audio] OpenAL error 0x" + Integer.toHexString(error) + " while " + where);
        return true;
    }

    // ------------------------------------------------------------------
    // Procedural synthesis (44.1 kHz mono16, returned as short[])
    // ------------------------------------------------------------------

    /** Gunshot: bright noise crack + lowpassed boom + falling sine thump, ~0.22 s. */
    private static short[] makeGunshot() {
        int samples = (int) (SAMPLE_RATE * 0.22);
        short[] pcm = new short[samples];
        double lowPassed = 0.0;
        double phase = 0.0;
        for (int i = 0; i < samples; i++) {
            double t = (double) i / SAMPLE_RATE;
            double white = RANDOM.nextDouble() * 2.0 - 1.0;
            double crack = white * Math.exp(-t * 85.0);
            lowPassed += 0.28 * (white - lowPassed);
            double boom = lowPassed * Math.exp(-t * 18.0);
            double freq = 55.0 + 115.0 * Math.exp(-t * 24.0);
            phase += 2.0 * Math.PI * freq / SAMPLE_RATE;
            double thump = Math.sin(phase) * Math.exp(-t * 20.0);
            pcm[i] = toShort(0.65 * crack + 0.85 * boom + 0.55 * thump);
        }
        return pcm;
    }

    /** Hit-confirm beep: 1175 Hz sine plus a quiet octave harmonic, ~0.09 s. */
    private static short[] makeHitBeep() {
        double duration = 0.09;
        int samples = (int) (SAMPLE_RATE * duration);
        short[] pcm = new short[samples];
        double freq = 1175.0;
        for (int i = 0; i < samples; i++) {
            double t = (double) i / SAMPLE_RATE;
            double env = Math.min(1.0, t / 0.002) * Math.exp(-t * 8.0);
            double tail = duration - 0.015; // linear fade-out on the last 15 ms
            if (t > tail) {
                env *= (duration - t) / 0.015;
            }
            double phase = 2.0 * Math.PI * freq * t;
            double v = Math.sin(phase) + 0.28 * Math.sin(2.0 * phase);
            pcm[i] = toShort(0.6 * env * v);
        }
        return pcm;
    }

    /** Footstep tick: short lowpassed noise tap with a soft 85 Hz body, ~0.07 s. */
    private static short[] makeFootstep() {
        int samples = (int) (SAMPLE_RATE * 0.07);
        short[] pcm = new short[samples];
        double lowPassed = 0.0;
        double phase = 0.0;
        for (int i = 0; i < samples; i++) {
            double t = (double) i / SAMPLE_RATE;
            double white = RANDOM.nextDouble() * 2.0 - 1.0;
            lowPassed += 0.18 * (white - lowPassed);
            phase += 2.0 * Math.PI * 85.0 / SAMPLE_RATE;
            double env = Math.min(1.0, t / 0.001);
            double tap = lowPassed * Math.exp(-t * 55.0);
            double body = Math.sin(phase) * Math.exp(-t * 45.0);
            pcm[i] = toShort(env * (0.75 * tap + 0.35 * body));
        }
        return pcm;
    }

    /** Wave-start cue: four rising sine notes (G4-C5-E5-G5), ~0.48 s total. */
    private static short[] makeWaveStartTone() {
        double[] notes = {392.0, 523.25, 659.25, 783.99};
        double noteDuration = 0.12;
        int samples = (int) (SAMPLE_RATE * noteDuration * notes.length);
        short[] pcm = new short[samples];
        for (int i = 0; i < samples; i++) {
            double t = (double) i / SAMPLE_RATE;
            int note = Math.min(notes.length - 1, (int) (t / noteDuration));
            double noteT = t - note * noteDuration;
            double env = Math.min(1.0, noteT / 0.008);
            double releaseStart = noteDuration - 0.025;
            if (noteT > releaseStart) {
                env *= (noteDuration - noteT) / 0.025;
            }
            double phase = 2.0 * Math.PI * notes[note] * noteT;
            double v = Math.sin(phase)
                    + 0.28 * Math.sin(2.0 * phase)
                    + 0.10 * Math.sin(3.0 * phase);
            pcm[i] = toShort(0.55 * env * v);
        }
        return pcm;
    }

    /**
     * Whoosh: 0.18 s filtered-noise sweep. The band sweep is approximated
     * by a one-pole lowpass whose coefficient rises to mid-buffer then
     * falls (cutoff up, then down), a rising/falling raised-sine
     * amplitude envelope (zero at both ends, so no clicks), and a quiet
     * downward sine chirp (850&rarr;220 Hz) mixed in underneath the noise.
     */
    private static short[] makeWhoosh() {
        double duration = 0.18;
        int samples = (int) (SAMPLE_RATE * duration);
        short[] pcm = new short[samples];
        double lowPassed = 0.0;
        double phase = 0.0;
        for (int i = 0; i < samples; i++) {
            double t = (double) i / SAMPLE_RATE;
            double progress = t / duration;
            double env = Math.pow(Math.sin(Math.PI * progress), 1.5);
            double white = RANDOM.nextDouble() * 2.0 - 1.0;
            double cutoff = 0.06 + 0.38 * Math.sin(Math.PI * progress);
            lowPassed += cutoff * (white - lowPassed);
            double freq = 220.0 * Math.pow(850.0 / 220.0, 1.0 - progress);
            phase += 2.0 * Math.PI * freq / SAMPLE_RATE;
            double chirp = Math.sin(phase);
            pcm[i] = toShort(env * (1.2 * lowPassed + 0.22 * chirp));
        }
        return pcm;
    }

    /**
     * Thump: 0.14 s low sine whose pitch drops linearly 110&rarr;45 Hz,
     * with a short lowpassed-noise click at the attack and an
     * exponential decay plus a linear fade-out over the last 20 ms.
     */
    private static short[] makeThump() {
        double duration = 0.14;
        int samples = (int) (SAMPLE_RATE * duration);
        short[] pcm = new short[samples];
        double phase = 0.0;
        double lowPassed = 0.0;
        for (int i = 0; i < samples; i++) {
            double t = (double) i / SAMPLE_RATE;
            double progress = t / duration;
            double freq = 110.0 - 65.0 * progress;
            phase += 2.0 * Math.PI * freq / SAMPLE_RATE;
            double env = Math.min(1.0, t / 0.002) * Math.exp(-t * 14.0);
            if (t > duration - 0.020) {
                env *= (duration - t) / 0.020;
            }
            double white = RANDOM.nextDouble() * 2.0 - 1.0;
            lowPassed += 0.25 * (white - lowPassed);
            double click = lowPassed * Math.exp(-t * 120.0);
            pcm[i] = toShort(env * 0.85 * Math.sin(phase) + 0.5 * click);
        }
        return pcm;
    }

    /**
     * Footstep thump: short low tick, ~0.08 s — lowpassed noise tap plus
     * a soft sine body dropping 75&rarr;50 Hz. Playback gain/pitch carry
     * the speed scaling (see {@link #playFootstepThump(float)}); this
     * buffer itself is synthesised neutral.
     */
    private static short[] makeFootstepThump() {
        double duration = 0.08;
        int samples = (int) (SAMPLE_RATE * duration);
        short[] pcm = new short[samples];
        double lowPassed = 0.0;
        double phase = 0.0;
        for (int i = 0; i < samples; i++) {
            double t = (double) i / SAMPLE_RATE;
            double progress = t / duration;
            double white = RANDOM.nextDouble() * 2.0 - 1.0;
            lowPassed += 0.15 * (white - lowPassed);
            double freq = 75.0 - 25.0 * progress;
            phase += 2.0 * Math.PI * freq / SAMPLE_RATE;
            double env = Math.min(1.0, t / 0.001);
            if (t > duration - 0.015) {
                env *= (duration - t) / 0.015;
            }
            double tap = lowPassed * Math.exp(-t * 70.0);
            double body = Math.sin(phase) * Math.exp(-t * 55.0);
            pcm[i] = toShort(env * (0.8 * tap + 0.45 * body));
        }
        return pcm;
    }

    private static short toShort(double v) {
        double clamped = Math.max(-1.0, Math.min(1.0, v));
        return (short) Math.round(clamped * 32767.0);
    }
}
