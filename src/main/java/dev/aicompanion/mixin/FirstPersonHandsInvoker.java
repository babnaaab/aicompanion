package dev.aicompanion.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.FirstPersonHandsAndItemsRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import net.minecraft.world.entity.HumanoidArm;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Lets HeldRenderer draw the player's own arms with Minecraft's code (correct skin, sleeves, lighting). */
@Mixin(FirstPersonHandsAndItemsRenderer.class)
public interface FirstPersonHandsInvoker {
	@Invoker("renderMapHand")
	void aicompanion$renderMapHand(PoseStack poseStack, SubmitNodeCollector collector, int light, HumanoidArm arm, PlayerRenderState player);

	@Invoker("renderPlayerArm")
	void aicompanion$renderPlayerArm(PoseStack poseStack, SubmitNodeCollector collector, int light, float equipProgress, float swingProgress, HumanoidArm arm, PlayerRenderState player);
}
