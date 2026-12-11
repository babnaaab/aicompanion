package dev.aicompanion.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.aicompanion.HeldRenderer;
import net.minecraft.client.renderer.FirstPersonHandsAndItemsRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.FirstPersonHandsAndItemsRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Draws the companion in the player's hands in first person (purely visual, nothing is sent to the server). */
@Mixin(FirstPersonHandsAndItemsRenderer.class)
public abstract class FirstPersonHandsMixin {
	@Inject(method = "submitHandsWithItems", at = @At("HEAD"), cancellable = true)
	private void aicompanion$drawHeldCompanion(float partialTick, PoseStack poseStack, SubmitNodeCollector collector,
			PlayerRenderState player, FirstPersonHandsAndItemsRenderState state, CallbackInfo ci) {
		if (HeldRenderer.renderFirstPerson((FirstPersonHandsInvoker) (Object) this, poseStack, collector, player, state)) ci.cancel();
	}
}
