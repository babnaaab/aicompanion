package dev.aicompanion;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal loader for Bedrock/Blockbench ".geo.json" models (box UV).
 * Coordinates are converted the same way GeckoLib does (X mirrored) so the
 * model looks like it does in Blockbench.
 */
public final class GeoModel {

	public static final class Cube {
		final float x0, y0, z0, x1, y1, z1; // pixels, render space
		final float u, v, w, h, d;          // box uv
		final boolean mirror;
		/** Per-face UV (Blockbench "per face" models): {u, v, uSize, vSize} for north, east, south, west, up, down; null = box UV. */
		float[][] faceUv;

		Cube(float x0, float y0, float z0, float x1, float y1, float z1, float u, float v, float w, float h, float d, boolean mirror) {
			this.x0 = x0; this.y0 = y0; this.z0 = z0; this.x1 = x1; this.y1 = y1; this.z1 = z1;
			this.u = u; this.v = v; this.w = w; this.h = h; this.d = d; this.mirror = mirror;
		}
	}

	public static final class Bone {
		final String name;
		final String parent;
		final float px, py, pz;       // pivot (render space, pixels)
		final float rx, ry, rz;       // base rotation (degrees, render space)
		final List<Cube> cubes = new ArrayList<>();
		final List<Bone> children = new ArrayList<>();

		Bone(String name, String parent, float px, float py, float pz, float rx, float ry, float rz) {
			this.name = name; this.parent = parent; this.px = px; this.py = py; this.pz = pz;
			this.rx = rx; this.ry = ry; this.rz = rz;
		}
	}

	/** Per-bone animated offsets, already in render space. */
	public static final class Pose {
		public float rx, ry, rz, tx, ty, tz, sx = 1, sy = 1, sz = 1;
	}

	public final int texW, texH;
	public final Map<String, Bone> bones = new LinkedHashMap<>();
	public final List<Bone> roots = new ArrayList<>();

	private GeoModel(int texW, int texH) {
		this.texW = texW;
		this.texH = texH;
	}

	public static GeoModel load(InputStream in) {
		JsonObject root = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
		JsonObject geo = root.getAsJsonArray("minecraft:geometry").get(0).getAsJsonObject();
		JsonObject desc = geo.getAsJsonObject("description");
		GeoModel model = new GeoModel(
				desc.has("texture_width") ? desc.get("texture_width").getAsInt() : 64,
				desc.has("texture_height") ? desc.get("texture_height").getAsInt() : 64);

		for (JsonElement el : geo.getAsJsonArray("bones")) {
			JsonObject b = el.getAsJsonObject();
			float[] pivot = vec(b, "pivot", 0);
			float[] rot = vec(b, "rotation", 0);
			Bone bone = new Bone(
					b.get("name").getAsString(),
					b.has("parent") ? b.get("parent").getAsString() : null,
					-pivot[0], pivot[1], pivot[2],
					-rot[0], -rot[1], rot[2]);
			boolean boneMirror = b.has("mirror") && b.get("mirror").getAsBoolean();
			if (b.has("cubes")) {
				for (JsonElement ce : b.getAsJsonArray("cubes")) {
					JsonObject c = ce.getAsJsonObject();
					float[] o = vec(c, "origin", 0);
					float[] s = vec(c, "size", 0);
					float inflate = c.has("inflate") ? c.get("inflate").getAsFloat() : 0f;
					float u = 0, v = 0;
					if (c.has("uv") && c.get("uv").isJsonArray()) {
						JsonArray uv = c.getAsJsonArray("uv");
						u = uv.get(0).getAsFloat();
						v = uv.get(1).getAsFloat();
					}
					boolean mirror = c.has("mirror") ? c.get("mirror").getAsBoolean() : boneMirror;
					// Bedrock -> render space: mirror X
					float x0 = -(o[0] + s[0]) - inflate, x1 = -o[0] + inflate;
					float y0 = o[1] - inflate, y1 = o[1] + s[1] + inflate;
					float z0 = o[2] - inflate, z1 = o[2] + s[2] + inflate;
					Cube cube = new Cube(x0, y0, z0, x1, y1, z1, u, v,
							(float) Math.floor(s[0]), (float) Math.floor(s[1]), (float) Math.floor(s[2]), mirror);
					if (c.has("uv") && c.get("uv").isJsonObject()) {
						JsonObject fu = c.getAsJsonObject("uv");
						cube.faceUv = new float[6][];
						String[] names = { "north", "east", "south", "west", "up", "down" };
						for (int i = 0; i < 6; i++) {
							if (!fu.has(names[i])) continue;
							JsonObject f = fu.getAsJsonObject(names[i]);
							JsonArray fuv = f.getAsJsonArray("uv");
							JsonArray fsz = f.has("uv_size") ? f.getAsJsonArray("uv_size") : null;
							cube.faceUv[i] = new float[] { fuv.get(0).getAsFloat(), fuv.get(1).getAsFloat(),
									fsz != null ? fsz.get(0).getAsFloat() : 0f, fsz != null ? fsz.get(1).getAsFloat() : 0f };
						}
					}
					bone.cubes.add(cube);
				}
			}
			model.bones.put(bone.name, bone);
		}
		for (Bone bone : model.bones.values()) {
			Bone parent = bone.parent == null ? null : model.bones.get(bone.parent);
			if (parent != null) parent.children.add(bone);
			else model.roots.add(bone);
		}
		return model;
	}

