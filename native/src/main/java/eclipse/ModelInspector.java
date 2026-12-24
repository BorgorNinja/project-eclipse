package eclipse;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL30.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.stream.Stream;
import org.lwjgl.stb.STBImageWrite;
import org.lwjgl.system.MemoryUtil;

/**
 * Offscreen OpenGL visual-inspection harness for Project Eclipse human models.
 *
 * <p>Invoked via {@code --inspect [outDir]} on {@link Main}: reuses the exact
 * game loader, texture uploader, skeleton/animation player, model matrices, and
 * {@link Renderer} shaders to render live-game, bind-pose, animated-state, and
 * alternate-character close-ups into an offscreen FBO and save PNG frames
 * directly via {@code glReadPixels} + {@link STBImageWrite}.</p>
 */
final class ModelInspector {

    private static final int WIDTH = Main.WINDOW_WIDTH;
    private static final int HEIGHT = Main.WINDOW_HEIGHT;

    private ModelInspector() {
    }

    static void run(Main main, String outDirArg) {
        Path outDir = Paths.get(outDirArg != null && !outDirArg.isBlank()
                ? outDirArg
                : "build/inspect").toAbsolutePath();
        try {
            Files.createDirectories(outDir);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to create inspect output dir " + outDir, e);
        }

        int fbo = 0;
        int colorRbo = 0;
        int depthStencilRbo = 0;
        ByteBuffer pixels = null;
        StringBuilder report = new StringBuilder();
        try {
            fbo = glGenFramebuffers();
            glBindFramebuffer(GL_FRAMEBUFFER, fbo);

            colorRbo = glGenRenderbuffers();
            glBindRenderbuffer(GL_RENDERBUFFER, colorRbo);
            glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, WIDTH, HEIGHT);
            glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, colorRbo);

