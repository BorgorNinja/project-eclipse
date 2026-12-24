package eclipse;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.lwjgl.stb.STBImage;
import org.lwjgl.stb.STBImageWrite;
import org.lwjgl.stb.STBIWriteCallback;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/**
 * Minimal binary-GLB loader for static meshes (v1).
 *
 * <p>Parses the {@code glTF} header and the JSON/BIN chunks with plain
 * string/regex operations — deliberately no external JSON dependency.
 * Only what a static prop needs is extracted:
 * {@code meshes[].primitives[]} (POSITION, optional NORMAL, indices),
 * {@code accessors} and {@code bufferViews} from the single embedded
 * BIN buffer. Multiple meshes/primitives are merged into one
 * {@link Renderer.Mesh}: positions concatenated, indices offset by the
 * running vertex base.
 *
 * <p>Static path: {@link #loadOperatorMesh(String)} (unchanged v1 behavior)
 * ignores skins and uses vertices exactly as stored in the POSITION
 * accessors — i.e. the bind pose, which for the placeholder is already
 * world/bind space. Node/scene transforms are not applied on that path.
 *
 * <p>Skinned path: {@link #loadSkinnedModel(String)} additionally parses
 * {@code nodes[]} (TRS or {@code matrix}, {@code children} parent links),
 * {@code skins[]} ({@code joints}, {@code inverseBindMatrices}) and, per
 * primitive, the {@code JOINTS_0} (ubyte/ushort) and {@code WEIGHTS_0}
 * (float or normalized integer) attributes, building a {@link Skeleton}
 * bind template and a skinned {@link Renderer.Mesh}. Weights are normalized
 * to sum to 1 per vertex at load. Primitives of meshes referenced by a
 * skinned node without JOINTS_0/WEIGHTS_0 are an error. Gear filter: when
 * the skinned path is requested and the file contains at least one skinned
 * triangle primitive (skinned mesh + JOINTS_0/WEIGHTS_0), primitives of
 * unskinned meshes are skipped entirely (previously they were merged at
 * joint 0 / weight 1, which smeared accessory/gear geometry onto the body);
 * the skipped count is logged once to {@code System.err} per load. Only
 * when no skinned primitive exists at all do unskinned primitives keep the
 * (joint 0, weight 1) fallback below — which is then discarded because the
 * result is a static mesh — keeping the merge well-defined on that path.
 * If merged primitives ever reference two different skins that is an error
 * (single-skeleton merge), as is a skinned primitive missing either skin
 * attribute. A model with no skin at all yields a static mesh and a
 * {@code null} skeleton.
 *
 * <p>UVs: per primitive, {@code TEXCOORD_0} (VEC2 float) is read and passed
 * to the {@link Renderer.Mesh} UV overloads, merged exactly like positions;
 * a primitive without {@code TEXCOORD_0} gets all-zero UVs. The embedded
 * base-color image (first material with a
 * {@code pbrMetallicRoughness.baseColorTexture} whose image has a
 * {@code bufferView}) is extracted and then — on the skinned path only,
 * where the gear filter has kept exactly the skinned primitives —
 * coverage-dilated before being exposed as
 * {@link SkinnedModel#baseColorPng()} ({@code null} when absent/external):
 * the merged mesh's {@code TEXCOORD_0} triangles are rasterized into a
 * coverage mask at decoded-texture resolution (1024x1024 for the shipped
 * KayKit atlases; texel-center barycentric coverage, UVs clamped to
 * {@code [0,1]}) and every uncovered texel's RGB is filled from the
 * nearest covered texel by multi-source BFS, so deeper mip levels blend
 * island-edge colors instead of atlas padding/gaps (this is what makes
 * raising the caller's {@code GL_TEXTURE_MAX_LEVEL} safe). Alpha is
 * copied from the decoded image unchanged. The dilated pixels are
 * re-encoded to PNG in memory and those bytes are returned; on
 * <em>any</em> failure (decode/encode error, missing STB natives, no
 * covered texel, oversized texture) the raw embedded bytes are returned
 * verbatim instead. See {@code coverageDilatedBaseColorPng} for the full
 * algorithm, including why the LWJGL 3.3.3 PNG-write binding used is
 * {@code stbi_write_png_to_func} rather than {@code stbi_write_png_to_mem}.
 *
 * <p>Materials: {@code materials[]} is parsed for {@code doubleSided}
 * (default {@code false}), {@code alphaMode} ({@code OPAQUE} default) and
 * {@code alphaCutoff} (authored value when present; {@code 0.5f} — the
 * glTF spec default — when {@code alphaMode} is {@code MASK} and the field
 * is absent; {@code -1f} otherwise). Because all primitives merge into a
 * single {@link Renderer.Mesh} with a single pair of flags, when
 * primitives reference different materials the merged mesh uses the
 * <em>first skinned primitive's</em> material (on the static path, the
 * first included primitive's); later differing materials do not change
 * the merged flags. The chosen values are applied via
 * {@code Mesh.setDoubleSided(...)} / {@code Mesh.setAlphaCutoff(...)} on
 * both the skinned and the static mesh, and are also exposed on the
 * skinned result as {@link SkinnedModel#doubleSided()} /
 * {@link SkinnedModel#alphaCutoff()}.
 *
 * <p>Per-primitive cleanup (before merge, on both the skinned and the
 * static path): vertices whose full attribute tuple — position, normal
 * (when the primitive has one), UV, and (skinned path only, after weight
 * normalization) joints+weights — is bit-identical
 * ({@link Float#floatToRawIntBits}, so {@code -0.0} differs from
 * {@code 0.0}) are welded to their first occurrence and indices remapped;
 * triangles that then repeat an index or have exactly zero-area cross
 * product are dropped. This is exact-duplicate-only: vertices split by a
 * UV/normal seam or differing skin weights are never merged, and nothing
 * is merged across primitives, so a mesh with no exact duplicates (e.g.
 * the static placeholder, and the KayKit Knight) is unchanged apart from
 * any degenerate triangles removed. When a primitive has no NORMAL
 * accessor the tuple omits normals and {@code null} normals are still
 * passed on, preserving {@code Renderer.Mesh}'s {@code computeNormals}
 * on the welded positions/indices (the one visible effect there: exact
 * duplicates now share one computed normal instead of one per copy).
 *
 * <p>Seam weight diffusion (skinned path only, after the per-primitive
 * merge and weight normalization, before {@link Renderer.Mesh}
 * construction — see {@code diffuseSeamWeights}): primitive borders are
 * never welded across, so border vertices of neighbouring primitives can
 * sit only millimetres apart while carrying disjoint joint weights; posed,
 * the two sides then shear apart at the seam. To soften that, each merged
 * vertex blends toward its nearest vertex from a <em>different</em>
 * primitive within 0.04&nbsp;m (spatial hash grid, same cell size), by
 * {@code a = 0.5 * smoothstep(1 - dist/0.04)} — at most half the other
 * vertex's weights, fading to zero at the 0.04&nbsp;m rim. The blended
 * vec4 is the union of both joint sets, pruned to the top 4 influences and
 * renormalized to sum 1, so it stays bind-safe: at bind pose every joint
 * matrix is the identity, hence any weights summing to 1 reproduce the
 * authored positions exactly, while posed the seam discontinuity shrinks
 * instead of tearing. The static path does not call this (it has no
 * skinning weights to diffuse).
 *
 * <p>Still ignored: morph targets, materials/textures beyond the
 * {@code doubleSided}/{@code alphaCutoff} propagation and that
 * coverage-dilated base-color extraction (no GPU texture is bound here;
 * flat Lambert tint in {@link Renderer} until the caller uploads/decodes
 * the bytes),
 * animations (sampled elsewhere onto {@link Skeleton}), external
 * {@code .bin} buffers and sparse accessors, normalized-integer
 * positions/normals/UVs, and non-triangle primitives (skipped; error if
 * nothing triangle remains).
 *
 * <p>{@link #loadOperatorMesh(String)} accepts either a {@code .glb} file
 * path (e.g. {@code ../assets/operators/placeholder/placeholder.glb} when the
 * working directory is {@code native/}), an operator directory (uses
 * {@code operator.json}'s {@code files.model} if present, else the first
 * {@code *.glb} in it), or an {@code operator.json} file.
 *
 * <p>The returned mesh creates GL objects, so this must be called on the GL
 * thread with a current context (after window creation; {@code Renderer.init()}
 * ordering relative to loading does not matter).
 */
public final class GlbLoader {

    private GlbLoader() {
    }

    private static final int GLTF_MAGIC = 0x46546C67; // "glTF" little-endian
    private static final int CHUNK_JSON = 0x4E4F534A; // "JSON"
    private static final int CHUNK_BIN = 0x004E4942;  // "BIN\0"

    private static final Pattern INT_FIELD = Pattern.compile("\"%s\"\\s*:\\s*(-?\\d+)");
    private static final Pattern INDEX_FIELD = Pattern.compile("\"indices\"\\s*:\\s*(\\d+)");

    // Coverage-dilation canvas bound (texels): 2048x2048. Larger decoded
    // atlases fall back to the raw PNG — see coverageDilatedBaseColorPng.
    private static final int MAX_COVERAGE_TEXELS = 1 << 22;
    // Texel-center barycentric edge tolerance for coverage rasterization:
    // centers within this (dimensionless) distance outside an edge still
    // count as covered, so adjacent triangles sharing an edge leave no
    // crack between them.
    private static final double COVERAGE_EDGE_EPSILON = -1e-4;

    // Seam weight diffusion (see diffuseSeamWeights): spatial-hash cell
    // size and cross-primitive neighbour search radius, in metres. The
    // shipped human models are ~1.8 m tall with primitive-border vertices
    // a few millimetres to ~3 cm apart, so 0.04 m catches seam neighbours
    // without reaching across a limb/body part.
    private static final float SEAM_DIFFUSION_RADIUS = 0.04f;

    // ------------------------------------------------------------------ public API

