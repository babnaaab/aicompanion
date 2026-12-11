package dev.aicompanion;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Everything the companion remembers about one world or server, saved to
 * config/aicompanion/memory/<world>.json so it survives restarts.
 */
public final class LongTermMemory {

	// ---------------------------------------------------------------- saved data

	public static final class Fact {
		public long day;
		public String text;
		public String source; // "ai" or "player"
	}

	public static final class Entry {
		public long day;
		public String text;
	}

	public static final class Place {
		public String dimension;
		public int x, y, z;
		public long day;
	}

	static final class Data {
		int version = 1;
		String world;
		String summary = "";
		List<Fact> facts = new ArrayList<>();
		List<Entry> journal = new ArrayList<>();
		Map<String, Place> places = new LinkedHashMap<>();
		Set<String> biomesSeen = new LinkedHashSet<>();
		Set<String> itemsSeen = new LinkedHashSet<>();
		int deaths;
		long lastDayLogged = -1;
		List<JsonObject> recentChat = new ArrayList<>();
		List<JsonObject> pendingSummary = new ArrayList<>();
	}

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
	private static final int MAX_FACTS = 60, MAX_JOURNAL = 120;
	private static final String[] NOTABLE_ITEMS = {
			"diamond", "netherite", "emerald", "iron_ingot", "raw_iron", "gold_ingot", "copper_ingot", "ender_pearl",
			"ender_eye", "blaze_rod", "elytra", "totem_of_undying", "trident", "_pickaxe", "_sword", "_axe", "_chestplate",
			"_helmet", "_boots", "_leggings", "water_bucket", "lava_bucket", "_bed", "shield", "bow", "crossbow",
			"enchanted_book", "obsidian", "flint_and_steel", "golden_apple", "saddle", "name_tag", "spyglass", "map",
			"compass", "nether_star", "dragon_egg", "heart_of_the_sea", "beacon", "mace", "wind_charge", "breeze_rod"
	};

	private Data data;
	private int version;

	/** Changes when facts, places or the summary change (not for every journal line). */
	public int version() {
		return version;
	}
	private Path file;
	private boolean dirty;
	private long lastSave;
	private int scanTicks;

	// ---------------------------------------------------------------- lifecycle

	/** Called every tick: loads the right memory file when the world changes and records events. */
	public void tick(Minecraft mc, AiClient ai) {
		LocalPlayer p = mc.player;
		if (p == null || mc.level == null) return;
		String key = worldKey(mc);
		if (data == null || !key.equals(data.world)) {
			save(ai);
			load(key, ai);
		}
		long day = day(mc);
		if (day > data.lastDayLogged) {
			if (data.lastDayLogged >= 0) journal(day, "a new day began (day " + day + ")");
			data.lastDayLogged = day;
			dirty = true;
		}
		if (++scanTicks % 40 == 0) {
			String biome = mc.level.getBiome(p.blockPosition()).unwrapKey()
					.map(k -> k.identifier().getPath().replace('_', ' ')).orElse(null);
			if (biome != null && data.biomesSeen.add(biome) && data.biomesSeen.size() > 1) {
				journal(day, "discovered a new biome: " + biome);
			}
			scanInventory(p, day);
			if (p.isSleeping()) setPlace("bed (home)", p, mc, false);
		}
		if (dirty && System.currentTimeMillis() - lastSave > 30_000) save(ai);
	}

