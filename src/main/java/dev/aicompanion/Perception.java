package dev.aicompanion;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Builds a readable description of what the pup and player can see. Local, read-only data. */
public final class Perception {

	private static final String[] NOTABLE = {
			"_ore", "ancient_debris", "chest", "barrel", "crafting_table", "furnace", "smoker", "blast_furnace",
			"_bed", "spawner", "nether_portal", "end_portal", "anvil", "enchanting_table", "bookshelf", "beehive",
			"bee_nest", "pumpkin", "melon", "sugar_cane", "wheat", "carrots", "potatoes", "beetroots", "sweet_berry",
			"cactus", "_log", "mushroom", "amethyst", "obsidian", "torch", "lantern", "campfire", "door", "bell",
			"lectern", "composter", "cauldron", "brewing_stand", "jukebox", "sculk", "snow", "ice", "glow_lichen",
			"dripstone", "cobweb", "suspicious_", "trial_spawner", "vault", "copper"
	};

	private Perception() {}

	/** p = the player he's paying attention to. */
	public static String describe(Minecraft mc, LocalPlayer p, Pup pup, CompanionConfig cfg,
			RecentEvents recent, String places) {
		ClientLevel level = mc.level;
		StringBuilder sb = new StringBuilder();
		BlockPos pos = p.blockPosition();

		long clock = level.getOverworldClockTime();
		long tod = Math.floorMod(clock, 24000L);
		String time = tod < 1000 ? "early morning" : tod < 6000 ? "morning" : tod < 11000 ? "afternoon"
				: tod < 12500 ? "sunset" : tod < 23000 ? "night" : "sunrise";
		String biome = level.getBiome(pos).unwrapKey().map(k -> pretty(k.identifier().getPath())).orElse("unknown");
		int sky = level.getBrightness(LightLayer.SKY, pos);
		String where = sky == 0 && pos.getY() < 60 ? "underground/cave" : sky == 0 ? "indoors" : "outside";
		line(sb, "World", "day " + (clock / 24000 + 1) + " " + time
				+ (level.isThundering() ? ", thunderstorm" : level.isRaining() ? ", rain" : "")
				+ "; " + pretty(level.dimension().identifier().getPath()) + ", " + biome + ", " + where + ", y=" + pos.getY());

		status(sb, mc, p);

		// Only creatures the player can actually see. Hostiles very close behind walls are "heard".
		boolean underground = sky == 0 && pos.getY() < 60;
		int radius = Math.max(8, cfg.scanRadius);
		List<Entity> near = level.getEntities(p, p.getBoundingBox().inflate(radius));
		near.removeIf(e -> !e.isAlive() || e.distanceToSqr(p) > (double) radius * radius);
		near.sort((a, b) -> Double.compare(a.distanceToSqr(p), b.distanceToSqr(p)));
		java.util.Set<java.util.UUID> visible = new java.util.HashSet<>();
		Map<String, List<String>> hostile = new LinkedHashMap<>(), animals = new LinkedHashMap<>(), other = new LinkedHashMap<>();
		List<String> heard = new ArrayList<>(), players = new ArrayList<>(), items = new ArrayList<>();
		for (Entity e : near) {
			boolean seen = p.hasLineOfSight(e);
			double d = Math.sqrt(e.distanceToSqr(p));
			if (!seen) {
				if (e instanceof Enemy && d < 10) addLimited(heard, name(e) + " " + Math.round(d) + " " + direction(p, e.position())
						+ heardWhere(e.getY() - p.getY(), underground), 4);
				continue;
			}
			visible.add(e.getUUID());
			if (e instanceof Player) addLimited(players, describeEntity(e, p), 5);
			else if (e instanceof ItemEntity ie) addLimited(items, itemName(ie.getItem()) + " " + Math.round(d), 5);
			else if (e.hasCustomName()) addLimited(players, describeEntity(e, p), 8);
			else if (e instanceof Enemy) group(hostile, e, p, d);
			else if (e instanceof Animal) group(animals, e, p, d);
			else if (e instanceof LivingEntity) group(other, e, p, d);
		}
		line(sb, "Hostile mobs in sight", hostile.isEmpty() ? "none" : joinGroups(hostile, 6));
		if (!heard.isEmpty() && !DonutSmp.ACTIVE) line(sb, "Hostile mobs heard but not visible (behind walls/underground)", String.join("; ", heard));
		line(sb, "Animals in sight", animals.isEmpty() ? "none" : joinGroups(animals, 6));
		if (!other.isEmpty()) line(sb, "Other creatures in sight", joinGroups(other, 4));
		if (!players.isEmpty()) line(sb, "Players / named mobs", String.join("; ", players));
		if (!items.isEmpty()) line(sb, "Items on the ground", String.join("; ", items));
		line(sb, "Visible blocks", scanBlocks(level, pos, p.getEyePosition()));
		if (places != null && !places.isBlank()) line(sb, "Places", places);

		List<String> gone = recent.outOfSight(p, visible);
		if (!gone.isEmpty()) line(sb, "Seen recently, out of sight now", String.join("; ", gone));
		List<String> ev = recent.recent();
		if (!ev.isEmpty()) line(sb, "Recent events", String.join("; ", ev));

		line(sb, "You (companion) are", pup.describeActivity());
		List<String> notes = pup.recentNotes();
		if (!notes.isEmpty()) line(sb, "You recently", String.join("; ", notes));
		return sb.toString();
	}

