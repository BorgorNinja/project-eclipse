package eclipse;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;

import java.util.Objects;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL12;

/**
 * Minimal static-mesh renderer (OpenGL 3.3 core, LWJGL 3.3.x).
 *
 * <p>Contract for the lead / {@code Main} integrator:
 * <ul>
 *   <li>Call {@link #init()} once, on the GLFW thread with the GL context current.</li>
 *   <li>Load a mesh with {@code GlbLoader.loadOperatorMesh(path)} (also on that thread,
 *       because the {@link Mesh} constructor creates VAO/VBO/EBO objects).</li>
 *   <li>Per frame: optionally {@link #setViewMatrix(float[])} /
 *       {@link #setProjectionMatrix(float[])} (column-major {@code float[16]}, the usual
 *       OpenGL / JOML {@code Matrix4f.get(float[])} layout; identity by default), then
 *       {@link #render(Mesh, float[])} with a column-major model matrix, and
 *       {@link #renderGroundGrid(float[])} for the ground grid quad.</li>
 *   <li>{@link #cleanup()} at shutdown; {@link Mesh#close()} per mesh.</li>
 *   <li>{@link #renderShadowBlob(float[])} for a soft contact-shadow blob
 *       under a bot (call after {@link #renderGroundGrid} and before the
 *       bot draws; see its javadoc for the expected model matrix).</li>
 * </ul>
 *
 * <p>Shading is a single Lambert term plus hemisphere ambient (ambient mixed
 * from a ground colour to a sky colour by the world-space normal's y), times
 * an optional diffuse texture sampled at {@code aUv} (attribute location 4):
 * {@code uColor * texture(uTex, vUv).rgb * (hemiAmbient + 0.80 * diff)}.
 * Meshes without UVs carry all-zero UVs and, unless a texture is selected via
 * {@link #setActiveTexture(int)}, sample a built-in 1x1 white texture, so
 * untextured meshes shade exactly as before (modulo the hemisphere term).
 * Normal transform assumes rotation / translation / uniform scale (no
 * non-uniform scale or shear): {@code mat3(uModel)}. The interpolated
 * normal is normalized in the fragment shader before lighting, the lit
 * colour is gamma-encoded ({@code pow(col, vec3(0.4545))}, paired with
 * sRGB texture decode on upload), and back faces are culled around mesh
 * draws when {@link #MESH_CULL_ENABLED} is {@code true} (the default),
 * except meshes marked double-sided via {@code Mesh#setDoubleSided(true)};
 * an alpha cutout ({@code Mesh#setAlphaCutoff}) discards texels below the
 * threshold in the fragment shader (a negative value disables it).
 *
 * <p>Texture selection is caller-driven (there is no per-mesh texture id):
 * call {@link #setActiveTexture(int)} with a GL texture id before each
 * {@link #render} / {@link #renderSkinned} draw; {@code 0} (the initial
 * state) means "use the built-in white texture". UV coordinates are passed
 * through unmodified — whoever uploads the image data is responsible for
 * any Y-flip convention (glTF UVs are top-left origin).
 *
 * <p>A second, skinned program ({@link #renderSkinned}) draws meshes loaded
 * with skin weights via the added {@code aJoints} (location 2) /
 * {@code aWeights} (location 3) float attributes and a
 * {@code uJointMatrices[64]} uniform array (world * inverseBindMatrix per
 * joint, from {@code Skeleton.computeJointMatrices}). The static program
 * and {@link #render} are unchanged; a skinned mesh may still be drawn with
 * {@code render} (bind pose), but a static (non-skinned) mesh must not be
 * passed to {@code renderSkinned} (it has no skin attributes).
 */
public final class Renderer {

    private Renderer() {
    }

    // ------------------------------------------------------------------ shaders

    private static final String VERTEX_SHADER = """
            #version 330 core
            layout (location = 0) in vec3 aPos;
            layout (location = 1) in vec3 aNormal;
            layout (location = 4) in vec2 aUv;
            uniform mat4 uModel;
            uniform mat4 uView;
            uniform mat4 uProjection;
            out vec3 vNormalWorld;
            out vec3 vWorldPos;
            out vec2 vUv;
            void main() {
                vec4 worldPos = uModel * vec4(aPos, 1.0);
                vWorldPos = worldPos.xyz;
                vNormalWorld = mat3(uModel) * aNormal;
                vUv = aUv;
                gl_Position = uProjection * uView * worldPos;
            }
            """;

    // Shared by the static and skinned programs. Hemisphere ambient:
    // ground colour for downward-facing normals, sky colour for upward,
    // blended by n.y in [0,1] after remap; plus the Lambert diffuse term.
    // Total linear light is roughly 0.065..1.04 per channel (ambient tops
    // out at vec3(0.190, 0.210, 0.240) for up-facing surfaces, diffuse
    // adds up to 0.80; the gamma encode below clamps to 1.0).
    private static final String FRAGMENT_SHADER = """
            #version 330 core
            in vec3 vNormalWorld;
            in vec3 vWorldPos;
            in vec2 vUv;
            uniform vec3 uColor;
            uniform vec3 uLightDir; // direction TO the light, world space
            uniform sampler2D uTex;
            uniform float uAlphaCutoff; // < 0 disables alpha cutout
            out vec4 fragColor;
            void main() {
                vec4 tex = texture(uTex, vUv);
                if (uAlphaCutoff >= 0.0 && tex.a < uAlphaCutoff) {
                    discard;
                }
                // Interpolated (and skin-blended) normals are not unit
                // length; normalize before any lighting use. Guard the
                // degenerate zero-length case (as in the skinned vertex
                // shader) and flip back faces so double-sided shells
                // light as if facing the viewer.
                vec3 n = dot(vNormalWorld, vNormalWorld) < 1e-6 ? vec3(0.0, 1.0, 0.0) : normalize(vNormalWorld);
                if (!gl_FrontFacing) {
                    n = -n;
                }
                // Wrapped diffuse: lifts faces turned away from the
                // light (front faces toward the camera when the light
                // is behind the surface) instead of going fully dark.
                // Displayed skin (post-gamma): front ~167, top ~198
                // (up from 157/184 under the previous constants).
                float diff = clamp((dot(n, normalize(uLightDir)) + 0.60) / 1.60, 0.0, 1.0);
                float hemi = clamp(n.y * 0.5 + 0.5, 0.0, 1.0);
                vec3 ambient = mix(vec3(0.090, 0.080, 0.065), vec3(0.190, 0.210, 0.240), hemi);
                vec3 albedo = uColor * tex.rgb;
                vec3 color = albedo * (ambient + 0.80 * diff);
                // Gamma encode: paired with the SRGB8_ALPHA8 hardware
                // decode on texture upload (in Main). Textures are
                // decoded to linear, lighting happens in linear here,
                // and pow(col, 1/2.2) re-encodes for display. The
                // built-in 1x1 white texture is unaffected (pow(1)=1).
                vec3 gammaCorrected = pow(clamp(color, 0.0, 1.0), vec3(0.4545));
                fragColor = vec4(gammaCorrected, 1.0);
            }
            """;

