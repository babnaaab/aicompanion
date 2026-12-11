package dev.aicompanion;

import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.AL11;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/**
 * Speaks his replies: asks Groq for a WAV, then plays it through
 * Minecraft's own OpenAL context as a 3D sound at his position. Purely client-side.
 */
public final class VoiceOutput {

	/** Decoded mono 16-bit PCM, ready for OpenAL. */
	public record Clip(ByteBuffer pcm, int sampleRate, int frames) {
		public long durationMs(float pitch) {
			return (long) (frames * 1000.0 / sampleRate / Math.max(0.1f, pitch));
		}
	}

	private final HttpClient http = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(3))
			.version(HttpClient.Version.HTTP_1_1)
			.build();

	/** Pitch to play at instead of the config's (used for other players' companions). */
	public float pitchOverride = -1f;

	private float pitch(CompanionConfig cfg) {
		return pitchOverride > 0 ? pitchOverride : cfg.ttsPitch;
	}

	private int source = -1, buffer = -1;
	private boolean pausedByGame;
	private final java.util.ArrayDeque<Clip> queue = new java.util.ArrayDeque<>();
	private long queuedMs;

	/** Plays the clip now, or after the clips already playing/queued (sentence by sentence). */
	public void enqueue(Clip clip, Vec3 pos, CompanionConfig cfg) {
		queuedMs += clip.durationMs(pitch(cfg));
		if (source < 0 && queue.isEmpty()) startClip(clip, pos, cfg);
		else queue.addLast(clip);
	}

	/** Milliseconds of speech still to come (roughly). */
	public long remainingMs() {
		return queuedMs;
	}

	/** Asks Groq for his voice. Completes with a Clip or exceptionally. */
	public CompletableFuture<Clip> synthesize(CompanionConfig cfg, String text) {
		return synthesizeGroq(cfg, text);
	}

	/** Groq (Orpheus): takes at most 200 characters per request, so longer text is split and joined back together. */
	private CompletableFuture<Clip> synthesizeGroq(CompanionConfig cfg, String text) {
		if (!cfg.hasKey()) return CompletableFuture.failedFuture(new IllegalStateException("no Groq API key yet"));
		java.util.List<String> parts = splitForGroq(text.replaceAll("\\[[^\\]]*]", " ").replaceAll("\\s+", " ").trim(), 190);
		if (parts.isEmpty()) return CompletableFuture.failedFuture(new IllegalStateException("nothing to say"));
		CompletableFuture<java.util.List<Clip>> chain = CompletableFuture.completedFuture(new java.util.ArrayList<>());
		for (String part : parts) {
			chain = chain.thenCompose(list -> groqPart(cfg, part).thenApply(c -> { list.add(c); return list; }));
		}
		return chain.thenApply(VoiceOutput::join);
	}

	private CompletableFuture<Clip> groqPart(CompanionConfig cfg, String text) {
		return groqPart(cfg, text, true);
	}

	private CompletableFuture<Clip> groqPart(CompanionConfig cfg, String text, boolean mayRetry) {
		JsonObject body = new JsonObject();
		body.addProperty("model", cfg.groqTtsModel);
		body.addProperty("input", text);
		body.addProperty("voice", cfg.ttsVoice);
		body.addProperty("response_format", "wav");
		HttpRequest req = HttpRequest.newBuilder(URI.create(cfg.ttsEndpoint))
				.timeout(Duration.ofSeconds(30))
				.header("Content-Type", "application/json")
				.header("Authorization", "Bearer " + cfg.groqApiKey.trim())
				.POST(HttpRequest.BodyPublishers.ofString(body.toString()))
				.build();
		return http.sendAsync(req, HttpResponse.BodyHandlers.ofByteArray()).thenCompose(resp -> {
			if (resp.statusCode() == 429) {
				// The free voice allows only a few requests a minute: wait a moment and try again, unless it's the daily limit.
				double wait = resp.headers().firstValue("retry-after").map(v -> {
					try {
						return Double.parseDouble(v.trim());
					} catch (NumberFormatException e) {
						return 999.0;
					}
				}).orElse(999.0);
				if (mayRetry && wait <= 20) {
					java.util.concurrent.Executor later = CompletableFuture.delayedExecutor((long) (wait * 1000) + 250, java.util.concurrent.TimeUnit.MILLISECONDS);
					return CompletableFuture.supplyAsync(() -> null, later).thenCompose(v -> groqPart(cfg, text, false));
				}
				return CompletableFuture.failedFuture(new IllegalStateException(wait > 20
						? "Groq's free voice limit for today is used up" : "Groq's free voice limit is busy right now"));
			}
			if (resp.statusCode() / 100 != 2) {
				String detail = new String(resp.body(), 0, Math.min(300, resp.body().length));
				if (resp.statusCode() == 401) return CompletableFuture.failedFuture(new IllegalStateException("the Groq API key is wrong"));
				if (detail.contains("terms")) return CompletableFuture.failedFuture(new IllegalStateException(
						"accept the Orpheus model terms once at console.groq.com/playground (pick canopylabs/orpheus-v1-english)"));
				return CompletableFuture.failedFuture(new IllegalStateException("Groq voice error " + resp.statusCode() + ": " + detail));
			}
			return CompletableFuture.completedFuture(decode(resp.body()));
		});
	}

	/** Splits at sentence ends, then commas, then spaces, so every piece is at most max characters. */
	static java.util.List<String> splitForGroq(String text, int max) {
		java.util.List<String> out = new java.util.ArrayList<>();
		String rest = text;
		while (rest.length() > max) {
			int cut = -1;
			for (String sep : new String[] { ". ", "! ", "? ", "; ", ", ", " " }) {
				int i = rest.lastIndexOf(sep, max - 1);
				if (i > max / 3) { cut = i + 1; break; }
			}
			if (cut <= 0) cut = max;
			out.add(rest.substring(0, cut).trim());
			rest = rest.substring(cut).trim();
		}
		if (!rest.isBlank()) out.add(rest);
		return out;
	}

	/** Joins clips of the same sample rate into one. */
	static Clip join(java.util.List<Clip> clips) {
		if (clips.size() == 1) return clips.get(0);
		int frames = 0;
		for (Clip c : clips) frames += c.frames();
		ByteBuffer out = ByteBuffer.allocateDirect(frames * 2).order(ByteOrder.nativeOrder());
		for (Clip c : clips) {
			ByteBuffer p = c.pcm().duplicate();
			p.rewind();
			out.put(p);
		}
		out.flip();
		return new Clip(out, clips.get(0).sampleRate(), frames);
	}

	static Clip decode(byte[] wav) {
		try (AudioInputStream in = AudioSystem.getAudioInputStream(new BufferedInputStream(new ByteArrayInputStream(wav)))) {
			AudioFormat src = in.getFormat();
			AudioFormat target = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, src.getSampleRate(), 16,
					src.getChannels(), src.getChannels() * 2, src.getSampleRate(), false);
			byte[] data;
			try (AudioInputStream conv = src.matches(target) ? in : AudioSystem.getAudioInputStream(target, in)) {
				data = conv.readAllBytes();
			}
			int ch = src.getChannels();
			int frames = data.length / (2 * ch);
			ByteBuffer out = ByteBuffer.allocateDirect(frames * 2).order(ByteOrder.nativeOrder());
			for (int i = 0; i < frames; i++) {
				int sum = 0;
				for (int c = 0; c < ch; c++) {
					int idx = (i * ch + c) * 2;
					sum += (short) ((data[idx] & 0xFF) | (data[idx + 1] << 8));
				}
				out.putShort((short) (sum / ch)); // mix down to mono so OpenAL can place it in 3D
			}
			out.flip();
			return new Clip(out, Math.round(src.getSampleRate()), frames);
		} catch (Exception e) {
			throw new IllegalStateException("Could not decode the TTS audio: " + e.getMessage(), e);
		}
	}

	/** Must be called on the render thread. Stops anything still playing. */
	public void play(Clip clip, Vec3 pos, CompanionConfig cfg) {
		stop();
		queuedMs = clip.durationMs(pitch(cfg));
		startClip(clip, pos, cfg);
	}

	private long clipStarted, clipMs;

	/** Called whenever a clip actually starts playing (used to save his voice into Flashback recordings). */
	public java.util.function.Consumer<Clip> onClipStart;
	/** Pauses playback from outside (a paused Flashback replay). */
	public boolean externallyPaused;

	private void startClip(Clip clip, Vec3 pos, CompanionConfig cfg) {
		releaseSource();
		clipStarted = System.currentTimeMillis();
		clipMs = clip.durationMs(pitch(cfg));
		buffer = AL10.alGenBuffers();
		AL10.alBufferData(buffer, AL10.AL_FORMAT_MONO16, clip.pcm(), clip.sampleRate());
		source = AL10.alGenSources();
		AL10.alSourcei(source, AL10.AL_BUFFER, buffer);
		AL10.alSourcef(source, AL10.AL_PITCH, pitch(cfg));
		AL10.alSourcei(source, AL10.AL_SOURCE_RELATIVE, AL10.AL_FALSE);
		// Same linear fall-off Minecraft uses for its own sounds.
		AL10.alSourcei(source, 0xD000 /* AL_DISTANCE_MODEL */, AL11.AL_LINEAR_DISTANCE);
		AL10.alSourcef(source, AL10.AL_MAX_DISTANCE, cfg.ttsMaxDistance);
		AL10.alSourcef(source, AL10.AL_ROLLOFF_FACTOR, 1.0f);
		AL10.alSourcef(source, AL10.AL_REFERENCE_DISTANCE, 0.0f);
		update(pos, cfg);
		AL10.alSourcePlay(source);
		if (onClipStart != null) {
			try {
				onClipStart.accept(clip);
			} catch (Exception e) {
				AiCompanionClient.LOG.warn("Voice clip hook failed", e);
			}
		}
		int err = AL10.alGetError();
		if (err != AL10.AL_NO_ERROR) AiCompanionClient.LOG.warn("OpenAL error {} while starting voice playback", err);
	}

	/** Called every client tick: follows the pup and applies the volume sliders. */
	public void update(Vec3 pos, CompanionConfig cfg) {
		if (source < 0) return;
		Minecraft mc = Minecraft.getInstance();
		AL10.alSource3f(source, AL10.AL_POSITION, (float) pos.x, (float) pos.y + 0.6f, (float) pos.z);
		float vol = mc.options.getFinalSoundSourceVolume(SoundSource.VOICE) * cfg.ttsVolume;
		AL10.alSourcef(source, AL10.AL_GAIN, Math.max(0f, Math.min(1f, vol)));

		int state = AL10.alGetSourcei(source, AL10.AL_SOURCE_STATE);
		boolean paused = mc.isPaused() || externallyPaused;
		if (paused && state == AL10.AL_PLAYING) {
			AL10.alSourcePause(source);
			pausedByGame = true;
		} else if (!paused && pausedByGame) {
			AL10.alSourcePlay(source);
			pausedByGame = false;
		} else if (state == AL10.AL_STOPPED) {
			queuedMs = Math.max(0, queuedMs - clipMs);
			releaseSource();
			Clip next = queue.pollFirst();
			if (next != null) startClip(next, pos, cfg);
			else queuedMs = 0;
		}
	}

	public boolean isPlaying() {
		return source >= 0 || !queue.isEmpty();
	}

	public void stop() {
		queue.clear();
		queuedMs = 0;
		releaseSource();
	}

	private void releaseSource() {
		if (source >= 0) {
			AL10.alSourceStop(source);
			AL10.alDeleteSources(source);
			source = -1;
		}
		if (buffer >= 0) {
			AL10.alDeleteBuffers(buffer);
			buffer = -1;
		}
		pausedByGame = false;
	}
}