	private static float[] vec(JsonObject o, String key, float def) {
		if (!o.has(key)) return new float[]{def, def, def};
		JsonArray a = o.getAsJsonArray(key);
		return new float[]{a.get(0).getAsFloat(), a.get(1).getAsFloat(), a.get(2).getAsFloat()};
	}

	public interface QuadSink {
		void vertex(float x, float y, float z, float u, float v, float nx, float ny, float nz);
	}

	/** Emits every face as a quad (4 vertices) in model pixel space. */
	public void emit(Map<String, Pose> poses, QuadSink sink) {
		Matrix4f m = new Matrix4f();
		for (Bone b : roots) emitBone(b, m, poses, sink);
	}

	private void emitBone(Bone b, Matrix4f parent, Map<String, Pose> poses, QuadSink sink) {
		Pose p = poses.get(b.name);
		Matrix4f m = new Matrix4f(parent);
		if (p != null) m.translate(p.tx, p.ty, p.tz);
		m.translate(b.px, b.py, b.pz);
		float rx = b.rx + (p != null ? p.rx : 0);
		float ry = b.ry + (p != null ? p.ry : 0);
		float rz = b.rz + (p != null ? p.rz : 0);
		if (rz != 0) m.rotateZ((float) Math.toRadians(rz));
		if (ry != 0) m.rotateY((float) Math.toRadians(ry));
		if (rx != 0) m.rotateX((float) Math.toRadians(rx));
		if (p != null) m.scale(p.sx, p.sy, p.sz);
		m.translate(-b.px, -b.py, -b.pz);

		Matrix3f nm = new Matrix3f(m).invert().transpose();
		for (Cube c : b.cubes) emitCube(c, m, nm, sink);
		for (Bone child : b.children) emitBone(child, m, poses, sink);
	}

	private final Vector3f tmp = new Vector3f();
	private final Vector3f tmpN = new Vector3f();

