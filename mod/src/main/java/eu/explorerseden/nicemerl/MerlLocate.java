package eu.explorerseden.nicemerl;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import com.mojang.datafixers.util.Pair;

import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.NoiseBiomeResolver;
import net.minecraft.world.level.levelgen.WorldgenRandom;

import me.lucko.fabric.api.permissions.v0.Permissions;

/**
 * "Where's the closest cherry grove?" and "where's a slime chunk?": Merl looks it up in the world and
 * answers with coordinates. Biomes are searched like /locate biome, off the server thread.
 */
public final class MerlLocate {
	public static final String PERMISSION_LOCATE = "nicemerl.locate";
	/** How far biomes are searched, in blocks, and the steps between samples, like /locate. */
	private static final int BIOME_RADIUS = 6400;
	private static final int HORIZONTAL_STEP = 32;
	private static final int VERTICAL_STEP = 64;
	/** How far slime chunks are searched, in chunks (one in ten chunks is one, so this is plenty). */
	private static final int SLIME_RADIUS = 32;
	/** Slimes spawn in slime chunks below this height. */
	private static final int SLIME_MAX_Y = 40;
	private static final long SLIME_SALT = 987234911L;
	private static final TextColor COORDS_COLOR = TextColor.fromRgb(0xFFD966);
	/** Biomes whose height matters, so Merl gives the Y too. */
	private static final TagKey<Biome> UNDERGROUND = TagKey.create(Registries.BIOME, Identifier.fromNamespaceAndPath("c", "is_underground"));

	private static volatile BiomeNames names;
	private static volatile MinecraftServer namesFor;

	private MerlLocate() {}

	/** Every biome on the server with its English name, built once per server. */
	static BiomeNames names(MinecraftServer server) {
		if (namesFor != server || names == null) {
			Map<String, String> biomes = new LinkedHashMap<>();
			Language language = Language.getInstance();
			for (Identifier id : server.registryAccess().lookupOrThrow(Registries.BIOME).keySet()) {
				String key = "biome." + id.getNamespace() + "." + id.getPath().replace('/', '.');
				biomes.put(id.toString(), language.has(key) ? language.getOrDefault(key) : null);
			}
			List<String> dimensions = new java.util.ArrayList<>();
			for (ServerLevel level : server.getAllLevels()) dimensions.add(level.dimension().identifier().toString());
			names = new BiomeNames(biomes, dimensions);
			namesFor = server;
		}
		return names;
	}

