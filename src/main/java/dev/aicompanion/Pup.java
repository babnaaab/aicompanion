package dev.aicompanion;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * The client-only pup. It is not a real entity: the server never knows it exists.
 * It has a small "brain" that wanders, follows, sniffs flowers and checks out animals.
 */
public final class Pup {
	public static final String MOD_ID = "aicompanion";

	enum Activity { FOLLOW, IDLE, WANDER, SNIFF_FLOWER, WATCH_ANIMAL, FLEE, LOOK_AROUND, TALK, COMMAND }

	private final GeoAnimations anims;
	private final Random rng = new Random();

	// physics
	private double x, y, z, px, py, pz, vy;
	private float yaw, prevYaw, bodyYawTarget;
	private boolean active, onGround;
	private double hSpeed;
	private int stuckTicks;
	private long hopStart = -1;

	// pathfinding
	private List<Vec3> path = List.of();
	private int pathIndex;
	private boolean pathComplete = true;
	private Vec3 pathFor;
	private int repathIn;
	private int unreachableTicks;
	private double bestGoalDist = Double.MAX_VALUE;
	private int noProgressTicks;
	private double lastDy;

	// being carried by the player
	public enum Hold { NONE, OFF_HAND }

	public Puppet puppet() {
		return puppet;
	}

	/** Stops running him in this game (e.g. while a Flashback replay is open). */
	public void deactivate() {
		active = false;
		held = false;
		command = null;
	}

	private boolean held;
	private Hold holdMode = Hold.NONE;
	private long holdModeSince;

	// brain
	private Activity activity = Activity.IDLE;
	private int activityTicks;
	private Vec3 goal;
	private BlockPos flowerPos;
	private Entity focus;
	private final Map<BlockPos, Long> sniffed = new HashMap<>();
	private final Deque<String> notes = new ArrayDeque<>();
	private final Deque<Long> noteTimes = new ArrayDeque<>();
	private int fleeCooldown;

	// emotions from the AI
	private String emotion;
	private long emotionUntil, emotionStart;
	private boolean waiting;
	private long waitingStart;

	private final Puppet puppet;

	public Pup(Puppet puppet) {
		this.puppet = puppet;
		this.anims = puppet.anims;
	}

	// ------------------------------------------------------------------ public API

	public void setWaiting(boolean waiting) {
		if (waiting && !this.waiting) waitingStart = System.nanoTime();
		this.waiting = waiting;
	}

	public void react(String emotion, int textLength) {
		reactFor(emotion, Math.max(2500, Math.min(9000, 1200 + textLength * 55L)));
	}

	/** Plays an emotion for an exact time, e.g. as long as the voice clip lasts. */
	public void reactFor(String emotion, long ms) {
		long now = System.nanoTime();
		this.emotion = "neutral".equals(emotion) ? "talk" : emotion;
		this.emotionStart = now;
		this.emotionUntil = now + ms * 1_000_000L;
	}

	public String describeActivity() {
		if (!active) return "not here";
		if (held) return "sitting in the player's hand, being carried (you can't walk right now)";
		if (command == null && Math.abs(lastDy) >= 2.5) {
			int b = (int) Math.round(Math.abs(lastDy));
			return b + " blocks " + (lastDy > 0 ? "below" : "above") + " the player, trying to get to them";
		}
		if (command != null) return command.label + " (because you decided to)";
		return switch (activity) {
			case FOLLOW -> "running to catch up with the player";
			case IDLE -> "standing next to the player";
			case WANDER -> "wandering around near the player";
			case SNIFF_FLOWER -> flowerPos != null ? "sniffing a " + blockName(flowerPos) : "sniffing flowers";
			case WATCH_ANIMAL -> focus != null ? "curiously watching a " + name(focus) : "watching an animal";
			case FLEE -> focus != null ? "hiding behind the player from a " + name(focus) : "hiding behind the player";
			case LOOK_AROUND -> "looking around";
			case TALK -> "talking to the player";
			case COMMAND -> "busy";
		};
	}

	/** Things the pup did or saw recently, newest last. */
	public List<String> recentNotes() {
		List<String> out = new ArrayList<>();
		long now = System.currentTimeMillis();
		var it = noteTimes.iterator();
		for (String n : notes) {
			long t = it.next();
			long ago = (now - t) / 1000;
			out.add(n + " (" + (ago < 60 ? ago + "s" : ago / 60 + "m") + " ago)");
		}
		return out;
	}

	public Vec3 position() {
		return new Vec3(x, y, z);
	}

	public boolean isActive() {
		return active;
	}

	public boolean isHeld() {
		return held;
	}

	/** Two hands when the main hand is empty, otherwise he sits in the off hand. */
	public Hold holdMode() {
		return held ? holdMode : Hold.NONE;
	}

	/** 0..1, how far the arms have come up since he was picked up (or switched hands). */
	public float holdRaise() {
		float t = (System.nanoTime() - holdModeSince) / 1e9f / 0.3f;
		t = Math.max(0f, Math.min(1f, t));
		return t * t * (3 - 2 * t);
	}

	/** True if the player is close enough and looking roughly at him. */
	public boolean canBePickedUp(LocalPlayer p) {
		if (!active || held) return false;
		Vec3 eye = p.getEyePosition();
		Vec3 to = new Vec3(x, y + 0.4, z).subtract(eye);
		double d = to.length();
		if (d > 4.0) return false;
		if (d < 1.6) return true;
		return to.normalize().dot(p.getViewVector(1f)) > Math.cos(Math.toRadians(35));
	}

	public void pickUp(LocalPlayer p) {
		if (command != null) finishCommand("the player picked you up", false);
		held = true;
		holdMode = Hold.OFF_HAND; // always in the off hand, like a totem
		holdModeSince = System.nanoTime();
		goal = null;
		path = List.of();
		setActivity(Activity.IDLE);
		note("got picked up by the player");
		reactFor("happy", 1500);
	}

