package com.thewhynow.macromod.play;

import com.thewhynow.macromod.macro.Macro;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

import java.util.Locale;

/**
 * Puts a named item into a hotbar slot. If the item is not already in the inventory, it runs a
 * command that opens a menu (ender chest, backpack, farming toolkit) and takes it from there.
 * Ticked once per client tick until {@link #isDone()} or {@link #error()} is set.
 */
final class EquipTask {
	private static final int INVENTORY_SIZE = 36;
	private static final int TIMEOUT_TICKS = 100;
	/** Time for the server to answer a click before its result is read. */
	private static final int SETTLE_TICKS = 10;

	private enum Stage { START, FIND_IN_MENU, TAKE, MOVE }

	private final Macro.Equip equip;
	private Stage stage = Stage.START;
	private int waited;
	private boolean done;
	private String error;

	EquipTask(Macro.Equip equip) {
		this.equip = equip;
	}

	boolean isDone() {
		return done;
	}

	String error() {
		return error;
	}

	void tick(Minecraft client, LocalPlayer player) {
		waited++;

		switch (stage) {
			case START -> start(player);
			case FIND_IN_MENU -> findInMenu(client, player);
			case TAKE -> take(client, player);
			case MOVE -> move(client, player);
		}

		if (error != null && client.gui.screen() instanceof AbstractContainerScreen<?>) {
			player.closeContainer();
		}
	}

	private void start(LocalPlayer player) {
		if (findInInventory(player) >= 0) {
			next(Stage.MOVE);
		} else if (equip.command() == null) {
			error = "there is no '" + equip.item() + "' in your inventory.";
		} else {
			player.closeContainer();
			player.connection.sendCommand(equip.command());
			next(Stage.FIND_IN_MENU);
		}
	}

	private void findInMenu(Minecraft client, LocalPlayer player) {
		if (client.gui.screen() instanceof AbstractContainerScreen<?> screen
				&& screen.getMenu() != player.inventoryMenu) {
			AbstractContainerMenu menu = screen.getMenu();

			for (Slot slot : menu.slots) {
				if (slot.container != player.getInventory() && matches(slot.getItem())) {
					if (player.getInventory().getFreeSlot() < 0) {
						error = "your inventory is full.";
					} else {
						click(client, player, menu, slot.index);
						next(Stage.TAKE);
					}

					return;
				}
			}
		}

		// Menus can take a few ticks to fill, so only give up after the timeout.
		if (waited > TIMEOUT_TICKS) {
			error = "could not find '" + equip.item() + "' with /" + equip.command() + ".";
		}
	}

	private void take(Minecraft client, LocalPlayer player) {
		if (waited < SETTLE_TICKS) {
			return;
		}

		// A real chest leaves the item on the cursor; a custom menu may hand it over directly.
		if (client.gui.screen() instanceof AbstractContainerScreen<?> screen
				&& !screen.getMenu().getCarried().isEmpty()) {
			for (Slot slot : screen.getMenu().slots) {
				if (slot.container == player.getInventory() && !slot.hasItem()
						&& slot.getContainerSlot() < INVENTORY_SIZE) {
					click(client, player, screen.getMenu(), slot.index);
					waited = 0;
					return;
				}
			}
		} else if (findInInventory(player) >= 0) {
			player.closeContainer();
			next(Stage.MOVE);
			return;
		}

		if (waited > TIMEOUT_TICKS) {
			error = "'" + equip.item() + "' did not arrive in your inventory.";
		}
	}

	private void move(Minecraft client, LocalPlayer player) {
		if (waited < SETTLE_TICKS) {
			return;
		}

		if (client.gui.screen() instanceof AbstractContainerScreen<?>) {
			player.closeContainer();
		}

		int from = findInInventory(player);

		if (from < 0) {
			error = "'" + equip.item() + "' is no longer in your inventory.";
			return;
		}

		int hotbar = equip.slot() - 1;

		if (from != hotbar) {
			// In the player's own menu the hotbar is slots 36-44 and the rest keep their index.
			int menuSlot = from < 9 ? INVENTORY_SIZE + from : from;
			client.gameMode.handleContainerInput(player.inventoryMenu.containerId, menuSlot, hotbar,
					ContainerInput.SWAP, player);
		}

		done = true;
	}

	private static void click(Minecraft client, LocalPlayer player, AbstractContainerMenu menu, int slot) {
		client.gameMode.handleContainerInput(menu.containerId, slot, 0, ContainerInput.PICKUP, player);
	}

	private void next(Stage following) {
		stage = following;
		waited = 0;
	}

	/** Inventory index of the item, preferring the wanted hotbar slot, or -1. */
	private int findInInventory(LocalPlayer player) {
		Inventory inventory = player.getInventory();

		if (matches(inventory.getItem(equip.slot() - 1))) {
			return equip.slot() - 1;
		}

		for (int i = 0; i < INVENTORY_SIZE; i++) {
			if (matches(inventory.getItem(i))) {
				return i;
			}
		}

		return -1;
	}

	private boolean matches(ItemStack stack) {
		if (stack.isEmpty()) {
			return false;
		}

		String name = ChatFormatting.stripFormatting(stack.getHoverName().getString());
		return name.toLowerCase(Locale.ROOT).contains(equip.item().toLowerCase(Locale.ROOT));
	}
}
