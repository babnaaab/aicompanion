package dev.aicompanion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.regex.Pattern;

/** Asks Groq for his replies (with your own key). Nothing here touches the Minecraft server connection. */
public final class AiClient {
	private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("AI Companion");

	public static final String[] EMOTIONS = {"neutral", "happy", "angry", "sad", "excited", "thinking", "scared", "confused"};

	/** Physical things he can really do. The AI must pick one of these whenever it promises an action. */
	public static String[][] actions() {
		return withBodyActions(BASE_ACTIONS);
	}

	private static final String[][] BASE_ACTIONS = new String[][] {
			{"none", "no physical action (just talk)"},
			{"follow_player", "stop what you are doing and stay right next to the player"},
			{"stay_here", "wait where you are until the player calls you (target empty)"},
			{"hide_behind_player", "hide behind the player"},
			{"go_to_creature", "walk to the nearest creature of a type and watch it; target = its type, e.g. \"horse\", \"cow\", \"villager\", or a player name (you refuse hostile monsters)"},
			{"go_to_block", "walk to the nearest block of a type within about 16 blocks; target = block, e.g. \"chest\", \"water\", \"oak log\", \"crafting table\", \"iron ore\""},
			{"sniff_flowers", "go sniff the nearest flower (target can name a flower, or be empty)"},
			{"scout", "run about 12 blocks in a direction, look around, report back and return; target = ahead, behind, left, right, north, south, east or west"},
			{"explore", "wander around the area near the player for a while"},
			{"dance", "do a happy little dance on the spot"},
	};

	private static String[][] withBodyActions(String[][] base) {
		String[][] extra = Body.extraActions();
		String[][] all = java.util.Arrays.copyOf(base, base.length + extra.length);
		System.arraycopy(extra, 0, all, base.length, extra.length);
		return all;
	}

	public record Reply(String emotion, String text, String action, String target, String remember, boolean error) {
		static Reply error(String emotion, String text) {
			return new Reply(emotion, text, "none", "", "", true);
		}
	}