	public void putDown(Minecraft mc) {
		LocalPlayer p = mc.player;
		held = false;
		holdMode = Hold.NONE;
		if (p == null || mc.level == null) return;
		Vec3 look = p.getViewVector(1f);
		double len = Math.max(0.01, Math.sqrt(look.x * look.x + look.z * look.z));
		double tx = p.getX() + look.x / len * 1.2, tz = p.getZ() + look.z / len * 1.2;
		Double g = groundAt(mc.level, tx, p.getY() + 1, tz);
		if (g == null || g > p.getY() + 1.5 || isLava(mc.level, tx, g, tz)) {
			tx = p.getX();
			tz = p.getZ();
			g = p.getY();
		}
		x = px = tx;
		z = pz = tz;
		y = py = g;
		vy = 0;
		yaw = prevYaw = bodyYawTarget = p.getYRot() + 180f;
		hopStart = System.nanoTime();
		setActivity(Activity.IDLE);
		note("the player put you down");
	}

	public void clearTextureCache() {
		puppet.clearTextures();
	}

	// ------------------------------------------------------------------ brain

	public void tick(Minecraft mc, CompanionConfig cfg) {
		ClientLevel level = mc.level;
		Player p = mc.player;
		if (p == null || level == null) {
			active = false;
			held = false;
			holdMode = Hold.NONE;
			return;
		}
		if (held) {
			if (!p.isAlive() || p.isSleeping()) {
				putDown(mc);
			} else {
				// keep him (and his voice) right in front of the player
				Vec3 look = p.getViewVector(1f);
				px = x; py = y; pz = z;
				x = p.getX() + look.x * 0.4;
				y = p.getEyeY() - 0.55;
				z = p.getZ() + look.z * 0.4;
				prevYaw = yaw;
				yaw = bodyYawTarget = p.getYRot() + 180f;
				hSpeed = 0;
				lastDy = 0;
				if (fleeCooldown > 0) fleeCooldown--;
				activityTicks++;
				return;
			}
		}
		double distToPlayer = Math.sqrt(sqr(p.getX() - x) + sqr(p.getZ() - z));
		lastDy = p.getY() - y;
		double maxDist = command != null && (command.action.equals("stay_here") || command.action.equals("sit_down")) ? 48 : 28;
		if (!active || distToPlayer > maxDist || Math.abs(p.getY() - y) > 12) {
			if (active && command != null) finishCommand("the player went too far away, so you hurried back to them", false);
			teleportNear(level, p);
			active = true;
		}
		px = x; py = y; pz = z;
		prevYaw = yaw;
		activityTicks++;
		if (fleeCooldown > 0) fleeCooldown--;
		if (stayCloseTicks > 0) stayCloseTicks--;
		if (level.getGameTime() % 200 == 0) sniffed.values().removeIf(t -> System.currentTimeMillis() - t > 60_000);

		think(level, p, distToPlayer);
		move(level, p);

		// Like a tamed wolf: if he can't find a way to the player for a few seconds, he pops over to them.
		boolean wantsPlayer = command == null && (activity == Activity.FOLLOW || activity == Activity.TALK || Math.abs(lastDy) >= 2.5);
		boolean blocked = !pathComplete || noProgressTicks > 60;
		if (wantsPlayer && blocked && (distToPlayer > 4 || Math.abs(lastDy) >= 2.5)) {
			if (++unreachableTicks > 60) {
				teleportNear(level, p);
				note("couldn't find a way to the player, so you popped over to them");
				unreachableTicks = 0;
			}
		} else unreachableTicks = 0;
	}

	private void think(ClientLevel level, Player p, double distToPlayer) {
		boolean talking = waiting || (emotion != null && System.nanoTime() < emotionUntil);

		// 1. danger always wins (unless already hiding on command)
		boolean hidingOnCommand = command != null && (command.action.equals("hide_behind_player"));
		if (fleeCooldown == 0 && activity != Activity.FLEE && !hidingOnCommand) {
			Entity threat = nearest(level, p, 7, e -> e instanceof Enemy && p.hasLineOfSight(e));
			if (threat != null && threat.distanceToSqr(x, y, z) < 7 * 7) {
				if (command != null) finishCommand("a " + name(threat) + " showed up, so you got scared and ran back behind the player", false);
				setActivity(Activity.FLEE);
				focus = threat;
				note("got scared of a " + name(threat));
				react("scared", 30);
			}
		}

		// 2. something the AI decided to do
		if (command != null && activity != Activity.FLEE) {
			thinkCommand(level, p, distToPlayer);
			return;
		}

		// 3. stay with the player
		double leash = p.isSprinting() ? 3.5 : 7.0;
		if (activity != Activity.FLEE && (distToPlayer > leash || Math.abs(p.getY() - y) >= 2.5)) setActivity(Activity.FOLLOW);

		if (talking && activity != Activity.FLEE && activity != Activity.FOLLOW) setActivity(Activity.TALK);

		switch (activity) {
			case FOLLOW -> {
				goal = besidePlayer(p, p.isSprinting() ? 1.6 : 2.2);
				if (distToPlayer < 2.8 && Math.abs(p.getY() - y) < 1.5) setActivity(talking ? Activity.TALK : Activity.IDLE);
			}
			case TALK -> {
				goal = distToPlayer > 3.0 ? besidePlayer(p, 2.0) : null;
				faceTowards(p.getX(), p.getZ());
				if (!talking) setActivity(Activity.IDLE);
			}
			case IDLE -> {
				goal = null;
				if (activityTicks % 30 == 0 && rng.nextFloat() < 0.25f) faceTowards(p.getX(), p.getZ());
				if (activityTicks > 40 + rng.nextInt(60) && stayCloseTicks == 0) pickNextActivity(level, p);
			}
			case LOOK_AROUND -> {
				goal = null;
				if (activityTicks > 80) setActivity(Activity.IDLE);
			}
			case WANDER -> {
				if (goal == null || reached(goal, 0.6) || activityTicks > 160) setActivity(Activity.IDLE);
			}
			case SNIFF_FLOWER -> {
				if (flowerPos == null || !level.getBlockState(flowerPos).is(BlockTags.FLOWERS)) {
					setActivity(Activity.IDLE);
					break;
				}
				Vec3 c = Vec3.atBottomCenterOf(flowerPos);
				if (goal != null && !reached(goal, 0.5) && activityTicks < 140) {
					// walking there
				} else {
					goal = null;
					faceTowards(c.x, c.z);
					if (activityTicks > 400 || (sniffStartTick > 0 && activityTicks - sniffStartTick > 70)) {
						note("sniffed a " + blockName(flowerPos));
						sniffed.put(flowerPos.immutable(), System.currentTimeMillis());
						flowerPos = null;
						if (rng.nextFloat() < 0.6f) react("happy", 10);
						setActivity(Activity.IDLE);
					} else if (sniffStartTick < 0) {
						sniffStartTick = activityTicks;
					}
				}
			}
			case WATCH_ANIMAL -> {
				if (focus == null || !focus.isAlive() || focus.distanceToSqr(p) > 16 * 16 || activityTicks > 220) {
					setActivity(Activity.IDLE);
					break;
				}
				double d = Math.sqrt(sqr(focus.getX() - x) + sqr(focus.getZ() - z));
				goal = d > 2.2 ? pointNear(focus.getX(), focus.getZ(), 1.8) : null;
				faceTowards(focus.getX(), focus.getZ());
			}
			case FLEE -> {
				if (focus == null || !focus.isAlive() || focus.distanceToSqr(x, y, z) > 12 * 12 || activityTicks > 160) {
					fleeCooldown = 100;
					setActivity(Activity.IDLE);
					break;
				}
				// stand on the far side of the player from the threat
				double dx = p.getX() - focus.getX(), dz = p.getZ() - focus.getZ();
				double len = Math.max(0.01, Math.sqrt(dx * dx + dz * dz));
				goal = new Vec3(p.getX() + dx / len * 1.5, p.getY(), p.getZ() + dz / len * 1.5);
				if (reached(goal, 0.7)) faceTowards(focus.getX(), focus.getZ());
			}
		}
	}

