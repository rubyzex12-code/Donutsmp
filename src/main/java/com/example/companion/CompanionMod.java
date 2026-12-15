package com.example.companion;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Follower pet: /companion toggles it. Follows across dimensions and vacuums nearby items into your inventory. */
public class CompanionMod implements ModInitializer {
	private static final Map<UUID, UUID> PETS = new HashMap<>(); // player -> pet entity
	private static final double MAX_DIST = 16.0;
	private static final double PICKUP_RANGE = 8.0;

	@Override
	public void onInitialize() {
		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
			dispatcher.register(CommandManager.literal("companion").executes(ctx -> {
				ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
				MinecraftServer server = ctx.getSource().getServer();
				if (PETS.containsKey(player.getUuid())) {
					removePet(server, player.getUuid());
					ctx.getSource().sendFeedback(() -> Text.literal("Companion dismissed."), false);
				} else {
					spawnPet(player);
					ctx.getSource().sendFeedback(() -> Text.literal("Companion summoned!"), false);
				}
				return 1;
			})));

		ServerTickEvents.END_SERVER_TICK.register(server -> {
			if (server.getTicks() % 10 != 0) return;
			for (UUID playerId : List.copyOf(PETS.keySet())) {
				ServerPlayerEntity player = server.getPlayerManager().getPlayer(playerId);
				if (player == null) continue; // offline: keep entry, pet is rebuilt on return
				Entity pet = findPet(server, PETS.get(playerId));
				if (pet == null || pet.getEntityWorld() != player.getEntityWorld() || pet.distanceTo(player) > MAX_DIST) {
					if (pet != null) pet.discard();
					spawnPet(player);
					continue;
				}
				collectItems((ServerWorld) pet.getEntityWorld(), pet, player);
			}
		});
	}

	private static void spawnPet(ServerPlayerEntity player) {
		ServerWorld world = (ServerWorld) player.getEntityWorld();
		BlockPos pos = player.getBlockPos().up();
		// Allay is used as the body (flying, follows well). Swap the type for anything else you like.
		Entity pet = EntityType.ALLAY.spawn(world, pos, SpawnReason.COMMAND);
		if (pet == null) return;
		pet.setCustomName(Text.literal(player.getName().getString() + "'s Companion"));
		pet.setCustomNameVisible(true);
		pet.setInvulnerable(true);
		if (pet instanceof MobEntity mob) mob.setPersistent();
		PETS.put(player.getUuid(), pet.getUuid());
	}

	private static void removePet(MinecraftServer server, UUID playerId) {
		Entity pet = findPet(server, PETS.remove(playerId));
		if (pet != null) pet.discard();
	}

	private static Entity findPet(MinecraftServer server, UUID id) {
		if (id == null) return null;
		for (ServerWorld w : server.getWorlds()) {
			Entity e = w.getEntity(id);
			if (e != null && e.isAlive()) return e;
		}
		return null;
	}

	private static void collectItems(ServerWorld world, Entity pet, ServerPlayerEntity player) {
		List<ItemEntity> items = world.getEntitiesByClass(ItemEntity.class,
			pet.getBoundingBox().expand(PICKUP_RANGE), e -> e.isAlive() && !e.cannotPickup());
		for (ItemEntity item : items) {
			ItemStack stack = item.getStack();
			player.getInventory().insertStack(stack);
			if (stack.isEmpty()) item.discard();
		}
	}
}
