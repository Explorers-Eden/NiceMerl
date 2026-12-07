package eu.explorerseden.nicemerl;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.border.WorldBorder;

/**
 * Where players can actually go: inside the vanilla world border and, with the Nice Control Center, inside its
 * hard border (square or round, config/nicecontrolcenter-borders.json). Merl never sends anyone past either.
 * The soft border doesn't count: the outer wilds beyond it are open to players.
 */
final class MerlBorders {
	/** Targets this close to a border are left out, so nobody is guided right up against the wall. */
	static final int MARGIN = 8;
	private static final String NCC_FILE = "nicecontrolcenter-borders.json";

	/** A Nice Control Center hard border: center, radius and shape. */
	record Hard(double x, double z, double radius, boolean circle) {
		boolean inside(double px, double pz, double margin) {
			double r = radius - margin, dx = px - x, dz = pz - z;
			return circle ? dx * dx + dz * dz <= r * r : Math.abs(dx) <= r && Math.abs(dz) <= r;
		}
	}

	private static volatile Map<String, Hard> hard = Map.of();
	private static volatile long modified = Long.MIN_VALUE;

	private MerlBorders() {}

	/**
	 * The borders of a level right now, as a snapshot that's safe to use off the server thread: the vanilla world
	 * border's box and, if set, the Nice Control Center's hard border.
	 */
	record Area(double minX, double maxX, double minZ, double maxZ, Hard hard) {
		/** Whether a block column lies inside every border, at least {@code margin} blocks in. */
		boolean inside(double x, double z, double margin) {
			if (x < minX + margin || x > maxX - margin || z < minZ + margin || z > maxZ - margin) return false;
			return hard == null || hard.inside(x, z, margin);
		}

		boolean inside(double x, double z) {
			return inside(x, z, MARGIN);
		}

		/**
		 * How far from (x, z), along either axis, the borders reach at most: past this, every column is outside.
		 * Lets searches stop early instead of walking rings that are all beyond the border.
		 */
		double reach(double x, double z) {
			double x1 = minX, x2 = maxX, z1 = minZ, z2 = maxZ;
			if (hard != null) {
				x1 = Math.max(x1, hard.x() - hard.radius());
				x2 = Math.min(x2, hard.x() + hard.radius());
				z1 = Math.max(z1, hard.z() - hard.radius());
				z2 = Math.min(z2, hard.z() + hard.radius());
			}
			return Math.max(Math.max(Math.abs(x1 - x), Math.abs(x2 - x)), Math.max(Math.abs(z1 - z), Math.abs(z2 - z)));
		}
	}

	/** The level's borders right now. Call on the server thread. */
	static Area of(ServerLevel level) {
		WorldBorder border = level.getWorldBorder();
		return new Area(border.getMinX(), border.getMaxX(), border.getMinZ(), border.getMaxZ(), hard(level));
	}

	static boolean inside(ServerLevel level, double x, double z) {
		return of(level).inside(x, z);
	}

	/** The Nice Control Center's hard border in this level, or null (not installed, none set, or 0 = none). */
	static Hard hard(ServerLevel level) {
		reload();
		return hard.get(level.dimension().identifier().toString());
	}

	/** Re-reads the Nice Control Center's borders when the file changed (it can be edited while the server runs). */
	private static void reload() {
		Path file = FabricLoader.getInstance().getConfigDir().resolve(NCC_FILE);
		long now;
		try {
			now = Files.exists(file) ? Files.getLastModifiedTime(file).toMillis() : -1;
		} catch (Exception e) {
			return;
		}
		if (now == modified) return;
		Map<String, Hard> read = new java.util.HashMap<>();
		if (now != -1) {
			try {
				JsonObject all = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
				for (Map.Entry<String, JsonElement> e : all.entrySet()) {
					if (!e.getValue().isJsonObject()) continue;
					JsonObject b = e.getValue().getAsJsonObject();
					double radius = b.has("hard") ? b.get("hard").getAsDouble() : 0;
					if (radius <= 0) continue;
					read.put(e.getKey(), new Hard(b.has("x") ? b.get("x").getAsDouble() : 0, b.has("z") ? b.get("z").getAsDouble() : 0,
							radius, b.has("shape") && "circle".equals(b.get("shape").getAsString())));
				}
			} catch (Exception e) {
				NiceMerl.LOGGER.warn("Could not read {}: {}", NCC_FILE, e.toString());
				return;
			}
		}
		hard = Map.copyOf(read);
		modified = now;
	}
}
