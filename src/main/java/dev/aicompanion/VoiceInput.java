package dev.aicompanion;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.TargetDataLine;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Push-to-talk: records 16 kHz mono 16-bit audio from the default microphone and has Groq turn it into text. */
public final class VoiceInput {
	public static final AudioFormat FORMAT = new AudioFormat(16000f, 16, 1, true, false);

	private final HttpClient http = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(3))
			.version(HttpClient.Version.HTTP_1_1)
			.build();

	private volatile TargetDataLine line;
	private volatile ByteArrayOutputStream pcm;
	private Thread reader;
	private long startedAt;

	public boolean isRecording() {
		return line != null;
	}

	public float secondsRecorded() {
		return line == null ? 0 : (System.currentTimeMillis() - startedAt) / 1000f;
	}

	/** Opens the default microphone. Throws if no microphone is available. */
	public void start() throws Exception {
		if (line != null) return;
		DataLine.Info info = new DataLine.Info(TargetDataLine.class, FORMAT);
		if (!AudioSystem.isLineSupported(info)) throw new IllegalStateException("no microphone that supports 16 kHz mono");
		TargetDataLine l = (TargetDataLine) AudioSystem.getLine(info);
		l.open(FORMAT, 3200);
		ByteArrayOutputStream out = new ByteArrayOutputStream(16000 * 2 * 10);
		pcm = out;
		line = l;
		startedAt = System.currentTimeMillis();
		l.start();
		reader = new Thread(() -> {
			byte[] buf = new byte[3200];
			while (line == l) {
				int n = l.read(buf, 0, buf.length);
				if (n > 0) synchronized (out) { out.write(buf, 0, n); }
			}
		}, "AI Companion microphone");
		reader.setDaemon(true);
		reader.start();
	}

	/** Stops recording and returns the audio as a WAV file, or null if nothing was recording. */
	public byte[] stop() {
		TargetDataLine l = line;
		if (l == null) return null;
		line = null;
		l.stop();
		l.close();
		try {
			if (reader != null) reader.join(500);
		} catch (InterruptedException ignored) {
		}
		byte[] raw;
		synchronized (pcm) {
			raw = pcm.toByteArray();
		}
		return toWav(raw);
	}

	static byte[] toWav(byte[] raw) {
		try (AudioInputStream ais = new AudioInputStream(new ByteArrayInputStream(raw), FORMAT, raw.length / FORMAT.getFrameSize())) {
			ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length + 44);
			AudioSystem.write(ais, AudioFileFormat.Type.WAVE, out);
			return out.toByteArray();
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	/** Sends a WAV to Groq's speech-to-text. */
	public CompletableFuture<String> transcribe(CompanionConfig cfg, byte[] wav) {
		String boundary = "----aicompanion" + UUID.randomUUID().toString().replace("-", "");
		ByteArrayOutputStream body = new ByteArrayOutputStream(wav.length + 1024);
		try {
			field(body, boundary, "response_format", "json");
			field(body, boundary, "temperature", "0.0");
			field(body, boundary, "model", cfg.groqSttModel);
			body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n"
					+ "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8));
			body.write(wav);
			body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
		} catch (Exception e) {
			return CompletableFuture.failedFuture(e);
		}
		HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(cfg.sttEndpoint))
				.timeout(Duration.ofSeconds(60))
				.header("Content-Type", "multipart/form-data; boundary=" + boundary)
				.POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()));
		if (!cfg.hasKey()) return CompletableFuture.failedFuture(new IllegalStateException("no Groq API key yet"));
		rb.header("Authorization", "Bearer " + cfg.groqApiKey.trim());
		HttpRequest req = rb.build();
		return http.sendAsync(req, HttpResponse.BodyHandlers.ofString()).thenApply(resp -> {
			if (resp.statusCode() / 100 != 2) {
				throw new IllegalStateException("Groq couldn't hear you (" + groqProblem(resp.statusCode()) + ")");
			}
			String b = resp.body().trim();
			if (b.startsWith("{")) {
				JsonObject o = JsonParser.parseString(b).getAsJsonObject();
				b = o.has("text") ? o.get("text").getAsString() : "";
			}
			return clean(b);
		});
	}

	static String groqProblem(int status) {
		return switch (status) {
			case 401 -> "the Groq API key is wrong";
			case 429 -> "the free limit is used up for now, try again later";
			case 413 -> "that recording was too long";
			default -> "error " + status;
		};
	}

	/** Removes non-speech markers like [BLANK_AUDIO] or (wind blowing). */
	static String clean(String s) {
		String t = s.replaceAll("\\[[^\\]]*]", " ").replaceAll("\\([^)]*\\)", " ").replaceAll("\\s+", " ").trim();
		return t.matches("[\\p{Punct}\\s]*") ? "" : t;
	}

	private static void field(ByteArrayOutputStream out, String boundary, String name, String value) throws Exception {
		out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n")
				.getBytes(StandardCharsets.UTF_8));
	}
}