	private int sniffStartTick = -1;

	private void pickNextActivity(ClientLevel level, Player p) {
		float r = rng.nextFloat();
		if (r < 0.35f) {
			BlockPos flower = findFlower(level, p);
			if (flower != null) {
				setActivity(Activity.SNIFF_FLOWER);
				flowerPos = flower;
				goal = pointNear(flower.getX() + 0.5, flower.getZ() + 0.5, 0.9);
				return;
			}
		}
		if (r < 0.6f) {
			Entity animal = nearest(level, p, 10, e -> e instanceof Animal && p.hasLineOfSight(e));
			if (animal != null) {
				setActivity(Activity.WATCH_ANIMAL);
				focus = animal;
				note("went to look at a " + name(animal));
				return;
			}
		}
		if (r < 0.8f) {
			setActivity(Activity.WANDER);
			double a = rng.nextDouble() * Math.PI * 2, d = 2 + rng.nextDouble() * 3.5;
			goal = new Vec3(p.getX() + Math.cos(a) * d, p.getY(), p.getZ() + Math.sin(a) * d);
			return;
		}
		if (r < 0.9f) {
			setActivity(Activity.LOOK_AROUND);
			return;
		}
		// a little happy hop
		hopStart = System.nanoTime();
		if (onGround) {
			vy = 0.32;
			onGround = false;
		}
		setActivity(Activity.IDLE);
	}

	private void setActivity(Activity a) {
		if (activity == a) return;
		activity = a;
		activityTicks = 0;
		sniffStartTick = -1;
		stuckTicks = 0;
		if (a != Activity.WATCH_ANIMAL && a != Activity.FLEE) focus = null;
		if (a != Activity.SNIFF_FLOWER) flowerPos = null;
		if (a == Activity.IDLE || a == Activity.LOOK_AROUND || a == Activity.TALK) goal = null;
	}

	private BlockPos findFlower(ClientLevel level, Player p) {
		BlockPos base = BlockPos.containing(x, y, z);
		BlockPos best = null;
		double bestD = Double.MAX_VALUE;
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (int dx = -7; dx <= 7; dx++)
			for (int dz = -7; dz <= 7; dz++)
				for (int dy = -2; dy <= 2; dy++) {
					m.set(base.getX() + dx, base.getY() + dy, base.getZ() + dz);
					if (sniffed.containsKey(m)) continue;
					if (!level.getBlockState(m).is(BlockTags.FLOWERS)) continue;
					double dp = sqr(m.getX() + 0.5 - p.getX()) + sqr(m.getZ() + 0.5 - p.getZ());
					if (dp > 9 * 9) continue;
					double d = sqr(dx) + sqr(dz) + rng.nextDouble() * 4;
					if (d < bestD) {
						bestD = d;
						best = m.immutable();
					}
				}
		return best;
	}

	// ------------------------------------------------------------------ actions chosen by the AI

	private static final class Command {
		String action, target, label, anim;
		int ticks, maxTicks, phase, phaseTicks;
		Entity entity;
		BlockPos block;
		Vec3 point, stayAt;
		int waypoints;
	}

	private Command command;
	private int stayCloseTicks;