	/** Explains where a mob you can hear but not see probably is. */
	private static String heardWhere(double dy, boolean underground) {
		if (dy < -3) return underground ? " (in a tunnel or cave below this one)" : " (probably in a cave under your feet)";
		if (dy > 3) return underground ? " (in a tunnel above you)" : " (up high, behind blocks)";
		return underground ? " (behind the cave wall)" : " (behind a wall or hill)";
	}

	private static void group(Map<String, List<String>> m, Entity e, Player p, double d) {
		String n = (e instanceof LivingEntity le && le.isBaby() ? "baby " : "") + name(e);
		m.computeIfAbsent(n, k -> new ArrayList<>()).add(Math.round(d) + " " + direction(p, e.position()));
	}

	/** "3 cow (nearest 5 ahead)", "zombie 12 behind-left" */
	private static String joinGroups(Map<String, List<String>> m, int max) {
		StringBuilder sb = new StringBuilder();
		int i = 0;
		for (Map.Entry<String, List<String>> e : m.entrySet()) {
			if (i++ >= max) break;
			if (sb.length() > 0) sb.append("; ");
			List<String> l = e.getValue();
			if (l.size() == 1) sb.append(e.getKey()).append(" ").append(l.get(0));
			else sb.append(l.size()).append(" ").append(e.getKey()).append(" (nearest ").append(l.get(0)).append(")");
		}
		return sb.toString();
	}

	private static String itemName(ItemStack s) {
		String n = (s.getCount() > 1 ? s.getCount() + " " : "") + s.getHoverName().getString().toLowerCase();
		if (s.isDamageableItem() && s.getMaxDamage() > 0) {
			int pct = Math.round(100f * (s.getMaxDamage() - s.getDamageValue()) / s.getMaxDamage());
			if (pct < 100) n += " (" + pct + "%)";
		}
		return n;
	}

