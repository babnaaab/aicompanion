package dev.aicompanion;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.CompletableFuture;

/**
 * AI Companion: a tiny pup that follows you, talks with you by voice and helps you play.
 * Everything runs on Groq with the player's own key. Client-side only: nothing is ever sent to the Minecraft server.
 */
public final class AiCompanionClient implements ClientModInitializer {
	public static final Logger LOG = LoggerFactory.getLogger("AI Companion");

	private static CompanionConfig config;
	private static Pup pup;
	private static final AiClient ai = new AiClient();
	private static final VoiceOutput voice = new VoiceOutput();
	private static final VoiceInput mic = new VoiceInput();
	private static final RecentEvents recent = new RecentEvents();
	private static final LongTermMemory memory = new LongTermMemory();
	private static final Ambient ambient = new Ambient();

	private record PendingEvent(String text, boolean actionResult, long time) {}
	private static final Deque<PendingEvent> events = new ArrayDeque<>();
	private static long lastProactive;
	private static Component pendingChat;
	private static long pendingChatAt;
	private static Speech pendingChatSpeech;

	/** One reply being spoken. */
	private static final class Speech {
		String emotion = "neutral";
		final StringBuilder text = new StringBuilder();
		CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
		int pending;
		boolean spokeAnything;
	}

	private static Speech speech;
	private static boolean currentIsEvent;
	private record Queued(String text, boolean spoken) {}
	private static final Deque<Queued> queuedUser = new ArrayDeque<>();
	private static final Deque<String> recentSentences = new ArrayDeque<>();
	private static final Deque<String> recentReplies = new ArrayDeque<>();
	private static String memoryCache;
	private static long memoryCacheAt;
	private static int memoryCacheVersion = -1;
	private static KeyMapping pushToTalk;
	private static KeyMapping pickUpKey;
	private static KeyMapping lookAtCameraKey;
	private static boolean wasInReplay;

	/** Flashback replays: press at the exact moment he should start (or stop) looking at the camera. */
	static KeyMapping lookAtCameraKey() {
		return lookAtCameraKey;
	}

	public static Pup pup() {
		return pup;
	}

	public static CompanionConfig config() {
		return config;
	}

	private static boolean busy;
	private static boolean transcribing;
	private static boolean ttsWarned;
	private static float lastHealth = -1;

	@Override
	public void onInitializeClient() {
		config = CompanionConfig.load();
		Puppet own = Puppet.load();
		pup = new Pup(own);

		// Shows up in Options > Controls > Key Binds under "AI Companion" and can be rebound there.
		KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath(Pup.MOD_ID, "main"));
		pushToTalk = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.aicompanion.push_to_talk", InputConstants.Type.MOUSE, InputConstants.MOUSE_BUTTON_4, category));
		lookAtCameraKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.aicompanion.look_at_camera", InputConstants.Type.KEYBOARD, InputConstants.KEY_K, category));
		ReplayCompanion.registerPayloads();
		voice.onClipStart = clip -> ReplayCompanion.recordVoice(clip, config.ttsPitch);
		pickUpKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.aicompanion.pick_up", InputConstants.Type.KEYBOARD, InputConstants.KEY_G, category));

		LOG.info("AI Companion loaded ({} bones, {} animations). Talk with '{} <message>' or hold the push-to-talk key.",
				own.model.bones.size(), own.anims.animations.size(), config.chatPrefix);

		ClientTickEvents.END_CLIENT_TICK.register(AiCompanionClient::tick);

		LevelRenderEvents.COLLECT_SUBMITS.register(ctx -> {
			Vec3 cam = ctx.levelState().cameraRenderState.pos;
			if (cam == null) return;
			pup.render(Minecraft.getInstance(), config, ctx.poseStack(), ctx.submitNodeCollector(), cam);
			if (FlashbackCompat.inReplay()) ReplayCompanion.render(Minecraft.getInstance(), ctx.poseStack(), ctx.submitNodeCollector(), cam);
		});

