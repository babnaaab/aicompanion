package dev.aicompanion;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.Identifier;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Animates and draws the pup from a {@link Look}. Used in the world, in your hands and in Flashback replays,
 * so he looks and moves exactly the same everywhere.
 */
public final class Puppet {
	/** Everything needed to animate a companion for one frame. Ages/times are in seconds. */
	public record Look(boolean held, float speed, boolean waiting, float waitingAge, String emotion, float emotionAge,
			String overlay, float overlayTime, float hopAge, String texKey) {
		/** The same look, some seconds later (used to keep him animating between replay ticks). */
		public Look aged(float s) {
			return new Look(held, speed, waiting, waitingAge + s, emotion, emotionAge + s, overlay, overlayTime + s,
					hopAge < 0 ? hopAge : hopAge + s, texKey);
		}
	}

	public final String body;
	final GeoModel model;
	final GeoAnimations anims;
	private final Identifier baseTexture;
	private final Map<String, Identifier> textureCache = new HashMap<>();
	private final Map<String, GeoModel.Pose> smoothed = new HashMap<>();
	private final long clockStart = System.nanoTime();
	private float walkClock;
	private long lastFrame = System.nanoTime();

	public Puppet(String body, GeoModel model, GeoAnimations anims) {
		this.body = body;
		this.model = model;
		this.anims = anims;
		this.baseTexture = Identifier.fromNamespaceAndPath(Pup.MOD_ID, "textures/entity/" + Body.texture() + ".png");
	}

	/** Loads the pup's model and animations from the jar. */
	public static Puppet load() {
		try (InputStream g = open(Body.modelPath()); InputStream a = open(Body.animationPath())) {
			return new Puppet(Body.ID, GeoModel.load(g), GeoAnimations.load(a));
		} catch (Exception e) {
			throw new IllegalStateException("Could not load the companion model", e);
		}
	}

	private static InputStream open(String path) throws java.io.IOException {
		InputStream in = Puppet.class.getResourceAsStream("/assets/aicompanion/" + path);
		if (in == null) throw new java.io.FileNotFoundException("/assets/aicompanion/" + path);
		return in;
	}

	public void clearTextures() {
		textureCache.clear();
	}

	/** Submits the model at the pose stack's origin (feet at y=0, facing +Z after the caller's rotation). */
	public void submit(Minecraft mc, Look look, PoseStack poseStack, SubmitNodeCollector collector, int light, float scale) {
		submit(mc, look, poseStack, collector, light, scale, -1);
	}

	private double lastClock = -1;

	/**
	 * clockSeconds >= 0: animate on that clock instead of real time (Flashback replays: slow motion, pausing and
	 * video export then animate him correctly).
	 */
	public void submit(Minecraft mc, Look look, PoseStack poseStack, SubmitNodeCollector collector, int light, float scale, double clockSeconds) {
		long now = System.nanoTime();
		float dt;
		float t;
		if (clockSeconds >= 0) {
			dt = lastClock < 0 ? 0f : (float) Math.max(0, Math.min(0.25, clockSeconds - lastClock));
			lastClock = clockSeconds;
			t = (float) (clockSeconds % 3600.0);
		} else {
			dt = Math.min(0.25f, (now - lastFrame) / 1e9f);
			t = (now - clockStart) / 1e9f;
		}
		lastFrame = now;
		Map<String, GeoModel.Pose> poses = GeoModel.newPoseMap();
		boolean moving = !look.held() && look.speed() > 0.02f;
		walkClock += (moving ? Math.min(2.5f, look.speed() / 0.1f) : 0f) * dt;

		GeoAnimations.Animation walk = anims.get("walk"), idle = anims.get("idle");
		if (look.held()) {
			if (!apply("held", t, poses) && idle != null) idle.apply(t, 1f, poses);
		} else if (moving && walk != null) walk.apply(walkClock, 1f, poses);
		else if (idle != null) idle.apply(t, 1f, poses);

		if (look.waiting()) apply("thinking", look.waitingAge(), poses);
		else if (look.emotion() != null && !look.emotion().isEmpty()) {
			if (!apply(look.emotion(), look.emotionAge(), poses)) apply("talk", look.emotionAge(), poses);
		} else if (look.overlay() != null && !look.overlay().isEmpty()) apply(look.overlay(), look.overlayTime(), poses);
		if (look.hopAge() >= 0 && look.hopAge() < 0.4f) apply("hop", look.hopAge(), poses);

		final Map<String, GeoModel.Pose> shown = blend(poses, dt);
		Identifier tex = texture(mc, look.texKey());
		poseStack.pushPose();
		poseStack.scale(scale, scale, scale);
		collector.submitCustomGeometry(poseStack, RenderTypes.entityCutout(tex), (pose, vc) -> {
			Matrix4f m = pose.pose();
			Matrix3f n = pose.normal();
			Vector3f pv = new Vector3f();
			Vector3f nv = new Vector3f();
			model.emit(shown, (vx, vy, vz, u, v, nx, ny, nz) -> {
				m.transformPosition(pv.set(vx, vy, vz));
				n.transform(nv.set(nx, ny, nz)).normalize();
				vc.addVertex(pv.x, pv.y, pv.z, 0xFFFFFFFF, u, v, OverlayTexture.NO_OVERLAY, light, nv.x, nv.y, nv.z);
			});
		});
		poseStack.popPose();
	}

	/** Eases every bone toward the new pose so switching animations never snaps. */
	private Map<String, GeoModel.Pose> blend(Map<String, GeoModel.Pose> target, float dtSeconds) {
		float a = 1f - (float) Math.exp(-Math.max(0f, Math.min(0.25f, dtSeconds)) * 14f);
		java.util.Set<String> names = new java.util.HashSet<>(smoothed.keySet());
		names.addAll(target.keySet());
		GeoModel.Pose rest = new GeoModel.Pose();
		for (String n : names) {
			GeoModel.Pose t = target.getOrDefault(n, rest);
			GeoModel.Pose c = smoothed.computeIfAbsent(n, k -> new GeoModel.Pose());
			c.rx += (t.rx - c.rx) * a; c.ry += (t.ry - c.ry) * a; c.rz += (t.rz - c.rz) * a;
			c.tx += (t.tx - c.tx) * a; c.ty += (t.ty - c.ty) * a; c.tz += (t.tz - c.tz) * a;
			c.sx += (t.sx - c.sx) * a; c.sy += (t.sy - c.sy) * a; c.sz += (t.sz - c.sz) * a;
		}
		return smoothed;
	}

	private boolean apply(String name, float time, Map<String, GeoModel.Pose> poses) {
		GeoAnimations.Animation a = anims.get(name);
		if (a == null) return false;
		a.apply(time, 1f, poses);
		return true;
	}

	/** Uses textures/entity/<body>_<emotion>.png when it exists (from the jar or a resource pack). */
	private Identifier texture(Minecraft mc, String key) {
		if (key == null || key.isEmpty()) return baseTexture;
		return textureCache.computeIfAbsent(key, k -> {
			Identifier id = Identifier.fromNamespaceAndPath(Pup.MOD_ID, "textures/entity/" + Body.texture() + "_" + k + ".png");
			return mc.getResourceManager().getResource(id).isPresent() ? id : baseTexture;
		});
	}
}
