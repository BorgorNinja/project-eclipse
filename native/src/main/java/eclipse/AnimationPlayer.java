package eclipse;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.lang.reflect.Method;

/**
 * glTF animation-clip sampling onto a {@link Skeleton}, plus procedural
 * fallback poses when a clip is missing. Pure logic, no GL/LWJGL.
 *
 * <h2>Skeleton contract assumed (worker 7)</h2>
 * <pre>
 *     skeleton.setLocal(boneName, float[] translationXyzOrNull, float[] quatXyzwOrNull)
 *     skeleton.resetBindPose()
 *     skeleton.computeJointMatrices(float[] out16PerJoint)
 * </pre>
 * A {@code null} component means "leave that component as-is" (bind pose after
 * {@link #apply*}, which always resets first). If worker 7 chose a different
 * {@code setLocal} signature, this file needs a one-line fix in
 * {@link #safeSetLocal} — everything else is independent of it.
 *
 * <h2>Clips</h2>
 * Clips are parsed glTF data: {@link Clip} &rarr; {@link Clip.Channel}
 * (node index + path) &rarr; {@link Clip.Sampler} (input times + output values,
 * LINEAR/STEP interpolation; CUBICSPLINE is accepted with output stride
 * 3&times;components per key — in-tangent, centre value, out-tangent — and
 * sampled linearly between the centre values, documented degradation.
 * Verified all KayKit Adventurers samplers are LINEAR, so cubic handling
 * does not affect that pack.)
 * Build them with {@link Clip.Builder} / {@link Clip.Channel#translation(int, float[], float[])}
 * etc. from float arrays, or decode a whole GLB with
 * {@link #parseGlbAnimations(byte[])} (self-contained minimal parser:
 * animations/samplers/accessors/bufferViews + the BIN chunk; float and
 * normalized-integer accessors; single embedded buffer only).
 *
 * <p>Sampling: translation = lerp, rotation = shortest-path slerp, STEP =
 * hold previous key. Clip scale channels are parsed and retained in the
 * clip but NOT sampled; the only scale this player writes is the punch
 * overlay's bind-relative impact squash via {@code Skeleton.setLocalScale}.
 *
 * <h2>Node &rarr; bone mapping (supplied at construction)</h2>
 * One AnimationPlayer serves one rig/skeleton type. Pass either
 * {@code Map<Integer,String> nodeToBone} (key = glTF node index) and/or a
 * bone-name list. The list fallback ({@code boneNames.get(nodeIndex)} in
 * {@link #boneNameForNode}) is used ONLY when no explicit map was supplied
 * at all, and then the list must be indexed by node index — never by
 * skin/joint order (indexing a joint-ordered list by node index shifts
 * channels onto wrong bones). If your list is in joint order, pass an
 * explicit node&rarr;name map built from the skin's {@code joints[]}
 * (see {@link #parseGlbJointBoneNames(byte[])}). Both can be replaced later
 * via {@link #setNodeToBone} / {@link #setBoneNames}.
 *
 * <h2>State names &amp; time contract</h2>
 * Canonical states (also the {@code STATE_*} constants): {@code idle, walk,
 * run, crouch, jump, melee, gunfire, reload, death, hit}. Lookup is forgiving
 * (case/underscore-insensitive, common synonyms such as sprint/punch/shoot/
 * flinch/dead, and substring matches such as {@code walk_forward}).
 * {@code time} is clip-local seconds already advanced by the caller;
 * looping states (idle/walk/run/crouch) wrap modulo the clip duration,
 * one-shot states (jump/melee/gunfire/reload/death/hit) clamp to the end.
 * For locomotion clips advance your clock as {@code clipTime += dt * speedScale}.
 * {@code speedNorm} is used by the <em>procedural</em> poses only:
 * {@code 0} = stationary/unknown, {@code 1} = nominal (walk speed for
 * {@code walk}, run speed for {@code run}), values above 1 = faster (clamped
 * internally). {@link #applyState} returns {@code true} if a clip was sampled,
 * {@code false} if the procedural fallback was used.
 *
 * <h2>Procedural poses &amp; bind pose</h2>
 * Procedural poses are <em>deltas</em> over the bind pose (limb swings, torso
 * lean, …). To compose {@code bind * delta} the player needs bind locals:
 * supply them with {@link #setBindLocalQuat}/{@link #setBindLocalTranslation}
 * (or the map setter), or let {@link #captureBindPose(Skeleton)} opportunistically
 * probe reflective getters ({@code getBindLocalQuat/getLocalQuat/getBindTranslation/…}
 * by bone name or by joint index) after a reset. With no bind data a rotation
 * delta is applied as-is (correct only for rigs whose joint locals are near
 * identity) and translation offsets (crouch hip-drop, jump hop, death sink)
 * are skipped rather than snapping the bone to a wrong absolute position.
 * Bone resolution tries mixamorig names first
 * ({@code mixamorig:LeftArm}), then canonical names ({@code LeftUpperArm})
 * and snake/lower variants, matched exactly or by normalised name against
 * the supplied bone list (first match only — when a bone list is supplied
 * and no alias matches, the bone is left untouched rather than trying
 * every alias and risking {@code setLocal} overwrites on wrong bones),
 * via a reflective {@code hasBone}-style probe if the Skeleton offers
 * one, else (no bone list supplied) by trying every alias (unknown bones
 * are no-ops: {@code setLocal} failures are swallowed per bone).
 *
 * <p>Axis convention for procedural deltas: character facing &minus;Z
 * (the Player/Bots convention), so a positive rotation about +X swings a
 * hanging limb forward. Torso/head signs are corrected per-bone (a vertical
 * bone leans forward with the opposite X sign). If the loaded model's local
 * frame faces +Z instead, flip the signs in the {@code pose*} methods —
 * they are isolated there.
 *
 * <h2>Pose crossfade blending</h2>
 * {@link #capturePose(Skeleton)} snapshots the skeleton's current locals into
 * an opaque {@link PoseSnapshot}; {@link #blendPose(Skeleton, PoseSnapshot, float)}
 * blends the pose just applied to the skeleton toward that snapshot
 * ({@code alpha} 0 = snapshot, 1 = current pose, 1 is a no-op fast path).
 * Typical state-transition use: capture the old pose <em>before</em> sampling
 * the new state, then per frame sample the new state and call
 * {@code blendPose} with an eased 0&rarr;1 progress. Only joint nodes reachable
 * through the node&rarr;bone map (or, failing that, the snapshot's bone names)
 * are written back — see {@code blendPose} docs for why.
 *
 * <p>Not thread-safe: game-thread only. One instance per rig.
 */
public final class AnimationPlayer {

    // ------------------------------------------------------------------ states

    public static final String STATE_IDLE = "idle";
    public static final String STATE_WALK = "walk";
    public static final String STATE_RUN = "run";
    public static final String STATE_CROUCH = "crouch";
    public static final String STATE_JUMP = "jump";
    public static final String STATE_MELEE = "melee";
    public static final String STATE_GUNFIRE = "gunfire";
    public static final String STATE_RELOAD = "reload";
    public static final String STATE_DEATH = "death";
    public static final String STATE_HIT = "hit";

    // ==================================================================
    // Clip data structures
    // ==================================================================

    /** One parsed glTF animation clip: named channels over a duration. */
    public static final class Clip {
        public final String name;
        public final float duration;
        public final List<Channel> channels;

        /** glTF animation channel paths. */
        public enum Path {
            TRANSLATION, ROTATION, SCALE;

            public int components() {
                return this == ROTATION ? 4 : 3;
            }

            public static Path parse(String s) {
                if (s == null) {
                    return TRANSLATION;
                }
                try {
                    return valueOf(s.trim().toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("unknown glTF channel path \"" + s
                            + "\" (expected translation|rotation|scale)", e);
                }
            }
        }

        /** glTF sampler interpolation. CUBICSPLINE samples degrade to LINEAR (see class docs). */
        public enum Interpolation {
            LINEAR, STEP, CUBICSPLINE;

            public static Interpolation parse(String s) {
                if (s == null || s.isBlank()) {
                    return LINEAR;
                }
                try {
                    return valueOf(s.trim().toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException e) {
                    return LINEAR; // unknown token: degrade rather than fail the whole GLB
                }
            }
        }

        /** Sampler: input keyframe times + output values (already decoded to floats). */
        public static final class Sampler {
            public final float[] inputTimes;
            public final float[] outputValues;
            public final Interpolation interpolation;
            public final int componentsPerKey;

            public Sampler(float[] inputTimes, float[] outputValues, Interpolation interpolation,
                           int componentsPerKey) {
                Objects.requireNonNull(inputTimes, "inputTimes");
                Objects.requireNonNull(outputValues, "outputValues");
                if (inputTimes.length == 0) {
                    throw new IllegalArgumentException("sampler needs at least one keyframe time");
                }
                if (componentsPerKey <= 0) {
                    throw new IllegalArgumentException("componentsPerKey must be > 0, got " + componentsPerKey);
                }
                for (int i = 1; i < inputTimes.length; i++) {
                    if (inputTimes[i] < inputTimes[i - 1]) {
                        throw new IllegalArgumentException("sampler input times must be non-decreasing (index "
                                + i + ": " + inputTimes[i - 1] + " -> " + inputTimes[i] + ")");
                    }
                }
                this.interpolation = interpolation == null ? Interpolation.LINEAR : interpolation;
                int keysPerValue = this.interpolation == Interpolation.CUBICSPLINE ? 3 : 1;
                int expected = inputTimes.length * componentsPerKey * keysPerValue;
                if (outputValues.length != expected) {
                    throw new IllegalArgumentException("sampler output has " + outputValues.length
                            + " floats, expected " + expected + " (" + inputTimes.length + " keys x "
                            + componentsPerKey + " components" + (keysPerValue == 3 ? " x 3 (cubic in/value/out)" : "")
                            + ")");
                }
                this.inputTimes = inputTimes.clone();
                this.outputValues = outputValues.clone();
                this.componentsPerKey = componentsPerKey;
            }

            /** Infers components/key from input/output lengths. */
            public Sampler(float[] inputTimes, float[] outputValues, Interpolation interpolation) {
                this(inputTimes, outputValues, interpolation, inferComponents(inputTimes, outputValues, interpolation));
            }

            private static int inferComponents(float[] in, float[] out, Interpolation interpolation) {
                Objects.requireNonNull(in, "inputTimes");
                Objects.requireNonNull(out, "outputValues");
                Interpolation it = interpolation == null ? Interpolation.LINEAR : interpolation;
                int denom = in.length * (it == Interpolation.CUBICSPLINE ? 3 : 1);
                if (denom == 0 || out.length % denom != 0) {
                    throw new IllegalArgumentException("cannot infer sampler components: " + out.length
                            + " output floats for " + in.length + " input times");
                }
                return out.length / denom;
            }

            public float duration() {
                return inputTimes[inputTimes.length - 1];
            }

            public int keyCount() {
                return inputTimes.length;
            }
        }

        /** Channel: one node's path driven by one sampler. (Scale is kept but not applied.) */
        public static final class Channel {
            public final int nodeIndex;
            /** Alias of {@link #nodeIndex} (glTF field name). */
            public final int node;
            public final Path path;
            public final Sampler sampler;

            public Channel(int nodeIndex, Path path, Sampler sampler) {
                if (nodeIndex < 0) {
                    throw new IllegalArgumentException("node index must be >= 0, got " + nodeIndex);
                }
                this.nodeIndex = nodeIndex;
                this.node = nodeIndex;
                this.path = Objects.requireNonNull(path, "path");
                this.sampler = Objects.requireNonNull(sampler, "sampler");
                if (sampler.componentsPerKey != path.components()) {
                    throw new IllegalArgumentException("sampler has " + sampler.componentsPerKey
                            + " components/key but path " + path + " needs " + path.components());
                }
            }

            public Channel(int nodeIndex, Path path, float[] times, float[] values, Interpolation interpolation) {
                this(nodeIndex, path, new Sampler(times, values, interpolation, path.components()));
            }

            public static Channel translation(int node, float[] times, float[] xyzValues) {
                return new Channel(node, Path.TRANSLATION, times, xyzValues, Interpolation.LINEAR);
            }

            public static Channel rotation(int node, float[] times, float[] xyzwValues) {
                return new Channel(node, Path.ROTATION, times, xyzwValues, Interpolation.LINEAR);
            }

            public static Channel scale(int node, float[] times, float[] xyzValues) {
                return new Channel(node, Path.SCALE, times, xyzValues, Interpolation.LINEAR);
            }

            public float duration() {
                return sampler.duration();
            }

            public int getNodeIndex() {
                return nodeIndex;
            }

            public int getNode() {
                return nodeIndex;
            }

            public Path getPath() {
                return path;
            }

            public Sampler getSampler() {
                return sampler;
            }

            public float[] getTimes() {
                return sampler.inputTimes;
            }

            public float[] getValues() {
                return sampler.outputValues;
            }
        }

        public Clip(String name, float duration, List<Channel> channels) {
            this.name = name == null ? "" : name;
            List<Channel> copy = channels == null ? List.of() : List.copyOf(channels);
            float maxEnd = 0.0f;
            for (Channel c : copy) {
                maxEnd = Math.max(maxEnd, c.duration());
            }
            if (duration < 0.0f || Float.isNaN(duration)) {
                throw new IllegalArgumentException("clip duration must be >= 0, got " + duration);
            }
            this.duration = Math.max(duration, maxEnd);
            this.channels = copy;
        }

        public Clip(String name, List<Channel> channels) {
            this(name, 0.0f, channels);
        }

        public static Clip of(String name, Channel... channels) {
            return new Clip(name, List.of(channels));
        }

        public static Builder builder(String name) {
            return new Builder(name);
        }

        public String getName() {
            return name;
        }

        public float getDuration() {
            return duration;
        }

        public List<Channel> getChannels() {
            return channels;
        }

        public int channelCount() {
            return channels.size();
        }

        /** Fluent builder from plain float arrays. */
        public static final class Builder {
            private final String name;
            private final List<Channel> channels = new ArrayList<>();

            public Builder(String name) {
                this.name = Objects.requireNonNull(name, "clip name");
            }

            public Builder channel(Channel channel) {
                channels.add(Objects.requireNonNull(channel, "channel"));
                return this;
            }

            public Builder channel(int node, Path path, float[] times, float[] values, Interpolation interpolation) {
                return channel(new Channel(node, path, times, values, interpolation));
            }

            public Builder channel(int node, String path, float[] times, float[] values) {
                return channel(new Channel(node, Path.parse(path), times, values, Interpolation.LINEAR));
            }

            public Builder translation(int node, float[] times, float[] xyzValues) {
                return channel(Channel.translation(node, times, xyzValues));
            }

            public Builder rotation(int node, float[] times, float[] xyzwValues) {
                return channel(Channel.rotation(node, times, xyzwValues));
            }

            public Builder scale(int node, float[] times, float[] xyzValues) {
                return channel(Channel.scale(node, times, xyzValues));
            }

            public Clip build() {
                return new Clip(name, channels);
            }
        }
    }

    // ==================================================================
    // Instance state
    // ==================================================================

    private final LinkedHashMap<String, Clip> clipsByNormalized = new LinkedHashMap<>();
    private final LinkedHashMap<String, Clip> clipsByExact = new LinkedHashMap<>();

    private final LinkedHashMap<Integer, String> nodeToBone = new LinkedHashMap<>();
    private final List<String> boneNames = new ArrayList<>();
    /** All known bone names (map values + list), exact. */
    private final Set<String> knownBones = new LinkedHashSet<>();
    /** normalised name -> actual bone name, for alias matching. */
    private final Map<String, String> knownBonesByNormalized = new HashMap<>();

    private final Map<String, float[]> bindQuats = new HashMap<>();
    private final Map<String, float[]> bindTranslations = new HashMap<>();

    private Skeleton lastBindCaptureSkeleton;
    private Method cachedHasBoneMethod;
    private Class<?> cachedHasBoneClass;
    private boolean hasBoneSearchDone;

    public AnimationPlayer() {
    }

    /** @param nodeToBone glTF node index -> bone name (as used by {@link Skeleton}). */
    public AnimationPlayer(Map<Integer, String> nodeToBone) {
        setNodeToBone(nodeToBone);
    }

    /**
     * Bone-name list indexed by node index (see class docs). Only used as
     * the {@link #boneNameForNode} fallback when no explicit
     * node&rarr;bone map is supplied; index {@code i} must be the bone for
     * glTF node {@code i}, NOT the i-th skin joint.
     */
    public AnimationPlayer(Collection<String> boneNames) {
        setBoneNames(boneNames);
    }

    public AnimationPlayer(Map<Integer, String> nodeToBone, Collection<String> boneNames) {
        setNodeToBone(nodeToBone);
        setBoneNames(boneNames);
    }

    public AnimationPlayer(Map<Integer, String> nodeToBone,
                           Map<String, float[]> bindLocalQuatsXyzw,
                           Map<String, float[]> bindLocalTranslationsXyz) {
        setNodeToBone(nodeToBone);
        setBindPose(bindLocalQuatsXyzw, bindLocalTranslationsXyz);
    }

    // ------------------------------------------------------------------ mapping

    public void setNodeToBone(Map<Integer, String> map) {
        nodeToBone.clear();
        if (map != null) {
            nodeToBone.putAll(map);
        }
        refreshKnownBones();
    }

