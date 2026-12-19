package dev.aicompanion;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Saved to .minecraft/config/aicompanion-pup.json. Type "@ai reload" in game after editing. */
public final class CompanionConfig {
	public int configVersion = 1;

	// --- character
	public String name = Body.defaultName();
	public String chatPrefix = "@ai";
	public String personality = Body.defaultPersonality();

	// --- Groq (everything runs on your own free key; set it in game with: @ai key <key>). Stored only in this file.
	public String groqApiKey = "";
	public String groqModel = "qwen/qwen3.8-27b";
	public String groqEndpoint = "https://api.groq.com/openai/v1/chat/completions";
	public float temperature = 0.8f;
	public int memoryMessages = 12;
	public boolean sendGameContext = true;
	/** Let him comment on his own when something happens (deaths, new biomes, finished actions). */
	public boolean proactive = true;
	public int proactiveCooldownSeconds = 25;
	/** He sometimes speaks up during quiet stretches (comment, question or suggestion). */
	public boolean idleChatter = true;
	public int idleChatterSeconds = 120;
	public int scanRadius = 32;

	public boolean hasKey() {
		return !key().isEmpty();
	}

	/** Immersive (for recording): no "Listening / Transcribing / thinking" box and no chat lines for the conversation. */
	public boolean immersive = false;

	/** Donut SMP knowledge: "auto" = on when you join donutsmp.net, or "on" / "off". */
	public String donutMode = "auto";

	// --- his voice (Groq text-to-speech)
	public boolean ttsEnabled = true;
	public String ttsEndpoint = "https://api.groq.com/openai/v1/audio/speech";
	public String groqTtsModel = "canopylabs/orpheus-v1-english";
	public String ttsVoice = Body.VOICE;
	public float ttsPitch = Body.PITCH;
	public float ttsVolume = 1.0f;
	/** Wait for the voice before showing the chat text, so text and voice appear together. */
	public boolean ttsSyncText = true;
	/** Show the chat message only once he has finished speaking (otherwise it appears when he starts). */
	public boolean ttsTextAfterVoice = true;
	public float ttsMaxDistance = 24f;

	// --- hearing you (Groq speech-to-text, push-to-talk; the key is set in Options > Controls)
	public boolean sttEnabled = true;
	public String sttEndpoint = "https://api.groq.com/openai/v1/audio/transcriptions";
	public String groqSttModel = "whisper-large-v3-turbo";
	public int sttMaxSeconds = 30;

	// --- body
	public float scale = Body.SCALE;
	public float followDistance = Body.FOLLOW_DISTANCE;

	// --- carrying him in your off hand (pick-up key, Options > Controls; default G). Tweak these if he sits oddly.
	/** How far your arm reaches out (1 = normal). */
	public float armStretch = Body.ARM_STRETCH;
	/** Off hand: size and where he sits next to your off arm. */
	public float offhandScale = Body.OFFHAND_SCALE;
	public float offhandX = Body.OFFHAND_X;
	public float offhandY = Body.OFFHAND_Y;
	public float offhandZ = Body.OFFHAND_Z;

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	public static Path path() {
		return FabricLoader.getInstance().getConfigDir().resolve(Body.configFile());
	}

	public static CompanionConfig load() {
		Path p = path();
		try {
			if (Files.exists(p)) {
				CompanionConfig c = GSON.fromJson(Files.readString(p, StandardCharsets.UTF_8), CompanionConfig.class);
				if (c != null) {
					if (c.memoryMessages < 2) c.memoryMessages = 2;
					if (c.scanRadius < 8) c.scanRadius = 32;
					// an older default personality is replaced by the current one (a personality you wrote yourself is kept)
					if (c.personality != null && c.personality.contains("real brains of the team")) c.personality = Body.defaultPersonality();
					c.save(); // writes any newly added fields
					return c;
				}
			}
		} catch (Exception e) {
			AiCompanionClient.LOG.warn("Could not read {}, using defaults", p, e);
		}
		CompanionConfig c = new CompanionConfig();
		c.save();
		return c;
	}

	public void save() {
		try {
			Files.createDirectories(path().getParent());
			Files.writeString(path(), GSON.toJson(this), StandardCharsets.UTF_8);
		} catch (Exception e) {
			AiCompanionClient.LOG.warn("Could not save config", e);
		}
	}

	/** The key without the stray characters people paste around it, like the brackets from "@ai key <key>". */
	public String key() {
		return cleanKey(groqApiKey);
	}

	public static String cleanKey(String k) {
		if (k == null) return "";
		return k.replaceAll("[\\s<>\"'`\\[\\](){}]", "");
	}
}