	/** Notable blocks the eye can actually see (exposed and not hidden behind other blocks). */
	static String scanBlocks(ClientLevel level, BlockPos center, Vec3 eye) {
		Map<String, Integer> found = new LinkedHashMap<>();
		Map<String, Integer> flowers = new TreeMap<>();
		boolean water = false, lava = false;
		int waterTries = 0, lavaTries = 0, rays = 0;
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (int dx = -8; dx <= 8; dx++)
			for (int dy = -4; dy <= 5; dy++)
				for (int dz = -8; dz <= 8; dz++) {
					if (rays > 600) break;
					m.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
					BlockState s = level.getBlockState(m);
					if (s.isAir()) continue;
					if (!water && waterTries < 30 && level.getFluidState(m).is(FluidTags.WATER)) {
						waterTries++; rays++;
						if (canSee(level, eye, m, true)) water = true;
						continue;
					}
					if (!lava && lavaTries < 30 && level.getFluidState(m).is(FluidTags.LAVA)) {
						lavaTries++; rays++;
						if (canSee(level, eye, m, true)) lava = true;
						continue;
					}
					boolean flower = s.is(BlockTags.FLOWERS);
					String key = null;
					if (!flower) {
						String id = BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath();
						for (String k : NOTABLE) if (id.contains(k)) { key = k; break; }
						if (key == null) continue;
					}
					String n = s.getBlock().getName().getString().toLowerCase();
					if ((flower ? flowers : found).getOrDefault(n, 0) >= 12) continue; // enough of this kind
					rays++;
					if (!canSee(level, eye, m, false)) continue;
					(flower ? flowers : found).merge(n, 1, Integer::sum);
				}
		List<String> parts = new ArrayList<>();
		if (lava) parts.add("LAVA");
		if (water) parts.add("water");
		if (!flowers.isEmpty()) parts.add("flowers (" + join(flowers, 4) + ")");
		if (!found.isEmpty()) parts.add(join(found, 10));
		return parts.isEmpty() ? "nothing special" : String.join(", ", parts);
	}

	/** True if a straight line from the eye reaches this block before hitting anything else. */
	private static boolean canSee(ClientLevel level, Vec3 eye, BlockPos target, boolean fluid) {
		Vec3 c = Vec3.atCenterOf(target);
		if (c.distanceToSqr(eye) < 2.5) return true;
		var hit = level.clip(new net.minecraft.world.level.ClipContext(eye, c, net.minecraft.world.level.ClipContext.Block.OUTLINE,
				fluid ? net.minecraft.world.level.ClipContext.Fluid.ANY : net.minecraft.world.level.ClipContext.Fluid.NONE,
				net.minecraft.world.phys.shapes.CollisionContext.empty()));
		return hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(target);
	}

	private static void status(StringBuilder sb, Minecraft mc, LocalPlayer p) {
		ClientLevel level = mc.level;
		List<String> st = new ArrayList<>();
		st.add("health " + Math.round(p.getHealth()) + "/" + Math.round(p.getMaxHealth()));
		st.add("food " + p.getFoodData().getFoodLevel() + "/20");
		if (p.getArmorValue() > 0) st.add("armor " + p.getArmorValue());
		if (p.isSprinting()) st.add("sprinting");
		if (p.isShiftKeyDown()) st.add("sneaking");
		if (p.isSwimming()) st.add("swimming");
		else if (p.isInWater()) st.add("in water");
		if (p.isFallFlying()) st.add("flying (elytra)");
		if (p.isSleeping()) st.add("sleeping");
		if (p.isPassenger() && p.getVehicle() != null) st.add("riding " + name(p.getVehicle()));
		line(sb, "Player", String.join(", ", st));
		ItemStack held = p.getMainHandItem();
		line(sb, "Player is holding", held.isEmpty() ? "nothing" : itemName(held));
		String worn = armor(p);
		if (!worn.isEmpty()) line(sb, "Player is wearing", worn);
		line(sb, "Player's inventory", inventory(p));

		HitResult hit = mc.hitResult;
		if (hit instanceof EntityHitResult eh) {
			line(sb, "Looking at", describeEntity(eh.getEntity(), p));
		} else if (hit instanceof BlockHitResult bh && hit.getType() == HitResult.Type.BLOCK) {
			BlockState s = level.getBlockState(bh.getBlockPos());
			line(sb, "Looking at", s.getBlock().getName().getString().toLowerCase() + ", "
					+ Math.round(Math.sqrt(bh.getBlockPos().distToCenterSqr(p.getEyePosition()))) + " blocks");
		}

	}

