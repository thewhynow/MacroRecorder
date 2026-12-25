package com.thewhynow.macromod.macro;

import java.util.List;

/**
 * A recorded macro: a sparse, per-tick list of input deltas plus the chat messages and
 * commands that were sent while recording.
 *
 * <p>Frames are sparse — a tick with no change at all produces no frame, and {@link Frame#keys()}
 * is {@code null} when the movement state is unchanged from the previous frame.
 */
public record Macro(int version, String name, int lengthTicks, boolean look, List<Frame> frames) {
	public static final int CURRENT_VERSION = 4;

	/** A single tick of a macro. Every field except {@link #tick()} may be null/empty. */
	public record Frame(
			int tick,
			MacroInput keys,
			List<String> pressed,
			List<String> released,
			Float yaw,
			Float pitch,
			List<Message> messages,
			List<ScreenEvent> screen,
			Call call,
			Equip equip) {
	}

	/**
	 * Puts an item into a hotbar slot.
	 *
	 * @param slot    hotbar slot, 1-9
	 * @param command command that opens the menu holding the item, or null for the inventory only
	 * @param item    part of the item's name
	 */
	public record Equip(int slot, String command, String item) {
	}

	/** Runs another saved macro, by name, before carrying on with this one. */
	public record Call(String name, int times) {
	}

	/**
	 * Input given to a menu (sign editor, chest, inventory...). Mouse positions are stored relative
	 * to the centre of the screen, so they still line up after the window is resized.
	 *
	 * @param screen class name of the menu that received the input
	 */
	public record ScreenEvent(
			Type type,
			String screen,
			double x,
			double y,
			int button,
			int key,
			int keycode,
			int modifiers,
			int codepoint,
			double deltaX,
			double deltaY) {
		public enum Type { KEY_PRESS, KEY_RELEASE, CHAR, CLICK, RELEASE, DRAG, SCROLL }
	}

	/** The seven movement booleans vanilla derives from the key mappings each tick. */
	public record MacroInput(
			boolean forward,
			boolean backward,
			boolean left,
			boolean right,
			boolean jump,
			boolean shift,
			boolean sprint) {
		public static final MacroInput NONE = new MacroInput(false, false, false, false, false, false, false);
	}

	public record Message(Kind kind, String text) {
		public enum Kind { CHAT, COMMAND }
	}

	public int eventCount() {
		int count = 0;

		for (Frame frame : frames) {
			if (frame.keys() != null) count++;
			if (frame.pressed() != null) count += frame.pressed().size();
			if (frame.released() != null) count += frame.released().size();
			if (frame.messages() != null) count += frame.messages().size();
			if (frame.screen() != null) count += frame.screen().size();
			if (frame.call() != null) count++;
			if (frame.equip() != null) count++;
		}

		return count;
	}

	public int messageCount() {
		int count = 0;

		for (Frame frame : frames) {
			if (frame.messages() != null) count += frame.messages().size();
		}

		return count;
	}
}
