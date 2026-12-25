package com.thewhynow.macromod.play;

import com.mojang.blaze3d.platform.InputConstants;
import com.thewhynow.macromod.macro.Macro;
import com.thewhynow.macromod.macro.MacroStorage;
import com.thewhynow.macromod.macro.TrackedKeys;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Replays a macro by driving the vanilla key mappings. Runs on {@code ClientTickEvents.START_CLIENT_TICK},
 * which fires at the head of {@code Minecraft.tick()} — before {@code handleKeybinds()} and before the
 * player's input tick — so state written here is picked up in the same tick.
 *
 * <p>Frames are sparse deltas, but the held state is re-asserted every tick: vanilla (and the player's
 * own keyboard) can clear key state at any time, and a missed re-assert on a sparse macro would leave
 * the player walking, or stuck still, for the rest of the replay.
 */
public final class MacroPlayer {
	/** How long to wait for a menu the macro has input for, e.g. while a laggy server opens it. */
	private static final int SCREEN_TIMEOUT_TICKS = 100;
	/** Two clicks of one button this close together count as a double click. */
	private static final int DOUBLE_CLICK_TICKS = 5;

	private Macro macro;
	private String name;
	private boolean applyLook;
	private int tick;
	private int frameIndex;
	private boolean lookInitialised;
	private Macro.MacroInput heldInput = Macro.MacroInput.NONE;
	private final Set<String> heldActions = new HashSet<>();
	private final Deque<Macro.ScreenEvent> pendingScreen = new ArrayDeque<>();
	private int runsLeft;
	/** A call from the current frame, entered once that tick's input has been delivered. */
	private Macro.Call pendingCall;
	private Macro.Equip pendingEquip;
	private EquipTask equipTask;
	/** The macros waiting for the current one to return, innermost first. */
	private final Deque<Caller> callers = new ArrayDeque<>();
	private int waited;
	private Screen lastClickScreen;
	private int lastClickButton;
	private int lastClickTick;

	private record Caller(Macro macro, String name, int tick, int frameIndex, int runsLeft) {
	}

	public boolean isPlaying() {
		return macro != null;
	}

	/** The macro that was asked to play, not whatever it has called into. */
	public String currentName() {
		return callers.isEmpty() ? name : callers.peekLast().name();
	}

	/** True if {@code other} is playing now or is waiting for a call to return. */
	public boolean isUsing(String other) {
		return isPlaying() && (other.equals(name) || callers.stream().anyMatch(c -> c.name().equals(other)));
	}

	public void start(String name, Macro macro, boolean applyLook, int times) {
		this.macro = macro;
		this.name = name;
		this.applyLook = applyLook;
		this.runsLeft = times;
		this.callers.clear();
		rewind();
	}

	/** Runs a single equip step on its own, outside any saved macro. */
	public void equip(Macro.Equip equip) {
		Macro.Frame frame = new Macro.Frame(0, null, null, null, null, null, null, null, null, equip);
		start("(equip)", new Macro(Macro.CURRENT_VERSION, null, 0, false, List.of(frame)), false, 1);
	}

	private void rewind() {
		this.tick = 0;
		this.frameIndex = 0;
		this.lookInitialised = false;
		this.heldInput = Macro.MacroInput.NONE;
		this.heldActions.clear();
		this.pendingScreen.clear();
		this.waited = 0;
		this.lastClickScreen = null;
		this.pendingCall = null;
		this.pendingEquip = null;
		this.equipTask = null;
	}

	/** Stops playback and releases every key playback may have forced down. */
	public void stop() {
		macro = null;
		name = null;
		tick = 0;
		frameIndex = 0;
		heldInput = Macro.MacroInput.NONE;
		heldActions.clear();
		pendingScreen.clear();
		lastClickScreen = null;
		pendingCall = null;
		pendingEquip = null;
		equipTask = null;
		callers.clear();

		Minecraft client = Minecraft.getInstance();

		if (client.options != null) {
			releaseAll(client.options);
		}
	}