	private void emitCube(Cube c, Matrix4f m, Matrix3f nm, QuadSink sink) {
		float X0 = c.x0, X1 = c.x1, Y0 = c.y0, Y1 = c.y1, Z0 = c.z0, Z1 = c.z1;
		if (c.faceUv != null) {
			// Same corners as box UV below; "east" is the +X side in render space (the model's right), like Blockbench.
			float[][] f = c.faceUv;
			if (f[0] != null) face(m, nm, sink, c.mirror, 0, 0, -1, X1, Y1, Z0, X0, Y1, Z0, X0, Y0, Z0, X1, Y0, Z0, f[0][0], f[0][1], f[0][0] + f[0][2], f[0][1] + f[0][3]);
			if (f[1] != null) face(m, nm, sink, c.mirror, 1, 0, 0, X1, Y1, Z1, X1, Y1, Z0, X1, Y0, Z0, X1, Y0, Z1, f[1][0], f[1][1], f[1][0] + f[1][2], f[1][1] + f[1][3]);
			if (f[3] != null) face(m, nm, sink, c.mirror, -1, 0, 0, X0, Y1, Z0, X0, Y1, Z1, X0, Y0, Z1, X0, Y0, Z0, f[3][0], f[3][1], f[3][0] + f[3][2], f[3][1] + f[3][3]);
			if (f[2] != null) face(m, nm, sink, c.mirror, 0, 0, 1, X0, Y1, Z1, X1, Y1, Z1, X1, Y0, Z1, X0, Y0, Z1, f[2][0], f[2][1], f[2][0] + f[2][2], f[2][1] + f[2][3]);
			if (f[4] != null) face(m, nm, sink, c.mirror, 0, 1, 0, X1, Y1, Z1, X0, Y1, Z1, X0, Y1, Z0, X1, Y1, Z0, f[4][0], f[4][1], f[4][0] + f[4][2], f[4][1] + f[4][3]);
			if (f[5] != null) face(m, nm, sink, c.mirror, 0, -1, 0, X1, Y0, Z0, X0, Y0, Z0, X0, Y0, Z1, X1, Y0, Z1, f[5][0], f[5][1], f[5][0] + f[5][2], f[5][1] + f[5][3]);
			return;
		}
		float u = c.u, v = c.v, w = c.w, h = c.h, d = c.d;
		// Front of the model is -Z. Each face: 4 corners listed as
		// (top-left, top-right, bottom-right, bottom-left) as seen from outside,
		// matched to the uv rectangle (u0,v0)-(u1,v1).
		// -Z (front)
		face(m, nm, sink, c.mirror, 0, 0, -1,
				X1, Y1, Z0, X0, Y1, Z0, X0, Y0, Z0, X1, Y0, Z0,
				u + d, v + d, u + d + w, v + d + h);
		// +X (left of front in the uv strip)
		face(m, nm, sink, c.mirror, 1, 0, 0,
				X1, Y1, Z1, X1, Y1, Z0, X1, Y0, Z0, X1, Y0, Z1,
				u, v + d, u + d, v + d + h);
		// -X
		face(m, nm, sink, c.mirror, -1, 0, 0,
				X0, Y1, Z0, X0, Y1, Z1, X0, Y0, Z1, X0, Y0, Z0,
				u + d + w, v + d, u + d + w + d, v + d + h);
		// +Z (back)
		face(m, nm, sink, c.mirror, 0, 0, 1,
				X0, Y1, Z1, X1, Y1, Z1, X1, Y0, Z1, X0, Y0, Z1,
				u + 2 * d + w, v + d, u + 2 * d + 2 * w, v + d + h);
		// +Y (top): top edge of the rect = back, bottom edge = front
		face(m, nm, sink, c.mirror, 0, 1, 0,
				X1, Y1, Z1, X0, Y1, Z1, X0, Y1, Z0, X1, Y1, Z0,
				u + d, v, u + d + w, v + d);
		// -Y (bottom)
		face(m, nm, sink, c.mirror, 0, -1, 0,
				X1, Y0, Z0, X0, Y0, Z0, X0, Y0, Z1, X1, Y0, Z1,
				u + d + w, v, u + d + 2 * w, v + d);
	}

	private void face(Matrix4f m, Matrix3f nm, QuadSink sink, boolean mirror, float nx, float ny, float nz,
					  float ax, float ay, float az, float bx, float by, float bz,
					  float cx, float cy, float cz, float dx, float dy, float dz,
					  float u0, float v0, float u1, float v1) {
		if (mirror) { float t = u0; u0 = u1; u1 = t; }
		float su = 1f / texW, sv = 1f / texH;
		nm.transform(tmpN.set(nx, ny, nz)).normalize();
		float tnx = tmpN.x, tny = tmpN.y, tnz = tmpN.z;
		put(m, sink, ax, ay, az, u0 * su, v0 * sv, tnx, tny, tnz);
		put(m, sink, bx, by, bz, u1 * su, v0 * sv, tnx, tny, tnz);
		put(m, sink, cx, cy, cz, u1 * su, v1 * sv, tnx, tny, tnz);
		put(m, sink, dx, dy, dz, u0 * su, v1 * sv, tnx, tny, tnz);
	}

	private void put(Matrix4f m, QuadSink sink, float x, float y, float z, float u, float v, float nx, float ny, float nz) {
		m.transformPosition(tmp.set(x, y, z));
		sink.vertex(tmp.x, tmp.y, tmp.z, u, v, nx, ny, nz);
	}

	public static Map<String, Pose> newPoseMap() {
		return new HashMap<>();
	}
}
