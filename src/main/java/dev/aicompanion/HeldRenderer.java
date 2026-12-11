package dev.aicompanion;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import dev.aicompanion.mixin.FirstPersonHandsInvoker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.entity.state.HumanoidRenderState;
import net.minecraft.client.renderer.state.level.FirstPersonHandsAndItemsRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.HumanoidArm;

/**
 * Draws the pup while you carry him: in first person in your off hand (like a totem, next to your tool),
 * and in third person by posing your off arm under him.
 * Everything here is visual and client-side only.
 */
public final class HeldRenderer {
	/** Render states of players who are carrying the pup right now (you, or the recorded you in a replay). */
	private static final java.util.Map<HumanoidRenderState, Pup.Hold> holding = new java.util.WeakHashMap<>();

	private HeldRenderer() { }

	public static void markAvatarState(net.minecraft.world.entity.Avatar avatar, AvatarRenderState state) {
		Pup.Hold h = Pup.Hold.NONE;
		if (FlashbackCompat.inReplay()) {
			// In a Flashback replay the recorded you is a separate player: pose whoever was holding him.
			h = ReplayCompanion.holdFor(avatar.getUUID());
		} else if (avatar == Minecraft.getInstance().player) {
			Pup m = AiCompanionClient.pup();
			if (m != null) h = m.holdMode();
		}
		if (h == Pup.Hold.NONE) holding.remove(state);
		else holding.put(state, h);
	}

	/** Returns true if the vanilla hand rendering should be skipped entirely. */
	public static boolean renderFirstPerson(FirstPersonHandsInvoker hands, PoseStack ps, SubmitNodeCollector collector,
			PlayerRenderState player, FirstPersonHandsAndItemsRenderState state) {
		Pup m = AiCompanionClient.pup();
		CompanionConfig cfg = AiCompanionClient.config();
		if (m == null || cfg == null || player.avatarRenderState == null || state.handRenderSelection == null) return false;
		Minecraft mc = Minecraft.getInstance();
		if (!m.isHeld()) return false;
		Pup.Hold mode = m.holdMode();
		float raise = m.holdRaise();
		Puppet puppet = m.puppet();
		Puppet.Look look = m.look();
		AvatarRenderState av = player.avatarRenderState;
		int light = av.lightCoords;
		float equip = 1f - raise; // arms come up smoothly when you pick him up
		float stretch = Math.max(0.5f, cfg.armStretch);
		float oScale = cfg.offhandScale, oX = cfg.offhandX, oY = cfg.offhandY, oZ = cfg.offhandZ;
		float swing = state.attackHand == InteractionHand.MAIN_HAND ? av.swingAnimation : 0f;

		// off hand: your off arm holds him up, the main hand works normally
		HumanoidArm arm = av.mainArm == HumanoidArm.RIGHT ? HumanoidArm.LEFT : HumanoidArm.RIGHT;
		float sign = arm == HumanoidArm.RIGHT ? 1f : -1f;
		ps.pushPose();
		ps.rotateDegrees(Axis.XP, (state.viewXRot - state.xBob) * 0.1f);
		ps.rotateDegrees(Axis.YP, (state.viewYRot - state.yBob) * 0.1f);
		if (!av.isInvisible) {
			ps.pushPose();
			ps.scale(1f, 1f, stretch);
			ps.translate(sign * 0.125f, -0.125f, 0f);
			ps.rotateDegrees(Axis.ZP, sign * 10f);
			hands.aicompanion$renderPlayerArm(ps, collector, light, equip, 0f, arm, player);
			ps.popPose();
		}
		ps.translate(sign * (0.125f + oX), -0.125f + oY + equip * -1.2f, oZ * stretch);
		ps.rotateDegrees(Axis.YP, 180f - sign * 18f);
		puppet.submit(mc, look, ps, collector, light, oScale / 16f);
		ps.popPose();

		// hide whatever is in the off hand slot while he sits there; the main hand renders as usual
		var sel = state.handRenderSelection;
		state.handRenderSelection = sel.renderMainHand ? FirstPersonHandsAndItemsRenderState.HandRenderSelection.RENDER_MAIN_HAND_ONLY : null;
		return state.handRenderSelection == null;
	}

	/** Third person: hold your off arm out under him. */
	public static void poseArms(HumanoidModel<?> model, HumanoidRenderState state) {
		Pup.Hold h = holding.get(state);
		if (h == null || h == Pup.Hold.NONE) return;
		boolean leftIsOff = state.mainArm == HumanoidArm.RIGHT;
		var a = leftIsOff ? model.leftArm : model.rightArm;
		a.xRot = -0.9f;
		a.yRot = leftIsOff ? 0.15f : -0.15f;
		a.zRot = 0f;
	}
}
