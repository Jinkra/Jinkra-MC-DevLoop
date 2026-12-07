package dev.mcdevloop.common.mixin;

import com.mojang.blaze3d.platform.Window;
import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 后台启动（-Ddevloop.background=true）：创建窗口时不获取焦点、不切到前台。
 * NeoForge / Forge 会接管窗口创建（早期加载窗口），原版的 glfwCreateWindow 调用不在此类中，
 * 因此注入点设为可选（require = 0）；“不锁鼠标”由 MouseHandlerMixin 在所有平台保证。
 */
@Mixin(Window.class)
public abstract class WindowMixin {
    @Inject(method = "<init>", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/glfw/GLFW;glfwCreateWindow(IILjava/lang/CharSequence;JJ)J", remap = false), require = 0)
    private void devloop$noFocusOnCreate(CallbackInfo ci) {
        if (Boolean.getBoolean("devloop.background")) {
            GLFW.glfwWindowHint(GLFW.GLFW_FOCUSED, GLFW.GLFW_FALSE);
            GLFW.glfwWindowHint(GLFW.GLFW_FOCUS_ON_SHOW, GLFW.GLFW_FALSE);
        }
    }
}
