package com.killpredictor;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * SAFEST DECISION CORE. Pure logic, no client: the plugin (and the
 * model checker, the simulator) feed it plain values. One instance per plugin.
 *
 * For every NPC life (bound to the actor object, so a world view or a twin index never mixes two NPCs) it keeps the set
 * of FEASIBLE WORLDS: every joint state of the hidden truth that is consistent with everything observed. A world is
 *   - the NPC's HP now (an interval: the dynamics are monotone, so worlds that differ only in HP are merged by their hull),
 *     or dead;
 *   - for each of my decided attacks on it: its XP'd damage (one value of the joint Hitpoints-tenths chain) and whether it
 *     has landed (an own splat assigned to it, or unseen: "missing"); a splat of mine may also be unrelated (thrall,
 *     recoil): never a FIFO commitment;
 *   - whether this tick's regen was used, and the ticks since the last regen (only with a certified hard period bound;
 *     without one, 1 HP may come back every tick);
 *   - the HP at the last two ticks' observation points (after each splat, at each tick start) with the most / least it
 *     can have changed since, so a lagging health bar or HUD constrains the right moment.
 * The player's Hitpoints XP tenths residue is global: a Chain of recent drops is solved exactly (forward / backward over
 * the 10 residues), each drop's damage options also cut by the attack's own combat XP (4 XP per damage over the melee /
 * ranged skills, a known powered staff's Magic rate). What the lives rule out flows back into the chain and out again.
 *
 * DEAD (Safest) iff the life is supported (not abstaining) and in EVERY alive feasible world the attacks already decided
 * kill it before any possible regen (or heal, on a kind that may heal) can save it: an exact adversary search over the
 * remaining landing windows. Empty support, unsupported mechanics, a chain contradiction = abstain (with a reason).
 * Too many worlds = the life collapses to its top element (HP anywhere in 1..max, its attacks forgotten): sound, no mark
 * until new attacks are decided. No statistics anywhere.
 *
 * Premises (inputs, never learned here): an attack lands within PENDING_TICKS of its XP; the reported max HP is the true
 * max (a boss HUD with another max = abstain); the XP bonus Facts.mod gives is the true one; a full health bar seen when a
 * life is first met means full HP (health updates come with damage); kinds Facts.healer does not flag never heal (the
 * first heal of a kind is unforeseeable: the caller flags it from then on); combat XP in the attack's skills that tick
 * comes only from that attack (a set-up cannon voids Ranged readings).
 */
final class SafeCore
{
	static final int PENDING_TICKS = 8, MAX_ATK = 6, CAP = 400, CHAIN_MAX = 8, MAX_D = 250, MAX_OPTS = 31, INF = 1 << 24;
	static final int ATT = 0, STR = 1, DEF = 2, RNG = 3, MAG = 4;
	// Facts.period: certified never regenerates (release review #2). Not MAX_VALUE: a huge finite period (one regen at
	// an unknown phase) must stay finite (Astra's fuzzer,; no production fact returns it
	static final int NEVER = Integer.MIN_VALUE;

	/** What the caller certifies per actor (provenance outside this class). */
	interface Facts
	{
		/** The XP bonus in thousandths Safest may assume for this actor's kind; <= 0: none (no attack is read). */
		int mod(Object actor);
		/** Every XP bonus the core must allow for this actor's kind (release review, Safest keeps all plausible
		 *  bonuses unless one is verified stable); empty = none (no attack is read). Default: the one mod(). */
		default int[] mods(Object actor) { int m = mod(actor); return m <= 0 ? new int[0] : new int[]{m}; }
		/** This kind may regain HP other than by regen (a heal seen on its id, a scripted healer, or no certificate). */
		boolean healer(Object actor);
		/** A certified lower bound on its regen period in ticks; <= 1 (any negative too): none (1 HP may come back every
		 *  tick); NEVER: an explicit never-certificate (release review #2: no "unknown" value can mean never). */
		int period(Object actor);
	}

	final Facts facts;
	// MC controls only (deliberately unsound variants; must fail): FIFO pairing, no regen, the first bar taken as exact
	boolean mutFifo, mutNoRegen, mutStartBar;
	boolean missing = true;        // an own splat may never show (its attack lands unseen)

	SafeCore(Facts facts) { this.facts = facts; }

	// =================================================================================================================
	// state
	// =================================================================================================================
	static final class Atk
	{
		int dec, late, slot = -1;      // decided at, latest landing; slot in its life's worlds (-1: forgotten)
		int[] opts0;                   // damage options when decided (index = the world's key bits)
		boolean[] ok;                  // ... still allowed (per index)
		Life life;
		Drop drop;                     // its drop while in the chain
		int seq;                       // creation order (canonical hash / adapters)
	}

	static final class W
	{
		boolean dead, ru;              // ru: this tick's regen used
		int lo, hi, landed, since;
		final int[] x = new int[MAX_ATK];
		int[] pl, ph, pu, pd;          // observation points: HP interval then, most / least change since

		W copy()
		{
			W w = new W();
			w.dead = dead; w.ru = ru; w.lo = lo; w.hi = hi; w.landed = landed; w.since = since;
			System.arraycopy(x, 0, w.x, 0, MAX_ATK);
			w.pl = pl.clone(); w.ph = ph.clone(); w.pu = pu.clone(); w.pd = pd.clone();
			return w;
		}
	}

	static final class Life
	{
		final Object actor; final int id, max;
		String broken;                 // abstain for the rest of this life (reason)
		boolean ended, healed, mark, said;                 // said: it was marked DEAD once
		String why = "new";            // the last decision's reason
		final Atk[] atk = new Atk[MAX_ATK];
		int nAtk;
		int forced = Integer.MIN_VALUE;   // final check #1: the last tick an attack of mine was forced to land
		List<W> ws = new ArrayList<>();
		int npos; int[] posTick = new int[0];
		int lastRatio = -1, lastScale = -1, splatTick = Integer.MIN_VALUE / 2, prevSplatTick = Integer.MIN_VALUE / 2;
		final List<int[]> tickSplats = new ArrayList<>();   // {type, amount, mine}
		int barRatio = -1, barScale = -1; boolean dying, barSeen;
		int collapses, born, missUntil = Integer.MIN_VALUE;
		int lastP;                     // the period the worlds were built with (review #2: a shorter one breaks the life)
		int lastHeal = -1;             // healer fact last tick (-1 none yet; 0 -> 1 breaks the life)
		int unreadUntil = Integer.MIN_VALUE;   // an unread attack of mine may still land (unread())   // veto (Balanced / Fast): its own attacks all read since
		Life(Object actor, int id, int max) { this.actor = actor; this.id = id; this.max = max; }
	}

	final IdentityHashMap<Object, Life> lives = new IdentityHashMap<>();
	int now = Integer.MIN_VALUE / 2, seq;
	boolean started;                     // a commit has run (release review #3)
	int missUntil = Integer.MIN_VALUE;   // a drop not read (any target) may land until then: no veto anywhere
	Object tgt1, tgt2;               // the player's target at the end of the last two ticks
	boolean hist1, hist2;            // ... known
	// counters (reports only)
	long nCollapse, nOverflowChain, nBrokenChain, nDrops, nAttacks;
	final Map<String, Integer> rejectWhy = new java.util.TreeMap<>();

	// this tick's input
	int hpDrops, hpDelta; Object hpTarget; boolean hpTargetMixed;
	final int[] skill = new int[5];
	boolean ctxSpec, ctxArea, ctxAoe, ctxMultiHit, ctxXpWorld, ctxMaxed, ctxDisabled, ctxCannon;
	int magNum, magDen;              // a known powered staff's Magic tenths per damage (num / den); 0: unknown
	int hudId = -1, hudHp = -1, hudMax = -1; boolean hudChanged;

	// =================================================================================================================
	// input (the caller's handlers; no order dependence inside a tick: everything is committed at commit())
	// =================================================================================================================

	/** An NPC came into view (or is first met): its life starts. ratio/scale: its health bar now (-1: none). */
	/** review #4 the largest max HP the core reasons about (far below INF: no overflow in its sums). */
	static final int MAX_HP = 1_000_000;

	void spawn(Object actor, int id, int max, int ratio, int scale) { lifeEdge(actor); spawn0(actor, id, max, ratio, scale); }

	private void spawn0(Object actor, int id, int max, int ratio, int scale)
	{
		Life old = lives.remove(actor);
		if (old != null) end(old, "respawn");
		if (max <= 0 || max > MAX_HP) return;
		Life L = new Life(actor, id, max);
		L.born = now;
		if (healedEarly.remove(actor) || overflowHeal) L.healed = true;
		W w = new W();
		w.lo = 1; w.hi = max; w.since = INF;
		int[] b = Hits.barBounds(max, ratio, scale);
		if (ratio == 0 && scale > 0) L.broken = "zerobar";         // review #8: an empty bar at first sight is a phase too
		if (b != null && b[1] > 0)
		{
			// release review #8 a bar at first sight carries no time: hidden damage (or regen) may be older or
			// newer than it, so the life starts at 1..max either way (the bar is kept only to tell a later update)
			if (mutStartBar) { w.lo = Math.max(1, b[0]); w.hi = b[1]; }
			L.lastRatio = ratio; L.lastScale = scale;
		}
		w.pl = new int[0]; w.ph = new int[0]; w.pu = new int[0]; w.pd = new int[0];
		L.ws.add(w);
		lives.put(actor, L);
	}

	/** First sight of an NPC already in view (the core started mid-session): as spawn, if it has no life yet. */
	void see(Object actor, int id, int max, int ratio, int scale)
	{
		Life L = lives.get(actor);
		// final check #5 a life registered after XP was staged at this actor (first sight this tick): that
		// drop and the target history are not this life's (unread, no inherited damage)
		if (L == null) { lifeEdge(actor); spawn0(actor, id, max, ratio, scale); return; }
		// review #6 a changed max (or id) for the same life: its premise is gone, abstain
		if ((L.max != max || L.id != id) && L.broken == null) L.broken = "maxchange";
	}

	void despawn(Object actor) { healedEarly.remove(actor); lifeEdge(actor); Life L = lives.remove(actor); if (L != null) end(L, "gone"); }

	/**
	 * review #5 a life edge (spawn, despawn) of this actor object: XP staged at it and its target history
	 * belong to the old life, never to a new one on the same object: the staged drop is unread, the history unknown.
	 */
	private void lifeEdge(Object actor)
	{
		if (hpTarget == actor && hpDrops > 0) hpTargetMixed = true;
		if (tgt1 == actor) { tgt1 = null; hist1 = false; }
		if (tgt2 == actor) { tgt2 = null; hist2 = false; }
	}

	long nGap;                           // commits that were not one tick after the last (review #3)

	/** A form change: its HP rules may differ: abstain for the rest of this life. */
	void changed(Object actor) { Life L = lives.get(actor); if (L != null) L.broken = "changed"; }

	/** Release review a premise behind this life was withdrawn (trust, bonus): it abstains for good and the
	 *  residue history (read under that premise) starts over. actor null: every life. */
	void withdraw(Object actor)
	{
		for (Life L : lives.values()) if ((actor == null || L.actor == actor) && !L.ended) { L.broken = "withdrawn"; L.mark = false; }
		chainReset();
	}

	/** A loading screen, hop or login: every life and the XP chain start over. */
	void loading()
	{
		for (Life L : lives.values()) end(L, "loading");
		lives.clear();
		healedEarly.clear(); overflowHeal = false;
		chainReset();
		tgt1 = tgt2 = null; hist1 = hist2 = false; flipUntil = Integer.MIN_VALUE;
		hpDrops = 0; hpDelta = 0; hpTarget = null; hpTargetMixed = false; Arrays.fill(skill, 0);   // review #5: all staging
		hudChanged = false; hudId = -1;
		// release review #5: the context flags too (the caller normally sets them each tick; a load must not keep them)
		ctxSpec = ctxArea = ctxAoe = ctxMultiHit = ctxXpWorld = ctxMaxed = ctxDisabled = ctxCannon = false; ctxSingle = false;
	}

	/** NPCs healed while they had no life yet (their life starts as a healer's: no regen certificate). */
	final java.util.Set<Object> healedEarly = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
	boolean overflowHeal;                // the set overflowed: every new life starts as a healer's until a loading screen

	void splat(Object actor, int type, int amount, boolean mine)
	{
		Life L = lives.get(actor);
		if (L == null)
		{
			if (type == 6 && actor != null) { if (healedEarly.size() < 4096) healedEarly.add(actor); else overflowHeal = true; }
			return;
		}
		L.tickSplats.add(new int[]{type, amount, mine ? 1 : 0});
	}

	/** A Hitpoints XP drop; target = the player's target at that moment (null: none). */
	void hpXp(int delta, Object target)
	{
		if (delta <= 0) return;
		if (hpDrops > 0 && target != hpTarget || delta > XP_MAX) hpTargetMixed = true;   // release #4: no wrap, out of range = unread
		hpDrops++; hpDelta = (int) Math.min(XP_MAX, (long) hpDelta + delta); hpTarget = target;
	}

	/** Another combat skill's XP this tick (ATT, STR, DEF, RNG, MAG). */
	void skillXp(int s, int delta) { if (delta > 0 && s >= 0 && s < skill.length) skill[s] = (int) Math.min(XP_MAX, (long) skill[s] + delta); }
	static final int XP_MAX = 1_000_000;         // release #4: one tick's XP above this is not a hit the core reads

	/** This tick's attack context (the caller's silence rules' inputs). */
	void context(boolean spec, boolean area, boolean aoe, boolean multiHit, boolean xpWorld, boolean maxed, boolean disabled, boolean cannon,
		int magicNum, int magicDen)
	{
		ctxSpec = spec; ctxArea = area; ctxAoe = aoe; ctxMultiHit = multiHit; ctxXpWorld = xpWorld; ctxMaxed = maxed; ctxDisabled = disabled;
		ctxCannon = cannon; magNum = magicNum; magDen = magicDen;
	}

	/** The health bar (and the death flag) of a tracked actor at the end of the tick. */
	void bar(Object actor, int ratio, int scale, boolean dying)
	{
		Life L = lives.get(actor);
		if (L == null) return;
		L.barRatio = ratio; L.barScale = scale; L.dying = dying; L.barSeen = true;
	}

	/** The boss HP HUD (NPC id, exact HP, max) at the end of the tick; changed = it differs from last tick's. */
	void hud(int id, int hp, int max, boolean changed) { hudId = id; hudHp = hp; hudMax = max; hudChanged = changed; }

	/** review #5 my interacting target changed since the last commit (B -> A -> B leaves no trace at tick ends). */
	int flipUntil = Integer.MIN_VALUE;
	void targetChanged() { flipUntil = now + 2; }

	/** review #6 NPCs with the HUD's id seen over its sample window (this tick and last, gone ones too). */
	int hudOwners = Integer.MAX_VALUE;
	void hudOwners(int n) { hudOwners = n; }

	/** (review #7): this tick's attack is certified single-component (one hit, one splat); default: not. */
	boolean ctxSingle;
	void single(boolean s) { ctxSingle = s; }

	Iterable<Object> actors() { return new ArrayList<>(lives.keySet()); }

	/** Safest: DEAD on this actor now (decided at the last commit). */
	boolean dead(Object actor) { Life L = lives.get(actor); return L != null && L.mark; }

	String why(Object actor) { Life L = lives.get(actor); return L == null ? "untracked" : L.why; }

	// =================================================================================================================
	// commit: one tick, as a batch
	// =================================================================================================================
	void commit(int tick, Object tgtEnd)
	{
		// review #3 ticks must be consecutive; a gap hides regen, landings and target changes: start over
		// (the staged inputs of this tick are dropped with the rest)
		// release review #3: an explicit first-commit flag (no sentinel a wrapped tick could match)
		if (started && tick != now + 1 || tick > Integer.MAX_VALUE - 1000 || tick < Integer.MIN_VALUE + 1000) { nGap++; loading(); now = tick; started = true; return; }
		now = tick; started = true;
		work = 0;
		// 1. tick start: observation points roll, regen flags reset
		for (Life L : lives.values()) if (!L.ended) begin(L, tick);
		// 2. this tick's Hitpoints XP: an attack of mine, or the hidden tenths move unread
		if (hpDrops > 0) route(tick, tgtEnd);
		// 3. splats in arrival order, then forced landings, bars / HUD, death flags
		for (Life L : lives.values())
		{
			if (L.ended) continue;
			for (int[] s : L.tickSplats) applySplat(L, tick, s[0], s[1], s[2] != 0);
			if (!L.tickSplats.isEmpty()) { L.prevSplatTick = L.splatTick; L.splatTick = tick; }
			L.tickSplats.clear();
			forceLandings(L, tick);
			// the end of the tick is an observation moment too: a bar / HUD may show the HP after an attack that landed
			// unseen (no splat, no point of its own: MC omitF,
			point(L, tick);
		}
		hudApply(tick);
		for (Life L : lives.values())
		{
			if (L.ended || !L.barSeen) continue;
			L.barSeen = false;
			if (L.dying) { end(L, "dying"); continue; }
			barApply(L, tick);
		}
		// 4. lives <-> chain until nothing changes
		feedback();
		// 5. decide
		for (Life L : lives.values()) decide(L, tick);
		// history
		tgt2 = tgt1; hist2 = hist1; tgt1 = tgtEnd; hist1 = true;
		hpDrops = 0; hpDelta = 0; hpTarget = null; hpTargetMixed = false; Arrays.fill(skill, 0);
		hudChanged = false; ctxSingle = false; hudOwners = Integer.MAX_VALUE;
		workMax = Math.max(workMax, work);
	}

	private void end(Life L, String why)
	{
		L.ended = true; L.mark = false; L.why = why;
		for (int j = 0; j < L.nAtk; j++) if (L.atk[j] != null) L.atk[j].slot = -1;
	}

	private void begin(Life L, int tick)
	{
		int P = period(L);
		// review #2: a certificate withdrawn (a shorter period now) cannot restore HP it excluded: abstain for this life
		if (L.lastP > 0 && P < L.lastP && L.broken == null) L.broken = "recert";
		L.lastP = P;
		// ... and a non-healer certificate withdrawn (the kind healed elsewhere): heals before now were not modelled
		boolean h = heals(L);
		if (h && L.lastHeal == 0 && L.broken == null) L.broken = "recert";
		L.lastHeal = h ? 1 : 0;
		// keep the points of the last tick only, add this tick's start
		int keep = 0;
		for (int i = 0; i < L.npos; i++) if (L.posTick[i] >= tick - 1) keep++;
		int drop = L.npos - keep;
		for (W w : L.ws)
		{
			w.ru = false;
			if (P > 1 && w.since < INF) w.since = Math.min(P, w.since + 1);
			if (drop > 0) { w.pl = tail(w.pl, keep); w.ph = tail(w.ph, keep); w.pu = tail(w.pu, keep); w.pd = tail(w.pd, keep); }
		}
		if (drop > 0) { L.posTick = tail(L.posTick, keep); L.npos = keep; }
		mergeAll(L);
		point(L, tick);
		closure(L, tick);
	}

	private static int[] tail(int[] a, int n) { return Arrays.copyOfRange(a, a.length - n, a.length); }

	// review #2 a finite period, however long, still allows a regen at an unknown phase: clamp it below
	// INF (which means "never", only from an explicit never-certificate: period < 0, or the test mutant)
	private int period(Life L)
	{
		if (mutNoRegen) return INF;
		int p = facts.period(L.actor);
		return p == NEVER ? INF : Math.min(INF - 1, Math.max(1, p));   // release #2: negative = every tick
	}

	private boolean heals(Life L) { return L.healed || facts.healer(L.actor); }

	/** Record an observation point: every world's HP now, nothing changed since. */
	private void point(Life L, int tick)
	{
		L.posTick = Arrays.copyOf(L.posTick, L.npos + 1);
		L.posTick[L.npos] = tick;
		L.npos++;
		for (W w : L.ws)
		{
			w.pl = Arrays.copyOf(w.pl, L.npos); w.ph = Arrays.copyOf(w.ph, L.npos);
			w.pu = Arrays.copyOf(w.pu, L.npos); w.pd = Arrays.copyOf(w.pd, L.npos);
			int k = L.npos - 1;
			w.pl[k] = w.dead ? 0 : w.lo; w.ph[k] = w.dead ? 0 : w.hi; w.pu[k] = 0; w.pd[k] = 0;
		}
	}

	// ---- routing: one attack of mine, or not ----
	private void route(int tick, Object tgtEnd)
	{
		nDrops++;
		String why = null;
		Life L = hpTarget == null ? null : lives.get(hpTarget);
		if (hpDrops != 1 || hpTargetMixed) why = "drops";
		else if (hpTarget == null) why = "notarget";
		else if (ctxXpWorld) why = "world";
		else if (ctxMaxed) why = "200m";
		else if (ctxSpec) why = "spec";
		else if (tgtEnd != hpTarget || !hist1 || !hist2 || tgt1 != hpTarget || tgt2 != hpTarget) why = "target";   // A5: every edge known, one target
		else if (tick <= flipUntil) why = "flip";       // review #5: the target changed between the tick ends
		else if (ctxArea || ctxAoe) why = "area";
		else if (ctxMultiHit) why = "multihit";
		else if (!ctxSingle) why = "single";      // review #7 one drop may be two hits with a heal between
		else if (ctxDisabled) why = "disabled";
		else if (L == null || L.ended) why = "nolife";
		int[] mods = L == null ? new int[0] : facts.mods(hpTarget);
		for (int m : mods) if (m <= 0 || m > 10000) mods = new int[0];   // release #4: validated inputs
		int mod = mods.length == 0 ? 0 : mods[0];
		if (why == null && mod <= 0) why = "bonus";
		boolean[] okD = null;
		if (why == null)
		{
			for (int m : mods)                     // the damages any plausible bonus allows (union)
			{
				boolean[] o = style(m, L.max);
				if (o == null) continue;
				if (okD == null) okD = o.clone(); else for (int x = 0; x < o.length; x++) okD[x] |= o[x];
			}
			if (okD == null) why = styleWhy;
		}
		if (why != null)
		{
			rejectWhy.merge(why, 1, Integer::sum);
			missUntil = tick + PENDING_TICKS + 1;
			unread(tick);
			chainReset();                          // the hidden tenths moved by an amount nothing can read
			return;
		}
		if (L.broken != null) { rejectWhy.merge("broken", 1, Integer::sum); missUntil = tick + PENDING_TICKS + 1; unread(tick); chainReset(); return; }
		Atk a = new Atk();
		a.dec = tick; a.late = tick + PENDING_TICKS; a.life = L; a.seq = ++seq;
		Drop d = new Drop();
		d.delta = hpDelta; d.mod = mod; d.mods = mods.clone(); d.okD = okD; d.atk = a;
		if (!chainAdd(d))
		{
			rejectWhy.merge("xp", 1, Integer::sum);
			missUntil = tick + PENDING_TICKS + 1;
			unread(tick);
			return;
		}
		a.opts0 = d.opts.clone();
		if (a.opts0.length > MAX_OPTS) { rejectWhy.merge("opts", 1, Integer::sum); missUntil = tick + PENDING_TICKS + 1; unread(tick); chainReset(); return; }
		a.ok = new boolean[a.opts0.length];
		Arrays.fill(a.ok, true);
		nAttacks++;
		addAttack(L, a);
		// review #1 the new attack may land at once with no splat: close over it now (begin's closure
		// ran before it existed), keeping the pending alternatives; an end point alone certifies only the end
		closure(L, tick);
	}

	String styleWhy;

	/**
	 * (Astra fuzz NEW-world / NEW-switch / NEW-multi): an attack of mine was not read (rejected drop): it may
	 * land on any life, unseen, until its deadline, taking any amount. Every live life's worlds may lose HP down to 1
	 * or die meanwhile (closure). Only the lower bound widens, so no DEAD gets easier; the truth stays inside.
	 */
	private void unread(int tick)
	{
		for (Life L : lives.values()) if (!L.ended) { L.unreadUntil = Math.max(L.unreadUntil, tick + PENDING_TICKS); closure(L, tick); }
	}

	/**
	 * The damages this tick's combat XP allows (index d), or null (styleWhy). Every melee / ranged style gives 40 tenths of
	 * XP per damage (times the bonus) over its skills, each skill floored and carrying hidden tenths of its own: with k
	 * skills moved, S whole XP in all, the true tenths T = 40 d mod / 1000 lie in [10S - 9k, 10S + 11k). Magic only with a
	 * known powered staff rate (a spell's base XP is unknown: a splash and a reward would look like a hit, Astra A5).
	 */
	private boolean[] style(int mod, int max)
	{
		styleWhy = null;
		int S = 0, k = 0;
		for (int s = ATT; s <= RNG; s++) if (skill[s] > 0) { S += skill[s]; k++; }
		boolean mag = skill[MAG] > 0;
		if (mag && (magNum <= 0 || magDen <= 0)) { styleWhy = "magic"; return null; }
		if (ctxCannon && skill[RNG] > 0) { styleWhy = "cannon"; return null; }
		if (skill[RNG] > 0 && (skill[ATT] > 0 || skill[STR] > 0)) { styleWhy = "mixed"; return null; }
		long num; long den;            // T(d) = d * num / den tenths
		if (mag)
		{
			if (skill[ATT] > 0 || skill[STR] > 0 || skill[RNG] > 0) { styleWhy = "mixed"; return null; }
			S += skill[MAG]; k++;
			// a powered staff: Magic num/den per damage (+ Defence 10 when defensive: the caller's rate includes it)
			num = (long) magNum * mod; den = (long) magDen * 1000;
		}
		else
		{
			if (k == 0) { styleWhy = "noattack"; return null; }
			num = 40L * mod; den = 1000;
		}
		boolean[] ok = new boolean[MAX_D + 1];
		boolean any = false;
		for (int d = 1; d <= Math.min(MAX_D, max); d++)
		{
			// 10S - 9k <= d num / den < 10S + 11k
			long t = (long) d * num;
			if (t >= (10L * S - 9L * k) * den && t < (10L * S + 11L * k) * den) { ok[d] = true; any = true; }
		}
		if (!any) { styleWhy = "style"; return null; }
		// the style XP only vetoes (an inconsistent drop is not read); it never narrows the damage. Foreign
		// combat XP in the same tick (a few XP no gate can see; the simulator=small) shifted the window off the true
		// damage and the core read 23 for a 22 (world-proj, 1 early by outcome); the Hitpoints XP chain alone narrows.
		if (mutStyleNarrow) return ok;
		boolean[] all = new boolean[MAX_D + 1];
		for (int d = 1; d <= Math.min(MAX_D, max); d++) all[d] = true;
		return all;
	}

	static boolean mutStyleNarrow;       // test only: the old narrowing (FixCheck shows the early it allowed)

	private void addAttack(Life L, Atk a)
	{
		if (L.nAtk >= MAX_ATK) compact(L, now, true);
		if (L.nAtk >= MAX_ATK) collapse(L);
		int j = L.nAtk++;
		L.atk[j] = a; a.slot = j;
		List<W> out = new ArrayList<>();
		for (W w : L.ws)
			for (int i = 0; i < a.opts0.length; i++)
			{
				if (!a.ok[i]) continue;
				W v = w.copy();
				v.x[j] = a.opts0[i];
				out.add(v);
			}
		work += out.size();
		L.ws = out;
		mergeAll(L);
	}

	// ---- splats ----
	private void applySplat(Life L, int tick, int type, int amount, boolean mine)
	{
		amount = Math.min(amount, L.max + 1);   // review #4: no splat moves more than the whole bar (no overflow)
		boolean heal = type == 6;
		boolean dmg = !heal && Hits.isDamage(type) && amount > 0;
		if (!heal && !dmg) return;              // a 0 / block: no HP change, never one of my XP'd hits (0 XP)
		boolean myType = dmg && mine && Hits.isMyHitType(type);
		List<W> out = new ArrayList<>();
		for (W w : L.ws)
		{
			if (heal)
			{
				if (w.dead) { out.add(w); continue; }
				W v = w.copy();
				v.lo = Math.min(L.max, v.lo + amount); v.hi = Math.min(L.max, v.hi + amount);
				for (int p = 0; p < L.npos; p++) v.pu[p] = sat(v.pu[p] + amount);
				out.add(v);
				continue;
			}
			// unrelated damage (another player, a thrall, recoil; or mine from an attack this core never read)
			boolean pend = false;
			for (int j = 0; j < L.nAtk; j++) if (pending(L, w, j, tick)) pend = true;
			if (!(mutFifo && myType && pend)) damage(L, w, amount, -1, out);
			if (myType)
				for (int j = 0; j < L.nAtk; j++)
				{
					if (!pending(L, w, j, tick)) continue;
					if (mutFifo && j != oldestPending(L, w, tick)) continue;
					int x = w.x[j];
					if (amount >= x) damage(L, w, amount, j, out);           // its roll may top its XP'd damage (capped then)
					else if (!w.dead && w.lo <= amount && amount <= w.hi)     // a capped killing splat: it had exactly that HP
					{
						W v = w.copy();
						kill(v); v.landed |= 1 << j;
						shiftPos(L, v, -amount, -amount);
						out.add(v);
					}
				}
		}
		if (heal) L.healed = true;
		work += out.size();
		L.ws = out;
		mergeAll(L);
		point(L, tick);
		closure(L, tick);
	}

	private int oldestPending(Life L, W w, int tick)
	{
		int best = -1;
		for (int j = 0; j < L.nAtk; j++) if (pending(L, w, j, tick) && (best < 0 || L.atk[j].dec < L.atk[best].dec)) best = j;
		return best;
	}

	private static boolean pending(Life L, W w, int j, int tick)
	{
		Atk a = L.atk[j];
		return a != null && (w.landed >> j & 1) == 0 && a.dec <= tick && tick <= a.late;
	}

	/** w takes a damage splat of amount (assigned to slot j, or j < 0: unrelated). */
	private void damage(Life L, W w, int amount, int j, List<W> out)
	{
		if (w.dead) { W v = w.copy(); if (j >= 0) v.landed |= 1 << j; out.add(v); return; }   // permissive: a splat after death
		if (w.hi < amount) return;                  // a splat never shows more than the HP it took
		int lo = Math.max(w.lo, amount + 1), hi = w.hi;
		if (lo <= hi)
		{
			W v = w.copy();
			v.lo = lo - amount; v.hi = hi - amount;
			if (j >= 0) v.landed |= 1 << j;
			shiftPos(L, v, -amount, -amount);
			out.add(v);
		}
		if (w.lo <= amount)
		{
			W v = w.copy();
			kill(v);
			if (j >= 0) v.landed |= 1 << j;
			shiftPos(L, v, -amount, -amount);
			out.add(v);
		}
	}

	private static void kill(W v) { v.dead = true; v.lo = 0; v.hi = 0; }

	private static void shiftPos(Life L, W v, int up, int dn)
	{
		for (int p = 0; p < L.npos; p++) { v.pu[p] = sat(v.pu[p] + up); v.pd[p] = sat(v.pd[p] + dn); }
	}

	private static int sat(int v) { return Math.max(-INF, Math.min(INF, v)); }

	/**
	 * Everything that may happen at an observation point without being seen: the tick's one regen (if its clock allows),
	 * an attack of mine landing unseen (missing splat), an invisible heal on a kind that may heal.
	 */
	private void closure(Life L, int tick)
	{
		keyP = period(L); keyL = L;
		try { closeOver(L, tick); } finally { keyL = null; }
	}

	/** The life whose worlds are being merged and its regen period: nothing in closeOver() or mergeWorlds() can change it, and key() asks for it once per world. */
	private Life keyL; private int keyP;

	private void closeOver(Life L, int tick)
	{
		int P = period(L);
		boolean healOk = heals(L);
		Map<Long, W> map = new HashMap<>();
		ArrayDeque<W> work = new ArrayDeque<>();
		for (W w : L.ws) addMerge(L, map, w, work);
		int guard = 0;
		while (!work.isEmpty())
		{
			W w = work.poll();
			if (map.get(key(L, w)) != w) continue;   // replaced by a hull; that one is queued
			if (++guard > 20000 || this.work > WORK_MAX) { collapse(L); nBudget++; return; }   // budget: this life abstains (top element)
			if (w.dead) continue;
			// regen
			if (!w.ru && P < INF && (P <= 1 || w.since >= P) && w.lo < L.max)
			{
				W v = w.copy();
				v.lo = Math.min(L.max, v.lo + 1); v.hi = Math.min(L.max, v.hi + 1); v.ru = true; v.since = P > 1 ? 0 : INF;
				shiftPos(L, v, 1, 0);
				addMerge(L, map, v, work);
			}
			// an unread attack of mine may land unseen: any loss down to 1, or death
			if (tick <= L.unreadUntil)
			{
				boolean open = w.lo == 1;
				for (int p = 0; p < L.npos; p++) open &= w.pd[p] == -INF;
				if (!open)
				{
					W v = w.copy();
					v.lo = 1;
					for (int p = 0; p < L.npos; p++) v.pd[p] = -INF;
					addMerge(L, map, v, work);
				}
				W k = w.copy();
				kill(k);
				for (int p = 0; p < L.npos; p++) k.pd[p] = -INF;
				addMerge(L, map, k, work);
			}
			// unseen heal: anything up to max
			if (healOk && w.hi < L.max)
			{
				W v = w.copy();
				v.hi = L.max;
				for (int p = 0; p < L.npos; p++) v.pu[p] = INF;
				addMerge(L, map, v, work);
			}
			// an attack of mine lands unseen (its roll >= its XP'd damage: anything from that up to all its HP)
			if (missing)
				for (int j = 0; j < L.nAtk; j++)
				{
					if (!pending(L, w, j, tick)) continue;
					silent(L, w, j, map, work);
				}
		}
		L.ws = new ArrayList<>(map.values());
		if (L.ws.size() > CAP) collapse(L);
	}

	private void silent(Life L, W w, int j, Map<Long, W> map, ArrayDeque<W> work)
	{
		int x = w.x[j];
		if (w.hi - x >= 1)
		{
			W v = w.copy();
			v.lo = 1; v.hi = w.hi - x; v.landed |= 1 << j;
			for (int p = 0; p < L.npos; p++) { v.pu[p] = sat(v.pu[p] - x); v.pd[p] = -INF; }
			if (work != null) addMerge(L, map, v, work); else map.merge(key(L, v), v, (a, b) -> hull(L, a, b));
		}
		if (w.lo > x) return;                    // the XP is capped at the HP: it kills only if its HP was exactly x
		W v = w.copy();
		kill(v); v.landed |= 1 << j;
		for (int p = 0; p < L.npos; p++) { v.pu[p] = sat(v.pu[p] - x); v.pd[p] = -INF; }
		if (work != null) addMerge(L, map, v, work); else map.merge(key(L, v), v, (a, b) -> hull(L, a, b));
	}

	/** End of tick: an attack whose window closes now has landed in every world (unseen, if no splat took it). */
	private void forceLandings(Life L, int tick)
	{
		boolean any = false;
		for (int j = 0; j < L.nAtk; j++) if (L.atk[j] != null && L.atk[j].late <= tick) any = true;
		if (!any) return;
		L.forced = tick;
		Map<Long, W> map = new HashMap<>();
		for (W w : L.ws)
		{
			List<W> cur = new ArrayList<>();
			cur.add(w);
			for (int j = 0; j < L.nAtk; j++)
			{
				if (L.atk[j] == null || L.atk[j].late > tick) continue;
				List<W> nx = new ArrayList<>();
				for (W c : cur)
				{
					if ((c.landed >> j & 1) != 0) { nx.add(c); continue; }
					if (!missing) continue;
					Map<Long, W> m2 = new HashMap<>();
					silent(L, c, j, m2, null);
					nx.addAll(m2.values());
				}
				cur = nx;
			}
			for (W c : cur) map.merge(key(L, c), c, (a, b) -> hull(L, a, b));
		}
		L.ws = new ArrayList<>(map.values());
		compact(L, tick, false);
	}

	// ---- bars and the HUD ----
	private void barApply(Life L, int tick)
	{
		int ratio = L.barRatio, scale = L.barScale;
		if (ratio == 0) { if (L.broken == null) L.broken = "zerobar"; return; }   // an empty bar on a living NPC: a phase
		boolean changed = ratio > 0 && scale > 0 && (ratio != L.lastRatio || scale != L.lastScale);
		if (ratio > 0) { L.lastRatio = ratio; L.lastScale = scale; } else { L.lastRatio = -1; L.lastScale = -1; }
		// a new sample comes with a splat (this tick, or last tick's a tick late): it shows the HP at one of the points
		if (!changed || (L.splatTick < tick - 1)) return;
		int[] b = Hits.barBounds(L.max, ratio, scale);
		if (b == null) return;
		// review #8 a bar sample has no timestamp and an old one may reappear: it never caps the HP (only
		// its lower bound is used, which can only make a mark harder)
		constrain(L, b[0], L.max);
	}

	private void hudApply(int tick)
	{
		if (hudId <= 0 || hudHp <= 0 || hudMax <= 0) return;
		// review #6 a HUD max that conflicts with a life of that id vetoes it even when the HUD did not change
		for (Life L : lives.values()) if (!L.ended && L.id == hudId && hudMax != L.max && L.broken == null) L.broken = "hudmax";
		if (!hudChanged) return;
		Life only = null; int n = 0;
		for (Life L : lives.values()) if (!L.ended && L.id == hudId) { only = L; n++; }
		if (n != 1) return;                         // A3: whose HP is it? (twins, an untracked one; the adapter checks the scene)
		if (hudOwners != 1) return;                 // review #6: one owner over the whole sample window, untracked ones too
		if (only.broken != null) return;
		// release review #1 residual a tick with a possible unseen landing AND a splat has HP states between
		// the observation points (after the landing, before the splat); its reading is not used. Without a splat the
		// tick's states are its start point and its end (both points); the varbit is read at the end of the tick.
		if (only.splatTick == tick)
		{
			if (tick <= only.unreadUntil) return;
			for (W w : only.ws) for (int j = 0; j < only.nAtk; j++) if (pending(only, w, j, tick)) return;
		}
		// final check #1 on a tick an attack of mine was forced to land (its window closed now, landed unseen
		// in some worlds) or an unread one may land, the reading's timing against that landing is unproven: not used
		if (tick <= only.unreadUntil) return;
		if (only.forced == tick) return;
		constrain(only, hudHp, hudHp);
	}

	/** A sample [blo, bhi] of the HP at one of the life's observation points (which one is unknown). */
	private void constrain(Life L, int blo, int bhi)
	{
		List<W> out = new ArrayList<>();
		for (W w : L.ws)
		{
			if (w.dead) { out.add(w); continue; }   // a dying flag may lag; dead worlds stay (they only help a mark)
			long nh = Long.MIN_VALUE, nl = Long.MAX_VALUE;
			for (int p = 0; p < L.npos; p++)
			{
				if (w.pl[p] > bhi || w.ph[p] < blo) continue;
				nh = Math.max(nh, (long) Math.min(w.ph[p], bhi) + w.pu[p]);
				nl = Math.min(nl, (long) Math.max(w.pl[p], blo) + w.pd[p]);
			}
			if (nh == Long.MIN_VALUE) continue;      // at no point could it show this: not this world
			W v = w.copy();
			v.hi = (int) Math.min(v.hi, nh);
			v.lo = (int) Math.max(v.lo, Math.max(1, nl));
			if (v.lo > v.hi) continue;
			out.add(v);
		}
		L.ws = out;
		mergeAll(L);
	}

	// ---- the decision ----
	private void decide(Life L, int tick)
	{
		L.mark = false;
		if (L.ended) return;
		if (L.broken != null) { L.why = "abstain:" + L.broken; return; }
		if (L.ws.isEmpty()) { L.broken = "empty"; L.why = "abstain:empty"; return; }
		boolean alive = false;
		int P = period(L);
		boolean healOk = heals(L);
		for (W w : L.ws)
		{
			if (w.dead) continue;
			alive = true;
			if (survives(L, w, tick, P, healOk)) { L.why = "survives"; return; }
		}
		if (!alive) { L.broken = "nolive"; L.why = "abstain:nolive"; return; }   // not flagged dying: a premise failed (or the flag lags)
		L.mark = L.said = true;
		L.why = "DEAD";
	}

	/**
	 * Can this world's NPC outlive every attack of mine still pending in it? Exact adversary search from its highest HP
	 * (monotone dynamics): each tick it may regain 1 HP (its clock allowing), before or after that tick's landings, and
	 * my attacks land at any tick of their windows; a kind that may heal survives unless one attack alone takes its max.
	 */
	boolean survives(Life L, W w, int tick, int P, boolean healOk)
	{
		int n = 0; int[] slot = new int[MAX_ATK];
		int last = tick;
		for (int j = 0; j < L.nAtk; j++)
			if (L.atk[j] != null && (w.landed >> j & 1) == 0) { slot[n++] = j; last = Math.max(last, L.atk[j].late); }
		if (n == 0) return true;
		if (healOk)
		{
			for (int i = 0; i < n; i++) if (w.x[slot[i]] >= L.max) return false;
			return true;
		}
		boolean clock = P > 1 && P < INF;
		// state: landed subset (n bits) x since (clock only) -> highest alive HP
		Map<Long, Integer> cur = new HashMap<>(), nx = new HashMap<>();
		cur.put(stateKey(0, clock ? w.since : 0), w.hi);
		for (int t = tick + 1; t <= last; t++)
		{
			nx.clear();
			int req = 0, opt = 0;
			for (int i = 0; i < n; i++)
			{
				Atk a = L.atk[slot[i]];
				int e = Math.max(a.dec, t);
				if (a.late == t) req |= 1 << i; else if (e <= t && t < a.late) opt |= 1 << i;
			}
			for (Map.Entry<Long, Integer> en : cur.entrySet())
			{
				int mask = (int) (en.getKey() >>> 32), since = (int) (long) en.getKey().intValue(), h = en.getValue();
				int s1 = clock ? Math.min(P, since + 1) : 0;
				boolean regenOk = P < INF && (!clock || s1 >= P);
				int must = req & ~mask, may = opt & ~mask;
				for (int sub = may; ; sub = (sub - 1) & may)
				{
					int land = must | sub, sum = 0;
					for (int i = 0; i < n; i++) if ((land >> i & 1) != 0) sum += w.x[slot[i]];
					// no regen
					if (h - sum > 0) put(nx, stateKey(mask | land, s1), h - sum);
					if (regenOk)
					{
						int best = -1;
						if (h < L.max && h + 1 - sum > 0) best = h + 1 - sum;                       // before the landings
						if (h - sum > 0) best = Math.max(best, Math.min(L.max, h - sum + 1));     // after
						if (best > 0) put(nx, stateKey(mask | land, clock ? 0 : 0), best);
					}
					if (sub == 0) break;
				}
			}
			Map<Long, Integer> tmp = cur; cur = nx; nx = tmp;
			if (cur.isEmpty()) return false;
		}
		return !cur.isEmpty();             // alive after every landing window closed
	}

	private static long stateKey(int mask, int since) { return ((long) mask << 32) | (since & 0xffffffffL); }

	private static void put(Map<Long, Integer> m, long k, int h) { m.merge(k, h, Math::max); }

	// ---- worlds: keys, merging, compaction, collapse ----
	private long key(Life L, W w)
	{
		long k = (w.dead ? 1 : 0) | ((long) w.landed << 1) | ((w.ru ? 1L : 0) << 7) | ((long) sinceKey(L, w) << 8);
		int sh = 24;
		for (int j = 0; j < L.nAtk; j++)
		{
			Atk a = L.atk[j];
			int ix = 0;
			if (a != null) { ix = Arrays.binarySearch(a.opts0, w.x[j]); if (ix < 0) ix = 31; }
			k |= (long) ix << sh;
			sh += 5;
		}
		return k * 0x9E3779B97F4A7C15L;          // a bijection: spreads the packed fields over the hash bits
	}

	/**
	 * The regen clock in the merge key. With a certified period P the clock is kept in buckets of P / 8 ticks and a merged
	 * world takes the largest clock of its members: regen is optional ("at most 1 HP per P ticks"), so a larger clock only
	 * allows more futures (sound), at most P / 8 ticks early. Without a period (every tick) the clock does not matter.
	 */
	private int sinceKey(Life L, W w)
	{
		int P = L == keyL ? keyP : period(L);
		if (P <= 1 || P >= INF) return 0xffff;
		if (w.since >= P) return 0xfffe;
		return w.since / Math.max(1, P / 8);
	}

	private W hull(Life L, W a, W b)
	{
		if (a.dead) return a;
		a.lo = Math.min(a.lo, b.lo); a.hi = Math.max(a.hi, b.hi); a.since = Math.max(a.since, b.since);
		for (int p = 0; p < L.npos; p++)
		{
			a.pl[p] = Math.min(a.pl[p], b.pl[p]); a.ph[p] = Math.max(a.ph[p], b.ph[p]);
			a.pu[p] = Math.max(a.pu[p], b.pu[p]); a.pd[p] = Math.min(a.pd[p], b.pd[p]);
		}
		return a;
	}

	private void addMerge(Life L, Map<Long, W> map, W w, ArrayDeque<W> work)
	{
		this.work++;
		long k = key(L, w);
		W o = map.get(k);
		if (o == null) { map.put(k, w); work.add(w); return; }
		if (o.dead) return;
		boolean grew = w.lo < o.lo || w.hi > o.hi || w.since > o.since;
		for (int p = 0; p < L.npos && !grew; p++) grew = w.pl[p] < o.pl[p] || w.ph[p] > o.ph[p] || w.pu[p] > o.pu[p] || w.pd[p] < o.pd[p];
		if (!grew) return;
		W m = hull(L, o.copy(), w);
		map.put(k, m);
		work.add(m);
	}

	private void mergeAll(Life L)
	{
		keyP = period(L); keyL = L;
		try { mergeWorlds(L); } finally { keyL = null; }
	}

	private void mergeWorlds(Life L)
	{
		Map<Long, W> map = new HashMap<>();
		for (W w : L.ws) map.merge(key(L, w), w, (a, b) -> hull(L, a.copy(), b));
		L.ws = new ArrayList<>(map.values());
		if (L.ws.size() > CAP) collapse(L);
	}

	/** Drop slots that have landed in every world (their damage no longer matters); full = also when they must go. */
	private void compact(Life L, int tick, boolean full)
	{
		for (int j = L.nAtk - 1; j >= 0; j--)
		{
			Atk a = L.atk[j];
			boolean all = true;
			for (W w : L.ws) if ((w.landed >> j & 1) == 0 && !w.dead) all = false;
			if (!all && !(full && a.late < tick)) continue;
			removeSlot(L, j);
		}
	}

	private void removeSlot(Life L, int j)
	{
		Atk a = L.atk[j];
		if (a != null)
		{
			pushAllowed(a);                    // what the worlds still allowed, one last time
			a.slot = -1;
		}
		for (int i = j; i + 1 < L.nAtk; i++) { L.atk[i] = L.atk[i + 1]; if (L.atk[i] != null) L.atk[i].slot = i; }
		L.atk[L.nAtk - 1] = null;
		for (W w : L.ws)
		{
			int lowMask = (1 << j) - 1;
			w.landed = (w.landed & lowMask) | ((w.landed >>> (j + 1)) << j);
			for (int i = j; i + 1 < MAX_ATK; i++) w.x[i] = w.x[i + 1];
			w.x[MAX_ATK - 1] = 0;
		}
		L.nAtk--;
		mergeAll(L);
	}

	/** Too many worlds: the top element. HP anywhere 1..max, every attack forgotten (no future damage counted), any clock. */
	private void collapse(Life L)
	{
		nCollapse++; L.collapses++;
		L.missUntil = now + PENDING_TICKS + 1;
		// (Astra fuzz NEW-world): a forgotten attack may still land unseen until its deadline
		for (int j = 0; j < L.nAtk; j++) if (L.atk[j] != null) { L.unreadUntil = Math.max(L.unreadUntil, Math.max(L.atk[j].late, now + PENDING_TICKS)); L.atk[j].slot = -1; L.atk[j] = null; }
		L.nAtk = 0;
		W w = new W();
		w.lo = 1; w.hi = L.max; w.since = INF;
		w.pl = new int[L.npos]; w.ph = new int[L.npos]; w.pu = new int[L.npos]; w.pd = new int[L.npos];
		for (int p = 0; p < L.npos; p++) { w.pl[p] = 1; w.ph[p] = L.max; w.pu[p] = INF; w.pd[p] = -INF; }
		W d = w.copy(); kill(d);
		L.ws = new ArrayList<>();
		L.ws.add(w); L.ws.add(d);
	}

	// =================================================================================================================
	// The Hitpoints XP chain (player-global): exact over the 10 hidden residues
	// =================================================================================================================
	static final class Drop
	{
		int delta, mod;
		int[] mods;                    // every bonus allowed (mod first; release review: Safest keeps all plausible ones)
		int[] tx, tr, tq; int nt;      // prep(): the (damage, residue before, residue after) the XP allows
		boolean[] okD;                 // damages allowed (style XP, max HP, what the lives allow)
		int[] opts;                    // projection: damages in some complete path
		Atk atk;
	}

	static final int ALL = 0x3FF;
	int base = ALL;
	final List<Drop> drops = new ArrayList<>();

	void chainReset()
	{
		for (Drop d : drops) if (d.atk != null) d.atk.drop = null;
		drops.clear();
		base = ALL;
	}

	private boolean chainAdd(Drop d)
	{
		drops.add(d);
		d.atk.drop = d;
		if (!solve())
		{
			// no residue path: some premise is false (the bonus, foreign XP that passed the gates): every life it touches abstains
			nBrokenChain++;
			for (Drop x : drops) if (x.atk != null && x.atk.life != null && x.atk != d.atk && x.atk.life.broken == null) x.atk.life.broken = "xpchain";
			chainReset();
			return false;
		}
		while (drops.size() > CHAIN_MAX)
		{
			int[] f = forward();
			base = f[1];
			Drop o = drops.remove(0);
			if (o.atk != null) o.atk.drop = null;
			nOverflowChain++;
			solve();
		}
		return true;
	}

	/** Forward residue sets F[0..n]. */
	private int[] forward()
	{
		int n = drops.size();
		int[] F = new int[n + 1];
		F[0] = base;
		for (int j = 0; j < n; j++)
		{
			Drop d = drops.get(j);
			prep(d);
			int m = 0;
			for (int k = 0; k < d.nt; k++) if ((F[j] >> d.tr[k] & 1) != 0 && d.okD[d.tx[k]]) m |= 1 << d.tq[k];
			F[j + 1] = m;
		}
		return F;
	}

	/**
	 * Release review every (damage x, residue before r, residue after q) a drop's whole XP allows under any
	 * of its bonuses, listed once (the style / life cuts in okD are applied when read). Many bonuses at Safest made the
	 * old per-bonus scans slow; the list is the same relation.
	 */
	private static void prep(Drop d)
	{
		if (d.tx != null) return;
		java.util.BitSet seen = new java.util.BitSet();
		int[] tx = new int[64], tr = new int[64], tq = new int[64]; int nt = 0;
		for (int md : d.mods)
			for (int r = 0; r < 10; r++)
				for (int x = 1; x <= MAX_D; x++)
				{
					int t = Hits.tenths(x, md);
					if (r + t >= 10 * d.delta + 10) break;
					if ((r + t) / 10 != d.delta) continue;
					int q = (r + t) % 10, key = (x * 10 + r) * 10 + q;
					if (seen.get(key)) continue;
					seen.set(key);
					if (nt == tx.length) { tx = Arrays.copyOf(tx, nt * 2); tr = Arrays.copyOf(tr, nt * 2); tq = Arrays.copyOf(tq, nt * 2); }
					tx[nt] = x; tr[nt] = r; tq[nt] = q; nt++;
				}
		d.tx = tx; d.tr = tr; d.tq = tq; d.nt = nt;
	}

	/** Projections of every drop; false = no path. */
	private boolean solve()
	{
		int n = drops.size();
		int[] F = forward();
		for (int j = 1; j <= n; j++) if (F[j] == 0) return false;
		int[] B = new int[n + 1];
		B[n] = ALL;
		for (int j = n - 1; j >= 0; j--)
		{
			Drop d = drops.get(j);
			int m = 0;
			for (int k = 0; k < d.nt; k++) if (d.okD[d.tx[k]] && (B[j + 1] >> d.tq[k] & 1) != 0) m |= 1 << d.tr[k];
			B[j] = m;
		}
		for (int j = 0; j < n; j++)
		{
			Drop d = drops.get(j);
			int fr = F[j] & B[j];
			boolean[] okX = new boolean[MAX_D + 1];
			for (int k = 0; k < d.nt; k++)
				if (d.okD[d.tx[k]] && (fr >> d.tr[k] & 1) != 0 && (B[j + 1] >> d.tq[k] & 1) != 0) okX[d.tx[k]] = true;
			int no = 0;
			for (int x = 1; x <= MAX_D; x++) if (okX[x]) no++;
			if (no == 0) return false;
			int[] o = new int[no]; no = 0;
			for (int x = 1; x <= MAX_D; x++) if (okX[x]) o[no++] = x;
			d.opts = o;
		}
		return true;
	}

	/** A life's worlds allow only these damages for attack a: tell the chain. */
	private boolean pushAllowed(Atk a)
	{
		Drop d = a.drop;
		if (d == null || a.life == null || a.slot < 0 || a.life.ws.isEmpty()) return false;
		boolean[] seen = new boolean[MAX_D + 1];
		for (W w : a.life.ws) seen[w.x[a.slot]] = true;
		boolean cut = false;
		for (int x = 1; x <= MAX_D; x++) if (d.okD[x] && !seen[x]) { d.okD[x] = false; cut = true; }
		if (!cut) return false;
		if (!solve())
		{
			nBrokenChain++;
			for (Drop x : drops) if (x.atk != null && x.atk.life != null && x.atk.life.broken == null) x.atk.life.broken = "xpchain";
			chainReset();
			return false;
		}
		return true;
	}

	/** Lives -> chain -> lives until nothing changes. */
	private void feedback()
	{
		for (int round = 0; round < 6; round++)
		{
			boolean changed = false;
			for (Drop d : new ArrayList<>(drops)) if (d.atk != null && pushAllowed(d.atk)) changed = true;
			// chain -> lives: drop worlds whose damage the chain no longer allows
			for (Drop d : drops)
			{
				Atk a = d.atk;
				if (a == null || a.slot < 0 || a.life == null || a.life.ended) continue;
				boolean[] okx = new boolean[MAX_D + 1];
				for (int x : d.opts) okx[x] = true;
				for (int i = 0; i < a.opts0.length; i++) a.ok[i] = okx[a.opts0[i]];
				List<W> out = new ArrayList<>();
				for (W w : a.life.ws) if (okx[w.x[a.slot]]) out.add(w);
				if (out.size() != a.life.ws.size()) { a.life.ws = out; changed = true; }
			}
			if (!changed) break;
		}
	}

	// =================================================================================================================
	// helpers (the plugin's, copied so this class stands alone)
	// =================================================================================================================

	// =================================================================================================================
	// inspection (tests, the model checker)
	// =================================================================================================================
	/** A canonical hash of everything that drives future decisions (worlds sorted; counters left out). */
	long canon(IdentityHashMap<Object, Long> ids)
	{
		long h = 0x9E3779B97F4A7C15L;
		h = mix(h, base); h = mix(h, now);
		h = mix(h, hist1 ? idOf(ids, tgt1) : -7); h = mix(h, hist2 ? idOf(ids, tgt2) : -7);
		for (Drop d : drops)
		{
			h = mix(h, d.delta); h = mix(h, d.mod); h = mix(h, d.atk == null ? -1 : d.atk.dec);
			for (int x = 1; x <= MAX_D; x++) if (d.okD[x]) h = mix(h, x);
		}
		List<Long> ls = new ArrayList<>();
		for (Life L : lives.values())
		{
			long g = mix(idOf(ids, L.actor), L.ended ? 1 : 0);
			g = mix(g, L.broken == null ? 0 : L.broken.hashCode());
			g = mix(g, L.healed ? 1 : 0); g = mix(g, L.mark ? 1 : 0);
			g = mix(g, L.lastRatio); g = mix(g, L.lastScale); g = mix(g, now - L.splatTick); g = mix(g, L.nAtk); g = mix(g, L.npos);
			for (int p = 0; p < L.npos; p++) g = mix(g, now - L.posTick[p]);
			for (int j = 0; j < L.nAtk; j++)
			{
				Atk a = L.atk[j];
				g = mix(g, a == null ? -1 : now - a.dec);
				if (a != null) for (int i = 0; i < a.opts0.length; i++) g = mix(g, a.ok[i] ? a.opts0[i] : -a.opts0[i]);
			}
			List<Long> wh = new ArrayList<>();
			for (W w : L.ws)
			{
				long k = mix(key(L, w), w.lo);
				k = mix(k, w.hi);
				for (int p = 0; p < L.npos; p++) { k = mix(k, w.pl[p]); k = mix(k, w.ph[p]); k = mix(k, w.pu[p]); k = mix(k, w.pd[p]); }
				wh.add(k);
			}
			java.util.Collections.sort(wh);
			for (long k : wh) g = mix(g, k);
			ls.add(g);
		}
		java.util.Collections.sort(ls);
		for (long g : ls) h = mix(h, g);
		return h;
	}

	private static long idOf(IdentityHashMap<Object, Long> ids, Object o) { if (o == null) return -1; Long v = ids.get(o); return v == null ? -2 : v; }

	private static long mix(long h, long v)
	{
		h ^= v + 0x9E3779B97F4A7C15L + (h << 6) + (h >>> 2);
		h *= 0xBF58476D1CE4E5B9L;
		return h ^ (h >>> 31);
	}

	/**
	 * Balanced / Fast veto "consult the core's world set where that's strictly safer"): this life
	 * survives every attack of mine for sure: it is healthy (not abstaining, older than any attack that could predate it,
	 * every drop of the last PENDING_TICKS read: none of mine can be missing from its worlds) and in EVERY feasible world
	 * it is alive with more HP than all my attacks still pending in that world take together (no regen counted: regen
	 * only helps it). A mark of a looser rule on it then contradicts the exact reading and is not shown.
	 */
	boolean sureAlive(Object actor)
	{
		Life L = lives.get(actor);
		if (L == null || L.ended || L.broken != null || L.ws.isEmpty()) return false;
		if (now < missUntil || now < L.missUntil || now - L.born <= PENDING_TICKS + 1) return false;
		for (W w : L.ws)
		{
			if (w.dead) return false;
			long left = w.lo;
			for (int j = 0; j < L.nAtk; j++) if (L.atk[j] != null && (w.landed >> j & 1) == 0) left -= w.x[j];
			if (left <= 0) return false;
		}
		return true;
	}

	/** Any attack of mine still pending in some world of some life (the model checker's "nothing can change"). */
	boolean anyPending()
	{
		for (Life L : lives.values())
			if (!L.ended)
				for (W w : L.ws)
					for (int j = 0; j < L.nAtk; j++) if (L.atk[j] != null && (w.landed >> j & 1) == 0 && !w.dead) return true;
		return false;
	}

	/** Per-commit work budget (world insertions over all lives); past it a life's closure collapses to the top element. */
	static final int WORK_MAX = 3000;              // ~0.5 ms on this PC; the harness may raise it to measure
	int work, workMax, nBudget;

	int worlds() { int n = 0; for (Life L : lives.values()) n += L.ws.size(); return n; }
}
