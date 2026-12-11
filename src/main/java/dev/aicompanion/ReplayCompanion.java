package dev.aicompanion;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.KeyMapping;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Flashback support: while Flashback records, the companion (where he is, how he moves, his emotions and his voice)
 * is saved into the replay. When you watch or export the replay he is drawn and heard again, in sync with replay time,
 * so free cameras, slow motion and exports all include him.
 * In a replay you can also place "look at camera" cues: press the key at the exact moment and from there he turns
 * to face the camera (press again to stop). Cues are saved per replay and also apply when exporting.
 * Nothing here ever goes to a server: the data is only written into your own replay file.
 */
public final class ReplayCompanion {
	private ReplayCompanion() { }

	// ---------------------------------------------------------------- packets stored inside the replay file

	/** One tick of the companion as stored in the replay: where it is and how it's animating. */
	public record State(String body, double x, double y, double z, float yaw, float scale, boolean carried,
			float speed, boolean waiting, float waitingAge, String emotion, float emotionAge, String overlay, float overlayTime,
			float hopAge, String texKey) {
		static void write(RegistryFriendlyByteBuf b, State s) {
			b.writeUtf(s.body, 32);
			b.writeDouble(s.x);
			b.writeDouble(s.y);
			b.writeDouble(s.z);
			b.writeFloat(s.yaw);
			b.writeFloat(s.scale);
			b.writeByte((s.carried ? 1 : 0) | (s.waiting ? 4 : 0));
			b.writeFloat(s.speed);
			b.writeFloat(s.waitingAge);
			b.writeUtf(nz(s.emotion), 32);
			b.writeFloat(s.emotionAge);
			b.writeUtf(nz(s.overlay), 32);
			b.writeFloat(s.overlayTime);
			b.writeFloat(s.hopAge);
			b.writeUtf(nz(s.texKey), 32);
		}

		static State read(RegistryFriendlyByteBuf b) {
			String body = b.readUtf(32);
			double x = b.readDouble(), y = b.readDouble(), z = b.readDouble();
			float yaw = b.readFloat(), scale = b.readFloat();
			int flags = b.readByte();
			float speed = b.readFloat(), waitingAge = b.readFloat();
			String emotion = b.readUtf(32);
			float emotionAge = b.readFloat();
			String overlay = b.readUtf(32);
			float overlayTime = b.readFloat(), hopAge = b.readFloat();
			String tex = b.readUtf(32);
			return new State(body, x, y, z, yaw, scale, (flags & 1) != 0, speed, (flags & 4) != 0, waitingAge,
					emotion, emotionAge, overlay, overlayTime, hopAge, tex);
		}

		private static String nz(String s) {
			return s == null ? "" : s;
		}
	}