    public void setBoneNames(Collection<String> names) {
        boneNames.clear();
        if (names != null) {
            boneNames.addAll(names);
        }
        refreshKnownBones();
    }

    public void setBoneNames(String... names) {
        setBoneNames(names == null ? null : Arrays.asList(names));
    }

    public void addBoneNames(Collection<String> names) {
        if (names != null) {
            boneNames.addAll(names);
        }
        refreshKnownBones();
    }

    public Map<Integer, String> getNodeToBone() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(nodeToBone));
    }

    public List<String> getBoneNames() {
        return Collections.unmodifiableList(new ArrayList<>(boneNames));
    }

    /**
     * Bone name for a glTF node index, or {@code null} if unmapped.
     * The explicit {@code nodeToBone} map wins. The {@code boneNames} list
     * fallback is consulted ONLY when no explicit map was supplied at all
     * (and then the list must be indexed by node index, as documented on
     * {@link #AnimationPlayer(Collection)}): indexing a skin/joint-ordered
     * list by node index shifts channels onto wrong bones (e.g. KayKit
     * node 6 {@code upperarm.l} would resolve to joint 6 {@code wrist.l}),
     * silently producing near-bind/garbled poses for unmapped nodes.
     */
    public String boneNameForNode(int nodeIndex) {
        String name = nodeToBone.get(nodeIndex);
        if (name != null) {
            return name;
        }
        if (nodeToBone.isEmpty() && nodeIndex >= 0 && nodeIndex < boneNames.size()) {
            return boneNames.get(nodeIndex);
        }
        return null;
    }

    private void refreshKnownBones() {
        knownBones.clear();
        knownBonesByNormalized.clear();
        for (String b : nodeToBone.values()) {
            addKnown(b);
        }
        for (String b : boneNames) {
            addKnown(b);
        }
    }

    private void addKnown(String bone) {
        if (bone == null || bone.isBlank()) {
            return;
        }
        knownBones.add(bone);
        knownBonesByNormalized.putIfAbsent(normalizeKey(bone), bone);
    }

    // ------------------------------------------------------------------ bind pose data

    public void setBindLocalQuat(String boneName, float[] quatXyzw) {
        Objects.requireNonNull(boneName, "boneName");
        if (quatXyzw != null) {
            if (quatXyzw.length != 4) {
                throw new IllegalArgumentException("quat must be xyzw (4 floats), got " + quatXyzw.length);
            }
            bindQuats.put(boneName, normalizedQuat(quatXyzw));
        } else {
            bindQuats.remove(boneName);
        }
    }

    public void setBindLocalTranslation(String boneName, float[] translationXyz) {
        Objects.requireNonNull(boneName, "boneName");
        if (translationXyz != null) {
            if (translationXyz.length != 3) {
                throw new IllegalArgumentException("translation must be xyz (3 floats), got " + translationXyz.length);
            }
            bindTranslations.put(boneName, translationXyz.clone());
        } else {
            bindTranslations.remove(boneName);
        }
    }

    public void setBindPose(Map<String, float[]> quatsXyzw, Map<String, float[]> translationsXyz) {
        bindQuats.clear();
        bindTranslations.clear();
        if (quatsXyzw != null) {
            quatsXyzw.forEach(this::setBindLocalQuat);
        }
        if (translationsXyz != null) {
            translationsXyz.forEach(this::setBindLocalTranslation);
        }
        lastBindCaptureSkeleton = null; // allow reflective capture to augment missing entries
    }

    public void clearBindPose() {
        bindQuats.clear();
        bindTranslations.clear();
        lastBindCaptureSkeleton = null;
    }

    private float[] bindQuatFor(String bone) {
        float[] q = bindQuats.get(bone);
        if (q != null) {
            return q;
        }
        String norm = normalizeKey(bone);
        for (Map.Entry<String, float[]> e : bindQuats.entrySet()) {
            if (normalizeKey(e.getKey()).equals(norm)) {
                return e.getValue();
            }
        }
        return null;
    }

    private float[] bindTranslationFor(String bone) {
        float[] t = bindTranslations.get(bone);
        if (t != null) {
            return t;
        }
        String norm = normalizeKey(bone);
        for (Map.Entry<String, float[]> e : bindTranslations.entrySet()) {
            if (normalizeKey(e.getKey()).equals(norm)) {
                return e.getValue();
            }
        }
        return null;
    }

    /**
     * Best-effort reflective capture of bind locals from the skeleton:
     * resets to bind pose, then probes getters named like
     * {@code getBindLocalQuat/getBindQuat/getLocalQuat/localQuat/getBindRotation}
     * (and translation equivalents), taking a bone name or a joint index.
     * Explicitly supplied bind data is never overwritten. No-op if the
     * skeleton offers no such getters. Called lazily before procedural poses.
     */
    public void captureBindPose(Skeleton skeleton) {
        Objects.requireNonNull(skeleton, "skeleton");
        skeleton.resetBindPose();
        lastBindCaptureSkeleton = skeleton;
        captureByName(skeleton, BIND_QUAT_GETTERS, true);
        captureByName(skeleton, BIND_TRANSLATION_GETTERS, false);
        // Index-based getters, using the supplied bone-name list order.
        for (String[] getters : new String[][]{BIND_QUAT_GETTERS, BIND_TRANSLATION_GETTERS}) {
            boolean isQuat = getters == BIND_QUAT_GETTERS;
            Method m = findGetter(skeleton.getClass(), getters, Integer.TYPE);
            if (m == null) {
                m = findGetter(skeleton.getClass(), getters, Integer.class);
            }
            if (m == null) {
                continue;
            }
            for (int i = 0; i < boneNames.size(); i++) {
                String bone = boneNames.get(i);
                try {
                    Object r = m.invoke(skeleton, i);
                    storeCaptured(bone, r, isQuat);
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // absent/unusable getter for this bone: skip
                }
            }
        }
    }

    private void ensureBindCaptured(Skeleton skeleton) {
        if (lastBindCaptureSkeleton != skeleton) {
            captureBindPose(skeleton);
        }
    }

    private void captureByName(Skeleton skeleton, String[] getterNames, boolean isQuat) {
        Method m = findGetter(skeleton.getClass(), getterNames, String.class);
        if (m == null) {
            return;
        }
        Set<String> candidates = new LinkedHashSet<>();
        candidates.addAll(knownBones);
        candidates.addAll(bindQuats.keySet());
        candidates.addAll(bindTranslations.keySet());
        for (String logical : LOGICAL_BONES) {
            candidates.addAll(Arrays.asList(aliasesFor(logical)));
        }
        for (String bone : candidates) {
            try {
                Object r = m.invoke(skeleton, bone);
                storeCaptured(bone, r, isQuat);
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // unknown bone for this getter: skip
            }
        }
    }

    private void storeCaptured(String bone, Object result, boolean isQuat) {
        if (!(result instanceof float[] arr)) {
            return;
        }
        Map<String, float[]> target = isQuat ? bindQuats : bindTranslations;
        if (target.containsKey(bone)) {
            return; // never overwrite explicitly supplied data
        }
        if (isQuat && arr.length >= 4) {
            target.put(bone, normalizedQuat(Arrays.copyOf(arr, 4)));
        } else if (!isQuat && arr.length >= 3) {
            target.put(bone, Arrays.copyOf(arr, 3));
        }
    }

    private static Method findGetter(Class<?> cls, String[] names, Class<?> paramType) {
        return findMethod(cls, names, paramType, float[].class);
    }

    private static Method findMethod(Class<?> cls, String[] names, Class<?> paramType, Class<?> returnType) {
        Set<String> wanted = new HashSet<>(Arrays.asList(names));
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (wanted.contains(m.getName()) && m.getParameterCount() == 1
                        && m.getParameterTypes()[0] == paramType && m.getReturnType() == returnType) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        return null;
    }

    private static final String[] BIND_QUAT_GETTERS = {
            "getBindLocalQuat", "getBindLocalRotation", "getBindQuat", "getBindRotation",
            "bindLocalQuat", "getLocalQuat", "getLocalRotation", "localQuat"
    };
    private static final String[] BIND_TRANSLATION_GETTERS = {
            "getBindLocalTranslation", "getBindTranslation", "bindLocalTranslation",
            "getLocalTranslation", "localTranslation", "getBindPosition"
    };

    // ------------------------------------------------------------------ clip registry

    /** Registers (or replaces, by normalised name) a clip. Returns {@code this} for chaining. */
    public AnimationPlayer registerClip(Clip clip) {
        Objects.requireNonNull(clip, "clip");
        String norm = normalizeKey(clip.name);
        clipsByExact.keySet().removeIf(k -> normalizeKey(k).equals(norm));
        clipsByExact.put(clip.name, clip);
        clipsByNormalized.put(norm, clip);
        return this;
    }

    public AnimationPlayer registerClips(Clip... clips) {
        if (clips != null) {
            for (Clip c : clips) {
                registerClip(c);
            }
        }
        return this;
    }

    public AnimationPlayer registerClips(Collection<Clip> clips) {
        if (clips != null) {
            for (Clip c : clips) {
                registerClip(c);
            }
        }
        return this;
    }

    public boolean removeClip(String state) {
        Clip clip = findClip(state);
        if (clip == null) {
            return false;
        }
        clipsByExact.values().remove(clip);
        clipsByNormalized.values().remove(clip);
        return true;
    }

    public void clearClips() {
        clipsByExact.clear();
        clipsByNormalized.clear();
    }

    public int clipCount() {
        return clipsByExact.size();
    }

    public List<String> clipNames() {
        return new ArrayList<>(clipsByExact.keySet());
    }

    public boolean hasClip(String state) {
        return findClip(state) != null;
    }

    /** @return the clip for this state (exact, normalised, alias or fuzzy match), or {@code null}. */
    public Clip getClip(String state) {
        return findClip(state);
    }

    /** Alias of {@link #getClip(String)}. */
    public Clip findClip(String state) {
        if (state == null || state.isBlank() || clipsByExact.isEmpty()) {
            return null;
        }
        Clip exact = clipsByExact.get(state.trim());
        if (exact != null) {
            return exact;
        }
        String norm = normalizeKey(state);
        Clip byNorm = clipsByNormalized.get(norm);
        if (byNorm != null) {
            return byNorm;
        }
        String canonical = canonicalState(state);
        for (String alias : clipAliasesFor(canonical)) {
            Clip c = clipsByNormalized.get(alias);
            if (c != null) {
                return c;
            }
        }
        // Fuzzy: clip name starts with the canonical token (or vice versa).
        for (Map.Entry<String, Clip> e : clipsByNormalized.entrySet()) {
            String clipNorm = e.getKey();
            if (clipNorm.length() < 3) {
                continue;
            }
            boolean walkLike = canonical.equals(STATE_WALK) || canonical.equals(STATE_RUN);
            if (walkLike && clipNorm.contains("crouch") && !canonical.equals(STATE_CROUCH)) {
                continue;
            }
            if (clipNorm.startsWith(canonical) || canonical.startsWith(clipNorm)) {
                return e.getValue();
            }
        }
        return null;
    }

    /** Duration of the clip for this state, or {@code -1} if none is registered. */
    public float clipDuration(String state) {
        Clip c = findClip(state);
        return c == null ? -1.0f : c.duration;
    }

    private static String[] clipAliasesFor(String canonical) {
        return switch (canonical) {
            case STATE_IDLE -> new String[]{"idle", "idleloop", "breathing", "stand", "idlestand"};
            case STATE_WALK -> new String[]{"walk", "walking", "walkcycle", "walkforward", "locomotion", "walkloop"};
            case STATE_RUN -> new String[]{"run", "running", "sprint", "sprintcycle", "jog", "runcycle", "runloop"};
            case STATE_CROUCH -> new String[]{"crouch", "crouchidle", "crouchwalk", "crouching", "sneak", "crouchloop"};
            case STATE_JUMP -> new String[]{"jump", "jumping", "jumpcycle", "leap", "jumpup"};
            case STATE_MELEE -> new String[]{"melee", "punch", "meleepunch", "barefist", "fist", "punching",
                    "attack", "meleeattack", "punchcycle"};
            case STATE_GUNFIRE -> new String[]{"gunfire", "fire", "shoot", "shooting", "firing", "gunshot",
                    "riflefire", "pistolfire"};
            case STATE_RELOAD -> new String[]{"reload", "reloading", "reloadcycle"};
            case STATE_DEATH -> new String[]{"death", "dead", "die", "dying", "falldown", "deathfall"};
            case STATE_HIT -> new String[]{"hit", "flinch", "hurt", "damage", "hitreact", "hitreaction"};
            default -> new String[0];
        };
    }

    // ==================================================================
    // Applying clips
    // ==================================================================

    /**
     * Samples the clip registered for {@code state} (looping). Returns
     * {@code false} and leaves the skeleton untouched if no clip matches.
     */
    public boolean applyClip(String state, float time, Skeleton skeleton) {
        return applyClip(state, time, skeleton, true);
    }

    public boolean applyClip(String state, float time, Skeleton skeleton, boolean loop) {
        Clip clip = findClip(state);
        if (clip == null) {
            return false;
        }
        sampleClip(clip, time, skeleton, loop);
        return true;
    }

    /** Samples a specific clip (looping by default). {@code null} clip = no-op, returns false. */
    public boolean applyClip(Clip clip, float time, Skeleton skeleton) {
        return applyClip(clip, time, skeleton, true);
    }

    public boolean applyClip(Clip clip, float time, Skeleton skeleton, boolean loop) {
        if (clip == null) {
            return false;
        }
        sampleClip(clip, time, skeleton, loop);
        return true;
    }

    private void sampleClip(Clip clip, float time, Skeleton skeleton, boolean loop) {
        Objects.requireNonNull(skeleton, "skeleton");
        if (Float.isNaN(time)) {
            time = 0.0f;
        }
        skeleton.resetBindPose();
        PoseBuffer buffer = new PoseBuffer(this, skeleton);
        for (Clip.Channel channel : clip.channels) {
            if (channel.path == Clip.Path.SCALE) {
                continue; // clip scale channels are not sampled (only the punch overlay squash writes scale)
            }
            String bone = boneNameForNode(channel.nodeIndex);
            if (bone == null) {
                continue; // unmapped node: cannot place on this skeleton
            }
            float[] value = sampleChannel(channel, time, loop);
            if (channel.path == Clip.Path.TRANSLATION) {
                buffer.putTranslationBone(bone, value);
            } else {
                buffer.putRotationBone(bone, value);
            }
        }
        buffer.flush();
    }

    private static float[] sampleChannel(Clip.Channel channel, float time, boolean loop) {
        Clip.Sampler sampler = channel.sampler;
        float[] times = sampler.inputTimes;
        float start = times[0];
        float end = times[times.length - 1];
        float t = time;
        if (loop) {
            // Wrap over THIS sampler's own [start, end] span, not the clip
            // duration: clip.duration can exceed a sampler's end (a longer
            // channel elsewhere, or an explicit duration), which would hold
            // the last key and then jump at the wrong phase.
            float span = end - start;
            if (span > 0.0f) {
                t = start + wrapPositive(t - start, span);
            }
        } else {
            t = Math.max(start, Math.min(end, t));
        }
        int comps = sampler.componentsPerKey;
        boolean cubic = sampler.interpolation == Clip.Interpolation.CUBICSPLINE;
        float[] values = sampler.outputValues;

        if (times.length == 1 || t <= start) {
            return extractValue(values, 0, comps, cubic, channel.path);
        }
        if (t >= end) {
            return extractValue(values, times.length - 1, comps, cubic, channel.path);
        }
        // Find segment [i, i+1] containing t (linear scan; key counts are small).
        int i = 0;
        while (i < times.length - 2 && times[i + 1] <= t) {
            i++;
        }
        if (sampler.interpolation == Clip.Interpolation.STEP) {
            return extractValue(values, i, comps, cubic, channel.path);
        }
        float t0 = times[i];
        float t1 = times[i + 1];
        float alpha = t1 > t0 ? (t - t0) / (t1 - t0) : 0.0f;
        alpha = Math.max(0.0f, Math.min(1.0f, alpha));
        float[] a = extractValue(values, i, comps, cubic, channel.path);
        float[] b = extractValue(values, i + 1, comps, cubic, channel.path);
        if (channel.path == Clip.Path.ROTATION) {
            return slerp(a, b, alpha);
        }
        float[] out = new float[comps];
        for (int c = 0; c < comps; c++) {
            out[c] = a[c] + (b[c] - a[c]) * alpha;
        }
        // Loop-seam smoothing (TRANSLATION + LINEAR only; STEP returns above
        // and CUBICSPLINE is excluded): when the first and last keys differ,
        // the wrap end->start pops (the hips-bob kink in locomotion loops).
        // Over the final 10% of the span, blend the sampled value toward the
        // first key with a smoothstep weight (0 at 90%, 1 at the wrap), so
        // the value arriving at the seam equals the first key and the loop
        // is continuous. No-op when first==last (already seamless — blending
        // would only distort the approach and add a kink at 90%).
        // Risk: deliberately distorts AUTHORED motion in the final 10% of
        // non-seamless translation channels (it pulls toward the first key
        // early); rotations, STEP and CUBIC channels are untouched. Isolated
        // in this block if it ever needs reverting.
        if (loop && !cubic && channel.path == Clip.Path.TRANSLATION && end > start) {
            float pos = (t - start) / (end - start);
            if (pos > 0.9f && pos < 1.0f) {
                float[] first = extractValue(values, 0, comps, cubic, channel.path);
                float[] last = extractValue(values, times.length - 1, comps, cubic, channel.path);
                boolean differs = false;
                for (int c = 0; c < comps; c++) {
                    if (first[c] != last[c]) {
                        differs = true;
                        break;
                    }
                }
                if (differs) {
                    float w = smoothstep(0.9f, 1.0f, pos);
                    for (int c = 0; c < comps; c++) {
                        out[c] = lerp(out[c], first[c], w);
                    }
                }
            }
        }
        return out;
    }