	/**
	 * Starts an action the AI chose. Returns null if it started, or a short explanation if it could not
	 * (that explanation is fed back to the AI as an event so it can correct itself).
	 */
	public String perform(String action, String target, Minecraft mc) {
		Player p = mc.player;
		ClientLevel level = mc.level;
		if (p == null || level == null || action == null || action.equals("none")) return null;
		String t = target == null ? "" : target.trim().toLowerCase(Locale.ROOT);
		if (held) {
			if (action.equals("follow_player") || action.equals("hide_behind_player")) return null; // already right there
			putDown(mc);
			note("wiggled out of the player's arms");
		}
		if (command != null) finishCommand(null, true);
		Command c = new Command();
		c.action = action;
		c.target = t;
		switch (action) {
			case "follow_player" -> {
				stayCloseTicks = 20 * 60;
				setActivity(Activity.FOLLOW);
				note("stopped and came back to the player");
				return null;
			}
			case "stay_here" -> {
				c.label = "waiting where the player told you to stay";
				c.stayAt = new Vec3(x, y, z);
				c.maxTicks = 20 * 600;
				c.anim = "look_around";
			}
			case "hide_behind_player" -> {
				c.label = "hiding behind the player";
				c.maxTicks = 20 * 12;
				c.anim = "scared";
			}
			case "go_to_creature" -> {
				String want = singular(t);
				if (want.isEmpty()) return "you wanted to go to a creature but did not say which one";
				Entity best = null;
				double bd = 32 * 32;
				for (Entity e : level.getEntities(p, p.getBoundingBox().inflate(32))) {
					if (!e.isAlive() || !(matchesEntity(e, want) || matchesEntity(e, t))) continue;
					double d = e.distanceToSqr(x, y, z);
					if (d < bd) { bd = d; best = e; }
				}
				if (best == null) return "you looked for a " + want + " but there is none within 32 blocks";
				if (best instanceof Enemy) return "you refused to walk up to the " + name(best) + " because monsters scare you";
				c.entity = best;
				c.label = "walking over to the " + name(best);
				c.maxTicks = 20 * 40;
			}
			case "go_to_block" -> {
				if (t.isEmpty()) return "you wanted to walk to a block but did not say which one";
				BlockPos b = findBlock(level, t, 16);
				if (b == null) return "you looked for " + t + " but there is none within 16 blocks";
				if (level.getFluidState(b).is(FluidTags.LAVA)) return "you refused to go near the lava";
				c.block = b;
				c.label = "walking over to the " + blockName(b);
				c.point = pointNear(b.getX() + 0.5, b.getZ() + 0.5, 1.2);
				c.maxTicks = 20 * 30;
			}
			case "sniff_flowers" -> {
				BlockPos f = t.isEmpty() || t.contains("flower") ? findFlower(level, p) : findBlock(level, t, 12);
				if (f == null) return "you wanted to sniff " + (t.isEmpty() ? "a flower" : t) + " but there is none nearby";
				setActivity(Activity.SNIFF_FLOWER);
				flowerPos = f;
				goal = pointNear(f.getX() + 0.5, f.getZ() + 0.5, 0.9);
				note("went to sniff a " + blockName(f) + " (your idea)");
				return null;
			}
			case "scout" -> {
				Vec3 dir = direction(p, t.isEmpty() ? "ahead" : t);
				if (dir == null) return "you didn't know which way \"" + t + "\" is";
				c.point = new Vec3(p.getX() + dir.x * 12, p.getY(), p.getZ() + dir.z * 12);
				c.label = "scouting " + (t.isEmpty() ? "ahead" : t);
				c.maxTicks = 20 * 30;
			}
			case "explore" -> {
				c.label = "exploring around the player";
				c.maxTicks = 20 * 45;
				c.waypoints = 4;
			}
			case "dance" -> {
				c.label = "dancing";
				c.maxTicks = 20 * 5;
				c.anim = (anims.get("dance") != null) ? "dance" : "excited";
			}
			case "sit_down" -> {
				if (!(anims.get("sit") != null)) return null;
				c.label = "sitting on the ground";
				c.stayAt = new Vec3(x, y, z);
				c.maxTicks = 20 * 600;
				c.anim = "sit";
			}
			default -> {
				return null;
			}
		}
		command = c;
		setActivity(Activity.COMMAND);
		note("started " + c.label);
		return null;
	}

	private void thinkCommand(ClientLevel level, Player p, double distToPlayer) {
		Command c = command;
		c.ticks++;
		c.phaseTicks++;
		if (c.ticks > c.maxTicks) {
			switch (c.action) {
				case "go_to_creature" -> finishCommand(c.phase == 0 ? "you could not reach the " + (c.entity != null ? name(c.entity) : c.target) + " in time" : null, c.phase > 0);
				case "go_to_block", "scout" -> finishCommand(c.phase == 0 ? "you could not get there in time" : null, c.phase > 0);
				default -> finishCommand(null, true);
			}
			return;
		}
		switch (c.action) {
			case "sit_down" -> {
				goal = null;
				if (distToPlayer > 20) {
					finishCommand(null, true);
					note("got up because the player walked away");
				}
			}
			case "stay_here" -> {
				goal = reached(c.stayAt, 0.8) ? null : c.stayAt;
				if (goal == null && c.ticks % 40 == 0) faceTowards(p.getX(), p.getZ());
				c.anim = goal == null ? "look_around" : null;
			}
			case "hide_behind_player" -> {
				Entity threat = nearest(level, p, 16, e -> e instanceof Enemy);
				double ax, az;
				if (threat != null) { ax = p.getX() - threat.getX(); az = p.getZ() - threat.getZ(); }
				else { double yr = Math.toRadians(p.getYRot()); ax = Math.sin(yr); az = -Math.cos(yr); }
				double len = Math.max(0.01, Math.sqrt(ax * ax + az * az));
				goal = new Vec3(p.getX() + ax / len * 1.4, p.getY(), p.getZ() + az / len * 1.4);
				if (reached(goal, 0.6)) {
					goal = null;
					if (threat != null) faceTowards(threat.getX(), threat.getZ());
					else faceTowards(p.getX(), p.getZ());
				}
			}
			case "go_to_creature" -> {
				Entity e = c.entity;
				if (e == null || !e.isAlive()) {
					finishCommand("the " + c.target + " you were going to disappeared", false);
					return;
				}
				if (distToPlayer > 22) {
					finishCommand("the " + name(e) + " was too far from the player, so you came back", false);
					return;
				}
				double d = Math.sqrt(sqr(e.getX() - x) + sqr(e.getZ() - z));
				goal = d > 2.2 ? pointNear(e.getX(), e.getZ(), 1.8) : null;
				faceTowards(e.getX(), e.getZ());
				if (c.phase == 0 && goal == null) {
					c.phase = 1;
					c.phaseTicks = 0;
					c.anim = "thinking";
					note("reached the " + describeCreature(e));
					AiCompanionClient.queueActionResult("You reached the " + describeCreature(e) + " and are now watching it up close.");
				}
				if (c.phase == 1 && c.phaseTicks > 20 * 12) finishCommand(null, true);
			}
			case "go_to_block" -> {
				if (c.phase == 0) {
					goal = c.point;
					if (reached(c.point, 0.7)) {
						c.phase = 1;
						c.phaseTicks = 0;
						goal = null;
						c.anim = "sniff";
						String n = blockName(c.block);
						note("reached the " + n);
						AiCompanionClient.queueActionResult("You reached the " + n + " and are standing next to it.");
					}
				} else {
					faceTowards(c.block.getX() + 0.5, c.block.getZ() + 0.5);
					if (c.phaseTicks > 20 * 6) finishCommand(null, true);
				}
			}
			case "scout" -> {
				if (c.phase == 0) {
					goal = c.point;
					if (reached(c.point, 1.0)) {
						c.phase = 1;
						c.phaseTicks = 0;
						goal = null;
						c.anim = "look_around";
					}
				} else if (c.phaseTicks > 60) {
					String seen = observe(level, p);
					note("scouted " + c.target + ": " + seen);
					AiCompanionClient.queueActionResult("You finished scouting " + (c.target.isEmpty() ? "ahead" : c.target)
							+ " (about " + Math.round(Math.sqrt(sqr(x - p.getX()) + sqr(z - p.getZ()))) + " blocks away from the player). "
							+ "Around you there: " + seen + ". You are running back to the player now. Tell them what you found.");
					finishCommand(null, true);
				}
			}
			case "explore" -> {
				if (goal == null || reached(goal, 0.7) || c.phaseTicks > 160) {
					if (c.waypoints-- <= 0) {
						finishCommand(null, true);
						return;
					}
					double a = rng.nextDouble() * Math.PI * 2, d = 4 + rng.nextDouble() * 7;
					goal = new Vec3(p.getX() + Math.cos(a) * d, p.getY(), p.getZ() + Math.sin(a) * d);
					c.phaseTicks = 0;
				}
			}
			case "dance" -> {
				goal = null;
				if (c.ticks % 12 == 0 && onGround) {
					vy = 0.3;
					onGround = false;
					hopStart = System.nanoTime();
					bodyYawTarget += 90;
				}
			}
			default -> finishCommand(null, true);
		}
	}

