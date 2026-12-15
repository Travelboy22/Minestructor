/**
 * Minestructor: a client-only builder and survival bot that bridges Baritone (pathfinding, mining,
 * schematic building) and Forgematica/Litematica (schematic placements).
 *
 * <h2>Where to start reading</h2>
 * <ul>
 *   <li>{@link net.travelboy.minestructor.bot.MinestructorClient}: entry point and the per-tick loop.</li>
 *   <li>{@link net.travelboy.minestructor.bot.BuildController}: the construction brain.</li>
 *   <li>{@link net.travelboy.minestructor.bot.SurvivalController}: the survival job runner.</li>
 *   <li>{@link net.travelboy.minestructor.bot.Guardian}: defence, and the "epoch" interruption pattern.</li>
 *   <li>{@link net.travelboy.minestructor.bot.WorldStore}: per-world data folders.</li>
 * </ul>
 * The full architecture, data formats, API surface and porting guide are in
 * {@code docs/ARCHITECTURE.md} at the workspace root. Every class has a detailed class comment
 * (what / how / why / porting notes); keep them up to date when changing behaviour.
 */
package net.travelboy.minestructor.bot;
