package com.killpredictor;

final class Pending
{
	final int amount, delta, seq, tick; int mod;       // mod: the bonus this hit was decoded under (review
	final boolean exact, multi;
	boolean learnable, sawSmaller, proof;              // proof: this match was impossible one bonus step higher
	int left, got, counted, strayTaken, bestSmaller;   // counted: 0 not yet, 1 as a match, 2 as a mismatch
	int thrallTaken;                                   // regen2: biggest splat labelled my thrall's while it was due
	boolean narrowed;                                  // read to one damage only by the second reading
	int waitTick = -1;                                 // its killing splat came this tick, verdict at the tick's end
	// strays = the monster's stray count when this hit was queued; gotTick = the tick its first splat came (multi);
	// dirty = another splat of mine was mixed into this hit (a multi-hit's splats over more than one tick)
	int strays, gotTick = -1, hi;                      // hi: the highest damage its drop allowed (amount = the lowest)
	boolean dirty, voided;                             // voided: its kind lost trust while it flew: no verdict any more
	boolean cleanAtVerdict = true;                     // clean() when its verdict came (proofs need it)
	int holdUntil = -1; String holdWhy;               // a clean contradiction waits for the end of its window
	int[] alt = new int[0];                            // damages the same drop allowed at a higher bonus (null: unknown)
	int[] altDown = new int[0];                        // ... and one step lower
	StyleXp.Input sec; boolean ran, over, turned;              // its combat XP; judged by proof() before; names more than the monster could have left; I had only just turned to it
	FlightCtx fc; boolean flown;                       // the healing clock only how it was attacked, flight timed
	long way = -1;                                     // weapon, shot, distance and flight of it
	int land, raw = -1;                                // the tick it lands (LANDING), and the type it was for, if that tick is known

	Pending(int amount, int delta, int seq, boolean exact, boolean multi, int tick)
	{
		this.amount = amount; this.left = amount; this.delta = delta; this.seq = seq; this.exact = exact;
		this.multi = multi; this.tick = tick; this.learnable = !multi;
		this.land = tick + Brain.PENDING_TICKS;
	}
}
