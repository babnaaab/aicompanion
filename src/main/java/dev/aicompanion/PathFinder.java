package dev.aicompanion;

import net.minecraft.world.level.BlockGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * A small A* pathfinder over the block grid, like the one real mobs use: it walks around trees and walls,
 * steps up single blocks, drops down up to three, swims, and never walks into lava, fire or cactus.
 * Runs on the client only, reading the blocks the client already has loaded.
 */
public final class PathFinder {
	public record Result(List<Vec3> waypoints, boolean complete) {
		public static final Result NONE = new Result(List.of(), false);
	}

	private static final int[][] DIRS = { {1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1} };

	private record Node(long key, int x, int y, int z, double floor, double g, double f, Node parent) { }

	private PathFinder() { }

	/** Finds a path from (sx,sy,sz) towards goal. If the goal can't be reached, the path ends at the closest reachable spot. */
	public static Result find(BlockGetter level, double sx, double sy, double sz, Vec3 goal, int maxNodes) {
		int startX = floor(sx), startZ = floor(sz);
		int startY = floor(sy + 0.25);
		Double sf = floorAt(level, startX, startY, startZ);
		if (sf == null) {
			sf = floorAt(level, startX, startY - 1, startZ);
			if (sf != null) startY--;
		}
		if (sf == null) sf = sy;
		int gx = floor(goal.x), gz = floor(goal.z), gy = floor(goal.y + 0.25);

		PriorityQueue<Node> open = new PriorityQueue<>((a, b) -> Double.compare(a.f, b.f));
		Map<Long, Double> best = new HashMap<>();
		Node start = new Node(key(startX, startY, startZ), startX, startY, startZ, sf, 0, h(startX, startY, startZ, gx, gy, gz), null);
		open.add(start);
		best.put(start.key, 0.0);
		Node closest = start;
		double closestH = start.f;
		int expanded = 0;

		while (!open.isEmpty() && expanded < maxNodes) {
			Node n = open.poll();
			if (n.g > best.getOrDefault(n.key, Double.MAX_VALUE) + 1e-6) continue;
			expanded++;
			double hn = h(n.x, n.y, n.z, gx, gy, gz);
			if (hn < closestH) {
				closestH = hn;
				closest = n;
			}
			if (n.x == gx && n.z == gz && Math.abs(n.y - gy) <= 1) return build(n, true);

			for (int[] d : DIRS) {
				int nx = n.x + d[0], nz = n.z + d[1];
				boolean diagonal = d[0] != 0 && d[1] != 0;
				if (diagonal && (!passable(level, n.x + d[0], n.y, n.z) || !passable(level, n.x, n.y, n.z + d[1])
						|| !passable(level, n.x + d[0], n.y + 1, n.z) || !passable(level, n.x, n.y + 1, n.z + d[1]))) continue;
				int ny = Integer.MIN_VALUE;
				Double nf = null;
				// step up one block (needs room above our own head)
				Double up = floorAt(level, nx, n.y + 1, nz);
				if (up != null && up - n.floor <= 1.05 && passable(level, n.x, n.y + 1, n.z)) {
					ny = n.y + 1;
					nf = up;
				}
				if (nf == null) {
					Double same = floorAt(level, nx, n.y, nz);
					if (same != null && same - n.floor <= 1.05) {
						ny = n.y;
						nf = same;
					}
				}
				if (nf == null && passable(level, nx, n.y, nz) && passable(level, nx, n.y + 1, nz)) {
					for (int drop = 1; drop <= 3; drop++) { // walk off a ledge
						Double low = floorAt(level, nx, n.y - drop, nz);
						if (low != null) {
							ny = n.y - drop;
							nf = low;
							break;
						}
						if (!passable(level, nx, n.y - drop, nz)) break;
					}
				}
				if (nf == null) continue;
				double cost = diagonal ? 1.414 : 1.0;
				if (ny > n.y) cost += 0.8;
				if (ny < n.y) cost += 0.3 * (n.y - ny);
				if (inWater(level, nx, ny, nz)) cost += 3;
				if (nearDanger(level, nx, ny, nz)) cost += 6;
				double g = n.g + cost;
				long k = key(nx, ny, nz);
				if (g >= best.getOrDefault(k, Double.MAX_VALUE)) continue;
				best.put(k, g);
				open.add(new Node(k, nx, ny, nz, nf, g, g + h(nx, ny, nz, gx, gy, gz), n));
			}
		}
		return closest == start ? Result.NONE : build(closest, false);
	}