	private static String describeEntity(Entity e, Player p) {
		StringBuilder s = new StringBuilder();
		if (e instanceof Player pl) s.append("player ").append(pl.getName().getString());
		else {
			if (e instanceof LivingEntity le && le.isBaby()) s.append("baby ");
			s.append(name(e));
			if (e.hasCustomName() && e.getCustomName() != null) s.append(" \"").append(e.getCustomName().getString()).append("\"");
		}
		s.append(" ").append(Math.round(Math.sqrt(e.distanceToSqr(p)))).append(" ").append(direction(p, e.position()));
		return s.toString();
	}

	private static String direction(Player p, Vec3 to) {
		double yaw = Math.toRadians(p.getYRot());
		double fx = -Math.sin(yaw), fz = Math.cos(yaw);
		double rx = -fz, rz = fx;
		double dx = to.x - p.getX(), dz = to.z - p.getZ();
		double fwd = dx * fx + dz * fz, right = dx * rx + dz * rz;
		double dy = to.y - p.getY();
		String h;
		if (Math.abs(fwd) > Math.abs(right) * 2) h = fwd > 0 ? "ahead" : "behind";
		else if (Math.abs(right) > Math.abs(fwd) * 2) h = right > 0 ? "to the right" : "to the left";
		else h = (fwd > 0 ? "ahead" : "behind") + "-" + (right > 0 ? "right" : "left");
		if (dy > 3) h += " above";
		else if (dy < -3) h += " below";
		return h;
	}

	private static String name(Entity e) {
		return e.getType().getDescription().getString().toLowerCase();
	}

	private static String pretty(String id) {
		return id.replace('_', ' ');
	}

	private static void addLimited(List<String> l, String s, int max) {
		if (l.size() < max) l.add(s);
	}

	private static void line(StringBuilder sb, String k, String v) {
		sb.append("- ").append(k).append(": ").append(v).append('\n');
	}

	private static String join(Map<String, Integer> m, int max) {
		StringBuilder sb = new StringBuilder();
		int i = 0;
		for (Map.Entry<String, Integer> e : m.entrySet()) {
			if (i++ >= max) break;
			if (sb.length() > 0) sb.append(", ");
			sb.append(e.getKey());
			if (e.getValue() > 1) sb.append(" x").append(e.getValue());
		}
		return sb.toString();
	}

	private static String armor(Player p) {
		List<String> parts = new ArrayList<>();
		for (net.minecraft.world.entity.EquipmentSlot slot : new net.minecraft.world.entity.EquipmentSlot[]{
				net.minecraft.world.entity.EquipmentSlot.HEAD, net.minecraft.world.entity.EquipmentSlot.CHEST,
				net.minecraft.world.entity.EquipmentSlot.LEGS, net.minecraft.world.entity.EquipmentSlot.FEET,
				net.minecraft.world.entity.EquipmentSlot.OFFHAND}) {
			ItemStack s = p.getItemBySlot(slot);
			if (!s.isEmpty()) parts.add(itemName(s) + (slot == net.minecraft.world.entity.EquipmentSlot.OFFHAND ? " (offhand)" : ""));
		}
		return String.join(", ", parts);
	}

	private static String inventory(Player p) {
		Map<String, Integer> counts = new LinkedHashMap<>();
		var inv = p.getInventory();
		for (int i = 0; i < Math.min(36, inv.getContainerSize()); i++) {
			ItemStack s = inv.getItem(i);
			if (s.isEmpty()) continue;
			String n = s.getHoverName().getString().toLowerCase();
			if (s.isDamageableItem() && s.getMaxDamage() > 0) {
				int pct = Math.round(100f * (s.getMaxDamage() - s.getDamageValue()) / s.getMaxDamage());
				if (pct < 100) n += " (" + pct + "%)";
			}
			counts.merge(n, s.getCount(), Integer::sum);
		}
		if (counts.isEmpty()) return "empty";
		StringBuilder sb = new StringBuilder();
		int i = 0;
		for (Map.Entry<String, Integer> e : counts.entrySet()) {
			if (i++ >= 20) { sb.append(", ..."); break; }
			if (sb.length() > 0) sb.append(", ");
			if (e.getValue() > 1) sb.append(e.getValue()).append(" ");
			sb.append(e.getKey());
		}
		return sb.toString();
	}
}
