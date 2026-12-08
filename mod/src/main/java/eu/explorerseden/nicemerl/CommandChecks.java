package eu.explorerseden.nicemerl;

import java.util.function.Predicate;

import me.lucko.fabric.api.permissions.v0.Permissions;

import net.fabricmc.fabric.api.permission.v1.PermissionContext;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

/** Permission checks for commands, in the form Minecraft accepts from 26.4 on (it refuses plain predicates). */
final class CommandChecks {
	private CommandChecks() {}

	static Predicate<CommandSourceStack> require(String permission, boolean fallback) {
		return of(source -> Permissions.check(source, permission, fallback), fallback);
	}

	static Predicate<CommandSourceStack> require(String permission, PermissionLevel fallback) {
		return of(source -> Permissions.check(source, permission, fallback), false);
	}

	/** Any check; {@code open}: whether players without special permissions normally pass it. */
	static Predicate<CommandSourceStack> of(Predicate<CommandSourceStack> check, boolean open) {
		return PermissionPredicates.custom(context -> check.test(source(context)), open);
	}

	/** Who is asking: the running command's source, the player typing, or (functions being read) only a permission level. */
	private static CommandSourceStack source(PermissionContext context) {
		// As an object: for a player it isn't always what its key says.
		if (raw(context, PermissionContext.COMMAND_SOURCE_STACK) instanceof CommandSourceStack s) return s;
		if (raw(context, PermissionContext.ENTITY) instanceof ServerPlayer p) return p.createCommandSourceStack();
		return new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null,
				LevelBasedPermissionSet.forLevel(context.permissionLevel()), CommonComponents.EMPTY, null);
	}

	@SuppressWarnings("unchecked")
	private static Object raw(PermissionContext context, PermissionContext.Key<?> key) {
		return context.get((PermissionContext.Key<Object>) key);
	}
}