	private static Result build(Node end, boolean complete) {
		List<Vec3> pts = new ArrayList<>();
		for (Node n = end; n != null && n.parent != null; n = n.parent) {
			pts.add(new Vec3(n.x + 0.5, n.floor, n.z + 0.5));
		}
		Collections.reverse(pts);
		return new Result(pts, complete);
	}

	/**
	 * Where you'd stand in block space (x,y,z): the height of the floor, or null if you can't stand there.
	 * Low blocks (slabs, carpets, snow, paths) count as floor inside the same block.
	 */
	static Double floorAt(BlockGetter level, int x, int y, int z) {
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos(x, y, z);
		BlockState here = level.getBlockState(m);
		if (dangerous(level, m, here)) return null;
		if (water(level, m)) return passable(level, x, y + 1, z) || water(level, m.above()) ? (double) y + 0.6 : null;
		VoxelShape shape = here.getCollisionShape(level, m);
		if (!shape.isEmpty()) {
			double top = shape.max(Direction.Axis.Y);
			if (top > 0.6) return null; // a full block or fence is in the way
			return passable(level, x, y + 1, z) ? y + top : null;
		}
		m.set(x, y - 1, z);
		BlockState below = level.getBlockState(m);
		if (dangerous(level, m, below)) return null;
		if (water(level, m)) return (double) y - 0.4;
		VoxelShape bs = below.getCollisionShape(level, m);
		if (bs.isEmpty()) return null;
		double top = bs.max(Direction.Axis.Y);
		if (top > 1.0) return null; // fences and walls: you can't stand on them
		if (top < 0.5) return null; // we'd be standing in the block below, handled there
		return y - 1 + top;
	}

	static boolean passable(BlockGetter level, int x, int y, int z) {
		BlockPos p = new BlockPos(x, y, z);
		BlockState s = level.getBlockState(p);
		if (lava(level, p) || dangerous(level, p, s)) return false;
		return s.getCollisionShape(level, p).isEmpty();
	}

	private static boolean inWater(BlockGetter level, int x, int y, int z) {
		return water(level, new BlockPos(x, y, z));
	}

	private static boolean dangerous(BlockGetter level, BlockPos p, BlockState s) {
		return lava(level, p) || s.getBlock() instanceof BaseFireBlock || s.is(Blocks.CACTUS) || s.is(Blocks.MAGMA_BLOCK)
				|| s.is(Blocks.SWEET_BERRY_BUSH) || s.is(Blocks.POWDER_SNOW) || s.getBlock() instanceof CampfireBlock || s.is(Blocks.WITHER_ROSE);
	}

	private static boolean nearDanger(BlockGetter level, int x, int y, int z) {
		for (int dx = -1; dx <= 1; dx++)
			for (int dz = -1; dz <= 1; dz++)
				for (int dy = -1; dy <= 0; dy++)
					if (lava(level, new BlockPos(x + dx, y + dy, z + dz))) return true;
		return false;
	}

	private static boolean water(BlockGetter level, BlockPos p) {
		return level.getFluidState(p).getType().isSame(Fluids.WATER);
	}

	private static boolean lava(BlockGetter level, BlockPos p) {
		return level.getFluidState(p).getType().isSame(Fluids.LAVA);
	}

	private static double h(int x, int y, int z, int gx, int gy, int gz) {
		int dx = Math.abs(x - gx), dz = Math.abs(z - gz);
		return Math.max(dx, dz) + 0.414 * Math.min(dx, dz) + Math.abs(y - gy) * 0.8;
	}

	private static long key(int x, int y, int z) {
		return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
	}

	private static int floor(double v) {
		return (int) Math.floor(v);
	}
}