		HudElementRegistry.addLast(Identifier.fromNamespaceAndPath(Pup.MOD_ID, "status"), (g, delta) -> {
			Minecraft mc = Minecraft.getInstance();
			if (mc.gui.hud.isHidden() || FlashbackCompat.inReplay() || config.immersive) return; // F1 / replays / immersive: clean shots
			String text;
			int color;
			if (mic.isRecording()) {
				boolean blink = (System.currentTimeMillis() / 400) % 2 == 0;
				text = (blink ? "● " : "  ") + "Listening... " + String.format("%.1fs", mic.secondsRecorded());
				color = 0xFFFF5555;
			} else if (transcribing) {
				text = "… Transcribing";
				color = 0xFFFFFF55;
			} else if (busy) {
				text = config.name + " is thinking…";
				color = 0xFFAAAAAA;
			} else return;
			int w = mc.font.width(text);
			int x = (g.guiWidth() - w) / 2, y = g.guiHeight() - 72;
			g.fill(x - 4, y - 3, x + w + 4, y + 11, 0x90000000);
			g.text(mc.font, text, x, y, color, true);
		});

		ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
			if (!overlay) memory.onGameMessage(Minecraft.getInstance(), message);
		});
		ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
			if (config.hasKey()) return;
			client.execute(() -> {
				if (client.player == null) return;
				String p = config.chatPrefix;
				say(client.player, Component.literal("[" + config.name + "] Hi! I need a free Groq key to think, talk and hear you:\n"
						+ "1. Go to console.groq.com/keys and make a key (free account).\n"
						+ "2. Type in chat: " + p + " key gsk_... (paste the whole key, without < >)\n"
						+ "Then hold your push-to-talk key (Options > Controls) to talk to me, or type " + p + " <message>.")
						.withStyle(ChatFormatting.YELLOW));
			});
		});
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
			memory.unload(ai);
			ambient.reset();
			recent.clear();
			synchronized (events) {
				events.clear();
			}
		});

		// Messages starting with the prefix are cancelled here, so they are never sent to the server.
		ClientSendMessageEvents.ALLOW_CHAT.register(message -> {
			String prefix = config.chatPrefix;
			if (!message.regionMatches(true, 0, prefix, 0, prefix.length())) return true;
			handleCommand(message.substring(prefix.length()).trim());
			return false;
		});
	}

	// ------------------------------------------------------------------ tick

	private static void tick(Minecraft mc) {
		if (mc.player == null) {
			if (mic.isRecording()) mic.stop();
			voice.stop();
			lastHealth = -1;
			return;
		}
		if (FlashbackCompat.inReplay()) {
			// Watching a Flashback replay: the live companion sleeps; the recorded one is shown instead.
			if (pup.isActive()) pup.deactivate();
			if (mic.isRecording()) mic.stop();
			voice.stop();
			wasInReplay = true;
			ReplayCompanion.replayTick(mc, config);
			return;
		}
		if (wasInReplay) {
			wasInReplay = false;
			ReplayCompanion.reset();
		}
		pushToTalk(mc);
		while (pickUpKey.consumeClick()) togglePickUp(mc);
		voice.update(pup.position(), config);
		if (pendingChat != null && (System.currentTimeMillis() >= pendingChatAt
				|| (!voice.isPlaying() && (pendingChatSpeech == null || pendingChatSpeech.pending == 0)))) flushPendingChat();
		if (mc.isPaused()) return;
		pup.tick(mc, config);
		ReplayCompanion.recordTick(mc, pup, config);
		DonutSmp.update(mc, config);
		recent.tick(mc, config);
		memory.tick(mc, ai);
		ambient.tick(mc, config, memory);
		reactToDamage(mc);
		if (!busy && mc.level.getGameTime() % 100 == 0) ai.maybeSummarize(config, memory);
		processEvents(mc);
	}

	// ------------------------------------------------------------------ things that happen without the player speaking

	/** Something worth a spontaneous comment (death, new biome, boss...). Subject to the cooldown. */
	public static void queueEvent(String text) {
		synchronized (events) {
			events.addLast(new PendingEvent(text, false, System.currentTimeMillis()));
			while (events.size() > 6) events.removeFirst();
		}
	}

	/** Something that needs a quick reaction (monster right there, health low): skips the cooldown. */
	public static void queueUrgent(String text) {
		queueActionResult(text);
	}

	/** The outcome of an action the AI chose. Always reported, so it knows what really happened. */
	public static void queueActionResult(String text) {
		synchronized (events) {
			events.addLast(new PendingEvent(text, true, System.currentTimeMillis()));
			while (events.size() > 6) events.removeFirst();
		}
	}

	private static void processEvents(Minecraft mc) {
		if (busy || mic.isRecording() || transcribing || voice.isPlaying() || pendingChat != null
				|| (speech != null && speech.pending > 0) || !queuedUser.isEmpty()) return;
		long now = System.currentTimeMillis();
		StringBuilder sb = new StringBuilder();
		boolean any;
		synchronized (events) {
			events.removeIf(e -> now - e.time() > (e.actionResult() ? 90_000 : 60_000));
			if (events.isEmpty()) return;
			boolean hasResult = events.stream().anyMatch(PendingEvent::actionResult);
			boolean cooled = now - lastProactive > config.proactiveCooldownSeconds * 1000L;
			if (now - lastProactive < 6000) return; // never talk on his own twice within a few seconds
			if (!hasResult && (!config.proactive || !cooled)) return;
			for (PendingEvent e : events) {
				if (!e.actionResult() && !config.proactive) continue;
				if (sb.length() > 0) sb.append(' ');
				sb.append(e.text());
			}
			events.clear();
			any = sb.length() > 0;
		}
		if (!any || mc.player == null) return;
		lastProactive = now;
		ambient.touch(config);
		request(mc, sb.toString(), true);
	}

	/** Pick him up (he sits in your off hand, like a totem) or put him back down. Client-only. */
	private static void togglePickUp(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p == null || mc.gui.screen() != null) return;
		if (pup.isHeld()) {
			pup.putDown(mc);
			return;
		}
		if (!pup.canBePickedUp(p)) {
			if (!config.immersive) p.sendOverlayMessage(Component.literal("Get close to " + config.name + " and look at him to pick him up").withStyle(ChatFormatting.GRAY));
			return;
		}
		pup.pickUp(p);
		queueActionResult("The player just picked you up and is holding you in their hand.");
	}

	private static void pushToTalk(Minecraft mc) {
		boolean down = pushToTalk.isDown() && mc.gui.screen() == null;
		if (down && !mic.isRecording() && config.sttEnabled && !transcribing) {
			try {
				mic.start();
			} catch (Exception e) {
				LOG.warn("Could not open the microphone", e);
				say(mc.player, Component.literal("[" + config.name + "] I can't open your microphone: " + e.getMessage()).withStyle(ChatFormatting.RED));
				while (pushToTalk.consumeClick()) { }
			}
		} else if (mic.isRecording() && (!down || mic.secondsRecorded() > config.sttMaxSeconds)) {
			float secs = mic.secondsRecorded();
			byte[] wav = mic.stop();
			if (wav == null || secs < 0.35f) return;
			transcribing = true;
			mic.transcribe(config, wav).whenComplete((text, err) -> mc.execute(() -> {
				transcribing = false;
				LocalPlayer p = mc.player;
				if (p == null) return;
				if (err != null) {
					LOG.warn("Speech-to-text failed", err);
					say(p, Component.literal("[" + config.name + "] I couldn't hear you: " + rootMessage(err)).withStyle(ChatFormatting.RED));
					return;
				}
				if (text.isBlank()) {
					if (!config.immersive) p.sendOverlayMessage(Component.literal("(didn't catch that)").withStyle(ChatFormatting.DARK_GRAY));
					return;
				}
				talk(text, true);
			}));
		}
	}

	// ------------------------------------------------------------------ chat + commands

	private static String rootMessage(Throwable t) {
		while (t.getCause() != null && t.getCause() != t) t = t.getCause();
		return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
	}

	private static void handleCommand(String text) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null) return;
		if (text.toLowerCase().startsWith("key ")) text = "groq " + text.substring(4).trim();
		String lower = text.toLowerCase();
		String p = config.chatPrefix;

		if (text.isEmpty() || lower.equals("help")) {
			say(player, Component.literal("Talk: " + p + " <message>, or hold your push-to-talk key (Options > Controls).\n"
					+ p + " key gsk_...  |  " + p + " groq test  |  " + p + " status  |  " + p + " reset  |  " + p + " reload\n"
					+ p + " name <name>  |  " + p + " personality <description>  |  " + p + " proactive on/off  |  " + p + " donut on/off/auto\n"
					+ p + " remember <fact>  |  " + p + " forget <text>  |  " + p + " place <name>  |  " + p + " memory  |  " + p + " wipe memory\n"
					+ p + " voice on/off/<autumn|diana|hannah|austin|daniel|troy>  |  " + p + " pitch <number>  |  " + p + " mic on/off\n"
					+ p + " immersive on/off (hide his text and status, for recording)  |  " + p + " cues (Flashback replays)")
					.withStyle(ChatFormatting.GRAY));
			return;
		}
		if (lower.equals("reset")) {
			ai.reset();
			recent.clear();
			queuedUser.clear();
			say(player, gray(config.name + " forgot the recent conversation (long-term memory is kept; '" + p + " wipe memory' clears it)."));
			return;
		}
		if (lower.equals("reload")) {
			config = CompanionConfig.load();
			pup.clearTextureCache();
			say(player, gray("Config reloaded."));
			return;
		}
		if (lower.equals("status")) {
			say(player, gray("Groq " + config.groqModel + (config.hasKey() ? "" : " (no key yet)")
					+ (ai.lastGroqProblem().isEmpty() ? "" : " (last problem: " + ai.lastGroqProblem() + ")")
					+ " | memory " + ai.historySize() + "/" + config.memoryMessages
					+ " messages | voice " + (config.ttsEnabled ? config.ttsVoice : "off")
					+ " (pitch " + config.ttsPitch + ") | mic " + (config.sttEnabled ? "on" : "off")
					+ " | push-to-talk: " + pushToTalk.getTranslatedKeyMessage().getString()));
			say(player, gray("Last reply: " + ai.lastStats()));
			return;
		}
		if (lower.startsWith("remember ")) {
			memory.remember(mc, text.substring("remember ".length()).trim(), "player");
			say(player, gray(config.name + " will remember that."));
			return;
		}
		if (lower.startsWith("forget ")) {
			boolean ok = memory.forget(text.substring("forget ".length()).trim());
			say(player, gray(ok ? "Forgotten." : "Nothing in memory matched that."));
			return;
		}
		if (lower.startsWith("place ")) {
			String name = text.substring("place ".length()).trim();
			memory.setPlace(name, player, mc, true);
			say(player, gray("Saved this spot as \"" + name + "\"."));
			return;
		}
		if (lower.equals("memory")) {
			memory.save(ai);
			say(player, gray("Memory: " + memory.factCount() + " facts, " + memory.journalCount() + " journal entries, "
					+ ai.historySize() + " recent messages. Summary: " + (memory.summary().isBlank() ? "(none yet)" : memory.summary())));
			return;
		}
		if (lower.equals("wipe memory confirm")) {
			memory.clearAll(ai);
			say(player, gray(config.name + "'s memory of this world was wiped."));
			return;
		}
		if (lower.equals("wipe memory")) {
			say(player, gray("This deletes everything " + config.name + " remembers about this world. Type '" + p + " wipe memory confirm' to do it."));
			return;
		}
		if (lower.equals("proactive on") || lower.equals("proactive off")) {
			config.proactive = lower.endsWith("on");
			config.save();
			say(player, gray("Spontaneous comments " + (config.proactive ? "on" : "off") + "."));
			return;
		}
		if (lower.startsWith("personality ")) {
			config.personality = text.substring("personality ".length()).trim();
			config.save();
			ai.reset();
			say(player, gray("New personality saved: " + config.personality));
			return;
		}
		if (lower.equals("groq") || lower.startsWith("groq ")) {
			String arg = text.length() > 4 ? text.substring(4).trim() : "";
			String la = arg.toLowerCase(java.util.Locale.ROOT);
			if (arg.isEmpty() || la.equals("test")) {
				if (!config.hasKey()) {
					say(player, gray("No Groq key yet. Get a free one at console.groq.com/keys, then type: " + p + " key gsk_..."));
					return;
				}
				say(player, gray("Testing Groq..."));
				ai.testGroq(config).thenAccept(r -> mc.execute(() -> say(player, gray(r))));
				return;
			}
			if (la.startsWith("model ")) {
				config.groqModel = arg.substring(6).trim();
				config.save();
				say(player, gray("Groq model: " + config.groqModel));
				return;
			}
			if (CompanionConfig.cleanKey(arg).startsWith("gsk_") || arg.length() > 30) {
				arg = CompanionConfig.cleanKey(arg);
				config.groqApiKey = arg;
				config.save();
				ai.reset();
				say(player, gray("Groq key saved (" + arg.substring(0, Math.min(8, arg.length())) + "..., only in your config) - testing..."));
				ai.testGroq(config).thenAccept(r -> mc.execute(() -> say(player, gray(r))));
				return;
			}
			say(player, gray(p + " key gsk_...  |  " + p + " groq test  |  " + p + " groq model <id>"));
			return;
		}
		if (lower.equals("immersive") || lower.startsWith("immersive ")) {
			String arg = lower.substring(9).trim();
			config.immersive = arg.isEmpty() ? !config.immersive : arg.equals("on");
			config.save();
			say(player, gray(config.immersive
					? "Immersive mode on: no status box and no chat lines. " + p + " immersive off to bring them back."
					: "Immersive mode off: status box and chat lines are back."));
			return;
		}
		if (lower.equals("cues") || lower.startsWith("cues ")) {
			if (!FlashbackCompat.inReplay()) {
				say(player, gray("Open a Flashback replay first. Then press K (Options > Controls) at the moment "
						+ config.name + " should look at the camera, and again when he should stop."));
				return;
			}
			if (lower.equals("cues clear")) {
				ReplayCompanion.clearCues();
				say(player, gray("Removed all look-at-camera cues in this replay."));
				return;
			}
			say(player, gray("This replay: " + ReplayCompanion.describeCues() + "  |  " + p + " cues clear"));
			return;
		}
		if (lower.equals("donut") || lower.startsWith("donut ")) {
			String arg = lower.length() > 5 ? lower.substring(5).trim() : "";
			if (arg.equals("on") || arg.equals("off") || arg.equals("auto")) {
				config.donutMode = arg;
				config.save();
				DonutSmp.update(mc, config);
				ai.reset();
				say(player, gray("Donut SMP mode: " + arg + (DonutSmp.ACTIVE ? " (active now)" : " (not active here)")));
				return;
			}
			say(player, gray("Donut SMP mode " + config.donutMode + (DonutSmp.ACTIVE ? " (active here)" : " (not active here)")));
			say(player, gray(p + " donut on/off/auto"));
			return;
		}
		if (lower.startsWith("name ")) {
			String nn = text.substring("name ".length()).trim();
			if (!nn.isEmpty()) {
				config.name = nn;
				config.save();
				ai.reset();
				say(player, gray("Your companion is now called " + nn + "."));
			}
			return;
		}
		if (lower.equals("voice on") || lower.equals("voice off")) {
			config.ttsEnabled = lower.endsWith("on");
			if (!config.ttsEnabled) voice.stop();
			config.save();
			say(player, gray("Voice " + (config.ttsEnabled ? "on" : "off") + "."));
			return;
		}
		if (lower.startsWith("voice ")) {
			config.ttsVoice = text.substring("voice ".length()).trim().toLowerCase(java.util.Locale.ROOT);
			config.save();
			say(player, gray("Voice set to \"" + config.ttsVoice + "\" (autumn, diana, hannah, austin, daniel or troy). Say something to hear it."));
			return;
		}
		if (lower.equals("mic on") || lower.equals("mic off")) {
			config.sttEnabled = lower.endsWith("on");
			config.save();
			say(player, gray("Push-to-talk " + (config.sttEnabled ? "on" : "off") + "."));
			return;
		}
		if (lower.startsWith("pitch ")) {
			try {
				config.ttsPitch = Math.max(0.5f, Math.min(2.0f, Float.parseFloat(lower.substring(6).trim())));
				config.save();
				say(player, gray("Voice pitch set to " + config.ttsPitch));
			} catch (NumberFormatException e) {
				say(player, gray("Usage: " + p + " pitch 1.65"));
			}
			return;
		}
		talk(text, false);
	}

	/** Sends something the player said (typed or spoken) to the AI. Never drops it. */
	private static void talk(String text, boolean spoken) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null) return;
		if (FlashbackCompat.inReplay()) return; // he's only a recording in replays
		ambient.touch(config);
		if (busy && currentIsEvent) {
			// He was only commenting on something by himself: the player matters more, so interrupt that.
			ai.cancelCurrent();
			voice.stop();
			busy = false;
		}
		if (!config.immersive) {
			say(player, Component.literal((spoken ? "[voice] " : "") + "You \u2192 " + config.name + ": ").withStyle(ChatFormatting.DARK_GRAY)
					.append(Component.literal(text).withStyle(ChatFormatting.GRAY)));
		}
		if (busy) {
			queuedUser.addLast(new Queued(text, spoken)); // answered right after the current reply
			return;
		}
		flushPendingChat();
		voice.stop();
		synchronized (events) {
			events.removeIf(e -> !e.actionResult()); // he's talking with the player now, skip stale small talk
		}
		request(mc, phrase(text, spoken), false);
	}

	private static String phrase(String text, boolean spoken) {
		return spoken ? "(voice) " + text : text;
	}

	/** Starts a request; the reply is spoken as soon as it arrives. */
	private static void request(Minecraft mc, String text, boolean event) {
		LocalPlayer player = mc.player;
		if (player == null) return;
		busy = true;
		currentIsEvent = event;
		pup.setWaiting(true);
		Speech sp = new Speech();
		speech = sp;
		String context = config.sendGameContext
				? Perception.describe(mc, player, pup, config, recent, memory.placesRelative(mc)) : null;
		String mem = memoryText(mc);
		ai.ask(config, text, context, mem, event, new AiClient.StreamListener() {
			@Override
			public void emotion(String emotion) {
				mc.execute(() -> sp.emotion = emotion);
			}

			@Override
			public void sentence(String sentence) {
				// Collected and spoken as one piece when the reply is complete: the free voice only allows a few
				// requests a minute (and about 100 a day), so one request per reply instead of one per sentence.
				mc.execute(() -> sp.text.append(sentence).append(' '));
			}
		}).thenAccept(reply -> mc.execute(() -> deliver(reply, sp)));
	}

	private static void speakSentence(Minecraft mc, Speech sp, String sentence) {
		if (!config.ttsEnabled || sp != speech) return;
		String spoken = AiClient.speechText(sentence);
		if (spoken.isBlank()) return;
		String key = spoken.toLowerCase().replaceAll("[^a-z0-9 ]", "").trim();
		if (recentSentences.contains(key)) return; // never say the exact same line twice in a row
		recentSentences.addLast(key);
		while (recentSentences.size() > 12) recentSentences.removeFirst();
		sp.pending++;
		sp.spokeAnything = true;
		sp.chain = sp.chain.thenCompose(v -> voice.synthesize(config, spoken).handle((clip, err) -> {
			mc.execute(() -> {
				sp.pending--;
				if (err != null) {
					LOG.warn("Text-to-speech failed: {}", err.toString());
					if (!ttsWarned && mc.player != null && !rootMessage(err).contains("busy right now")) {
						ttsWarned = true;
						say(mc.player, Component.literal("[" + config.name + "] My voice isn't working (" + rootMessage(err)
								+ "), so I'll just type for now.").withStyle(ChatFormatting.RED));
					}
					return;
				}
				ttsWarned = false;
				if (sp != speech || mc.player == null) return; // interrupted
				voice.enqueue(clip, pup.position(), config);
				pup.setWaiting(false);
				pup.reactFor(sp.emotion, voice.remainingMs() + 300);
			});
			return null;
		}));
	}

	/** The reply is complete: show it (after the voice), act on it, then answer anything queued. */
	private static void deliver(AiClient.Reply reply, Speech sp) {
		Minecraft mc = Minecraft.getInstance();
		if (reply == AiClient.CANCELLED) {
			if (sp == speech) {
				busy = false;
				pup.setWaiting(false);
			}
			nextQueued();
			return;
		}
		busy = false;
		if (!reply.error() && sp.text.length() > 0) speakSentence(mc, sp, sp.text.toString().trim());
		if (!sp.spokeAnything) pup.setWaiting(false);
		LocalPlayer p = mc.player;
		if (p != null) {
			String shown = AiClient.displayText(reply.text());
			if (reply.error()) {
				pup.setWaiting(false);
				say(p, Component.literal("[" + config.name + "] " + shown).withStyle(ChatFormatting.RED));
			} else {
				act(reply);
				String key = shown.toLowerCase().replaceAll("[^a-z0-9 ]", "").trim();
				if (config.immersive) {
					if (!sp.spokeAnything) pup.react(reply.emotion(), shown.length());
				} else if (!shown.isBlank() && !recentReplies.contains(key)) {
					recentReplies.addLast(key);
					while (recentReplies.size() > 6) recentReplies.removeFirst();
					Component line = Component.literal("<" + config.name + "> ").withStyle(ChatFormatting.GOLD)
							.append(Component.literal(shown).withStyle(ChatFormatting.WHITE));
					if (sp.spokeAnything && config.ttsTextAfterVoice) {
						flushPendingChat();
						pendingChat = line; // appears when he has finished speaking
						pendingChatSpeech = sp;
						pendingChatAt = System.currentTimeMillis() + 60_000;
					} else {
						say(p, line);
						if (!sp.spokeAnything) pup.react(reply.emotion(), shown.length());
					}
				}
			}
		}
		nextQueued();
	}

	private static void nextQueued() {
		if (busy) return;
		Queued q = queuedUser.pollFirst();
		if (q == null) return;
		// Merge everything said while he was busy into one message.
		StringBuilder sb = new StringBuilder(phrase(q.text(), q.spoken()));
		while (!queuedUser.isEmpty()) {
			Queued n = queuedUser.pollFirst();
			sb.append(" ").append(phrase(n.text(), n.spoken()));
		}
		request(Minecraft.getInstance(), sb.toString(), false);
	}

	private static void flushPendingChat() {
		Component c = pendingChat;
		pendingChat = null;
		pendingChatSpeech = null;
		LocalPlayer p = Minecraft.getInstance().player;
		if (c != null && p != null) say(p, c);
	}

	/** The memory block changes rarely, so it is rebuilt only when something new was remembered. */
	private static String memoryText(Minecraft mc) {
		long now = System.currentTimeMillis();
		if (memoryCache == null || memoryCacheVersion != memory.version() || now - memoryCacheAt > 5 * 60_000) {
			memoryCache = memory.describe(mc);
			memoryCacheAt = now;
			memoryCacheVersion = memory.version();
		}
		return memoryCache;
	}

	/** Applies the non-verbal parts of a reply: the action and anything to remember. */
	private static void act(AiClient.Reply reply) {
		Minecraft mc = Minecraft.getInstance();
		if (!reply.remember().isBlank()) {
			memory.remember(mc, reply.remember(), "ai");
			LOG.info("Companion will remember: {}", reply.remember());
		}
		String problem = pup.perform(reply.action(), reply.target(), mc);
		if (problem != null) pup.addNote("couldn't do what you said: " + problem);
	}

	private static Component gray(String s) {
		return Component.literal(s).withStyle(ChatFormatting.GRAY);
	}

	private static void say(LocalPlayer player, Component c) {
		player.sendSystemMessage(c);
	}

	private static void reactToDamage(Minecraft mc) {
		LocalPlayer p = mc.player;
		float h = p.getHealth();
		if (lastHealth >= 0 && h < lastHealth - 0.5f && !busy && !voice.isPlaying()) {
			pup.react(h <= 6 ? "scared" : "angry", 40);
		}
		lastHealth = h;
	}
}