	public void tick(Minecraft client) {
		if (macro == null) {
			return;
		}

		LocalPlayer player = client.player;

		if (player == null || client.getConnection() == null) {
			stop();
			return;
		}

		// The macro's clock stands still while an item is being fetched.
		if (equipTask != null) {
			equipTask.tick(client, player);

			if (equipTask.error() != null) {
				fail(player, equipTask.error());
			} else if (equipTask.isDone()) {
				equipTask = null;
			}

			return;
		}

		List<Macro.Frame> frames = macro.frames();

		while (pendingCall == null && pendingEquip == null && frameIndex < frames.size() && frames.get(frameIndex).tick() <= tick) {
			apply(client, player, frames.get(frameIndex));
			frameIndex++;
		}

		sendScreenInput(client);

		// Hold the macro's clock until the menu shows up, so the input is not lost.
		if (!pendingScreen.isEmpty()) {
			releaseAll(client.options);

			if (++waited > SCREEN_TIMEOUT_TICKS) {
				fail(player, "the menu it expected never opened.");
			}

			return;
		}

		waited = 0;
		assertHeldState(client.options);
		tick++;

		if (pendingEquip != null) {
			releaseAll(client.options);
			equipTask = new EquipTask(pendingEquip);
			pendingEquip = null;
		} else if (pendingCall != null) {
			enter(client, player, pendingCall);
		} else if (frameIndex >= frames.size() && tick > macro.lengthTicks()) {
			finishRun(client);
		}
	}

	private void enter(Minecraft client, LocalPlayer player, Macro.Call call) {
		pendingCall = null;

		if (isUsing(call.name())) {
			fail(player, "'" + call.name() + "' ends up calling itself.");
			return;
		}

		if (!MacroStorage.exists(call.name())) {
			fail(player, "there is no macro named '" + call.name() + "'.");
			return;
		}

		Macro called;

		try {
			called = MacroStorage.load(call.name());
		} catch (IOException e) {
			fail(player, "could not load '" + call.name() + "': " + e.getMessage());
			return;
		}

		callers.push(new Caller(macro, name, tick, frameIndex, runsLeft));
		releaseAll(client.options);
		macro = called;
		name = call.name();
		runsLeft = call.times();
		rewind();
	}

	/** Repeats the current macro, returns to its caller, or ends playback. */
	private void finishRun(Minecraft client) {
		if (--runsLeft > 0) {
			releaseAll(client.options);
			rewind();
		} else if (!callers.isEmpty()) {
			releaseAll(client.options);
			Caller caller = callers.pop();
			macro = caller.macro();
			name = caller.name();
			runsLeft = caller.runsLeft();
			rewind();
			tick = caller.tick();
			frameIndex = caller.frameIndex();
		} else {
			stop();
		}
	}

	private void fail(LocalPlayer player, String reason) {
		player.sendSystemMessage(Component.literal("Stopped '" + currentName() + "': " + reason)
				.withStyle(ChatFormatting.RED));
		stop();
	}