    private static final String GRID_VERTEX_SHADER = """
            #version 330 core
            layout (location = 0) in vec3 aPos;
            layout (location = 1) in vec3 aNormal;
            uniform mat4 uModel;
            uniform mat4 uView;
            uniform mat4 uProjection;
            out vec3 vWorldPos;
            void main() {
                vec4 worldPos = uModel * vec4(aPos, 1.0);
                vWorldPos = worldPos.xyz;
                gl_Position = uProjection * uView * worldPos;
            }
            """;

    private static final String GRID_FRAGMENT_SHADER = """
            #version 330 core
            in vec3 vWorldPos;
            uniform vec3 uColor;
            out vec4 fragColor;
            float gridLine(vec2 coord) {
                vec2 grid = abs(fract(coord - 0.5) - 0.5) / fwidth(coord);
                return 1.0 - min(min(grid.x, grid.y), 1.0);
            }
            void main() {
                float minor = gridLine(vWorldPos.xz);
                float major = gridLine(vWorldPos.xz / 5.0);
                vec3 color = uColor * 0.18;
                color = mix(color, uColor * 0.55, minor);
                color = mix(color, uColor, major);
                fragColor = vec4(color, 1.0);
            }
            """;

    // Contact-shadow blob: the dedicated quad's UVs sample a procedural
    // 64x64 radial-gradient texture (black RGB, alpha 1 at the centre
    // fading smoothly to 0 at the edge, built in createShadowBlobTexture).
    // Peak on-screen alpha is SHADOW_MAX_ALPHA (0.35).
    private static final String SHADOW_VERTEX_SHADER = """
            #version 330 core
            layout (location = 0) in vec3 aPos;
            layout (location = 4) in vec2 aUv;
            uniform mat4 uModel;
            uniform mat4 uView;
            uniform mat4 uProjection;
            out vec2 vUv;
            void main() {
                vUv = aUv;
                gl_Position = uProjection * uView * uModel * vec4(aPos, 1.0);
            }
            """;

    private static final String SHADOW_FRAGMENT_SHADER = """
            #version 330 core
            in vec2 vUv;
            uniform sampler2D uTex;
            uniform float uMaxAlpha;
            out vec4 fragColor;
            void main() {
                vec4 tex = texture(uTex, vUv);
                fragColor = vec4(tex.rgb, tex.a * uMaxAlpha);
            }
            """;

    // Skinned program: same Lambert fragment shader as the static one.
    // aJoints/aWeights are float vec4 attributes (joints already converted
    // from ubyte/ushort by GlbLoader); uJointMatrices is capped at 64 joints.
    // Bind-pose sanity: at bind pose every joint matrix is ~identity
    // (world * inverseBindMatrix), so skin * vec4(aPos,1) == aPos and this
    // program draws exactly the static bind pose.
    private static final String SKINNED_VERTEX_SHADER = """
            #version 330 core
            layout (location = 0) in vec3 aPos;
            layout (location = 1) in vec3 aNormal;
            layout (location = 2) in vec4 aJoints;
            layout (location = 3) in vec4 aWeights;
            layout (location = 4) in vec2 aUv;
            uniform mat4 uModel;
            uniform mat4 uView;
            uniform mat4 uProjection;
            uniform mat4 uJointMatrices[64];
            out vec3 vNormalWorld;
            out vec3 vWorldPos;
            out vec2 vUv;
            void main() {
                mat4 skin = aWeights.x * uJointMatrices[int(aJoints.x + 0.5)]
                          + aWeights.y * uJointMatrices[int(aJoints.y + 0.5)]
                          + aWeights.z * uJointMatrices[int(aJoints.z + 0.5)]
                          + aWeights.w * uJointMatrices[int(aJoints.w + 0.5)];
                vec4 worldPos = uModel * skin * vec4(aPos, 1.0);
                vWorldPos = worldPos.xyz;
                vec3 skinN = mat3(skin) * aNormal;
                vNormalWorld = mat3(uModel) * (dot(skinN, skinN) < 1e-6 ? vec3(0.0, 1.0, 0.0) : normalize(skinN));
                vUv = aUv;
                gl_Position = uProjection * uView * worldPos;
            }
            """;

    /** Maximum joints accepted by {@link #renderSkinned} (shader array size). */
    public static final int MAX_JOINTS = 64;

    /**
     * Master switch for back-face culling around static ({@link #render})
     * and skinned ({@link #renderSkinned}) mesh draws. When {@code true}
     * (the default), {@code GL_CULL_FACE} / {@code GL_BACK} /
     * {@code GL_CCW} front faces are enabled for the mesh draw and
     * disabled again afterwards; the ground grid and {@link #cleanup()}
     * also leave culling disabled. glTF winding is counter-clockwise
     * front faces, which is what this assumes — if a mesh's winding
     * turns out to be clockwise it would be inverted (exteriors culled,
     * interiors shown) and should be flipped here after a visual check
     * by setting {@code Renderer.MESH_CULL_ENABLED = false;} (e.g. in
     * {@code Main} right after {@link #init()}), which restores drawing
     * both faces. The lead may flip this either way; no other code
     * change is needed. A mesh marked double-sided via
     * {@code Mesh#setDoubleSided(true)} overrides this per draw (culling
     * disabled for that mesh only), regardless of this switch.
     */
    public static boolean MESH_CULL_ENABLED = true;

    // ------------------------------------------------------------------ state

    private static int program;
    private static int gridProgram;
    private static int locModel = -1;
    private static int locView = -1;
    private static int locProjection = -1;
    private static int locColor = -1;
    private static int locLightDir = -1;
    private static int locTex = -1;
    private static int locAlphaCutoff = -1;
    private static int gridLocModel = -1;
    private static int gridLocView = -1;
    private static int gridLocProjection = -1;
    private static int gridLocColor = -1;
    private static int skinnedProgram;
    private static int skinLocModel = -1;
    private static int skinLocView = -1;
    private static int skinLocProjection = -1;
    private static int skinLocColor = -1;
    private static int skinLocLightDir = -1;
    private static int skinLocTex = -1;
    private static int skinLocAlphaCutoff = -1;
    private static int skinLocJointMatrices = -1;
    /** Built-in 1x1 opaque-white texture bound when no texture is selected. */
    private static int defaultWhiteTexture;
    /** Caller-selected texture id (see {@link #setActiveTexture(int)}); 0 = default white. */
    private static int activeTexture;
    /** Scratch upload buffer: joint matrices padded with identity up to MAX_JOINTS. */
    private static final float[] skinUpload = new float[MAX_JOINTS * 16];

    private static float[] viewMatrix = identityMatrix();
    private static float[] projectionMatrix = identityMatrix();
    private static final float[] LIGHT_DIR = {-0.4f, 0.8f, 0.35f};
    private static Mesh gridMesh;

    // ---------------------------------------------------------- shadow blob

