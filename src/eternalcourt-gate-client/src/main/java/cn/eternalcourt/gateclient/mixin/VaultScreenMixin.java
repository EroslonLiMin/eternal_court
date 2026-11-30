package cn.eternalcourt.gateclient.mixin;

import cn.eternalcourt.gateclient.VaultClient;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(MinecraftClient.class)
abstract class VaultScreenMixin {
    @ModifyVariable(method = "setScreen", at = @At("HEAD"), argsOnly = true)
    private Screen eternalcourt$decorateVault(Screen screen) {
        return VaultClient.decorate(screen);
    }
}