	/** Ends the current action. A non-null {@code problem} is reported back to the AI. */
	private void finishCommand(String problem, boolean success) {
		Command c = command;
		command = null;
		if (c == null) return;
		if (problem != null) {
			// Only remembered: it shows up in "You recently" next time the player talks, without an unprompted message.
			note("couldn't finish " + c.label + ": " + problem);
		} else if (success) {
			note("finished " + c.label);
		}
		if (activity == Activity.COMMAND) setActivity(Activity.IDLE);
	}

	private void commandStuck() {
		Command c = command;
		if (c == null) return;
		if (c.action.equals("explore")) {
			goal = null;
			stuckTicks = 0;
			return;
		}
		if (c.action.equals("scout") && c.phase == 0) {
			c.phase = 1; // look around wherever we got stuck
			c.phaseTicks = 0;
			goal = null;
			c.anim = "look_around";
			stuckTicks = 0;
			return;
		}
		finishCommand("the way was blocked and you could not get there", false);
	}

	public boolean hasCommand() {
		return command != null;
	}

	public String commandAnimation() {
		return command == null ? null : command.anim;
	}

	private boolean matchesEntity(Entity e, String want) {
		if (e instanceof net.minecraft.world.entity.player.Player pl) return pl.getName().getString().equalsIgnoreCase(want);
		String n = name(e);
		String id = net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath().replace('_', ' ');
		String custom = e.hasCustomName() && e.getCustomName() != null ? e.getCustomName().getString().toLowerCase(Locale.ROOT) : "";
		return n.equals(want) || id.equals(want) || n.contains(want) || want.contains(n) || (!custom.isEmpty() && custom.equals(want));
	}

	private BlockPos findBlock(ClientLevel level, String want, int r) {
		String w = singular(want);
		boolean water = w.equals("water") || w.contains("river") || w.contains("lake");
		boolean flower = w.equals("flower") || w.equals("flowers");
		String idWant = w.replace(' ', '_');
		String raw = want.trim().toLowerCase(Locale.ROOT), rawId = raw.replace(' ', '_');
		BlockPos base = BlockPos.containing(x, y, z);
		BlockPos best = null;
		double bd = Double.MAX_VALUE;
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (int dx = -r; dx <= r; dx++)
			for (int dz = -r; dz <= r; dz++)
				for (int dy = -5; dy <= 5; dy++) {
					m.set(base.getX() + dx, base.getY() + dy, base.getZ() + dz);
					boolean ok;
					if (water) ok = level.getFluidState(m).is(FluidTags.WATER) && level.getBlockState(m.above()).isAir();
					else {
						BlockState s = level.getBlockState(m);
						if (s.isAir()) continue;
						if (flower) ok = s.is(BlockTags.FLOWERS);
						else {
							String id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath();
							String nm = s.getBlock().getName().getString().toLowerCase(Locale.ROOT);
							ok = id.equals(idWant) || nm.equals(w) || id.contains(idWant) || nm.contains(w)
									|| id.contains(rawId) || nm.contains(raw);
						}
					}
					if (!ok) continue;
					double d = dx * dx + dz * dz + dy * dy * 2;
					if (d < bd) { bd = d; best = m.immutable(); }
				}
		return best;
	}

