package dev.aicompanion;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Minimal loader/sampler for Bedrock ".animation.json" files (numeric keyframes only). */
public final class GeoAnimations {

	static final class Track {
		final float[] times;
		final float[][] values;

		Track(float[] times, float[][] values) {
			this.times = times;
			this.values = values;
		}

		float[] sample(float t) {
			int n = times.length;
			if (n == 1 || t <= times[0]) return values[0];
			if (t >= times[n - 1]) return values[n - 1];
			int i = 0;
			while (i < n - 2 && t > times[i + 1]) i++;
			float a = (t - times[i]) / Math.max(1e-6f, times[i + 1] - times[i]);
			// Catmull-Rom like Blockbench's "smooth" interpolation
			float[] p0 = values[Math.max(0, i - 1)], p1 = values[i], p2 = values[i + 1], p3 = values[Math.min(n - 1, i + 2)];
			float[] out = new float[3];
			float a2 = a * a, a3 = a2 * a;
			for (int k = 0; k < 3; k++) {
				out[k] = 0.5f * ((2 * p1[k]) + (-p0[k] + p2[k]) * a
						+ (2 * p0[k] - 5 * p1[k] + 4 * p2[k] - p3[k]) * a2
						+ (-p0[k] + 3 * p1[k] - 3 * p2[k] + p3[k]) * a3);
			}
			return out;
		}
	}

	static final class BoneAnim {
		Track rotation, position, scale;
	}

	public static final class Animation {
		public final String name;
		public final float length;
		public final boolean loop;
		final Map<String, BoneAnim> bones = new HashMap<>();

		Animation(String name, float length, boolean loop) {
			this.name = name;
			this.length = length;
			this.loop = loop;
		}

		/** Adds this animation (weighted) on top of the poses. */
		public void apply(float time, float weight, Map<String, GeoModel.Pose> poses) {
			float t = length > 0 ? (loop ? time % length : Math.min(time, length)) : 0;
			for (Map.Entry<String, BoneAnim> e : bones.entrySet()) {
				GeoModel.Pose p = poses.computeIfAbsent(e.getKey(), k -> new GeoModel.Pose());
				BoneAnim b = e.getValue();
				if (b.rotation != null) {
					float[] r = b.rotation.sample(t);
					p.rx += -r[0] * weight;
					p.ry += -r[1] * weight;
					p.rz += r[2] * weight;
				}
				if (b.position != null) {
					float[] r = b.position.sample(t);
					p.tx += -r[0] * weight;
					p.ty += r[1] * weight;
					p.tz += r[2] * weight;
				}
				if (b.scale != null) {
					float[] r = b.scale.sample(t);
					p.sx *= 1 + (r[0] - 1) * weight;
					p.sy *= 1 + (r[1] - 1) * weight;
					p.sz *= 1 + (r[2] - 1) * weight;
				}
			}
		}
	}

	public final Map<String, Animation> animations = new HashMap<>();

	public Animation get(String shortName) {
		for (Animation a : animations.values()) {
			if (a.name.equals(shortName) || a.name.endsWith("." + shortName)) return a;
		}
		return null;
	}

	public static GeoAnimations load(InputStream in) {
		GeoAnimations out = new GeoAnimations();
		JsonObject root = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
		JsonObject anims = root.getAsJsonObject("animations");
		for (Map.Entry<String, JsonElement> ae : anims.entrySet()) {
			JsonObject a = ae.getValue().getAsJsonObject();
			boolean loop = a.has("loop") && a.get("loop").isJsonPrimitive()
					&& (a.get("loop").getAsJsonPrimitive().isBoolean() ? a.get("loop").getAsBoolean() : true);
			float length = a.has("animation_length") ? a.get("animation_length").getAsFloat() : 0f;
			Animation anim = new Animation(ae.getKey(), length, loop);
			if (a.has("bones")) {
				for (Map.Entry<String, JsonElement> be : a.getAsJsonObject("bones").entrySet()) {
					JsonObject b = be.getValue().getAsJsonObject();
					BoneAnim ba = new BoneAnim();
					ba.rotation = track(b.get("rotation"), 0f);
					ba.position = track(b.get("position"), 0f);
					ba.scale = track(b.get("scale"), 1f);
					anim.bones.put(be.getKey(), ba);
				}
			}
			out.animations.put(ae.getKey(), anim);
		}
		return out;
	}

	private static Track track(JsonElement el, float def) {
		if (el == null || el.isJsonNull()) return null;
		if (el.isJsonArray() || el.isJsonPrimitive()) {
			return new Track(new float[]{0}, new float[][]{vec(el, def)});
		}
		TreeMap<Float, float[]> frames = new TreeMap<>();
		for (Map.Entry<String, JsonElement> fe : el.getAsJsonObject().entrySet()) {
			float time;
			try {
				time = Float.parseFloat(fe.getKey());
			} catch (NumberFormatException ex) {
				continue;
			}
			JsonElement v = fe.getValue();
			if (v.isJsonObject()) {
				JsonObject o = v.getAsJsonObject();
				v = o.has("post") ? o.get("post") : o.get("pre");
			}
			frames.put(time, vec(v, def));
		}
		if (frames.isEmpty()) return null;
		List<Float> ts = new ArrayList<>(frames.keySet());
		float[] times = new float[ts.size()];
		float[][] values = new float[ts.size()][];
		for (int i = 0; i < ts.size(); i++) {
			times[i] = ts.get(i);
			values[i] = frames.get(ts.get(i));
		}
		return new Track(times, values);
	}

	private static float[] vec(JsonElement v, float def) {
		if (v == null) return new float[]{def, def, def};
		if (v.isJsonPrimitive()) {
			float f = num(v, def);
			return new float[]{f, f, f};
		}
		JsonArray a = v.getAsJsonArray();
		return new float[]{num(a.get(0), def), num(a.get(1), def), num(a.get(2), def)};
	}

	private static float num(JsonElement e, float def) {
		try {
			return e.getAsFloat();
		} catch (Exception ex) {
			return def; // molang expressions are not supported
		}
	}
}