    private static float[] extractValue(float[] values, int key, int comps, boolean cubic, Clip.Path path) {
        // LINEAR/STEP stride = comps; CUBICSPLINE stride = 3*comps
        // (in-tangent, centre value, out-tangent) — centre at base+comps.
        // (Verified: all KayKit Adventurers samplers are LINEAR, so cubic
        // stride handling does not affect that pack.)
        int stride = comps * (cubic ? 3 : 1);
        int base = key * stride + (cubic ? comps : 0); // cubic: skip in-tangent, take centre value
        float[] out = new float[comps];
        System.arraycopy(values, base, out, 0, comps);
        if (path == Clip.Path.ROTATION) {
            return normalizedQuat(out);
        }
        return out;
    }

    /** Wraps {@code v} into {@code [0, span)} (span &gt; 0), safe for negative v. */
    public static float wrapTime(float v, float span) {
        if (span <= 0.0f || Float.isNaN(span)) {
            return v;
        }
        return wrapPositive(v, span);
    }

    private static float wrapPositive(float v, float span) {
        float r = v - (float) Math.floor(v / span) * span;
        if (r >= span) {
            r -= span;
        }
        if (r < 0.0f) {
            r += span;
        }
        return r;
    }

    // ==================================================================
    // Pose snapshot & crossfade blending
    // ==================================================================

    /**
     * Opaque, immutable snapshot of a skeleton's current local pose, created
     * by {@link #capturePose(Skeleton)}. Storage is node-indexed (one
     * translation xyz + one rotation xyzw per glTF node, sized by the node
     * count probed at capture) plus a bone-name-indexed copy of the joint
     * locals used only as a write-back fallback (see {@link #blendPose}).
     * All arrays are defensively copied on construction and on every accessor
     * call, so later mutation of the source skeleton — or of a returned
     * array — never alters the snapshot. There is deliberately no mutator.
     */
    public static final class PoseSnapshot {
        /** Per-node local translations, nodeCount*3 (glTF node order). */
        private final float[] translations;
        /** Per-node local rotations xyzw, nodeCount*4 (glTF node order). */
        private final float[] quats;
        /** Joint (bone) names at capture, in skin order; may be empty. */
        private final String[] boneNames;
        /** Per-joint local translations aligned with {@link #boneNames}, jointCount*3. */
        private final float[] boneTranslations;
        /** Per-joint local rotations xyzw aligned with {@link #boneNames}, jointCount*4. */
        private final float[] boneQuats;

        private PoseSnapshot(float[] translations, float[] quats, String[] boneNames,
                             float[] boneTranslations, float[] boneQuats) {
            int nodes = translations == null ? 0 : translations.length / 3;
            this.translations = translations == null ? new float[0] : Arrays.copyOf(translations, nodes * 3);
            this.quats = quats == null ? new float[nodes * 4] : Arrays.copyOf(quats, nodes * 4);
            int joints = boneNames == null ? 0 : boneNames.length;
            this.boneNames = boneNames == null ? new String[0] : boneNames.clone();
            this.boneTranslations = boneTranslations == null
                    ? new float[joints * 3] : Arrays.copyOf(boneTranslations, joints * 3);
            this.boneQuats = boneQuats == null
                    ? new float[joints * 4] : Arrays.copyOf(boneQuats, joints * 4);
        }

        /** Number of glTF nodes captured (all nodes, not just joints). */
        public int nodeCount() {
            return translations.length / 3;
        }

        /** Number of joint (bone) names captured; 0 if none could be read by name. */
        public int jointCount() {
            return boneNames.length;
        }

        /**
         * Defensive copy of the captured local translation (xyz) of glTF node
         * {@code nodeIndex}.
         *
         * @throws IllegalArgumentException if {@code nodeIndex} is outside
         *                                  {@code 0..nodeCount()-1} (same failure
         *                                  style as {@code Skeleton.getLocalTranslation(int)})
         */
        public float[] translationForNode(int nodeIndex) {
            if (nodeIndex < 0 || nodeIndex >= nodeCount()) {
                throw new IllegalArgumentException("nodeIndex " + nodeIndex
                        + " outside 0.." + (nodeCount() - 1));
            }
            return Arrays.copyOfRange(translations, nodeIndex * 3, nodeIndex * 3 + 3);
        }

        /** Defensive copy of the captured local rotation (xyzw) of glTF node {@code nodeIndex}. */
        public float[] quatForNode(int nodeIndex) {
            if (nodeIndex < 0 || nodeIndex >= nodeCount()) {
                throw new IllegalArgumentException("nodeIndex " + nodeIndex
                        + " outside 0.." + (nodeCount() - 1));
            }
            return Arrays.copyOfRange(quats, nodeIndex * 4, nodeIndex * 4 + 4);
        }

        /** Defensive copy of the captured translation of joint {@code bone}, or {@code null} if not captured. */
        public float[] translationForBone(String bone) {
            int j = jointIndexOf(bone);
            return j < 0 ? null : Arrays.copyOfRange(boneTranslations, j * 3, j * 3 + 3);
        }

        /** Defensive copy of the captured rotation (xyzw) of joint {@code bone}, or {@code null} if not captured. */
        public float[] quatForBone(String bone) {
            int j = jointIndexOf(bone);
            return j < 0 ? null : Arrays.copyOfRange(boneQuats, j * 4, j * 4 + 4);
        }

        private int jointIndexOf(String bone) {
            if (bone == null) {
                return -1;
            }
            for (int j = 0; j < boneNames.length; j++) {
                if (bone.equals(boneNames[j])) {
                    return j;
                }
            }
            return -1;
        }
    }

    /**
     * Captures {@code skeleton}'s CURRENT local pose (no bind reset) into a
     * new {@link PoseSnapshot}: per-node translations/quaternions for every
     * glTF node, plus a per-joint-name copy. Call this on the old state
     * <em>before</em> sampling the new state, then crossfade with
     * {@link #blendPose}.
     *
     * <p>{@code Skeleton} exposes no node-count / node-name accessor (its
     * {@code Template} is private), so the node count is probed with the
     * package-private node-indexed getters {@code getLocalTranslation(int)} /
     * {@code getLocalQuat(int)} (same package): indices {@code 0,1,2,...}
     * until the first {@link IllegalArgumentException}, which marks the node
     * count. This is O(nodeCount) once per call — intended per state
     * transition, not per frame.
     */
    public PoseSnapshot capturePose(Skeleton skeleton) {
        Objects.requireNonNull(skeleton, "skeleton");
        List<float[]> nodeTrans = new ArrayList<>();
        List<float[]> nodeQuats = new ArrayList<>();
        for (int node = 0; ; node++) {
            float[] t;
            float[] q;
            try {
                t = skeleton.getLocalTranslation(node);
                q = skeleton.getLocalQuat(node);
            } catch (IllegalArgumentException e) {
                break; // first out-of-range index == node count
            }
            if (t == null || t.length < 3 || q == null || q.length < 4) {
                break; // defensive: inconsistent getter, stop probing here
            }
            nodeTrans.add(Arrays.copyOf(t, 3));
            nodeQuats.add(Arrays.copyOf(q, 4));
        }
        float[] flatTrans = new float[nodeTrans.size() * 3];
        float[] flatQuats = new float[nodeQuats.size() * 4];
        for (int i = 0; i < nodeTrans.size(); i++) {
            System.arraycopy(nodeTrans.get(i), 0, flatTrans, i * 3, 3);
            System.arraycopy(nodeQuats.get(i), 0, flatQuats, i * 4, 4);
        }

        // Per-joint-name copy (write-back fallback for blendPose when this
        // player has no node->bone map). Only bones readable by name are kept.
        String[] joints;
        try {
            joints = skeleton.boneNames();
        } catch (RuntimeException e) {
            joints = new String[0];
        }
        List<String> names = new ArrayList<>();
        List<float[]> jointTrans = new ArrayList<>();
        List<float[]> jointQuats = new ArrayList<>();
        if (joints != null) {
            for (String bone : joints) {
                if (bone == null || names.contains(bone)) {
                    continue;
                }
                float[] t;
                float[] q;
                try {
                    t = skeleton.getLocalTranslation(bone);
                    q = skeleton.getLocalQuat(bone);
                } catch (RuntimeException e) {
                    continue; // joint not addressable by name on this skeleton
                }
                if (t == null || t.length < 3 || q == null || q.length < 4) {
                    continue;
                }
                names.add(bone);
                jointTrans.add(Arrays.copyOf(t, 3));
                jointQuats.add(Arrays.copyOf(q, 4));
            }
        }
        float[] flatJointTrans = new float[jointTrans.size() * 3];
        float[] flatJointQuats = new float[jointQuats.size() * 4];
        for (int i = 0; i < jointTrans.size(); i++) {
            System.arraycopy(jointTrans.get(i), 0, flatJointTrans, i * 3, 3);
            System.arraycopy(jointQuats.get(i), 0, flatJointQuats, i * 4, 4);
        }
        return new PoseSnapshot(flatTrans, flatQuats,
                names.toArray(new String[0]), flatJointTrans, flatJointQuats);
    }

    /**
     * Blends the pose currently applied to {@code skeleton} toward
     * {@code from}: translations are lerped and rotations slerped
     * ({@code slerp(from, current, alpha)}) per blended bone.
     *
     * <ul>
     *   <li>{@code alpha} is clamped to [0,1] (NaN treated as 1): 0 copies
     *       {@code from} exactly, 1 is a no-op fast path (current pose kept,
     *       nothing written).</li>
     *   <li>{@code from == null} (or {@code skeleton == null}) is a no-op.</li>
     *   <li>Both components are written explicitly per bone — passing
     *       {@code null} to {@code setLocal} would restore that component's
     *       bind value instead of keeping the blended/current one.</li>
     * </ul>
     *
     * <p><b>Which bones are blended.</b> {@code Skeleton.setLocal} is
     * addressed by bone/node NAME and there is no set-by-node-index API (and
     * no node-name-by-index accessor on {@code Skeleton}), so write-back goes
     * through names. Primary path: iterate this player's
     * {@code nodeToBone} entries (node index &rarr; bone name) and blend those
     * joints, reading {@code from} by node index and current by node index.
     * If no explicit map was supplied, the node-indexed {@code boneNames}
     * list fallback ({@link #boneNameForNode}) is used the same way. Only if
     * neither yields a candidate does it fall back to the snapshot's
     * captured bone names, reading current by name. <b>Unmapped nodes
     * (non-joint ancestors etc.) keep their current locals untouched</b> —
     * they are never written by clip sampling either, so they stay at bind,
     * which is the correct crossfade behaviour for them. A snapshot captured
     * from a different rig blends only bones whose names/indices resolve on
     * this skeleton; unresolvable bones are skipped ({@code setLocal}
     * failures are swallowed per bone).
     *
     * <p>Typical per-frame use during a transition: sample the new state
     * first ({@link #applyState}/{@link #applyClip} resets to bind and
     * applies it), then {@code blendPose(sk, snapshotOfOldPose, easedProgress)}.
     */
    public void blendPose(Skeleton skeleton, PoseSnapshot from, float alpha) {
        if (skeleton == null || from == null || Float.isNaN(alpha)) {
            return;
        }
        float a = clamp(alpha, 0.0f, 1.0f);
        if (a >= 1.0f) {
            return; // fast path: alpha=1 keeps the current pose exactly
        }
        Set<String> seen = new HashSet<>();
        boolean attemptedMapped = false;
        if (!nodeToBone.isEmpty()) {
            for (Map.Entry<Integer, String> e : nodeToBone.entrySet()) {
                Integer nodeIdx = e.getKey();
                String bone = e.getValue();
                if (nodeIdx == null || bone == null || bone.isBlank()) {
                    continue;
                }
                int node = nodeIdx;
                if (node < 0 || node >= from.nodeCount() || !seen.add(bone)) {
                    continue;
                }
                attemptedMapped = true;
                blendPoseNode(skeleton, bone, node, from, a);
            }
        } else if (!boneNames.isEmpty()) {
            int limit = Math.min(from.nodeCount(), boneNames.size());
            for (int node = 0; node < limit; node++) {
                String bone = boneNameForNode(node);
                if (bone == null || bone.isBlank() || !seen.add(bone)) {
                    continue;
                }
                attemptedMapped = true;
                blendPoseNode(skeleton, bone, node, from, a);
            }
        }
        if (!attemptedMapped) {
            // Fallback: snapshot's bone-name-indexed locals, current read by name.
            for (int j = 0; j < from.boneNames.length; j++) {
                String bone = from.boneNames[j];
                if (bone == null || bone.isBlank() || !seen.add(bone)) {
                    continue;
                }
                blendPoseBone(skeleton, bone, j, from, a);
            }
        }
    }

    private void blendPoseNode(Skeleton skeleton, String bone, int node, PoseSnapshot from, float alpha) {
        float[] fromT = Arrays.copyOfRange(from.translations, node * 3, node * 3 + 3);
        float[] fromQ = Arrays.copyOfRange(from.quats, node * 4, node * 4 + 4);
        float[] curT;
        float[] curQ;
        try {
            curT = skeleton.getLocalTranslation(node);
            curQ = skeleton.getLocalQuat(node);
        } catch (RuntimeException e) {
            return; // node index not valid on this skeleton: keep its pose
        }
        if (curT == null || curT.length < 3 || curQ == null || curQ.length < 4) {
            return;
        }
        safeSetLocal(skeleton, bone,
                blendTranslationPose(fromT, curT, alpha),
                blendQuatPose(fromQ, curQ, alpha));
    }

    private void blendPoseBone(Skeleton skeleton, String bone, int joint, PoseSnapshot from, float alpha) {
        float[] fromT = Arrays.copyOfRange(from.boneTranslations, joint * 3, joint * 3 + 3);
        float[] fromQ = Arrays.copyOfRange(from.boneQuats, joint * 4, joint * 4 + 4);
        float[] curT = tryCurrentTranslation(skeleton, bone);
        float[] curQ = tryCurrentQuat(skeleton, bone);
        if (curT == null || curQ == null) {
            return;
        }
        safeSetLocal(skeleton, bone,
                blendTranslationPose(fromT, curT, alpha),
                blendQuatPose(fromQ, curQ, alpha));
    }

    /** Lerp toward {@code from}: alpha 0 copies {@code from} exactly, alpha 1 would keep {@code current}. */
    private static float[] blendTranslationPose(float[] from, float[] current, float alpha) {
        if (alpha == 0.0f) {
            return Arrays.copyOf(from, 3);
        }
        float[] out = new float[3];
        for (int c = 0; c < 3; c++) {
            out[c] = lerp(from[c], current[c], alpha);
        }
        return out;
    }

    /** Slerp {@code slerp(from, current, alpha)}; alpha 0 copies {@code from} exactly. */
    private static float[] blendQuatPose(float[] from, float[] current, float alpha) {
        if (alpha == 0.0f) {
            return Arrays.copyOf(from, 4);
        }
        return slerp(from, current, alpha);
    }

    // ==================================================================
    // State dispatch: clip if present, procedural otherwise
    // ==================================================================

    /**
     * Applies {@code state} at clip-local {@code time}. If a clip matches, it
     * is sampled (looping for idle/walk/run/crouch, clamped otherwise) and
     * this returns {@code true}; otherwise the procedural pose for the state
     * is applied and this returns {@code false}.
     */
    public boolean applyState(String state, float time, float speedNorm, Skeleton skeleton) {
        Objects.requireNonNull(skeleton, "skeleton");
        Clip clip = findClip(state);
        if (clip != null) {
            boolean loop = isLoopingState(canonicalState(state));
            sampleClip(clip, time, skeleton, loop);
            return true;
        }
        applyProcedural(state, time, speedNorm, skeleton);
        return false;
    }

    // ==================================================================
    // Weight overlay: additive deltas ON TOP of an already-applied clip pose
    // ==================================================================

    /** Assumed gait periods (s) for overlay phase; KayKit Running_A = 0.8, Walking_A ~= 1.067. */
    private static final float OVERLAY_RUN_PERIOD = 0.8f;
    private static final float OVERLAY_WALK_PERIOD = 1.067f;
    /** Assumed punch window (s): the caller's punch clock is stretched over this window. */
    private static final float OVERLAY_PUNCH_PERIOD = 0.95f;
    /** PUNCH chain overlap: forearm envelope sampled this many seconds behind the upper arm. */
    private static final float OVERLAY_PUNCH_FOREARM_LAG_S = 0.06f;
    /** PUNCH chain overlap: hand envelope sampled this many seconds behind the upper arm (0.06 s behind forearm). */
    private static final float OVERLAY_PUNCH_HAND_LAG_S = 0.12f;
    /** Additive forearm drive as a fraction of the lagged upper-arm pitch (relative delta, not an absolute pose). */
    private static final float OVERLAY_PUNCH_FOREARM_DRIVE = 0.60f;
    /** Additive hand/wrist drive as a fraction of the lagged upper-arm pitch (relative delta, not an absolute pose). */
    private static final float OVERLAY_PUNCH_HAND_DRIVE = 0.35f;
    /** Impact squash: max fractional shortening along the forearm at strike peak (bind-relative). */
    private static final float OVERLAY_PUNCH_SQUASH_ALONG = 0.12f;
    /** Impact squash: max fractional bulge across the forearm at strike peak (bind-relative). */
    private static final float OVERLAY_PUNCH_SQUASH_BULGE = 0.08f;
    /** RUN/WALK arm-vs-torso lag (rad of gait phase): arms use sin(phase - this), torso yaw/gait use sin(phase). */
    private static final float ARM_TORSO_LAG_RAD = 0.15f;
    /** Walk amplitudes are this fraction of the equivalent run amplitudes. */
    private static final float OVERLAY_WALK_SCALE = 0.6f;

