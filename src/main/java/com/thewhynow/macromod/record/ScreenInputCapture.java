package com.thewhynow.macromod.record;

import com.thewhynow.macromod.macro.Macro.ScreenEvent;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;

/**
 * Feeds menu input to the recorder. Menus handle keys and clicks themselves, so none of it ever
 * reaches the key mappings.
 *
 * <p>Chat is skipped because sent messages are already recorded, and replaying the typing as well
 * would send them twice. The pause menu and everything opened from it is skipped too.
 */
public final class ScreenInputCapture {
	private final MacroRecorder recorder;
	private boolean inPauseMenu;

	private ScreenInputCapture(MacroRecorder recorder) {
		this.recorder = recorder;
	}

	public static void register(MacroRecorder recorder) {
		ScreenInputCapture capture = new ScreenInputCapture(recorder);

		ScreenEvents.BEFORE_INIT.register((client, screen, width, height) -> capture.listen(screen));
		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			if (client.gui.screen() == null) {
				capture.inPauseMenu = false;
			}
		});
	}

	private void listen(Screen screen) {
		if (screen instanceof PauseScreen) {
			inPauseMenu = true;
		}

		ScreenKeyboardEvents.beforeKeyPress(screen).register((s, event) -> key(s, ScreenEvent.Type.KEY_PRESS, event));
		ScreenKeyboardEvents.beforeKeyRelease(screen).register((s, event) -> key(s, ScreenEvent.Type.KEY_RELEASE, event));
		ScreenKeyboardEvents.beforeCharType(screen).register((s, event) ->
				add(s, ScreenEvent.Type.CHAR, 0, 0, 0, 0, 0, 0, event.codepoint(), 0, 0));
		ScreenMouseEvents.beforeMouseClick(screen).register((s, event) -> mouse(s, ScreenEvent.Type.CLICK, event, 0, 0));
		ScreenMouseEvents.beforeMouseRelease(screen).register((s, event) -> mouse(s, ScreenEvent.Type.RELEASE, event, 0, 0));
		ScreenMouseEvents.beforeMouseDrag(screen).register((s, event, dx, dy) -> mouse(s, ScreenEvent.Type.DRAG, event, dx, dy));
		ScreenMouseEvents.beforeMouseScroll(screen).register((s, x, y, dx, dy) ->
				add(s, ScreenEvent.Type.SCROLL, x - s.width / 2.0, y - s.height / 2.0, 0, 0, 0, 0, 0, dx, dy));
	}

	private void key(Screen screen, ScreenEvent.Type type, KeyEvent event) {
		add(screen, type, 0, 0, 0, event.key(), event.keycode(), event.modifiers(), 0, 0, 0);
	}

	private void mouse(Screen screen, ScreenEvent.Type type, MouseButtonEvent event, double dx, double dy) {
		add(screen, type, event.x() - screen.width / 2.0, event.y() - screen.height / 2.0,
				event.button(), 0, 0, event.modifiers(), 0, dx, dy);
	}

	private void add(Screen screen, ScreenEvent.Type type, double x, double y, int button, int key, int keycode,
			int modifiers, int codepoint, double dx, double dy) {
		if (inPauseMenu || screen instanceof ChatScreen) {
			return;
		}

		recorder.onScreenInput(new ScreenEvent(type, screen.getClass().getName(), x, y, button, key, keycode,
				modifiers, codepoint, dx, dy));
	}
}