	public record StatePayload(State state, UUID holder, boolean offhand) implements CustomPacketPayload {
		public static final Type<StatePayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath("aicompanion", "replay_state"));
		public static final StreamCodec<RegistryFriendlyByteBuf, StatePayload> CODEC = StreamCodec.of((b, p) -> {
			State.write(b, p.state);
			b.writeUUID(p.holder);
			b.writeBoolean(p.offhand);
		}, b -> new StatePayload(State.read(b), b.readUUID(), b.readBoolean()));
		@Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
	}

	public record VoicePayload(int clip, int part, int parts, int sampleRate, float pitch, byte[] pcm) implements CustomPacketPayload {
		public static final Type<VoicePayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath("aicompanion", "replay_voice"));
		public static final StreamCodec<RegistryFriendlyByteBuf, VoicePayload> CODEC = StreamCodec.of((b, p) -> {
			b.writeVarInt(p.clip);
			b.writeVarInt(p.part);
			b.writeVarInt(p.parts);
			b.writeVarInt(p.sampleRate);
			b.writeFloat(p.pitch);
			b.writeByteArray(p.pcm);
		}, b -> new VoicePayload(b.readVarInt(), b.readVarInt(), b.readVarInt(), b.readVarInt(), b.readFloat(), b.readByteArray(CHUNK)));
		@Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
	}

	private static final int CHUNK = 400_000;
	private static final UUID NOBODY = new UUID(0, 0);

	/** Packet types must be known so Flashback can save and replay them (registering them sends nothing anywhere). */
	public static void registerPayloads() {
		PayloadTypeRegistry.clientboundPlay().register(StatePayload.TYPE, StatePayload.CODEC);
		PayloadTypeRegistry.clientboundPlay().register(VoicePayload.TYPE, VoicePayload.CODEC);
	}

	// ---------------------------------------------------------------- recording

	private static int clipCounter;

	/** Every tick while Flashback records: save where he is and how he looks. */
	public static void recordTick(Minecraft mc, Pup pup, CompanionConfig cfg) {
		if (!pup.isActive() || mc.player == null || !FlashbackCompat.recording()) return;
		Puppet.Look l = pup.look();
		Vec3 pos = pup.position();
		Pup.Hold hold = pup.holdMode();
		UUID holder = pup.isHeld() ? mc.player.getUUID() : NOBODY;
		State s = new State(Body.ID, pos.x, pos.y, pos.z, pup.yawNow(), cfg.scale, pup.isHeld(),
				l.speed(), l.waiting(), l.waitingAge(), l.emotion(), l.emotionAge(), l.overlay(), l.overlayTime(), l.hopAge(), l.texKey());
		FlashbackCompat.write(new ClientboundCustomPayloadPacket(new StatePayload(s, holder, hold == Pup.Hold.OFF_HAND)));
	}

	/** Hooked to his voice: each sentence is saved into the recording at the moment it starts playing. */
	public static void recordVoice(VoiceOutput.Clip clip, float pitch) {
		if (!FlashbackCompat.recording()) return;
		ByteBuffer src = clip.pcm().duplicate().order(ByteOrder.nativeOrder());
		src.rewind();
		byte[] all = new byte[clip.frames() * 2];
		for (int i = 0; i < clip.frames(); i++) {
			short s = src.getShort();
			all[2 * i] = (byte) s;
			all[2 * i + 1] = (byte) (s >> 8);
		}
		int parts = Math.max(1, (all.length + CHUNK - 1) / CHUNK);
		int id = ++clipCounter;
		for (int i = 0; i < parts; i++) {
			int a = i * CHUNK, b = Math.min(all.length, a + CHUNK);
			FlashbackCompat.write(new ClientboundCustomPayloadPacket(new VoicePayload(id, i, parts, clip.sampleRate(), pitch,
					java.util.Arrays.copyOfRange(all, a, b))));
		}
	}

	// ---------------------------------------------------------------- playback

	private static ClientPacketListener registeredOn;
	private static State prev, cur;
	private static UUID holder = NOBODY;
	private static boolean offhand;
	private static int curTick;
	/** Replay time where the glide from prev to cur starts (cur is reached exactly at its own tick). */
	private static double lerpFrom;
	private static Puppet puppet;
	private static final VoiceOutput voice = new VoiceOutput();
	private static int voiceClip = -1;
	private static byte[][] voiceParts;
	private static int voiceGot;

	/** Every client tick while watching a replay. */
	public static void replayTick(Minecraft mc, CompanionConfig cfg) {
		ClientPacketListener conn = mc.getConnection();
		if (conn != null && conn != registeredOn) {
			// Only on the replay's own (local) connection: listen for the companion data stored in the replay.
			ClientPlayNetworking.registerReceiver(StatePayload.TYPE, (p, ctx) -> onState(p));
			ClientPlayNetworking.registerReceiver(VoicePayload.TYPE, (p, ctx) -> onVoice(p));
			registeredOn = conn;
			prev = cur = null;
			loadCues();
		}
		// During export Flashback keeps the replay "paused" and steps it frame by frame itself, so don't pause the voice then.
		voice.externallyPaused = FlashbackCompat.replayPaused() && !FlashbackCompat.exporting();
		if (cur != null) voice.update(speakerPos(mc), cfg);
		// Flashback's editor only forwards keys to mods while the game view has focus, so after
		// clicking the timeline K never arrives as a normal key press. Read the key state directly.
		KeyMapping km = AiCompanionClient.lookAtCameraKey();
		while (km.consumeClick()) { }
		InputConstants.Key key = KeyMappingHelper.getBoundKeyOf(km);
		boolean down = key.getType() == InputConstants.Type.KEYBOARD && key.getValue() > 0
				&& InputConstants.isKeyDown(key.getValue())
				&& mc.gui.screen() == null && !FlashbackCompat.typingInEditor();
		if (down && !cueKeyWasDown) toggleCue(mc);
		cueKeyWasDown = down;
	}

	private static boolean cueKeyWasDown;

	/** How this player was holding him at the current replay moment (NONE if not). */
	public static Pup.Hold holdFor(UUID player) {
		if (cur == null || !cur.carried() || player == null || !player.equals(holder)) return Pup.Hold.NONE;
		return Pup.Hold.OFF_HAND;
	}

	/** Left the replay. */
	public static void reset() {
		registeredOn = null;
		prev = cur = null;
		voice.stop();
		cues = null;
		cuesFor = null;
	}

	private static void onState(StatePayload p) {
		int tick = FlashbackCompat.replayTick();
		State s = p.state();
		boolean jump = cur == null || tick < curTick || tick > curTick + 40
				|| new Vec3(cur.x(), cur.y(), cur.z()).distanceToSqr(s.x(), s.y(), s.z()) > 64;
		prev = jump ? s : cur;
		cur = s;
		curTick = tick;
		lerpFrom = tick - 1; // Flashback reports tick N while time is still running from N-1 to N
		holder = p.holder();
		offhand = p.offhand();
		if (puppet == null) puppet = Puppet.load();
	}

	private static void onVoice(VoicePayload p) {
		CompanionConfig cfg = AiCompanionClient.config();
		if (cfg == null || !cfg.ttsEnabled || p.parts() < 1 || p.parts() > 64 || p.part() < 0 || p.part() >= p.parts()) return;
		if (voiceClip != p.clip() || voiceParts == null || voiceParts.length != p.parts()) {
			voiceClip = p.clip();
			voiceParts = new byte[p.parts()][];
			voiceGot = 0;
		}
		if (voiceParts[p.part()] == null) {
			voiceParts[p.part()] = p.pcm();
			voiceGot++;
		}
		if (voiceGot < voiceParts.length) return;
		int total = 0;
		for (byte[] b : voiceParts) total += b.length;
		ByteBuffer pcm = ByteBuffer.allocateDirect(total).order(ByteOrder.nativeOrder());
		for (byte[] b : voiceParts) {
			for (int i = 0; i + 1 < b.length; i += 2) pcm.putShort((short) ((b[i] & 0xFF) | (b[i + 1] << 8)));
		}
		pcm.flip();
		voiceParts = null;
		voice.pitchOverride = Math.max(0.5f, Math.min(2f, p.pitch()));
		voice.play(new VoiceOutput.Clip(pcm, p.sampleRate(), total / 2), speakerPos(Minecraft.getInstance()), cfg);
	}

	private static Vec3 pos(double partial) {
		float f = (float) Math.max(0, Math.min(1, partial - lerpFrom));
		return new Vec3(prev.x() + (cur.x() - prev.x()) * f, prev.y() + (cur.y() - prev.y()) * f, prev.z() + (cur.z() - prev.z()) * f);
	}

	private static Vec3 speakerPos(Minecraft mc) {
		if (cur == null) return mc.player != null ? mc.player.position() : Vec3.ZERO;
		return pos(FlashbackCompat.partialReplayTick());
	}

	private static float lerpAngle(float a, float b, float t) {
		float d = ((b - a) % 360f + 540f) % 360f - 180f;
		return a + d * t;
	}

	public static void render(Minecraft mc, PoseStack ps, SubmitNodeCollector collector, Vec3 cam) {
		if (cur == null || puppet == null || mc.level == null) return;
		double partial = FlashbackCompat.partialReplayTick();
		float since = (float) Math.max(0, (partial - lerpFrom) / 20.0);
		State s = cur;
		Puppet.Look look = new Puppet.Look(s.carried(), s.speed(), s.waiting(), s.waitingAge(), s.emotion(), s.emotionAge(), s.overlay(),
				s.overlayTime(), s.hopAge(), s.texKey()).aged(since);
		if (s.carried()) {
			Player h = NOBODY.equals(holder) ? null : mc.level.getPlayerByUUID(holder);
			if (h != null) {
				Pup.renderCarried(mc, ps, collector, cam, h, Pup.Hold.OFF_HAND, puppet, look, s.scale());
				return;
			}
		}
		Vec3 p = pos(partial);
		float f = (float) Math.max(0, Math.min(1, partial - lerpFrom));
		float yaw = lerpAngle(prev.yaw(), s.yaw(), f);
		yaw = applyCues(yaw, partial, p, cam);
		BlockPos bp = BlockPos.containing(p.x, p.y + 0.4, p.z);
		int light = LightCoordsUtil.pack(mc.level.getBrightness(LightLayer.BLOCK, bp), mc.level.getBrightness(LightLayer.SKY, bp));
		ps.pushPose();
		ps.translate(p.x - cam.x, p.y - cam.y, p.z - cam.z);
		ps.rotate(new Quaternionf().rotationY((float) Math.toRadians(180f - yaw)));
		puppet.submit(mc, look, ps, collector, light, s.scale() / 16f, partial / 20.0);
		ps.popPose();
	}

	// ---------------------------------------------------------------- look-at-camera cues

	private static final class CueFile {
		List<Integer> toggles = new ArrayList<>();
	}

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static CueFile cues;
	private static UUID cuesFor;
	private static final int TURN_TICKS = 7; // he turns over 0.35 s of replay time

	private static Path cuePath(UUID id) {
		return FabricLoader.getInstance().getConfigDir().resolve("aicompanion-replay-cues").resolve(id + ".json");
	}

	private static void loadCues() {
		UUID id = FlashbackCompat.replayId();
		cuesFor = id;
		cues = new CueFile();
		if (id == null) return;
		try {
			Path p = cuePath(id);
			if (Files.exists(p)) {
				CueFile f = GSON.fromJson(Files.readString(p), CueFile.class);
				if (f != null && f.toggles != null) cues = f;
			}
		} catch (Exception e) {
			AiCompanionClient.LOG.warn("Could not read the look-at-camera cues", e);
		}
		Collections.sort(cues.toggles);
	}

	private static void saveCues() {
		if (cuesFor == null || cues == null) return;
		try {
			Path p = cuePath(cuesFor);
			Files.createDirectories(p.getParent());
			Files.writeString(p, GSON.toJson(cues));
		} catch (Exception e) {
			AiCompanionClient.LOG.warn("Could not save the look-at-camera cues", e);
		}
	}

	private static String time(int tick) {
		int cs = tick * 5; // 1 tick = 5 hundredths of a second
		return String.format(java.util.Locale.ROOT, "%d:%02d.%02d", cs / 6000, (cs / 100) % 60, cs % 100);
	}

	private static void toggleCue(Minecraft mc) {
		if (cues == null) loadCues();
		int tick = FlashbackCompat.replayTick();
		String name = AiCompanionClient.config() != null ? AiCompanionClient.config().name : "He";
		if (cues.toggles.contains(tick)) {
			cues.toggles.remove(Integer.valueOf(tick));
			saveCues();
			message(mc, "Removed the cue at " + time(tick));
			return;
		}
		boolean nowOn = !lookingAt(tick);
		cues.toggles.add(tick);
		Collections.sort(cues.toggles);
		saveCues();
		message(mc, nowOn ? name + " looks at the camera from " + time(tick) : name + " stops looking at the camera at " + time(tick));
	}

	private static void message(Minecraft mc, String text) {
		if (mc.player == null) return;
		Component c = Component.literal(text).withStyle(ChatFormatting.LIGHT_PURPLE);
		mc.player.sendOverlayMessage(c);
		mc.player.sendSystemMessage(c); // the editor can hide the action bar, so also put it in chat
	}

	/** True if a look-at-camera stretch is running at this replay time. */
	private static boolean lookingAt(double tick) {
		if (cues == null) return false;
		int n = 0;
		for (int t : cues.toggles) if (t <= tick) n++;
		return n % 2 == 1;
	}

	private static float applyCues(float recordedYaw, double partial, Vec3 at, Vec3 cam) {
		if (cues == null || cues.toggles.isEmpty()) return recordedYaw;
		// The turn finishes ON the cue tick (it starts TURN_TICKS earlier), so he's already facing the
		// camera at the moment you pressed K - and you see it right away even with the replay paused.
		int last = -1, n = 0;
		for (int t : cues.toggles) {
			if (t - TURN_TICKS <= partial) {
				last = t;
				n++;
			}
		}
		if (last < 0) return recordedYaw;
		float camYaw = (float) Math.toDegrees(Math.atan2(-(cam.x - at.x), cam.z - at.z));
		float k = (float) Math.max(0, Math.min(1, (partial - (last - TURN_TICKS)) / TURN_TICKS));
		k = k * k * (3 - 2 * k);
		return n % 2 == 1 ? lerpAngle(recordedYaw, camYaw, k) : lerpAngle(camYaw, recordedYaw, k);
	}

	public static String describeCues() {
		if (cues == null || cues.toggles.isEmpty()) return "no look-at-camera cues in this replay";
		StringBuilder sb = new StringBuilder();
		boolean on = true;
		for (int t : cues.toggles) {
			if (sb.length() > 0) sb.append(", ");
			sb.append(on ? "looks from " : "stops at ").append(time(t));
			on = !on;
		}
		return sb.toString();
	}

	public static void clearCues() {
		if (cues == null) return;
		cues.toggles.clear();
		saveCues();
	}
}