    private static final String[] CURRENT_QUAT_GETTERS = {
            "getLocalQuat", "getLocalRotation", "localQuat", "getCurrentLocalQuat", "currentLocalQuat"
    };
    private static final String[] CURRENT_TRANSLATION_GETTERS = {
            "getLocalTranslation", "localTranslation", "getCurrentLocalTranslation", "currentLocalTranslation"
    };

    /**
     * Adds a weight/exaggeration layer on top of the pose already applied to
     * {@code skeleton} by {@link #applyClip}/{@link #applyState} (call this
     * AFTER that call, every frame, with the same clip-local clock {@code t}
     * that was sampled; re-sampling the clip resets the skeleton to bind
     * first, so clip-then-overlay per frame is idempotent, whereas calling
     * the overlay twice without re-sampling would accumulate deltas).
     *
     * <p><b>Why not a {@link PoseBuffer}?</b> A clip absolute in a PoseBuffer
     * suppresses any logical (bind-relative) delta for the same bone in the
     * same buffer, and a fresh buffer would compose {@code bind * delta},
     * replacing the clip rotation. So the overlay deliberately bypasses
     * PoseBuffer: it reads each bone's CURRENT local quaternion/translation
     * ({@link #currentQuat}), right-multiplies the delta
     * ({@code current * deltaQuat}) and writes the absolute result back
     * with {@code setLocal}. The current translation is also passed back
     * explicitly on rotation writes (and vice versa) because
     * {@code setLocal(bone, null, q)} / {@code (bone, t, null)} restore the
     * bind component instead of leaving the clip value alone.
     *
     * <p><b>Signs (KayKit, front = +Z).</b> On the KayKit Knight rig the
     * character's right side is -X (e.g. {@code upperarm.r} sits at
     * x = -0.212 while {@code upperarm.l} is at +0.212) and the
     * hips/spine/chest bind locals are identity, so their local axes equal
     * the parent axes: +X is mediolateral, +Y is up, +Z is forward.
     * Rotation about X by +theta tilts an up-vector (+Y, the spine) toward
     * +Z (forward lean: positive pitch) and a hanging down-vector toward
     * -Z, so a hanging limb swings forward with NEGATIVE pitch about the
     * parent X axis. Rotation about Y by +theta rotates the forward vector
     * (+Z) toward +X (character's left) and carries the right-side (-X)
     * shoulder toward +Z: positive yaw is the right-punch strike twist,
     * negative yaw is the windup coil. These are exactly the sign flips of
     * the -Z procedural defaults in the {@code pose*} methods, as already
     * applied to the KayKit crouch pose (spine/chest positive pitch =
     * forward lean there too).
     *
     * <p><b>Upper arms.</b> The KayKit upperarm bind quat permutes the
     * axes (local +Y, the shoulder-to-elbow direction, maps to outward
     * parent -/+X; local +X maps to parent -/+Z; local +Z maps to parent
     * +Y), so a plain local {@code pitchQuat} on the upper arm would raise
     * or lower it in the frontal plane instead of swinging it
     * forward/back. The overlay therefore applies shoulder pitch about
     * the parent (chest-frame) mediolateral X axis, conjugated into a
     * bone-local delta ({@code current^-1 * pitch * current}) and applied
     * as {@code current * deltaLocal}. The swing angle magnitude is
     * preserved exactly, and the result coincides with a plain
     * {@code pitchQuat} whenever the current upper-arm local is near
     * identity.
     *
     * <p>RUN/WALK (walk amplitudes scaled by 0.6):
     * spine+chest pitch lean forward by a combined
     * {@code 0.10 + 0.14 * speedNorm} rad (split evenly, as in the
     * procedural walk), a gait-synced hips pitch rock and a twice-per-cycle
     * hips bob (phase {@code 2*pi*t/period}), and an upper-arm swing boost
     * of {@code 0.25 * speedNorm} rad opposite the same-side leg. Arm swing
     * is lagged {@code 0.15} rad of gait phase behind the torso/gait phase
     * ({@code sin(phase - 0.15)} vs {@code sin(phase)}), so the arms trail
     * the torso yaw/rock instead of moving rigidly with it. This method
     * deliberately applies NO ankle/foot delta: the ankle compensation
     * already exists exactly once in the base pose (the clip foot channel,
     * or the procedural {@code poseWalkImpl} foot term) and adding one here
     * would double-apply it. The procedural walk/run pose applies the same
     * absolute {@code sin(phase - 0.15)} arm phase, so clip+overlay and
     * procedural+overlay both keep a single 0.15 rad lag (never 0.30).
     * PUNCH (window 0.95 s, phase clamped to
     * [0,1]): windup coils the torso to -0.35 rad total yaw (hips/spine/
     * chest split 0.20/0.35/0.45) with the right arm cocked back; the
     * strike snaps the torso to +0.5 rad with a small overshoot bump, the
     * right upper arm pitches forward 0.9 rad and the hips shift forward;
     * recovery eases out back to neutral. Joint-chain overlap: the upper
     * arm envelope is sampled at {@code p}, the forearm extension envelope
     * at {@code t - 0.06s} and the hand envelope at {@code t - 0.12s}
     * (lagged times clamped to the punch window, so early frames sample
     * the neutral envelope rather than negative time), giving a whip-like
     * upper-arm &rarr; forearm &rarr; hand sequence on strike and a trailing
     * follow-through on recovery. Forearm/hand deltas are small RELATIVE
     * drives proportional to the lagged upper-arm pitch (0.60x / 0.35x),
     * not absolute poses, so they add to whatever forearm/hand the base
     * clip already has. At strike peak the striking forearm gets a brief
     * bind-relative impact squash via {@code Skeleton.setLocalScale}
     * (shortened 12% along the limb, bulged 8% across; cubed positive
     * shift envelope sampled at the forearm-lagged phase, so it peaks
     * with the forearm arrival and decays through early recovery).
     * Other states are a no-op. When
     * this method is never called, all existing behaviour is unchanged.
     */
    public void applyWeightOverlay(String state, float t, float speedNorm, Skeleton skeleton) {
        Objects.requireNonNull(skeleton, "skeleton");
        String canonical = canonicalState(state);
        float time = Float.isNaN(t) ? 0.0f : t;
        switch (canonical) {
            case STATE_RUN -> applyRunWalkOverlay(skeleton, time, sanitizeSpeed(speedNorm), false);
            case STATE_WALK -> applyRunWalkOverlay(skeleton, time, sanitizeSpeed(speedNorm), true);
            case STATE_MELEE -> applyPunchOverlay(skeleton, time);
            default -> {
                // idle/crouch/jump/gunfire/reload/death/hit: no weight overlay
            }
        }
    }

    private void applyRunWalkOverlay(Skeleton skeleton, float t, float speedNorm, boolean walk) {
        float scale = walk ? OVERLAY_WALK_SCALE : 1.0f;
        float period = walk ? OVERLAY_WALK_PERIOD : OVERLAY_RUN_PERIOD;
        float effSpeed = clamp(speedNorm, 0.0f, 2.0f);
        float phase = (float) (Math.PI * 2.0 * t / period);
        float s = (float) Math.sin(phase); // >0: left leg forward (procedural convention)

        // Forward torso lean: keep moderate so authored Running_A forward
        // lean does not stack into an exaggerated hunch (+pitch tips +Y toward +Z).
        float lean = (0.07f + 0.07f * effSpeed) * scale;
        applyOverlayDelta(skeleton, L_SPINE, pitchQuat(lean * 0.5f));
        applyOverlayDelta(skeleton, L_CHEST, pitchQuat(lean * 0.5f));

        // Hips/root pitch rock, synced to the gait (forward as the left
        // leg comes through); +pitch tips the hips' up-vector forward.
        float rock = 0.045f * scale * clamp(effSpeed, 0.25f, 1.5f) * s;
        if (rock != 0.0f) {
            applyOverlayDelta(skeleton, L_HIPS, pitchQuat(rock));
        }

        // Hips bob: drops twice per gait cycle from the clip's current
        // hips translation (offset is in the hips' parent/root frame).
        float bobAmp = 0.05f * scale * clamp(0.4f + 0.6f * effSpeed, 0.4f, 1.6f);
        float bobY = -bobAmp * (0.5f - 0.5f * (float) Math.cos(2.0 * phase));
        if (bobY != 0.0f) {
            applyOverlayTransOffset(skeleton, L_HIPS, 0.0f, bobY, 0.0f);
        }

        // Arm swing boost opposite the same-side leg: left arm back when
        // s>0 (left leg forward), right arm forward. Parent-X pitch sign:
        // positive swings a hanging arm backward, negative forward.
        // Arm-vs-torso lag: arms use sin(phase - 0.15), i.e. they peak
        // 0.15 rad of gait phase AFTER the torso rock above (which uses s
        // at the unshifted phase), so the swing trails the torso yaw/rock.
        // No ankle/foot term here (see applyWeightOverlay docs): the base
        // pose's single ankle compensation must not be double-applied.
        float sArm = (float) Math.sin(phase - ARM_TORSO_LAG_RAD);
        float armAmp = 0.25f * effSpeed * scale;
        if (armAmp != 0.0f) {
            applyParentPitchOverlay(skeleton, L_UPPER_ARM_L, sArm * armAmp);
            applyParentPitchOverlay(skeleton, L_UPPER_ARM_R, -sArm * armAmp);
        }
    }

    private void applyPunchOverlay(Skeleton skeleton, float t) {
        float p = clamp(t / OVERLAY_PUNCH_PERIOD, 0.0f, 1.0f);
        float yawTotal = punchYawTotalAt(p);
        float armPitch = punchArmPitchAt(p);
        float shiftEnv = punchShiftAt(p);

        // Joint-chain overlap (envelopes SAMPLED at lagged times, never
        // accumulated): torso + upper arm drive at p, the forearm extension
        // envelope is sampled at t-0.06s and the hand envelope at t-0.12s,
        // each clamped back into the punch window. Clamping means the
        // forearm/hand stay at the neutral (p=0) envelope for the first
        // 0.06s/0.12s while the upper arm is already coiling, and on strike
        // the hand is still finishing the forearm's motion 0.06s after the
        // forearm does — the whip lag also trails into recovery.
        // Forearm/hand values are relative drives proportional to the
        // lagged upper-arm pitch (same sign convention as the procedural
        // elbow: + = flex/cock back, - = extend forward), applied as local
        // pitch deltas on top of the base clip pose.
        float pForearm = clamp((t - OVERLAY_PUNCH_FOREARM_LAG_S) / OVERLAY_PUNCH_PERIOD, 0.0f, 1.0f);
        float forearmPitch = OVERLAY_PUNCH_FOREARM_DRIVE * punchArmPitchAt(pForearm);
        float pHand = clamp((t - OVERLAY_PUNCH_HAND_LAG_S) / OVERLAY_PUNCH_PERIOD, 0.0f, 1.0f);
        float handPitch = OVERLAY_PUNCH_HAND_DRIVE * punchArmPitchAt(pHand);

        // Torso yaw split hips/spine/chest 0.20/0.35/0.45 so the combined
        // twist at the chest equals yawTotal. +yaw carries the right
        // (-X) shoulder toward +Z (strike); -yaw coils it back (windup).
        if (yawTotal != 0.0f) {
            applyOverlayDelta(skeleton, L_HIPS, yawQuat(yawTotal * 0.20f));
            applyOverlayDelta(skeleton, L_SPINE, yawQuat(yawTotal * 0.35f));
            applyOverlayDelta(skeleton, L_CHEST, yawQuat(yawTotal * 0.45f));
        }
        if (armPitch != 0.0f) {
            applyParentPitchOverlay(skeleton, L_UPPER_ARM_R, armPitch);
        }
        if (forearmPitch != 0.0f) {
            applyOverlayDelta(skeleton, L_FOREARM_R, pitchQuat(forearmPitch));
        }
        if (handPitch != 0.0f) {
            applyOverlayDelta(skeleton, L_HAND_R, pitchQuat(handPitch));
        }
        // Impact squash on the striking forearm, timed to the forearm's
        // lagged arrival (see applyPunchImpactSquash).
        applyPunchImpactSquash(skeleton, pForearm);
        // Hips shift in the parent/root frame: +Z forward, -X toward the
        // character's right side; slight drop as the strike lands.
        float dx = -0.035f * shiftEnv;
        float dy = -0.02f * Math.max(shiftEnv, 0.0f);
        float dz = 0.055f * shiftEnv;
        if (dx != 0.0f || dy != 0.0f || dz != 0.0f) {
            applyOverlayTransOffset(skeleton, L_HIPS, dx, dy, dz);
        }
    }

    /** Punch torso yaw envelope at phase {@code p} in [0,1] (extracted verbatim from the pre-lag overlay). */
    private static float punchYawTotalAt(float p) {
        float pc = clamp(p, 0.0f, 1.0f);
        if (pc <= 0.3f) {
            // Windup: coil opposite the punch.
            return -0.35f * smoothstep(0.0f, 0.3f, pc);
        } else if (pc <= 0.5f) {
            // Strike: snap through to +0.5 rad with a small overshoot bump.
            float u = smoothstep(0.3f, 0.5f, pc);
            return lerp(-0.35f, 0.5f, u) + 0.08f * (float) Math.sin(Math.PI * u);
        } else {
            // Recovery: ease-out cubic back to neutral by p=1.
            float u = easeOutCubic((pc - 0.5f) / 0.5f);
            return 0.5f * (1.0f - u);
        }
    }

    /**
     * Punch upper-arm pitch envelope at phase {@code p} in [0,1] (+parent
     * pitch = backward cock, -parent pitch = forward thrust). Sampled at
     * {@code p} for the upper arm, at {@code t-0.06s} for the forearm drive
     * and at {@code t-0.12s} for the hand drive by {@link #applyPunchOverlay}.
     */
    private static float punchArmPitchAt(float p) {
        float pc = clamp(p, 0.0f, 1.0f);
        if (pc <= 0.3f) {
            return 0.35f * smoothstep(0.0f, 0.3f, pc);
        } else if (pc <= 0.5f) {
            float u = smoothstep(0.3f, 0.5f, pc);
            return lerp(0.35f, -0.9f, u);
        } else {
            float u = easeOutCubic((pc - 0.5f) / 0.5f);
            return -0.9f * (1.0f - u);
        }
    }

    /** Punch hips-shift envelope at phase {@code p} in [0,1] (-0.4 wound back, +1.0 struck forward). */
    private static float punchShiftAt(float p) {
        float pc = clamp(p, 0.0f, 1.0f);
        if (pc <= 0.3f) {
            return -0.4f * smoothstep(0.0f, 0.3f, pc);
        } else if (pc <= 0.5f) {
            float u = smoothstep(0.3f, 0.5f, pc);
            return lerp(-0.4f, 1.0f, u);
        } else {
            float u = easeOutCubic((pc - 0.5f) / 0.5f);
            return 1.0f - u;
        }
    }

    /**
     * Brief bind-relative impact squash on the striking forearm, driven by
     * the cubed positive punch-shift envelope at the forearm-lagged phase
     * {@code pForearm}: zero through windup, peak at strike completion
     * (shift = 1), decaying through early recovery. The forearm local +Y
     * axis runs along the limb (same convention as the upper-arm note on
     * {@link #applyWeightOverlay}), so +Y is shortened by up to 12% while
     * X/Z bulge by up to 8% — a compressed-at-impact read without moving
     * any joint. Scale is set ABSOLUTE from the bind scale
     * ({@code Skeleton.setLocalScale} replaces, not multiplies), making
     * repeated application idempotent; the per-frame clip resample also
     * resets scale to bind before this runs. Best-effort like the other
     * overlay writes: an unresolvable bone, a missing/non-positive bind
     * scale (e.g. a mirrored bind node, whose negative component
     * {@code setLocalScale} cannot set), or zero impact simply skips.
     */
    private void applyPunchImpactSquash(Skeleton skeleton, float pForearm) {
        float shift = Math.max(punchShiftAt(pForearm), 0.0f);
        float impact = shift * shift * shift;
        if (impact <= 0.001f) {
            return;
        }
        String bone = resolveOverlayBone(skeleton, L_FOREARM_R);
        if (bone == null) {
            return;
        }
        float[] bind;
        try {
            bind = skeleton.getBindLocalScale(bone);
        } catch (RuntimeException e) {
            return; // bone not addressable for scale on this skeleton: skip squash
        }
        if (bind == null || bind.length < 3) {
            return;
        }
        for (int c = 0; c < 3; c++) {
            if (!Float.isFinite(bind[c]) || bind[c] <= 0.0f) {
                return; // mirrored/non-positive bind scale cannot be driven via setLocalScale
            }
        }
        float along = 1.0f - OVERLAY_PUNCH_SQUASH_ALONG * impact;
        float bulge = 1.0f + OVERLAY_PUNCH_SQUASH_BULGE * impact;
        float[] scale = new float[]{bind[0] * bulge, bind[1] * along, bind[2] * bulge};
        try {
            skeleton.setLocalScale(bone, scale);
        } catch (RuntimeException ignored) {
            // best-effort polish only: never fail the frame over a squash
        }
    }