    /**
     * Loads the first/static operator mesh at {@code path} (file, operator
     * directory, or operator.json — see class docs) as a single merged
     * {@link Renderer.Mesh} (exposes {@code indexCount} and {@code draw()}).
     */
    public static Renderer.Mesh loadOperatorMesh(String path) throws IOException {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("path must not be null/blank");
        }
        Path glb = resolveGlb(Paths.get(path));
        byte[] bytes = Files.readAllBytes(glb);
        return parseGlb(bytes, glb.toString(), false).mesh();
    }

    /**
     * A loaded model: a (possibly skinned) {@link Renderer.Mesh} plus its
     * {@link Skeleton} bind template, or {@code null} skeleton when the GLB
     * has no skin. Call {@link Skeleton#instantiate()} on the skeleton for
     * one poseable instance per bot.
     *
     * @param baseColorPng base-color PNG bytes extracted from the first
     *                     material's {@code baseColorTexture} image
     *                     {@code bufferView}, or {@code null} when the file
     *                     has no embedded base-color texture. On the skinned
     *                     path these are <em>not</em> the raw embedded bytes:
     *                     RGB outside the kept primitives' UV coverage is
     *                     dilated from the nearest covered texel and the
     *                     result re-encoded to PNG (raw bytes are returned
     *                     instead on any dilation failure — see class docs).
     *                     Callers decode/upload them (e.g. via STBImage).
     *                     Note: as a record component holding an array,
     *                     {@code equals}/{@code hashCode} use array identity.
     * @param doubleSided {@code doubleSided} of the first skinned
     *                    primitive's material (first included primitive on
     *                    the static/no-skin path), or {@code false} when
     *                    that primitive has no material / the material
     *                    omits the field. Mirrors the merged mesh's
     *                    {@code Mesh.isDoubleSided()}.
     * @param alphaCutoff {@code alphaCutoff} of that same material:
     *                    the authored value when present, {@code 0.5f}
     *                    (glTF spec default) for {@code MASK} material
     *                    without the field, otherwise {@code -1f}
     *                    (no cutoff / opaque). Mirrors the merged mesh's
     *                    alpha cutoff.
     */
    public record SkinnedModel(Renderer.Mesh mesh, Skeleton skeleton, byte[] baseColorPng,
                               boolean doubleSided, float alphaCutoff) {

        /** Convenience constructor for callers/tests that have no texture bytes. */
        public SkinnedModel(Renderer.Mesh mesh, Skeleton skeleton) {
            this(mesh, skeleton, null, false, -1f);
        }

        /** Convenience constructor preserving the pre-material-fields shape; material flags default to {@code false}/{@code -1f}. */
        public SkinnedModel(Renderer.Mesh mesh, Skeleton skeleton, byte[] baseColorPng) {
            this(mesh, skeleton, baseColorPng, false, -1f);
        }

        /** True when {@link #baseColorPng()} holds embedded image bytes. */
        public boolean hasBaseColorPng() {
            return baseColorPng != null && baseColorPng.length > 0;
        }
    }

    /**
     * Convenience static accessor for {@link SkinnedModel#baseColorPng()}
     * (null-safe): returns the model's base-color PNG bytes
     * (coverage-dilated on the skinned path — see class docs — raw embedded
     * bytes when dilation was not applicable or failed), or {@code null}
     * for a {@code null} model / no embedded texture.
     */
    public static byte[] baseColorPngOf(SkinnedModel model) {
        return model == null ? null : model.baseColorPng();
    }

    /**
     * Convenience static accessor for {@link SkinnedModel#doubleSided()}
     * (null-safe): returns the model's double-sided flag, or {@code false}
     * for a {@code null} model.
     */
    public static boolean doubleSidedOf(SkinnedModel model) {
        return model != null && model.doubleSided();
    }

    /**
     * Convenience static accessor for {@link SkinnedModel#alphaCutoff()}
     * (null-safe): returns the model's alpha cutoff, or {@code -1f}
     * (no cutoff) for a {@code null} model.
     */
    public static float alphaCutoffOf(SkinnedModel model) {
        return model == null ? -1f : model.alphaCutoff();
    }

    /**
     * Loads the operator at {@code path} (file, operator directory, or
     * operator.json — same resolution as {@link #loadOperatorMesh}) including
     * skinning: node hierarchy, skin joints/inverse-bind matrices and
     * JOINTS_0/WEIGHTS_0 attributes, merged into one skinned mesh with one
     * skeleton (see class docs for the single-skin restriction, the
     * unskinned-gear filter, and the {@code null}-skeleton static fallback).
     * The returned model's {@code baseColorPng()} holds the coverage-dilated
     * re-encoded base-color PNG (raw embedded bytes on any dilation
     * failure — see class docs), or {@code null} when absent.
     * Its {@code doubleSided()}/{@code alphaCutoff()} hold the first
     * skinned primitive's material flags (see class docs), also applied
     * to the merged mesh itself.
     */
    public static SkinnedModel loadSkinnedModel(String path) throws IOException {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("path must not be null/blank");
        }
        Path glb = resolveGlb(Paths.get(path));
        byte[] bytes = Files.readAllBytes(glb);
        ParsedGlb parsed = parseGlb(bytes, glb.toString(), true);
        return new SkinnedModel(parsed.mesh(), parsed.skeleton(), parsed.baseColorPng(),
                parsed.doubleSided(), parsed.alphaCutoff());
    }

    // ------------------------------------------------------------------ path resolution

    private static Path resolveGlb(Path p) throws IOException {
        if (Files.isDirectory(p)) {
            return resolveInOperatorDir(p);
        }
        if (Files.isRegularFile(p)) {
            String name = p.getFileName().toString().toLowerCase();
            if (name.endsWith(".glb")) {
                return p;
            }
            if (name.endsWith(".json")) {
                String model = modelFromOperatorJson(p);
                if (model != null) {
                    Path candidate = p.getParent() == null ? Paths.get(model) : p.getParent().resolve(model);
                    if (Files.isRegularFile(candidate)) {
                        return candidate;
                    }
                }
                if (p.getParent() != null) {
                    return firstGlbIn(p.getParent());
                }
            }
            throw new IllegalArgumentException("expected a .glb file (or operator dir/json), got: " + p);
        }
        throw new NoSuchFileException(p.toString());
    }

    private static Path resolveInOperatorDir(Path dir) throws IOException {
        Path operatorJson = dir.resolve("operator.json");
        if (Files.isRegularFile(operatorJson)) {
            String model = modelFromOperatorJson(operatorJson);
            if (model != null) {
                Path candidate = dir.resolve(model);
                if (Files.isRegularFile(candidate)) {
                    return candidate;
                }
            }
        }
        return firstGlbIn(dir);
    }

    private static Path firstGlbIn(Path dir) throws IOException {
        List<Path> glbs = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path entry : stream) {
                if (Files.isRegularFile(entry)
                        && entry.getFileName().toString().toLowerCase().endsWith(".glb")) {
                    glbs.add(entry);
                }
            }
        }
        if (glbs.isEmpty()) {
            throw new FileNotFoundException("no .glb file found in operator directory " + dir);
        }
        glbs.sort(Comparator.comparing(q -> q.getFileName().toString()));
        return glbs.get(0);
    }

    /** Extracts {@code "files":{"model":"..."}} (or a bare {@code "model":"..."}) from operator.json. */
    private static String modelFromOperatorJson(Path jsonPath) throws IOException {
        String json = Files.readString(jsonPath, StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("\"model\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    // ------------------------------------------------------------------ GLB parsing

    /** Mesh + skeleton template (skeleton null on the static path / no skin) + base-color PNG bytes (coverage-dilated re-encode on the skinned path, raw embedded bytes on fallback; null on static path / when absent) + merged material flags from the first skinned (or first included static) primitive. */
    private record ParsedGlb(Renderer.Mesh mesh, Skeleton skeleton, byte[] baseColorPng,
                             boolean doubleSided, float alphaCutoff) {
    }

    /** Material flags propagated to the merged mesh; {@link #DEFAULT} = single-sided, no alpha cutoff. */
    private record MaterialProps(boolean doubleSided, float alphaCutoff) {
        static final MaterialProps DEFAULT = new MaterialProps(false, -1f);
    }

    /** One glTF node; translation/rotation/scale carry defaults when absent. */
    private record NodeInfo(String name, boolean named, float[] translation, float[] rotation,
                            float[] scale, float[] matrix, int mesh, int skin, int[] children) {
    }

    /** One glTF skin; inverseBindAccessor is -1 when omitted (identity matrices). */
    private record SkinInfo(int inverseBindAccessor, int[] joints, int skeletonNode) {
    }

    private static ParsedGlb parseGlb(byte[] bytes, String sourceName, boolean wantSkin) {
        if (bytes.length < 12) {
            throw new IllegalArgumentException(sourceName + ": file too small for a GLB header");
        }
        ByteBuffer header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int magic = header.getInt(0);
        if (magic != GLTF_MAGIC) {
            throw new IllegalArgumentException(sourceName + ": bad GLB magic (expected 'glTF')");
        }
        int version = header.getInt(4);
        if (version != 2) {
            throw new IllegalArgumentException(sourceName + ": unsupported GLB version " + version + " (expected 2)");
        }
        int declaredLength = header.getInt(8);
        if (declaredLength != bytes.length) {
            throw new IllegalArgumentException(sourceName + ": header length " + declaredLength
                    + " != file length " + bytes.length + " (truncated/corrupt?)");
        }

        String json = null;
        byte[] bin = null;
        int offset = 12;
        while (offset + 8 <= bytes.length) {
            int chunkLength = header.getInt(offset);
            int chunkType = header.getInt(offset + 4);
            int dataStart = offset + 8;
            if (chunkLength < 0 || dataStart + chunkLength > bytes.length) {
                throw new IllegalArgumentException(sourceName + ": chunk at " + offset
                        + " length " + chunkLength + " overruns file");
            }
            if (chunkType == CHUNK_JSON) {
                // JSON chunk is space-padded to 4 bytes; trim() strips spaces and NUL padding.
                json = new String(bytes, dataStart, chunkLength, StandardCharsets.UTF_8).trim();
            } else if (chunkType == CHUNK_BIN) {
                bin = new byte[chunkLength];
                System.arraycopy(bytes, dataStart, bin, 0, chunkLength);
            }
            // Unknown chunks are skipped per spec.
            offset = dataStart + chunkLength;
        }
        if (json == null) {
            throw new IllegalArgumentException(sourceName + ": no JSON chunk");
        }
        if (bin == null) {
            throw new IllegalArgumentException(sourceName + ": no BIN chunk (only embedded-buffer GLBs are supported)");
        }

        List<AccessorInfo> accessors = parseAccessors(json, sourceName);
        List<BufferViewInfo> bufferViews = parseBufferViews(json, sourceName);
        // Material flags for both paths (static included): indexed by the
        // primitive "material" field; empty when the file has no materials[].
        List<MaterialProps> materials = parseMaterials(json, sourceName);
        ByteBuffer binBuf = ByteBuffer.wrap(bin).order(ByteOrder.LITTLE_ENDIAN);

        // Skinned path only: node hierarchy + skins. Static load ignores them.
        List<NodeInfo> nodes = List.of();
        List<SkinInfo> skins = List.of();
        Map<Integer, Integer> meshToSkin = Map.of();
        if (wantSkin) {
            nodes = parseNodes(json, sourceName);
            skins = parseSkins(json, sourceName);
            if (!skins.isEmpty()) {
                Map<Integer, Integer> map = new HashMap<>();
                for (NodeInfo node : nodes) {
                    if (node.mesh() >= 0 && node.skin() >= 0) {
                        if (node.skin() >= skins.size()) {
                            throw new IllegalArgumentException(sourceName + ": node references skin "
                                    + node.skin() + " but only " + skins.size() + " skin(s) defined");
                        }
                        map.putIfAbsent(node.mesh(), node.skin());
                    }
                }
                meshToSkin = map;
            }
        }

        String meshesJson = extractTopArray(json, "meshes");
        if (meshesJson == null || meshesJson.isBlank()) {
            throw new IllegalArgumentException(sourceName + ": no \"meshes\" array in glTF JSON");
        }

        List<float[]> positionChunks = new ArrayList<>();
        List<float[]> normalChunks = new ArrayList<>();
        List<float[]> uvChunks = new ArrayList<>();
        List<float[]> jointChunks = new ArrayList<>();
        List<float[]> weightChunks = new ArrayList<>();
        List<int[]> indexChunks = new ArrayList<>();
        // Merged-array vertex start of each included (welded) primitive, in
        // merge order; turned into primVertStarts (with a trailing total)
        // for diffuseSeamWeights on the skinned path.
        List<Integer> primVertStartList = new ArrayList<>();
        boolean allNormals = true;
        int vertexBase = 0;
        int skippedPrimitives = 0;
        int skippedUnskinnedPrimitives = 0;
        // Gear filter pre-scan: only if a skinned primitive exists somewhere
        // in the file do we drop unskinned primitives (see class docs).
        boolean hasSkinnedPrimitive = wantSkin && !meshToSkin.isEmpty()
                && hasSkinnedTrianglePrimitive(meshesJson, meshToSkin);
        int activeSkin = -1;
        // Merged-mesh material: latched from the first skinned primitive
        // (first included primitive when static / no skinned primitive);
        // null until that primitive is seen. Later differing materials
        // are validated but do not override it (single merged mesh).
        MaterialProps mergedMaterial = null;
        int meshIndex = -1;

        for (String meshObj : splitObjects(meshesJson)) {
            meshIndex++;
            String primsJson = extractArray(meshObj, "primitives");
            if (primsJson == null) {
                continue;
            }
            for (String primObj : splitObjects(primsJson)) {
                int mode = intField(primObj, "mode", 4); // 4 = TRIANGLES (glTF default)
                if (mode != 4) {
                    skippedPrimitives++;
                    continue;
                }
                int primSkinIdx = wantSkin ? meshToSkin.getOrDefault(meshIndex, -1) : -1;
                if (wantSkin && hasSkinnedPrimitive && primSkinIdx < 0) {
                    // Gear filter: unskinned accessory/gear geometry must not
                    // be smeared onto joint 0 — drop it entirely (static
                    // loadOperatorMesh path never reaches here: wantSkin=false).
                    skippedUnskinnedPrimitives++;
                    continue;
                }
                // Resolve (and range-validate) this primitive's material.
                // Only the first skinned primitive's material latches into
                // mergedMaterial (first included primitive on the static /
                // no-skinned-primitive path); differing later materials
                // are ignored for the single merged mesh — see class docs.
                MaterialProps primMaterial = materialPropsFor(
                        intField(primObj, "material", -1), materials, sourceName, meshIndex);
                boolean captureMaterial = wantSkin
                        ? (primSkinIdx >= 0 || !hasSkinnedPrimitive)
                        : true;
                if (captureMaterial && mergedMaterial == null) {
                    mergedMaterial = primMaterial;
                }
                String attributes = extractObjectField(primObj, "attributes");
                if (attributes == null) {
                    throw new IllegalArgumentException(sourceName + ": primitive without attributes object");
                }
                int positionAccessor = intField(attributes, "POSITION", -1);
                if (positionAccessor < 0) {
                    throw new IllegalArgumentException(sourceName + ": primitive without POSITION attribute");
                }
                int normalAccessor = intField(attributes, "NORMAL", -1);
                int uvAccessor = intField(attributes, "TEXCOORD_0", -1);
                int indicesAccessor = indicesField(primObj, attributes);

                float[] positions = readVec3Accessor(positionAccessor, accessors, bufferViews, binBuf, sourceName);
                float[] normals = normalAccessor >= 0
                        ? readVec3Accessor(normalAccessor, accessors, bufferViews, binBuf, sourceName)
                        : null;
                int primVertexCount = positions.length / 3;
                float[] texCoords = uvAccessor >= 0
                        ? readVec2Accessor(uvAccessor, accessors, bufferViews, binBuf, sourceName)
                        : new float[primVertexCount * 2]; // missing TEXCOORD_0 -> zeros
                if (texCoords.length != primVertexCount * 2) {
                    throw new IllegalArgumentException(sourceName + ": TEXCOORD_0 vertex count "
                            + texCoords.length / 2 + " does not match POSITION vertex count "
                            + primVertexCount + " (mesh " + meshIndex + ")");
                }
                int[] indices = indicesAccessor >= 0
                        ? readIndexAccessor(indicesAccessor, accessors, bufferViews, binBuf, sourceName)
                        : sequentialIndices(positions.length / 3);

                // Resolve joints/weights before welding so the weld tuple
                // uses the exact stored (normalized) float bits; indices
                // are still primitive-local here and offset by vertexBase
                // only after welding (see below).
                float[] joints = null;
                float[] weights = null;
                if (wantSkin) {
                    int skinIdx = primSkinIdx;
                    if (skinIdx >= 0) {
                        if (activeSkin < 0) {
                            activeSkin = skinIdx;
                        } else if (activeSkin != skinIdx) {
                            throw new IllegalArgumentException(sourceName + ": primitives reference two "
                                    + "different skins (" + activeSkin + " and " + skinIdx
                                    + "); only single-skin merges are supported");
                        }
                        int jointsAccessor = intField(attributes, "JOINTS_0", -1);
                        int weightsAccessor = intField(attributes, "WEIGHTS_0", -1);
                        if (jointsAccessor < 0 || weightsAccessor < 0) {
                            throw new IllegalArgumentException(sourceName + ": skinned primitive (mesh "
                                    + meshIndex + ", skin " + skinIdx + ") is missing "
                                    + (jointsAccessor < 0 ? "JOINTS_0 " : "")
                                    + (weightsAccessor < 0 ? "WEIGHTS_0" : "")
                                    + " attribute; both are required for skinning");
                        }
                        joints = readVec4Numeric(jointsAccessor, true, accessors, bufferViews, binBuf, sourceName);
                        weights = readVec4Numeric(weightsAccessor, false, accessors, bufferViews, binBuf, sourceName);
                        int verts = positions.length / 3;
                        if (joints.length != verts * 4 || weights.length != verts * 4) {
                            throw new IllegalArgumentException(sourceName + ": JOINTS_0/WEIGHTS_0 vertex count ("
                                    + joints.length / 4 + "/" + weights.length / 4
                                    + ") does not match POSITION vertex count " + verts);
                        }
                        normalizeWeights(weights);
                    } else {
                        // Unskinned primitive reached only when the gear filter
                        // is inactive (no skinned triangle primitive anywhere
                        // in the file — a later skinned primitive would have
                        // turned it on in the pre-scan). Default to joint 0 /
                        // weight 1 so the merge stays well-defined; these
                        // chunks are discarded because no primitive ends up
                        // skinned and the static mesh below is returned.
                        joints = new float[positions.length / 3 * 4];
                        weights = new float[joints.length];
                        for (int v = 0; v < weights.length; v += 4) {
                            weights[v] = 1f;
                        }
                    }
                }

                // Weld exact-duplicate vertices within this primitive and
                // drop degenerate triangles, then merge-offset indices.
                WeldedPrimitive welded = weldPrimitive(positions, normals, texCoords, joints, weights,
                        indices, sourceName, meshIndex);
                int[] weldedIndices = welded.indices();
                for (int i = 0; i < weldedIndices.length; i++) {
                    weldedIndices[i] += vertexBase;
                }
                positionChunks.add(welded.positions());
                normalChunks.add(welded.normals());
                uvChunks.add(welded.texCoords());
                indexChunks.add(weldedIndices);
                if (wantSkin) {
                    jointChunks.add(welded.joints());
                    weightChunks.add(welded.weights());
                }
                if (welded.normals() == null) {
                    allNormals = false;
                }
                primVertStartList.add(vertexBase);
                vertexBase += welded.positions().length / 3;
            }
        }

        if (skippedUnskinnedPrimitives > 0) {
            System.err.println("[GlbLoader] " + sourceName + ": skipped " + skippedUnskinnedPrimitives
                    + " unskinned primitive(s) (gear filter: skinned primitive(s) present)");
        }
        if (positionChunks.isEmpty()) {
            throw new IllegalArgumentException(sourceName + ": no triangle primitives found"
                    + (skippedPrimitives > 0 ? " (" + skippedPrimitives + " non-triangle primitive(s) skipped)" : "")
                    + (skippedUnskinnedPrimitives > 0 ? " (" + skippedUnskinnedPrimitives
                            + " unskinned primitive(s) skipped by gear filter)" : ""));
        }

        // Raw embedded base-color image bytes (not decoded); only the skinned
        // path surfaces them via SkinnedModel — loadOperatorMesh discards them.
        byte[] baseColorPng = wantSkin ? extractBaseColorPng(json, bufferViews, bin, sourceName) : null;

        float[] positions = mergeFloats(positionChunks);
        float[] normals = allNormals ? mergeFloats(normalChunks) : null; // Mesh computes if null/mixed
        float[] texCoords = mergeFloats(uvChunks);
        int[] indices = mergeInts(indexChunks);
        // Coverage-dilated base-color PNG for the skinned result (see
        // coverageDilatedBaseColorPng). Rasterizing the merged UVs is
        // rasterizing exactly the kept primitives: when a skin is active
        // the gear filter above has already dropped every unskinned
        // primitive, so the merged mesh IS the skinned primitives
        // (~3700 verts for the KayKit Knight — load-time cost only).
        // Static/no-skin results keep the raw embedded bytes.
        byte[] effectiveBaseColorPng = (wantSkin && activeSkin >= 0 && baseColorPng != null)
                ? coverageDilatedBaseColorPng(baseColorPng, texCoords, indices, sourceName)
                : baseColorPng;
        MaterialProps merged = mergedMaterial != null ? mergedMaterial : MaterialProps.DEFAULT;
        if (wantSkin && activeSkin >= 0) {
            float[] joints = mergeFloats(jointChunks);
            float[] weights = mergeFloats(weightChunks);
            // Seam weight diffusion (skinned path only): weights were
            // normalized per primitive before welding (normalizeWeights),
            // so the merged vec4s sum to 1 here; diffusion blends each
            // vertex toward its nearest cross-primitive neighbour, then
            // prunes/renormalizes, keeping the sum at 1 (bind-safe).
            // primVertStarts[k]..primVertStarts[k+1] delimit primitive k in
            // the merged arrays; the trailing entry is the total vertex
            // count. Skipped on the static path below (no skin weights).
            int[] primVertStarts = new int[primVertStartList.size() + 1];
            for (int k = 0; k < primVertStartList.size(); k++) {
                primVertStarts[k] = primVertStartList.get(k);
            }
            primVertStarts[primVertStarts.length - 1] = positions.length / 3;
            diffuseSeamWeights(positions, joints, weights, primVertStarts);
            Renderer.Mesh mesh = new Renderer.Mesh(positions, normals, texCoords, indices, joints, weights);
            mesh.setDoubleSided(merged.doubleSided());
            mesh.setAlphaCutoff(merged.alphaCutoff());
            Skeleton.Template template = buildSkeletonTemplate(
                    nodes, skins.get(activeSkin), accessors, bufferViews, binBuf, sourceName);
            return new ParsedGlb(mesh, new Skeleton(template), effectiveBaseColorPng,
                    merged.doubleSided(), merged.alphaCutoff());
        }
        Renderer.Mesh mesh = new Renderer.Mesh(positions, normals, texCoords, indices);
        mesh.setDoubleSided(merged.doubleSided());
        mesh.setAlphaCutoff(merged.alphaCutoff());
        return new ParsedGlb(mesh, null, baseColorPng, merged.doubleSided(), merged.alphaCutoff());
    }

    /**
     * Gear-filter pre-scan: true when any triangle primitive belongs to a
     * skinned mesh and carries both JOINTS_0 and WEIGHTS_0. Mirrors the
     * main loop's mode/attributes checks so unskinned primitives appearing
     * before the first skinned one are still dropped.
     */
    private static boolean hasSkinnedTrianglePrimitive(String meshesJson, Map<Integer, Integer> meshToSkin) {
        int meshIdx = -1;
        for (String meshObj : splitObjects(meshesJson)) {
            meshIdx++;
            if (!meshToSkin.containsKey(meshIdx)) {
                continue;
            }
            String primsJson = extractArray(meshObj, "primitives");
            if (primsJson == null) {
                continue;
            }
            for (String primObj : splitObjects(primsJson)) {
                if (intField(primObj, "mode", 4) != 4) {
                    continue;
                }
                String attrs = extractObjectField(primObj, "attributes");
                if (attrs != null
                        && intField(attrs, "JOINTS_0", -1) >= 0
                        && intField(attrs, "WEIGHTS_0", -1) >= 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Extracts the raw bytes of the embedded base-color image: first material
     * (in practice {@code materials[0]}) whose
     * {@code pbrMetallicRoughness.baseColorTexture} resolves through
     * {@code textures[].source} to an {@code images[]} entry with a
     * {@code bufferView} into the embedded BIN buffer. Returns {@code null}
     * when there is no such texture or the image is external
     * ({@code uri} / non-embedded buffer). Bytes are returned verbatim
     * (typically PNG; not validated or decoded here).
     */
    private static byte[] extractBaseColorPng(String json, List<BufferViewInfo> views, byte[] bin, String src) {
        String materialsJson = extractTopArray(json, "materials");
        if (materialsJson == null || materialsJson.isBlank()) {
            return null;
        }
        for (String materialObj : splitObjects(materialsJson)) {
            String pbr = extractObjectField(materialObj, "pbrMetallicRoughness");
            if (pbr == null) {
                continue;
            }
            String baseColorTex = extractObjectField(pbr, "baseColorTexture");
            if (baseColorTex == null) {
                continue;
            }
            int textureIndex = intField(baseColorTex, "index", -1);
            if (textureIndex < 0) {
                return null;
            }
            String texturesJson = extractTopArray(json, "textures");
            if (texturesJson == null || texturesJson.isBlank()) {
                return null;
            }
            List<String> textures = splitObjects(texturesJson);
            if (textureIndex >= textures.size()) {
                throw new IllegalArgumentException(src + ": baseColorTexture references texture "
                        + textureIndex + " but only " + textures.size() + " texture(s) defined");
            }
            int imageIndex = intField(textures.get(textureIndex), "source", -1);
            if (imageIndex < 0) {
                return null;
            }
            String imagesJson = extractTopArray(json, "images");
            if (imagesJson == null || imagesJson.isBlank()) {
                return null;
            }
            List<String> images = splitObjects(imagesJson);
            if (imageIndex < 0 || imageIndex >= images.size()) {
                throw new IllegalArgumentException(src + ": texture " + textureIndex
                        + " references image " + imageIndex + " but only " + images.size()
                        + " image(s) defined");
            }
            int bufferViewIndex = intField(images.get(imageIndex), "bufferView", -1);
            if (bufferViewIndex < 0) {
                return null; // external uri image — not embedded, nothing to return
            }
            if (bufferViewIndex >= views.size()) {
                throw new IllegalArgumentException(src + ": image " + imageIndex
                        + " references bufferView " + bufferViewIndex + " but only " + views.size()
                        + " bufferView(s) defined");
            }
            BufferViewInfo view = views.get(bufferViewIndex);
            if (view.buffer() != 0) {
                return null; // only embedded BIN buffer 0 is supported
            }
            long end = (long) view.byteOffset() + view.byteLength();
            if (view.byteOffset() < 0 || view.byteLength() < 0 || end > bin.length) {
                throw new IllegalArgumentException(src + ": base-color image bufferView "
                        + bufferViewIndex + " byte range [" + view.byteOffset() + ", " + end
                        + ") outside BIN buffer (" + bin.length + ")");
            }
            return Arrays.copyOfRange(bin, view.byteOffset(), view.byteOffset() + view.byteLength());
        }
        return null;
    }

    // ---------------------------------------------------------- coverage-dilated base-color PNG

    /**
     * Returns {@code rawPng} with its RGB coverage-dilated, re-encoded as
     * PNG — or {@code rawPng} itself (verbatim) on any failure.
     *
     * <p>Why: the embedded atlas only has meaningful color under the UV
     * islands the (kept, skinned) mesh actually samples; texels outside
     * every island hold padding/filler. Mipmapping averages across island
     * borders, so at distance an edge texel blends toward that padding
     * (blocky/grey/black bleed). Filling every uncovered texel with the
     * RGB of the nearest covered texel makes the averaged color at any
     * mip level approximate the island-edge color, which is what lets
     * the uploader safely raise {@code GL_TEXTURE_MAX_LEVEL} (the caller
     * currently caps at 3) instead of having to stop mips early.
     *
     * <p>Algorithm (load-time only, once per skinned model):
     * <ol>
     *   <li>Decode {@code rawPng} to RGBA8 with STBImage
     *       ({@code stbi_load_from_memory(..., 4)}; vertical flip off —
     *       glTF UV origin is top-left and row 0 stays v=0 end-to-end,
     *       matching the uploader's decode). The canvas is the decoded
     *       size: 1024x1024 for every shipped KayKit atlas, and tracking
     *       the source size means a hypothetical non-1024 atlas is
     *       neither up- nor down-sampled. Canvases over
     *       {@link #MAX_COVERAGE_TEXELS} fall back to raw.</li>
     *   <li>Rasterize every {@code TEXCOORD_0} triangle of the merged
     *       (kept/skinned) mesh into a coverage mask (see
     *       {@link #rasterizeUvCoverage}): a texel is covered when its
     *       center is inside the triangle in UV*pixels space.</li>
     *   <li>Multi-source BFS from all covered texels over the 4-neighborhood
     *       (bounds-clamped, no wrap-around propagation): the first time a
     *       texel is reached it inherits the RGB of the (already filled)
     *       texel that reached it, i.e. the nearest covered color by
     *       Manhattan distance, ties broken deterministically by BFS
     *       scan/neighbor order. Only RGB is written — alpha of every texel
     *       (covered or not) stays exactly as decoded (opaque atlases stay
     *       opaque), and covered texels' RGB is untouched.</li>
     *   <li>Re-encode the RGBA pixels to PNG in memory and return those
     *       bytes.</li>
     * </ol>
     *
     * <p>Re-encode API note: the C {@code stb_image_write.h} offers
     * {@code stbi_write_png_to_mem}, but the LWJGL 3.3.3
     * {@code STBImageWrite} binding does <em>not</em> expose a
     * {@code *_to_mem} variant (verified against the 3.3.3 jar: only
     * file-based {@code stbi_write_png} and the callback-based
     * {@code stbi_write_png_to_func} exist). The equivalent in-memory
     * encode is therefore {@code stbi_write_png_to_func} with an
     * {@link STBIWriteCallback} that appends each produced chunk to a
     * {@link ByteArrayOutputStream} — same PNG bytes semantics, no temp
     * file, and no encoder-owned {@code ByteBuffer} to
     * {@code MemoryUtil.memFree} afterwards (the callback itself is
     * freed). Vertical flip on write is forced off so row order matches
     * the decode above regardless of any earlier global flip setting.
     *
     * <p>Failure handling: <em>any</em> problem — undecodable image,
     * zero covered texels (e.g. all-zero/missing UVs), encode failure,
     * missing STB natives ({@link LinkageError}) or other runtime errors
     * — logs one line to {@code System.err} and returns {@code rawPng}
     * unchanged, so loading a model can never fail because of dilation.
     * Cost: rasterization is O(sum of triangle bounding boxes) over the
     * few thousand skinned triangles, BFS is O(W*H); all native buffers
     * are freed on every path.
     */
    private static byte[] coverageDilatedBaseColorPng(byte[] rawPng, float[] texCoords,
                                                      int[] indices, String src) {
        try {
            if (rawPng == null || rawPng.length == 0 || texCoords == null || texCoords.length < 6
                    || indices == null || indices.length < 3) {
                return rawPng;
            }

            // 1. Decode to RGBA8 (forced 4 channels: RGB/grey sources gain
            //    opaque alpha; existing alpha is preserved verbatim).
            int texW = 0;
            int texH = 0;
            byte[] rgba = null;
            ByteBuffer pngMem = null;
            ByteBuffer pixels = null;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                IntBuffer width = stack.mallocInt(1);
                IntBuffer height = stack.mallocInt(1);
                IntBuffer channels = stack.mallocInt(1);
                STBImage.stbi_set_flip_vertically_on_load(false); // glTF UV origin is top-left
                pngMem = MemoryUtil.memAlloc(rawPng.length);
                pngMem.put(rawPng);
                pngMem.flip();
                pixels = STBImage.stbi_load_from_memory(pngMem, width, height, channels, 4);
                if (pixels == null) {
                    System.err.println("[GlbLoader] " + src + ": could not decode base-color image ("
                            + STBImage.stbi_failure_reason() + "); returning raw embedded bytes");
                    return rawPng;
                }
                texW = width.get(0);
                texH = height.get(0);
                if (texW <= 0 || texH <= 0 || (long) texW * (long) texH > MAX_COVERAGE_TEXELS) {
                    System.err.println("[GlbLoader] " + src + ": base-color image " + texW + "x" + texH
                            + " outside coverage-dilation bounds (max " + MAX_COVERAGE_TEXELS
                            + " texels); returning raw embedded bytes");
                    return rawPng;
                }
                rgba = new byte[pixels.remaining()];
                pixels.duplicate().get(rgba);
                if (rgba.length != texW * texH * 4) {
                    System.err.println("[GlbLoader] " + src + ": decoded base-color image has unexpected "
                            + "size " + rgba.length + " for " + texW + "x" + texH
                            + "; returning raw embedded bytes");
                    return rawPng;
                }
            } finally {
                if (pixels != null) {
                    STBImage.stbi_image_free(pixels);
                }
                if (pngMem != null) {
                    MemoryUtil.memFree(pngMem);
                }
            }

            // 2.+3. Coverage mask, then BFS dilation of RGB in place.
            boolean[] covered = rasterizeUvCoverage(texCoords, indices, texW, texH);
            int coveredCount = 0;
            for (boolean c : covered) {
                if (c) {
                    coveredCount++;
                }
            }
            if (coveredCount == 0) {
                System.err.println("[GlbLoader] " + src + ": no texel is covered by TEXCOORD_0 "
                        + "triangles; returning raw embedded bytes");
                return rawPng;
            }
            dilateRgbFromCoverage(rgba, covered, texW, texH);

            // 4. Re-encode to PNG in memory (see method docs for why the
            //    callback variant stands in for stbi_write_png_to_mem).
            ByteArrayOutputStream pngOut =
                    new ByteArrayOutputStream(Math.max(8192, Math.min(rawPng.length, 1 << 20)));
            ByteBuffer pixelMem = null;
            STBIWriteCallback callback = null;
            try {
                pixelMem = MemoryUtil.memAlloc(rgba.length);
                pixelMem.put(rgba);
                pixelMem.flip();
                STBImageWrite.stbi_flip_vertically_on_write(false); // keep row 0 = v=0
                callback = STBIWriteCallback.create((long context, long data, int size) -> {
                    if (size <= 0) {
                        return;
                    }
                    byte[] chunk = new byte[size];
                    MemoryUtil.memByteBuffer(data, size).get(chunk);
                    pngOut.write(chunk, 0, size);
                });
                boolean ok = STBImageWrite.stbi_write_png_to_func(
                        callback, MemoryUtil.NULL, texW, texH, 4, pixelMem, texW * 4);
                byte[] encoded = pngOut.toByteArray();
                if (!ok || encoded.length == 0) {
                    System.err.println("[GlbLoader] " + src + ": PNG re-encode of coverage-dilated "
                            + "base-color image failed; returning raw embedded bytes");
                    return rawPng;
                }
                return encoded;
            } finally {
                if (callback != null) {
                    callback.free();
                }
                if (pixelMem != null) {
                    MemoryUtil.memFree(pixelMem);
                }
            }
        } catch (RuntimeException | LinkageError e) {
            // Includes missing STB natives (UnsatisfiedLinkError /
            // ExceptionInInitializerError are LinkageErrors).
            System.err.println("[GlbLoader] " + src + ": coverage dilation of base-color image "
                    + "failed (" + e + "); returning raw embedded bytes");
            return rawPng;
        }
    }

    /**
     * Rasterizes UV triangles into a {@code texW*texH} coverage mask:
     * texel-center barycentric test in {@code UV * (texW,texH)} pixel space
     * (rectangle x in {@code [x,x+1)}, center {@code x+0.5}). Vertex UVs are
     * clamped to {@code [0,1]} first (glTF UVs are in range in practice;
     * out-of-range/wrapped coordinates clamp to the border rather than
     * wrapping), non-finite UVs skip their triangle, and triangles with
     * zero UV-space area are skipped. Winding-independent (signed-area
     * denominator); centers within {@link #COVERAGE_EDGE_EPSILON} outside an
     * edge still count as covered so shared edges leave no crack. A trailing
     * incomplete triangle in {@code indices} (preserved by welding) is
     * ignored, as are out-of-range indices (defensive; welding already
     * validated them).
     */
    private static boolean[] rasterizeUvCoverage(float[] texCoords, int[] indices, int texW, int texH) {
        boolean[] covered = new boolean[texW * texH];
        int vertexCount = texCoords.length / 2;
        for (int i = 0; i + 2 < indices.length; i += 3) {
            int ia = indices[i];
            int ib = indices[i + 1];
            int ic = indices[i + 2];
            if (ia < 0 || ib < 0 || ic < 0 || ia >= vertexCount || ib >= vertexCount
                    || ic >= vertexCount) {
                continue;
            }
            float u0 = texCoords[ia * 2];
            float v0 = texCoords[ia * 2 + 1];
            float u1 = texCoords[ib * 2];
            float v1 = texCoords[ib * 2 + 1];
            float u2 = texCoords[ic * 2];
            float v2 = texCoords[ic * 2 + 1];
            if (!Float.isFinite(u0) || !Float.isFinite(v0) || !Float.isFinite(u1)
                    || !Float.isFinite(v1) || !Float.isFinite(u2) || !Float.isFinite(v2)) {
                continue;
            }
            double x0 = clamp01(u0) * texW;
            double y0 = clamp01(v0) * texH;
            double x1 = clamp01(u1) * texW;
            double y1 = clamp01(v1) * texH;
            double x2 = clamp01(u2) * texW;
            double y2 = clamp01(v2) * texH;
            double denom = (y1 - y2) * (x0 - x2) + (x2 - x1) * (y0 - y2);
            if (Math.abs(denom) < 1e-12) {
                continue; // zero-area in UV space: covers no texel center
            }
            int minX = Math.max(0, (int) Math.floor(Math.min(x0, Math.min(x1, x2))));
            int maxX = Math.min(texW - 1, (int) Math.ceil(Math.max(x0, Math.max(x1, x2))));
            int minY = Math.max(0, (int) Math.floor(Math.min(y0, Math.min(y1, y2))));
            int maxY = Math.min(texH - 1, (int) Math.ceil(Math.max(y0, Math.max(y1, y2))));
            for (int y = minY; y <= maxY; y++) {
                double cy = y + 0.5;
                for (int x = minX; x <= maxX; x++) {
                    double cx = x + 0.5;
                    double w0 = ((y1 - y2) * (cx - x2) + (x2 - x1) * (cy - y2)) / denom;
                    double w1 = ((y2 - y0) * (cx - x2) + (x0 - x2) * (cy - y2)) / denom;
                    double w2 = 1.0 - w0 - w1;
                    if (w0 >= COVERAGE_EDGE_EPSILON && w1 >= COVERAGE_EDGE_EPSILON
                            && w2 >= COVERAGE_EDGE_EPSILON) {
                        covered[y * texW + x] = true;
                    }
                }
            }
        }
        return covered;
    }

    /** Clamps a UV coordinate to {@code [0,1]} (callers filter non-finite values first). */
    private static double clamp01(float v) {
        return v < 0f ? 0.0 : v > 1f ? 1.0 : v;
    }

    /**
     * Multi-source BFS dilation in place: seeds the queue with every covered
     * texel, then propagates outward over the 4-neighborhood (clamped to the
     * image bounds — no wrap-around to the opposite edge). Each newly reached
     * texel copies RGB (only RGB; its own alpha is kept) from the filled texel
     * that reached it, so it ends up with the nearest covered texel's color by
     * Manhattan distance. Covered texels' RGB is never overwritten. Callers
     * guarantee at least one covered texel, so every texel is eventually
     * filled. The queue is a plain array used as a FIFO (each texel enqueues
     * at most once).
     */
    private static void dilateRgbFromCoverage(byte[] rgba, boolean[] covered, int texW, int texH) {
        int texelCount = texW * texH;
        boolean[] filled = covered.clone();
        int[] queue = new int[texelCount];
        int tail = 0;
        for (int idx = 0; idx < texelCount; idx++) {
            if (covered[idx]) {
                queue[tail++] = idx;
            }
        }
        for (int head = 0; head < tail; head++) {
            int idx = queue[head];
            int x = idx % texW;
            int y = idx / texW;
            if (x > 0) {
                tail = copyRgbIfUnfilled(rgba, filled, queue, tail, idx, idx - 1);
            }
            if (x + 1 < texW) {
                tail = copyRgbIfUnfilled(rgba, filled, queue, tail, idx, idx + 1);
            }
            if (y > 0) {
                tail = copyRgbIfUnfilled(rgba, filled, queue, tail, idx, idx - texW);
            }
            if (y + 1 < texH) {
                tail = copyRgbIfUnfilled(rgba, filled, queue, tail, idx, idx + texW);
            }
        }
    }

    /** If {@code to} is unfilled: mark it filled, copy RGB from {@code from} (alpha untouched), enqueue it, and return the new queue tail. */
    private static int copyRgbIfUnfilled(byte[] rgba, boolean[] filled, int[] queue, int tail,
                                         int from, int to) {
        if (filled[to]) {
            return tail;
        }
        filled[to] = true;
        int fromPx = from * 4;
        int toPx = to * 4;
        rgba[toPx] = rgba[fromPx];
        rgba[toPx + 1] = rgba[fromPx + 1];
        rgba[toPx + 2] = rgba[fromPx + 2];
        queue[tail] = to;
        return tail + 1;
    }

    /**
     * Parses {@code materials[]} into the flags propagated to the merged
     * mesh: {@code doubleSided} (default {@code false}), {@code alphaMode}
     * ({@code OPAQUE} default; only {@code MASK} affects the cutoff
     * default) and {@code alphaCutoff} (authored value when present,
     * {@code 0.5f} — the glTF spec default — for {@code MASK} without the
     * field, {@code -1f} otherwise). Returns an empty list when the file
     * has no {@code materials[]} array.
     */
    private static List<MaterialProps> parseMaterials(String json, String src) {
        String materialsJson = extractTopArray(json, "materials");
        if (materialsJson == null || materialsJson.isBlank()) {
            return List.of();
        }
        List<MaterialProps> out = new ArrayList<>();
        for (String materialObj : splitObjects(materialsJson)) {
            boolean doubleSided = boolField(materialObj, "doubleSided", false);
            String alphaMode = stringField(materialObj, "alphaMode");
            Float authoredCutoff = floatField(materialObj, "alphaCutoff");
            float alphaCutoff;
            if (authoredCutoff != null) {
                alphaCutoff = authoredCutoff;
            } else if ("MASK".equals(alphaMode)) {
                alphaCutoff = 0.5f;
            } else {
                // OPAQUE / BLEND / absent / unknown alphaMode: no cutoff.
                alphaCutoff = -1f;
            }
            out.add(new MaterialProps(doubleSided, alphaCutoff));
        }
        return out;
    }

    /** Material props for a primitive's {@code material} index (-1 = none -> defaults); out-of-range indices are an error. */
    private static MaterialProps materialPropsFor(int materialIndex, List<MaterialProps> materials,
                                                  String src, int meshIndex) {
        if (materialIndex < 0) {
            return MaterialProps.DEFAULT;
        }
        if (materialIndex >= materials.size()) {
            throw new IllegalArgumentException(src + ": primitive in mesh " + meshIndex
                    + " references material " + materialIndex + " but only " + materials.size()
                    + " material(s) defined");
        }
        return materials.get(materialIndex);
    }

    // ------------------------------------------------------------------ glTF records

    private record AccessorInfo(int bufferView, int byteOffset, int componentType, int count, String type,
                                boolean normalized) {
    }

    private record BufferViewInfo(int buffer, int byteOffset, int byteLength, int byteStride) {
    }

    private static List<AccessorInfo> parseAccessors(String json, String src) {
        String array = extractTopArray(json, "accessors");
        if (array == null || array.isBlank()) {
            throw new IllegalArgumentException(src + ": no \"accessors\" array in glTF JSON");
        }
        List<AccessorInfo> out = new ArrayList<>();
        for (String obj : splitObjects(array)) {
            int bufferView = intField(obj, "bufferView", -1);
            if (bufferView < 0) {
                throw new IllegalArgumentException(src + ": accessor without bufferView (sparse/external unsupported)");
            }
            out.add(new AccessorInfo(
                    bufferView,
                    intField(obj, "byteOffset", 0),
                    intField(obj, "componentType", -1),
                    intField(obj, "count", 0),
                    stringField(obj, "type"),
                    boolField(obj, "normalized", false)));
        }
        return out;
    }

    private static List<BufferViewInfo> parseBufferViews(String json, String src) {
        String array = extractTopArray(json, "bufferViews");
        if (array == null || array.isBlank()) {
            throw new IllegalArgumentException(src + ": no \"bufferViews\" array in glTF JSON");
        }
        List<BufferViewInfo> out = new ArrayList<>();
        for (String obj : splitObjects(array)) {
            out.add(new BufferViewInfo(
                    intField(obj, "buffer", 0),
                    intField(obj, "byteOffset", 0),
                    intField(obj, "byteLength", 0),
                    intField(obj, "byteStride", -1)));
        }
        return out;
    }

    // ------------------------------------------------------------------ nodes & skins

    private static List<NodeInfo> parseNodes(String json, String src) {
        String array = extractTopArray(json, "nodes");
        if (array == null || array.isBlank()) {
            return List.of();
        }
        List<NodeInfo> out = new ArrayList<>();
        for (String obj : splitObjects(array)) {
            String name = stringField(obj, "name");
            float[] translation = floatArrayField(obj, "translation");
            if (translation == null) {
                translation = new float[] {0f, 0f, 0f};
            } else if (translation.length != 3) {
                throw new IllegalArgumentException(src + ": node translation must have 3 components, got "
                        + translation.length);
            }
            float[] rotation = floatArrayField(obj, "rotation");
            if (rotation == null) {
                rotation = new float[] {0f, 0f, 0f, 1f};
            } else if (rotation.length != 4) {
                throw new IllegalArgumentException(src + ": node rotation must have 4 components (xyzw), got "
                        + rotation.length);
            }
            float[] scale = floatArrayField(obj, "scale");
            if (scale == null) {
                scale = new float[] {1f, 1f, 1f};
            } else if (scale.length != 3) {
                throw new IllegalArgumentException(src + ": node scale must have 3 components, got "
                        + scale.length);
            }
            float[] matrix = floatArrayField(obj, "matrix");
            if (matrix != null && matrix.length != 16) {
                throw new IllegalArgumentException(src + ": node matrix must have 16 components, got "
                        + matrix.length);
            }
            int[] children = intArrayField(obj, "children");
            if (children == null) {
                children = new int[0];
            }
            out.add(new NodeInfo(name, name != null, translation, rotation, scale, matrix,
                    intField(obj, "mesh", -1), intField(obj, "skin", -1), children));
        }
        return out;
    }

    private static List<SkinInfo> parseSkins(String json, String src) {
        String array = extractTopArray(json, "skins");
        if (array == null || array.isBlank()) {
            return List.of();
        }
        List<SkinInfo> out = new ArrayList<>();
        for (String obj : splitObjects(array)) {
            int[] joints = intArrayField(obj, "joints");
            if (joints == null || joints.length == 0) {
                throw new IllegalArgumentException(src + ": skin without a non-empty \"joints\" array");
            }
            out.add(new SkinInfo(
                    intField(obj, "inverseBindMatrices", -1),
                    joints,
                    intField(obj, "skeleton", -1)));
        }
        return out;
    }

    /**
     * Builds the immutable {@link Skeleton.Template} for {@code skin}: full
     * node parent links from {@code children}, bind TRS per node (matrix
     * nodes decomposed), joint names in skin order, and inverse-bind
     * matrices (identity when the skin omits the accessor).
     */
    private static Skeleton.Template buildSkeletonTemplate(List<NodeInfo> nodes, SkinInfo skin,
                                                            List<AccessorInfo> accessors,
                                                            List<BufferViewInfo> views,
                                                            ByteBuffer bin, String src) {
        int nodeCount = nodes.size();
        int[] parents = new int[nodeCount];
        Arrays.fill(parents, -1);
        for (int i = 0; i < nodeCount; i++) {
            for (int child : nodes.get(i).children()) {
                if (child < 0 || child >= nodeCount) {
                    throw new IllegalArgumentException(src + ": node " + i + " lists child " + child
                            + " outside 0.." + (nodeCount - 1));
                }
                parents[child] = i;
            }
        }

        String[] nodeNames = new String[nodeCount];
        float[] bindT = new float[nodeCount * 3];
        float[] bindQ = new float[nodeCount * 4];
        float[] bindS = new float[nodeCount * 3];
        for (int i = 0; i < nodeCount; i++) {
            NodeInfo node = nodes.get(i);
            nodeNames[i] = node.named() ? node.name() : "node_" + i;
            if (node.matrix() != null) {
                Skeleton.decomposeLocalMatrix(node.matrix(), 0, bindT, i * 3, bindQ, i * 4, bindS, i * 3);
            } else {
                System.arraycopy(node.translation(), 0, bindT, i * 3, 3);
                System.arraycopy(node.rotation(), 0, bindQ, i * 4, 4);
                System.arraycopy(node.scale(), 0, bindS, i * 3, 3);
            }
        }

        int jointCount = skin.joints().length;
        String[] jointNames = new String[jointCount];
        int[] jointNodes = new int[jointCount];
        for (int j = 0; j < jointCount; j++) {
            int nodeIdx = skin.joints()[j];
            if (nodeIdx < 0 || nodeIdx >= nodeCount) {
                throw new IllegalArgumentException(src + ": skin joint " + j + " references node " + nodeIdx
                        + " outside 0.." + (nodeCount - 1));
            }
            jointNodes[j] = nodeIdx;
            jointNames[j] = nodes.get(nodeIdx).named() ? nodes.get(nodeIdx).name() : "joint_" + j;
        }

        float[] ibms;
        if (skin.inverseBindAccessor() >= 0) {
            ibms = readMat4Accessor(skin.inverseBindAccessor(), accessors, views, bin, src);
            if (ibms.length != jointCount * 16) {
                throw new IllegalArgumentException(src + ": inverseBindMatrices accessor holds "
                        + ibms.length / 16 + " matrices but the skin has " + jointCount + " joints");
            }
        } else {
            ibms = new float[jointCount * 16];
            for (int j = 0; j < jointCount; j++) {
                int off = j * 16;
                ibms[off + 0] = 1f;
                ibms[off + 5] = 1f;
                ibms[off + 10] = 1f;
                ibms[off + 15] = 1f;
            }
        }
        return new Skeleton.Template(jointNames, jointNodes, ibms, nodeNames, parents, bindT, bindQ, bindS);
    }

    /** Normalizes each vec4 weight set to sum 1; a zero-sum set becomes full weight on its first authored joint. */
    private static void normalizeWeights(float[] weights) {
        for (int i = 0; i < weights.length; i += 4) {
            float sum = weights[i] + weights[i + 1] + weights[i + 2] + weights[i + 3];
            if (sum > 0f) {
                weights[i] /= sum;
                weights[i + 1] /= sum;
                weights[i + 2] /= sum;
                weights[i + 3] /= sum;
            } else {
                weights[i] = 1f;
                weights[i + 1] = 0f;
                weights[i + 2] = 0f;
                weights[i + 3] = 0f;
            }
        }
    }

    /** Cell coordinate of a position component along one axis in the seam-diffusion grid (cell size {@link #SEAM_DIFFUSION_RADIUS}). */
    private static int seamCellCoord(float value) {
        return (int) Math.floor(value / SEAM_DIFFUSION_RADIUS);
    }

    /** Packs a grid cell coordinate into 63 bits (21 bits/axis, wrapping). Wrapping only merges distant cells into one bucket; the exact distance check in the search filters those out, and the same packing is used for insert and lookup, so no within-radius neighbour is ever missed. */
    private static long seamCellKey(int cx, int cy, int cz) {
        return ((long) (cx & 0x1FFFFF) << 42)
                | ((long) (cy & 0x1FFFFF) << 21)
                | (long) (cz & 0x1FFFFF);
    }

    /**
     * Cross-primitive seam weight diffusion (skinned path only; called by
     * {@code parseGlb} after the primitives are merged and their weights
     * normalized, before the skinned {@link Renderer.Mesh} is constructed).
     * The static path never calls this: it has no joints/weights to diffuse.
     *
     * <p>Problem: primitives are merged without cross-primitive welding, so
     * border vertices of neighbouring primitives (e.g. torso/armour pieces)
     * can lie a few millimetres apart yet carry completely disjoint skin
     * weights. Posed, the two sides of such a seam then follow different
     * joints and shear/tear instead of bending together.
     *
     * <p>Algorithm:
     * <ol>
     *   <li>Build a spatial hash grid (cell {@link #SEAM_DIFFUSION_RADIUS}
     *       = 0.04&nbsp;m) over the merged vertex positions, tagging every
     *       vertex with its primitive index from {@code primVertStarts}.</li>
     *   <li>For each vertex, find its nearest vertex belonging to a
     *       <em>different</em> primitive within 0.04&nbsp;m (searching the
     *       3x3x3 neighbouring cells; exact Euclidean distance decides).</li>
     *   <li>If found at distance {@code dist}, blend towards that vertex's
     *       weights by {@code a = 0.5 * smoothstep(1 - dist/0.04)} where
     *       {@code smoothstep(t) = t*t*(3-2t)} on {@code t} clamped to
     *       [0,1]: {@code a} is 0.5 for coincident seam vertices, strictly
     *       below 0.5 in between, and 0 at the 0.04&nbsp;m rim (so vertices
     *       at/over the rim are untouched). The blend is per joint:
     *       {@code w' = (1-a)*w + a*w_other} over the union of both vec4s'
     *       joint indices (shared joints sum both contributions).</li>
     *   <li>Prune the union to the top 4 influences by weight (the renderer's
     *       vec4 limit, smallest dropped) and renormalize the kept weights
     *       to sum 1; unused slots get weight 0 on the strongest joint.</li>
     * </ol>
     *
     * <p>All blends read a snapshot of the merged joints/weights taken up
     * front, so a vertex always blends towards the other's <em>authored</em>
     * (normalized) weights, never towards an already-diffused neighbour —
     * the result is order-independent, and mutually-nearest seam pairs pull
     * symmetrically (their weight difference scales by {@code 1-2a}, i.e.
     * it vanishes for coincident vertices). Positions are never modified.
     *
     * <p>Bind-safe: inputs are the per-primitive {@code normalizeWeights}
     * output (non-negative, summing to 1 per vertex), both blend coefficients
     * sum to 1, and step 4 renormalizes after pruning, so every output vec4
     * still sums to 1 and at bind pose (all joint matrices identity in
     * {@link Skeleton}'s template) the skinned positions are exactly the
     * authored bind positions regardless of the diffused weights.
     *
     * <p>Guards: {@code null} arrays, a {@code primVertStarts} with fewer
     * than one primitive range, non-monotonic/negative ranges, or ranges
     * claiming more vertices than the attribute arrays hold are all a no-op
     * (arrays left untouched), as is a single-primitive input (no
     * cross-primitive neighbour can exist). Vertices outside every range
     * (before the first start / at or after the trailing total) are ignored.
     * Non-finite positions are excluded from the grid; a vertex whose own or
     * neighbour weights/joints are non-finite, or whose kept blended weights
     * do not sum to a positive finite value, is left unchanged.
     *
     * <p>Cost: O(V) grid inserts plus, per vertex, a scan of the vertices in
     * the 27 neighbouring cells (seam-local in practice — a handful of
     * candidates for human models); load-time only, once per skinned model.
     *
     * @param positions merged positions, 3 floats per vertex
     * @param joints merged JOINTS_0, 4 floats per vertex (integral values); rewritten in place
     * @param weights merged WEIGHTS_0, 4 floats per vertex, each vec4 summing to 1; rewritten in place
     * @param primVertStarts {@code primVertStarts[k]..primVertStarts[k+1]}
     *        delimit primitive {@code k} in the merged arrays, with the last
     *        entry equal to the total vertex count
     */
    static void diffuseSeamWeights(float[] positions, float[] joints, float[] weights, int[] primVertStarts) {
        if (positions == null || joints == null || weights == null
                || primVertStarts == null || primVertStarts.length < 2) {
            return;
        }
        int totalVerts = primVertStarts[primVertStarts.length - 1];
        if (totalVerts <= 0) {
            return;
        }
        if ((long) totalVerts * 3L > positions.length
                || (long) totalVerts * 4L > joints.length
                || (long) totalVerts * 4L > weights.length) {
            return; // short arrays: no-op rather than half-diffused output
        }
        for (int k = 0; k + 1 < primVertStarts.length; k++) {
            if (primVertStarts[k] < 0 || primVertStarts[k + 1] < primVertStarts[k]) {
                return; // malformed ranges: no-op
            }
        }
        int primCount = primVertStarts.length - 1;
        if (primCount <= 1) {
            return; // no different primitive exists to blend with
        }

        int[] primOfVert = new int[totalVerts];
        Arrays.fill(primOfVert, -1);
        for (int k = 0; k < primCount; k++) {
            for (int v = primVertStarts[k]; v < primVertStarts[k + 1]; v++) {
                primOfVert[v] = k;
            }
        }

        // Spatial hash grid over finite, in-range vertex positions.
        HashMap<Long, List<Integer>> grid = new HashMap<>();
        for (int v = 0; v < totalVerts; v++) {
            if (primOfVert[v] < 0) {
                continue;
            }
            float x = positions[v * 3];
            float y = positions[v * 3 + 1];
            float z = positions[v * 3 + 2];
            if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
                continue;
            }
            long key = seamCellKey(seamCellCoord(x), seamCellCoord(y), seamCellCoord(z));
            grid.computeIfAbsent(key, kk -> new ArrayList<>()).add(v);
        }
        if (grid.isEmpty()) {
            return;
        }

        // Snapshot: every blend reads authored weights, never a neighbour
        // that was already diffused in this pass.
        float[] origJoints = joints.clone();
        float[] origWeights = weights.clone();

        float radius = SEAM_DIFFUSION_RADIUS;
        float radiusSq = radius * radius;
        int[] unionJoints = new int[8];
        float[] unionWeights = new float[8];

        for (int i = 0; i < totalVerts; i++) {
            int primI = primOfVert[i];
            if (primI < 0) {
                continue;
            }
            float xi = positions[i * 3];
            float yi = positions[i * 3 + 1];
            float zi = positions[i * 3 + 2];
            if (!Float.isFinite(xi) || !Float.isFinite(yi) || !Float.isFinite(zi)) {
                continue;
            }
            int cx = seamCellCoord(xi);
            int cy = seamCellCoord(yi);
            int cz = seamCellCoord(zi);

            int best = -1;
            float bestDistSq = radiusSq;
            outer:
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        List<Integer> bucket = grid.get(seamCellKey(cx + dx, cy + dy, cz + dz));
                        if (bucket == null) {
                            continue;
                        }
                        for (int j : bucket) {
                            if (j == i || primOfVert[j] == primI) {
                                continue;
                            }
                            float ddx = positions[j * 3] - xi;
                            float ddy = positions[j * 3 + 1] - yi;
                            float ddz = positions[j * 3 + 2] - zi;
                            float distSq = ddx * ddx + ddy * ddy + ddz * ddz;
                            if (distSq < bestDistSq) {
                                best = j;
                                bestDistSq = distSq;
                                if (distSq == 0f) {
                                    break outer; // coincident: cannot do better
                                }
                            }
                        }
                    }
                }
            }
            if (best < 0) {
                continue;
            }

            float dist = (float) Math.sqrt(bestDistSq);
            float t = 1f - dist / radius;
            if (t <= 0f) {
                continue; // at the rim a == 0 (also guards sqrt rounding)
            }
            if (t > 1f) {
                t = 1f;
            }
            float a = 0.5f * (t * t * (3f - 2f * t)); // 0.5*smoothstep(t), <= 0.5
            if (!(a > 0f)) {
                continue;
            }

            boolean usable = true;
            for (int k = 0; k < 4; k++) {
                if (!Float.isFinite(origJoints[i * 4 + k]) || !Float.isFinite(origWeights[i * 4 + k])
                        || !Float.isFinite(origJoints[best * 4 + k]) || !Float.isFinite(origWeights[best * 4 + k])) {
                    usable = false;
                    break;
                }
            }
            if (!usable) {
                continue;
            }

            // Union of both vec4s' joints, contributions summed per joint:
            // (1-a)*w_self for this vertex, a*w_other for the neighbour.
            int unionCount = 0;
            int[] srcVerts = {i, best};
            float[] srcCoefs = {1f - a, a};
            for (int s = 0; s < 2; s++) {
                int src = srcVerts[s];
                for (int k = 0; k < 4; k++) {
                    int joint = Math.round(origJoints[src * 4 + k]);
                    float contrib = srcCoefs[s] * origWeights[src * 4 + k];
                    int found = -1;
                    for (int u = 0; u < unionCount; u++) {
                        if (unionJoints[u] == joint) {
                            found = u;
                            break;
                        }
                    }
                    if (found >= 0) {
                        unionWeights[found] += contrib;
                    } else {
                        unionJoints[unionCount] = joint;
                        unionWeights[unionCount] = contrib;
                        unionCount++;
                    }
                }
            }

            // Stable insertion sort, descending by weight (equal weights keep
            // self-before-neighbour insertion order), then keep the top 4.
            for (int s = 1; s < unionCount; s++) {
                int joint = unionJoints[s];
                float w = unionWeights[s];
                int u = s - 1;
                while (u >= 0 && unionWeights[u] < w) {
                    unionJoints[u + 1] = unionJoints[u];
                    unionWeights[u + 1] = unionWeights[u];
                    u--;
                }
                unionJoints[u + 1] = joint;
                unionWeights[u + 1] = w;
            }
            int kept = Math.min(4, unionCount);
            float sum = 0f;
            for (int u = 0; u < kept; u++) {
                sum += unionWeights[u];
            }
            if (!(sum > 0f) || !Float.isFinite(sum)) {
                continue; // cannot renormalize: leave this vertex unchanged
            }

            int off = i * 4;
            int fillerJoint = unionJoints[0]; // strongest joint; weight 0 below
            for (int slot = 0; slot < 4; slot++) {
                if (slot < kept) {
                    joints[off + slot] = unionJoints[slot];
                    weights[off + slot] = unionWeights[slot] / sum;
                } else {
                    joints[off + slot] = fillerJoint;
                    weights[off + slot] = 0f;
                }
            }
        }
    }

    // ------------------------------------------------------------------ vertex welding / degenerate cleanup

    /** Result of {@link #weldPrimitive}: primitive-local attributes (normals/joints/weights may be null) and remapped indices. */
    private record WeldedPrimitive(float[] positions, float[] normals, float[] texCoords,
                                   float[] joints, float[] weights, int[] indices) {
    }

    /** Hash key over a vertex's raw float bits; wraps a freshly allocated array that is never mutated after construction. */
    private static final class WeldKey {
        private final int[] bits;
        private final int hash;

        WeldKey(int[] bits) {
            this.bits = bits;
            this.hash = Arrays.hashCode(bits);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof WeldKey that && Arrays.equals(bits, that.bits);
        }
    }

    /**
     * Welds exact-duplicate vertices within one primitive (first occurrence
     * wins, later copies remap to it) and drops degenerate triangles.
     * The tuple is position + normal (only when {@code normals != null}) +
     * UV + joints/weights (only when non-null, i.e. the skinned path, and
     * already weight-normalized by the caller), compared by raw float bits
     * via {@link Float#floatToRawIntBits} — {@code -0.0f} therefore does
     * NOT weld with {@code 0.0f}, and vertices differing in any component
     * (UV seam, normal seam, skin weights) are never merged. Dropped
     * triangles: a repeated (welded) index, or an exactly zero-area cross
     * product ({@code == 0f} on all components, float arithmetic mirroring
     * {@code Renderer.Mesh.computeNormals}). A trailing incomplete
     * triangle (index count not a multiple of 3) is preserved remapped, as
     * before. Unreferenced unique vertices are kept. All attribute/index
     * length and range problems throw {@link IllegalArgumentException}
     * (previously these surfaced from {@code Renderer.Mesh}; the checks
     * here keep that failure type instead of an array-index error).
     */
    private static WeldedPrimitive weldPrimitive(float[] positions, float[] normals, float[] texCoords,
                                                 float[] joints, float[] weights, int[] indices,
                                                 String sourceName, int meshIndex) {
        int primVertexCount = positions.length / 3;
        if (normals != null && normals.length != positions.length) {
            throw new IllegalArgumentException(sourceName + ": NORMAL vertex count "
                    + normals.length / 3 + " does not match POSITION vertex count "
                    + primVertexCount + " (mesh " + meshIndex + ")");
        }
        if (texCoords.length != primVertexCount * 2) {
            throw new IllegalArgumentException(sourceName + ": TEXCOORD_0 vertex count "
                    + texCoords.length / 2 + " does not match POSITION vertex count "
                    + primVertexCount + " (mesh " + meshIndex + ")");
        }
        if ((joints == null) != (weights == null)) {
            throw new IllegalArgumentException(sourceName + ": JOINTS_0 and WEIGHTS_0 must be supplied "
                    + "together (mesh " + meshIndex + ")");
        }
        if (joints != null && (joints.length != primVertexCount * 4 || weights.length != primVertexCount * 4)) {
            throw new IllegalArgumentException(sourceName + ": JOINTS_0/WEIGHTS_0 vertex count ("
                    + joints.length / 4 + "/" + weights.length / 4
                    + ") does not match POSITION vertex count " + primVertexCount + " (mesh " + meshIndex + ")");
        }
        for (int idx : indices) {
            if (idx < 0 || idx >= primVertexCount) {
                throw new IllegalArgumentException(sourceName + ": index " + idx
                        + " out of range for " + primVertexCount + " vertices (mesh " + meshIndex + ")");
            }
        }

        boolean hasNormals = normals != null;
        boolean hasSkin = joints != null;
        int bitsPerVertex = 3 + (hasNormals ? 3 : 0) + 2 + (hasSkin ? 8 : 0);
        float[] outPositions = new float[positions.length];
        float[] outNormals = hasNormals ? new float[normals.length] : null;
        float[] outTexCoords = new float[texCoords.length];
        float[] outJoints = hasSkin ? new float[joints.length] : null;
        float[] outWeights = hasSkin ? new float[weights.length] : null;
        int[] remap = new int[primVertexCount];
        Map<WeldKey, Integer> seen = new HashMap<>();
        int uniqueCount = 0;
        for (int v = 0; v < primVertexCount; v++) {
            int[] bits = new int[bitsPerVertex];
            int b = 0;
            for (int k = 0; k < 3; k++) {
                bits[b++] = Float.floatToRawIntBits(positions[v * 3 + k]);
            }
            if (hasNormals) {
                for (int k = 0; k < 3; k++) {
                    bits[b++] = Float.floatToRawIntBits(normals[v * 3 + k]);
                }
            }
            for (int k = 0; k < 2; k++) {
                bits[b++] = Float.floatToRawIntBits(texCoords[v * 2 + k]);
            }
            if (hasSkin) {
                for (int k = 0; k < 4; k++) {
                    bits[b++] = Float.floatToRawIntBits(joints[v * 4 + k]);
                }
                for (int k = 0; k < 4; k++) {
                    bits[b++] = Float.floatToRawIntBits(weights[v * 4 + k]);
                }
            }
            WeldKey key = new WeldKey(bits);
            Integer existing = seen.get(key);
            if (existing != null) {
                remap[v] = existing;
                continue;
            }
            int dst = uniqueCount++;
            remap[v] = dst;
            seen.put(key, dst);
            System.arraycopy(positions, v * 3, outPositions, dst * 3, 3);
            if (hasNormals) {
                System.arraycopy(normals, v * 3, outNormals, dst * 3, 3);
            }
            System.arraycopy(texCoords, v * 2, outTexCoords, dst * 2, 2);
            if (hasSkin) {
                System.arraycopy(joints, v * 4, outJoints, dst * 4, 4);
                System.arraycopy(weights, v * 4, outWeights, dst * 4, 4);
            }
        }

        int[] outIndices = new int[indices.length];
        int outCount = 0;
        for (int i = 0; i + 2 < indices.length; i += 3) {
            int a = remap[indices[i]];
            int bIdx = remap[indices[i + 1]];
            int c = remap[indices[i + 2]];
            if (a == bIdx || bIdx == c || a == c) {
                continue;
            }
            int a3 = a * 3;
            int b3 = bIdx * 3;
            int c3 = c * 3;
            float abx = outPositions[b3] - outPositions[a3];
            float aby = outPositions[b3 + 1] - outPositions[a3 + 1];
            float abz = outPositions[b3 + 2] - outPositions[a3 + 2];
            float acx = outPositions[c3] - outPositions[a3];
            float acy = outPositions[c3 + 1] - outPositions[a3 + 1];
            float acz = outPositions[c3 + 2] - outPositions[a3 + 2];
            float nx = aby * acz - abz * acy;
            float ny = abz * acx - abx * acz;
            float nz = abx * acy - aby * acx;
            if (nx == 0f && ny == 0f && nz == 0f) {
                continue;
            }
            outIndices[outCount++] = a;
            outIndices[outCount++] = bIdx;
            outIndices[outCount++] = c;
        }
        for (int i = indices.length - indices.length % 3; i < indices.length; i++) {
            outIndices[outCount++] = remap[indices[i]];
        }

        if (uniqueCount != primVertexCount) {
            outPositions = Arrays.copyOf(outPositions, uniqueCount * 3);
            outTexCoords = Arrays.copyOf(outTexCoords, uniqueCount * 2);
            if (hasNormals) {
                outNormals = Arrays.copyOf(outNormals, uniqueCount * 3);
            }
            if (hasSkin) {
                outJoints = Arrays.copyOf(outJoints, uniqueCount * 4);
                outWeights = Arrays.copyOf(outWeights, uniqueCount * 4);
            }
        }
        if (outCount != outIndices.length) {
            outIndices = Arrays.copyOf(outIndices, outCount);
        }
        return new WeldedPrimitive(outPositions, outNormals, outTexCoords, outJoints, outWeights, outIndices);
    }

    // ------------------------------------------------------------------ accessor reads

    private static float[] readVec3Accessor(int accessorIndex, List<AccessorInfo> accessors,
                                            List<BufferViewInfo> views, ByteBuffer bin, String src) {
        AccessorInfo acc = accessorAt(accessorIndex, accessors, src);
        if (!"VEC3".equals(acc.type())) {
            throw new IllegalArgumentException(src + ": accessor " + accessorIndex
                    + " expected VEC3, got " + acc.type());
        }
        if (acc.componentType() != 5126) { // FLOAT only in v1
            throw new IllegalArgumentException(src + ": accessor " + accessorIndex
                    + " componentType " + acc.componentType() + " unsupported (expected 5126 float)");
        }
        BufferViewInfo view = viewFor(acc, accessorIndex, views, src);
        int elementBytes = 3 * Float.BYTES;
        int stride = view.byteStride() > 0 ? view.byteStride() : elementBytes;
        int base0 = view.byteOffset() + acc.byteOffset();
        float[] out = new float[acc.count() * 3];
        for (int i = 0; i < acc.count(); i++) {
            int base = base0 + i * stride;
            requireRange(base, elementBytes, bin.capacity(), src, accessorIndex);
            out[i * 3 + 0] = bin.getFloat(base);
            out[i * 3 + 1] = bin.getFloat(base + 4);
            out[i * 3 + 2] = bin.getFloat(base + 8);
        }
        return out;
    }

    /** Reads a VEC2 float accessor (TEXCOORD_0); missing attribute is handled by the caller (zeros). */
    private static float[] readVec2Accessor(int accessorIndex, List<AccessorInfo> accessors,
                                            List<BufferViewInfo> views, ByteBuffer bin, String src) {
        AccessorInfo acc = accessorAt(accessorIndex, accessors, src);
        if (!"VEC2".equals(acc.type())) {
            throw new IllegalArgumentException(src + ": accessor " + accessorIndex
                    + " expected VEC2, got " + acc.type());
        }
        if (acc.componentType() != 5126) { // FLOAT only (normalized-integer UVs unsupported)
            throw new IllegalArgumentException(src + ": accessor " + accessorIndex
                    + " componentType " + acc.componentType() + " unsupported (expected 5126 float)");
        }
        BufferViewInfo view = viewFor(acc, accessorIndex, views, src);
        int elementBytes = 2 * Float.BYTES;
        int stride = view.byteStride() > 0 ? view.byteStride() : elementBytes;
        int base0 = view.byteOffset() + acc.byteOffset();
        float[] out = new float[acc.count() * 2];
        for (int i = 0; i < acc.count(); i++) {
            int base = base0 + i * stride;
            requireRange(base, elementBytes, bin.capacity(), src, accessorIndex);
            out[i * 2 + 0] = bin.getFloat(base);
            out[i * 2 + 1] = bin.getFloat(base + 4);
        }
        return out;
    }

    /**
     * Reads a VEC4 skin attribute as floats: {@code JOINTS_0} (ubyte/ushort
     * joint indices when {@code joints} is true) or {@code WEIGHTS_0}
     * (float, or normalized ubyte/ushort/byte/short decoded to 0..1;
     * non-normalized integers are taken at face value).
     */
    private static float[] readVec4Numeric(int accessorIndex, boolean joints, List<AccessorInfo> accessors,
                                           List<BufferViewInfo> views, ByteBuffer bin, String src) {
        AccessorInfo acc = accessorAt(accessorIndex, accessors, src);
        String label = joints ? "JOINTS_0" : "WEIGHTS_0";
        if (!"VEC4".equals(acc.type())) {
            throw new IllegalArgumentException(src + ": " + label + " accessor " + accessorIndex
                    + " expected VEC4, got " + acc.type());
        }
        if (joints && acc.componentType() != 5121 && acc.componentType() != 5123) {
            throw new IllegalArgumentException(src + ": JOINTS_0 accessor " + accessorIndex
                    + " componentType " + acc.componentType()
                    + " unsupported (expected 5121 unsigned byte or 5123 unsigned short)");
        }
        BufferViewInfo view = viewFor(acc, accessorIndex, views, src);
        int compBytes = componentSize(acc.componentType(), src, accessorIndex);
        int elementBytes = 4 * compBytes;
        int stride = view.byteStride() > 0 ? view.byteStride() : elementBytes;
        int base0 = view.byteOffset() + acc.byteOffset();
        float[] out = new float[acc.count() * 4];
        for (int i = 0; i < acc.count(); i++) {
            int base = base0 + i * stride;
            requireRange(base, elementBytes, bin.capacity(), src, accessorIndex);
            for (int c = 0; c < 4; c++) {
                int at = base + c * compBytes;
                out[i * 4 + c] = switch (acc.componentType()) {
                    case 5126 -> bin.getFloat(at); // FLOAT
                    case 5121 -> { // UNSIGNED_BYTE
                        int v = bin.get(at) & 0xFF;
                        yield joints || !acc.normalized() ? (float) v : v / 255f;
                    }
                    case 5123 -> { // UNSIGNED_SHORT
                        int v = bin.getShort(at) & 0xFFFF;
                        yield joints || !acc.normalized() ? (float) v : v / 65535f;
                    }
                    case 5120 -> { // BYTE (weights only, normalized per spec)
                        int v = bin.get(at);
                        yield joints ? (float) v : (!acc.normalized() ? (float) v : Math.max(v / 127f, -1f));
                    }
                    case 5122 -> { // SHORT (weights only, normalized per spec)
                        int v = bin.getShort(at);
                        yield joints ? (float) v : (!acc.normalized() ? (float) v : Math.max(v / 32767f, -1f));
                    }
                    default -> throw new IllegalArgumentException(src + ": " + label + " accessor "
                            + accessorIndex + " unsupported componentType " + acc.componentType());
                };
            }
        }
        return out;
    }

    /** Reads a MAT4 float accessor (inverse-bind matrices), preserving column-major order. */
    private static float[] readMat4Accessor(int accessorIndex, List<AccessorInfo> accessors,
                                            List<BufferViewInfo> views, ByteBuffer bin, String src) {
        AccessorInfo acc = accessorAt(accessorIndex, accessors, src);
        if (!"MAT4".equals(acc.type())) {
            throw new IllegalArgumentException(src + ": inverseBindMatrices accessor " + accessorIndex
                    + " expected MAT4, got " + acc.type());
        }
        if (acc.componentType() != 5126) {
            throw new IllegalArgumentException(src + ": inverseBindMatrices accessor " + accessorIndex
                    + " componentType " + acc.componentType() + " unsupported (expected 5126 float)");
        }
        BufferViewInfo view = viewFor(acc, accessorIndex, views, src);
        int elementBytes = 16 * Float.BYTES;
        int stride = view.byteStride() > 0 ? view.byteStride() : elementBytes;
        int base0 = view.byteOffset() + acc.byteOffset();
        float[] out = new float[acc.count() * 16];
        for (int i = 0; i < acc.count(); i++) {
            int base = base0 + i * stride;
            requireRange(base, elementBytes, bin.capacity(), src, accessorIndex);
            for (int k = 0; k < 16; k++) {
                out[i * 16 + k] = bin.getFloat(base + k * Float.BYTES);
            }
        }
        return out;
    }

    private static int[] readIndexAccessor(int accessorIndex, List<AccessorInfo> accessors,
                                           List<BufferViewInfo> views, ByteBuffer bin, String src) {
        AccessorInfo acc = accessorAt(accessorIndex, accessors, src);
        if (!"SCALAR".equals(acc.type())) {
            throw new IllegalArgumentException(src + ": index accessor " + accessorIndex
                    + " expected SCALAR, got " + acc.type());
        }
        BufferViewInfo view = viewFor(acc, accessorIndex, views, src);
        int elementBytes = componentSize(acc.componentType(), src, accessorIndex);
        int stride = view.byteStride() > 0 ? view.byteStride() : elementBytes;
        int base0 = view.byteOffset() + acc.byteOffset();
        int[] out = new int[acc.count()];
        for (int i = 0; i < acc.count(); i++) {
            int base = base0 + i * stride;
            requireRange(base, elementBytes, bin.capacity(), src, accessorIndex);
            out[i] = switch (acc.componentType()) {
                case 5121 -> bin.get(base) & 0xFF;            // UNSIGNED_BYTE
                case 5123 -> bin.getShort(base) & 0xFFFF;     // UNSIGNED_SHORT
                case 5125 -> bin.getInt(base);                // UNSIGNED_INT
                default -> throw new IllegalArgumentException(src + ": index accessor " + accessorIndex
                        + " componentType " + acc.componentType() + " unsupported (expected 5121/5123/5125)");
            };
            if (out[i] < 0) {
                throw new IllegalArgumentException(src + ": index accessor " + accessorIndex
                        + " index " + out[i] + " out of int range at " + i);
            }
        }
        return out;
    }

    private static int componentSize(int componentType, String src, int accessorIndex) {
        return switch (componentType) {
            case 5120, 5121 -> 1; // BYTE, UNSIGNED_BYTE
            case 5122, 5123 -> 2; // SHORT, UNSIGNED_SHORT
            case 5125, 5126 -> 4; // UNSIGNED_INT, FLOAT
            default -> throw new IllegalArgumentException(src + ": accessor " + accessorIndex
                    + " unsupported componentType " + componentType);
        };
    }

    private static AccessorInfo accessorAt(int index, List<AccessorInfo> accessors, String src) {
        if (index < 0 || index >= accessors.size()) {
            throw new IllegalArgumentException(src + ": accessor index " + index
                    + " out of range (0.." + (accessors.size() - 1) + ")");
        }
        return accessors.get(index);
    }

    private static BufferViewInfo viewFor(AccessorInfo acc, int accessorIndex,
                                          List<BufferViewInfo> views, String src) {
        int idx = acc.bufferView();
        if (idx < 0 || idx >= views.size()) {
            throw new IllegalArgumentException(src + ": accessor " + accessorIndex
                    + " bufferView " + idx + " out of range (0.." + (views.size() - 1) + ")");
        }
        BufferViewInfo view = views.get(idx);
        if (view.buffer() != 0) {
            throw new IllegalArgumentException(src + ": accessor " + accessorIndex
                    + " uses buffer " + view.buffer() + " (only embedded BIN buffer 0 supported in v1)");
        }
        return view;
    }

    private static void requireRange(int base, int length, int capacity, String src, int accessorIndex) {
        if (base < 0 || length < 0 || base + length > capacity) {
            throw new IllegalArgumentException(src + ": accessor " + accessorIndex
                    + " byte range [" + base + ", " + (base + length) + ") outside BIN buffer (" + capacity + ")");
        }
    }

    private static int[] sequentialIndices(int vertexCount) {
        int[] indices = new int[vertexCount];
        for (int i = 0; i < vertexCount; i++) {
            indices[i] = i;
        }
        return indices;
    }

    // ------------------------------------------------------------------ merging

    private static float[] mergeFloats(List<float[]> chunks) {
        int total = 0;
        for (float[] c : chunks) {
            total += c.length;
        }
        float[] out = new float[total];
        int pos = 0;
        for (float[] c : chunks) {
            System.arraycopy(c, 0, out, pos, c.length);
            pos += c.length;
        }
        return out;
    }

    private static int[] mergeInts(List<int[]> chunks) {
        int total = 0;
        for (int[] c : chunks) {
            total += c.length;
        }
        int[] out = new int[total];
        int pos = 0;
        for (int[] c : chunks) {
            System.arraycopy(c, 0, out, pos, c.length);
            pos += c.length;
        }
        return out;
    }

    // ------------------------------------------------------------------ minimal JSON extraction
    // String/regex ops only (no JSON library): bracket-matching that respects
    // string literals, top-level object splitting, and typed field regexes.
    // Sufficient for exporter-produced glTF JSON; not a general JSON parser.

    /** Returns the contents inside the bracketed array for {@code "key":[...]} at top level, or null. */
    private static String extractArray(String json, String key) {
        int keyIdx = json.indexOf("\"" + key + "\"");
        if (keyIdx < 0) {
            return null;
        }
        int colon = json.indexOf(':', keyIdx + key.length() + 2);
        if (colon < 0) {
            return null;
        }
        int open = json.indexOf('[', colon);
        if (open < 0) {
            return null;
        }
        int close = findMatching(json, open, '[', ']');
        if (close < 0) {
            return null;
        }
        return json.substring(open + 1, close);
    }

    /**
     * Like {@link #extractArray} but only matches a key at the top level of
     * the root object. Needed for arrays whose key also occurs nested
     * earlier in exporter JSON — notably {@code "nodes"}, which first
     * appears inside {@code "scenes":[{"nodes":[<root>]}]} before the real
     * top-level {@code "nodes":[...]} array.
     */
    private static String extractTopArray(String json, String key) {
        int depth = 0;
        int i = 0;
        int n = json.length();
        while (i < n) {
            char c = json.charAt(i);
            if (c == '"') {
                int start = i + 1;
                int j = start;
                boolean escaped = false;
                while (j < n) {
                    char d = json.charAt(j);
                    if (escaped) {
                        escaped = false;
                    } else if (d == '\\') {
                        escaped = true;
                    } else if (d == '"') {
                        break;
                    }
                    j++;
                }
                if (j >= n) {
                    return null;
                }
                if (depth == 1 && json.substring(start, j).equals(key)) {
                    int k = j + 1;
                    while (k < n && Character.isWhitespace(json.charAt(k))) {
                        k++;
                    }
                    if (k >= n || json.charAt(k) != ':') {
                        return null;
                    }
                    k++;
                    while (k < n && Character.isWhitespace(json.charAt(k))) {
                        k++;
                    }
                    if (k >= n || json.charAt(k) != '[') {
                        return null;
                    }
                    int close = findMatching(json, k, '[', ']');
                    return close < 0 ? null : json.substring(k + 1, close);
                }
                i = j + 1;
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
            }
            i++;
        }
        return null;
    }

    /** Returns the {@code {...}} object for {@code "key":{...}} inside {@code obj}, or null. */
    private static String extractObjectField(String obj, String key) {
        int keyIdx = obj.indexOf("\"" + key + "\"");
        if (keyIdx < 0) {
            return null;
        }
        int open = obj.indexOf('{', keyIdx + key.length() + 2);
        if (open < 0) {
            return null;
        }
        int close = findMatching(obj, open, '{', '}');
        return close < 0 ? null : obj.substring(open, close + 1);
    }

    /** Splits array contents into its top-level {@code {...}} objects (as substrings). */
    private static List<String> splitObjects(String arrayContents) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < arrayContents.length()) {
            if (arrayContents.charAt(i) == '{') {
                int close = findMatching(arrayContents, i, '{', '}');
                if (close < 0) {
                    break;
                }
                out.add(arrayContents.substring(i, close + 1));
                i = close + 1;
            } else {
                i++;
            }
        }
        return out;
    }

    /** Index of the bracket matching the opening bracket at {@code openIdx}, respecting strings. */
    private static int findMatching(String s, int openIdx, char open, char close) {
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

    private static int intField(String obj, String key, int defaultValue) {
        if (obj == null) {
            return defaultValue;
        }
        Matcher m = Pattern.compile(String.format(INT_FIELD.pattern(), Pattern.quote(key))).matcher(obj);
        return m.find() ? Integer.parseInt(m.group(1)) : defaultValue;
    }

    private static String stringField(String obj, String key) {
        if (obj == null) {
            return null;
        }
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"").matcher(obj);
        return m.find() ? m.group(1) : null;
    }

    /** Parses {@code "key":[<numbers>]} inside {@code obj}, or null when absent. */
    private static float[] floatArrayField(String obj, String key) {
        if (obj == null) {
            return null;
        }
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\\[([^\\]]*)\\]").matcher(obj);
        if (!m.find()) {
            return null;
        }
        String inside = m.group(1).trim();
        if (inside.isEmpty()) {
            return new float[0];
        }
        String[] parts = inside.split(",");
        float[] out = new float[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = Float.parseFloat(parts[i].trim());
        }
        return out;
    }

    /** Parses {@code "key":[<ints>]} inside {@code obj}, or null when absent. */
    private static int[] intArrayField(String obj, String key) {
        if (obj == null) {
            return null;
        }
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\\[([^\\]]*)\\]").matcher(obj);
        if (!m.find()) {
            return null;
        }
        String inside = m.group(1).trim();
        if (inside.isEmpty()) {
            return new int[0];
        }
        String[] parts = inside.split(",");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = Integer.parseInt(parts[i].trim());
        }
        return out;
    }

    /** Parses a scalar {@code "key":<number>} (int/float/exponent) inside {@code obj}, or null when absent. */
    private static Float floatField(String obj, String key) {
        if (obj == null) {
            return null;
        }
        Matcher m = Pattern.compile("\"" + Pattern.quote(key)
                + "\"\\s*:\\s*(-?\\d+(?:\\.\\d*)?(?:[eE][+-]?\\d+)?)").matcher(obj);
        return m.find() ? Float.parseFloat(m.group(1)) : null;
    }

    private static boolean boolField(String obj, String key, boolean defaultValue) {
        if (obj == null) {
            return defaultValue;
        }
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(true|false)").matcher(obj);
        return m.find() ? Boolean.parseBoolean(m.group(1)) : defaultValue;
    }

    /**
     * Finds the primitive's {@code "indices"} accessor. Searched after the
     * attributes block so morph-target {@code POSITION} entries (in
     * {@code targets}, after indices in well-formed exporters) cannot be
     * mistaken for it; falls back to a whole-object search.
     */
    private static int indicesField(String primObj, String attributesBlock) {
        int after = attributesBlock != null ? primObj.indexOf(attributesBlock) + attributesBlock.length() : 0;
        Matcher m = INDEX_FIELD.matcher(primObj);
        if (m.find(after)) {
            return Integer.parseInt(m.group(1));
        }
        m.reset();
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }
}
