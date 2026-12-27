package com.killpredictor;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** One monster on screen. */
final class Model
{
	final int npcId, maxHp;
	int hp, stray, strayTick = -1, lastTick = -1, drift, seen, seenOk;
	int thrallTick = -1, thrallAmt;    // regen2: splats labelled my thrall's this tick (an XP this tick may take them back)
	int reflTick = -1, reflAmt;        // (item 6): the same for splats labelled recoil / Vengeance
	boolean unreliable, doubt;     // doubt: a hit was matched after a smaller splat; wait until nothing is in flight
	final ArrayDeque<Pending> pend = new ArrayDeque<>();
	Pending last;
	// showing = DEAD is shown now; markLast = my newest hit when it came on; markDone =
	// from which tick on that hit counts as landed (or given up on); earlyDone = KPDBG EARLY already written
	int idx = -1, markDone = -1, lastRatio = -2, lastScale = -2;
	boolean showing, earlyDone, deadSeen;
	// showing = own || added. own: 1.0.1's rules say DEAD, markLast to markRule belong to them alone. added: only a new rule does, judged by addLast / addDone
	boolean own, added, addStory, byCut, addCut; int addDone = -1; Pending addLast;
	boolean turned; long ownFor = Long.MIN_VALUE; boolean own2;      // (Brain.ownWord, asked last)
	boolean foreign;               // one of my hits on it is one that 1.0.1 would not have read
	final List<int[]> paid = new ArrayList<>();        // {tick, HP regained by then at least}: the game pays no more than the HP it had
	final List<int[]> back = new ArrayList<>();        // {tick, fewest, most} HP regained by then, from the bar at each splat
	long livesFor = -1; boolean lives;                 // likelyLives' last answer
	long unsureFor = -1; boolean unsure;               // clockDoubt's last answer and what it was asked for
	boolean noisy;                 // a splat of mine was not one of my hits (thrall, recoil): pairing may be off
	int strays;                    // how many such splats so far (a hit in flight while one came is not clean)
	boolean earlyNoisy, earlyTrust; // the EARLY was judged on a noisy monster (may be withdrawn); it took trust away
	int lastQueued = -1, earlyBonus; // tick of my newest hit queued on it; the trusted bonus an EARLY took away
	// the level that made the mark (Brain.SAFEST/BALANCED/FAST); what an EARLY changed, to undo on a withdrawal
	int markBy;
	int markRule;
	int anySplat = Integer.MIN_VALUE;  // regen2: the last tick any splat (also 0 or a heal) landed on it (HealClock.bar)                  // which Balanced clock made it (Brain.LOOSE_OWN / LOOSE_CARRY / LOOSE_PRIOR)
	int[] earlyChecks; Brain.Recovery earlyRec; boolean earlyRecSet; int earlyOk = -1, earlyOkCarry = -1;
	Pending markLast;
	boolean soon; int lands;           // LANDING (Brain.near): DEAD by the true landing ticks alone; when the hits it rested on as it came on were due
	final ArrayDeque<Pending> wait = new ArrayDeque<>();   // killing blows waiting for the end of the tick
	final ArrayDeque<Pending> held = new ArrayDeque<>();   // contradictions waiting for the end of their window
	final ArrayDeque<Pending> limbo = new ArrayDeque<>();  // hits taken out of the queue, judged at their timeout
	// HP the plugin can trust. raw: the real NPC id (HpInfo is kept per raw id). base: the HP it
	// started from (fresh: max HP and nothing seen before; else the top of what its bar allowed). hp0() = the HP if
	// it never regained any. t0: the tick of its first damage (regen can only start then), born: when first seen.
	int raw, base, dmgSum, healSum, t0 = -1, born;
	boolean fresh, synced, healed;
	// the upper bound of its real HP: at tick aTick at most aU (damage and heals since then taken off / added), plus
	// every regen that may come after (aIncl: one may come in aTick itself). nextReg: no regen before this tick
	// (the bar showed the last one); rSeen: regens the bar has shown; pinTick: the last tick the bar pinned the HP
	int aTick, aU, aDmg, aHeal, nextReg = Integer.MIN_VALUE, rSeen, pinTick = -1;
	boolean aIncl = true;
	int exempt, lastSplat = -1;    // +1 bar corrections excused as regen (not drift); the tick of its last splat
	int firstDmg;                  // the damage in the tick of its first damage (learnKill)
	// CLOCK STORIES: what the bar showed after each splat: {ticks since the first damage, heals}: at least so many by then (only what is more than before), at most so many (only what is fewer than later)
	final List<int[]> low = new ArrayList<>(), high = new ArrayList<>();
	float[] world;                 // WORLD CLOCK: what the others of its name say about its clock, as of `worldAt`
	int worldAt = -1;
	boolean odd;                   // a bar did not fit the damage
	final boolean[] clockSays = new boolean[2];                              // the last answers of clockSafe, by the windows and by the landing ticks
	final long[] clockAsked = {Long.MIN_VALUE, Long.MIN_VALUE};              // and to which question
	ClockFight sf;                // the healing clock what the candidate clocks see; never read by the strict rule
	// (fixes, item 1): the last positive bar seen (freshness: a splat this tick or a change from it) and
	// whether this tick's bar was fresh (HealClock.bar reads it)
	int lastPos = -1, lastPosScale = -1;
	boolean barFresh;
	boolean zeroBar;               // (item 8): an empty bar while not dying (no marks while it lasts)
	int dmgTick = Integer.MIN_VALUE, dmgTickStart;   // (item 2): dmgSum before this tick's splats
	boolean forgotten;             // (item 10): a reset came during this fight: it is no evidence any more

	Model(int npcId, int maxHp, int startHp) { this.npcId = npcId; this.maxHp = maxHp; this.hp = startHp; this.base = startHp; this.aU = startHp; }

	/** Its HP if it never regained any: what it started from, minus every damage splat, plus every heal splat. */
	int hp0() { return base - dmgSum + healSum; }

	int predicted()
	{
		int p = hp;
		for (Pending x : pend) p -= x.left;
		return p;
	}

	boolean doubtful()
	{
		if (!limbo.isEmpty()) return true;
		// regen2: a splat labelled my thrall's while this hit was next in line: had the label been wrong (it was this
		// hit's own, smaller than read) the old path held marks back (sawSmaller); so does this until its own splat
		for (Pending x : pend) if (x.sawSmaller || x.thrallTaken > 0 && x.got == 0) return true;
		return false;
	}
}