	private String observe(ClientLevel level, Player p) {
		Map<String, Integer> seen = new java.util.TreeMap<>();
		Vec3 me = new Vec3(x, y, z);
		for (Entity e : level.getEntities(p, new net.minecraft.world.phys.AABB(me, me).inflate(12))) {
			if (!e.isAlive() || e instanceof net.minecraft.world.entity.item.ItemEntity) continue;
			seen.merge((e instanceof Enemy ? "hostile " : "") + name(e), 1, Integer::sum);
		}
		StringBuilder sb = new StringBuilder();
		for (Map.Entry<String, Integer> e : seen.entrySet()) {
			if (sb.length() > 0) sb.append(", ");
			sb.append(e.getValue()).append(" ").append(e.getKey());
		}
		String blocks = Perception.scanBlocks(level, BlockPos.containing(x, y, z), new Vec3(x, y + 0.6, z));
		String biome = level.getBiome(BlockPos.containing(x, y, z)).unwrapKey().map(k -> k.identifier().getPath().replace('_', ' ')).orElse("?");
		return "biome " + biome + "; creatures: " + (sb.length() == 0 ? "none" : sb) + "; blocks: " + blocks;
	}

	private static Vec3 direction(Player p, String t) {
		double yr = Math.toRadians(p.getYRot());
		double fx = -Math.sin(yr), fz = Math.cos(yr);
		return switch (t) {
			case "ahead", "forward", "front", "in front" -> new Vec3(fx, 0, fz);
			case "behind", "back", "backwards" -> new Vec3(-fx, 0, -fz);
			case "left" -> new Vec3(fz, 0, -fx);
			case "right" -> new Vec3(-fz, 0, fx);
			case "north" -> new Vec3(0, 0, -1);
			case "south" -> new Vec3(0, 0, 1);
			case "east" -> new Vec3(1, 0, 0);
			case "west" -> new Vec3(-1, 0, 0);
			default -> null;
		};
	}

	private static String singular(String s) {
		String t = s.trim().toLowerCase(Locale.ROOT).replaceFirst("^(the|a|an|some) ", "");
		if (t.endsWith("ies") && t.length() > 4) return t.substring(0, t.length() - 3) + "y";
		if (t.endsWith("wolves")) return t.substring(0, t.length() - 3) + "f";
		if (t.endsWith("sheep") || t.endsWith("fish") || t.endsWith("ss")) return t;
		if (t.endsWith("es") && (t.endsWith("ches") || t.endsWith("shes") || t.endsWith("xes"))) return t.substring(0, t.length() - 2);
		if (t.endsWith("s") && t.length() > 3) return t.substring(0, t.length() - 1);
		return t;
	}

	private static String describeCreature(Entity e) {
		String n = name(e);
		if (e.hasCustomName() && e.getCustomName() != null) n += " named " + e.getCustomName().getString();
		return n;
	}

	// ------------------------------------------------------------------ movement

	private void move(ClientLevel level, Player p) {
		double speed = switch (activity) {
			case FOLLOW -> p.isSprinting() ? 0.30 : 0.22;
			case FLEE -> 0.26;
			case WANDER, SNIFF_FLOWER, WATCH_ANIMAL -> 0.09;
			case COMMAND -> command != null && command.action.equals("explore") ? 0.1 : 0.2;
			default -> 0.12;
		};
		double mx = 0, mz = 0;
		Vec3 steer = goal != null ? steerTarget(level, goal) : null;
		if (goal == null) {
			path = List.of();
			pathFor = null;
			pathComplete = true;
			noProgressTicks = 0;
		}
		if (steer != null) {
			double dx = steer.x - x, dz = steer.z - z;
			double d = Math.sqrt(dx * dx + dz * dz);
			if (d > 0.15) {
				double s = Math.min(speed, d);
				mx = dx / d * s;
				mz = dz / d * s;
			}
		}

		boolean moved = false;
		if (mx != 0 || mz != 0) {
			double nx = x + mx, nz = z + mz;
			Double g = groundAt(level, nx, y, nz);
			if (g != null && g <= y + 0.6 && !isLava(level, nx, g, nz)) {
				x = nx; z = nz; moved = true;
			} else if (g != null && g <= y + 1.3 && onGround && !isLava(level, nx, g, nz)) {
				vy = 0.42; // hop up a block
				onGround = false;
				hopStart = System.nanoTime();
				x = nx; z = nz; moved = true;
			} else {
				// blocked: try sliding along one axis
				Double gx = groundAt(level, x + mx, y, z);
				Double gz = groundAt(level, x, y, z + mz);
				if (gx != null && gx <= y + 0.6) { x += mx; moved = true; }
				else if (gz != null && gz <= y + 0.6) { z += mz; moved = true; }
			}
			if (!moved && stuckTicks == 10) repathIn = 0;
			if (!moved && ++stuckTicks > 30) {
				if (activity == Activity.FOLLOW) teleportNear(level, p);
				else if (activity == Activity.COMMAND && command != null) commandStuck();
				else setActivity(Activity.IDLE);
			} else if (moved) stuckTicks = 0;
		}

		// gravity / ground
		Double ground = groundAt(level, x, y + 0.5, z);
		double gy = ground != null ? ground : y - 1;
		if (y > gy + 0.01 || vy > 0) {
			vy -= 0.08;
			y += vy;
			if (y <= gy) {
				y = gy;
				vy = 0;
				onGround = true;
			} else onGround = false;
		} else {
			y = gy;
			vy = 0;
			onGround = true;
		}

		hSpeed = Math.sqrt(sqr(x - px) + sqr(z - pz));
		if (hSpeed > 0.02 && goal != null && !(activity == Activity.FLEE && reached(goal, 0.7))) {
			bodyYawTarget = (float) Math.toDegrees(Math.atan2(-(x - px), z - pz));
		}
		yaw += wrap(bodyYawTarget - yaw) * 0.3f;
	}

