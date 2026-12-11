package dev.aicompanion.mixin;

import dev.aicompanion.HeldRenderer;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.renderer.entity.state.HumanoidRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Poses your arms (third person only) so you're visibly carrying him. */
@Mixin(HumanoidModel.class)
public abstract class HumanoidModelMixin {
	@Inject(method = "setupAnim(Lnet/minecraft/client/renderer/entity/state/HumanoidRenderState;)V", at = @At("TAIL"))
	private void aicompanion$carryPose(HumanoidRenderState state, CallbackInfo ci) {
		HeldRenderer.poseArms((HumanoidModel<?>) (Object) this, state);
	}
}
