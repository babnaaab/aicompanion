package dev.aicompanion;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Short-term (60 s) memory of threats and notable things, so the companion still knows about
 * the creeper that just walked behind a wall or the boss that flew out of range.
 */
public final class RecentEvents {
	private static final long WINDOW_MS = 60_000;
	private static final Set<String> BOSSES = Set.of("wither", "ender_dragon", "warden", "elder_guardian", "ravager", "evoker");

	private static final class Seen {
		String desc;
		Vec3 pos;
		long lastSeen;
		boolean hostile, boss, player;
		boolean deathLogged;
	}

	private record Event(long time, String text) {}

	private final Map<UUID, Seen> seen = new HashMap<>();
	private final Deque<Event> events = new ArrayDeque<>();
	private float lastHealth = -1;
	private String lastDimension;

	public void tick(Minecraft mc, CompanionConfig cfg) {
		LocalPlayer p = mc.player;
		if (p == null || mc.level == null) return;
		long now = System.currentTimeMillis();

		String dim = mc.level.dimension().identifier().getPath();
		if (lastDimension != null && !lastDimension.equals(dim)) {
			add(now, "the player travelled to the " + dim.replace('_', ' '));
			seen.clear();
		}
		lastDimension = dim;

		float h = p.getHealth();
		if (lastHealth >= 0 && h < lastHealth - 0.5f) {
			add(now, "the player took " + Math.round(lastHealth - h) + " damage (health " + Math.round(lastHealth) + " -> " + Math.round(h) + ")");
		} else if (lastHealth > 0 && h <= 0) {
			add(now, "the player died");
		}
		lastHealth = h;

		if (mc.level.getGameTime() % 10 == 0) scan(mc, p, cfg.scanRadius, now);

		while (!events.isEmpty() && now - events.peekFirst().time > WINDOW_MS) events.removeFirst();
		seen.values().removeIf(s -> now - s.lastSeen > WINDOW_MS);
	}

	private void scan(Minecraft mc, LocalPlayer p, int radius, long now) {
		for (Entity e : mc.level.getEntities(p, p.getBoundingBox().inflate(radius))) {
			String id = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath();
			boolean boss = BOSSES.contains(id);
			boolean hostile = e instanceof Enemy;
			boolean player = e instanceof Player;
			boolean named = e.hasCustomName();
			if (!hostile && !boss && !player && !named) continue;
			if (!boss && !p.hasLineOfSight(e) && e.distanceToSqr(p) > 8 * 8 && !seen.containsKey(e.getUUID())) continue;

			Seen s = seen.get(e.getUUID());
			boolean first = s == null;
			if (first) {
				s = new Seen();
				seen.put(e.getUUID(), s);
			}
			s.desc = player ? "player " + e.getName().getString()
					: e.getType().getDescription().getString().toLowerCase()
					+ (named && e.getCustomName() != null ? " named \"" + e.getCustomName().getString() + "\"" : "");
			s.pos = e.position();
			s.hostile = hostile;
			s.boss = boss;
			s.player = player;

			if (e instanceof LivingEntity le && le.isDeadOrDying()) {
				if (!s.deathLogged && e.distanceToSqr(p) < 16 * 16) {
					add(now, "a " + s.desc + " near the player died" + (hostile ? " (probably killed by the player)" : ""));
					s.deathLogged = true;
				}
				continue;
			}
			s.lastSeen = now;
			if (first) {
				if (boss) add(now, "a " + s.desc.toUpperCase() + " (boss!) appeared " + Math.round(Math.sqrt(e.distanceToSqr(p))) + " blocks away");
				else if (player) add(now, s.desc + " came nearby");
				else if (named) add(now, "spotted " + s.desc);
			}
		}
	}

	private void add(long now, String text) {
		if (!events.isEmpty() && events.peekLast().text.equals(text) && now - events.peekLast().time < 5000) return;
		events.addLast(new Event(now, text));
		while (events.size() > 12) events.removeFirst();
	}

	/** Threats and notable mobs seen in the last 60 s that are NOT visible right now. */
	public List<String> outOfSight(net.minecraft.world.entity.player.Player p, Set<UUID> visibleNow) {
		List<String> out = new ArrayList<>();
		long now = System.currentTimeMillis();
		for (Map.Entry<UUID, Seen> en : seen.entrySet()) {
			Seen s = en.getValue();
			if (visibleNow.contains(en.getKey()) || s.deathLogged) continue;
			long ago = (now - s.lastSeen) / 1000;
			if (ago < 1) continue;
			double d = Math.sqrt(s.pos.distanceToSqr(p.position()));
			String dir = compass(p.position(), s.pos);
			out.add((s.boss ? "BOSS " : "") + s.desc + " " + ago + "s ago, ~" + Math.round(d) + " " + (dir.startsWith("right") ? "close" : dir));
			if (out.size() >= 8) break;
		}
		return out;
	}

	public List<String> recent() {
		List<String> out = new ArrayList<>();
		long now = System.currentTimeMillis();
		for (Iterator<Event> it = events.iterator(); it.hasNext(); ) {
			Event e = it.next();
			out.add(e.text + " " + (now - e.time) / 1000 + "s ago");
		}
		return out;
	}

	public void clear() {
		seen.clear();
		events.clear();
	}

	static String compass(Vec3 from, Vec3 to) {
		double dx = to.x - from.x, dz = to.z - from.z;
		if (dx * dx + dz * dz < 4) return "right next to";
		// Minecraft: -Z is north, +X is east
		double ang = Math.toDegrees(Math.atan2(dx, -dz));
		String[] names = {"north", "north-east", "east", "south-east", "south", "south-west", "west", "north-west"};
		return names[(int) Math.floorMod(Math.round(ang / 45.0), 8L)];
	}
}