            depthStencilRbo = glGenRenderbuffers();
            glBindRenderbuffer(GL_RENDERBUFFER, depthStencilRbo);
            glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH24_STENCIL8, WIDTH, HEIGHT);
            glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_RENDERBUFFER, depthStencilRbo);

            int status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
            if (status != GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("Inspect FBO incomplete: 0x" + Integer.toHexString(status));
            }

            main.framebufferWidth = WIDTH;
            main.framebufferHeight = HEIGHT;
            glViewport(0, 0, WIDTH, HEIGHT);
            pixels = MemoryUtil.memAlloc(WIDTH * HEIGHT * 4);

            captureLiveGameFrame(main, fbo, outDir, pixels, report);
            captureDefaultModelSuite(main, fbo, outDir, pixels, report);
            captureOtherHumanModels(main, fbo, outDir, pixels, report);

            Path reportPath = outDir.resolve("report.txt");
            Files.writeString(reportPath, report.toString(), StandardCharsets.UTF_8);
            System.out.println("[ModelInspector] Wrote inspection captures and report to " + outDir);
        } catch (IOException e) {
            throw new IllegalStateException("Failed writing inspection output to " + outDir, e);
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            if (pixels != null) {
                MemoryUtil.memFree(pixels);
            }
            if (depthStencilRbo != 0) {
                glDeleteRenderbuffers(depthStencilRbo);
            }
            if (colorRbo != 0) {
                glDeleteRenderbuffers(colorRbo);
            }
            if (fbo != 0) {
                glDeleteFramebuffers(fbo);
            }
        }
    }

    private static void captureLiveGameFrame(Main main, int fbo, Path outDir,
                                             ByteBuffer pixels, StringBuilder report) {
        if (main.player == null || main.bots == null) {
            return;
        }
        main.player.x = 0.0f;
        main.player.y = Player.EYE_HEIGHT;
        main.player.z = 0.0f;
        main.player.yaw = 0.0f;
        main.player.pitch = -0.10f;

        float[] playerPos = {main.player.x, main.player.y - 0.83f, main.player.z};
        main.bots.reset();
        main.bots.spawnNextWave(playerPos);
        for (int i = 0; i < 45; i++) {
            main.bots.update(Main.FIXED_DT, playerPos, null);
        }
        if (!main.bots.bots().isEmpty()) {
            Bots.Bot lead = main.bots.bots().get(0);
            lead.x = 0.0f;
            lead.y = Bots.BOT_HEIGHT * 0.5f;
            lead.z = -2.6f;
        }
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glViewport(0, 0, WIDTH, HEIGHT);
        boolean depthBeforeF1 = glIsEnabled(GL_DEPTH_TEST);
        main.render();
        boolean depthAfterF1 = glIsEnabled(GL_DEPTH_TEST);
        saveFboPng(fbo, outDir.resolve("00a_live_game_frame1.png"), pixels);

        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glViewport(0, 0, WIDTH, HEIGHT);
        main.render();
        boolean depthAfterF2 = glIsEnabled(GL_DEPTH_TEST);
        saveFboPng(fbo, outDir.resolve("00b_live_game_frame2.png"), pixels);

        report.append("00_live_game: wave=").append(main.bots.waveNumber())
                .append(" bots=").append(main.bots.aliveCount())
                .append(" depthTest(beforeF1=").append(depthBeforeF1)
                .append(", afterF1=").append(depthAfterF1)
                .append(", afterF2=").append(depthAfterF2).append(")\n");
    }

    private static void captureDefaultModelSuite(Main main, int fbo, Path outDir,
                                                 ByteBuffer pixels, StringBuilder report) {
        if (main.botMesh == null) {
            report.append("Default botMesh is null!\n");
            return;
        }
        report.append("Default botMesh: skinned=").append(main.botMesh.skinned)
                .append(" human=").append(main.botMeshIsHuman)
                .append(" doubleSided=").append(main.botMesh.isDoubleSided())
                .append(" alphaCutoff=").append(main.botMesh.getAlphaCutoff())
                .append(" botTextureId=").append(main.botTextureId)
                .append(" joints=").append(main.skeletonTemplate != null ? main.skeletonTemplate.jointCount() : 0)
                .append(" clips=").append(main.animationPlayer != null ? main.animationPlayer.clipCount() : 0)
                .append('\n');

        Bots.Bot dummyBot = new Bots.Bot(1, 1, 0.0f, Bots.BOT_HEIGHT * 0.5f, 0.0f, 100.0f, 4.0f);
        Player frontTarget = new Player(0.0f, 3.0f);

        float[] proj = new float[16];
        float[] view = new float[16];
        float[] model = new float[16];
        float[] shadow = new float[16];
        Main.buildProjectionMatrix(proj, (float) WIDTH / (float) HEIGHT);
        float scale = main.skeletonTemplate != null ? 0.756f : 1.0f;
        float yawOffset = main.botMeshIsHuman ? (float) Math.PI : 0.0f;
        Main.buildBotModelMatrix(model, dummyBot, frontTarget, scale, yawOffset);
        Main.buildShadowBlobMatrix(shadow, dummyBot);

        // Static-shader bind comparison (no skinning).
        renderSingleModelFrame(fbo, proj, view, model, shadow,
                0.0f, 1.05f, 2.35f, 0.0f, 0.92f, 0.0f,
                main.botMesh, null, null, main.botTextureId, false, null, main.fistMesh);
        saveFboPng(fbo, outDir.resolve("01_knight_static_shader_front.png"), pixels);

        if (main.skeletonTemplate == null) {
            return;
        }

        Skeleton bindSkel = main.skeletonTemplate.instantiate();
        float[] bindJoints = new float[bindSkel.jointCount() * 16];
        bindSkel.computeJointMatrices(bindJoints);
        report.append("Bind joint matrix sanity: ")
                .append(describeJointMatrices(bindJoints))
                .append('\n');

        renderSingleModelFrame(fbo, proj, view, model, shadow,
                0.0f, 1.05f, 2.35f, 0.0f, 0.92f, 0.0f,
                main.botMesh, bindSkel, bindJoints, main.botTextureId, true, null, main.fistMesh);
        saveFboPng(fbo, outDir.resolve("02_knight_bind_front.png"), pixels);

        renderSingleModelFrame(fbo, proj, view, model, shadow,
                -1.55f, 1.15f, 1.95f, 0.0f, 0.92f, 0.0f,
                main.botMesh, bindSkel, bindJoints, main.botTextureId, true, null, main.fistMesh);
        saveFboPng(fbo, outDir.resolve("03_knight_bind_3q.png"), pixels);

        renderSingleModelFrame(fbo, proj, view, model, shadow,
                2.35f, 1.05f, 0.0f, 0.0f, 0.92f, 0.0f,
                main.botMesh, bindSkel, bindJoints, main.botTextureId, true, null, main.fistMesh);
        saveFboPng(fbo, outDir.resolve("04_knight_bind_side.png"), pixels);

        renderSingleModelFrame(fbo, proj, view, model, shadow,
                0.0f, 1.05f, -2.35f, 0.0f, 0.92f, 0.0f,
                main.botMesh, bindSkel, bindJoints, main.botTextureId, true, null, main.fistMesh);
        saveFboPng(fbo, outDir.resolve("05_knight_bind_back.png"), pixels);

        renderSingleModelFrame(fbo, proj, view, model, shadow,
                0.22f, 1.48f, 0.95f, 0.0f, 1.38f, 0.0f,
                main.botMesh, bindSkel, bindJoints, main.botTextureId, true, null, main.fistMesh);
        saveFboPng(fbo, outDir.resolve("06_knight_bind_head.png"), pixels);

        // Pose suite through Main.applyAnimState
        renderPose(main, fbo, proj, view, model, shadow, main.botMesh, main.skeletonTemplate,
                main.animationPlayer, main.botTextureId, AnimationPlayer.STATE_IDLE, 0.40f, 0.0f,
                0.0f, 1.05f, 2.35f, 0.0f, 0.92f, 0.0f, outDir.resolve("07_knight_idle_front.png"), pixels, report);
        renderPose(main, fbo, proj, view, model, shadow, main.botMesh, main.skeletonTemplate,
                main.animationPlayer, main.botTextureId, AnimationPlayer.STATE_IDLE, 0.40f, 0.0f,
                0.22f, 1.48f, 0.95f, 0.0f, 1.38f, 0.0f, outDir.resolve("08_knight_idle_head.png"), pixels, report);
        renderPose(main, fbo, proj, view, model, shadow, main.botMesh, main.skeletonTemplate,
                main.animationPlayer, main.botTextureId, AnimationPlayer.STATE_IDLE, 0.40f, 0.0f,
                -1.55f, 1.15f, 1.95f, 0.0f, 0.92f, 0.0f, outDir.resolve("09_knight_idle_3q.png"), pixels, report);
        renderPose(main, fbo, proj, view, model, shadow, main.botMesh, main.skeletonTemplate,
                main.animationPlayer, main.botTextureId, AnimationPlayer.STATE_WALK, 0.25f, 1.0f,
                -1.55f, 1.15f, 1.95f, 0.0f, 0.92f, 0.0f, outDir.resolve("10_knight_walk_3q.png"), pixels, report);
        renderPose(main, fbo, proj, view, model, shadow, main.botMesh, main.skeletonTemplate,
                main.animationPlayer, main.botTextureId, AnimationPlayer.STATE_RUN, 0.20f, 0.8f,
                -1.55f, 1.15f, 1.95f, 0.0f, 0.92f, 0.0f, outDir.resolve("11_knight_run_3q.png"), pixels, report);
        renderPose(main, fbo, proj, view, model, shadow, main.botMesh, main.skeletonTemplate,
                main.animationPlayer, main.botTextureId, AnimationPlayer.STATE_RUN, 0.20f, 0.8f,
                2.35f, 1.05f, 0.0f, 0.0f, 0.92f, 0.0f, outDir.resolve("12_knight_run_side.png"), pixels, report);
        renderPose(main, fbo, proj, view, model, shadow, main.botMesh, main.skeletonTemplate,
                main.animationPlayer, main.botTextureId, AnimationPlayer.STATE_MELEE, 0.50f, 0.0f,
                -1.55f, 1.15f, 1.95f, 0.0f, 0.92f, 0.0f, outDir.resolve("13_knight_melee_3q.png"), pixels, report);
        renderPose(main, fbo, proj, view, model, shadow, main.botMesh, main.skeletonTemplate,
                main.animationPlayer, main.botTextureId, AnimationPlayer.STATE_GUNFIRE, 0.15f, 0.0f,
                -1.55f, 1.15f, 1.95f, 0.0f, 0.92f, 0.0f, outDir.resolve("14_knight_gunfire_3q.png"), pixels, report);
        renderPose(main, fbo, proj, view, model, shadow, main.botMesh, main.skeletonTemplate,
                main.animationPlayer, main.botTextureId, AnimationPlayer.STATE_RELOAD, 0.50f, 0.0f,
                -1.55f, 1.15f, 1.95f, 0.0f, 0.92f, 0.0f, outDir.resolve("15_knight_reload_3q.png"), pixels, report);
        renderPose(main, fbo, proj, view, model, shadow, main.botMesh, main.skeletonTemplate,
                main.animationPlayer, main.botTextureId, AnimationPlayer.STATE_CROUCH, 0.50f, 0.0f,
                -1.55f, 1.15f, 1.95f, 0.0f, 0.92f, 0.0f, outDir.resolve("16_knight_crouch_3q.png"), pixels, report);
        renderPose(main, fbo, proj, view, model, shadow, main.botMesh, main.skeletonTemplate,
                main.animationPlayer, main.botTextureId, AnimationPlayer.STATE_HIT, 0.15f, 0.0f,
                -1.55f, 1.15f, 1.95f, 0.0f, 0.92f, 0.0f, outDir.resolve("17_knight_hit_3q.png"), pixels, report);
        renderPose(main, fbo, proj, view, model, shadow, main.botMesh, main.skeletonTemplate,
                main.animationPlayer, main.botTextureId, AnimationPlayer.STATE_DEATH, 0.60f, 0.0f,
                -1.55f, 1.15f, 1.95f, 0.0f, 0.65f, 0.0f, outDir.resolve("18_knight_death_3q.png"), pixels, report);

        // No-cull comparison to detect winding/backface-culling glitches
        boolean prevCull = Renderer.MESH_CULL_ENABLED;
        Renderer.MESH_CULL_ENABLED = false;
        try {
            renderPose(main, fbo, proj, view, model, shadow, main.botMesh, main.skeletonTemplate,
                    main.animationPlayer, main.botTextureId, AnimationPlayer.STATE_IDLE, 0.40f, 0.0f,
                    -1.55f, 1.15f, 1.95f, 0.0f, 0.92f, 0.0f, outDir.resolve("25_knight_idle_nocull_3q.png"), pixels, report);
        } finally {
            Renderer.MESH_CULL_ENABLED = prevCull;
        }
    }

    private static void captureOtherHumanModels(Main main, int fbo, Path outDir,
                                                ByteBuffer pixels, StringBuilder report) {
        String assetsDir = System.getProperty("eclipse.assetsDir");
        Path humanRoot = (assetsDir != null && !assetsDir.isBlank())
                ? Paths.get(assetsDir, "humans-cc0")
                : Paths.get("../assets/humans-cc0");
        if (!Files.isDirectory(humanRoot)) {
            return;
        }
        String[] others = {"Barbarian.glb", "Mage.glb", "Rogue.glb", "Rogue_Hooded.glb"};
        float[] proj = new float[16];
        float[] view = new float[16];
        float[] model = new float[16];
        float[] shadow = new float[16];
        Main.buildProjectionMatrix(proj, (float) WIDTH / (float) HEIGHT);
        Bots.Bot dummyBot = new Bots.Bot(1, 1, 0.0f, Bots.BOT_HEIGHT * 0.5f, 0.0f, 100.0f, 4.0f);
        Player frontTarget = new Player(0.0f, 3.0f);
        Main.buildBotModelMatrix(model, dummyBot, frontTarget, 0.756f, (float) Math.PI);
        Main.buildShadowBlobMatrix(shadow, dummyBot);

        int idx = 19;
        for (String fileName : others) {
            Path glb = findFile(humanRoot, fileName);
            if (glb == null) {
                continue;
            }
            Renderer.Mesh mesh = null;
            int texId = 0;
            try {
                GlbLoader.SkinnedModel loaded = GlbLoader.loadSkinnedModel(glb.toString());
                if (loaded == null || loaded.mesh() == null || loaded.skeleton() == null) {
                    continue;
                }
                mesh = loaded.mesh();
                Skeleton template = loaded.skeleton();
                texId = Main.uploadBotBaseColorTexture(
                        loaded.hasBaseColorPng() ? loaded.baseColorPng() : null, glb);
                AnimationPlayer anim = Main.buildAnimationPlayer(glb, template);
                String stem = fileName.replace(".glb", "").toLowerCase(Locale.ROOT);
                renderPoseWith(anim, fbo, proj, view, model, shadow, mesh, template, texId,
                        AnimationPlayer.STATE_IDLE, 0.40f, 0.0f,
                        -1.55f, 1.15f, 1.95f, 0.0f, 0.92f, 0.0f,
                        outDir.resolve(String.format("%02d_%s_idle_3q.png", idx++, stem)),
                        pixels, report, main.fistMesh);
                if ("Barbarian.glb".equals(fileName) || "Rogue.glb".equals(fileName)) {
                    renderPoseWith(anim, fbo, proj, view, model, shadow, mesh, template, texId,
                            AnimationPlayer.STATE_RUN, 0.20f, 0.8f,
                            -1.55f, 1.15f, 1.95f, 0.0f, 0.92f, 0.0f,
                            outDir.resolve(String.format("%02d_%s_run_3q.png", idx++, stem)),
                            pixels, report, main.fistMesh);
                }
            } catch (IOException | RuntimeException e) {
                report.append("Failed to inspect ").append(fileName).append(": ").append(e.getMessage()).append('\n');
            } finally {
                if (texId != 0) {
                    glDeleteTextures(texId);
                }
                if (mesh != null) {
                    mesh.close();
                }
            }
        }
    }

    private static Path findFile(Path root, String fileName) {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().equalsIgnoreCase(fileName))
                    .sorted(Comparator.comparing(Path::toString))
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    private static void renderPose(Main main, int fbo, float[] proj, float[] view, float[] model, float[] shadow,
                                   Renderer.Mesh mesh, Skeleton template, AnimationPlayer anim, int texId,
                                   String state, float time, float speedNorm,
                                   float eyeX, float eyeY, float eyeZ,
                                   float targetX, float targetY, float targetZ,
                                   Path outPng, ByteBuffer pixels, StringBuilder report) {
        Skeleton skel = template.instantiate();
        main.applyAnimState(state, time, speedNorm, skel);
        float[] joints = new float[skel.jointCount() * 16];
        skel.computeJointMatrices(joints);
        String gunState = (AnimationPlayer.STATE_GUNFIRE.equals(state)
                || AnimationPlayer.STATE_RELOAD.equals(state)
                || AnimationPlayer.STATE_CROUCH.equals(state)) ? state : null;
        renderSingleModelFrame(fbo, proj, view, model, shadow,
                eyeX, eyeY, eyeZ, targetX, targetY, targetZ,
                mesh, skel, joints, texId, true, gunState, main.fistMesh);
        saveFboPng(fbo, outPng, pixels);
        report.append(outPng.getFileName())
                .append(" state=").append(state)
                .append(" t=").append(time)
                .append(' ').append(describeJointMatrices(joints))
                .append('\n');
    }

    private static void renderPoseWith(AnimationPlayer anim, int fbo, float[] proj, float[] view, float[] model, float[] shadow,
                                       Renderer.Mesh mesh, Skeleton template, int texId,
                                       String state, float time, float speedNorm,
                                       float eyeX, float eyeY, float eyeZ,
                                       float targetX, float targetY, float targetZ,
                                       Path outPng, ByteBuffer pixels, StringBuilder report,
                                       Renderer.Mesh fistMesh) {
        Skeleton skel = template.instantiate();
        Main.applyAnimStateWithPlayer(anim, state, time, speedNorm, skel);
        float[] joints = new float[skel.jointCount() * 16];
        skel.computeJointMatrices(joints);
        renderSingleModelFrame(fbo, proj, view, model, shadow,
                eyeX, eyeY, eyeZ, targetX, targetY, targetZ,
                mesh, skel, joints, texId, true, null, fistMesh);
        saveFboPng(fbo, outPng, pixels);
        report.append(outPng.getFileName())
                .append(" state=").append(state)
                .append(" t=").append(time)
                .append(' ').append(describeJointMatrices(joints))
                .append('\n');
    }

    private static void renderSingleModelFrame(int fbo, float[] proj, float[] view, float[] model, float[] shadow,
                                               float eyeX, float eyeY, float eyeZ,
                                               float targetX, float targetY, float targetZ,
                                               Renderer.Mesh mesh, Skeleton skel, float[] joints, int texId,
                                               boolean skinned, String gunState, Renderer.Mesh fistMesh) {
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glViewport(0, 0, WIDTH, HEIGHT);
        glEnable(GL_DEPTH_TEST);
        glDepthMask(true);
        glClearColor(0.14f, 0.17f, 0.22f, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT | GL_STENCIL_BUFFER_BIT);

        buildLookAt(view, eyeX, eyeY, eyeZ, targetX, targetY, targetZ);
        Renderer.setProjectionMatrix(proj);
        Renderer.setViewMatrix(view);
        Renderer.renderGroundGrid();
        Renderer.renderShadowBlob(shadow);

        Renderer.setActiveTexture(texId);
        if (skinned && skel != null && joints != null) {
            Renderer.renderSkinned(mesh, skel, joints, model, 1.0f, 1.0f, 1.0f);
        } else {
            Renderer.render(mesh, model, 1.0f, 1.0f, 1.0f);
        }
        if (gunState != null && fistMesh != null) {
            float[] handWorld = new float[16];
            float[] gunOffset = new float[16];
            float[] gunLocal = new float[16];
            float[] gunWorld = new float[16];
            Main.buildBotGunModelMatrix(skel, model, handWorld, gunOffset, gunLocal, gunWorld);
            Renderer.setActiveTexture(0);
            Renderer.render(fistMesh, gunWorld, 0.16f, 0.16f, 0.18f);
        }
        Renderer.setActiveTexture(0);
    }

    private static void saveFboPng(int fbo, Path outPng, ByteBuffer pixels) {
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glFinish();
        glPixelStorei(GL_PACK_ALIGNMENT, 1);
        glReadBuffer(GL_COLOR_ATTACHMENT0);
        pixels.clear();
        glReadPixels(0, 0, WIDTH, HEIGHT, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
        pixels.rewind();
        STBImageWrite.stbi_flip_vertically_on_write(true);
        boolean ok = STBImageWrite.stbi_write_png(outPng.toString(), WIDTH, HEIGHT, 4, pixels, WIDTH * 4);
        if (!ok) {
            throw new IllegalStateException("stbi_write_png failed for " + outPng);
        }
    }

    private static void buildLookAt(float[] m,
                                    float eyeX, float eyeY, float eyeZ,
                                    float targetX, float targetY, float targetZ) {
        float fx = targetX - eyeX;
        float fy = targetY - eyeY;
        float fz = targetZ - eyeZ;
        float flen = (float) Math.sqrt(fx * fx + fy * fy + fz * fz);
        if (flen > 1e-6f) {
            fx /= flen;
            fy /= flen;
            fz /= flen;
        }
        // right = normalize(forward x (0, 1, 0)) = (-fz, 0, fx)
        float rx = -fz;
        float ry = 0.0f;
        float rz = fx;
        float rlen = (float) Math.sqrt(rx * rx + rz * rz);
        if (rlen > 1e-6f) {
            rx /= rlen;
            rz /= rlen;
        } else {
            rx = 1.0f;
            rz = 0.0f;
        }
        // up = right x forward
        float ux = ry * fz - rz * fy;
        float uy = rz * fx - rx * fz;
        float uz = rx * fy - ry * fx;

        m[0] = rx;  m[1] = ux;  m[2] = -fx; m[3] = 0.0f;
        m[4] = ry;  m[5] = uy;  m[6] = -fy; m[7] = 0.0f;
        m[8] = rz;  m[9] = uz;  m[10] = -fz; m[11] = 0.0f;
        m[12] = -(rx * eyeX + ry * eyeY + rz * eyeZ);
        m[13] = -(ux * eyeX + uy * eyeY + uz * eyeZ);
        m[14] = fx * eyeX + fy * eyeY + fz * eyeZ;
        m[15] = 1.0f;
    }

    private static String describeJointMatrices(float[] joints) {
        int count = joints.length / 16;
        float maxIdDiff = 0.0f;
        int nonFinite = 0;
        for (int j = 0; j < count; j++) {
            int o = j * 16;
            for (int k = 0; k < 16; k++) {
                float v = joints[o + k];
                if (!Float.isFinite(v)) {
                    nonFinite++;
                    continue;
                }
                float expected = (k % 5 == 0) ? 1.0f : 0.0f;
                float diff = Math.abs(v - expected);
                if (diff > maxIdDiff) {
                    maxIdDiff = diff;
                }
            }
        }
        return String.format(Locale.ROOT, "joints=%d maxIdDiff=%.4f nonFinite=%d",
                count, maxIdDiff, nonFinite);
    }
}