	private void apply(Minecraft client, LocalPlayer player, Macro.Frame frame) {
		Options options = client.options;

		if (frame.keys() != null) {
			heldInput = frame.keys();
		}

		if (frame.pressed() != null) {
			for (String keyName : frame.pressed()) {
				heldActions.add(keyName);
				KeyMapping mapping = TrackedKeys.byName(options, keyName);

				// Vanilla starts an action on consumeClick() and continues it while isDown(), so a press
				// needs the click counter bumped as well as the held state, which assertHeldState() sets.
				if (mapping != null && !mapping.isUnbound()) {
					InputConstants.Key bound = KeyMappingHelper.getBoundKeyOf(mapping);

					if (bound != null) {
						KeyMapping.click(bound);
					}
				}
			}
		}

		if (frame.released() != null) {
			heldActions.removeAll(frame.released());
		}

		if (applyLook && frame.yaw() != null && frame.pitch() != null) {
			float yaw = frame.yaw();
			float pitch = frame.pitch();

			player.setYRot(yaw);
			player.setXRot(pitch);
			player.setYHeadRot(yaw);

			if (!lookInitialised) {
				// Avoid a one-frame interpolation smear from wherever the player was looking.
				player.yRotO = yaw;
				player.xRotO = pitch;
				player.yHeadRotO = yaw;
				lookInitialised = true;
			}
		}

		pendingCall = frame.call();
		pendingEquip = frame.equip();

		if (frame.screen() != null) {
			pendingScreen.addAll(frame.screen());
		}

		if (frame.messages() != null) {
			ClientPacketListener connection = client.getConnection();

			for (Macro.Message message : frame.messages()) {
				if (connection == null || message.text() == null || message.text().isEmpty()) {
					continue;
				}

				if (message.kind() == Macro.Message.Kind.COMMAND) {
					connection.sendCommand(message.text());
				} else {
					connection.sendChat(message.text());
				}
			}
		}
	}

	/** Delivers queued menu input, stopping at the first event whose menu is not open yet. */
	private void sendScreenInput(Minecraft client) {
		while (!pendingScreen.isEmpty()) {
			Macro.ScreenEvent event = pendingScreen.peek();
			Screen screen = client.gui.screen();

			if (screen != null && screen.getClass().getName().equals(event.screen())) {
				send(screen, pendingScreen.poll());
			} else if (event.type() == Macro.ScreenEvent.Type.RELEASE
					|| event.type() == Macro.ScreenEvent.Type.KEY_RELEASE) {
				// A release for a menu that has already closed has nothing left to do.
				pendingScreen.poll();
			} else {
				return;
			}
		}
	}

	private void send(Screen screen, Macro.ScreenEvent event) {
		double x = event.x() + screen.width / 2.0;
		double y = event.y() + screen.height / 2.0;
		MouseButtonEvent mouse = new MouseButtonEvent(x, y, new MouseButtonInfo(event.button(), event.modifiers()));
		KeyEvent key = new KeyEvent(event.key(), event.keycode(), event.modifiers());

		switch (event.type()) {
			case KEY_PRESS -> screen.keyPressed(key);
			case KEY_RELEASE -> screen.keyReleased(key);
			case CHAR -> screen.charTyped(new CharacterEvent(event.codepoint()));
			case CLICK -> {
				boolean doubleClick = screen == lastClickScreen && event.button() == lastClickButton
						&& tick - lastClickTick <= DOUBLE_CLICK_TICKS;
				lastClickScreen = screen;
				lastClickButton = event.button();
				lastClickTick = tick;
				screen.mouseClicked(mouse, doubleClick);
			}
			case RELEASE -> screen.mouseReleased(mouse);
			case DRAG -> screen.mouseDragged(mouse, event.deltaX(), event.deltaY());
			case SCROLL -> screen.mouseScrolled(x, y, event.deltaX(), event.deltaY());
		}
	}

	/** Writes the macro's current key state over whatever the game (or the player) last set. */
	private void assertHeldState(Options options) {
		options.keyUp.setDown(heldInput.forward());
		options.keyDown.setDown(heldInput.backward());
		options.keyLeft.setDown(heldInput.left());
		options.keyRight.setDown(heldInput.right());
		options.keyJump.setDown(heldInput.jump());
		options.keyShift.setDown(heldInput.shift());
		options.keySprint.setDown(heldInput.sprint());

		for (KeyMapping mapping : TrackedKeys.actionKeys(options)) {
			mapping.setDown(heldActions.contains(mapping.getName()));
		}
	}

	private static void releaseAll(Options options) {
		for (KeyMapping mapping : TrackedKeys.movementKeys(options)) {
			mapping.setDown(false);
		}

		for (KeyMapping mapping : TrackedKeys.actionKeys(options)) {
			mapping.setDown(false);
		}
	}
}
