package net.travelboy.minestructor.compat;

/** Minecraft 26.x's key event, built from 1.21.1's (keyCode, scanCode, modifiers) arguments. */
public record KeyEvent(int key, int scancode, int modifiers) {
}