	/**
	 * Where to walk next on the way to g: follows an A* path around trees, walls and holes,
	 * recalculated about once a second (or right away when the goal moves or he gets stuck).
	 * Returns null when the goal can't be reached and he is already as close as he can get.
	 */
	private Vec3 steerTarget(ClientLevel level, Vec3 g) {
		double direct = Math.sqrt(sqr(g.x - x) + sqr(g.z - z));
		boolean goalMoved = pathFor == null || pathFor.distanceToSqr(g) > 2.25;
		if (goalMoved) {
			bestGoalDist = direct;
			noProgressTicks = 0;
		} else if (direct < bestGoalDist - 0.3) {
			bestGoalDist = direct;
			noProgressTicks = 0;
		} else if (direct > 1.5) {
			noProgressTicks++;
		}
		if (goalMoved || --repathIn <= 0 || (pathIndex >= path.size() && direct > 1.0 && pathComplete)) {
			PathFinder.Result r = PathFinder.find(level, x, y, z, g, 1500);
			path = r.waypoints();
			pathComplete = r.complete() || (direct < 1.5 && Math.abs(g.y - y) < 1.2);
			pathIndex = 0;
			pathFor = g;
			// unreachable searches are the expensive ones, so retry those less often
			repathIn = (pathComplete ? 20 : 50) + rng.nextInt(10);
		}
		while (pathIndex < path.size()) {
			Vec3 w = path.get(pathIndex);
			if (sqr(w.x - x) + sqr(w.z - z) < 0.35 * 0.35 && w.y < y + 0.7) pathIndex++;
			else break;
		}
		if (pathIndex >= path.size()) return pathComplete ? g : null;
		// cut corners on flat ground when the straight line is clear, so he doesn't zig-zag between block centers
		while (pathIndex + 1 < path.size()) {
			Vec3 next = path.get(pathIndex + 1);
			if (Math.abs(next.y - y) < 0.3 && Math.abs(path.get(pathIndex).y - y) < 0.3 && clearLine(level, next)) pathIndex++;
			else break;
		}
		if (pathIndex == path.size() - 1 && pathComplete && Math.abs(g.y - y) < 0.6 && clearLine(level, g)) return g;
		return path.get(pathIndex);
	}

	/** True if he can walk straight to t on level ground without bumping into anything. */
	private boolean clearLine(ClientLevel level, Vec3 t) {
		double dx = t.x - x, dz = t.z - z;
		double len = Math.sqrt(dx * dx + dz * dz);
		int steps = (int) Math.ceil(len / 0.3);
		for (int i = 1; i <= steps; i++) {
			double f = (double) i / steps;
			for (double side : new double[] { -0.3, 0, 0.3 }) {
				double sx = x + dx * f + (len > 0 ? -dz / len * side : 0), sz = z + dz * f + (len > 0 ? dx / len * side : 0);
				Double g = groundAt(level, sx, y, sz);
				if (g == null || Math.abs(g - y) > 0.3 || isLava(level, sx, g, sz)) return false;
			}
		}
		return true;
	}

	/** Top of the walkable surface in the column at (x,z), searching down from just above fromY. Water counts as a surface. */
	private static Double groundAt(ClientLevel level, double x, double fromY, double z) {
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
		int top = (int) Math.floor(fromY + 1.3);
		for (int by = top; by > top - 8; by--) {
			m.set(bx, by, bz);
			FluidState fs = level.getFluidState(m);
			if (fs.is(FluidTags.WATER)) {
				return by + (double) fs.getHeight(level, m) - 0.25;
			}
			BlockState s = level.getBlockState(m);
			var shape = s.getCollisionShape(level, m);
			if (!shape.isEmpty()) {
				double surface = by + shape.max(Direction.Axis.Y);
				if (surface <= fromY + 1.3) {
					// needs headroom: the block above must be passable
					m.set(bx, (int) Math.floor(surface + 0.05), bz);
					BlockState above = level.getBlockState(m);
					if (!above.getCollisionShape(level, m).isEmpty() && Math.floor(surface + 0.05) > by) return 999.0;
					return surface;
				}
			}
		}
		return null;
	}

	private static boolean isLava(ClientLevel level, double x, double y, double z) {
		BlockPos bp = BlockPos.containing(x, y - 0.1, z);
		return level.getFluidState(bp).is(FluidTags.LAVA) || level.getFluidState(bp.above()).is(FluidTags.LAVA);
	}

	private void teleportNear(ClientLevel level, Player p) {
		Vec3 spot = besidePlayer(p, 1.8);
		Double g = groundAt(level, spot.x, p.getY() + 1, spot.z);
		x = spot.x;
		z = spot.z;
		y = g != null && g < p.getY() + 2 ? g : p.getY();
		px = x; py = y; pz = z;
		vy = 0;
		yaw = prevYaw = bodyYawTarget = p.getYRot();
		path = List.of();
		pathFor = null;
		noProgressTicks = 0;
		unreachableTicks = 0;
		setActivity(Activity.IDLE);
	}

	private Vec3 besidePlayer(Player p, double d) {
		double yawRad = Math.toRadians(p.getYRot());
		double fx = -Math.sin(yawRad), fz = Math.cos(yawRad);
		double rx = -fz, rz = fx;
		return new Vec3(p.getX() - fx * d * 0.5 + rx * d * 0.85, p.getY(), p.getZ() - fz * d * 0.5 + rz * d * 0.85);
	}

	private Vec3 pointNear(double tx, double tz, double d) {
		double dx = x - tx, dz = z - tz;
		double len = Math.max(0.01, Math.sqrt(dx * dx + dz * dz));
		return new Vec3(tx + dx / len * d, y, tz + dz / len * d);
	}

	private boolean reached(Vec3 g, double r) {
		return sqr(g.x - x) + sqr(g.z - z) < r * r;
	}

	private void faceTowards(double tx, double tz) {
		bodyYawTarget = (float) Math.toDegrees(Math.atan2(-(tx - x), tz - z));
	}

	private Entity nearest(ClientLevel level, Player p, double radius, java.util.function.Predicate<Entity> pred) {
		Entity best = null;
		double bd = radius * radius;
		for (Entity e : level.getEntities(p, p.getBoundingBox().inflate(radius + 4))) {
			if (!e.isAlive() || !pred.test(e)) continue;
			double d = e.distanceToSqr(x, y, z);
			if (d < bd) {
				bd = d;
				best = e;
			}
		}
		return best;
	}

	public void addNote(String s) {
		note(s);
	}

	private void note(String s) {
		if (!notes.isEmpty() && notes.peekLast().equals(s)) return;
		notes.addLast(s);
		noteTimes.addLast(System.currentTimeMillis());
		while (notes.size() > 6) {
			notes.removeFirst();
			noteTimes.removeFirst();
		}
	}

