package dev.aicompanion;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.Packet;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.UUID;

/**
 * Talks to the Flashback replay mod (if installed) without needing it: everything is looked up by name once.
 * Used to save the companion into Flashback recordings and to show him again when you watch/export the replay.
 */
public final class FlashbackCompat {
	private static boolean tried, ok;
	private static Field recorderField;
	private static Method isInReplay, isExporting, getReplayServer, writePacketAsync, getReplayTick, getPartialReplayTick, getMetadata;
	private static Field replayPaused, replayIdentifier;

	private FlashbackCompat() { }

	private static boolean init() {
		if (tried) return ok;
		tried = true;
		if (!FabricLoader.getInstance().isModLoaded("flashback")) return false;
		try {
			Class<?> fb = Class.forName("com.moulberry.flashback.Flashback");
			recorderField = fb.getField("RECORDER");
			isInReplay = fb.getMethod("isInReplay");
			isExporting = fb.getMethod("isExporting");
			getReplayServer = fb.getMethod("getReplayServer");
			Class<?> rec = Class.forName("com.moulberry.flashback.record.Recorder");
			writePacketAsync = rec.getMethod("writePacketAsync", Packet.class, ConnectionProtocol.class);
			Class<?> rs = Class.forName("com.moulberry.flashback.playback.ReplayServer");
			getReplayTick = rs.getMethod("getReplayTick");
			getPartialReplayTick = rs.getMethod("getPartialReplayTick");
			getMetadata = rs.getMethod("getMetadata");
			replayPaused = rs.getField("replayPaused");
			replayIdentifier = Class.forName("com.moulberry.flashback.record.FlashbackMeta").getField("replayIdentifier");
			ok = true;
			AiCompanionClient.LOG.info("Flashback found: the companion will be saved in your replays");
		} catch (Throwable t) {
			AiCompanionClient.LOG.warn("Flashback is installed but its version isn't supported by the companion mod ({})", t.toString());
		}
		return ok;
	}

	public static boolean available() {
		return init();
	}

	/** Watching (or exporting) a replay right now. */
	public static boolean inReplay() {
		if (!init()) return false;
		try {
			return (boolean) isInReplay.invoke(null);
		} catch (Throwable t) {
			return false;
		}
	}

	public static boolean exporting() {
		if (!init()) return false;
		try {
			return (boolean) isExporting.invoke(null);
		} catch (Throwable t) {
			return false;
		}
	}

	/** Flashback is recording right now (and we're not in a replay). */
	public static boolean recording() {
		if (!init()) return false;
		try {
			return recorderField.get(null) != null && !inReplay();
		} catch (Throwable t) {
			return false;
		}
	}

	/** Adds a packet to the current recording (only our own data; nothing goes to the server). */
	public static void write(Packet<?> packet) {
		if (!init()) return;
		try {
			Object rec = recorderField.get(null);
			if (rec != null) writePacketAsync.invoke(rec, packet, ConnectionProtocol.PLAY);
		} catch (Throwable t) {
			AiCompanionClient.LOG.debug("Could not write to the Flashback recording", t);
		}
	}

	private static Object server() throws Exception {
		return getReplayServer.invoke(null);
	}

	public static int replayTick() {
		try {
			Object s = init() ? server() : null;
			return s == null ? 0 : (int) getReplayTick.invoke(s);
		} catch (Throwable t) {
			return 0;
		}
	}

	private static java.lang.reflect.Field exportJobField;
	private static Method currentTickDouble;
	private static boolean exportTried;

	public static double partialReplayTick() {
		try {
			Object s = init() ? server() : null;
			if (s == null) return 0;
			// While exporting, Flashback renders frames in between ticks itself and the server's own clock
			// stands still, so take the in-between part from the export job (same timing as vanilla mobs).
			Object job = exportJob();
			if (job != null) {
				double t = (double) currentTickDouble.invoke(job);
				return (int) getReplayTick.invoke(s) - 1 + (t - Math.floor(t));
			}
			return (double) getPartialReplayTick.invoke(s);
		} catch (Throwable t) {
			return 0;
		}
	}

	public static boolean replayPaused() {
		try {
			Object s = init() ? server() : null;
			return s != null && replayPaused.getBoolean(s);
		} catch (Throwable t) {
			return false;
		}
	}

	/** The replay's own id (look-at-camera cues are saved per replay). */
	public static UUID replayId() {
		try {
			Object s = init() ? server() : null;
			return s == null ? null : (UUID) replayIdentifier.get(getMetadata.invoke(s));
		} catch (Throwable t) {
			return null;
		}
	}

	private static Method getIO, wantTextInput;
	private static boolean ioTried;

	/** True while a Flashback text box has focus (so typing a K there doesn't toggle a cue). */
	public static boolean typingInEditor() {
		try {
			if (!ioTried) {
				ioTried = true;
				getIO = Class.forName("com.moulberry.flashback.editor.ui.ReplayUI").getMethod("getIO");
				wantTextInput = getIO.getReturnType().getMethod("getWantTextInput");
			}
			if (getIO == null) return false;
			Object io = getIO.invoke(null);
			return io != null && (Boolean) wantTextInput.invoke(io);
		} catch (Throwable t) {
			getIO = null;
			return false;
		}
	}

	private static Object exportJob() {
		try {
			if (!exportTried) {
				exportTried = true;
				exportJobField = Class.forName("com.moulberry.flashback.Flashback").getField("EXPORT_JOB");
				currentTickDouble = exportJobField.getType().getMethod("getCurrentTickDouble");
			}
			if (exportJobField == null || !exporting()) return null;
			return exportJobField.get(null);
		} catch (Throwable t) {
			exportJobField = null;
			return null;
		}
	}
}