	/**
	 * Answers the question if it asks where a biome or slime chunk is, and returns true; otherwise
	 * returns false and the question goes to the wiki as usual.
	 */
	static boolean handle(CommandSourceStack source, String question, Consumer<Component> reply) {
		MerlConfig config = NiceMerl.config();
		if (!config.locateBiomes && !config.locateSlimeChunks) return false;
		if (!Permissions.check(source, PERMISSION_LOCATE, true)) return false;
		BiomeNames biomeNames = names(source.getServer());
		BiomeNames.Request request = biomeNames.parse(question);
		if (request == null) return false;
		if (request.slime() && !config.locateSlimeChunks || !request.slime() && !config.locateBiomes) return false;
		ServerLevel level = source.getLevel();
		BlockPos from = BlockPos.containing(source.getPosition());
		String user = source.getTextName();
		if (request.slime()) {
			reply.accept(slimeChunk(level, from, request.here(), user, canTeleport(source)));
			return true;
		}

		Registry<Biome> registry = source.getServer().registryAccess().lookupOrThrow(Registries.BIOME);
		Set<Holder<Biome>> wanted = new HashSet<>();
		for (String id : request.biomes()) registry.get(Identifier.parse(id)).ifPresent(wanted::add);
		String asked = biomeNames.display(request.biomes().get(0));
		Holder<Biome> standingIn = level.getBiome(from);
		if (wanted.contains(standingIn)) {
			reply.accept(Component.literal(MerlLines.pick("locate_here", "biome", name(biomeNames, standingIn), "user", user)));
			return true;
		}
		Set<Holder<Biome>> possible = level.getChunkSource().getGenerator().getBiomeSource().possibleBiomes();
		if (wanted.stream().noneMatch(possible::contains)) {
			// It grows somewhere else, like the Nether or the Deep Blue.
			for (ServerLevel other : source.getServer().getAllLevels()) {
				if (other.getChunkSource().getGenerator().getBiomeSource().possibleBiomes().stream().anyMatch(wanted::contains)) {
					reply.accept(Component.literal(MerlLines.pick("locate_other_dimension", "biome", asked,
							"dimension", dimensionName(other.dimension().identifier()), "user", user)));
					return true;
				}
			}
			reply.accept(Component.literal(MerlLines.pick("locate_never", "biome", asked, "user", user)));
			return true;
		}

		reply.accept(Component.literal(MerlLines.pick("locate_looking")).withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC));
		closest(source, wanted, asked, MerlLines.wantsGuide(question), "locate_found", reply);
		return true;
	}

	/**
	 * Looks for the closest of the wanted biomes off the server thread and replies with its coordinates (and a
	 * [Guide me], or a guide right away when {@code guide}); the line comes from {@code pool}.
	 */
	static void closest(CommandSourceStack source, Set<Holder<Biome>> wanted, String asked, boolean guideNow, String pool, Consumer<Component> reply) {
		ServerLevel level = source.getLevel();
		BlockPos from = BlockPos.containing(source.getPosition());
		String user = source.getTextName();
		BiomeNames biomeNames = names(source.getServer());
		boolean teleport = canTeleport(source);
		MinecraftServer server = source.getServer();
		MerlBorders.Area area = MerlBorders.of(level);
		// Biome sampling is pure world-generation math, made to run off the server thread.
		NiceMerl.lookupAsync(() -> {
					Pair<BlockPos, Holder<Biome>> inside = closestBiome(level, wanted, from, area);
					// Nothing inside the borders: is there one beyond them? Then she says so instead of "none nearby".
					if (inside == null && area.reach(from.getX(), from.getZ()) < BIOME_RADIUS) {
						return closestBiome(level, wanted, from, null) != null ? BEYOND_BORDER : null;
					}
					return inside;
				},
				found -> server.execute(() -> {
					if (found == BEYOND_BORDER) {
						reply.accept(Component.literal(MerlLines.pick("locate_beyond_border", "biome", asked, "user", user)));
						return;
					}
					if (found == null) {
						reply.accept(Component.literal(MerlLines.pick("locate_far", "biome", asked,
								"distance", String.format(Locale.ROOT, "%,d", BIOME_RADIUS), "user", user)));
						return;
					}
					BlockPos pos = found.getFirst();
					Holder<Biome> biome = found.getSecond();
					boolean height = biome.is(UNDERGROUND) || biome.unwrapKey().map(k -> k.identifier().getPath())
							.filter(p -> p.contains("cave") || p.contains("cavern") || p.contains("deep_dark") || p.contains("underground")).isPresent();
					boolean guide = guideNow && source.getPlayer() != null && NiceMerl.config().particleGuide;
					MutableComponent answer = found(MerlLines.pick(pool, "biome", name(biomeNames, biome), "user", user,
							"distance", distance(from, pos), "direction", BiomeNames.direction(pos.getX() - from.getX(), pos.getZ() - from.getZ())),
							pos.getX(), height ? pos.getY() : null, pos.getZ(), teleport, guide ? null : name(biomeNames, biome));
					if (guide) answer.append(MerlGuide.startNow(source.getPlayer(), pos.getX(), height ? (double) pos.getY() : null, pos.getZ(), name(biomeNames, biome)));
					reply.accept(answer);
				}));
	}

	/** Stands for "there's one, but only beyond the world border". */
	private static final Pair<BlockPos, Holder<Biome>> BEYOND_BORDER = Pair.of(BlockPos.ZERO, null);

	/**
	 * The closest of the wanted biomes, sampled like /locate biome (a spiral out from the player, every
	 * {@link #HORIZONTAL_STEP} blocks, heights closest to theirs first), but only where players can go: inside
	 * {@code area}, or anywhere when it's null. Stops early once every ring left is beyond the borders.
	 */
	static Pair<BlockPos, Holder<Biome>> closestBiome(ServerLevel level, Set<Holder<Biome>> wanted, BlockPos from, MerlBorders.Area area) {
		BiomeSource source = level.getChunkSource().getGenerator().getBiomeSource();
		Set<Holder<Biome>> possible = new HashSet<>(source.possibleBiomes());
		possible.retainAll(wanted);
		if (possible.isEmpty()) return null;
		NoiseBiomeResolver resolver = source.createCachingResolver(level.getChunkSource().randomState());
		int rings = Math.floorDiv(BIOME_RADIUS, HORIZONTAL_STEP);
		if (area != null) rings = Math.min(rings, (int) Math.ceil(area.reach(from.getX(), from.getZ()) / HORIZONTAL_STEP));
		int[] heights = Mth.outFromOrigin(from.getY(), level.getMinY() + 1, level.getMaxY() + 1, VERTICAL_STEP).toArray();
		for (BlockPos.MutableBlockPos step : BlockPos.spiralAround(BlockPos.ZERO, rings, Direction.EAST, Direction.SOUTH)) {
			int x = from.getX() + step.getX() * HORIZONTAL_STEP, z = from.getZ() + step.getZ() * HORIZONTAL_STEP;
			if (area != null && !area.inside(x, z)) continue;
			int qx = QuartPos.fromBlock(x), qz = QuartPos.fromBlock(z);
			for (int y : heights) {
				Holder<Biome> biome = resolver.getNoiseBiome(qx, QuartPos.fromBlock(y), qz);
				if (possible.contains(biome)) return Pair.of(new BlockPos(x, y, z), biome);
			}
		}
		return null;
	}

	/**
	 * "Take me to 100 64 -200 (in the nether)": a guide to fixed coordinates, in the named dimension or the player's
	 * own. Null when the message has no coordinates.
	 */
	static Component coordinates(ServerPlayer player, String question) {
		Integer[] at = MerlLines.coordinates(question);
		if (at == null) return null;
		String user = player.getName().getString();
		ServerLevel here = player.level();
		ServerLevel level = namedDimension(player.level().getServer(), question);
		if (level == null) level = here;
		String label = at[1] != null ? "X " + at[0] + ", Y " + at[1] + ", Z " + at[2] : "X " + at[0] + ", Z " + at[2];
		Identifier dimension = level.dimension().identifier();
		if (!MerlBorders.of(level).inside(at[0], at[2], 0)) {
			return Component.literal(MerlLines.pick("coords_beyond_border", "target", label, "user", user));
		}
		if (!NiceMerl.config().particleGuide) {
			return found(MerlLines.pick("coords_noted", "user", user), at[0], at[1], at[2], canTeleport(player.createCommandSourceStack()), null);
		}
		if (level != here) {
			MerlGuide.start(player, at[0], at[1] == null ? null : (double) at[1], at[2], label, dimension);
			return Component.literal(MerlLines.pick("coords_other_dimension", "dimension", dimensionName(dimension), "target", label, "user", user));
		}
		BlockPos from = player.blockPosition();
		MutableComponent answer = found(MerlLines.pick("coords_found", "user", user,
				"distance", distance(from, new BlockPos(at[0], from.getY(), at[2])),
				"direction", BiomeNames.direction(at[0] - from.getX(), at[2] - from.getZ())),
				at[0], at[1], at[2], canTeleport(player.createCommandSourceStack()), null);
		return answer.append(MerlGuide.startNow(player, at[0], at[1] == null ? null : (double) at[1], at[2], label));
	}

	/** The dimension named in the message ("the nether", "end", "minecraft:the_end", "deep blue"), or null. */
	static ServerLevel namedDimension(MinecraftServer server, String question) {
		String text = " " + question.toLowerCase(Locale.ROOT).replace("_", " ") + " ";
		ServerLevel best = null;
		int bestLength = 0;
		for (ServerLevel level : server.getAllLevels()) {
			Identifier id = level.dimension().identifier();
			String path = id.getPath().replace('_', ' ').replace('/', ' ');
			String plain = path.startsWith("the ") ? path.substring(4) : path;
			for (String name : List.of(id.toString().replace('_', ' '), path, plain)) {
				if (name.length() > bestLength && text.matches(".*\\b" + java.util.regex.Pattern.quote(name) + "\\b.*")) {
					best = level;
					bestLength = name.length();
				}
			}
		}
		return best;
	}

	/** "Where's my bed?" / "where did I die?": the respawn point or last death, with distance and [Guide me]. */
	static Component home(ServerPlayer player, String kind, boolean guide) {
		String user = player.getName().getString();
		net.minecraft.core.GlobalPos target;
		if (kind.equals("death")) {
			target = player.getLastDeathLocation().orElse(null);
			if (target == null) return Component.literal(MerlLines.pick("death_none", "user", user));
		} else {
			ServerPlayer.RespawnConfig respawn = player.getRespawnConfig();
			if (respawn == null) return Component.literal(MerlLines.pick("bed_none", "user", user));
			target = respawn.respawnData().globalPos();
		}
		if (!target.dimension().equals(player.level().dimension())) {
			return Component.literal(MerlLines.pick(kind + "_other_dimension", "user", user,
					"dimension", dimensionName(target.dimension().identifier())));
		}
		BlockPos pos = target.pos(), from = player.blockPosition();
		String label = kind.equals("death") ? "where you died" : "your bed";
		MutableComponent answer = found(MerlLines.pick(kind + "_found", "user", user, "distance", distance(from, pos),
				"direction", BiomeNames.direction(pos.getX() - from.getX(), pos.getZ() - from.getZ())),
				pos.getX(), pos.getY(), pos.getZ(), canTeleport(player.createCommandSourceStack()), guide ? null : label);
		if (guide && NiceMerl.config().particleGuide) answer.append(MerlGuide.startNow(player, pos.getX(), (double) pos.getY(), pos.getZ(), label));
		return answer;
	}

	private static Component slimeChunk(ServerLevel level, BlockPos from, boolean here, String user, boolean teleport) {
		if (level.dimension() != Level.OVERWORLD) {
			return Component.literal(MerlLines.pick("slime_wrong_dimension", "user", user));
		}
		ChunkPos start = ChunkPos.containing(from);
		long seed = level.getSeed();
		MerlBorders.Area area = MerlBorders.of(level);
		if (isSlimeChunk(start.x(), start.z(), seed)) {
			return Component.literal(MerlLines.pick("slime_here", "y", String.valueOf(SLIME_MAX_Y), "user", user));
		}
		if (here) {
			// "is this a slime chunk?": no, but here's the closest one.
			ChunkPos closest = closestSlimeChunk(start, from, seed, area);
			return closest == null ? Component.literal(MerlLines.pick("slime_not_here", "user", user))
					: slimeAnswer("slime_not_here_found", closest, from, user, teleport);
		}
		ChunkPos closest = closestSlimeChunk(start, from, seed, area);
		return closest == null ? Component.literal(MerlLines.pick("slime_none", "user", user))
				: slimeAnswer("slime_found", closest, from, user, teleport);
	}

	private static Component slimeAnswer(String pool, ChunkPos chunk, BlockPos from, String user, boolean teleport) {
		int x = chunk.getMiddleBlockX(), z = chunk.getMiddleBlockZ();
		BlockPos middle = new BlockPos(x, from.getY(), z);
		MutableComponent answer = found(MerlLines.pick(pool, "user", user, "distance", distance(from, middle),
				"direction", BiomeNames.direction(x - from.getX(), z - from.getZ())), x, null, z, teleport, null);
		return answer.append(Component.literal(" " + MerlLines.pick("slime_hint", "y", String.valueOf(SLIME_MAX_Y),
				"x1", String.valueOf(chunk.getMinBlockX()), "z1", String.valueOf(chunk.getMinBlockZ()),
				"x2", String.valueOf(chunk.getMaxBlockX()), "z2", String.valueOf(chunk.getMaxBlockZ())))
				.withStyle(ChatFormatting.GRAY)).append(NiceMerl.config().particleGuide ? MerlGuide.offer(x, null, z, "the slime chunk") : Component.empty());
	}

	/**
	 * The slime chunk whose middle is closest to the position, or null if there's none nearby. With an area, only
	 * chunks whose middle players can reach (inside the world border and the Nice Control Center's hard border).
	 */
	static ChunkPos closestSlimeChunk(ChunkPos start, BlockPos from, long seed, MerlBorders.Area area) {
		ChunkPos best = null;
		double bestDistance = Double.MAX_VALUE;
		for (int dx = -SLIME_RADIUS; dx <= SLIME_RADIUS; dx++) {
			for (int dz = -SLIME_RADIUS; dz <= SLIME_RADIUS; dz++) {
				int x = start.x() + dx, z = start.z() + dz;
				if (!isSlimeChunk(x, z, seed)) continue;
				if (area != null && !area.inside(x * 16 + 8, z * 16 + 8)) continue;
				double ex = x * 16 + 8 - from.getX(), ez = z * 16 + 8 - from.getZ();
				double d = ex * ex + ez * ez;
				if (d < bestDistance) {
					best = new ChunkPos(x, z);
					bestDistance = d;
				}
			}
		}
		return best;
	}

	/** The same rule Minecraft uses when spawning slimes. */
	static boolean isSlimeChunk(int x, int z, long seed) {
		return WorldgenRandom.seedSlimeChunk(x, z, seed, SLIME_SALT).nextInt(10) == 0;
	}

	/** The line, then the coordinates: click to copy them, or (for operators) to fill in a /tp. */
	static MutableComponent found(String line, int x, Integer y, int z, boolean teleport, String label) {
		String shown = y != null ? "X " + x + ", Y " + y + ", Z " + z : "X " + x + ", Z " + z;
		String copy = y != null ? x + " " + y + " " + z : x + " ~ " + z;
		Style style = Style.EMPTY.withColor(COORDS_COLOR).withUnderlined(true);
		style = teleport
				? style.withClickEvent(new ClickEvent.SuggestCommand("/tp @s " + copy))
						.withHoverEvent(new HoverEvent.ShowText(Component.literal("Click to teleport there")))
				: style.withClickEvent(new ClickEvent.CopyToClipboard(copy))
						.withHoverEvent(new HoverEvent.ShowText(Component.literal("Click to copy")));
		MutableComponent answer = Component.literal(line + " ").append(Component.literal(shown).withStyle(style));
		return label != null && NiceMerl.config().particleGuide ? answer.append(MerlGuide.offer(x, y, z, label)) : answer;
	}

	static boolean canTeleport(CommandSourceStack source) {
		return source.getPlayer() != null && Permissions.check(source, "minecraft.command.teleport", PermissionLevel.GAMEMASTERS);
	}

	private static String distance(BlockPos from, BlockPos to) {
		double dx = to.getX() - from.getX(), dz = to.getZ() - from.getZ();
		return String.format(Locale.ROOT, "%,d", Math.round(Math.sqrt(dx * dx + dz * dz)));
	}

	private static String name(BiomeNames names, Holder<Biome> biome) {
		return biome.unwrapKey().map(k -> names.display(k.identifier().toString())).orElse("biome");
	}

	/** "the Nether", "the End", or the dimension's name ("the Deep Blue"). */
	static String dimensionName(Identifier id) {
		String path = id.getPath().replace('_', ' ');
		if (id.getNamespace().equals("minecraft") && path.equals("overworld")) return "the Overworld";
		if (id.getNamespace().equals("minecraft") && path.equals("the nether")) return "the Nether";
		if (id.getNamespace().equals("minecraft") && path.equals("the end")) return "the End";
		StringBuilder out = new StringBuilder("the");
		for (String w : path.split(" ")) {
			if (!w.isEmpty() && !w.equals("the")) out.append(' ').append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
		}
		return out.toString();
	}
}