    /** Edge length (px) of the procedural radial-gradient shadow texture. */
    private static final int SHADOW_TEXTURE_SIZE = 64;
    /** Peak alpha (texture centre) of a contact-shadow blob. */
    private static final float SHADOW_MAX_ALPHA = 0.35f;

    private static int shadowProgram;
    private static int shadowLocModel = -1;
    private static int shadowLocView = -1;
    private static int shadowLocProjection = -1;
    private static int shadowLocTex = -1;
    private static int shadowLocMaxAlpha = -1;
    /** Procedural 64x64 radial texture (see {@link #createShadowBlobTexture()}). */
    private static int shadowTexture;
    /** Unit ground quad (XZ plane, [-0.5, 0.5], y=0) drawn by {@link #renderShadowBlob}. */
    private static Mesh shadowMesh;

    // ------------------------------------------------------------------ mesh

    /**
     * A static triangle mesh: one VAO, one interleaved VBO
     * ({@code position xyz, normal xyz, uv xy} per vertex, locations 0, 1
     * and 4; 8-float stride) and, when indices are supplied, one EBO. The
     * UV attribute is always present (all zeros when the mesh is built
     * without UVs) so every mesh feeds the same shader layout.
     */
    public static final class Mesh implements AutoCloseable {

        private final int vao;
        private final int vbo;
        private final int ebo;
        private final boolean hasIndices;
        /** Number of indices in the EBO, or 0 for non-indexed geometry. */
        public final int indexCount;
        /** Number of vertices. */
        public final int vertexCount;
        /** True when this mesh carries JOINTS_0/WEIGHTS_0 skin attributes (locations 2/3). */
        public final boolean skinned;
        /** True when this mesh was built with real UVs (attribute location 4). */
        public final boolean hasUv;
        /** Double-sided rendering (see {@link #setDoubleSided(boolean)}); default false. */
        private boolean doubleSided;
        /** Alpha-cutout threshold (see {@link #setAlphaCutoff(float)}); default -1 (disabled). */
        private float alphaCutoff = -1f;
        private boolean closed;

        /**
         * @param positions    xyz per vertex (length a multiple of 3, >= 3)
         * @param normals      xyz per vertex, or {@code null} to compute smooth
         *                     normals from positions+indices
         * @param indices      triangle indices, or {@code null}/empty for
         *                     sequential (non-indexed) triangles
         */
        public Mesh(float[] positions, float[] normals, int[] indices) {
            this(positions, normals, null, indices, null, null);
        }

        /**
         * Static-mesh overload with UVs: as
         * {@link #Mesh(float[], float[], int[])} plus {@code uvs}
         * (xy per vertex, length {@code vertexCount * 2}, or {@code null}
         * for all-zero UVs) interleaved at attribute location 4.
         */
        public Mesh(float[] positions, float[] normals, float[] uvs, int[] indices) {
            this(positions, normals, uvs, indices, null, null);
        }

        /**
         * As {@link #Mesh(float[], float[], int[])} but for a skinned mesh:
         * {@code joints} and {@code weights} are float vec4 per vertex
         * (length {@code vertexCount * 4}; weights should already be
         * normalized to sum to 1 — {@code GlbLoader} does this) and are
         * interleaved at attribute locations 2 and 3. UVs are all zero.
         * Passing {@code null} for both joints and weights gives the plain
         * static layout.
         */
        public Mesh(float[] positions, float[] normals, int[] indices,
                    float[] joints, float[] weights) {
            this(positions, normals, null, indices, joints, weights);
        }

        /**
         * As the canonical constructor, plus explicit double-sided /
         * alpha-cutout settings (applied after delegating to it). The
         * overloads without those parameters use the canonical-constructor
         * defaults {@code doubleSided=false}, {@code alphaCutoff=-1}
         * (cutout disabled).
         *
         * @param doubleSided whether back faces are drawn (culling disabled)
         * @param alphaCutoff alpha-cutout threshold, or negative to disable
         */
        public Mesh(float[] positions, float[] normals, float[] uvs, int[] indices,
                    float[] joints, float[] weights, boolean doubleSided, float alphaCutoff) {
            this(positions, normals, uvs, indices, joints, weights);
            this.doubleSided = doubleSided;
            this.alphaCutoff = alphaCutoff;
        }

