package net.travelboy.minestructor.compat;

/** Minecraft 26.x's mouse-button event, built from 1.21.1's (x, y, button) arguments. */
public record MouseButtonEvent(double x, double y, int button) {
}