    /** Applies a bone-local delta on top of the bone's current local quat: {@code current * delta}. */
    private boolean applyOverlayDelta(Skeleton skeleton, String logical, float[] deltaQuat) {
        String bone = resolveOverlayBone(skeleton, logical);
        return bone != null && applyOverlayDeltaToBone(skeleton, bone, deltaQuat);
    }

    private boolean applyOverlayDeltaToBone(Skeleton skeleton, String bone, float[] deltaQuat) {
        float[] current = currentQuat(skeleton, bone);
        float[] result = current != null
                ? normalizedQuat(multiplyQuat(current, deltaQuat))
                : normalizedQuat(deltaQuat); // no readable current: delta as-is (last resort)
        // Pass the current translation explicitly: setLocal(.., null, q)
        // would restore the bind translation over the clip translation.
        float[] trans = currentTranslation(skeleton, bone);
        return safeSetLocal(skeleton, bone, trans, result);
    }

    /**
     * Shoulder pitch about the PARENT-frame mediolateral X axis (negative =
     * forward for a hanging arm on a +Z-facing rig), conjugated into a
     * bone-local delta and applied as {@code current * deltaLocal}. See the
     * upper-arm note on {@link #applyWeightOverlay} for why the pitch axis
     * is taken in parent space on this rig.
     */
    private boolean applyParentPitchOverlay(Skeleton skeleton, String logical, float parentPitchRad) {
        String bone = resolveOverlayBone(skeleton, logical);
        if (bone == null) {
            return false;
        }
        float[] deltaParent = pitchQuat(parentPitchRad);
        float[] result;
        float[] current = currentQuat(skeleton, bone);
        if (current == null) {
            result = deltaParent; // no readable current: parent pitch as-is (last resort)
        } else {
            float[] deltaLocal = multiplyQuat(
                    multiplyQuat(conjugateQuat(current), deltaParent), current);
            result = normalizedQuat(multiplyQuat(current, deltaLocal));
        }
        float[] trans = currentTranslation(skeleton, bone);
        return safeSetLocal(skeleton, bone, trans, result);
    }

    /** Adds an offset (parent/root frame axes) to the bone's current local translation. */
    private boolean applyOverlayTransOffset(Skeleton skeleton, String logical, float x, float y, float z) {
        String bone = resolveOverlayBone(skeleton, logical);
        if (bone == null) {
            return false;
        }
        float[] currentTrans = currentTranslation(skeleton, bone);
        if (currentTrans == null) {
            return false; // no readable base: skip rather than snapping via setLocal
        }
        float[] trans = new float[]{currentTrans[0] + x, currentTrans[1] + y, currentTrans[2] + z};
        // Pass the current quat explicitly: setLocal(.., t, null) would
        // restore the bind rotation over the clip rotation.
        float[] quat = currentQuat(skeleton, bone);
        return safeSetLocal(skeleton, bone, trans, quat);
    }

    /**
     * First resolved candidate for {@code logical} that is readable (probe
     * does not reject it and a current-local getter succeeds), so the
     * try-every-alias fallback in {@link #resolveCandidates} never applies
     * one overlay delta to several distinct bones. Falls back to the first
     * non-rejected candidate (bind fallback in {@link #currentQuat}).
     */
    private String resolveOverlayBone(Skeleton skeleton, String logical) {
        List<String> candidates = resolveCandidates(logical, skeleton);
        for (String bone : candidates) {
            if (Boolean.FALSE.equals(probeHasBone(skeleton, bone))) {
                continue;
            }
            if (tryCurrentQuat(skeleton, bone) != null) {
                return bone;
            }
        }
        for (String bone : candidates) {
            if (!Boolean.FALSE.equals(probeHasBone(skeleton, bone))) {
                return bone;
            }
        }
        return null;
    }

    /**
     * Current local xyzw quat of {@code bone} as last written (clip or
     * procedural pose), via {@code Skeleton.getLocalQuat(String)} when
     * present, else reflectively, else the captured bind quat. {@code null}
     * only when no source is available.
     */
    private float[] currentQuat(Skeleton skeleton, String bone) {
        float[] q = tryCurrentQuat(skeleton, bone);
        if (q != null) {
            return q;
        }
        float[] bind = bindQuatFor(bone);
        return bind != null ? normalizedQuat(bind) : null;
    }

