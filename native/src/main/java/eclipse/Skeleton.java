package eclipse;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Skinned-animation skeleton: an immutable bind-pose template plus, per
 * instance, the current local translation/quaternion/scale for every node.
 *
 * <p>Structure (built by {@code GlbLoader} from a glTF {@code nodes} +
 * {@code skins} pair):
 * <ul>
 *   <li><b>Joints</b> are the skin's {@code joints} node indices, in skin
 *       order. Joint {@code j} (the index stored in {@code JOINTS_0} and used
 *       in {@link #computeJointMatrices(float[])}) is skin-order index
 *       {@code j}; its name is {@link #boneNames()} {@code [j]}.</li>
 *   <li><b>Nodes</b> are <em>all</em> glTF nodes, with parent links derived
 *       from {@code children}. World matrices are computed over the full node
 *       tree, so non-joint ancestors/orientation nodes between joints are
 *       reproduced exactly as in glTF. Non-joint nodes always use their bind
 *       local transform unless addressed by name via
 *       {@link #setLocal(String, float[], float[])} /
 *       {@link #setLocalScale(String, float[])}.</li>
 *   <li>Each node's bind local is stored decomposed as translation /
 *       xyzw-quaternion / scale. Nodes defined by a {@code matrix} are
 *       decomposed once at load (see {@link #decomposeLocalMatrix}). Each
 *       instance also holds a mutable local scale per node, initialized
 *       from the bind scale and changeable via
 *       {@link #setLocalScale(String, float[])} (e.g. squash/stretch);
 *       {@code setLocal} has no scale parameter and leaves the current
 *       scale untouched. Until {@code setLocalScale} is called (or after
 *       {@link #resetBindPose()}), the bind scale is used.</li>
 *   <li>{@code inverseBindMatrices[j]} is the skin accessor matrix for joint
 *       {@code j} (column-major), or identity if the skin omits it.</li>
 * </ul>
 *
 * <p><b>Bind-pose identity sanity:</b> at bind pose (never call
 * {@code setLocal}, or after {@link #resetBindPose()}), each joint's world
 * matrix reconstructed here equals the bind world matrix the exporter used
 * to compute its inverse-bind matrix, so
 * {@code world * inverseBindMatrix ≈ identity} for every joint. A skinned
 * draw at bind pose therefore reproduces the stored {@code POSITION}
 * attributes (the same picture as the static
 * {@code GlbLoader.loadOperatorMesh} / {@code Renderer.render} path), and
 * any deviation from identity at bind pose indicates a loader/hierarchy bug
 * rather than animation.
 *
 * <p>One loaded {@code Skeleton} is the shared template; call
 * {@link #instantiate()} (or the copy constructor) for one instance per bot.
 * Instances are <em>not</em> thread-safe: pose and compute on the render
 * thread, one instance per animated bot.
 */
public final class Skeleton {

    /**
     * Immutable bind template shared by all instances of one rig. Built by
     * {@code GlbLoader}; package-private because only the loader constructs
     * templates.
     */
    static final class Template {
        /** Joint (bone) names in skin/joint order; index = JOINTS_0 value. */
        final String[] jointBoneNames;
        /** Joint -&gt; node index, same order as {@link #jointBoneNames}. */
        final int[] jointNodeIndices;
        /** Column-major inverse-bind matrices, {@code jointCount * 16}. */
        final float[] inverseBindMatrices;
        /** All glTF node names (fallback {@code "node_<i>"} if unnamed). */
        final String[] nodeNames;
        /** Node parent index, or -1 for a root. */
        final int[] nodeParents;
        /** Bind local translations, {@code nodeCount * 3}. */
        final float[] bindTranslations;
        /** Bind local rotations, xyzw, {@code nodeCount * 4} (normalized). */
        final float[] bindQuatsXyzw;
        /** Bind local scales, {@code nodeCount * 3}. */
        final float[] bindScales;
        /** Node indices sorted so parents always precede their children. */
        final int[] topoOrder;
        /** Bone name -&gt; joint (skin-order) index. */
        final Map<String, Integer> jointIndexByName;
        /** Node name -&gt; node index (first node wins on duplicate names). */
        final Map<String, Integer> nodeIndexByName;

        Template(String[] jointBoneNames, int[] jointNodeIndices, float[] inverseBindMatrices,
                 String[] nodeNames, int[] nodeParents,
                 float[] bindTranslations, float[] bindQuatsXyzw, float[] bindScales) {
            Objects.requireNonNull(jointBoneNames, "jointBoneNames");
            Objects.requireNonNull(jointNodeIndices, "jointNodeIndices");
            Objects.requireNonNull(inverseBindMatrices, "inverseBindMatrices");
            Objects.requireNonNull(nodeNames, "nodeNames");
            Objects.requireNonNull(nodeParents, "nodeParents");
            Objects.requireNonNull(bindTranslations, "bindTranslations");
            Objects.requireNonNull(bindQuatsXyzw, "bindQuatsXyzw");
            Objects.requireNonNull(bindScales, "bindScales");

            int joints = jointBoneNames.length;
            if (joints == 0) {
                throw new IllegalArgumentException("skeleton template needs at least one joint");
            }
            if (jointNodeIndices.length != joints) {
                throw new IllegalArgumentException("jointNodeIndices length " + jointNodeIndices.length
                        + " != joint count " + joints);
            }
            if (inverseBindMatrices.length != joints * 16) {
                throw new IllegalArgumentException("inverseBindMatrices must be jointCount*16 = "
                        + joints * 16 + ", got " + inverseBindMatrices.length);
            }
            int nodes = nodeNames.length;
            if (nodeParents.length != nodes || bindTranslations.length != nodes * 3
                    || bindQuatsXyzw.length != nodes * 4 || bindScales.length != nodes * 3) {
                throw new IllegalArgumentException("node arrays inconsistent for " + nodes + " nodes");
            }
            for (int j = 0; j < joints; j++) {
                int node = jointNodeIndices[j];
                if (node < 0 || node >= nodes) {
                    throw new IllegalArgumentException("joint " + j + " (" + jointBoneNames[j]
                            + ") references node " + node + " outside 0.." + (nodes - 1));
                }
            }
            for (int i = 0; i < nodes; i++) {
                int p = nodeParents[i];
                if (p < -1 || p >= nodes || p == i) {
                    throw new IllegalArgumentException("node " + i + " has invalid parent " + p);
                }
            }

            this.jointBoneNames = jointBoneNames.clone();
            this.jointNodeIndices = jointNodeIndices.clone();
            this.inverseBindMatrices = inverseBindMatrices.clone();
            this.nodeNames = nodeNames.clone();
            this.nodeParents = nodeParents.clone();
            this.bindTranslations = bindTranslations.clone();
            this.bindQuatsXyzw = bindQuatsXyzw.clone();
            this.bindScales = bindScales.clone();
            for (int i = 0; i < nodes; i++) {
                normalizeQuatInPlace(this.bindQuatsXyzw, i * 4);
            }

            this.jointIndexByName = new HashMap<>();
            for (int j = 0; j < joints; j++) {
                this.jointIndexByName.putIfAbsent(this.jointBoneNames[j], j);
            }
            this.nodeIndexByName = new HashMap<>();
            for (int i = 0; i < nodes; i++) {
                if (this.nodeNames[i] != null) {
                    this.nodeIndexByName.putIfAbsent(this.nodeNames[i], i);
                }
            }
            this.topoOrder = topoOrder(this.nodeParents);
        }

        int jointCount() {
            return jointBoneNames.length;
        }

        int nodeCount() {
            return nodeNames.length;
        }

        /** Parents-before-children node order; also rejects parent cycles. */
        private static int[] topoOrder(int[] parents) {
            int n = parents.length;
            int[] depth = new int[n];
            Arrays.fill(depth, -1);
            List<Integer> chain = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (depth[i] >= 0) {
                    continue;
                }
                chain.clear();
                int cur = i;
                while (cur >= 0 && depth[cur] < 0) {
                    if (chain.contains(cur)) {
                        throw new IllegalArgumentException("cycle in node hierarchy at node " + cur);
                    }
                    chain.add(cur);
                    cur = parents[cur];
                }
                int d = cur >= 0 ? depth[cur] : -1;
                for (int k = chain.size() - 1; k >= 0; k--) {
                    depth[chain.get(k)] = ++d;
                }
            }
            Integer[] boxed = new Integer[n];
            for (int i = 0; i < n; i++) {
                boxed[i] = i;
            }
            Arrays.sort(boxed, Comparator.comparingInt((Integer v) -> depth[v]));
            int[] order = new int[n];
            for (int i = 0; i < n; i++) {
                order[i] = boxed[i];
            }
            return order;
        }
    }

    private final Template template;
    /** Current local translations, nodeCount*3 (bind until setLocal). */
    private final float[] translations;
    /** Current local quaternions xyzw, nodeCount*4 (bind until setLocal). */
    private final float[] quats;
    /** Current local scales xyz, nodeCount*3 (bind until setLocalScale). */
    private final float[] scales;
    /** Scratch world matrices, nodeCount*16, reused by computeJointMatrices. */
    private final float[] worldScratch;
    private final float[] localScratch = new float[16];

    /** Creates an instance at bind pose sharing {@code template}. Package-private: GlbLoader use. */
    Skeleton(Template template) {
        this.template = Objects.requireNonNull(template, "template");
        this.translations = template.bindTranslations.clone();
        this.quats = template.bindQuatsXyzw.clone();
        this.scales = template.bindScales.clone();
        this.worldScratch = new float[template.nodeCount() * 16];
    }

    /**
     * Copy constructor: shares the immutable bind template with {@code other}
     * but copies its current local pose. Prefer {@link #instantiate()} for a
     * fresh bind-pose instance per bot.
     */
    public Skeleton(Skeleton other) {
        Objects.requireNonNull(other, "other");
        this.template = other.template;
        this.translations = other.translations.clone();
        this.quats = other.quats.clone();
        this.scales = other.scales.clone();
        this.worldScratch = new float[template.nodeCount() * 16];
    }

    /**
     * Returns a new instance sharing this skeleton's immutable bind template,
     * with all locals reset to bind pose. Use one instance per bot so bots
     * can pose independently.
     */
    public Skeleton instantiate() {
        return new Skeleton(template);
    }

    /** Number of joints (bones) in skin order. */
    public int jointCount() {
        return template.jointCount();
    }

    /**
     * Number of glTF nodes over <em>all</em> nodes (not the joint count) —
     * the range of node indices accepted by node-indexed accessors such as
     * {@link #getLocalScale(int)}. Package-private for blend/snapshot code
     * in this package that walks nodes by index.
     */
    int nodeCount() {
        return template.nodeCount();
    }

    /** Joint (bone) names in skin/joint order; a defensive copy. */
    public String[] boneNames() {
        return template.jointBoneNames.clone();
    }

    /** Skin-order joint index for {@code bone}, or -1 if there is no such joint. */
    public int jointIndex(String bone) {
        if (bone == null) {
            return -1;
        }
        Integer idx = template.jointIndexByName.get(bone);
        return idx == null ? -1 : idx;
    }

    /** True if {@code bone} is a joint of this skeleton. */
    public boolean hasBone(String bone) {
        return jointIndex(bone) >= 0;
    }

    /**
     * Bind local translation (xyz, defensive copy) of the bone/node named
     * {@code bone}; throws {@link IllegalArgumentException} for unknown names
     * (same lookup as {@link #setLocal}). Intended for bind-pose capture by
     * animation code that composes offsets on top of the bind pose.
     */
    public float[] getBindLocalTranslation(String bone) {
        Objects.requireNonNull(bone, "bone");
        int node = nodeForBone(bone);
        return Arrays.copyOfRange(template.bindTranslations, node * 3, node * 3 + 3);
    }

    /**
     * Bind local rotation (xyzw quaternion, defensive copy) of the
     * bone/node named {@code bone}; same lookup/failure as
     * {@link #getBindLocalTranslation(String)}.
     */
    public float[] getBindLocalQuat(String bone) {
        Objects.requireNonNull(bone, "bone");
        int node = nodeForBone(bone);
        return Arrays.copyOfRange(template.bindQuatsXyzw, node * 4, node * 4 + 4);
    }

    /**
     * Bind local scale (xyz, defensive copy) of the bone/node named
     * {@code bone}; same lookup/failure as
     * {@link #getBindLocalTranslation(String)}. Intended for callers that
     * compute an absolute scale (see {@link #setLocalScale(String, float[])})
     * from a factor relative to the bind pose.
     */
    public float[] getBindLocalScale(String bone) {
        Objects.requireNonNull(bone, "bone");
        int node = nodeForBone(bone);
        return Arrays.copyOfRange(template.bindScales, node * 3, node * 3 + 3);
    }

    /**
     * Current local translation (xyz, defensive copy) for glTF node
     * {@code nodeIndex} — an index over ALL nodes
     * ({@code 0..nodeCount-1}), <em>not</em> a skin-order joint index
     * (skin order differs from node order; e.g. KayKit joint 1 is node 28).
     * Package-private test helper for verifying {@link #setLocal} /
     * animation sampling landed on a specific node.
     */
    float[] getLocalTranslation(int nodeIndex) {
        checkNodeIndex(nodeIndex);
        return Arrays.copyOfRange(translations, nodeIndex * 3, nodeIndex * 3 + 3);
    }

    /**
     * Current local rotation (xyzw quaternion, defensive copy) for glTF
     * node {@code nodeIndex}; same indexing as
     * {@link #getLocalTranslation(int)}. Package-private test helper.
     */
    float[] getLocalQuat(int nodeIndex) {
        checkNodeIndex(nodeIndex);
        return Arrays.copyOfRange(quats, nodeIndex * 4, nodeIndex * 4 + 4);
    }

    /**
     * Current local translation (xyz, defensive copy) of the bone/node
     * named {@code bone}; same lookup/failure as
     * {@link #getBindLocalTranslation(String)}. Package-private test helper
     * (equals the bind getter immediately after {@link #resetBindPose()}).
     */
    float[] getLocalTranslation(String bone) {
        Objects.requireNonNull(bone, "bone");
        return getLocalTranslation(nodeForBone(bone));
    }

    /**
     * Current local rotation (xyzw quaternion, defensive copy) of the
     * bone/node named {@code bone}; same lookup/failure as
     * {@link #getBindLocalQuat(String)}. Package-private test helper.
     */
    float[] getLocalQuat(String bone) {
        Objects.requireNonNull(bone, "bone");
        return getLocalQuat(nodeForBone(bone));
    }

    /**
     * Current local scale (xyz, defensive copy) for glTF node
     * {@code nodeIndex}; same indexing as
     * {@link #getLocalTranslation(int)}. Equals the bind scale until
     * {@link #setLocalScale(String, float[])} (or the node-indexed overload)
     * changes it, and again after {@link #resetBindPose()}.
     */
    float[] getLocalScale(int nodeIndex) {
        checkNodeIndex(nodeIndex);
        return Arrays.copyOfRange(scales, nodeIndex * 3, nodeIndex * 3 + 3);
    }

    /**
     * Current local scale (xyz, defensive copy) of the bone/node named
     * {@code bone}; same lookup/failure as
     * {@link #getBindLocalScale(String)}. Package-private blend/test helper,
     * mirroring {@link #getLocalTranslation(String)} /
     * {@link #getLocalQuat(String)}.
     */
    float[] getLocalScale(String bone) {
        Objects.requireNonNull(bone, "bone");
        return getLocalScale(nodeForBone(bone));
    }

    private void checkNodeIndex(int nodeIndex) {
        int nodes = template.nodeCount();
        if (nodeIndex < 0 || nodeIndex >= nodes) {
            throw new IllegalArgumentException("nodeIndex " + nodeIndex
                    + " outside 0.." + (nodes - 1));
        }
    }

    /** Restores every node's local translation/quaternion/scale to its bind value. */
    public void resetBindPose() {
        System.arraycopy(template.bindTranslations, 0, translations, 0, translations.length);
        System.arraycopy(template.bindQuatsXyzw, 0, quats, 0, quats.length);
        System.arraycopy(template.bindScales, 0, scales, 0, scales.length);
    }

    /**
     * Sets the local pose of the bone (joint) named {@code bone}.
     *
     * <ul>
     *   <li>{@code translationOrNull}: {@code float[3]} xyz, copied; or
     *       {@code null} to restore this bone's bind translation.</li>
     *   <li>{@code quatXyzwOrNull}: {@code float[4]} xyzw (normalized here),
     *       copied; or {@code null} to restore this bone's bind rotation.</li>
     * </ul>
     *
     * <p>Scale is not addressed here and is left untouched (see
     * {@link #setLocalScale(String, float[])}); {@code null} components
     * restore only this bone's bind translation/rotation, not its scale. A name
     * that is not a joint but matches a non-joint node on the path to a joint
     * (e.g. an armature node) is also accepted and poses that node; an
     * entirely unknown name throws {@link IllegalArgumentException} so rig /
     * clip name mismatches surface immediately instead of silently freezing
     * a bone (callers sampling foreign clips can pre-filter with
     * {@link #hasBone(String)} / {@link #jointIndex(String)}).
     *
     * <p>Both components are validated before either is applied, so a
     * rejected call (bad length, zero-length/non-finite quaternion,
     * non-finite translation) leaves this node's pose unchanged.
     */
    public void setLocal(String bone, float[] translationOrNull, float[] quatXyzwOrNull) {
        Objects.requireNonNull(bone, "bone");
        int node = nodeForBone(bone);
        // Validate (and normalize) everything before mutating any state:
        // previously a bad quaternion was only rejected after the new
        // translation had already been copied in.
        float qx = 0f, qy = 0f, qz = 0f, qw = 0f;
        boolean hasQuat = quatXyzwOrNull != null;
        if (hasQuat) {
            if (quatXyzwOrNull.length != 4) {
                throw new IllegalArgumentException("quaternion for bone '" + bone
                        + "' must be float[4] xyzw, got float[" + quatXyzwOrNull.length + "]");
            }
            for (float c : quatXyzwOrNull) {
                if (!Float.isFinite(c)) {
                    throw new IllegalArgumentException("quaternion for bone '" + bone
                            + "' must be finite");
                }
            }
            float len = (float) Math.sqrt(quatXyzwOrNull[0] * quatXyzwOrNull[0]
                    + quatXyzwOrNull[1] * quatXyzwOrNull[1]
                    + quatXyzwOrNull[2] * quatXyzwOrNull[2]
                    + quatXyzwOrNull[3] * quatXyzwOrNull[3]);
            if (!(len > 0f)) {
                throw new IllegalArgumentException("quaternion for bone '" + bone + "' has zero length");
            }
            qx = quatXyzwOrNull[0] / len;
            qy = quatXyzwOrNull[1] / len;
            qz = quatXyzwOrNull[2] / len;
            qw = quatXyzwOrNull[3] / len;
        }
        if (translationOrNull != null) {
            if (translationOrNull.length != 3) {
                throw new IllegalArgumentException("translation for bone '" + bone
                        + "' must be float[3], got float[" + translationOrNull.length + "]");
            }
            for (float c : translationOrNull) {
                if (!Float.isFinite(c)) {
                    throw new IllegalArgumentException("translation for bone '" + bone
                            + "' must be finite");
                }
            }
        }
        if (translationOrNull != null) {
            System.arraycopy(translationOrNull, 0, translations, node * 3, 3);
        } else {
            System.arraycopy(template.bindTranslations, node * 3, translations, node * 3, 3);
        }
        if (hasQuat) {
            int off = node * 4;
            quats[off + 0] = qx;
            quats[off + 1] = qy;
            quats[off + 2] = qz;
            quats[off + 3] = qw;
        } else {
            System.arraycopy(template.bindQuatsXyzw, node * 4, quats, node * 4, 4);
        }
    }

    /**
     * Sets the per-instance local scale of the bone (joint) named {@code bone},
     * for squash/stretch polish layered on top of the animated
     * translation/rotation from {@link #setLocal(String, float[], float[])}.
     *
     * <ul>
     *   <li>{@code scaleOrNull}: {@code float[3]} xyz <em>absolute</em> local
     *       scale, copied — this replaces the bind scale in
     *       {@link #computeJointMatrices(float[])} (it is not a multiplier;
     *       multiply the value from {@link #getBindLocalScale(String)} by a
     *       factor first if a bind-relative squash is intended); or
     *       {@code null} to restore this bone's bind scale.</li>
     * </ul>
     *
     * <p>Every component must be finite and {@code > 0}; a bad length or a
     * non-finite/non-positive component throws
     * {@link IllegalArgumentException} and leaves this node's scale
     * unchanged (validation completes before any state is mutated).
     * Name lookup/failure is the same as {@link #setLocal}: a joint name,
     * or a non-joint node name on the path to a joint, is accepted; an
     * entirely unknown name throws {@link IllegalArgumentException}.
     * Note the bind scale itself is restored verbatim by {@code null} /
     * {@link #resetBindPose()} even if a mirrored bind node (see
     * {@link #decomposeLocalMatrix}) carries a negative component, which
     * {@code setLocalScale} cannot set directly.
     */
    public void setLocalScale(String bone, float[] scaleOrNull) {
        Objects.requireNonNull(bone, "bone");
        setLocalScaleForNode(nodeForBone(bone), scaleOrNull, "bone '" + bone + "'");
    }

    /**
     * Node-indexed variant of {@link #setLocalScale(String, float[])} for
     * blend/snapshot code in this package that walks all nodes by index
     * (see {@link #nodeCount()}); {@code nodeIndex} is over <em>all</em>
     * nodes, not skin-order joints, and is bounds-checked the same way as
     * {@link #getLocalScale(int)}.
     */
    void setLocalScale(int nodeIndex, float[] scaleOrNull) {
        checkNodeIndex(nodeIndex);
        setLocalScaleForNode(nodeIndex, scaleOrNull, "node " + nodeIndex);
    }

    private void setLocalScaleForNode(int node, float[] scaleOrNull, String label) {
        if (scaleOrNull == null) {
            System.arraycopy(template.bindScales, node * 3, scales, node * 3, 3);
            return;
        }
        if (scaleOrNull.length != 3) {
            throw new IllegalArgumentException("scale for " + label
                    + " must be float[3] xyz, got float[" + scaleOrNull.length + "]");
        }
        for (float c : scaleOrNull) {
            if (!Float.isFinite(c) || !(c > 0f)) {
                throw new IllegalArgumentException("scale for " + label
                        + " must be finite and > 0");
            }
        }
        System.arraycopy(scaleOrNull, 0, scales, node * 3, 3);
    }

    private int nodeForBone(String bone) {
        Integer joint = template.jointIndexByName.get(bone);
        if (joint != null) {
            return template.jointNodeIndices[joint];
        }
        Integer node = template.nodeIndexByName.get(bone);
        if (node != null) {
            return node;
        }
        throw new IllegalArgumentException("unknown bone/node name '" + bone + "' ("
                + template.jointCount() + " joints: " + Arrays.toString(template.jointBoneNames) + ")");
    }

    /**
     * Fills {@code out} with {@code jointCount * 16} column-major matrices:
     * {@code out[j]} = world(joint j) * inverseBindMatrix(j), where world is
     * composed from the current locals over the full node hierarchy
     * (scene-root ancestors included). {@code out.length} must be at least
     * {@code jointCount() * 16}; extra elements are left untouched.
     *
     * <p>Bind-pose sanity: with no {@code setLocal}/{@code setLocalScale}
     * calls (or after {@link #resetBindPose()}, which also resets scales),
     * every matrix here is ≈ identity, so skinned vertices reproduce
     * their stored positions exactly.
     */
    public void computeJointMatrices(float[] out) {
        Objects.requireNonNull(out, "out");
        int need = jointCount() * 16;
        if (out.length < need) {
            throw new IllegalArgumentException("out must hold jointCount*16 = " + need
                    + " floats, got " + out.length);
        }
        float[] world = worldScratch;
        int[] parents = template.nodeParents;
        for (int node : template.topoOrder) {
            composeLocal(node, localScratch, 0);
            int parent = parents[node];
            if (parent < 0) {
                System.arraycopy(localScratch, 0, world, node * 16, 16);
            } else {
                multiply(world, parent * 16, localScratch, 0, world, node * 16);
            }
        }
        float[] ibm = template.inverseBindMatrices;
        for (int j = 0; j < jointCount(); j++) {
            multiply(world, template.jointNodeIndices[j] * 16, ibm, j * 16, out, j * 16);
        }
    }

    /**
     * Copies the model-space world matrix (column-major {@code float[16]},
     * updated by the most recent {@link #computeJointMatrices(float[])} call)
     * for {@code bone} into {@code out16}.
     *
     * @return {@code true} if {@code bone} exists on this skeleton, {@code false} otherwise
     */
    public boolean copyWorldMatrix(String bone, float[] out16) {
        if (bone == null || out16 == null || out16.length < 16) {
            return false;
        }
        Integer joint = template.jointIndexByName.get(bone);
        Integer nodeIdx = joint != null
                ? template.jointNodeIndices[joint]
                : template.nodeIndexByName.get(bone);
        if (nodeIdx == null) {
            return false;
        }
        System.arraycopy(worldScratch, nodeIdx * 16, out16, 0, 16);
        return true;
    }

    /** Local matrix (column-major, 16 at {@code out[off]}) = T * R(quat) * S(current scale; bind until setLocalScale). */
    private void composeLocal(int node, float[] out, int off) {
        float tx = translations[node * 3 + 0];
        float ty = translations[node * 3 + 1];
        float tz = translations[node * 3 + 2];
        float sx = scales[node * 3 + 0];
        float sy = scales[node * 3 + 1];
        float sz = scales[node * 3 + 2];

        float x = quats[node * 4 + 0];
        float y = quats[node * 4 + 1];
        float z = quats[node * 4 + 2];
        float w = quats[node * 4 + 3];
        float len = (float) Math.sqrt(x * x + y * y + z * z + w * w);
        if (len > 0f) {
            x /= len; y /= len; z /= len; w /= len;
        } else {
            x = 0f; y = 0f; z = 0f; w = 1f;
        }
        // Rotation matrix, row-major names r<row><col>.
        float r00 = 1f - 2f * (y * y + z * z);
        float r01 = 2f * (x * y - z * w);
        float r02 = 2f * (x * z + y * w);
        float r10 = 2f * (x * y + z * w);
        float r11 = 1f - 2f * (x * x + z * z);
        float r12 = 2f * (y * z - x * w);
        float r20 = 2f * (x * z - y * w);
        float r21 = 2f * (y * z + x * w);
        float r22 = 1f - 2f * (x * x + y * y);

        // Column-major; basis columns scaled, translation in column 3.
        out[off + 0] = r00 * sx;  out[off + 1] = r10 * sx;  out[off + 2] = r20 * sx;  out[off + 3] = 0f;
        out[off + 4] = r01 * sy;  out[off + 5] = r11 * sy;  out[off + 6] = r21 * sy;  out[off + 7] = 0f;
        out[off + 8] = r02 * sz;  out[off + 9] = r12 * sz;  out[off + 10] = r22 * sz; out[off + 11] = 0f;
        out[off + 12] = tx;       out[off + 13] = ty;       out[off + 14] = tz;       out[off + 15] = 1f;
    }

    /** Column-major 4x4 multiply: {@code out[o] = a[aOff] * b[bOff]}. No overlap between out and inputs. */
    static void multiply(float[] a, int aOff, float[] b, int bOff, float[] out, int outOff) {
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                float sum = 0f;
                for (int k = 0; k < 4; k++) {
                    sum += a[aOff + k * 4 + row] * b[bOff + col * 4 + k];
                }
                out[outOff + col * 4 + row] = sum;
            }
        }
    }

    private static void normalizeQuatInPlace(float[] quats, int off) {
        float len = (float) Math.sqrt(quats[off] * quats[off] + quats[off + 1] * quats[off + 1]
                + quats[off + 2] * quats[off + 2] + quats[off + 3] * quats[off + 3]);
        if (len > 0f) {
            quats[off] /= len;
            quats[off + 1] /= len;
            quats[off + 2] /= len;
            quats[off + 3] /= len;
        } else {
            quats[off] = 0f;
            quats[off + 1] = 0f;
            quats[off + 2] = 0f;
            quats[off + 3] = 1f;
        }
    }

    /**
     * Decomposes a column-major local {@code matrix} into translation /
     * xyzw-quaternion / scale written at the given offsets (lengths 3/4/3).
     * Package-private for {@code GlbLoader}'s node parsing. A negative
     * determinant folds the mirror into scale-x. Degenerate (zero-scale)
     * basis columns yield an identity rotation.
     */
    static void decomposeLocalMatrix(float[] m, int mOff, float[] t, int tOff,
                                     float[] q, int qOff, float[] s, int sOff) {
        t[tOff + 0] = m[mOff + 12];
        t[tOff + 1] = m[mOff + 13];
        t[tOff + 2] = m[mOff + 14];

        float c0x = m[mOff + 0], c0y = m[mOff + 1], c0z = m[mOff + 2];
        float c1x = m[mOff + 4], c1y = m[mOff + 5], c1z = m[mOff + 6];
        float c2x = m[mOff + 8], c2y = m[mOff + 9], c2z = m[mOff + 10];
        float sx = (float) Math.sqrt(c0x * c0x + c0y * c0y + c0z * c0z);
        float sy = (float) Math.sqrt(c1x * c1x + c1y * c1y + c1z * c1z);
        float sz = (float) Math.sqrt(c2x * c2x + c2y * c2y + c2z * c2z);
        // det = c0 . (c1 x c2); negative => mirror, fold into scale-x.
        float det = c0x * (c1y * c2z - c1z * c2y)
                + c0y * (c1z * c2x - c1x * c2z)
                + c0z * (c1x * c2y - c1y * c2x);
        if (det < 0f) {
            sx = -sx;
        }
        s[sOff + 0] = sx;
        s[sOff + 1] = sy;
        s[sOff + 2] = sz;

        if (sx == 0f || sy == 0f || sz == 0f) {
            q[qOff + 0] = 0f;
            q[qOff + 1] = 0f;
            q[qOff + 2] = 0f;
            q[qOff + 3] = 1f;
            return;
        }
        // Rotation entries r<row><col> from the scale-normalized columns.
        float r00 = c0x / sx, r10 = c0y / sx, r20 = c0z / sx;
        float r01 = c1x / sy, r11 = c1y / sy, r21 = c1z / sy;
        float r02 = c2x / sz, r12 = c2y / sz, r22 = c2z / sz;

        float trace = r00 + r11 + r22;
        float x, y, z, w;
        if (trace > 0f) {
            float f = (float) (2.0 * Math.sqrt(trace + 1.0));
            w = 0.25f * f;
            x = (r21 - r12) / f;
            y = (r02 - r20) / f;
            z = (r10 - r01) / f;
        } else if (r00 > r11 && r00 > r22) {
            float f = (float) (2.0 * Math.sqrt(1.0 + r00 - r11 - r22));
            w = (r21 - r12) / f;
            x = 0.25f * f;
            y = (r01 + r10) / f;
            z = (r02 + r20) / f;
        } else if (r11 > r22) {
            float f = (float) (2.0 * Math.sqrt(1.0 + r11 - r00 - r22));
            w = (r02 - r20) / f;
            x = (r01 + r10) / f;
            y = 0.25f * f;
            z = (r12 + r21) / f;
        } else {
            float f = (float) (2.0 * Math.sqrt(1.0 + r22 - r00 - r11));
            w = (r10 - r01) / f;
            x = (r02 + r20) / f;
            y = (r12 + r21) / f;
            z = 0.25f * f;
        }
        float len = (float) Math.sqrt(x * x + y * y + z * z + w * w);
        if (len > 0f) {
            x /= len; y /= len; z /= len; w /= len;
        } else {
            x = 0f; y = 0f; z = 0f; w = 1f;
        }
        q[qOff + 0] = x;
        q[qOff + 1] = y;
        q[qOff + 2] = z;
        q[qOff + 3] = w;
    }
}