        /**
         * Canonical constructor (the overloads without double-sided /
         * alpha-cutout parameters delegate here with defaults false / -1).
         * One layout for every mesh: static stride is 8 floats
         * (position xyz, normal xyz, uv xy at locations 0, 1, 4); skinned
         * stride is 16 floats (joints xyzw + weights xyzw inserted at
         * offsets 6..13, locations 2 and 3, uv still last at offset 14).
         * The UV attribute is always written — real {@code uvs} when
         * non-null (length {@code vertexCount * 2}), all zeros when null —
         * so the static and skinned shaders see one uniform layout.
         *
         * @param uvs      xy per vertex, or {@code null} for all-zero UVs
         * @param joints   float vec4 per vertex, or {@code null} (with
         *                 {@code weights} also null) for a static mesh
         * @param weights  float vec4 per vertex, or {@code null} (see above)
         */
        public Mesh(float[] positions, float[] normals, float[] uvs, int[] indices,
                    float[] joints, float[] weights) {
            Objects.requireNonNull(positions, "positions");
            if (positions.length == 0 || positions.length % 3 != 0) {
                throw new IllegalArgumentException(
                        "positions length must be a positive multiple of 3, got " + positions.length);
            }
            int verts = positions.length / 3;
            float[] nrm = normals;
            if (nrm == null) {
                nrm = computeNormals(positions, indices);
            } else if (nrm.length != positions.length) {
                throw new IllegalArgumentException(
                        "normals length " + nrm.length + " != positions length " + positions.length);
            }
            if (indices != null) {
                for (int idx : indices) {
                    if (idx < 0 || idx >= verts) {
                        throw new IllegalArgumentException(
                                "index " + idx + " out of range for " + verts + " vertices");
                    }
                }
            }
            if (uvs != null && uvs.length != verts * 2) {
                throw new IllegalArgumentException(
                        "uvs length " + uvs.length + " != vertexCount*2 = " + verts * 2);
            }

            boolean skinnedMesh = joints != null || weights != null;
            if (skinnedMesh && (joints == null || weights == null)) {
                throw new IllegalArgumentException(
                        "joints and weights must be supplied together (or both null for a static mesh)");
            }
            if (skinnedMesh && (joints.length != verts * 4 || weights.length != verts * 4)) {
                throw new IllegalArgumentException("joints/weights must be float[vertexCount*4] = "
                        + verts * 4 + ", got joints=" + joints.length + " weights=" + weights.length);
            }

            this.vertexCount = verts;
            this.skinned = skinnedMesh;
            this.hasUv = uvs != null;
            this.doubleSided = false;
            this.alphaCutoff = -1f;
            this.hasIndices = indices != null && indices.length > 0;
            this.indexCount = hasIndices ? indices.length : 0;

            // Interleave into a single VBO. One layout for all meshes:
            // static stride is 8 floats (position xyz, normal xyz,
            // uv xy at offsets 0..7); skinned inserts joints xyzw +
            // weights xyzw at offsets 6..13 for a stride of 16 floats,
            // with uv last at offsets 14..15. Null uvs leave zeros.
            int strideFloats = skinnedMesh ? 16 : 8;
            int uvOffset = skinnedMesh ? 14 : 6;
            float[] interleaved = new float[verts * strideFloats];
            for (int i = 0; i < verts; i++) {
                int o = i * strideFloats;
                interleaved[o + 0] = positions[i * 3 + 0];
                interleaved[o + 1] = positions[i * 3 + 1];
                interleaved[o + 2] = positions[i * 3 + 2];
                interleaved[o + 3] = nrm[i * 3 + 0];
                interleaved[o + 4] = nrm[i * 3 + 1];
                interleaved[o + 5] = nrm[i * 3 + 2];
                if (skinnedMesh) {
                    interleaved[o + 6] = joints[i * 4 + 0];
                    interleaved[o + 7] = joints[i * 4 + 1];
                    interleaved[o + 8] = joints[i * 4 + 2];
                    interleaved[o + 9] = joints[i * 4 + 3];
                    interleaved[o + 10] = weights[i * 4 + 0];
                    interleaved[o + 11] = weights[i * 4 + 1];
                    interleaved[o + 12] = weights[i * 4 + 2];
                    interleaved[o + 13] = weights[i * 4 + 3];
                }
                if (uvs != null) {
                    interleaved[o + uvOffset] = uvs[i * 2 + 0];
                    interleaved[o + uvOffset + 1] = uvs[i * 2 + 1];
                }
            }
            int strideBytes = strideFloats * Float.BYTES;

            this.vao = glGenVertexArrays();
            int vboId = 0;
            int eboId = 0;
            glBindVertexArray(vao);
            try {
                vboId = glGenBuffers();
                glBindBuffer(GL_ARRAY_BUFFER, vboId);
                var posBuf = BufferUtils.createFloatBuffer(interleaved.length);
                posBuf.put(interleaved).flip();
                glBufferData(GL_ARRAY_BUFFER, posBuf, GL_STATIC_DRAW);

                if (hasIndices) {
                    eboId = glGenBuffers();
                    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, eboId);
                    var idxBuf = BufferUtils.createIntBuffer(indices.length);
                    idxBuf.put(indices).flip();
                    glBufferData(GL_ELEMENT_ARRAY_BUFFER, idxBuf, GL_STATIC_DRAW);
                }

                glVertexAttribPointer(0, 3, GL_FLOAT, false, strideBytes, 0);
                glEnableVertexAttribArray(0);
                glVertexAttribPointer(1, 3, GL_FLOAT, false, strideBytes, 3 * Float.BYTES);
                glEnableVertexAttribArray(1);
                if (skinnedMesh) {
                    glVertexAttribPointer(2, 4, GL_FLOAT, false, strideBytes, 6 * Float.BYTES);
                    glEnableVertexAttribArray(2);
                    glVertexAttribPointer(3, 4, GL_FLOAT, false, strideBytes, 10 * Float.BYTES);
                    glEnableVertexAttribArray(3);
                }
                // UV (location 4) is always present, directly after the
                // skin attributes on skinned meshes, directly after the
                // normal on static meshes. The grid program declares no
                // location 4; an enabled-but-unread attribute is harmless.
                glVertexAttribPointer(4, 2, GL_FLOAT, false, strideBytes, uvOffset * Float.BYTES);
                glEnableVertexAttribArray(4);
            } finally {
                glBindBuffer(GL_ARRAY_BUFFER, 0);
                glBindVertexArray(0);
            }
            this.vbo = vboId;
            this.ebo = eboId;
        }

        /** Smooth vertex normals from triangle cross products; zero-area faces ignored. */
        private static float[] computeNormals(float[] positions, int[] indices) {
            float[] normals = new float[positions.length];
            int triCount;
            boolean indexed = indices != null && indices.length >= 3;
            if (indexed) {
                triCount = indices.length / 3;
            } else {
                triCount = positions.length / 9;
            }
            for (int t = 0; t < triCount; t++) {
                int a, b, c;
                if (indexed) {
                    a = indices[t * 3 + 0] * 3;
                    b = indices[t * 3 + 1] * 3;
                    c = indices[t * 3 + 2] * 3;
                } else {
                    a = t * 9;
                    b = t * 9 + 3;
                    c = t * 9 + 6;
                }
                float abx = positions[b] - positions[a];
                float aby = positions[b + 1] - positions[a + 1];
                float abz = positions[b + 2] - positions[a + 2];
                float acx = positions[c] - positions[a];
                float acy = positions[c + 1] - positions[a + 1];
                float acz = positions[c + 2] - positions[a + 2];
                float nx = aby * acz - abz * acy;
                float ny = abz * acx - abx * acz;
                float nz = abx * acy - aby * acx;
                normals[a] += nx; normals[a + 1] += ny; normals[a + 2] += nz;
                normals[b] += nx; normals[b + 1] += ny; normals[b + 2] += nz;
                normals[c] += nx; normals[c + 1] += ny; normals[c + 2] += nz;
            }
            for (int i = 0; i < normals.length; i += 3) {
                float len = (float) Math.sqrt(normals[i] * normals[i]
                        + normals[i + 1] * normals[i + 1]
                        + normals[i + 2] * normals[i + 2]);
                if (len > 0f) {
                    normals[i] /= len;
                    normals[i + 1] /= len;
                    normals[i + 2] /= len;
                } else {
                    normals[i + 1] = 1f; // degenerate vertex: arbitrary up normal
                }
            }
            return normals;
        }

        public int getIndexCount() {
            return indexCount;
        }

        public int getVertexCount() {
            return vertexCount;
        }

        /** True when this mesh carries skin attributes (see {@link #skinned}). */
        public boolean isSkinned() {
            return skinned;
        }

        /** True when this mesh was built with real UVs (see {@link #hasUv}). */
        public boolean hasUv() {
            return hasUv;
        }

        /**
         * Sets whether this mesh is drawn double-sided: {@code true}
         * disables back-face culling for draws of this mesh (both faces
         * render; back faces get flipped normals in the fragment shader),
         * {@code false} (the default) culls back faces as governed by
         * {@code Renderer.MESH_CULL_ENABLED}. Takes effect on the next
         * {@code render} / {@code renderSkinned} draw; no GL calls here.
         */
        public void setDoubleSided(boolean doubleSided) {
            this.doubleSided = doubleSided;
        }

        /** True when this mesh is drawn double-sided (see {@link #setDoubleSided}). */
        public boolean isDoubleSided() {
            return doubleSided;
        }

        /**
         * Sets the alpha-cutout threshold fed to the fragment shader as
         * {@code uAlphaCutoff} on the next draw: texels with
         * {@code alpha < alphaCutoff} are discarded. A negative value
         * (the default, {@code -1}) disables cutout entirely, so alpha is
         * ignored as before. Takes effect on the next
         * {@code render} / {@code renderSkinned} draw; no GL calls here.
         */
        public void setAlphaCutoff(float alphaCutoff) {
            this.alphaCutoff = alphaCutoff;
        }