    private float[] tryCurrentQuat(Skeleton skeleton, String bone) {
        try {
            float[] q = skeleton.getLocalQuat(bone);
            if (q != null && q.length >= 4) {
                return normalizedQuat(Arrays.copyOf(q, 4));
            }
        } catch (RuntimeException ignored) {
            // unknown bone for the direct getter: try reflection below
        }
        Method m = findGetter(skeleton.getClass(), CURRENT_QUAT_GETTERS, String.class);
        if (m != null) {
            try {
                Object r = m.invoke(skeleton, bone);
                if (r instanceof float[] arr && arr.length >= 4) {
                    return normalizedQuat(Arrays.copyOf(arr, 4));
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // absent/unusable getter for this bone: no current quat
            }
        }
        return null;
    }

    /** Current local xyz translation of {@code bone}; bind fallback as in {@link #currentQuat}. */
    private float[] currentTranslation(Skeleton skeleton, String bone) {
        float[] t = tryCurrentTranslation(skeleton, bone);
        if (t != null) {
            return t;
        }
        float[] bind = bindTranslationFor(bone);
        return bind != null ? Arrays.copyOf(bind, 3) : null;
    }

    private float[] tryCurrentTranslation(Skeleton skeleton, String bone) {
        try {
            float[] t = skeleton.getLocalTranslation(bone);
            if (t != null && t.length >= 3) {
                return Arrays.copyOf(t, 3);
            }
        } catch (RuntimeException ignored) {
            // unknown bone for the direct getter: try reflection below
        }
        Method m = findGetter(skeleton.getClass(), CURRENT_TRANSLATION_GETTERS, String.class);
        if (m != null) {
            try {
                Object r = m.invoke(skeleton, bone);
                if (r instanceof float[] arr && arr.length >= 3) {
                    return Arrays.copyOf(arr, 3);
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // absent/unusable getter for this bone: no current translation
            }
        }
        return null;
    }

    /** Conjugate of a unit quat (= its inverse), xyzw. */
    private static float[] conjugateQuat(float[] q) {
        return new float[]{-q[0], -q[1], -q[2], q[3]};
    }

    /** Standard smoothstep on [edge0, edge1], clamped outside. */
    private static float smoothstep(float edge0, float edge1, float x) {
        float u = edge1 > edge0 ? clamp((x - edge0) / (edge1 - edge0), 0.0f, 1.0f)
                : (x >= edge1 ? 1.0f : 0.0f);
        return u * u * (3.0f - 2.0f * u);
    }

    /** Ease-out cubic on [0,1]: fast start, settles into the end. */
    private static float easeOutCubic(float x) {
        float u = clamp(x, 0.0f, 1.0f);
        float v = 1.0f - u;
        return 1.0f - v * v * v;
    }

    /**
     * Applies the procedural pose for {@code state} (never samples clips).
     *
     * @return true if at least one bone update was issued to the skeleton
     */
    public boolean applyProcedural(String state, float time, float speedNorm, Skeleton skeleton) {
        Objects.requireNonNull(skeleton, "skeleton");
        String canonical = canonicalState(state);
        float t = Float.isNaN(time) ? 0.0f : time;
        float spd = sanitizeSpeed(speedNorm);
        return switch (canonical) {
            case STATE_WALK -> runProcedural(skeleton, b -> poseWalkImpl(b, t, spd, false));
            case STATE_RUN -> runProcedural(skeleton, b -> poseWalkImpl(b, t, spd, true));
            case STATE_CROUCH -> runProcedural(skeleton, b -> poseCrouchImpl(b, t, spd));
            case STATE_JUMP -> runProcedural(skeleton, b -> poseJumpImpl(b, t));
            case STATE_MELEE -> runProcedural(skeleton, b -> poseMeleeImpl(b, t));
            case STATE_GUNFIRE -> runProcedural(skeleton, b -> poseGunFireImpl(b, t));
            case STATE_RELOAD -> runProcedural(skeleton, b -> poseReloadImpl(b, t));
            case STATE_DEATH -> runProcedural(skeleton, b -> poseDeathImpl(b, t));
            case STATE_HIT -> runProcedural(skeleton, b -> poseHitImpl(b, t));
            default -> runProcedural(skeleton, b -> poseIdleImpl(b, t));
        };
    }

    private static boolean isLoopingState(String canonical) {
        return canonical.equals(STATE_IDLE) || canonical.equals(STATE_WALK)
                || canonical.equals(STATE_RUN) || canonical.equals(STATE_CROUCH);
    }

    private static float sanitizeSpeed(float speedNorm) {
        if (Float.isNaN(speedNorm) || speedNorm < 0.0f) {
            return 0.0f;
        }
        return Math.min(speedNorm, 4.0f);
    }

    /** Maps arbitrary state strings to a canonical state; unknown -&gt; idle. */
    public static String canonicalState(String state) {
        if (state == null || state.isBlank()) {
            return STATE_IDLE;
        }
        String k = normalizeKey(state);
        if (k.contains("crouch") || k.contains("sneak")) {
            return STATE_CROUCH;
        }
        if (k.contains("reload")) {
            return STATE_RELOAD;
        }
        if (k.contains("death") || k.contains("dead") || k.contains("dying") || k.equals("die")) {
            return STATE_DEATH;
        }
        if (k.contains("flinch") || k.contains("hurt") || k.contains("damage") || k.contains("hitstun")
                || k.equals("hit") || k.endsWith("hitreact") || k.endsWith("hitreaction")) {
            return STATE_HIT;
        }
        if (k.contains("jump") || k.contains("leap") || k.contains("airborne")) {
            return STATE_JUMP;
        }
        if (k.contains("melee") || k.contains("punch") || k.contains("fist") || k.equals("attack")) {
            return STATE_MELEE;
        }
        if (k.contains("gunfire") || k.contains("shoot") || k.contains("firing") || k.equals("fire")) {
            return STATE_GUNFIRE;
        }
        if (k.contains("sprint") || k.contains("run") || k.contains("jog")) {
            return STATE_RUN;
        }
        if (k.contains("walk") || k.contains("locomotion")) {
            return STATE_WALK;
        }
        return STATE_IDLE;
    }

    /** Lowercase alphanumeric only (drops {@code mixamorig:}, underscores, spaces, dashes). */
    public static String normalizeKey(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    // ==================================================================
    // Procedural poses (public wrappers)
    // ==================================================================

    /** Procedural idle: breathing, slight weight shift, arms hanging. */
    public boolean poseIdle(Skeleton skeleton, float time) {
        return runProcedural(skeleton, b -> poseIdleImpl(b, time));
    }

    /** Procedural walk cycle. {@code speedNorm}: 1 = nominal walk, 0 = nominal too (state implies motion). */
    public boolean poseWalk(Skeleton skeleton, float time, float speedNorm) {
        return runProcedural(skeleton, b -> poseWalkImpl(b, Float.isNaN(time) ? 0 : time, sanitizeSpeed(speedNorm), false));
    }

    /** Procedural run cycle (bigger swing/lean than walk). */
    public boolean poseRun(Skeleton skeleton, float time, float speedNorm) {
        return runProcedural(skeleton, b -> poseWalkImpl(b, Float.isNaN(time) ? 0 : time, sanitizeSpeed(speedNorm), true));
    }

    /** Procedural crouch; {@code speedNorm &gt; 0.05} crouch-walks in place with small steps. */
    public boolean poseCrouch(Skeleton skeleton, float time, float speedNorm) {
        return runProcedural(skeleton, b -> poseCrouchImpl(b, Float.isNaN(time) ? 0 : time, sanitizeSpeed(speedNorm)));
    }

    /** Procedural jump tuck cycle (0.85 s loop of tuck &rarr; extend). */
    public boolean poseJump(Skeleton skeleton, float time) {
        return runProcedural(skeleton, b -> poseJumpImpl(b, time));
    }

    /** Procedural bare-fist right punch (chamber &rarr; extend &rarr; retract, 0.55 s cycle). */
    public boolean poseMelee(Skeleton skeleton, float time) {
        return runProcedural(skeleton, b -> poseMeleeImpl(b, time));
    }

    /** Procedural gun aim-and-hold with recoil pulses. */
    public boolean poseGunFire(Skeleton skeleton, float time) {
        return runProcedural(skeleton, b -> poseGunFireImpl(b, time));
    }

    /** Procedural reload: aim drops, off-hand dips to the mag, returns to aim (1.9 s cycle). */
    public boolean poseReload(Skeleton skeleton, float time) {
        return runProcedural(skeleton, b -> poseReloadImpl(b, time));
    }

    /** Procedural death: ease to a fallen sprawl over ~0.7 s, then hold. */
    public boolean poseDeath(Skeleton skeleton, float time) {
        return runProcedural(skeleton, b -> poseDeathImpl(b, time));
    }

    /** Procedural hit flinch: sharp recoil decaying over ~0.4 s. */
    public boolean poseHitFlinch(Skeleton skeleton, float time) {
        return runProcedural(skeleton, b -> poseHitImpl(b, time));
    }

    private boolean runProcedural(Skeleton skeleton, Consumer<PoseBuffer> pose) {
        Objects.requireNonNull(skeleton, "skeleton");
        skeleton.resetBindPose();
        ensureBindCaptured(skeleton);
        PoseBuffer buffer = new PoseBuffer(this, skeleton);
        pose.accept(buffer);
        return buffer.flush() > 0;
    }

    // ---- pose implementations (deltas over bind; facing -Z convention) ----

    private void poseIdleImpl(PoseBuffer b, float t) {
        float breath = (float) Math.sin(t * Math.PI * 2.0 * 0.22);
        float sway = (float) Math.sin(t * Math.PI * 2.0 * 0.11);
        b.rot(L_HIPS, rollQuat(sway * 0.02f));
        b.transOffset(L_HIPS, 0.0f, breath * 0.008f, 0.0f);
        b.rot(L_CHEST, pitchQuat(-(0.03f + 0.02f * breath)));          // torso forward lean (up-vector bone)
        b.rot(L_HEAD, multiplyQuat(yawQuat(sway * 0.10f), pitchQuat(0.03f))); // counter + slow look-around
        b.rot(L_UPPER_ARM_L, multiplyQuat(pitchQuat(0.05f + 0.02f * breath), rollQuat(-0.06f)));
        b.rot(L_UPPER_ARM_R, multiplyQuat(pitchQuat(0.05f - 0.02f * breath), rollQuat(0.06f)));
        b.rot(L_FOREARM_L, pitchQuat(0.12f));
        b.rot(L_FOREARM_R, pitchQuat(0.12f));
        b.rot(L_THIGH_L, pitchQuat(0.02f));
        b.rot(L_THIGH_R, pitchQuat(0.02f));
        b.rot(L_SHIN_L, pitchQuat(-0.04f));
        b.rot(L_SHIN_R, pitchQuat(-0.04f));
    }

    private void poseWalkImpl(PoseBuffer b, float t, float speedNorm, boolean run) {
        float speedFactor = speedNorm <= 0.0f ? 1.0f : clamp(speedNorm, 0.4f, 2.0f);
        float ampScale = clamp(speedFactor, 0.6f, 1.35f);
        // Callers (Bots locomotionTime) already advance t speed-scaled;
        // do not multiply frequency by speedFactor again (double-scale).
        float freqHz = run ? 1.55f : 1.05f;                                // full gait cycles / second
        float phase = (float) (Math.PI * 2.0 * freqHz * t);
        float amp = (run ? 0.85f : 0.55f) * ampScale;

        float sL = (float) Math.sin(phase);
        float sR = -sL;
        float liftScale = run ? 1.15f : 0.85f;

        // Legs: thigh swing + shin fold while swinging through + foot compensation.
        float thighL = sL * amp;
        float thighR = sR * amp;
        float bendL = (0.12f + 0.80f * Math.max(0.0f, (float) Math.sin(phase - 1.1))) * liftScale * ampScale;
        float bendR = (0.12f + 0.80f * Math.max(0.0f, (float) Math.sin(phase + Math.PI - 1.1))) * liftScale * ampScale;
        float shinL = -bendL + 0.10f * sL;
        float shinR = -bendR + 0.10f * sR;
        b.rot(L_THIGH_L, pitchQuat(thighL));
        b.rot(L_THIGH_R, pitchQuat(thighR));
        b.rot(L_SHIN_L, pitchQuat(shinL));
        b.rot(L_SHIN_R, pitchQuat(shinR));
        // Ankle compensation: this single partial counter-rotation keeps the
        // foot near ground-flat. It is the ONE ankle term for run/walk — the
        // weight overlay adds no foot delta, so it is never double-applied.
        b.rot(L_FOOT_L, pitchQuat(-(thighL + shinL) * 0.45f));
        b.rot(L_FOOT_R, pitchQuat(-(thighR + shinR) * 0.45f));

        // Hips/spine counter-rotation, forward lean, bob.
        float bob = -0.015f - (run ? 0.045f : 0.025f) * Math.abs((float) Math.sin(phase));
        b.transOffset(L_HIPS, 0.0f, bob, 0.0f);
        b.rot(L_HIPS, multiplyQuat(yawQuat(-sL * 0.08f), rollQuat(sL * 0.055f)));
        float lean = run ? 0.20f : 0.08f;
        b.rot(L_SPINE, multiplyQuat(yawQuat(sL * 0.10f), pitchQuat(-lean * 0.5f)));
        b.rot(L_CHEST, multiplyQuat(yawQuat(sL * 0.07f),
                pitchQuat(-lean * 0.5f + (float) Math.sin(phase * 2.0) * 0.02f)));
        b.rot(L_HEAD, multiplyQuat(yawQuat(-sL * 0.06f), pitchQuat(lean * 0.55f)));

        // Arms swing opposite the same-side leg; elbows pumped when running.
        // Arm-vs-torso lag: torso yaw just above uses sL at the unshifted
        // gait phase, while the arm swing (and the elbow pump derived from
        // it, so the forearm stays coherent with the upper arm) uses
        // sin(phase - 0.15) — peaking 0.15 rad behind the torso yaw.
        // The overlay computes the same absolute lagged phase from t, so a
        // procedural base plus overlay still totals a single 0.15 rad lag.
        float sArmL = (float) Math.sin(phase - ARM_TORSO_LAG_RAD);
        float sArmR = -sArmL;
        float armAmp = amp * (run ? 0.95f : 0.70f);
        b.rot(L_UPPER_ARM_L, multiplyQuat(pitchQuat(-sArmL * armAmp), rollQuat(-0.09f)));
        b.rot(L_UPPER_ARM_R, multiplyQuat(pitchQuat(-sArmR * armAmp), rollQuat(0.09f)));
        float elbowBase = run ? 1.0f : 0.35f;
        b.rot(L_FOREARM_L, pitchQuat(elbowBase + 0.20f * Math.max(0.0f, -sArmL)));
        b.rot(L_FOREARM_R, pitchQuat(elbowBase + 0.20f * Math.max(0.0f, -sArmR)));
    }

    /**
     * Captured bind height of the hips bone (abs of its local Y), used to
     * scale the procedural crouch hip drop to the rig instead of a fixed
     * metre amount. Falls back to a typical 0.40 m when no bind hips
     * translation has been captured (in which case the hip offset itself
     * is skipped at flush time anyway).
     */
    private float hipsBindHeight() {
        for (String alias : aliasesFor(L_HIPS)) {
            float[] bind = bindTranslationFor(alias);
            if (bind != null && Math.abs(bind[1]) > 0.05f) {
                return Math.abs(bind[1]);
            }
        }
        return 0.40f;
    }

    private void poseCrouchImpl(PoseBuffer b, float t, float speedNorm) {
        boolean moving = speedNorm > 0.05f;
        float phase = (float) (Math.PI * 2.0 * 0.9f * clamp(speedNorm, 0.3f, 1.2f) * t);
        float sL = moving ? (float) Math.sin(phase) : 0.0f;
        float sR = -sL;

        // Hips drop scaled to the rig (KayKit hips bind Y ~= 0.406, so the
        // old fixed -0.36 m drop buried the hips at Y ~= 0.05 with feet
        // below ground). A small backward shift (-Z: KayKit faces +Z)
        // keeps the feet planted under the bent knees.
        float hipScale = hipsBindHeight();
        b.transOffset(L_HIPS, 0.0f, -0.40f * hipScale, -0.18f * hipScale);

        // Legs via bind composition (flush applies bind * delta). Sign
        // note: KayKit faces +Z in skeleton space, so per the class-doc
        // flip instruction the crouch pitch signs are flipped vs the -Z
        // default below — negative thigh pitch swings the knee forward
        // (+Z), positive shin pitch folds the shin back under it, and the
        // foot counter-rotates by -(thigh+shin) so the foot stays flat
        // against the ground. (KayKit thigh bind ~= 180 deg about X, so
        // the delta composes directly onto that swing axis.)
        float thighBase = -0.70f;
        float shinBase = 1.40f;
        float thighL = thighBase + sL * 0.20f;
        float thighR = thighBase + sR * 0.20f;
        float shinL = shinBase - sL * 0.25f;
        float shinR = shinBase - sR * 0.25f;
        b.rot(L_THIGH_L, pitchQuat(thighL));
        b.rot(L_THIGH_R, pitchQuat(thighR));
        b.rot(L_SHIN_L, pitchQuat(shinL));
        b.rot(L_SHIN_R, pitchQuat(shinR));
        b.rot(L_FOOT_L, pitchQuat(-(thighL + shinL)));
        b.rot(L_FOOT_R, pitchQuat(-(thighR + shinR)));

        float sway = moving ? 0.0f : (float) Math.sin(t * Math.PI * 2.0 * 0.22) * 0.02f;
        b.rot(L_SPINE, pitchQuat(0.18f));
        b.rot(L_CHEST, pitchQuat(0.10f + sway));
        b.rot(L_HEAD, pitchQuat(-0.14f));                              // counter-lean: gaze forward
        // Arms in a lowered forward guard stance. On T-pose bind rigs (like
        // KayKit, where bind local +Y points outward along +/-X), lower from
        // T-pose in parent chest space and bend elbows around local Z; on
        // arms-down rigs (synthetic test fixtures), use local pitch/roll.
        applyCrouchArmPose(b, L_UPPER_ARM_L, L_FOREARM_L, true, sL);
        applyCrouchArmPose(b, L_UPPER_ARM_R, L_FOREARM_R, false, sR);
    }

    private void applyCrouchArmPose(PoseBuffer b, String logicalUpper, String logicalForearm,
                                    boolean left, float swing) {
        float[] bind = null;
        for (String alias : aliasesFor(logicalUpper)) {
            bind = bindQuatFor(alias);
            if (bind != null) {
                break;
            }
        }
        if (bind != null && isHorizontalTPoseBind(bind)) {
            float sign = left ? -1.0f : 1.0f;
            float[] parentDelta = multiplyQuat(
                    pitchQuat(-0.45f - swing * 0.16f),
                    rollQuat(sign * 0.98f));
            float[] localDelta = multiplyQuat(conjugateQuat(bind), multiplyQuat(parentDelta, bind));
            b.rot(logicalUpper, localDelta);
            b.rot(logicalForearm, rollQuat(sign * 0.85f));
        } else {
            float roll = left ? -0.10f : 0.10f;
            b.rot(logicalUpper, multiplyQuat(pitchQuat(0.35f - swing * 0.18f), rollQuat(roll)));
            b.rot(logicalForearm, pitchQuat(0.55f));
        }
    }

    private static boolean isHorizontalTPoseBind(float[] q) {
        // Rotate local +Y (0, 1, 0) by unit quaternion q; T-pose arms point along +/-X.
        float len = (float) Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        if (len < 1e-6f) {
            return false;
        }
        float x = q[0] / len;
        float y = q[1] / len;
        float z = q[2] / len;
        float w = q[3] / len;
        float dirX = 2.0f * (x * y - z * w);
        float dirY = 1.0f - 2.0f * (x * x + z * z);
        return Math.abs(dirX) > 0.65f && Math.abs(dirY) < 0.5f;
    }

    private void poseJumpImpl(PoseBuffer b, float t) {
        float cycle = 0.85f;
        float p = fract(t / cycle);
        float tuck = (float) Math.sin(Math.PI * clamp(p, 0.0f, 1.0f)); // 0 at takeoff/landing, 1 mid-air
        b.transOffset(L_HIPS, 0.0f, 0.16f * tuck, 0.0f);
        b.rot(L_THIGH_L, pitchQuat(0.20f + 0.85f * tuck));
        b.rot(L_THIGH_R, pitchQuat(0.20f + 0.70f * tuck));
        b.rot(L_SHIN_L, pitchQuat(-(0.25f + 1.05f * tuck)));
        b.rot(L_SHIN_R, pitchQuat(-(0.25f + 0.90f * tuck)));
        b.rot(L_FOOT_L, pitchQuat(0.45f * tuck));
        b.rot(L_FOOT_R, pitchQuat(0.45f * tuck));
        b.rot(L_SPINE, pitchQuat(-0.15f * tuck));
        b.rot(L_CHEST, pitchQuat(-0.10f * tuck));
        b.rot(L_HEAD, pitchQuat(0.08f * tuck - 0.06f));
        b.rot(L_UPPER_ARM_L, multiplyQuat(pitchQuat(0.25f + 1.05f * tuck), rollQuat(-0.45f * tuck)));
        b.rot(L_UPPER_ARM_R, multiplyQuat(pitchQuat(0.25f + 1.05f * tuck), rollQuat(0.45f * tuck)));
        b.rot(L_FOREARM_L, pitchQuat(0.35f + 0.45f * tuck));
        b.rot(L_FOREARM_R, pitchQuat(0.35f + 0.45f * tuck));
    }

    private void poseMeleeImpl(PoseBuffer b, float t) {
        float cycle = 0.55f;
        float p = fract(t / cycle);
        // Chambered at p in [0,.15]∪[.7,1], full extension at p≈.42.
        float bump = (float) Math.sin(Math.PI * clamp((p - 0.15f) / 0.55f, 0.0f, 1.0f));
        bump = bump * bump * (3.0f - 2.0f * bump); // smoothstep-ish sharpening keeps it simple & monotonic in/out

        // Right punch: upper arm drives forward, elbow goes from cocked (1.1) to straight (0.08).
        b.rot(L_UPPER_ARM_R, multiplyQuat(pitchQuat(0.35f + 1.25f * bump), yawQuat(0.10f * bump)));
        b.rot(L_FOREARM_R, pitchQuat(lerp(1.10f, 0.08f, bump)));
        // Left guard arm stays cocked.
        b.rot(L_UPPER_ARM_L, multiplyQuat(pitchQuat(0.70f), rollQuat(-0.15f)));
        b.rot(L_FOREARM_L, pitchQuat(1.35f));
        // Torso/hips twist into the punch, then unwind.
        b.rot(L_HIPS, yawQuat(-0.22f * bump));
        b.rot(L_SPINE, multiplyQuat(yawQuat(-0.22f * bump), pitchQuat(-0.12f * bump)));
        b.rot(L_CHEST, multiplyQuat(yawQuat(-0.18f * bump), pitchQuat(-0.06f * bump)));
        b.rot(L_HEAD, yawQuat(-0.18f * bump)); // gaze toward the punch (right side)
        // Brace legs.
        b.rot(L_THIGH_L, pitchQuat(0.28f));
        b.rot(L_THIGH_R, pitchQuat(-0.14f));
        b.rot(L_SHIN_L, pitchQuat(-0.30f));
        b.rot(L_SHIN_R, pitchQuat(0.12f));
        b.rot(L_FOOT_L, pitchQuat(0.05f));
        b.rot(L_FOOT_R, pitchQuat(0.05f));
        b.transOffset(L_HIPS, 0.0f, -0.05f * bump, 0.0f);
    }

    private void poseGunFireImpl(PoseBuffer b, float t) {
        // Recoil pulse: sharp kick decaying each shot (~6/s while firing).
        float shotPhase = fract(t * 6.0f);
        float recoil = (float) Math.exp(-7.0f * shotPhase);
        applyAimStance(b, 1.0f, recoil);
    }

    private void poseReloadImpl(PoseBuffer b, float t) {
        float cycle = 1.9f;
        float p = fract(t / cycle);
        float dip = (float) Math.sin(Math.PI * clamp((p - 0.08f) / 0.84f, 0.0f, 1.0f));
        float dipLag = (float) Math.sin(Math.PI * clamp((p - 0.22f) / 0.60f, 0.0f, 1.0f));
        applyAimStance(b, 1.0f - 0.55f * dip, 0.0f);
        // Override arm/head deltas with the dipped reload positions (buffer accumulates
        // by composition, so replace via a fresh additive twist is wrong; instead the
        // stance above is scaled, and we add the extra dip on top).
        b.rot(L_UPPER_ARM_R, pitchQuat(-0.80f * dip));
        b.rot(L_FOREARM_R, pitchQuat(1.05f * dip));
        b.rot(L_UPPER_ARM_L, pitchQuat(-0.85f * dipLag));
        b.rot(L_FOREARM_L, pitchQuat(-0.35f * dipLag));
        b.rot(L_HEAD, pitchQuat(-0.30f * dip));  // look down at the weapon/mag
        b.rot(L_CHEST, pitchQuat(-0.12f * dip));
        b.transOffset(L_HIPS, 0.0f, -0.10f * dip, 0.0f);
    }

    /** Shared two-handed gun stance. {@code aimScale} 1 = full aim-up, lower = weapon dipped. */
    private void applyAimStance(PoseBuffer b, float aimScale, float recoil) {
        float aimPitch = 1.38f * aimScale;
        b.rot(L_UPPER_ARM_R, multiplyQuat(yawQuat(0.12f * aimScale),
                pitchQuat(aimPitch + 0.07f * recoil)));
        b.rot(L_FOREARM_R, pitchQuat(lerp(0.85f, 0.12f, aimScale)));
        b.rot(L_UPPER_ARM_L, multiplyQuat(yawQuat(-0.18f * aimScale),
                pitchQuat(1.15f * aimScale + 0.05f * recoil)));
        b.rot(L_FOREARM_L, pitchQuat(lerp(0.95f, 0.80f, aimScale) + 0.04f * recoil));
        b.rot(L_SPINE, pitchQuat(-0.10f * aimScale + 0.045f * recoil));
        b.rot(L_CHEST, pitchQuat(-0.07f * aimScale + 0.03f * recoil));
        b.rot(L_HEAD, multiplyQuat(yawQuat(-0.10f * aimScale), pitchQuat(-0.12f * aimScale + 0.03f * recoil)));
        // Stable staggered stance.
        b.rot(L_THIGH_L, pitchQuat(0.22f));
        b.rot(L_THIGH_R, pitchQuat(-0.18f));
        b.rot(L_SHIN_L, pitchQuat(-0.20f));
        b.rot(L_SHIN_R, pitchQuat(0.14f));
        b.rot(L_FOOT_L, pitchQuat(0.02f));
        b.rot(L_FOOT_R, pitchQuat(0.02f));
        b.transOffset(L_HIPS, 0.0f, -0.06f, 0.0f);
    }

    private void poseDeathImpl(PoseBuffer b, float t) {
        float prog = clamp(t / 0.7f, 0.0f, 1.0f);
        float ease = 1.0f - (1.0f - prog) * (1.0f - prog) * (1.0f - prog); // ease-out cubic, then hold
        // Fall backward (top of the hips tips toward +Z), slumping sideways with yaw.
        b.rot(L_HIPS, multiplyQuat(yawQuat(0.35f * ease),
                multiplyQuat(pitchQuat(1.45f * ease), rollQuat(0.22f * ease))));
        b.transOffset(L_HIPS, 0.0f, -0.20f * ease, 0.0f);
        b.rot(L_SPINE, pitchQuat(0.25f * ease));
        b.rot(L_CHEST, pitchQuat(0.20f * ease));
        b.rot(L_HEAD, multiplyQuat(yawQuat(0.40f * ease), pitchQuat(0.30f * ease)));
        // Sprawled arms.
        b.rot(L_UPPER_ARM_L, multiplyQuat(pitchQuat(0.50f * ease), rollQuat(-0.90f * ease)));
        b.rot(L_UPPER_ARM_R, multiplyQuat(pitchQuat(-0.30f * ease), rollQuat(0.75f * ease)));
        b.rot(L_FOREARM_L, pitchQuat(0.40f * ease));
        b.rot(L_FOREARM_R, pitchQuat(0.30f * ease));
        // Legs: one knee buckled, one trailing.
        b.rot(L_THIGH_L, pitchQuat(0.35f * ease));
        b.rot(L_SHIN_L, pitchQuat(-0.55f * ease));
        b.rot(L_THIGH_R, pitchQuat(-0.10f * ease));
        b.rot(L_SHIN_R, pitchQuat(-0.20f * ease));
        b.rot(L_FOOT_L, pitchQuat(0.30f * ease));
        b.rot(L_FOOT_R, pitchQuat(0.35f * ease));
    }

    private void poseHitImpl(PoseBuffer b, float t) {
        float p = clamp(t / 0.40f, 0.0f, 1.0f);
        float env = (1.0f - p) * (1.0f - p); // sharp flinch, decays to bind pose
        b.rot(L_SPINE, multiplyQuat(yawQuat(0.18f * env), pitchQuat(0.20f * env)));
        b.rot(L_CHEST, pitchQuat(0.14f * env));
        b.rot(L_HEAD, multiplyQuat(yawQuat(0.22f * env), pitchQuat(0.26f * env)));
        b.rot(L_UPPER_ARM_L, multiplyQuat(pitchQuat(0.50f * env), rollQuat(-0.25f * env)));
        b.rot(L_UPPER_ARM_R, multiplyQuat(pitchQuat(0.50f * env), rollQuat(0.25f * env)));
        b.rot(L_FOREARM_L, pitchQuat(0.90f * env));
        b.rot(L_FOREARM_R, pitchQuat(0.90f * env));
        b.rot(L_THIGH_L, pitchQuat(0.15f * env));
        b.rot(L_THIGH_R, pitchQuat(-0.12f * env));
        b.transOffset(L_HIPS, 0.0f, -0.03f * env, 0.08f * env); // knocked backward (+Z), needs bind translation
    }

    // ==================================================================
    // Pose buffer: accumulate per-bone updates, flush once per bone
    // ==================================================================

    private static final class BoneUpdate {
        float[] deltaQuat;      // procedural: composed over bind
        float[] absoluteQuat;   // clip: replaces bind
        float[] transOffset;    // procedural: added to bind translation
        float[] transAbsolute;  // clip: replaces bind
    }

    private static final class PoseBuffer {
        private final AnimationPlayer player;
        private final Skeleton skeleton;
        private final LinkedHashMap<String, BoneUpdate> updates = new LinkedHashMap<>();

        PoseBuffer(AnimationPlayer player, Skeleton skeleton) {
            this.player = player;
            this.skeleton = skeleton;
        }

        private BoneUpdate get(boolean logical, String key) {
            String mapKey = (logical ? "L:" : "B:") + key;
            return updates.computeIfAbsent(mapKey, k -> new BoneUpdate());
        }

        /** Procedural rotation delta about the bone's bind local rotation. */
        void rot(String logicalBone, float[] deltaQuat) {
            BoneUpdate u = get(true, logicalBone);
            if (u.absoluteQuat != null) {
                return; // clip absolute rotation already set: it must win
            }
            u.deltaQuat = u.deltaQuat == null ? deltaQuat.clone()
                    : multiplyQuat(u.deltaQuat, deltaQuat);
        }

        /** Procedural translation offset from the bone's bind local translation. */
        void transOffset(String logicalBone, float x, float y, float z) {
            BoneUpdate u = get(true, logicalBone);
            if (u.transAbsolute != null) {
                u.transOffset = null;
                return;
            }
            if (u.transOffset == null) {
                u.transOffset = new float[]{x, y, z};
            } else {
                u.transOffset[0] += x;
                u.transOffset[1] += y;
                u.transOffset[2] += z;
            }
        }

        void putRotationBone(String boneName, float[] quatXyzw) {
            BoneUpdate u = get(false, boneName);
            u.absoluteQuat = quatXyzw.clone();
            u.deltaQuat = null;
        }

        void putTranslationBone(String boneName, float[] xyz) {
            BoneUpdate u = get(false, boneName);
            u.transAbsolute = xyz.clone();
            u.transOffset = null;
        }

        /** @return number of successful (non-throwing) setLocal calls */
        int flush() {
            int count = 0;
            // Clip (absolute) updates are keyed by actual bone name ("B:"),
            // procedural deltas by logical name ("L:") — different keys can
            // still resolve to the same physical bone. Collect the bones
            // that carry an absolute component so a procedural delta for
            // the same bone is suppressed per-component below (clip
            // absolute must win regardless of flush/insertion order;
            // otherwise a later bind*delta setLocal silently restores a
            // near-bind pose over the sampled clip pose).
            Set<String> absoluteQuatBones = new HashSet<>();
            Set<String> absoluteTransBones = new HashSet<>();
            for (Map.Entry<String, BoneUpdate> e : updates.entrySet()) {
                if (e.getKey().charAt(0) != 'B') {
                    continue;
                }
                String norm = normalizeKey(e.getKey().substring(2));
                if (e.getValue().absoluteQuat != null) {
                    absoluteQuatBones.add(norm);
                }
                if (e.getValue().transAbsolute != null) {
                    absoluteTransBones.add(norm);
                }
            }
            for (Map.Entry<String, BoneUpdate> e : updates.entrySet()) {
                String key = e.getKey().substring(2);
                boolean logical = e.getKey().charAt(0) == 'L';
                BoneUpdate u = e.getValue();
                List<String> candidates = logical
                        ? player.resolveCandidates(key, skeleton)
                        : List.of(key);
                for (String bone : candidates) {
                    String normBone = normalizeKey(bone);
                    float[] translation = null;
                    if (u.transAbsolute != null) {
                        translation = u.transAbsolute.clone();
                    } else if (u.transOffset != null && !absoluteTransBones.contains(normBone)) {
                        float[] bind = player.bindTranslationFor(bone);
                        if (bind != null) {
                            translation = new float[]{
                                    bind[0] + u.transOffset[0],
                                    bind[1] + u.transOffset[1],
                                    bind[2] + u.transOffset[2]};
                        }
                        // else: no bind translation known -> skip rather than
                        // snapping the bone to a wrong absolute position.
                    }
                    float[] quat = null;
                    if (u.absoluteQuat != null) {
                        quat = u.absoluteQuat.clone();
                    } else if (u.deltaQuat != null && !absoluteQuatBones.contains(normBone)) {
                        float[] bind = player.bindQuatFor(bone);
                        quat = bind != null ? multiplyQuat(bind, u.deltaQuat) : u.deltaQuat.clone();
                    }
                    if (translation == null && quat == null) {
                        continue;
                    }
                    if (player.safeSetLocal(skeleton, bone, translation, quat)) {
                        count++;
                    }
                }
            }
            return count;
        }
    }

    /** Candidate bone names for a logical bone (see class docs for the strategy). */
    private List<String> resolveCandidates(String logical, Skeleton skeleton) {
        String[] aliases = aliasesFor(logical);
        if (!knownBones.isEmpty()) {
            for (String alias : aliases) {
                if (knownBones.contains(alias)) {
                    return List.of(alias);
                }
            }
            for (String alias : aliases) {
                String actual = knownBonesByNormalized.get(normalizeKey(alias));
                if (actual != null) {
                    return List.of(actual);
                }
            }
            for (String alias : aliases) {
                if (bindQuats.containsKey(alias) || bindTranslations.containsKey(alias)) {
                    return List.of(alias);
                }
            }
            // Supplied bone list is authoritative and has none of the
            // aliases: return nothing instead of trying every alias.
            // Blindly calling setLocal per alias overwrites wrong bones
            // when an alias coincidentally names a different joint
            // (e.g. L_HIPS aliases include both "hips" and "root", which
            // are distinct KayKit joints).
            return List.of();
        }
        // No bone list supplied: explicitly supplied bind data wins first.
        for (String alias : aliases) {
            if (bindQuats.containsKey(alias) || bindTranslations.containsKey(alias)) {
                return List.of(alias);
            }
        }
        // Next, a reflective hasBone-style probe if the skeleton offers one.
        Boolean probeAvailable = probeHasBone(skeleton, aliases[0]);
        if (probeAvailable != null) {
            for (String alias : aliases) {
                Boolean has = probeHasBone(skeleton, alias);
                if (Boolean.TRUE.equals(has)) {
                    return List.of(alias);
                }
            }
            return List.of(); // probe says none of them exist
        }
        return Arrays.asList(aliases);
    }

    private Boolean probeHasBone(Skeleton skeleton, String bone) {
        Method m = findHasBoneMethod(skeleton);
        if (m == null) {
            return null;
        }
        try {
            Object arg = m.getParameterTypes()[0] == String.class
                    ? bone
                    : Integer.valueOf(boneNames.indexOf(bone));
            Object r = m.invoke(skeleton, arg);
            if (r instanceof Boolean b) {
                return b;
            }
            if (r instanceof Number n) {
                return n.intValue() >= 0;
            }
            return null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private Method findHasBoneMethod(Skeleton skeleton) {
        Class<?> cls = skeleton.getClass();
        if (hasBoneSearchDone && cachedHasBoneClass == cls) {
            return cachedHasBoneMethod;
        }
        cachedHasBoneClass = cls;
        hasBoneSearchDone = true;
        cachedHasBoneMethod = null;
        String[][] probes = {
                {"hasBone", "containsBone", "hasJoint", "containsJoint", "isBonePresent"},
                {"getBoneIndex", "getJointIndex", "boneIndex", "indexOfBone", "jointIndex"}
        };
        Class<?>[][] combos = {
                {String.class, Boolean.TYPE}, {String.class, Boolean.class},
                {Integer.TYPE, Integer.TYPE}, {Integer.TYPE, Integer.class},
                {Integer.class, Integer.TYPE}, {Integer.class, Integer.class}
        };
        for (String[] probeNames : probes) {
            for (Class<?>[] combo : combos) {
                Method m = findMethod(skeleton.getClass(), probeNames, combo[0], combo[1]);
                if (m != null) {
                    cachedHasBoneMethod = m;
                    return m;
                }
            }
        }
        return null;
    }

    /** @return true if the call did not throw (unknown bones are tolerated). */
    private boolean safeSetLocal(Skeleton skeleton, String bone, float[] translation, float[] quatXyzw) {
        try {
            skeleton.setLocal(bone, translation, quatXyzw);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ---- logical bones & aliases ----

    private static final String L_HIPS = "hips";
    private static final String L_SPINE = "spine";
    private static final String L_CHEST = "chest";
    private static final String L_NECK = "neck";
    private static final String L_HEAD = "head";
    private static final String L_UPPER_ARM_L = "upperArmL";
    private static final String L_UPPER_ARM_R = "upperArmR";
    private static final String L_FOREARM_L = "forearmL";
    private static final String L_FOREARM_R = "forearmR";
    private static final String L_HAND_L = "handL";
    private static final String L_HAND_R = "handR";
    private static final String L_THIGH_L = "thighL";
    private static final String L_THIGH_R = "thighR";
    private static final String L_SHIN_L = "shinL";
    private static final String L_SHIN_R = "shinR";
    private static final String L_FOOT_L = "footL";
    private static final String L_FOOT_R = "footR";

    private static final String[] LOGICAL_BONES = {
            L_HIPS, L_SPINE, L_CHEST, L_NECK, L_HEAD,
            L_UPPER_ARM_L, L_UPPER_ARM_R, L_FOREARM_L, L_FOREARM_R, L_HAND_L, L_HAND_R,
            L_THIGH_L, L_THIGH_R, L_SHIN_L, L_SHIN_R, L_FOOT_L, L_FOOT_R
    };

    private static String[] aliasesFor(String logical) {
        return switch (logical) {
            case L_HIPS -> new String[]{"mixamorig:Hips", "Hips", "hips", "Hip", "mixamorig:Hip",
                    "pelvis", "Pelvis", "root", "Root"};
            case L_SPINE -> new String[]{"mixamorig:Spine", "Spine", "spine", "Spine1", "LowerSpine", "lowerSpine"};
            case L_CHEST -> new String[]{"mixamorig:Chest", "Chest", "chest", "Spine2", "UpperSpine",
                    "upperSpine", "Torso", "torso"};
            case L_NECK -> new String[]{"mixamorig:Neck", "Neck", "neck", "Neck1"};
            case L_HEAD -> new String[]{"mixamorig:Head", "Head", "head"};
            // KayKit dotted names (upperarm.l, lowerarm.l, upperleg.l, …)
            // are appended last: exact/normalised matching resolves them,
            // and without "lowerarm.l" the forearm logical bone resolved
            // to nothing on that pack.
            case L_UPPER_ARM_L -> new String[]{"mixamorig:LeftArm", "LeftArm", "LeftUpperArm", "leftUpperArm",
                    "upperArmL", "leftArm", "left_arm", "ArmL", "LUpperArm", "upperarm.l"};
            case L_UPPER_ARM_R -> new String[]{"mixamorig:RightArm", "RightArm", "RightUpperArm", "rightUpperArm",
                    "upperArmR", "rightArm", "right_arm", "ArmR", "RUpperArm", "upperarm.r"};
            case L_FOREARM_L -> new String[]{"mixamorig:LeftForeArm", "LeftForeArm", "LeftLowerArm", "LeftForearm",
                    "forearmL", "leftForeArm", "left_forearm", "ForearmL", "lowerarm.l", "LowerArmL"};
            case L_FOREARM_R -> new String[]{"mixamorig:RightForeArm", "RightForeArm", "RightLowerArm", "RightForearm",
                    "forearmR", "rightForeArm", "right_forearm", "ForearmR", "lowerarm.r", "LowerArmR"};
            case L_HAND_L -> new String[]{"mixamorig:LeftHand", "LeftHand", "LeftWrist", "handL", "leftHand", "HandL", "hand.l"};
            case L_HAND_R -> new String[]{"mixamorig:RightHand", "RightHand", "RightWrist", "handR", "rightHand", "HandR", "hand.r"};
            case L_THIGH_L -> new String[]{"mixamorig:LeftUpLeg", "LeftUpLeg", "LeftThigh", "LeftUpperLeg",
                    "thighL", "leftThigh", "UpperLegL", "ThighL", "upperleg.l"};
            case L_THIGH_R -> new String[]{"mixamorig:RightUpLeg", "RightUpLeg", "RightThigh", "RightUpperLeg",
                    "thighR", "rightThigh", "UpperLegR", "ThighR", "upperleg.r"};
            case L_SHIN_L -> new String[]{"mixamorig:LeftLeg", "LeftLeg", "LeftShin", "LeftLowerLeg",
                    "shinL", "leftLeg", "CalfL", "LowerLegL", "lowerleg.l"};
            case L_SHIN_R -> new String[]{"mixamorig:RightLeg", "RightLeg", "RightShin", "RightLowerLeg",
                    "shinR", "rightLeg", "CalfR", "LowerLegR", "lowerleg.r"};
            case L_FOOT_L -> new String[]{"mixamorig:LeftFoot", "LeftFoot", "LeftAnkle", "footL", "FootL", "leftFoot", "foot.l"};
            case L_FOOT_R -> new String[]{"mixamorig:RightFoot", "RightFoot", "RightAnkle", "footR", "FootR", "rightFoot", "foot.r"};
            default -> new String[]{logical};
        };
    }

    // ==================================================================
    // Quaternion / vector helpers (xyzw)
    // ==================================================================

    public static float[] axisAngleQuat(float x, float y, float z, float radians) {
        float len = (float) Math.sqrt(x * x + y * y + z * z);
        if (len < 1e-12f || Float.isNaN(len)) {
            return new float[]{0, 0, 0, 1};
        }
        float half = radians * 0.5f;
        float s = (float) Math.sin(half) / len;
        return new float[]{x * s, y * s, z * s, (float) Math.cos(half)};
    }

    public static float[] pitchQuat(float radiansAboutX) {
        return axisAngleQuat(1, 0, 0, radiansAboutX);
    }

    public static float[] yawQuat(float radiansAboutY) {
        return axisAngleQuat(0, 1, 0, radiansAboutY);
    }

    public static float[] rollQuat(float radiansAboutZ) {
        return axisAngleQuat(0, 0, 1, radiansAboutZ);
    }

    /** Hamilton product a*b (apply b first, then a, in column-vector convention). */
    public static float[] multiplyQuat(float[] a, float[] b) {
        return new float[]{
                a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
                a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
                a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
                a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2]
        };
    }

    /** Shortest-path slerp between xyzw quaternions; normalised result. */
    public static float[] slerp(float[] a, float[] b, float t) {
        t = clamp(t, 0.0f, 1.0f);
        float[] qa = normalizedQuat(a);
        float[] qb = normalizedQuat(b);
        float dot = qa[0] * qb[0] + qa[1] * qb[1] + qa[2] * qb[2] + qa[3] * qb[3];
        if (dot < 0.0f) {
            for (int i = 0; i < 4; i++) {
                qb[i] = -qb[i];
            }
            dot = -dot;
        }
        if (dot > 0.9995f) {
            return normalizedQuat(new float[]{
                    qa[0] + t * (qb[0] - qa[0]),
                    qa[1] + t * (qb[1] - qa[1]),
                    qa[2] + t * (qb[2] - qa[2]),
                    qa[3] + t * (qb[3] - qa[3])});
        }
        double theta = Math.acos(Math.max(-1.0, Math.min(1.0, dot)));
        double sinTheta = Math.sin(theta);
        double wa = Math.sin((1.0 - t) * theta) / sinTheta;
        double wb = Math.sin(t * theta) / sinTheta;
        return normalizedQuat(new float[]{
                (float) (wa * qa[0] + wb * qb[0]),
                (float) (wa * qa[1] + wb * qb[1]),
                (float) (wa * qa[2] + wb * qb[2]),
                (float) (wa * qa[3] + wb * qb[3])});
    }

    public static float[] normalizedQuat(float[] q) {
        Objects.requireNonNull(q, "quat");
        if (q.length != 4) {
            throw new IllegalArgumentException("quat must be xyzw (4 floats), got " + q.length);
        }
        float len = (float) Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        if (!(len > 1e-12f) || Float.isNaN(len) || Float.isInfinite(len)) {
            return new float[]{0, 0, 0, 1};
        }
        float inv = 1.0f / len;
        return new float[]{q[0] * inv, q[1] * inv, q[2] * inv, q[3] * inv};
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float fract(float v) {
        return v - (float) Math.floor(v);
    }

    // ==================================================================
    // GLB animation decoding (self-contained, minimal JSON handling)
    // ==================================================================

    /**
     * Decodes all animation clips from a binary GLB byte array.
     * Supports the single embedded BIN buffer, float and normalized-integer
     * accessors (with optional bufferView stride), LINEAR/STEP/CUBICSPLINE
     * (cubic stored in full; sampling degrades to linear between centres).
     * External buffers, sparse accessors and skins are not needed here.
     *
     * @throws IllegalArgumentException on malformed/unsupported input
     */
    public static List<Clip> parseGlbAnimations(byte[] glb) {
        GlbParts parts = splitGlb(glb);
        String animationsJson = extractArray(parts.json, "animations");
        if (animationsJson == null || animationsJson.isBlank()) {
            return List.of();
        }
        List<AccessorInfo> accessors = parseAccessors(parts.json);
        List<BufferViewInfo> bufferViews = parseBufferViews(parts.json);
        List<String> animationObjects = splitTopLevel(animationsJson);
        List<Clip> clips = new ArrayList<>();
        for (int ai = 0; ai < animationObjects.size(); ai++) {
            String anim = animationObjects.get(ai);
            String name = strField(anim, "name");
            if (name == null || name.isBlank()) {
                name = "animation" + ai;
            }
            String samplersJson = extractArray(anim, "samplers");
            List<String> samplerObjects = samplersJson == null ? List.of() : splitTopLevel(samplersJson);
            List<int[]> samplerAccessors = new ArrayList<>(); // {inputIdx, outputIdx}
            for (String sObj : samplerObjects) {
                Integer input = intField(sObj, "input");
                Integer output = intField(sObj, "output");
                if (input == null || output == null) {
                    throw new IllegalArgumentException("GLB animation \"" + name + "\": sampler missing input/output");
                }
                samplerAccessors.add(new int[]{input, output}); // Sampler built per-channel (components depend on path)
            }
            String channelsJson = extractArray(anim, "channels");
            List<String> channelObjects = channelsJson == null ? List.of() : splitTopLevel(channelsJson);
            List<Clip.Channel> channels = new ArrayList<>();
            for (String cObj : channelObjects) {
                Integer samplerIdx = intField(cObj, "sampler");
                String target = extractObjectAfter(cObj, "target");
                if (samplerIdx == null || target == null) {
                    continue;
                }
                Integer node = intField(target, "node");
                String pathStr = strField(target, "path");
                if (node == null || pathStr == null) {
                    continue; // unbound channel: nothing to animate
                }
                if (samplerIdx < 0 || samplerIdx >= samplerAccessors.size()) {
                    throw new IllegalArgumentException("GLB animation \"" + name + "\": channel references sampler "
                            + samplerIdx + " but only " + samplerAccessors.size() + " samplers exist");
                }
                // Interpolation lives on the sampler object; re-read it here.
                String interpStr = strField(samplerObjects.get(samplerIdx), "interpolation");
                Clip.Interpolation interp = Clip.Interpolation.parse(interpStr);
                Clip.Path path = Clip.Path.parse(pathStr);
                int[] accIdx = samplerAccessors.get(samplerIdx);
                float[] times = readAccessorFloats(accIdx[0], accessors, bufferViews, parts.bin, 1);
                int comps = accessorComponents(accIdx[1], accessors, path.components());
                float[] values = readAccessorFloats(accIdx[1], accessors, bufferViews, parts.bin, comps);
                Clip.Sampler sampler = new Clip.Sampler(times, values, interp, comps);
                channels.add(new Clip.Channel(node, path, sampler));
            }
            clips.add(new Clip(name, channels));
        }
        return clips;
    }

    /** Parses and registers all clips found in {@code glb}; returns them. */
    public List<Clip> registerGlbAnimations(byte[] glb) {
        List<Clip> clips = parseGlbAnimations(glb);
        registerClips(clips);
        return clips;
    }

    /** Node index -&gt; node name for every named node in the GLB (empty if none). */
    public static Map<Integer, String> parseGlbNodeNames(byte[] glb) {
        GlbParts parts = splitGlb(glb);
        Map<Integer, String> out = new LinkedHashMap<>();
        String nodesJson = extractTopLevelArray(parts.json, "nodes");
        if (nodesJson == null) {
            return out;
        }
        List<String> nodes = splitTopLevel(nodesJson);
        for (int i = 0; i < nodes.size(); i++) {
            String name = strField(nodes.get(i), "name");
            if (name != null && !name.isBlank()) {
                out.put(i, name);
            }
        }
        return out;
    }

    /**
     * Node index -&gt; bone name from the first skin's {@code joints[]} joined
     * with node names — ready to pass to {@link #AnimationPlayer(Map)}.
     * Empty if the GLB has no skin or its joints are unnamed.
     */
    public static Map<Integer, String> parseGlbJointBoneNames(byte[] glb) {
        GlbParts parts = splitGlb(glb);
        Map<Integer, String> nodeNames = parseGlbNodeNames(glb);
        Map<Integer, String> out = new LinkedHashMap<>();
        String skinsJson = extractArray(parts.json, "skins");
        if (skinsJson == null || skinsJson.isBlank()) {
            return out;
        }
        List<String> skins = splitTopLevel(skinsJson);
        if (skins.isEmpty()) {
            return out;
        }
        String jointsJson = extractArray(skins.get(0), "joints");
        if (jointsJson == null) {
            return out;
        }
        Matcher m = Pattern.compile("-?\\d+").matcher(jointsJson);
        while (m.find()) {
            int nodeIdx = Integer.parseInt(m.group());
            String boneName = nodeNames.get(nodeIdx);
            if (boneName != null) {
                out.put(nodeIdx, boneName);
            }
        }
        return out;
    }

    // ---- GLB container ----

    private static final int GLTF_MAGIC = 0x46546C67;
    private static final int CHUNK_JSON = 0x4E4F534A;
    private static final int CHUNK_BIN = 0x004E4942;

    private static final class GlbParts {
        final String json;
        final byte[] bin;

        GlbParts(String json, byte[] bin) {
            this.json = json;
            this.bin = bin;
        }
    }

    private static GlbParts splitGlb(byte[] glb) {
        Objects.requireNonNull(glb, "glb");
        if (glb.length < 12) {
            throw new IllegalArgumentException("GLB too small for a header (" + glb.length + " bytes)");
        }
        ByteBuffer header = ByteBuffer.wrap(glb).order(ByteOrder.LITTLE_ENDIAN);
        if (header.getInt(0) != GLTF_MAGIC) {
            throw new IllegalArgumentException("bad GLB magic (expected 'glTF')");
        }
        if (header.getInt(4) != 2) {
            throw new IllegalArgumentException("unsupported GLB version " + header.getInt(4) + " (expected 2)");
        }
        int declared = header.getInt(8);
        int limit = declared > 0 ? Math.min(declared, glb.length) : glb.length;
        if (declared > glb.length) {
            throw new IllegalArgumentException("GLB header length " + declared + " > file length " + glb.length);
        }
        String json = null;
        byte[] bin = null;
        int offset = 12;
        while (offset + 8 <= limit) {
            int chunkLength = header.getInt(offset);
            int chunkType = header.getInt(offset + 4);
            int dataStart = offset + 8;
            if (chunkLength < 0 || dataStart + chunkLength > limit) {
                throw new IllegalArgumentException("GLB chunk at " + offset + " length " + chunkLength + " overruns file");
            }
            if (chunkType == CHUNK_JSON) {
                json = new String(glb, dataStart, chunkLength, StandardCharsets.UTF_8).trim();
            } else if (chunkType == CHUNK_BIN) {
                bin = Arrays.copyOfRange(glb, dataStart, dataStart + chunkLength);
            }
            offset = dataStart + chunkLength;
        }
        if (json == null) {
            throw new IllegalArgumentException("GLB has no JSON chunk");
        }
        if (bin == null) {
            throw new IllegalArgumentException("GLB has no BIN chunk (embedded animations only)");
        }
        return new GlbParts(json, bin);
    }

    // ---- accessor / bufferView tables ----

    private static final class AccessorInfo {
        int bufferView = -1;
        long byteOffset = 0;
        int componentType = 0;
        int count = 0;
        String type = "";
        boolean normalized = false;
    }

    private static final class BufferViewInfo {
        int buffer = 0;
        long byteOffset = 0;
        long byteLength = 0;
        int byteStride = -1;
    }

    private static List<AccessorInfo> parseAccessors(String json) {
        List<AccessorInfo> out = new ArrayList<>();
        String arr = extractArray(json, "accessors");
        if (arr == null) {
            return out;
        }
        for (String obj : splitTopLevel(arr)) {
            AccessorInfo a = new AccessorInfo();
            Integer bv = intField(obj, "bufferView");
            a.bufferView = bv == null ? -1 : bv;
            Integer bo = intField(obj, "byteOffset");
            a.byteOffset = bo == null ? 0 : bo;
            Integer ct = intField(obj, "componentType");
            a.componentType = ct == null ? 0 : ct;
            Integer count = intField(obj, "count");
            a.count = count == null ? 0 : count;
            String type = strField(obj, "type");
            a.type = type == null ? "" : type;
            a.normalized = boolField(obj, "normalized");
            out.add(a);
        }
        return out;
    }

    private static List<BufferViewInfo> parseBufferViews(String json) {
        List<BufferViewInfo> out = new ArrayList<>();
        String arr = extractArray(json, "bufferViews");
        if (arr == null) {
            return out;
        }
        for (String obj : splitTopLevel(arr)) {
            BufferViewInfo v = new BufferViewInfo();
            Integer buf = intField(obj, "buffer");
            v.buffer = buf == null ? 0 : buf;
            Integer bo = intField(obj, "byteOffset");
            v.byteOffset = bo == null ? 0 : bo;
            Integer bl = intField(obj, "byteLength");
            v.byteLength = bl == null ? 0 : bl;
            Integer bs = intField(obj, "byteStride");
            v.byteStride = bs == null ? -1 : bs;
            out.add(v);
        }
        return out;
    }

    private static int accessorComponents(int accessorIdx, List<AccessorInfo> accessors, int fallback) {
        if (accessorIdx < 0 || accessorIdx >= accessors.size()) {
            throw new IllegalArgumentException("GLB accessor index " + accessorIdx + " out of range ("
                    + accessors.size() + " accessors)");
        }
        return switch (accessors.get(accessorIdx).type) {
            case "SCALAR" -> 1;
            case "VEC2" -> 2;
            case "VEC3" -> 3;
            case "VEC4" -> 4;
            case "MAT2" -> 4;
            case "MAT3" -> 9;
            case "MAT4" -> 16;
            default -> fallback;
        };
    }

    private static float[] readAccessorFloats(int accessorIdx, List<AccessorInfo> accessors,
                                              List<BufferViewInfo> bufferViews, byte[] bin, int components) {
        if (accessorIdx < 0 || accessorIdx >= accessors.size()) {
            throw new IllegalArgumentException("GLB accessor index " + accessorIdx + " out of range ("
                    + accessors.size() + " accessors)");
        }
        AccessorInfo acc = accessors.get(accessorIdx);
        if (acc.bufferView < 0 || acc.bufferView >= bufferViews.size()) {
            throw new IllegalArgumentException("GLB accessor " + accessorIdx + " references bufferView "
                    + acc.bufferView + " (sparse/external accessors unsupported)");
        }
        BufferViewInfo view = bufferViews.get(acc.bufferView);
        if (view.buffer != 0) {
            throw new IllegalArgumentException("GLB accessor " + accessorIdx + ": external buffers unsupported");
        }
        int compBytes = switch (acc.componentType) {
            case 5120, 5121 -> 1;   // BYTE, UNSIGNED_BYTE
            case 5122, 5123 -> 2;   // SHORT, UNSIGNED_SHORT
            case 5125, 5126 -> 4;   // UNSIGNED_INT, FLOAT
            default -> throw new IllegalArgumentException("GLB accessor " + accessorIdx
                    + ": unsupported componentType " + acc.componentType);
        };
        int typeComponents = accessorComponents(accessorIdx, accessors, components);
        int readComponents = Math.max(components, 0);
        if (typeComponents > 0 && readComponents == 0) {
            readComponents = typeComponents;
        }
        if (readComponents <= 0) {
            throw new IllegalArgumentException("GLB accessor " + accessorIdx + ": cannot determine component count");
        }
        int elemSize = compBytes * typeComponents;
        int stride = view.byteStride > 0 ? view.byteStride : elemSize;
        long base = view.byteOffset + acc.byteOffset;
        float[] out = new float[acc.count * readComponents];
        ByteBuffer buf = ByteBuffer.wrap(bin).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < acc.count; i++) {
            long elemBase = base + (long) i * stride;
            for (int c = 0; c < readComponents; c++) {
                long off = elemBase + (long) c * compBytes;
                if (off < 0 || off + compBytes > bin.length) {
                    throw new IllegalArgumentException("GLB accessor " + accessorIdx + " element " + i
                            + " overruns BIN chunk");
                }
                out[i * readComponents + c] = readComponent(buf, (int) off, acc.componentType, acc.normalized);
            }
        }
        return out;
    }

    private static float readComponent(ByteBuffer buf, int off, int componentType, boolean normalized) {
        return switch (componentType) {
            case 5126 -> buf.getFloat(off); // FLOAT
            case 5125 -> {                  // UNSIGNED_INT
                long v = buf.getInt(off) & 0xFFFFFFFFL;
                yield normalized ? (float) (v / 4294967295.0) : (float) v;
            }
            case 5123 -> {                  // UNSIGNED_SHORT
                int v = buf.getShort(off) & 0xFFFF;
                yield normalized ? v / 65535.0f : (float) v;
            }
            case 5122 -> {                  // SHORT
                short v = buf.getShort(off);
                yield normalized ? Math.max(-1.0f, v / 32767.0f) : (float) v;
            }
            case 5121 -> {                  // UNSIGNED_BYTE
                int v = buf.get(off) & 0xFF;
                yield normalized ? v / 255.0f : (float) v;
            }
            case 5120 -> {                  // BYTE
                byte v = buf.get(off);
                yield normalized ? Math.max(-1.0f, v / 127.0f) : (float) v;
            }
            default -> throw new IllegalArgumentException("unsupported componentType " + componentType);
        };
    }

    // ---- tiny JSON helpers (regex + bracket balancing, repo style) ----

    /** Inner contents of the first top-level JSON array under {@code "key"}, or null. */
    private static String extractArray(String json, String key) {
        int keyIdx = json.indexOf("\"" + key + "\"");
        if (keyIdx < 0) {
            return null;
        }
        int colon = json.indexOf(':', keyIdx);
        if (colon < 0) {
            return null;
        }
        int open = json.indexOf('[', colon);
        if (open < 0) {
            return null;
        }
        int close = matchingClose(json, open, '[', ']');
        if (close < 0) {
            return null;
        }
        return json.substring(open + 1, close);
    }

    /** Like {@link #extractArray} but only matches {@code "key"} as a direct
     *  child of the root object (depth 1) - avoids e.g. {@code scenes[0].nodes}
     *  shadowing the top-level {@code nodes} array. */
    private static String extractTopLevelArray(String json, String key) {
        String needle = "\"" + key + "\"";
        int braceDepth = 0;
        int bracketDepth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (braceDepth == 1 && bracketDepth == 0 && json.startsWith(needle, i)) {
                int colon = json.indexOf(':', i + needle.length());
                if (colon < 0) {
                    return null;
                }
                int open = json.indexOf('[', colon);
                if (open < 0) {
                    return null;
                }
                int close = matchingClose(json, open, '[', ']');
                return close < 0 ? null : json.substring(open + 1, close);
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                braceDepth++;
            } else if (c == '}') {
                braceDepth--;
            } else if (c == '[') {
                bracketDepth++;
            } else if (c == ']') {
                bracketDepth--;
            }
        }
        return null;
    }

    /** The first {@code {...}} object under {@code "key"}, or null. */
    private static String extractObjectAfter(String json, String key) {
        int keyIdx = json.indexOf("\"" + key + "\"");
        if (keyIdx < 0) {
            return null;
        }
        int colon = json.indexOf(':', keyIdx);
        if (colon < 0) {
            return null;
        }
        int open = json.indexOf('{', colon);
        if (open < 0) {
            return null;
        }
        int close = matchingClose(json, open, '{', '}');
        if (close < 0) {
            return null;
        }
        return json.substring(open, close + 1);
    }

    private static int matchingClose(String s, int openIdx, char open, char close) {
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == open) {
                depth++;
            } else if (c == close) {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    /** Splits array inner contents into top-level comma-separated entries. */
    private static List<String> splitTopLevel(String inner) {
        List<String> out = new ArrayList<>();
        if (inner == null || inner.isBlank()) {
            return out;
        }
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        int start = 0;
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{' || c == '[') {
                depth++;
            } else if (c == '}' || c == ']') {
                depth--;
            } else if (c == ',' && depth == 0) {
                addTrimmed(out, inner.substring(start, i));
                start = i + 1;
            }
        }
        addTrimmed(out, inner.substring(start));
        return out;
    }

    private static void addTrimmed(List<String> out, String s) {
        String t = s.trim();
        if (!t.isEmpty()) {
            out.add(t);
        }
    }

    private static String strField(String obj, String field) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(field) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
                .matcher(obj);
        return m.find() ? unescapeJson(m.group(1)) : null;
    }

    private static Integer intField(String obj, String field) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(field) + "\"\\s*:\\s*(-?\\d+)").matcher(obj);
        return m.find() ? Integer.valueOf(m.group(1)) : null;
    }

    private static boolean boolField(String obj, String field) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(field) + "\"\\s*:\\s*(true|false)").matcher(obj);
        return m.find() && Boolean.parseBoolean(m.group(1));
    }

    private static String unescapeJson(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                switch (n) {
                    case 'n' -> sb.append('\n');
                    case 't' -> sb.append('\t');
                    case 'r' -> sb.append('\r');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'u' -> {
                        if (i + 4 < s.length()) {
                            try {
                                sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                                i += 4;
                            } catch (NumberFormatException e) {
                                sb.append('u');
                            }
                        } else {
                            sb.append('u');
                        }
                    }
                    default -> sb.append(n);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
