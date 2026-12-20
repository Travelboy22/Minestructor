package net.travelboy.minestructor.bot;

import java.util.function.Consumer;
import java.util.function.Predicate;

import net.minecraft.client.gui.components.EditBox;

/**
 * Minecraft 26.2 took {@code EditBox.setFilter} away. This puts it back for the few boxes that need it: typing that
 * would make the text invalid is undone (the box goes back to its last valid text), and only valid text reaches
 * {@code then}.
 */
final class TextFilter {
	private TextFilter() {
	}

	static void apply(EditBox box, Predicate<String> ok, Consumer<String> then) {
		String[] last = { box.getValue() };
		boolean[] busy = { false };
		box.setResponder(s -> {
			if (busy[0])
				return;
			if (!ok.test(s)) {
				busy[0] = true;
				box.setValue(last[0]);
				busy[0] = false;
				return;
			}
			last[0] = s;
			then.accept(s);
		});
	}
}
