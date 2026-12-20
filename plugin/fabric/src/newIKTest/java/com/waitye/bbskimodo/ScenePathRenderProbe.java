package com.waitye.bbskimodo;

import com.mojang.blaze3d.systems.RenderSystem;
import java.lang.reflect.Proxy;
import mchorse.bbs_mod.ui.film.UIFilmPanel;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.loader.api.FabricLoader;
import org.joml.Matrix4f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;

/** Real shader/depth buffer probe in the disposable client; no world or visual claim. */
public final class ScenePathRenderProbe {
    public static void run(UIFilmPanel panel) throws Exception {
        var mapping = FabricLoader.getInstance().getMappingResolver();
        Object camera = Class.forName(mapping.mapClassName("intermediary", "net.minecraft.class_4184")).getConstructor().newInstance();
        Object matrices = Class.forName(mapping.mapClassName("intermediary", "net.minecraft.class_4587")).getConstructor().newInstance();
        var context = (WorldRenderContext)Proxy.newProxyInstance(WorldRenderContext.class.getClassLoader(), new Class<?>[]{WorldRenderContext.class},
            (proxy, method, args) -> switch (method.getName()) { case "camera" -> camera; case "matrixStack" -> matrices; default -> null; });
        // The legacy renderer is tested in isolation because the editor no longer registers it.
        var tool = new ScenePathTool(panel.getController());
        var route = KimodoControls.path(panel);
        route.enabled = true; route.frame = new Matrix4f(); route.actor = panel.replayEditor.getReplay();
        route.points.add(new ScenePath.Point(0, 0, 0));
        int framebuffer = GL11.glGetInteger(GL30.GL_FRAMEBUFFER_BINDING);
        int texture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int renderbuffer = GL11.glGetInteger(GL30.GL_RENDERBUFFER_BINDING);
        var viewport = BufferUtils.createIntBuffer(4); GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        Matrix4f projection = new Matrix4f(RenderSystem.getProjectionMatrix()), modelView = new Matrix4f(RenderSystem.getModelViewMatrix());
        boolean depth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST), cull = GL11.glIsEnabled(GL11.GL_CULL_FACE), write = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        int depthFunc = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
        var clear = BufferUtils.createFloatBuffer(4); GL11.glGetFloatv(GL11.GL_COLOR_CLEAR_VALUE, clear);
        double clearDepth = GL11.glGetDouble(GL11.GL_DEPTH_CLEAR_VALUE);
        int target = GL30.glGenFramebuffers(), color = GL11.glGenTextures(), depthBuffer = GL30.glGenRenderbuffers();
        try {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, target); GL11.glBindTexture(GL11.GL_TEXTURE_2D, color);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, 64, 64, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (java.nio.ByteBuffer)null);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, color, 0);
            GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, depthBuffer); GL30.glRenderbufferStorage(GL30.GL_RENDERBUFFER, GL30.GL_DEPTH_COMPONENT24, 64, 64);
            GL30.glFramebufferRenderbuffer(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL30.GL_RENDERBUFFER, depthBuffer);
            if (GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER) != GL30.GL_FRAMEBUFFER_COMPLETE) throw new AssertionError("Route probe framebuffer incomplete");
            GL11.glViewport(0, 0, 64, 64); RenderSystem.getProjectionMatrix().identity(); RenderSystem.getModelViewMatrix().identity();
            GL11.glClearColor(0, 0, 0, 1); GL11.glDepthFunc(GL11.GL_LEQUAL);
            for (int foreground = 0; foreground <= 1; foreground++) {
                RenderSystem.depthMask(true); GL11.glClearDepth(foreground); GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);
                RenderSystem.disableDepthTest(); RenderSystem.enableCull(); RenderSystem.depthMask(false);
                tool.renderTool(context);
                if (GL11.glIsEnabled(GL11.GL_DEPTH_TEST) || !GL11.glIsEnabled(GL11.GL_CULL_FACE) || GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK))
                    throw new AssertionError("Route did not restore incoming render state: depth=" + GL11.glIsEnabled(GL11.GL_DEPTH_TEST)
                        + ", cull=" + GL11.glIsEnabled(GL11.GL_CULL_FACE) + ", write=" + GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK));
                var pixel = BufferUtils.createByteBuffer(4); GL11.glReadPixels(32, 35, 1, 1, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixel);
                int red = Byte.toUnsignedInt(pixel.get(0));
                if (foreground == 0 ? red != 0 : red < 200) throw new AssertionError("Route depth occlusion failed: depth=" + foreground + ", red=" + red);
            }
            System.out.println("BBS_KIMODO_NEW_IK_ROUTE_DEPTH_OK 4");
        } finally {
            route.reset(); route.enabled = false;
            RenderSystem.getProjectionMatrix().set(projection); RenderSystem.getModelViewMatrix().set(modelView);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, framebuffer); GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture); GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, renderbuffer);
            GL11.glViewport(viewport.get(0), viewport.get(1), viewport.get(2), viewport.get(3));
            GL11.glDepthFunc(depthFunc); GL11.glClearDepth(clearDepth); GL11.glClearColor(clear.get(0), clear.get(1), clear.get(2), clear.get(3));
            RenderSystem.depthMask(write); if (depth) RenderSystem.enableDepthTest(); else RenderSystem.disableDepthTest();
            if (cull) RenderSystem.enableCull(); else RenderSystem.disableCull();
            GL30.glDeleteFramebuffers(target); GL30.glDeleteRenderbuffers(depthBuffer); GL11.glDeleteTextures(color);
        }
    }
}
