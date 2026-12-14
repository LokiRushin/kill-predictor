package com.killpredictor;

/**
 * what kills and health bars taught about one NPC id's HP (kept per raw id, not per look-alike kind:
 * the wiki lists 9183 and 9188 may differ). Prifddinas guards regain 1 HP every 20-23 ticks with a phase of their
 * own (both real logs: 13 of 14 short fights took max HP + 1, a 145-tick fight + 7); a 170 HP monster took exactly
 * its max HP in 3 kills of up to 55 ticks. quiet: wounded ticks of clean kills that ended with no HP regained;
 * high: kills (or bar readings) that showed more HP than the model; heals: heal splats seen; p1 >= p2: the two
 * highest proven lower bounds on the regen period (p2 is used: one odd kill can't raise it); broken: a bar showed
 * more HP than the bound allowed (the bound was wrong: never marked again until forgotten).
 */
final class HpInfo
{
	int quiet, quietKills, high, heals, p1, p2;
	boolean broken;
	// (fixes, item 5, Fable's product rule): sum over regen-free kills of -ln(1 - n / 100) (n = the kill's
	// wounded ticks): a monster regaining 1 HP every 100 ticks (or faster) shows none in all of them with chance at most
	// e^-quietS. Every kill counts (no 5-tick minimum); a regen-free kill of 100+ ticks rules such a clock out at once.
	double quietS;
}