	private static String name(Entity e) {
		return e.getType().getDescription().getString().toLowerCase();
	}

	private static String blockName(BlockPos pos) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null) return "flower";
		return mc.level.getBlockState(pos).getBlock().getName().getString().toLowerCase();
	}

	// ------------------------------------------------------------------ rendering

	public void render(Minecraft mc, CompanionConfig cfg, PoseStack poseStack, SubmitNodeCollector collector, Vec3 cam) {
		if (!active || mc.level == null) return;
		if (held) {
			// first person: drawn in the player's hands by HeldRenderer instead
			if (mc.player == null || mc.options.getCameraType().isFirstPerson()) return;
			renderCarriedThirdPerson(mc, cfg, poseStack, collector, cam, mc.player);
			return;
		}
		float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);
		double rx = px + (x - px) * pt;
		double ry = py + (y - py) * pt;
		double rz = pz + (z - pz) * pt;
		float ryaw = prevYaw + wrap(yaw - prevYaw) * pt;

		BlockPos bp = BlockPos.containing(rx, ry + 0.4, rz);
		int light = LightCoordsUtil.pack(mc.level.getBrightness(LightLayer.BLOCK, bp), mc.level.getBrightness(LightLayer.SKY, bp));

		poseStack.pushPose();
		poseStack.translate(rx - cam.x, ry - cam.y, rz - cam.z);
		poseStack.rotate(new Quaternionf().rotationY((float) Math.toRadians(180f - ryaw)));
		submitModel(mc, poseStack, collector, light, cfg.scale / 16f);
		poseStack.popPose();
	}

	private void renderCarriedThirdPerson(Minecraft mc, CompanionConfig cfg, PoseStack poseStack, SubmitNodeCollector collector, Vec3 cam, LocalPlayer p) {
		renderCarried(mc, poseStack, collector, cam, p, holdMode, puppet, look(), cfg.scale);
	}

	/** Seen from outside (F5, or the recorded you in a replay): in the holder's off hand. */
	public static void renderCarried(Minecraft mc, PoseStack poseStack, SubmitNodeCollector collector, Vec3 cam,
			net.minecraft.world.entity.player.Player holder, Hold mode, Puppet puppet, Puppet.Look look, float baseScale) {
		float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);
		Vec3 pos = holder.getPosition(pt);
		float body = holder.yBodyRotO + wrap(holder.yBodyRot - holder.yBodyRotO) * pt;
		double r = Math.toRadians(body);
		double fx = -Math.sin(r), fz = Math.cos(r);
		double lx = fz, lz = -fx; // the holder's left
		boolean crouch = holder.isCrouching();
		double up, fwd, side;
		float scale;
		boolean leftIsOff = holder.getMainArm() == net.minecraft.world.entity.HumanoidArm.RIGHT;
		up = crouch ? 0.6 : 0.82;
		fwd = 0.42;
		side = leftIsOff ? 0.36 : -0.36;
		scale = baseScale * Body.OFFHAND_CARRY_SCALE;
		double wx = pos.x + fx * fwd + lx * side, wy = pos.y + up, wz = pos.z + fz * fwd + lz * side;
		BlockPos bp = BlockPos.containing(wx, wy + 0.3, wz);
		int light = LightCoordsUtil.pack(mc.level.getBrightness(LightLayer.BLOCK, bp), mc.level.getBrightness(LightLayer.SKY, bp));
		poseStack.pushPose();
		poseStack.translate(wx - cam.x, wy - cam.y, wz - cam.z);
		poseStack.rotate(new Quaternionf().rotationY((float) Math.toRadians(180f - body)));
		puppet.submit(mc, look, poseStack, collector, light, scale / 16f);
		poseStack.popPose();
	}

	/** Animates him (walk/idle/held + emotion) and submits the model at the pose stack's origin, feet at y=0, facing +Z. */
	public void submitModel(Minecraft mc, PoseStack poseStack, SubmitNodeCollector collector, int light, float scale) {
		puppet.submit(mc, look(), poseStack, collector, light, scale);
	}

	/** What he's doing right now, as far as animation goes (also what's saved into Flashback replays). */
	public Puppet.Look look() {
		long now = System.nanoTime();
		boolean moving = !held && hSpeed > 0.02;
		float hopAge = -1f;
		if (hopStart > 0) {
			hopAge = (now - hopStart) / 1e9f;
			if (hopAge >= 0.4f) {
				hopStart = -1;
				hopAge = -1f;
			}
		}
		if (waiting) return new Puppet.Look(held, (float) hSpeed, true, (now - waitingStart) / 1e9f, null, 0, null, 0, hopAge, "thinking");
		if (emotion != null && now < emotionUntil)
			return new Puppet.Look(held, (float) hSpeed, false, 0, emotion, (now - emotionStart) / 1e9f, null, 0, hopAge, emotion);
		emotion = null;
		String overlay = null, tex = null;
		float ot = activityTicks / 20f;
		if (!held) {
			String ca = commandAnimation();
			if (ca != null && !(moving && !ca.equals("excited") && !ca.equals("dance"))) {
				overlay = ca;
				if (ca.equals("sniff")) tex = "sniff";
			} else if (activity == Activity.SNIFF_FLOWER && goal == null) {
				overlay = "sniff";
				tex = "sniff";
			} else if (activity == Activity.LOOK_AROUND) {
				overlay = "look_around";
			} else if (activity == Activity.WATCH_ANIMAL && goal == null) {
				overlay = "thinking";
			}
		}
		return new Puppet.Look(held, (float) hSpeed, false, 0, null, 0, overlay, ot, hopAge, tex);
	}

	public float yawNow() {
		return yaw;
	}

	private static double sqr(double v) {
		return v * v;
	}

	private static float wrap(float deg) {
		deg %= 360f;
		if (deg >= 180f) deg -= 360f;
		if (deg < -180f) deg += 360f;
		return deg;
	}
}
