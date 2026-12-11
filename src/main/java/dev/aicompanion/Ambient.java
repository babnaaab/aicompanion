package dev.aicompanion;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Enemy;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Notices moments worth a spontaneous comment (nightfall, rain, a monster showing up, low health, coming home,
 * a long quiet stretch) and hands them to the companion. He may still decide to say nothing.
 */
public final class Ambient {
	private final Random rng = new Random();
	private long lastTod = -1;
	private float lastHealth = -1;
	private int lastFood = -1;
	private final Map<String, Long> hostileSeen = new HashMap<>();
	private long nextIdleAt;
	private String lastDim;

	public void reset() {
		lastTod = -1;
		lastHealth = -1;
		lastFood = -1;
		hostileSeen.clear();
		nextIdleAt = 0;
		lastDim = null;
	}

	/** Pushes the quiet-time timer back (called whenever anyone talks). */
	public void touch(CompanionConfig cfg) {
		int base = Math.max(30, cfg.idleChatterSeconds);
		nextIdleAt = System.currentTimeMillis() + (long) (base * (0.7 + rng.nextDouble() * 0.6)) * 1000L;
	}

	public void tick(Minecraft mc, CompanionConfig cfg, LongTermMemory memory) {
		LocalPlayer p = mc.player;
		if (p == null || mc.level == null || !cfg.proactive) return;
		long now = System.currentTimeMillis();
		if (nextIdleAt == 0) touch(cfg);
		if (mc.level.getGameTime() % 20 != 0) return;

		// dimension
		String dim = mc.level.dimension().identifier().getPath();
		if (lastDim != null && !lastDim.equals(dim)) AiCompanionClient.queueEvent("You just arrived in the " + dim.replace('_', ' ') + " together.");
		lastDim = dim;

		// time of day
		long tod = Math.floorMod(mc.level.getOverworldClockTime(), 24000L);
		if (lastTod >= 0 && dim.equals("overworld")) {
			if (lastTod < 12500 && tod >= 12500 && tod < 14000) AiCompanionClient.queueEvent("The sun is setting, night is coming and monsters will spawn soon.");
			if ((lastTod < 23500 && tod >= 23500) || (lastTod > 20000 && tod < 1000)) AiCompanionClient.queueEvent("The sun is rising, you survived the night.");
		}
		lastTod = tod;

		// health and food
		float h = p.getHealth();
		if (lastHealth > 6 && h <= 6 && h > 0) AiCompanionClient.queueUrgent("The player's health just dropped to " + Math.round(h) + "/20!");
		lastHealth = h;
		int food = p.getFoodData().getFoodLevel();
		if (lastFood > 6 && food <= 6) AiCompanionClient.queueEvent("The player is getting hungry (food " + food + "/20).");
		lastFood = food;

		// a monster shows up (first time this kind is seen in the last 2 minutes)
		hostileSeen.values().removeIf(t -> now - t > 120_000);
		for (Entity e : mc.level.getEntities(p, p.getBoundingBox().inflate(20))) {
			if (!(e instanceof Enemy) || !e.isAlive() || !p.hasLineOfSight(e)) continue;
			String n = e.getType().getDescription().getString().toLowerCase();
			if (hostileSeen.containsKey(n)) {
				hostileSeen.put(n, now);
				continue;
			}
			hostileSeen.put(n, now);
			int d = (int) Math.round(Math.sqrt(e.distanceToSqr(p)));
			String text = "A " + n + " just appeared, " + d + " blocks away.";
			if (d < 12) AiCompanionClient.queueUrgent(text); // only close ones are worth a word
		}

		// a quiet stretch: he may say something, ask something, or stay quiet
		if (cfg.idleChatter && now > nextIdleAt) {
			touch(cfg);
			AiCompanionClient.queueEvent("It has been quiet for a while. If you want to ask the player something or suggest what "
					+ "to do next, say it in one short sentence (don't describe what's around you); otherwise use an empty text.");
		}
	}
}