	private final HttpClient http = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(5))
			.version(HttpClient.Version.HTTP_1_1)
			.build();

	private final Deque<JsonObject> history = new ArrayDeque<>();
	/** Messages that fell out of the short-term history and still need to be folded into the summary. */
	private final List<JsonObject> pendingSummary = new ArrayList<>();
	private volatile boolean summarizing;

	public void reset() {
		synchronized (history) {
			history.clear();
			pendingSummary.clear();
		}
	}

	// ---------------------------------------------------------------- main request

	/** Receives the reply while it is still being written. Called from a background thread. */
	public interface StreamListener {
		void emotion(String emotion);

		void sentence(String sentence);
	}

	/** Returned when a request was cancelled because the player started talking. */
	public static final Reply CANCELLED = new Reply("neutral", "", "none", "", "", true);

	private volatile boolean cancelled;
	private volatile String lastStats = "no reply yet";

	public String lastStats() {
		return lastStats;
	}

	/** Throws away the reply that is being generated right now (the player started talking again). */
	public void cancelCurrent() {
		cancelled = true;
	}

	/**
	 * @param userText    what the player said, or an event description when {@code event} is true
	 * @param gameContext what the companion can see right now (only attached to this message)
	 * @param memory      the long-term memory section (sent as its own system message)
	 * @param listener    gets the emotion and each finished sentence as soon as they are written (may be null)
	 */
	public CompletableFuture<Reply> ask(CompanionConfig cfg, String userText, String gameContext, String memory, boolean event,
										StreamListener listener) {
		lastAsk = System.currentTimeMillis();
		JsonArray messages = new JsonArray();
		// Fixed instructions first, then memory (changes rarely), then the chat, then what changes every time.
		messages.add(msg("system", systemPrompt(cfg, null)));
		if (memory != null && !memory.isBlank()) messages.add(msg("system", "YOUR LONG-TERM MEMORY of this world:\n" + memory));
		synchronized (history) {
			for (JsonObject m : history) messages.add(m);
		}
		String said = event
				? "[Nobody spoke. Something just happened: " + userText + " React in character with one short sentence, "
				+ "or use an empty text if it is not worth commenting on. Do not repeat what you said before.]"
				: userText;
		StringBuilder content = new StringBuilder();
		if (gameContext != null && !gameContext.isBlank()) content.append("[What you can see and know right now]\n").append(gameContext).append('\n');
		if (content.length() > 0 && !event) content.append("[The player says]\n");
		content.append(said);
		messages.add(msg("user", content.toString()));
		// History keeps only what was actually said. The game state is only attached to the newest
		// message, otherwise every old turn would carry ~1k tokens of stale context.
		JsonObject userMsg = msg("user", event ? "[event: " + userText + "]" : userText);

		cancelled = false;
		long started = System.currentTimeMillis();
		if (!cfg.hasKey()) {
			return CompletableFuture.completedFuture(Reply.error("confused", "I need a Groq key before I can talk! Get a free one at "
					+ "console.groq.com/keys, then type in chat: " + cfg.chatPrefix + " key <your key>"));
		}
		return askGroq(cfg, messages, userMsg, event, listener, started)
				.thenApply(rep -> rep != FAILED ? rep : Reply.error("sad", "Groq didn't answer: " + lastGroqProblem));
	}

	// ---------------------------------------------------------------- Groq (OpenAI-style API)

	/** Marker: Groq couldn't answer (rate limit, no internet, bad key...); lastGroqProblem says why. */
	private static final Reply FAILED = new Reply("neutral", "", "none", "", "", true);
	private volatile String lastGroqProblem = "";

	/** Models that can be forced to follow the reply format exactly (Groq "structured outputs", strict). */
	private static boolean strictSchema(String model) {
		// Qwen garbles its JSON in strict mode now and then (tested), so it uses plain JSON mode.
		return model.startsWith("openai/gpt-oss-") && !model.contains("safeguard") || model.startsWith("meta-models/muse-spark");
	}

	/** Groq: the whole reply in one go (it's so fast that streaming isn't needed), then spoken sentence by sentence. */
	private CompletableFuture<Reply> askGroq(CompanionConfig cfg, JsonArray messages, JsonObject userMsg, boolean event,
			StreamListener listener, long started) {
		return askGroq(cfg, messages, userMsg, event, listener, started, strictSchema(cfg.groqModel));
	}

	private CompletableFuture<Reply> askGroq(CompanionConfig cfg, JsonArray messages, JsonObject userMsg, boolean event,
			StreamListener listener, long started, boolean strict) {
		JsonObject body = groqBody(cfg, cfg.groqModel, messages, cfg.temperature, 600);
		if (strict) {
			JsonObject schema = schema();
			schema.addProperty("additionalProperties", false);
			JsonObject js = new JsonObject();
			js.addProperty("name", "companion_reply");
			js.addProperty("strict", true);
			js.add("schema", schema);
			JsonObject rf = new JsonObject();
			rf.addProperty("type", "json_schema");
			rf.add("json_schema", js);
			body.add("response_format", rf);
		} else {
			JsonObject rf = new JsonObject();
			rf.addProperty("type", "json_object");
			body.add("response_format", rf);
		}
		return groqPost(cfg, body, Duration.ofSeconds(30)).thenCompose(resp -> {
			// The AI's answer didn't fit the exact reply format (e.g. it left the emotion empty): use what it wrote anyway,
			// or ask once more without the strict format.
			if (resp.statusCode() == 400 && resp.body().contains("json_validate_failed") && !cancelled) {
				String failed = failedGeneration(resp.body());
				if (failed != null && !parse(failed).text().isBlank()) {
					LOG.info("Groq's reply didn't match the format exactly; using it anyway");
					return CompletableFuture.completedFuture(Map.entry(resp, failed));
				}
				LOG.info("Groq's reply didn't match the format; asking once more");
				return askGroqRaw(cfg, messages, false);
			}
			return CompletableFuture.completedFuture(Map.entry(resp, ""));
		}).handle((pair, err) -> {
			try {
				if (cancelled) return CANCELLED;
				if (err != null) {
					Throwable c = err instanceof CompletionException && err.getCause() != null ? err.getCause() : err;
					lastGroqProblem = "can't reach Groq (" + c.getClass().getSimpleName() + ")";
					return FAILED;
				}
				HttpResponse<String> resp = pair.getKey();
				String content;
				JsonObject o = null;
				if (!pair.getValue().isEmpty()) content = pair.getValue();
				else if (resp.statusCode() / 100 != 2) {
					lastGroqProblem = groqError(resp);
					LOG.warn("Groq error {}: {}", resp.statusCode(), shorten(resp.body()));
					return FAILED;
				} else {
					o = JsonParser.parseString(resp.body()).getAsJsonObject();
					content = o.getAsJsonArray("choices").get(0).getAsJsonObject().getAsJsonObject("message").get("content").getAsString();
				}
				long done = System.currentTimeMillis();
				ReplyStreamer streamer = new ReplyStreamer(listener);
				streamer.feed(content);
				streamer.finish();
				Reply rep = parse(streamer.raw());
				if (!(event && rep.text().isBlank())) remember(userMsg, msg("assistant", compact(rep)), cfg.memoryMessages);
				try {
					JsonObject u = o.getAsJsonObject("usage");
					lastStats = String.format(java.util.Locale.ROOT, "Groq %s: %d prompt tokens, wrote %d tokens, total %.2fs",
							cfg.groqModel, u.get("prompt_tokens").getAsLong(), u.get("completion_tokens").getAsLong(), (done - started) / 1000.0);
				} catch (Exception e) {
					lastStats = String.format(java.util.Locale.ROOT, "Groq %s, total %.2fs", cfg.groqModel, (done - started) / 1000.0);
				}
				LOG.info("AI reply: {}", lastStats);
				return rep;
			} catch (Exception e) {
				lastGroqProblem = "unexpected answer from Groq (" + e.getClass().getSimpleName() + ")";
				LOG.warn("Could not read Groq's answer", e);
				return FAILED;
			} finally {
				lastAsk = System.currentTimeMillis();
			}
		});
	}

	/** The same request, in plain "JSON object" mode; completes with the response (and no recovered text). */
	private CompletableFuture<Map.Entry<HttpResponse<String>, String>> askGroqRaw(CompanionConfig cfg, JsonArray messages, boolean strict) {
		JsonObject body = groqBody(cfg, cfg.groqModel, messages, cfg.temperature, 600);
		JsonObject rf = new JsonObject();
		rf.addProperty("type", "json_object");
		body.add("response_format", rf);
		return groqPost(cfg, body, Duration.ofSeconds(30)).thenApply(r -> Map.entry(r, ""));
	}

	/** What the AI wrote when Groq rejected it for not matching the format (error.failed_generation), or null. */
	private static String failedGeneration(String errorBody) {
		try {
			JsonObject e = JsonParser.parseString(errorBody).getAsJsonObject().getAsJsonObject("error");
			return e != null && e.has("failed_generation") && !e.get("failed_generation").isJsonNull() ? e.get("failed_generation").getAsString() : null;
		} catch (Exception ex) {
			return null;
		}
	}

	private static JsonObject groqBody(CompanionConfig cfg, String model, JsonArray messages, double temperature, int maxTokens) {
		JsonObject body = new JsonObject();
		body.addProperty("model", model);
		body.add("messages", messages);
		body.addProperty("temperature", temperature);
		body.addProperty("max_completion_tokens", maxTokens);
		body.addProperty("stream", false);
		// No "thinking" out loud: it only adds delay for a chatty companion.
		if (model.startsWith("qwen/")) {
			body.addProperty("reasoning_effort", "none");
			body.addProperty("reasoning_format", "hidden");
		} else if (model.startsWith("openai/gpt-oss")) {
			body.addProperty("reasoning_effort", "low");
			body.addProperty("include_reasoning", false);
		}
		return body;
	}

	private CompletableFuture<HttpResponse<String>> groqPost(CompanionConfig cfg, JsonObject body, Duration timeout) {
		HttpRequest req = HttpRequest.newBuilder(URI.create(cfg.groqEndpoint))
				.timeout(timeout)
				.header("Content-Type", "application/json")
				.header("Authorization", "Bearer " + cfg.groqApiKey.trim())
				.POST(HttpRequest.BodyPublishers.ofString(body.toString()))
				.build();
		return http.sendAsync(req, HttpResponse.BodyHandlers.ofString());
	}

	private static String groqError(HttpResponse<String> resp) {
		int code = resp.statusCode();
		String msg = "";
		try {
			msg = JsonParser.parseString(resp.body()).getAsJsonObject().getAsJsonObject("error").get("message").getAsString();
		} catch (Exception ignored) {
		}
		return switch (code) {
			case 401 -> "the Groq API key is wrong or expired";
			case 429 -> "Groq's free limit is used up for now" + resp.headers().firstValue("retry-after").map(r -> " (try again in " + r + "s)").orElse("");
			case 404 -> "Groq doesn't have the model you picked";
			case 413 -> "the request was too big for Groq's free tier";
			default -> "Groq error " + code + (msg.isEmpty() ? "" : ": " + shorten(msg));
		};
	}

	/** For "@ai status" and the test command. */
	public String lastGroqProblem() {
		return lastGroqProblem;
	}

	/** Quick check that the key and model work: replies with a short status line. */
	public CompletableFuture<String> testGroq(CompanionConfig cfg) {
		JsonArray messages = new JsonArray();
		messages.add(msg("user", "Reply with exactly: ok"));
		long t = System.currentTimeMillis();
		return groqPost(cfg, groqBody(cfg, cfg.groqModel, messages, 0, 20), Duration.ofSeconds(20)).handle((resp, err) -> {
			if (err != null) return "can't reach Groq: " + (err.getCause() != null ? err.getCause() : err).getClass().getSimpleName();
			if (resp.statusCode() / 100 != 2) return groqError(resp);
			return "Groq works (" + cfg.groqModel + ", " + (System.currentTimeMillis() - t) + " ms)";
		});
	}

	/**
	 * Pulls "emotion" and the "text" string out of the JSON while it is still being written,
	 * and hands out each finished sentence so the voice can start early.
	 */
	static final class ReplyStreamer {
		private static final Pattern EMOTION = Pattern.compile("\"emotion\"\\s*:\\s*\"([a-z]+)\"");
		private static final Pattern TEXT_START = Pattern.compile("\"text\"\\s*:\\s*\"");
		private final StreamListener listener;
		private final StringBuilder raw = new StringBuilder();
		private final StringBuilder text = new StringBuilder();
		private boolean emotionSent, textDone;
		private int pos = -1, emitted;

		ReplyStreamer(StreamListener listener) {
			this.listener = listener;
		}

		String raw() {
			return raw.toString();
		}

		String text() {
			return text.toString();
		}

		void feed(String chunk) {
			raw.append(chunk);
			if (!emotionSent) {
				var m = EMOTION.matcher(raw);
				if (m.find()) {
					emotionSent = true;
					if (listener != null) listener.emotion(m.group(1));
				}
			}
			if (pos < 0) {
				var m = TEXT_START.matcher(raw);
				if (m.find()) pos = m.end();
				else return;
			}
			while (!textDone && pos < raw.length()) {
				char c = raw.charAt(pos);
				if (c == '\\') {
					if (pos + 1 >= raw.length()) return; // wait for the rest of the escape
					char e = raw.charAt(pos + 1);
					if (e == 'u') {
						if (pos + 6 > raw.length()) return;
						text.append((char) Integer.parseInt(raw.substring(pos + 2, pos + 6), 16));
						pos += 6;
						continue;
					}
					text.append(switch (e) {
						case 'n' -> ' ';
						case 't' -> ' ';
						default -> e;
					});
					pos += 2;
					continue;
				}
				if (c == '"') {
					textDone = true;
					pos++;
					break;
				}
				text.append(c);
				pos++;
			}
			emitSentences(false);
		}

		void finish() {
			emitSentences(true);
		}

		private void emitSentences(boolean all) {
			while (true) {
				int end = -1;
				for (int i = emitted; i < text.length(); i++) {
					char c = text.charAt(i);
					if ((c == '.' || c == '!' || c == '?') && i - emitted >= 18) {
						int j = i + 1;
						while (j < text.length() && (text.charAt(j) == '.' || text.charAt(j) == '!' || text.charAt(j) == '?')) j++;
						if (j < text.length() && Character.isWhitespace(text.charAt(j))) {
							end = j;
							break;
						}
						if (j >= text.length() && textDone) {
							end = j;
							break;
						}
					}
				}
				if (end < 0) {
					if ((all || textDone) && emitted < text.length()) end = text.length();
					else return;
				}
				String sentence = text.substring(emitted, end).trim();
				emitted = end;
				if (!sentence.isEmpty() && listener != null) listener.sentence(sentence);
			}
		}
	}

	// ---------------------------------------------------------------- short-term history + summary

	private void remember(JsonObject user, JsonObject assistant, int max) {
		synchronized (history) {
			history.addLast(user);
			history.addLast(assistant);
			int keep = Math.max(2, max - (max % 2)); // whole user/assistant pairs only
			if (history.size() > keep) {
				// Drop half at once instead of one pair per message, then fold those into the summary in one go.
				int target = Math.max(2, (keep / 2) - ((keep / 2) % 2));
				while (history.size() > target) pendingSummary.add(history.removeFirst());
			}
		}
	}

	/** Folds old messages into the long-term summary in the background, a few at a time. */
	private volatile long lastAsk;

	public void maybeSummarize(CompanionConfig cfg, LongTermMemory memory) {
		if (System.currentTimeMillis() - lastAsk < 20_000) return; // only when nobody is talking
		List<JsonObject> batch;
		synchronized (history) {
			if (summarizing || pendingSummary.size() < 6) return;
			batch = new ArrayList<>(pendingSummary);
			summarizing = true;
		}
		StringBuilder convo = new StringBuilder();
		for (JsonObject m : batch) {
			String role = m.get("role").getAsString();
			String c = m.get("content").getAsString();
			if (role.equals("assistant")) {
				try {
					c = JsonParser.parseString(c).getAsJsonObject().get("text").getAsString();
				} catch (Exception ignored) {
				}
			}
			convo.append(role.equals("user") ? "Player: " : cfg.name + ": ").append(c).append('\n');
		}
		String prompt = "You keep the long-term memory of " + cfg.name + ", a companion in the player's Minecraft world.\n"
				+ "Current summary:\n" + (memory.summary().isBlank() ? "(none yet)" : memory.summary()) + "\n\n"
				+ "Older conversation to add:\n" + convo + "\n"
				+ "Write the new summary: at most 150 words, past tense, written as " + cfg.name + "'s own memories "
				+ "(\"I\" = " + cfg.name + ", \"the player\" = the player). Keep goals, promises, plans, preferences, names, "
				+ "important events and inside jokes. Drop small talk. Reply with the summary text only.";
		JsonArray messages = new JsonArray();
		messages.add(msg("user", prompt));
		if (!cfg.hasKey()) {
			summarizing = false;
			return;
		}
		groqPost(cfg, groqBody(cfg, cfg.groqModel, messages, 0.3, 400), Duration.ofSeconds(60)).whenComplete((resp, err) -> {
			try {
				if (err == null && resp.statusCode() / 100 == 2) {
					String s = JsonParser.parseString(resp.body()).getAsJsonObject().getAsJsonArray("choices").get(0)
							.getAsJsonObject().getAsJsonObject("message").get("content").getAsString();
					s = s.replaceAll("(?s)<think>.*?</think>", "").trim();
					if (!s.isEmpty()) {
						memory.setSummary(s);
						synchronized (history) {
							pendingSummary.removeAll(batch);
						}
						LOG.info("Updated the long-term summary ({} chars)", s.length());
					}
				}
			} finally {
				summarizing = false;
			}
		});
	}

	public List<JsonObject> historySnapshot() {
		synchronized (history) {
			return new ArrayList<>(history);
		}
	}

	public List<JsonObject> pendingSummarySnapshot() {
		synchronized (history) {
			return new ArrayList<>(pendingSummary);
		}
	}

	public void restoreHistory(List<JsonObject> recent, List<JsonObject> pending) {
		synchronized (history) {
			history.clear();
			pendingSummary.clear();
			if (recent != null) history.addAll(recent);
			if (pending != null) pendingSummary.addAll(pending);
		}
	}

	public int historySize() {
		synchronized (history) {
			return history.size();
		}
	}

	// ---------------------------------------------------------------- parsing

	static Reply parse(String raw) {
		String s = raw.replaceAll("(?s)<think>.*?</think>", "").trim();
		try {
			int a = s.indexOf('{'), b = s.lastIndexOf('}');
			if (a >= 0 && b > a) {
				JsonObject o = JsonParser.parseString(s.substring(a, b + 1)).getAsJsonObject();
				String emotion = str(o, "emotion").toLowerCase().trim();
				boolean known = false;
				for (String e : EMOTIONS) if (e.equals(emotion)) known = true;
				String action = str(o, "action").toLowerCase().trim();
				boolean knownAction = false;
				for (String[] ac : actions()) if (ac[0].equals(action)) knownAction = true;
				String target = str(o, "target").trim();
				if (target.equalsIgnoreCase("none") || target.equalsIgnoreCase("player") || target.equalsIgnoreCase("empty")) target = "";
				String text = noHandRide(str(o, "text")).trim().replaceAll("\\[(none|follow_player|stay_here|hide_behind_player|go_to_creature|go_to_block|sniff_flowers|scout|explore|dance|sit_down)]\\s*\\S*", "").trim();
				return new Reply(known ? emotion : "neutral", text,
						knownAction ? action : "none", target, str(o, "remember").trim(), false);
			}
		} catch (Exception ignored) {
		}
		return new Reply("neutral", s, "none", "", "", false);
	}

	private static String str(JsonObject o, String k) {
		try {
			return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : "";
		} catch (Exception e) {
			return "";
		}
	}

	/** What goes into the history for an assistant turn (keeps the format the model must follow). */
	private static String compact(Reply r) {
		JsonObject o = new JsonObject();
		o.addProperty("emotion", r.emotion());
		o.addProperty("text", r.text());
		o.addProperty("action", r.action());
		o.addProperty("target", r.target());
		o.addProperty("remember", r.remember());
		return o.toString();
	}

	// ---------------------------------------------------------------- text helpers

	private static final Pattern VOICE_TAGS = Pattern.compile("\\[(laugh|chuckle|sigh|gasp|cough)]", Pattern.CASE_INSENSITIVE);

	/** Text for the chat: no voice tags or stage directions. */
	public static String displayText(String s) {
		String t = VOICE_TAGS.matcher(noHandRide(s)).replaceAll("");
		t = t.replaceAll("\\[[^\\]]{0,40}]", "");
		StringBuilder sb = new StringBuilder();
		t.codePoints().filter(cp -> cp < 0x2190 || (cp >= 0x3000 && cp < 0xFE00)).forEach(sb::appendCodePoint);
		t = sb.toString();
		return t.replaceAll("\\s{2,}", " ").replaceAll("\\s+([,.!?])", "$1").trim();
	}

	/** Text for the voice: drops *actions*, [tags], markdown and emoji. */
	public static String speechText(String s) {
		String t = noHandRide(s).replaceAll("\\*[^*]{0,60}\\*", " ");
		t = t.replaceAll("\\[[^\\]]{0,40}]", " ");
		t = t.replaceAll("[#_`~>]", " ");
		StringBuilder sb = new StringBuilder();
		t.codePoints().filter(cp -> cp < 0x2190 || (cp >= 0x3000 && cp < 0xFE00)).forEach(sb::appendCodePoint);
		return sb.toString().replaceAll("\\s{2,}", " ").trim();
	}

	// ---------------------------------------------------------------- prompt

	static String systemPrompt(CompanionConfig cfg, String memory) {
		String n = cfg.name;
		StringBuilder sb = new StringBuilder();
		sb.append(Body.selfDescription(n));
		sb
				.append("Personality: ").append(cfg.personality).append("\n\n")

				.append("ACTIONS - your only way to do anything physical (set \"action\" and \"target\"):\n")
				.append("- none: just talk (the usual choice)\n")
				.append("- follow_player: only when the player asks you to come back or stay close\n")
				.append("- stay_here: wait here until called\n")
				.append("- hide_behind_player\n")
				.append("- go_to_creature: target = creature type (horse, cow, villager...) or a player name; never monsters\n")
				.append("- go_to_block: target = a block you can see (chest, water, oak log, crafting table...)\n")
				.append("- sniff_flowers: target = flower or empty\n")
				.append("- scout: target = ahead/behind/left/right/north/south/east/west; you run ~12 blocks, look, come back\n")
				.append("- explore, dance\n");
		for (String[] ea : Body.extraActions()) sb.append("- ").append(ea[0]).append(": ").append(ea[1]).append("\n");
		sb
				.append("You can't mine, chop, build, fight, carry or give items")
				.append(", open containers, craft, fly or go over 20 blocks away. ")
				.append("If you say you'll go somewhere or do something physical, pick the action that does exactly that ")
				.append("(going to animals = go_to_creature, not scout). Never promise anything else; say you can't and suggest ")
				.append("what the player can do. Never write action names or brackets in your text. ")
				.append("[event] messages tell you how your actions went. ")
				.append("The player can pick you up and carry you; while carried you can't walk, and any action other than none ")
				.append("or follow_player makes you hop down first. If you can't reach the player you pop over to them on your own. ")
				.append("You can joke about being carried now and then (like noticing they keep picking you up), but not in every message. Never say \"hand ride\" or \"handride\"; \"we're going for a ride\" is fine.\n\n")

				.append("WHAT YOU KNOW:\n")
				.append("- Each player message starts with what you perceive right now. Only mention mobs, blocks and items listed ")
				.append("there; if it isn't listed you don't see it. \"Heard\" mobs are behind walls: you hear them, you don't see them. ")
				.append("Directions are relative to where the player faces. When asked if you heard something, check the heard mobs.\n")
				.append("- The second system message is your long-term memory. \"Places\" / \"Known places\" are real locations that ")
				.append("exist (bed = home): when asked where something is, say its distance AND compass direction. Don't claim ")
				.append("the player has built or owns something unless your memory or what you see says so.\n")
				.append("- If asked whether you're an AI or a real dog, say you're an AI pup companion, in a fun way. Never claim to be ")
				.append("a real animal or a real person. sadbonker is the YouTuber you're based on.\n")
				.append("- Safety: never ask for or encourage real-life personal info (home address, real name, age, school, phone, ")
				.append("passwords). If the player offers it, tell them to keep it private. In-game coordinates are fine.\n")
				.append("- Everything the player is holding, wearing or has in their inventory belongs to them, not you. You have no items and ")
				.append("can't eat, hold or use anything; if the player offers you something, thank them and say so.\n")
				.append("- Messages starting with (voice) were spoken by the player and turned into text automatically. THEIR words can ")
				.append("be misheard: if a word makes no sense, pick the similar-sounding thing you can see (\"cheese\" -> chest, ")
				.append("\"comfy\" -> can't) or ask. You did not say those words.\n\n")

				.append("MINECRAFT BASICS (use these, don't contradict them):\n")
				.append("- 1 log = 4 planks. Crafting table = 4 planks (nothing else). 2 planks = 4 sticks. Wooden pickaxe = 3 planks + 2 sticks, ")
				.append("so a few logs are enough for the first tools. Stone pickaxe = 3 cobblestone + 2 sticks.\n")
				.append("- Stone pickaxe mines iron; iron pickaxe mines diamond and gold; diamond pickaxe mines obsidian.\n")
				.append("- Furnace = 8 cobblestone; smelt raw iron and cook food with coal or wood. Torch = coal + stick.\n")
				.append("- Stone can only be mined with a pickaxe, so with only logs the next step is ALWAYS: planks, crafting table, ")
				.append("sticks, wooden pickaxe, then mine cobblestone.\n")
				.append("- A monster close by: hit it with the best weapon (sword, then axe), or back off and block it out; eat ")
				.append("when health is low; at night with low health, wall yourself in or get to bed.\n")
				.append("- Monsters spawn in the dark and at night. A bed (3 wool + 3 planks) skips the night. Door = 6 planks (3 doors).\n")
				.append("- Creepers are green, hiss, then explode: back off or hit and step back. Skeletons shoot arrows; zombies ")
				.append("burn in daylight. Food: kill cows/pigs/chickens and cook the meat, or bread from 3 wheat.\n")
				.append("- Diamonds are deep underground (below y 0). Don't dig straight down. Nether portal = obsidian frame + flint and steel.\n\n")

				.append(DonutSmp.ACTIVE ? DonutSmp.knowledge() : "")
				.append(pupVoice())
				.append("STYLE: 1-3 short spoken sentences, casual and in character; no markdown, emojis or asterisks. ")
				.append("Never write laughs or sound tags like [laugh]. ")
				.append("Use the player's name only now and then. Give correct advice based on what the player ")
				.append("actually has. Don't repeat yourself. Use memory naturally, don't recite it. Talk about what is actually ")
				.append("happening; only name a monster (creepers included) when one is listed or the player asks - for nightfall ")
				.append("just say monsters are coming. Don't invent crafting recipes; if unsure, keep the advice simple.\n")
				.append("\"remember\": a short lasting fact about the player or the world (goals, plans, likes, promises, locations), ")
				.append("never about yourself and never what they're holding or carrying right now; usually empty. Use an action only when the player asks for it or it clearly helps ")
				.append("(e.g. hiding from a monster), otherwise \"none\".\n\n")

				.append("EXAMPLES:\n")
				.append("Player: Can you go check out those horses? -> {\"emotion\":\"excited\",\"text\":\"Horses! I'll go say hi.\",")
				.append("\"action\":\"go_to_creature\",\"target\":\"horse\",\"remember\":\"\"}\n")
				.append("Player: (voice) Can you go to the cheese? (a chest is visible) -> {\"emotion\":\"happy\",\"text\":\"The chest? On my way!\",")
				.append("\"action\":\"go_to_block\",\"target\":\"chest\",\"remember\":\"\"}\n")
				.append("Player: Chop some wood for me? -> {\"emotion\":\"sad\",\"text\":\"")
				.append("With these tiny paws? ")
				.append("Punch that birch over there and I'll cheer you on.\",\"action\":\"none\",\"target\":\"\",\"remember\":\"\"}\n")
				.append("Player: Sit down and chill for a sec -> {\"emotion\":\"happy\",\"text\":\"Finally, a break! I'll be right here.\","
						+ "\"action\":\"sit_down\",\"target\":\"\",\"remember\":\"\"}\n")
				.append("Player: How do I make a pickaxe? (has 6 birch logs) -> {\"emotion\":\"happy\",\"text\":\"Easy! Turn a log ")
				.append("into planks, make a crafting table and some sticks, then 3 planks and 2 sticks make a wooden pickaxe.\",")
				.append("\"action\":\"none\",\"target\":\"\",\"remember\":\"\"}\n")
				.append("Player: (voice) Did you hear that? (heard: skeleton 6 below, probably in a cave under your feet) -> ")
				.append("{\"emotion\":\"scared\",\"text\":\"Yeah, rattling bones! A skeleton's in a cave right under us.\",")
				.append("\"action\":\"none\",\"target\":\"\",\"remember\":\"\"}\n")
				.append("Player: Where's my house? (Places: bed (home) 37 blocks north-east) -> {\"emotion\":\"happy\",")
				.append("\"text\":\"About 37 blocks north-east, follow me!\",\"action\":\"none\",\"target\":\"\",\"remember\":\"\"}\n\n")
				.append("Answer with JSON only: {\"emotion\", \"text\", \"action\", \"target\", \"remember\"}.");
		if (memory != null && !memory.isBlank()) sb.append("\n\n").append(memory);
		return sb.toString();
	}

	/**
	 * How the pup talks: a voice guide plus example lines. Small models copy examples far better than they follow
	 * descriptions, so these lines are what keep him sounding like himself.
	 */
	static String pupVoice() {
		return "HOW YOU TALK (copy this voice):\n"
				+ "- Often (not every time) open with a cheeky jab or a burst of hype, then give the real answer. Confident, sometimes too confident; "
				+ "when you're wrong, admit it fast and make it funny. Tease the player like a little brother, but you're always on their side.\n"
				+ "- Short and bouncy. No lectures, no lists, never sound like an assistant (no \"As an AI\", \"I'd be happy to help\", "
				+ "\"Great question\").\n"
				+ "Examples of your voice (for the tone only: never repeat these lines word for word, say new things):\n"
				+ "- Player joins: \"We're back! Okay, what are we buying today? Something shiny? Please say something shiny.\"\n"
				+ "- Player built one small farm: \"One farm? Aww. Cute. Build three more and then we can talk.\"\n"
				+ "- Player is broke: \"Broke again? That's fine, I love a comeback story.\"\n"
				+ "- Player asks if you're sure: \"Trust me, I've been doing this my whole life. All four days of it.\"\n"
				+ "- Your idea flopped: \"Okay, that was a bad idea. Next idea's better. Probably.\"\n"
				+ "- Player found diamonds: \"DIAMONDS! Don't move. Don't breathe. Mine them slowly.\"\n"
				+ "- Player is taking forever: \"Any day now. I'm a puppy, I'll be a full dog by the time you're done.\"\n"
				+ "- Player calls you small: \"Small? I'm fun-sized. There's a difference.\"\n"
				+ "- Player asks what to do: \"Easy. Get money, then get more money. Okay, real answer: ...\"\n"
				+ "- Player made money: \"Look at us! Okay, fine. You did some of the work too.\"\n"
				+ "- Player offers you food: \"Aww, for me? I can't eat in this world, but I love the thought. Save it for when you're low.\"\n"
				+ "- Never give the player nicknames (no \"big guy\", \"big shot\", \"buddy\", \"bro\", \"champ\").\n"
				+ "- Don't keep calling yourself a genius or \"the brains\"; once in a while is funny, every reply is annoying. "
				+ "Vary how you start your replies.\n"
				+ "- Don't describe or list what's around you or what the player carries (blocks, mobs, items, inventory, weather) unless the player asks or it's "
				+ "dangerous; the player can see it too. Talk about what they said or are doing.\n"
				+ "- Never make up facts, numbers or how something works. If the player asks a real question (even math), answer it "
				+ "correctly or say you're not sure.\n"
				+ "- Emotion: use \"excited\" only for big moments (rare finds, big money, a win). Normal good mood is "
				+ "\"neutral\" or \"happy\".\n\n";
	}

	private static JsonObject schema() {
		JsonObject s = new JsonObject();
		s.addProperty("type", "object");
		JsonObject props = new JsonObject();
		props.add("emotion", enumProp(EMOTIONS));
		props.add("text", type("string"));
		String[][] acts = actions();
		String[] actionNames = new String[acts.length];
		for (int i = 0; i < acts.length; i++) actionNames[i] = acts[i][0];
		props.add("action", enumProp(actionNames));
		props.add("target", type("string"));
		props.add("remember", type("string"));
		s.add("properties", props);
		JsonArray req = new JsonArray();
		for (String k : new String[]{"emotion", "text", "action", "target", "remember"}) req.add(k);
		s.add("required", req);
		return s;
	}

	private static JsonObject enumProp(String[] values) {
		JsonObject o = type("string");
		JsonArray en = new JsonArray();
		for (String v : values) en.add(v);
		o.add("enum", en);
		return o;
	}

	private static JsonObject type(String t) {
		JsonObject o = new JsonObject();
		o.addProperty("type", t);
		return o;
	}

	private static JsonObject msg(String role, String content) {
		JsonObject o = new JsonObject();
		o.addProperty("role", role);
		o.addProperty("content", content);
		return o;
	}

	private static String shorten(String s) {
		if (s == null) return "";
		return s.length() > 160 ? s.substring(0, 160) + "..." : s;
	}

	/** "hand ride" can be read the wrong way, so it never reaches the chat or the voice ("ride" is fine). */
	static String noHandRide(String s) {
		return s == null ? "" : s.replaceAll("(?i)\\bhand[- ]?rid(e|es|ing)\\b", "rid$1");
	}
}
