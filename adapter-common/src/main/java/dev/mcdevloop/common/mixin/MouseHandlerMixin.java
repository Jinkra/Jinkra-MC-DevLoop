package dev.mcdevloop.common.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 后台启动时，在用户亲自点击游戏窗口之前绝不锁定鼠标（自动进世界、关闭暂停菜单都不会抢鼠标）。
 */
@Mixin(MouseHandler.class)
public abstract class MouseHandlerMixin {
    @Shadow @Final private Minecraft minecraft;

    @Inject(method = "grabMouse", at = @At("HEAD"), cancellable = true)
    private void devloop$dontGrabInBackground(CallbackInfo ci) {
        if (Boolean.getBoolean("devloop.background")
                && (!this.minecraft.isWindowActive() || !dev.mcdevloop.common.DevLoopClientCommon.userEngaged)) {
            ci.cancel();
        }
    }

    /** 用户在游戏窗口里按下鼠标，视为“开始亲自操作”，之后恢复正常的鼠标锁定。 */
    @Inject(method = "onPress", at = @At("HEAD"))
    private void devloop$userClicked(long window, int button, int action, int mods, CallbackInfo ci) {
        if (action == 1 && this.minecraft.isWindowActive()) dev.mcdevloop.common.DevLoopClientCommon.userEngaged = true;
    }
}