	private void scanInventory(LocalPlayer p, long day) {
		for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
			ItemStack s = p.getInventory().getItem(i);
			if (s.isEmpty()) continue;
			String id = BuiltInRegistries.ITEM.getKey(s.getItem()).getPath();
			if (data.itemsSeen.contains(id)) continue;
			data.itemsSeen.add(id);
			dirty = true;
			for (String n : NOTABLE_ITEMS) {
				if (id.contains(n)) {
					journal(day, "the player got their first " + s.getHoverName().getString().toLowerCase(Locale.ROOT));
					break;
				}
			}
		}
	}

	/** Death and advancement messages arrive as translated system chat. */
	public void onGameMessage(Minecraft mc, Component message) {
		if (data == null || mc.player == null) return;
		if (!(message.getContents() instanceof TranslatableContents tc)) return;
		String key = tc.getKey();
		String me = mc.player.getName().getString();
		boolean aboutMe = false;
		for (Object a : tc.getArgs()) {
			String s = a instanceof Component c ? c.getString() : String.valueOf(a);
			if (s.equals(me)) aboutMe = true;
		}
		if (!aboutMe) return;
		long day = day(mc);
		if (key.startsWith("death.")) {
			data.deaths++;
			String cause = message.getString().replace(me, "the player");
			journal(day, "the player died: " + cause + " (death #" + data.deaths + ")");
			setPlace("last death spot", mc.player, mc, true);
			AiCompanionClient.queueEvent("The player just died: " + cause + ". That is death number " + data.deaths + ".");
		} else if (key.startsWith("chat.type.advancement.")) {
			String adv = message.getString().replace(me, "the player");
			journal(day, adv);
			AiCompanionClient.queueEvent(adv + ".");
		}
	}

	private void load(String key, AiClient ai) {
		file = dir().resolve(safe(key) + ".json");
		Data d = null;
		try {
			if (Files.exists(file)) d = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), Data.class);
		} catch (Exception e) {
			AiCompanionClient.LOG.warn("Could not read memory file {}", file, e);
		}
		if (d == null) d = new Data();
		d.world = key;
		data = d;
		version++;
		ai.restoreHistory(d.recentChat, d.pendingSummary);
		AiCompanionClient.LOG.info("Loaded companion memory for '{}': {} facts, {} journal entries", key, d.facts.size(), d.journal.size());
		lastSave = System.currentTimeMillis();
	}

	public void save(AiClient ai) {
		if (data == null || file == null) return;
		try {
			data.recentChat = ai.historySnapshot();
			data.pendingSummary = ai.pendingSummarySnapshot();
			Files.createDirectories(file.getParent());
			Files.writeString(file, GSON.toJson(data), StandardCharsets.UTF_8);
			dirty = false;
			lastSave = System.currentTimeMillis();
		} catch (Exception e) {
			AiCompanionClient.LOG.warn("Could not save memory", e);
		}
	}

	public void unload(AiClient ai) {
		save(ai);
		data = null;
		file = null;
	}

	// ---------------------------------------------------------------- writing

	public void remember(Minecraft mc, String text, String source) {
		if (data == null || text == null) return;
		String t = text.trim();
		if (t.isEmpty() || t.length() > 300) return;
		for (Fact f : data.facts) if (f.text.equalsIgnoreCase(t)) return;
		Fact f = new Fact();
		f.day = day(mc);
		f.text = t;
		f.source = source;
		data.facts.add(f);
		version++;
		while (data.facts.size() > MAX_FACTS) data.facts.remove(0);
		dirty = true;
	}

	public boolean forget(String text) {
		if (data == null) return false;
		String q = text.toLowerCase(Locale.ROOT);
		boolean removed = data.facts.removeIf(f -> f.text.toLowerCase(Locale.ROOT).contains(q));
		removed |= data.places.keySet().removeIf(k -> k.toLowerCase(Locale.ROOT).contains(q));
		if (removed) { dirty = true; version++; }
		return removed;
	}

	public void setPlace(String name, LocalPlayer p, Minecraft mc, boolean overwrite) {
		if (data == null) return;
		Place old = data.places.get(name);
		int x = p.blockPosition().getX(), y = p.blockPosition().getY(), z = p.blockPosition().getZ();
		if (old != null && !overwrite && Math.abs(old.x - x) < 4 && Math.abs(old.z - z) < 4) return;
		Place pl = new Place();
		pl.dimension = mc.level.dimension().identifier().getPath();
		pl.x = x;
		pl.y = y;
		pl.z = z;
		pl.day = day(mc);
		data.places.put(name, pl);
		version++;
		dirty = true;
	}

	public void setSummary(String summary) {
		if (data == null || summary == null || summary.isBlank()) return;
		data.summary = summary.trim();
		version++;
		dirty = true;
	}

	public String summary() {
		return data == null ? "" : data.summary;
	}

	private void journal(long day, String text) {
		Entry e = new Entry();
		e.day = day;
		e.text = text;
		data.journal.add(e);
		while (data.journal.size() > MAX_JOURNAL) data.journal.remove(0);
		dirty = true;
	}

	public void clearAll(AiClient ai) {
		if (data == null) return;
		String w = data.world;
		data = new Data();
		data.world = w;
		ai.reset();
		save(ai);
	}

	// ---------------------------------------------------------------- reading (for the prompt)

	/** The memory section of the system prompt. */
	public String describe(Minecraft mc) {
		if (data == null) return "";
		StringBuilder sb = new StringBuilder();
		long today = day(mc);
		sb.append("World: ").append(data.world).append(". Today is day ").append(today)
				.append(". Deaths so far: ").append(data.deaths).append(".\n");
		if (!data.summary.isBlank()) sb.append("Summary of your adventure together so far:\n").append(data.summary).append('\n');
		if (!data.facts.isEmpty()) {
			sb.append("Things you decided to remember:\n");
			int from = Math.max(0, data.facts.size() - 25);
			for (int i = from; i < data.facts.size(); i++) {
				Fact f = data.facts.get(i);
				sb.append("- (day ").append(f.day).append(") ").append(f.text).append('\n');
			}
		}
		if (!data.places.isEmpty()) {
			sb.append("Known places:\n");
			for (Map.Entry<String, Place> e : data.places.entrySet()) {
				Place pl = e.getValue();
				sb.append("- ").append(e.getKey()).append(": ").append(pl.dimension.replace('_', ' '))
						.append(", x ").append(pl.x).append(", y ").append(pl.y).append(", z ").append(pl.z).append('\n');
			}
		}
		if (!data.journal.isEmpty()) {
			sb.append("Recent journal (oldest first):\n");
			int from = Math.max(0, data.journal.size() - 12);
			for (int i = from; i < data.journal.size(); i++) {
				Entry e = data.journal.get(i);
				if (e.text.startsWith("a new day began") && i < data.journal.size() - 1) continue;
				sb.append("- day ").append(e.day).append(": ").append(e.text).append('\n');
			}
		}
		return sb.toString();
	}

	/** Where the known places are relative to the player right now (changes every step, so it goes in the newest message). */
	public String placesRelative(Minecraft mc) {
		if (data == null || data.places.isEmpty() || mc.player == null) return "";
		String dim = mc.level.dimension().identifier().getPath();
		StringBuilder sb = new StringBuilder();
		for (Map.Entry<String, Place> e : data.places.entrySet()) {
			Place pl = e.getValue();
			if (!pl.dimension.equals(dim)) continue;
			Vec3 to = new Vec3(pl.x, pl.y, pl.z);
			if (sb.length() > 0) sb.append("; ");
			sb.append(e.getKey()).append(" ").append(Math.round(Math.sqrt(to.distanceToSqr(mc.player.position()))))
					.append(" blocks ").append(RecentEvents.compass(mc.player.position(), to));
		}
		return sb.toString();
	}

	/** Distance from the player to a saved place in the same dimension, or -1. */
	public double distanceToPlace(Minecraft mc, String name) {
		if (data == null || mc.player == null) return -1;
		Place pl = data.places.get(name);
		if (pl == null || !pl.dimension.equals(mc.level.dimension().identifier().getPath())) return -1;
		return Math.sqrt(new Vec3(pl.x, pl.y, pl.z).distanceToSqr(mc.player.position()));
	}

	public boolean isLoaded() {
		return data != null;
	}

	public int factCount() {
		return data == null ? 0 : data.facts.size();
	}

	public int journalCount() {
		return data == null ? 0 : data.journal.size();
	}

	// ---------------------------------------------------------------- helpers

	static long day(Minecraft mc) {
		return mc.level == null ? 0 : mc.level.getOverworldClockTime() / 24000 + 1;
	}

	static String worldKey(Minecraft mc) {
		IntegratedServer sp = mc.getSingleplayerServer();
		if (sp != null) {
			try {
				Path root = sp.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
				return "singleplayer-" + root.getFileName();
			} catch (Exception e) {
				return "singleplayer-" + sp.getWorldData().getLevelName();
			}
		}
		if (mc.getCurrentServer() != null) return "server-" + mc.getCurrentServer().ip;
		return "unknown";
	}

	private static Path dir() {
		return FabricLoader.getInstance().getConfigDir().resolve("aicompanion").resolve(Body.memoryFolder());
	}

	private static String safe(String s) {
		return s.replaceAll("[^A-Za-z0-9._-]", "_");
	}
}
