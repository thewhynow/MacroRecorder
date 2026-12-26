package com.thewhynow.macromod.play;

import com.thewhynow.macromod.MacroModClient;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Instant buys an item, starting from the open Bazaar menu. Menus are read by the names of their
 * items, and nothing is bought unless the price can be read and is within {@link #MAX_TOTAL_PRICE}.
 * Ticked once per client tick until {@link #isDone()} or {@link #error()} is set.
 */
public final class BazaarBuyTask {
	public static final double MAX_TOTAL_PRICE = 2_000_000;
	/** Margin over the listed unit price, since a large instant buy climbs the order book. */
	private static final double PRICE_MARGIN = 1.04;
	private static final int TIMEOUT_TICKS = 100;
	private static final int SEARCH_SLOT = 45;
	/** Where the searched item sits in the results: second row, third column. */
	private static final int RESULT_SLOT = 11;
	private static final int PRODUCT_SLOT = 13;
	/** The results are left up for 1.35 seconds before the click. */
	private static final int RESULT_DELAY_TICKS = 27;
	private static final String SKYBLOCKER_OVERLAY = "de.hysky.skyblocker.skyblock.searchoverlay.OverlayScreen";
	/** Time for the server to finish filling a menu before it is read. */
	private static final int SETTLE_TICKS = 10;

	private static final Pattern UNIT_PRICE = Pattern.compile("^Price per unit: ([\\d,]+(?:\\.\\d+)?) coins");
	private static final Pattern TOTAL_PRICE = Pattern.compile("^(?:Total )?[Pp]rice: ([\\d,]+(?:\\.\\d+)?) coins");
	private static final Pattern AMOUNT = Pattern.compile("^Amount: ([\\d,]+)x");

	private enum Stage { SEARCH, SEARCH_SIGN, RESULTS, PRODUCT, AMOUNT, AMOUNT_SIGN, CONFIRM, CLOSE }

	private final int amount;
	private final String item;
	private Stage stage = Stage.SEARCH;
	private int waited;
	private int settled;
	private boolean done;
	/** The main page's menu, so that it is not mistaken for the search results. */
	private int searchMenuId;
	private String error;

	public BazaarBuyTask(int amount, String item) {
		this.amount = amount;
		this.item = item;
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
			case SEARCH_SIGN -> type(client, item, Stage.RESULTS);
			case AMOUNT_SIGN -> type(client, Integer.toString(amount), Stage.CONFIRM);
			case CLOSE -> close(client, player);
			default -> readMenu(client, player);
		}

		if (!done && error == null && waited > TIMEOUT_TICKS) {
			error = stage == Stage.CONFIRM
					? "no confirm screen with a readable price. Check your purse to see whether it bought. " + describe(client)
					: "the Bazaar did not show what was expected (step " + stage + "). " + describe(client);
		}

		if (error != null) {
			dump(client, player);
		}
	}

	/** Writes the open menu's title, items and lore to the game log, to show why a step failed. */
	private void dump(Minecraft client, LocalPlayer player) {
		Screen screen = client.gui.screen();
		StringBuilder out = new StringBuilder("Bazaar purchase stopped at ").append(stage).append(": ").append(error);

		if (screen == null) {
			out.append("\n  no screen open");
		} else {
			out.append("\n  screen ").append(screen.getClass().getName()).append(" '")
					.append(screen.getTitle().getString()).append('\'');
		}

		if (screen instanceof AbstractContainerScreen<?> container) {
			for (Slot slot : container.getMenu().slots) {
				ItemStack stack = slot.getItem();

				if (slot.container == player.getInventory() || stack.isEmpty()) {
					continue;
				}

				ItemLore lore = stack.get(DataComponents.LORE);
				List<String> lines = lore == null ? List.of()
						: lore.lines().stream().map(Component::getString).toList();
				out.append("\n  ").append(slot.index).append(' ').append(stack.getItem())
						.append(" '").append(stack.getHoverName().getString()).append("' ").append(lines);
			}
		}

		MacroModClient.LOGGER.warn(out.toString());
	}

	/** The open screen's title and the name of its product slot, for error messages. */
	private static String describe(Minecraft client) {
		Screen screen = client.gui.screen();

		if (screen == null) {
			return "No menu was open.";
		}

		String seen = "Open: '" + screen.getTitle().getString() + "'";

		if (screen instanceof AbstractContainerScreen<?> container
				&& container.getMenu().slots.size() > PRODUCT_SLOT) {
			seen += ", middle item: '" + container.getMenu().getSlot(PRODUCT_SLOT).getItem().getHoverName().getString() + "'";
		}

		return seen + ".";
	}

	private void type(Minecraft client, String text, Stage following) {
		Screen screen = client.gui.screen();
		EditBox overlay = stage == Stage.SEARCH_SIGN ? overlayField(screen) : null;

		if (overlay == null && !(screen instanceof AbstractSignEditScreen)) {
			return;
		}

		settled++;

		if (settled == SETTLE_TICKS) {
			if (overlay != null) {
				overlay.setValue(text);
			} else {
				text.codePoints().forEach(c -> screen.charTyped(new CharacterEvent(c)));
			}
		} else if (settled >= 2 * SETTLE_TICKS) {
			// Not closed in the same tick as typing: Skyblocker's sign calculator submits the value it
			// worked out when the sign was last drawn.
			screen.onClose();
			next(following);
		}
	}

	/** The search box of Skyblocker's overlay, which replaces the Bazaar's search sign, or null. */
	private static EditBox overlayField(Screen screen) {
		if (screen != null && screen.getClass().getName().equals(SKYBLOCKER_OVERLAY)) {
			for (GuiEventListener child : screen.children()) {
				if (child instanceof EditBox box) {
					return box;
				}
			}
		}

		return null;
	}

	private void readMenu(Minecraft client, LocalPlayer player) {
		if (!(client.gui.screen() instanceof AbstractContainerScreen<?> screen)
				|| screen.getMenu() == player.inventoryMenu) {
			settled = 0;
			return;
		}

		if (++settled < (stage == Stage.RESULTS ? RESULT_DELAY_TICKS : SETTLE_TICKS)) {
			return;
		}

		AbstractContainerMenu menu = screen.getMenu();
		String title = clean(screen.getTitle().getString());

		switch (stage) {
			case SEARCH -> {
				if (title.startsWith("bazaar")) {
					searchMenuId = menu.containerId;
					click(client, player, menu, searchButton(menu, player), Stage.SEARCH_SIGN);
				}
			}
			case RESULTS -> {
				// The product page is checked for the item's name before anything is bought.
				if (menu.containerId != searchMenuId && menu.slots.size() > RESULT_SLOT
						&& !menu.getSlot(RESULT_SLOT).getItem().isEmpty()) {
					click(client, player, menu, menu.getSlot(RESULT_SLOT), Stage.PRODUCT);
				}
			}
			case PRODUCT -> checkProduct(client, player, menu);
			case AMOUNT -> click(client, player, menu, find(menu, player, "Custom Amount"), Stage.AMOUNT_SIGN);
			case CONFIRM -> {
				if (title.contains("confirm")) {
					confirm(client, player, menu);
				}
			}
			default -> {
			}
		}
	}

	/** The sign that searches the Bazaar, found by name or else by its usual place on the main page. */
	private static Slot searchButton(AbstractContainerMenu menu, LocalPlayer player) {
		Slot named = find(menu, player, "Search");

		if (named == null && menu.slots.size() > SEARCH_SLOT && menu.getSlot(SEARCH_SLOT).getItem().is(Items.OAK_SIGN)) {
			return menu.getSlot(SEARCH_SLOT);
		}

		return named;
	}

	private void checkProduct(Minecraft client, LocalPlayer player, AbstractContainerMenu menu) {
		Slot button = find(menu, player, "Buy Instantly");

		if (button == null || find(menu, player, item) == null) {
			return;
		}

		Double unit = read(button.getItem(), UNIT_PRICE);

		if (unit == null) {
			error = "could not read the price of '" + item + "'.";
		} else if (unit * amount * PRICE_MARGIN > MAX_TOTAL_PRICE) {
			error = "%dx would cost about %,.0f coins, over the limit of %,.0f."
					.formatted(amount, unit * amount * PRICE_MARGIN, MAX_TOTAL_PRICE);
		} else {
			click(client, player, menu, button, Stage.AMOUNT);
		}
	}

	private void confirm(Minecraft client, LocalPlayer player, AbstractContainerMenu menu) {
		for (Slot slot : menu.slots) {
			if (slot.container == player.getInventory()) {
				continue;
			}

			Double total = read(slot.getItem(), TOTAL_PRICE);

			if (total == null) {
				continue;
			}

			Double shown = read(slot.getItem(), AMOUNT);

			if (total > MAX_TOTAL_PRICE) {
				error = "the total is %,.0f coins, over the limit of %,.0f.".formatted(total, MAX_TOTAL_PRICE);
			} else if (shown != null && shown.intValue() != amount) {
				error = "the confirm screen shows %d items, not %d.".formatted(shown.intValue(), amount);
			} else {
				click(client, player, menu, slot, Stage.CLOSE);
			}

			return;
		}
	}

	/** Leaves the Bazaar, as Escape would, once the server has had time to answer the purchase. */
	private void close(Minecraft client, LocalPlayer player) {
		if (waited < SETTLE_TICKS) {
			return;
		}

		if (client.gui.screen() instanceof AbstractContainerScreen<?>) {
			player.closeContainer();
		}

		done = true;
	}

	private void click(Minecraft client, LocalPlayer player, AbstractContainerMenu menu, Slot slot,
			Stage following) {
		if (slot != null) {
			client.gameMode.handleContainerInput(menu.containerId, slot.index, 0, ContainerInput.PICKUP, player);
			next(following);
		}
	}

	private void next(Stage following) {
		stage = following;
		waited = 0;
		settled = 0;
	}

	/** The menu's own slot (not the player's inventory) whose item has exactly this name, or null. */
	private static Slot find(AbstractContainerMenu menu, LocalPlayer player, String name) {
		String wanted = clean(name);

		for (Slot slot : menu.slots) {
			if (slot.container != player.getInventory() && !slot.getItem().isEmpty()
					&& clean(slot.getItem().getHoverName().getString()).equals(wanted)) {
				return slot;
			}
		}

		return null;
	}

	/** The first number in the item's lore matching {@code pattern}, or null. */
	private static Double read(ItemStack stack, Pattern pattern) {
		ItemLore lore = stack.get(DataComponents.LORE);
		List<Component> lines = lore == null ? List.of() : lore.lines();

		for (Component line : lines) {
			Matcher matcher = pattern.matcher(ChatFormatting.stripFormatting(line.getString()).trim());

			if (matcher.find()) {
				return Double.parseDouble(matcher.group(1).replace(",", ""));
			}
		}

		return null;
	}

	/** Lower case, without colour codes or the symbols some item names start with. */
	private static String clean(String text) {
		return ChatFormatting.stripFormatting(text).toLowerCase(Locale.ROOT)
				.replaceAll("[^a-z0-9' -]", "").trim();
	}
}
