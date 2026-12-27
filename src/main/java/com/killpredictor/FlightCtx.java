package com.killpredictor;

/**
 * HealClock mode how a hit was attacked when its XP came (weapon, attack style varp, animation, tiles from
 * me to the monster's south-west tile at the end of that tick, -1 = unknown). Only HealClock reads it.
 */
final class FlightCtx
{
	final int weapon, style, anim, dist;
	boolean swapped;                // my equipment changed in that tick or the one before
	int proj = -1, projLand = -1;   // my projectile at the target fired that tick (id), ticks from the XP to its end
	FlightCtx(int weapon, int style, int anim, int dist) { this.weapon = weapon; this.style = style; this.anim = anim; this.dist = dist; }
	FlightCtx proj(int id, int land) { proj = id; projLand = land; return this; }
	String key() { return weapon + ":" + style + ":" + anim + ":" + dist; }
}