        /** The alpha-cutout threshold (negative = disabled; see {@link #setAlphaCutoff}). */
        public float getAlphaCutoff() {
            return alphaCutoff;
        }

        /** Draws this mesh as triangles. Must be called on the GL thread. */
        public void draw() {
            if (closed) {
                throw new IllegalStateException("Mesh already closed");
            }
            glBindVertexArray(vao);
            if (hasIndices) {
                glDrawElements(GL_TRIANGLES, indexCount, GL_UNSIGNED_INT, 0);
            } else {
                glDrawArrays(GL_TRIANGLES, 0, vertexCount);
            }
            glBindVertexArray(0);
        }

        /** Deletes VAO/VBO/EBO. Idempotent. Must be called on the GL thread. */
        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (ebo != 0) {
                glDeleteBuffers(ebo);
            }
            glDeleteBuffers(vbo);
            glDeleteVertexArrays(vao);
        }
    }

    // ------------------------------------------------------------------ setup

    /**
     * Compiles the Lambert and ground-grid shader programs and creates the
     * ground quad. Idempotent. Enables depth testing. Face culling is left
     * disabled here and is enabled transiently around mesh draws only when
     * {@link #MESH_CULL_ENABLED} is set (it is disabled again before grid
     * draws and on {@link #cleanup()}).
     */
    public static void init() {
        if (program != 0) {
            return;
        }
        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER, "lambert");
        locModel = glGetUniformLocation(program, "uModel");
        locView = glGetUniformLocation(program, "uView");
        locProjection = glGetUniformLocation(program, "uProjection");
        locColor = glGetUniformLocation(program, "uColor");
        locLightDir = glGetUniformLocation(program, "uLightDir");
        locTex = glGetUniformLocation(program, "uTex");
        locAlphaCutoff = glGetUniformLocation(program, "uAlphaCutoff");

        gridProgram = createProgram(GRID_VERTEX_SHADER, GRID_FRAGMENT_SHADER, "ground-grid");
        gridLocModel = glGetUniformLocation(gridProgram, "uModel");
        gridLocView = glGetUniformLocation(gridProgram, "uView");
        gridLocProjection = glGetUniformLocation(gridProgram, "uProjection");
        gridLocColor = glGetUniformLocation(gridProgram, "uColor");

        skinnedProgram = createProgram(SKINNED_VERTEX_SHADER, FRAGMENT_SHADER, "skinned-lambert");
        skinLocModel = glGetUniformLocation(skinnedProgram, "uModel");
        skinLocView = glGetUniformLocation(skinnedProgram, "uView");
        skinLocProjection = glGetUniformLocation(skinnedProgram, "uProjection");
        skinLocColor = glGetUniformLocation(skinnedProgram, "uColor");
        skinLocLightDir = glGetUniformLocation(skinnedProgram, "uLightDir");
        skinLocTex = glGetUniformLocation(skinnedProgram, "uTex");
        skinLocAlphaCutoff = glGetUniformLocation(skinnedProgram, "uAlphaCutoff");
        // Whole-array upload goes through the [0] element location.
        skinLocJointMatrices = glGetUniformLocation(skinnedProgram, "uJointMatrices[0]");

        shadowProgram = createProgram(SHADOW_VERTEX_SHADER, SHADOW_FRAGMENT_SHADER, "shadow-blob");
        shadowLocModel = glGetUniformLocation(shadowProgram, "uModel");
        shadowLocView = glGetUniformLocation(shadowProgram, "uView");
        shadowLocProjection = glGetUniformLocation(shadowProgram, "uProjection");
        shadowLocTex = glGetUniformLocation(shadowProgram, "uTex");
        shadowLocMaxAlpha = glGetUniformLocation(shadowProgram, "uMaxAlpha");

        defaultWhiteTexture = createWhiteTexture();
        shadowTexture = createShadowBlobTexture();

        glEnable(GL_DEPTH_TEST);
        // Enabled once here; non-zero factors are applied only around the
        // grid draw (see applyGridPolygonOffset) so the grid sits a hair
        // behind coplanar shadows/feet and does not z-fight them.
        glEnable(GL_POLYGON_OFFSET_FILL);
        glPolygonOffset(1f, 1f);

        // 60x60 ground quad at y=0; the grid pattern itself is procedural
        // in the fragment shader from world-space xz.
        float[] quadPos = {
                -30f, 0f, -30f,
                 30f, 0f, -30f,
                 30f, 0f,  30f,
                -30f, 0f,  30f,
        };
        float[] quadNorm = {
                0f, 1f, 0f,
                0f, 1f, 0f,
                0f, 1f, 0f,
                0f, 1f, 0f,
        };
        gridMesh = new Mesh(quadPos, quadNorm, new int[] {0, 1, 2, 0, 2, 3});

        // Unit contact-shadow quad in the XZ plane (x/z in [-0.5, 0.5],
        // y=0), centred on the origin so the caller's model matrix just
        // translates/scales it to a bot's feet. The radial texture is
        // rotationally symmetric, so UV orientation/winding is immaterial
        // (culling is disabled for the draw anyway).
        float[] shadowPos = {
                -0.5f, 0f, -0.5f,
                 0.5f, 0f, -0.5f,
                 0.5f, 0f,  0.5f,
                -0.5f, 0f,  0.5f,
        };
        float[] shadowUv = {
                0f, 0f,
                1f, 0f,
                1f, 1f,
                0f, 1f,
        };
        shadowMesh = new Mesh(shadowPos, quadNorm, shadowUv, new int[] {0, 1, 2, 0, 2, 3});
    }

    /** Deletes both shader programs and the ground quad. Safe to call when uninitialized. */
    public static void cleanup() {
        if (program != 0 || gridProgram != 0 || skinnedProgram != 0 || shadowProgram != 0) {
            disableMeshCulling();
            glDisable(GL_POLYGON_OFFSET_FILL);
            glPolygonOffset(0f, 0f);
        }
        if (gridMesh != null) {
            gridMesh.close();
            gridMesh = null;
        }
        if (shadowMesh != null) {
            shadowMesh.close();
            shadowMesh = null;
        }
        if (program != 0) {
            glDeleteProgram(program);
            program = 0;
        }
        if (gridProgram != 0) {
            glDeleteProgram(gridProgram);
            gridProgram = 0;
        }
        if (skinnedProgram != 0) {
            glDeleteProgram(skinnedProgram);
            skinnedProgram = 0;
        }
        if (shadowProgram != 0) {
            glDeleteProgram(shadowProgram);
            shadowProgram = 0;
        }
        if (defaultWhiteTexture != 0) {
            glDeleteTextures(defaultWhiteTexture);
            defaultWhiteTexture = 0;
        }
        if (shadowTexture != 0) {
            glDeleteTextures(shadowTexture);
            shadowTexture = 0;
        }
        activeTexture = 0;
        locModel = locView = locProjection = locColor = locLightDir = locTex = locAlphaCutoff = -1;
        gridLocModel = gridLocView = gridLocProjection = gridLocColor = -1;
        skinLocModel = skinLocView = skinLocProjection = skinLocColor = skinLocLightDir = skinLocTex = skinLocAlphaCutoff = -1;
        skinLocJointMatrices = -1;
        shadowLocModel = shadowLocView = shadowLocProjection = shadowLocTex = shadowLocMaxAlpha = -1;
    }

    // ------------------------------------------------------------------ textures

    /**
     * Selects the diffuse texture sampled by subsequent {@link #render} /
     * {@link #renderSkinned} draws (bound to texture unit 0 as {@code uTex}
     * at the start of each draw). Call on the GL thread before each draw
     * that needs a specific texture — selection is global state, not
     * per-mesh. {@code 0} restores the built-in 1x1 white texture, which is
     * also the initial state, so untextured callers need not call this.
     * The selected texture is not owned by the renderer; the caller must
     * keep it alive until it is deselected and delete it itself.
     *
     * @param glTexId a {@code GL_TEXTURE_2D} name, or 0 for the default white texture
     */
    public static void setActiveTexture(int glTexId) {
        if (glTexId < 0) {
            throw new IllegalArgumentException("glTexId must be >= 0, got " + glTexId);
        }
        activeTexture = glTexId;
    }

    /** Alias for {@link #setActiveTexture(int)}. */
    public static void bindTexture(int glTexId) {
        setActiveTexture(glTexId);
    }

    /** The selected texture id ({@code 0} = built-in white; see {@link #setActiveTexture(int)}). */
    public static int getActiveTexture() {
        return activeTexture;
    }

    /** The built-in 1x1 white texture created in {@link #init()} (0 after {@link #cleanup()}). */
    public static int getDefaultTexture() {
        return defaultWhiteTexture;
    }

    private static int createWhiteTexture() {
        int tex = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, tex);
        try {
            var px = BufferUtils.createByteBuffer(4);
            px.put((byte) 0xFF).put((byte) 0xFF).put((byte) 0xFF).put((byte) 0xFF).flip();
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, 1, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, px);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        } finally {
            glBindTexture(GL_TEXTURE_2D, 0);
        }
        return tex;
    }

    /**
     * Builds the 64x64 procedural contact-shadow texture: RGB is black
     * everywhere and alpha is a smoothstep radial falloff — 1.0 at the
     * centre, 0.0 at/beyond the inscribed circle — so edges blend
     * invisibly into the ground. Linear filtering, clamp-to-edge, no
     * mipmaps (the blob is a soft low-frequency gradient). The peak
     * on-screen alpha ({@link #SHADOW_MAX_ALPHA}, applied in the shader)
     * is deliberately modest so overlapping blobs stay subtle.
     */
    private static int createShadowBlobTexture() {
        int tex = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, tex);
        try {
            var px = BufferUtils.createByteBuffer(
                    SHADOW_TEXTURE_SIZE * SHADOW_TEXTURE_SIZE * 4);
            for (int y = 0; y < SHADOW_TEXTURE_SIZE; y++) {
                for (int x = 0; x < SHADOW_TEXTURE_SIZE; x++) {
                    float dx = ((x + 0.5f) / SHADOW_TEXTURE_SIZE) * 2f - 1f;
                    float dy = ((y + 0.5f) / SHADOW_TEXTURE_SIZE) * 2f - 1f;
                    float r = (float) Math.sqrt(dx * dx + dy * dy);
                    float falloff = r >= 1f ? 0f : 1f - r;
                    // Smoothstep: soft centre plateau, gentle edge fade.
                    float smooth = falloff * falloff * (3f - 2f * falloff);
                    px.put((byte) 0).put((byte) 0).put((byte) 0)
                            .put((byte) Math.round(smooth * 255f));
                }
            }
            px.flip();
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA,
                    SHADOW_TEXTURE_SIZE, SHADOW_TEXTURE_SIZE, 0,
                    GL_RGBA, GL_UNSIGNED_BYTE, px);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            // GL_CLAMP_TO_EDGE is a GL12 constant (not in GL11).
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        } finally {
            glBindTexture(GL_TEXTURE_2D, 0);
        }
        return tex;
    }

    /** Binds the selected (or default white) texture on unit 0 and points {@code texLoc} at it. */
    private static void bindActiveTexture(int texLoc) {
        int tex = activeTexture != 0 ? activeTexture : defaultWhiteTexture;
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, tex);
        if (texLoc >= 0) {
            glUniform1i(texLoc, 0);
        }
    }

    /**
     * Enables back-face culling for a mesh draw when
     * {@link #MESH_CULL_ENABLED} is set (glTF CCW front faces,
     * {@code GL_BACK} culled); otherwise explicitly disables it so a
     * previous draw's state cannot leak into this one.
     */
    private static void applyMeshCulling() {
        if (MESH_CULL_ENABLED) {
            glEnable(GL_CULL_FACE);
            glCullFace(GL_BACK);
            glFrontFace(GL_CCW);
        } else {
            glDisable(GL_CULL_FACE);
        }
    }

    /** Disables face culling (grid draws, after mesh draws, cleanup). */
    private static void disableMeshCulling() {
        glDisable(GL_CULL_FACE);
    }

    /**
     * Pushes the ground grid's depth away from the camera (factor/units
     * 1/1, positive = farther) so coplanar geometry at y=0 — contact
     * shadows and bot feet — wins the depth test instead of z-fighting /
     * flickering against the grid lines. {@code GL_POLYGON_OFFSET_FILL}
     * is enabled once in {@link #init()}; only the grid draw uses non-zero
     * factors (every other draw calls {@link #clearPolygonOffset()} first),
     * so mesh shading/depth is otherwise unaffected.
     */
    private static void applyGridPolygonOffset() {
        glPolygonOffset(1f, 1f);
    }

    /** Zeroes the polygon-offset factors (all non-grid draws). */
    private static void clearPolygonOffset() {
        glPolygonOffset(0f, 0f);
    }

    // ------------------------------------------------------------------ matrices

    /** Column-major 4x4 identity matrix. */
    public static float[] identityMatrix() {
        return new float[] {
                1f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0f,
                0f, 0f, 0f, 1f,
        };
    }

    /** Sets the view matrix used by subsequent draws (column-major float[16]). */
    public static void setViewMatrix(float[] columnMajor16) {
        viewMatrix = checkedMatrix(columnMajor16, "viewMatrix");
    }

    /** Sets the projection matrix used by subsequent draws (column-major float[16]). */
    public static void setProjectionMatrix(float[] columnMajor16) {
        projectionMatrix = checkedMatrix(columnMajor16, "projectionMatrix");
    }

    private static float[] checkedMatrix(float[] m, String name) {
        Objects.requireNonNull(m, name);
        if (m.length != 16) {
            throw new IllegalArgumentException(name + " must be float[16], got float[" + m.length + "]");
        }
        return m.clone();
    }

    private static void requireInit() {
        if (program == 0) {
            throw new IllegalStateException("Renderer.init() has not been called (or cleanup() ran)");
        }
    }

    // ------------------------------------------------------------------ drawing

    /**
     * Draws {@code mesh} with the given model matrix (column-major float[16]),
     * using the view/projection matrices from {@link #setViewMatrix} /
     * {@link #setProjectionMatrix} (identity until set) and a default light-grey tint.
     */
    public static void render(Mesh mesh, float[] modelMatrix) {
        render(mesh, modelMatrix, 0.75f, 0.75f, 0.78f);
    }

    /** As {@link #render(Mesh, float[])} but with an explicit RGB tint (0..1). */
    public static void render(Mesh mesh, float[] modelMatrix, float r, float g, float b) {
        Objects.requireNonNull(mesh, "mesh");
        requireInit();
        Objects.requireNonNull(modelMatrix, "modelMatrix");
        if (modelMatrix.length != 16) {
            throw new IllegalArgumentException(
                    "modelMatrix must be float[16], got float[" + modelMatrix.length + "]");
        }
        glEnable(GL_DEPTH_TEST);
        glDepthMask(true);
        glUseProgram(program);
        glUniformMatrix4fv(locModel, false, modelMatrix);
        glUniformMatrix4fv(locView, false, viewMatrix);
        glUniformMatrix4fv(locProjection, false, projectionMatrix);
        glUniform3f(locColor, r, g, b);
        glUniform3f(locLightDir, LIGHT_DIR[0], LIGHT_DIR[1], LIGHT_DIR[2]);
        bindActiveTexture(locTex);
        if (locAlphaCutoff >= 0) {
            glUniform1f(locAlphaCutoff, mesh.getAlphaCutoff());
        }
        clearPolygonOffset();
        if (mesh.isDoubleSided()) {
            disableMeshCulling();
        } else {
            applyMeshCulling();
        }
        try {
            mesh.draw();
        } finally {
            disableMeshCulling();
            glUseProgram(0);
        }
    }

    /** As {@link #renderSkinned(Mesh, Skeleton, float[], float[], float, float, float)} but with a default light-grey tint. */
    public static void renderSkinned(Mesh mesh, Skeleton skeleton, float[] jointMatrices, float[] modelMatrix) {
        renderSkinned(mesh, skeleton, jointMatrices, modelMatrix, 0.75f, 0.75f, 0.78f);
    }

    /**
     * Draws a skinned {@code mesh} posed by {@code jointMatrices}
     * (column-major, {@code jointCount * 16}, from
     * {@link Skeleton#computeJointMatrices(float[])}) under
     * {@code modelMatrix} (column-major float[16]), with view/projection from
     * {@link #setViewMatrix} / {@link #setProjectionMatrix} and an explicit
     * RGB tint (0..1). {@code skeleton} is used to validate the joint count.
     *
     * <p>The shader array holds at most {@link #MAX_JOINTS} (64) joints:
     * fewer joints are padded with identity matrices, more than 64 throws
     * {@link IllegalArgumentException}. {@code mesh} must be skinned
     * ({@link Mesh#isSkinned()}); a static mesh throws
     * {@link IllegalStateException} here (draw it with {@link #render}
     * instead). At bind pose the joint matrices are ≈ identity, so this
     * draws the same picture as the static path.
     */
    public static void renderSkinned(Mesh mesh, Skeleton skeleton, float[] jointMatrices,
                                     float[] modelMatrix, float r, float g, float b) {
        Objects.requireNonNull(mesh, "mesh");
        Objects.requireNonNull(skeleton, "skeleton");
        Objects.requireNonNull(jointMatrices, "jointMatrices");
        requireInit();
        if (skinnedProgram == 0) {
            throw new IllegalStateException("skinned shader program missing; was init() called?");
        }
        if (!mesh.skinned) {
            throw new IllegalStateException("mesh is not skinned (no JOINTS_0/WEIGHTS_0 attributes); "
                    + "draw it with Renderer.render(...) or load it via GlbLoader.loadSkinnedModel(...)");
        }
        Objects.requireNonNull(modelMatrix, "modelMatrix");
        if (modelMatrix.length != 16) {
            throw new IllegalArgumentException(
                    "modelMatrix must be float[16], got float[" + modelMatrix.length + "]");
        }
        int jointCount = skeleton.jointCount();
        if (jointMatrices.length < jointCount * 16) {
            throw new IllegalArgumentException("jointMatrices must hold at least jointCount*16 = "
                    + jointCount * 16 + " floats (skeleton has " + jointCount + " joints), got "
                    + jointMatrices.length);
        }
        if (jointCount > MAX_JOINTS) {
            throw new IllegalArgumentException("skeleton has " + jointCount + " joints, exceeding the "
                    + MAX_JOINTS + "-joint skinned shader cap (uJointMatrices[" + MAX_JOINTS + "])");
        }
        // Pad the tail with identity so unused shader slots are well-defined.
        for (int j = 0; j < MAX_JOINTS; j++) {
            int off = j * 16;
            for (int k = 0; k < 16; k++) {
                skinUpload[off + k] = 0f;
            }
            skinUpload[off + 0] = 1f;
            skinUpload[off + 5] = 1f;
            skinUpload[off + 10] = 1f;
            skinUpload[off + 15] = 1f;
        }
        System.arraycopy(jointMatrices, 0, skinUpload, 0, jointCount * 16);

        glEnable(GL_DEPTH_TEST);
        glDepthMask(true);
        glUseProgram(skinnedProgram);
        glUniformMatrix4fv(skinLocModel, false, modelMatrix);
        glUniformMatrix4fv(skinLocView, false, viewMatrix);
        glUniformMatrix4fv(skinLocProjection, false, projectionMatrix);
        glUniform3f(skinLocColor, r, g, b);
        glUniform3f(skinLocLightDir, LIGHT_DIR[0], LIGHT_DIR[1], LIGHT_DIR[2]);
        bindActiveTexture(skinLocTex);
        // LWJGL 3.3.3 GL20 has no count overload; array elements occupy
        // consecutive locations starting at the "[0]" location. The buffer
        // MUST be direct (a heap FloatBuffer has no native address).
        java.nio.FloatBuffer jointBuf =
                org.lwjgl.system.MemoryUtil.memAllocFloat(skinUpload.length);
        try {
            jointBuf.put(skinUpload);
            jointBuf.flip();
            for (int j = 0; j < jointCount; j++) {
                jointBuf.position(j * 16);
                glUniformMatrix4fv(skinLocJointMatrices + j, false, jointBuf);
            }
        } finally {
            org.lwjgl.system.MemoryUtil.memFree(jointBuf);
        }
        if (skinLocAlphaCutoff >= 0) {
            glUniform1f(skinLocAlphaCutoff, mesh.getAlphaCutoff());
        }
        clearPolygonOffset();
        if (mesh.isDoubleSided()) {
            disableMeshCulling();
        } else {
            applyMeshCulling();
        }
        try {
            mesh.draw();
        } finally {
            disableMeshCulling();
            glUseProgram(0);
        }
    }

    /** Draws the ground grid quad with an identity model matrix. */
    public static void renderGroundGrid() {
        renderGroundGrid(identityMatrix());
    }

    /** Draws the ground grid quad (y=0, 60x60) transformed by {@code modelMatrix}. */
    public static void renderGroundGrid(float[] modelMatrix) {
        requireInit();
        Objects.requireNonNull(modelMatrix, "modelMatrix");
        if (modelMatrix.length != 16) {
            throw new IllegalArgumentException(
                    "modelMatrix must be float[16], got float[" + modelMatrix.length + "]");
        }
        if (gridMesh == null) {
            throw new IllegalStateException("ground grid mesh missing; was init() called?");
        }
        glEnable(GL_DEPTH_TEST);
        glDepthMask(true);
        glUseProgram(gridProgram);
        glUniformMatrix4fv(gridLocModel, false, modelMatrix);
        glUniformMatrix4fv(gridLocView, false, viewMatrix);
        glUniformMatrix4fv(gridLocProjection, false, projectionMatrix);
        glUniform3f(gridLocColor, 0.45f, 0.5f, 0.55f);
        // Grid quad must never be culled, whatever mesh draws left behind.
        disableMeshCulling();
        // Push the grid a hair behind coplanar shadows/feet (see init).
        applyGridPolygonOffset();
        gridMesh.draw();
        glUseProgram(0);
    }

    /**
     * Draws a soft contact-shadow blob under a bot, grounding it visually
     * instead of leaving the feet floating/on the grid line.
     *
     * <p>Geometry: the unit quad built in {@link #init()} — XZ plane,
     * x/z in [-0.5, 0.5], y=0, centred on the origin — textured with a
     * procedural 64x64 radial gradient (alpha 1 at the centre fading to
     * 0 at the edge). The fragment shader multiplies by
     * {@link #SHADOW_MAX_ALPHA} (0.35), so peak darkness is ~35% black.
     *
     * <p>Call on the GL thread, after {@link #renderGroundGrid(float[])}
     * and before the bot's {@link #render}/{@link #renderSkinned} draw
     * (once per bot). The caller owns {@code modelMatrix} (column-major
     * float[16], using the view/projection from {@link #setViewMatrix} /
     * {@link #setProjectionMatrix}): build it as
     * <em>translate(botX, groundY + ~0.02, botZ) &middot; scale(size, 1, size)</em>
     * with {@code size} ≈ 1.0–1.4 (the quad is 1&times;1 before scaling;
     * rotation is unnecessary — the blob is radially symmetric). Keep the
     * y at ground level (not a sinking corpse's depressed feetY) so the
     * blob stays on the grid; the polygon offset applied to the grid in
     * {@link #renderGroundGrid} prevents z-fighting even at y≈ground.
     *
     * <p>GL state for the draw: {@code GL_BLEND} on
     * ({@code GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA}), depth test on,
     * depth <em>write</em> off, face culling off, polygon offset zeroed.
     * All of it — plus the bound texture on unit 0 (the caller's
     * {@link #setActiveTexture} selection, or the default white texture)
     * and the current program — is restored in a {@code finally} block,
     * so this call never disturbs subsequent mesh/bot/fist draws or the
     * culling/double-sided logic of {@link #render}/{@link #renderSkinned}.
     */
    public static void renderShadowBlob(float[] modelMatrix) {
        Objects.requireNonNull(modelMatrix, "modelMatrix");
        if (modelMatrix.length != 16) {
            throw new IllegalArgumentException(
                    "modelMatrix must be float[16], got float[" + modelMatrix.length + "]");
        }
        requireInit();
        if (shadowProgram == 0 || shadowMesh == null || shadowTexture == 0) {
            throw new IllegalStateException("shadow blob missing; was init() called?");
        }
        // Snapshot the state this draw overrides, restore it verbatim below.
        boolean wasBlend = glIsEnabled(GL_BLEND);
        boolean wasDepthTest = glIsEnabled(GL_DEPTH_TEST);
        boolean wasCullFace = glIsEnabled(GL_CULL_FACE);
        boolean wasDepthWrite = glGetBoolean(GL_DEPTH_WRITEMASK);
        try {
            glUseProgram(shadowProgram);
            glUniformMatrix4fv(shadowLocModel, false, modelMatrix);
            glUniformMatrix4fv(shadowLocView, false, viewMatrix);
            glUniformMatrix4fv(shadowLocProjection, false, projectionMatrix);
            if (shadowLocMaxAlpha >= 0) {
                glUniform1f(shadowLocMaxAlpha, SHADOW_MAX_ALPHA);
            }
            // The blob texture lives only for this draw; activeTexture is
            // untouched and re-bound in the finally block.
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, shadowTexture);
            if (shadowLocTex >= 0) {
                glUniform1i(shadowLocTex, 0);
            }
            glEnable(GL_BLEND);
            glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
            glEnable(GL_DEPTH_TEST);
            glDepthMask(false);
            disableMeshCulling();
            clearPolygonOffset();
            shadowMesh.draw();
        } finally {
            glDepthMask(wasDepthWrite);
            if (wasDepthTest) {
                glEnable(GL_DEPTH_TEST);
            } else {
                glDisable(GL_DEPTH_TEST);
            }
            if (wasBlend) {
                glEnable(GL_BLEND);
            } else {
                glDisable(GL_BLEND);
            }
            if (wasCullFace) {
                glEnable(GL_CULL_FACE);
            } else {
                glDisable(GL_CULL_FACE);
            }
            int tex = activeTexture != 0 ? activeTexture : defaultWhiteTexture;
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, tex);
            glUseProgram(0);
        }
    }

    // ------------------------------------------------------------------ shader helpers

    private static int createProgram(String vertexSrc, String fragmentSrc, String label) {
        int vs = compileShader(GL_VERTEX_SHADER, vertexSrc, label + " vertex");
        int fs = compileShader(GL_FRAGMENT_SHADER, fragmentSrc, label + " fragment");
        int prog = glCreateProgram();
        glAttachShader(prog, vs);
        glAttachShader(prog, fs);
        glLinkProgram(prog);
        glDetachShader(prog, vs);
        glDetachShader(prog, fs);
        glDeleteShader(vs);
        glDeleteShader(fs);
        if (glGetProgrami(prog, GL_LINK_STATUS) != GL_TRUE) {
            String log = glGetProgramInfoLog(prog);
            glDeleteProgram(prog);
            throw new IllegalStateException(label + " shader link failed:\n" + log);
        }
        return prog;
    }

    private static int compileShader(int type, String src, String label) {
        int shader = glCreateShader(type);
        glShaderSource(shader, src);
        glCompileShader(shader);
        if (glGetShaderi(shader, GL_COMPILE_STATUS) != GL_TRUE) {
            String log = glGetShaderInfoLog(shader);
            glDeleteShader(shader);
            throw new IllegalStateException(label + " shader compile failed:\n" + log);
        }
        return shader;
    }
}
