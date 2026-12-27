package com.killpredictor;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Every decision without the game client. Keys: NPC index (one monster), NPC id (one monster type). */
final class Brain
{
	private static final Logger log = LoggerFactory.getLogger(Brain.class);

	static final int PENDING_TICKS = 8;            // a hit splat comes within ~1-5 ticks of its XP drop
	static final int TRUST_MATCHES = 4, TRUST_DAMAGE = 40;
	// No table entry and nothing learned: the 1.0 guess is only trusted after enough damage that a bonus one step
	// higher (+0.025 = +d/3 tenths per hit) would almost surely have shown: about 7 expected misses (d/30 each).
	static final int GUESS_MATCHES = 6, GUESS_DAMAGE = 120;
	// (D1): matches alone do not prove a bonus. With hits of up to ~15, a hidden +0.025 moves the XP by d/3
	// tenths a hit and the decoder still reads the right damage nearly every time: the simulator's 30 HP kind with a hidden
	// 1.025 passed 13-25 exact matches / 120-200 damage with no miss, got trusted at 1.0 and was marked DEAD early.
	// So a kind also needs PROOFS: exact matches whose damage the same XP drops, read 0.025, 0.05 and 0.075 higher
	// (ALT_STEPS) could NOT have given. If the bonus really were that much higher, that chain is the right one and
	// never rules the real damage out, so proofs come only when the bonus is not too low. Table and learned bonuses
	// must also rule out 0.025 LOWER (DOWN_STEP): a bonus one step too HIGH spoils the hidden tenths as well (the simulator
	// showed it: a hidden 1.05 learned as 1.075 decoded 3 damage as 4 and marked early). Only clean single hits count
	// (no scythe, no thrall/recoil splat taken or seen first): mixed-up matches gave false proofs. the simulator, 22
	// configurations incl. hops, restarts and harder monster mixes: at most 1 false proof, so the bar is 2.
	static final int PROOFS = 2;
	static final int[] ALT_STEPS = {25, 50, 75};
	static final int DOWN_STEP = 25;
	// Low monsters (cows, chickens, goblins; user "set that up for lower monsters"): their max HP caps
	// every hit, so 120 damage meant ~15 cows. Max HP <= SMALL_HP AND combat level <= SMALL_LEVEL: they need
	// SMALL_MATCHES exact hits, no damage minimum. The level gate is the safety: the XP bonus needs
	// avg level * (att + str + def bonuses) >= 5120 for even +0.025, out of reach at level 20, and the simulator showed
	// that a hidden +0.025 on a tiny monster is what makes a low bar mark kills early (it barely shows in the XP).
	static final int SMALL_HP = 20, SMALL_LEVEL = 20, SMALL_MATCHES = 5;
	final java.util.Set<Integer> small = new java.util.HashSet<>();    // kinds that are low monsters
	static final int BIG = 150;                    // from this max HP on, the health bar must back the max HP up
	final Decoder decoder = new Decoder();
	final Decoder[] alts = {new Decoder(), new Decoder(), new Decoder()};   // the same drops at bonusFor() + ALT_STEPS
	final Decoder down = new Decoder();                                      // ... and at bonusFor() - DOWN_STEP
	final Map<Integer, Model> models = new HashMap<>();
	final Map<Integer, Integer> table, trusted = new HashMap<>(), learned = new HashMap<>();
	final Map<Integer, Integer> kinds = new HashMap<>();   // look-alike kind key -> its table bonus (registered on sight)
	final Map<Integer, int[]> checks = new HashMap<>();         // {matches, mismatches, matched damage, proofs}
	final Map<Integer, Learner> learners = new HashMap<>();
	// the bonus a running learner started from (negative = it was a learned one), restarts this session, and
	// kinds out of restarts (blocked until the next session). Not touched by clear(): a session is a client run.
	final Map<Integer, Integer> learnFrom = new HashMap<>(), restarts = new HashMap<>();
	final java.util.Set<Integer> exhausted = new java.util.HashSet<>();
	boolean restartSame = true;                    // the experiment's switch (the simulator)
	static final int MAX_RESTARTS = 2;
	int nRestart;
	boolean learn = true;
	int lastMod = -1, lastKind = Integer.MIN_VALUE;
	// counters for the detail log, the log replay and the simulator (bookkeeping only, /
	int nMatch, nMiss, nNeutral, nMark, nEarly;
	String why = "?";                              // where the verdict being counted comes from (bookkeeping)
	final Map<String, Integer> missWhy = new java.util.TreeMap<>(), neutralWhy = new java.util.TreeMap<>();
	// an EARLY no longer stops a kind's marks until the client restarts. The kind steps
	// down one level for itself and earns its way back (see early(), Recovery). sessionUntrusted: kinds whose trust
	// a Safest mark's EARLY took: their bonus is kept while they are checked again (their checks are counted under
	// it), not saved as trusted; a new trust or a miss ends it.
	final Map<Integer, Integer> sessionUntrusted = new HashMap<>();
	/**
	 * one kind's step-down after an EARLY. cap: the loosest "Kill marks on healing monsters" level the kind may
	 * use (FAST = no cap); clean: marks on it since the EARLY that died as marked. FORGIVE clean marks lift the cap
	 * one level: a kind then makes at most about 1 wrong DEAD per FORGIVE marks in the long run (each EARLY costs
	 * FORGIVE clean marks at the safer level before it may try again), the same as Fast's measured ~1 in 100.
	 * Saved (saveRecovery, key "recovery"), so it does not repeat the mistake after every login.
	 */
	static final class Recovery { int cap = 2, clean; }
	static final int FORGIVE = 100;
	final Map<Integer, Recovery> recovery = new HashMap<>();
	Runnable onRecovery = () -> { };
	int nWithdrawn;
	// a killing splat may be this much above an exact reading (the monster regained HP while the hit flew)
	static final int KILL_REGEN = 1;
	int now = -1;                                  // the current tick (tick(), or a later xp/splat)
	// HP the plugin can trust: see HpInfo and hpSafe(). A kind is marked by the old rule only once
	// its raw id has QUIET_TICKS wounded ticks in QUIET_KILLS+ clean kills without regaining HP (a monster that regains
	// 1 HP every 20 ticks passes that by luck about once in e^(150/20) = 1800 tries); before that, and on monsters
	// that do regain HP, DEAD needs the hits in flight to cover the most HP it can have when they land.
	static final int QUIET_TICKS = 150, QUIET_KILLS = 3, QUIET_MIN_WINDOW = 5;
	// (regen2: a wrong Safest mark is a bug): "quiet" no longer means "never regains HP". The game's
	// default is 1 HP every 100 ticks (Mod Ash, quoted on the wiki's Guardian (CoX) page), and a 100-tick monster
	// stays quiet for 150 wounded ticks by chance about e^-1.5 = 22% of the time (the simulator=mixed: a goblin
	// marked at 1 HP regained it in flight). A quiet id is now held to upper() at one regen per QUIET_PERIOD ticks
	// (= at most one in any window up to 100 ticks); quiet only lifts the every-tick assumption of an id with no
	// proven period. A faster kind passes QUIET by chance with probability at most e^(-150/p) (p = 22: 1.1e-3,
	// p = 8: 7e-9), and even then the 100-tick bound is wrong only for windows longer than p.
	static final int QUIET_PERIOD = 100;
	// ... and only QUIET_SURE wounded ticks without a regen (in QUIET_KILLS+ clean kills) bring back the old rule (no
	// regen at all): a monster regaining 1 HP every 100 ticks or faster gets that far by chance at most e^-7 = 9e-4.
	static final int QUIET_SURE = 700;
	// (fixes, item 5): what "sure" now needs: quietS >= QUIET_SURE_S (e^-7 = 9e-4, the same bound as 700
	// ticks, without counting short kills as worthless); QUIET_S_MAX caps the saved sum (a 100+ tick kill adds it)
	static final double QUIET_SURE_S = 7, QUIET_S_MAX = 1000;
	// (fixes, item 9): the longest regen period / regen-free kill kept (an hour); learned ones are capped
	// (lower = safer), saved ones beyond it (or negative, NaN) are rejected: unknown, as a monster never seen
	static final int MAX_PERIOD = 6000;
	/*
	 * (fixes, item 5): NPCs whose own HP comes back through a scripted mechanic (eating, siphons, healers,
	 * phase restores), maybe with no heal hitsplat: never the statistical quiet rule, never a Balanced or Fast clock;
	 * only one single-splat hit covering their max HP marks them (the healer rule; 150+ HP also needs the bar to back
	 * the max, BIG). Names as the OSRS Wiki gives them, each read on its page Scurrius (eats food piles),
	 * Vardorvis (melee heals 50% of damage dealt), Nex (Blood Siphon, Soul Split), Corporeal Beast (dark energy core;
	 * 25 HP every 7 ticks alone), Abyssal Sire (restored to 40% / 20% between phases), Dawn (energy spheres heal 90),
	 * Dusk (prison of flames), Verzik Vitur (Nylocas, blood spells, tornadoes), Kalphite Queen (full reset out of
	 * combat), Tormented Demon (full HP out of combat), TzTok-Jad (Yt-HurKot), TzKal-Zuk (Jal-MejJak), Scorpia
	 * (guardians), Yama (flares), Amoxliatl (ice blocks), Vasa Nistirio (crystal siphon), Doom of Mokhaiotl, The
	 * Nightmare (parasites); plus the Fortis Colosseum Minotaur (5 HP every 20 ticks, regen report; the name also
	 * covers the Stronghold minotaurs: they only lose the quiet rule). Read as well: JalTok-Jad and
	 * Yt-MejKot (heal monsters, themselves too), Guthan the Infested (25% of hits heal him), Sarachnis (heals on
	 * dealing damage), Blood Moon (heals per hitsplat), The Whisperer (heals 140 at 0 HP), Phantom Muspah (heals on a
	 * missed spike). Not exhaustive: exact names only; a monster missing here still has the observed-heal rules.
	 */
	static final String[] SCRIPTED_HEAL = {"scurrius", "vardorvis", "nex", "corporeal beast", "abyssal sire", "dawn", "dusk",
		"verzik vitur", "kalphite queen", "tormented demon", "tztok-jad", "tzkal-zuk", "scorpia", "yama", "amoxliatl",
		"vasa nistirio", "doom of mokhaiotl", "the nightmare", "minotaur", "jaltok-jad", "yt-mejkot", "guthan the infested",
		"sarachnis", "blood moon", "the whisperer", "phantom muspah"};
	final java.util.Set<Integer> scripted = new java.util.HashSet<>();   // raw ids (the plugin adds them by name)

	/*
	 * SAFEST = THE PROVEN CORE a DEAD mark at Safest is SafeCore's, nothing else: per NPC life
	 * the set of feasible worlds, no statistics. The caller feeds it raw events (the plugin's handlers; the simulator the
	 * same values); the Brain keeps what the core is told about each actor and certifies its premises:
	 *   XP bonus  the kind's bonus once checked() (exact matches + the elimination proofs of its neighbours), not
	 *             held, not after an EARLY this session; else none (the core reads no attack on it);
	 *   heals     "may heal unseen" on a scripted healer (by name) or a kind ever seen healing; else heals only show
	 *             as heal splats (which the core applies) and HP comes back only by regen;
	 *   regen     certPeriod(): the listed rate, or regenDefault (the plugin: 100, Mod Ash), never on a kind with
	 *             faster regen seen (priorDropped) or decertified; else every tick;
	 *   max HP    the caller's maxCert (RuneLite's table value, never on scalable ids; the HUD's exact max).
	 * A life whose worlds run out (nolive / empty) or whose HUD max differs decertifies its raw id for Safest for good
	 * (saved). Balanced and Fast mark where the core does, or by their counted rules unless the core is sure the NPC
	 * survives every attack of mine (veto, SafeCore.sureAlive).
	 */
	final SafeCore core = new SafeCore(new SafeCore.Facts()
	{
		@Override public int mod(Object a) { int[] i = coreInfo.get(a); return i == null ? 0 : certMod(i[1]); }
		// release review a calibrated / table bonus is statistics or may be wrong (three table entries were):
		// Safest keeps every plausible bonus (no bonus is verified stable today); Balanced and Fast read the one they trust
		@Override public int[] mods(Object a) { int m = mod(a); return m <= 0 ? new int[0] : healMode == SAFEST ? plausibleMods() : new int[]{m}; }
		@Override public boolean healer(Object a) { int[] i = coreInfo.get(a); return i == null || certHealer(i[0]); }
		@Override public int period(Object a) { int[] i = coreInfo.get(a); return i == null ? 1 : certPeriod(i[0]); }
	});
	final java.util.IdentityHashMap<Object, int[]> coreInfo = new java.util.IdentityHashMap<>();   // actor -> {raw, kind, idx}
	final java.util.Set<Integer> safeBad = new java.util.HashSet<>();   // raw ids Safest no longer certifies (saved)
	final java.util.Set<Integer> noCert = new java.util.HashSet<>();    // raw ids with no regen certificate (by name)
	int regenDefault;                              // the default regen period certificate (0: none; the plugin sets it)

	/*
	 * CERTIFIED REGEN PERIODS game-mechanics facts per NPC kind, each with its source; the
	 * Safest core assumes at most 1 HP back per certified period (any phase). Sources:
	 *   default 100 ticks  Mod Ash (Discord 9 Jul 2026, quoted on the OSRS wiki's Guardian (Chambers of Xeric) page): an
	 *                      NPC regains 1 HP every 100 ticks unless its type has its own rate; rsmod (rate + 1 ticks)
	 *                      and LostCity (rate ticks) agree on 100 (the shorter is used) - REGEN_DEFAULT;
	 *   listed rates       LISTED_REGEN below (the wiki pages / reports of each: CoX guardians 8, Vasa 10, ...); a
	 *                      listed 0 (the Colosseum minotaur: 5 HP at once every 20 ticks) = no certificate;
	 *   no certificate     NO_PERIOD_CERT (the Prifddinas guards: about 20-23 ticks measured in the owner's logs, on
	 *                      no list), the scripted healers (SCRIPTED_HEAL), raid NPCs (the core is off in raids).
	 * Decertified for good: any faster regen seen on the kind (priorDropped: a bar or a kill with more regens since
	 * the first damage than the period allows, saved), or the core's worlds running out (safeBad, saved). Then: every
	 * tick. Brain-level simulators have no default (0): their worlds say which certificate is true (-Dcertp).
	 */
	static final String[] NO_PERIOD_CERT = {"guard"};

	static boolean noPeriodCert(String name)
	{
		if (name == null) return true;
		String n = name.trim().toLowerCase();
		for (String e : NO_PERIOD_CERT) if (n.equals(e)) return true;
		return false;
	}
	boolean countedSafest;                         // the raid clock only (log, never shown): Safest = the counted rule
	boolean raidOnlyCore;                          // (step 6): in a raid only the core marks (the rest: clock)
	Runnable onSafeBad = () -> { };
	long nVeto, nCoreMark;

	int certMod(int kind)
	{
		if (kind < 0 || noPredict(kind) || !checked(kind) || holding(kind) || sessionUntrusted.containsKey(kind)) return 0;
		return bonusFor(kind);
	}


	/*
	 * RULING (coordinator, from Astra's regen research: data/regen.csv with its source URLs, notes in
	 * data/regen-notes.txt): Safest uses NO period table and no non-healer assumption: every tick, and a heal may come
	 * at any time, unless a kind carries an affirmative certificate that cannot come from statistics (none today:
	 * AFFIRMED_NONHEALER is empty). Balanced / Fast may use the baseline 100 ticks (documented only indirectly: the
	 * Cave bug and Horror from the Deep Dagannoth pages compare against it) plus the documented exceptions below;
	 * the documented healing mechanics (scripted healers) are healers; "1 HP per five seconds" (Respiratory system)
	 * has no integral tick period: no certificate. Faster regen seen on a kind decertifies it for good (priorDropped,
	 * safeBad). FixCheck item13 checks these arrays against data/regen.csv.
	 */
	static final int[][] DOC_REGEN = {{406, 5}, {410, 5}, {414, 5}, {481, 5}, {976, 20}, {977, 20}, {978, 20}, {979, 20}};
	static final int[] DOC_HEALERS = {319, 3127, 6615, 7221, 7222, 7530, 7531, 7532, 7533, 7540, 7541, 7542, 7543, 7544, 7545, 7551, 7552, 7554, 7555, 7561, 7562, 7563, 7566, 7567, 7706, 7852, 7853, 7884, 7885, 7937, 8059, 8061, 8338, 8339, 8340, 8341, 8354, 8355, 8356, 8357, 8360, 8361, 8362, 8363, 8364, 8365, 8370, 8371, 8372, 8373, 8374, 8375, 8713, 9416, 9417, 9418, 9419, 9420, 9421, 9422, 9424, 9425, 9426, 9427, 9428, 9429, 9430, 9431, 9432, 9433, 9460, 10768, 10786, 10787, 10788, 10789, 10814, 11153, 11154, 11155, 11246, 11278, 11279, 11280, 11281, 11282, 11285, 11730, 11732, 11733, 11753, 11754, 11756, 11757, 12204, 12205, 12223, 12224, 13011, 14176, 14707, 14708, 14709, 16652, 16665};
	static final int[] DOC_NO_PERIOD = {5914};
	static final java.util.Set<Integer> AFFIRMED_NONHEALER = java.util.Collections.emptySet();

	private static final Map<Integer, Integer> DOC_REGEN_MAP = new HashMap<>();
	private static final java.util.Set<Integer> DOC_HEALER_SET = new java.util.HashSet<>(), DOC_NO_PERIOD_SET = new java.util.HashSet<>();
	static
	{
		for (int[] e : DOC_REGEN) DOC_REGEN_MAP.put(e[0], e[1]);
		for (int h : DOC_HEALERS) DOC_HEALER_SET.add(h);
		for (int h : DOC_NO_PERIOD) DOC_NO_PERIOD_SET.add(h);
	}

	/** May this kind regain HP other than by its regen (the core's healer fact)? Safest: yes unless affirmed (RULING). */
	boolean certHealer(int raw)
	{
		if (healMode == SAFEST) return !AFFIRMED_NONHEALER.contains(raw);
		HpInfo h = hpInfo.get(raw);
		return scripted.contains(raw) || DOC_HEALER_SET.contains(raw) || h != null && h.heals > 0;
	}

	/** The regen period the core may assume (1: every tick). Safest: none (RULING); Balanced / Fast: baseline + documented. */
	private int[] plausible;

	/** Every XP bonus a monster may have: each 1/40 step from 1.0 to 3.0 and every value of the table (thousandths). */
	int[] plausibleMods()
	{
		if (plausible != null) return plausible;
		java.util.TreeSet<Integer> v = new java.util.TreeSet<>();
		for (int m = 1000; m <= 3000; m += 25) v.add(m);
		for (Integer t : table.values()) if (t != null && t > 0 && t <= 10000) v.add(t);
		int[] o = new int[v.size()]; int k = 0;
		for (int m : v) o[k++] = m;
		return plausible = o;
	}

	int certPeriod(int raw)
	{
		if (healMode == SAFEST) return 1;
		if (regenDefault <= 0 || safeBad.contains(raw) || noCert.contains(raw) || scripted.contains(raw) || DOC_HEALER_SET.contains(raw)
			|| DOC_NO_PERIOD_SET.contains(raw) || priorDropped(raw)) return 1;
		Integer d = DOC_REGEN_MAP.get(raw);
		if (d != null) return d;
		if (listed.get(raw) != null) return 1;                // listed by name only (unconfirmed rates): no period
		return regenDefault;
	}

	/** An NPC in view at the end of the tick (before coreCommit): its life (if its max HP is certified) and its bar. */
	void coreSee(Object a, int idx, int raw, int kind, int max, boolean maxCert, int ratio, int scale, boolean dying)
	{
		if (!maxCert || max <= 0 || safeBad.contains(raw))
		{
			if (core.lives.containsKey(a)) core.despawn(a);
			coreInfo.remove(a);
			return;
		}
		int[] in = coreInfo.get(a);
		if (in == null || in[0] != raw || in[1] != kind) coreInfo.put(a, new int[]{raw, kind, idx});
		else in[2] = idx;
		core.see(a, raw, max, ratio, scale);
		core.bar(a, ratio, scale, dying);
	}

	void coreDespawn(Object a) { core.despawn(a); coreInfo.remove(a); faced.remove(a); }

	/** The tick's batch; then lives whose worlds ran out or whose HUD max differs decertify their raw id. */
	private int coreMode = -1;

	void coreCommit(int tick, Object tgtEnd)
	{
		// RULING: Safest and Balanced build different worlds (facts); a level change rebuilds the core's lives
		if (coreMode != healMode) { if (coreMode >= 0) core.loading(); coreMode = healMode; }
		core.commit(tick, tgtEnd);
		for (SafeCore.Life L : core.lives.values())
		{
			if (L.broken == null || !(L.broken.equals("nolive") || L.broken.equals("empty") || L.broken.equals("hudmax"))) continue;
			int[] in = coreInfo.get(L.actor);
			if (in != null && safeBad.add(in[0]))
			{
				if (!L.broken.equals("hudmax") && !L.said) outHealed.add(in[0]);     // after a DEAD of its own it was wrong, whatever the reason
				onSafeBad.run();
				if (debug) log.debug("KPDBG safe-decert raw={} why={} t={}", in[0], L.broken, tick);
			}
		}
	}

	/** The plugin's NPC at an index (its npcs map: the object the overlay draws); null in Brain-level simulators. */
	java.util.function.IntFunction<Object> shownAt;
	/** A9a for the counted rules the NPC my routed drops on this index were on (the plugin sets it). */
	final Map<Integer, Object> hitActor = new HashMap<>();

	/** The model at idx belongs to the NPC shown there (a twin index in another world view is another NPC). */
	boolean boundOk(int idx)
	{
		Object h = hitActor.get(idx);
		return h == null || shownAt == null || shownAt.apply(idx) == h;
	}

	/**
	 * The one live actor the core tracks at this index (null: none, two: whose index is it?, or not the NPC the plugin
	 * shows at that index: another world view's NPC with the same index never gets this one's mark, A9a).
	 */
	Object coreActorAt(int idx)
	{
		Object one = coreActorAt0(idx);
		return one != null && shownAt != null && shownAt.apply(idx) != one ? null : one;
	}

	private Object coreActorAt0(int idx)
	{
		Object one = null;
		for (Map.Entry<Object, int[]> e : coreInfo.entrySet())
		{
			if (e.getValue()[2] != idx) continue;
			SafeCore.Life L = core.lives.get(e.getKey());
			if (L == null || L.ended) continue;
			if (one != null) return null;
			one = e.getKey();
		}
		return one;
	}

	/** Release review trust withdrawn for a kind (null: all): its core lives abstain, the residue history resets. */
	void coreWithdraw(Integer kind, Integer raw)
	{
		boolean any = false;
		for (Map.Entry<Object, int[]> e : coreInfo.entrySet())
			if ((kind == null || e.getValue()[1] == kind) && (raw == null || e.getValue()[0] == raw)) { core.withdraw(e.getKey()); any = true; }
		if (!any) core.withdraw(null == kind && null == raw ? null : NOBODY);
	}

	private static final Object NOBODY = new Object();   // withdraw(NOBODY): only the residue history resets

	/**
	 * One display gate (release review, for everything that shows a monster as dead (overlay, menu tint, the
	 * hider): the solo verdict (at Safest only the core's current verdicts), or a party mark where party marks may show
	 * (never at Safest, never in a raid).
	 */
	boolean shown(int idx, boolean partyShowing)
	{
		if (raidOnlyCore) return false;                   // recheck a detected raid shows no DEAD, tint or party mark
		Model bm = models.get(idx);
		if (bm != null && extra() && barAlive(bm)) return false;     // only what is shown
		if (predictedDead(idx)) return true;
		return partyShowing && healMode != SAFEST;
	}

	/**
	 * 1.0.2: what my hits can still do: the damage my XP named and no splat has shown yet. The rest of the Brain keeps a hit "in the air" until one splat on the same monster fits its XP. A melee weapon
	 * that hits twice per attack and is not on our lists never fits (its XP names the sum, the splats show the parts), nor does a hit whose XP was put on the wrong monster around a switch. DEAD then
	 * came on hits that had landed. The sign for it: splats of mine come where a melee hit is due and none of them fits its XP, or a hit booked here shows on another monster. From then on a DEAD on this
	 * monster needs damage that can still land. A melee attack shows in the tick after its XP, its last part a tick later at most (MELEE_TICKS), every other hit may take PENDING_TICKS. The check only
	 * ever holds a DEAD back.
	 */
	static final class Due
	{
		final int kind, max;
		final ArrayDeque<int[]> hits = new ArrayDeque<>();   // my XP drops put on it: {tick, least damage, most damage, 1 = surely one melee attack, 2 = may show on several monsters or in several splats, 0 = other; the most damage on ANY monster if my target had just changed: it may be a hit on the old one}
		final List<Integer> own = new ArrayList<>();         // my splats on it in tick `at`
		int at = Integer.MIN_VALUE, dmg;                     // the tick of its last splat; all damage seen on it
		boolean sign, others, held, was;                      // the sign; damage that was not mine; held: a DEAD would rest on landed hits, as the last tick ended; was: one is held back
		Due(int kind, int max) { this.kind = kind; this.max = max; }

		/**
		 * My splats of the tick that is over. A melee hit takes the one that fits its XP. If none does, that is the sign: the small ones are its parts, and what they leave of it can still land.
		 * After that a splat that fits a shot of mine says it has landed. What nothing booked here explains stays in own.
		 */
		void match(int tick)
		{
			List<int[]> done = new ArrayList<>();
			for (int[] h : hits)
			{
				if (h[3] != 1 || h[0] >= tick) continue;
				Integer fit = null;
				int sum = 0, top = h[2];
				for (Integer x : own)
				{
					if (h[1] <= x && x <= top) { fit = x; break; }
					if (x < h[1]) sum += x;
				}
				if (fit != null) { own.remove(fit); done.add(h); continue; }
				if (sum == 0) continue;                        // nothing of it yet
				sign = true;
				own.removeIf(x -> x <= top);
				if (sum >= h[1]) done.add(h); else { h[1] -= sum; h[2] -= sum; }
			}
			hits.removeAll(done);
			own.removeIf(x -> x > THRALL_MAX && shot(x, tick));    // smaller ones may be a thrall's
		}

		/** Can a killing splat of x be one of these hits? It shows only the HP that was left, or 1 more than its XP named if the monster regained 1 HP in flight. */
		boolean nearly(int x) { for (int[] h : hits) if (x <= h[2] + KILL_REGEN && (h[1] <= x || dmg >= max)) return true; return false; }

		private boolean shot(int x, int tick)
		{
			for (int[] h : hits) if (h[3] != 1 && h[0] < tick && h[1] <= x && x <= h[2]) return hits.remove(h);
			return false;
		}

		/** Splats of mine on another monster that nothing booked there explains: a hit booked here that they show, in one or as the parts of a melee attack, landed there. */
		void elsewhere(List<Integer> loose, int tick)
		{
			List<int[]> done = new ArrayList<>();
			for (int[] h : hits)
			{
				if (h[3] == 2 || tick - h[0] < (h[3] == 1 ? 1 : SHOT_TICKS)) continue;
				Integer fit = null;
				int sum = 0;
				for (Integer x : loose) { if (x > THRALL_MAX && h[1] <= x && x <= h[2]) { fit = x; break; } sum += x; }
				if (fit != null) loose.remove(fit);
				else if (h[3] == 1 && sum > THRALL_MAX && h[1] <= sum && sum <= h[2]) loose.clear();
				else continue;
				done.add(h);
			}
			if (hits.removeAll(done)) sign = true;
		}
	}
	static final int MELEE_TICKS = 2, SHOT_TICKS = 2;       // a shot or spell shows 2 ticks after its XP at the earliest
	private final Map<Integer, Due> dues = new HashMap<>();
	private int settled = Integer.MIN_VALUE, astray = Integer.MIN_VALUE;   // the last tick whose splats are all in; the last XP drop of mine without a monster

	private Due due(int idx, int kind, int maxHp)
	{
		Due d = dues.get(idx);
		if (d != null && d.kind == kind) return d;
		if (maxHp <= 0) return null;
		if (dues.size() >= 1000) dues.clear();
		dues.put(idx, d = new Due(kind, maxHp));
		return d;
	}

	/** Surely a melee attack: melee XP, no Ranged or Magic XP, a melee style. Without combat XP (a skill at 200M, a lamp) nothing is known: then it may fly. */
	private static boolean melee(StyleXp.Input in)
	{
		if (in == null || in.maxed || in.deltas[StyleXp.RNG] != 0 || in.deltas[StyleXp.MAG] != 0) return false;
		if (in.deltas[StyleXp.ATT] <= 0 && in.deltas[StyleXp.STR] <= 0 && in.deltas[StyleXp.DEF] <= 0) return false;
		return in.split == StyleXp.Split.ACCURATE || in.split == StyleXp.Split.AGGRESSIVE || in.split == StyleXp.Split.DEFENSIVE || in.split == StyleXp.Split.CONTROLLED;
	}

	/** An XP drop of mine came while I faced nothing: that hit may land anywhere. */
	void bookedNowhere(int tick) { astray = tick; }

	/** The monster on this number is another one now. */
	void unbook(int idx) { dues.remove(idx); }

	/** An XP drop of mine was put on this monster, whether a rule reads it or not. several: an attack that may show more than one splat, as far as we know. */
	void booked(int idx, int kind, int maxHp, int delta, StyleXp.Input in, boolean several, boolean unsure, int tick)
	{
		Due d = due(idx, kind, maxHp);
		if (d == null || delta <= 0) return;
		long mod = Math.max(1, bonusFor(kind));
		// the game rounds a hit's XP down to a tenth, two hits of one attack lose up to two
		int hi = (int) Math.min(Decoder.MAX_D, ((10L * delta + 12) * 3000 - 1) / (40 * mod)), lo = (int) Math.max(1, (10L * delta - 9) * 3000 / (40 * mod));
		StyleXp.Reading r = in == null ? null : StyleXp.read(in, (int) mod);
		if (r != null && r.ok != null && !r.wiki && r.hi >= r.lo) { hi = Math.min(hi, r.hi); lo = Math.min(r.lo, hi); }
		d.hits.add(new int[]{tick, lo, several ? hi + 3 : hi, several ? 2 : melee(in) ? 1 : 0, !unsure ? 0 : (int) Math.min(Decoder.MAX_D, ((10L * delta + 12) * 3000 - 1) / 40000)});
	}

	/** A splat on a monster, before anything else looks at it. */
	private void dueSplat(int idx, int kind, int maxHp, int type, int amount, boolean mine, int tick)
	{
		if (amount <= 0 || !Hits.isDamage(type)) return;
		Due d = due(idx, kind, maxHp);
		if (d == null) return;
		if (d.at != tick) { Model m = models.get(idx); d.held = m != null && m.npcId == kind && open(d) && uncovered(d, m); d.at = tick; d.own.clear(); }
		d.dmg += amount;
		if (!mine || !Hits.isMyHitType(type)) d.others = true;
		else if (!expected(idx, amount, tick)) d.own.add(amount);
	}

	/** The recoil, Vengeance or thrall splat that is due on it now: no hit of mine. */
	private boolean expected(int idx, int amount, int tick)
	{
		for (int[] x : reflects) if (x[0] == tick && x[1] == amount) return true;
		ArrayDeque<int[]> w = thrallWins.get(idx);
		if (w != null && amount <= THRALL_MAX) for (int[] x : w) if (x[0] <= tick && tick <= x[1]) return true;
		return false;
	}

	/** All splats of this tick are in: what had to land has landed. */
	private void settle(int tick)
	{
		settled = tick;
		boolean many = false;                                // an attack that may show anywhere is on its way
		for (Due d : dues.values())
		{
			d.hits.removeIf(h -> h[0] > tick);
			if (d.at == tick) d.match(tick); else d.own.clear();
			for (int[] h : d.hits) many |= h[3] == 2 && h[0] < tick;
		}
		if (!many && (astray == Integer.MIN_VALUE || tick - astray > PENDING_TICKS)) for (Due d : dues.values()) for (int v : d.own) if (v > THRALL_MAX && !d.nearly(v)) wrongAt = tick;
		for (Due d : dues.values()) if (!many && !d.own.isEmpty()) for (Due e : dues.values()) if (e != d && !e.hits.isEmpty()) e.elsewhere(d.own, tick);
		for (Due d : dues.values()) d.hits.removeIf(h -> tick - h[0] >= (h[3] == 1 ? MELEE_TICKS : PENDING_TICKS + 1));
	}

	/** What was booked here and can still land, an attack of mine that may hit several monsters, and the recoil or thrall splat I know is coming. A hit booked elsewhere is no reason to bring a DEAD back. */
	private boolean uncovered(Due d, Model m)
	{
		int air = 0;
		for (Due x : dues.values()) for (int[] h : x.hits) air += x == d || h[3] == 2 ? h[2] : d.was ? 0 : h[4];
		for (int[] x : reflects) if (x[0] > settled) air += x[1];
		ArrayDeque<int[]> w = thrallWins.get(m.idx);
		if (w != null) for (int[] x : w) if (x[1] > settled) { air += THRALL_MAX; break; }
		return air < Math.min(m.hp, d.max - d.dmg);
	}

	/** Asked only after the sign and on a monster nobody else damaged. */
	private boolean open(Due d) { return d.sign && !d.others && (astray == Integer.MIN_VALUE || now - astray > PENDING_TICKS); }

	/** Does a DEAD on it rest on a hit that has landed? While a tick's splats still come in, what the last tick said holds. */
	boolean landed(Model m)
	{
		Due d = m == null ? null : dues.get(m.idx);
		if (d == null || d.kind != m.npcId) return false;
		return d.at > settled ? d.held : open(d) && uncovered(d, m);
	}

	boolean coreDead(int idx, Model m)
	{
		if (coreMode != healMode) return false;        // release review: a level change voids the verdicts at once
		Object a = coreActorAt(idx);
		if (a == null || !core.dead(a)) return false;
		int[] in = coreInfo.get(a);
		return in != null && !safeBad.contains(in[0]) && (m == null || !m.unreliable);
	}

	boolean coreVeto(int idx)
	{
		Object a = coreActorAt(idx);
		return a != null && core.sureAlive(a);
	}

	static final String SAVED_S1 = "s1;";

	String saveSafeBad()
	{
		StringBuilder sb = new StringBuilder(SAVED_S1);
		for (int r : new java.util.TreeSet<>(safeBad)) sb.append(r).append(';');
		return sb.toString();
	}

	void loadSafeBad(String s)
	{
		safeBad.clear();
		if (s == null || !s.startsWith(SAVED_S1)) return;
		for (String x : s.substring(SAVED_S1.length()).split(";"))
		{
			if (x.isEmpty() || safeBad.size() >= 2000) continue;
			try { safeBad.add(Integer.parseInt(x)); } catch (NumberFormatException e) { }
		}
	}

	static boolean scriptedHeal(String name)
	{
		if (name == null) return false;
		String n = name.toLowerCase();
		for (String e : SCRIPTED_HEAL) if (n.equals(e)) return true;
		return false;
	}
	static final int REGEN_PRIOR = 19;             // +1 bar corrections excused at most 1 per this many ticks (+1)
	final Map<Integer, HpInfo> hpInfo = new HashMap<>();
	final Map<Integer, Integer> rawIds = new HashMap<>();   // NPC index -> raw NPC id (set by the plugin; else the kind)
	Runnable onHpInfo = () -> { };
	int[] lastRead;                                // {lo, hi} of the last drop read (null: impossible), for the log replay
	Runnable onTrustChange = () -> { };
	Runnable onProgress = () -> { };
	// the healing clock (see HealClock): candidate regen clocks; Balanced marks with a proven one. null = off (the
	// tests unless they set it); the plugin switches it on in startUp. A fault in it only switches it off.
	HealClock clock;
	RuntimeException clockFault;                  // why the healing clock stopped itself (the simulators fail on it)

	Brain(Map<Integer, Integer> table) { this.table = table; }

	private void clk(Runnable r)
	{
		if (clock == null) return;
		try { r.run(); }
		catch (RuntimeException e) { log.warn("Kill Predictor: the healing clock stopped", e); clock = null; clockFault = e; }
	}

	/** HealClock mode: a monster came into view (a respawn when it went away at most HealClock.RESPAWN_GAP ticks before). */
	void spawned(int idx, int tick) { before.remove(idx); clk(() -> clock.spawned(idx, tick)); }

	/** A loading screen: the plugin forgets the models without despawns (and the healing clock its carry chains). */
	void loading()
	{
		models.clear(); dues.clear(); before.clear();
		rawIds.clear(); thrallWins.clear(); reflects.clear();   // (item 6): per-scene index state
		risen.clear();
		core.loading(); coreInfo.clear(); hitActor.clear(); faced.clear();
		clk(() -> clock.loading());
	}

	// PHASES: a monster that was at 0 HP, changed its form and was hurt again lives on there (Hopeless Creature, Koschei, Kolodion): no DEAD on that form any more this session
	private final Map<Integer, Integer> risen = new HashMap<>();   // its number -> the form that went to 0
	private final java.util.Set<Integer> phases = new java.util.HashSet<>();

	/** The NPC changed form or phase: it starts over (carry: its chain breaks, the new form is another monster). */
	void changed(int idx)
	{
		Model was = models.get(idx);
		for (Map.Entry<Object, int[]> e : coreInfo.entrySet()) if (e.getValue()[2] == idx) core.changed(e.getKey());
		clk(() -> clock.breakChain(idx, "changed"));
		remove(idx);
		if (was != null && (was.deadSeen || was.zeroBar)) risen.put(idx, was.raw);
	}

	/**
	 * a monster I do not fight changed form (sand crabs rise from the rocks, shadows become shades). Its healing clock runs on: 2,157 of 2,157 recorded crab lives keep one exact clock over
	 * forms and deaths. A chain links only to a life of the same form as its last kill, at that type's usual return, so nothing else passes.
	 */
	void formed(int idx)
	{
		if (models.containsKey(idx) || !extra()) { changed(idx); return; }
		for (Map.Entry<Object, int[]> e : coreInfo.entrySet()) if (e.getValue()[2] == idx) core.changed(e.getKey());
		dues.remove(idx); rawIds.remove(idx); hitActor.remove(idx); thrallWins.remove(idx);
	}

	int bonusFor(int npcId)
	{
		Integer m = trusted.get(npcId);
		// an EARLY takes the marks away for the session, not the bonus: its checks were counted under it
		// after a hop dropped the learned bonus, the kind was read at 1.0 with checks earned at 1.075, and its next match
		// could have trusted 1.0)
		if (m == null) m = sessionUntrusted.get(npcId);
		if (m == null) m = learned.get(npcId);
		if (m == null) m = tableBonus(npcId);
		return m == null ? 1000 : m;
	}

	/**
	 * What a kind must reach before it is marked dead: {exact matches, matched damage, proofs}. Every kind but the
	 * low monsters owes the proofs. Table bonuses: an entry can be wrong (three were, see README), and
	 * the simulator with a logout every 5 fights trusted its "table 1.1, really 1.2" kind after 4 lucky matches. Learned
	 * bonuses: the learner can pick a step too low or too high (the simulator), trusted after 4 matches and marked
	 * early. The proofs cost those kinds marked kills (late, never early).
	 */
	int[] need(int npcId)
	{
		if (learned.containsKey(npcId) || inTable(npcId)) return new int[]{TRUST_MATCHES, TRUST_DAMAGE, PROOFS};
		if (small.contains(npcId)) return new int[]{SMALL_MATCHES, 0, 0};
		return new int[]{GUESS_MATCHES, GUESS_DAMAGE, PROOFS};
	}

	/*
	 * EARLY DEAD (Balanced). 1.0.1 proves a type's XP bonus with its own certificate first and shows nothing before. Here a type may show a DEAD earlier, by a rule of its own beside 1.0.1's:
	 *   bonus      proven by the player's own hits: 4 hits whose damage the XP named, 40 damage, no miss, and every neighbouring bonus ruled out by two separate hits. A HIGHER one by either kind of XP: XP that is not
	 *              damage can only make a bonus look higher, so it cannot fake that. A LOWER one only by both kinds.
	 *   type       in the table, or listed by the Wiki at 0% with stats that give 0% by Jagex's formula (ZEROS). A listed 0% cannot be lower: only the higher ones are left to rule out. The first contradiction ends it.
	 *   HP         by count: all damage seen, plus 1 HP per 50 ticks at the worst moment, and no healing clock of 5 to 100 ticks that fits all that was seen may save it with more than 0.1% chance.
	 *   hits       every hit counted must be booked on this monster, not have shown yet, and name no more than it had left; not while I faced another living monster in the last 16 ticks, and not for 8 ticks after a splat of
	 *              mine came that no XP booked on its monster explains (then one of my hits is booked on the wrong monster).
	 * The same count also answers where 1.0.1's core gave up on a proven type (a blowpipe makes too many possible worlds), with the core's own assumption of 1 HP per 100 ticks and the same doubt.
	 * A mistake stops it for that id for good (saved); 1.0.1's marks, trust and judgement never see it.
	 */
	static final int SOFT = 50, FACED = 16, AHEAD = 3, DOUBT = 1;      // ticks per HP; ticks; ticks until my last hit lands, at most; tenths of a percent
	static final int[] STEPS = {25, 50, 75, -DOWN_STEP};
	static final java.util.BitSet ZERO = zeros(BonusTable.ZEROS);
	final Map<Integer, Boolean> zeroKinds = new HashMap<>();
	final java.util.Set<Integer> zeroOff = new java.util.HashSet<>(), earlyOff = new java.util.HashSet<>();   // kinds whose 0% was contradicted; raw ids that show no early DEAD any more (saved)
	final Map<Integer, Proof> proofs = new HashMap<>();
	final Map<String, Integer> earlyStops = new java.util.TreeMap<>();   // reports only
	Runnable onStop = () -> { };
	int nCounted, nDoubt;

	static java.util.BitSet zeros(String s)
	{
		java.util.BitSet b = new java.util.BitSet();
		for (String r : s.split(";"))
		{
			if (r.isEmpty()) continue;
			int i = r.indexOf('-');
			b.set(Integer.parseInt(i < 0 ? r : r.substring(0, i)), Integer.parseInt(r.substring(i + 1)) + 1);
		}
		return b;
	}

	/** A monster of this kind is in view: listed at 0%? One look-alike that is not ends it for the kind. */
	void seesZero(int raw, int kind) { zeroKinds.merge(kind, ZERO.get(raw), Boolean::logicalAnd); }

	boolean zero(int kind) { return zeroKinds.getOrDefault(kind, false) && !zeroOff.contains(kind) && !inTable(kind) && !noPredict(kind) && !learned.containsKey(kind); }

	void zeroEnds(int kind)
	{
		if (!zero(kind) || !zeroOff.add(kind)) return;
		for (Model m : models.values()) if (m.npcId == kind) earlyStop(m.raw, "zero");
	}

	private void mislead(int raw) { if (misled.size() < 2000 && misled.add(raw)) onStop.run(); }

	void earlyStop(int raw, String why)
	{
		if (earlyOff.size() >= 2000 || !earlyOff.add(raw)) return;
		earlyStops.merge(why, 1, Integer::sum);
		onStop.run();
		if (debug) log.debug("KPDBG early-stop raw={} why={} t={}", raw, why, now);
	}

	/** What a type's hits proved about its bonus. of = the checks they belong to; the masks = the hidden tenths that still explain the run of hits, per step (the last one: the bonus itself), for Hitpoints XP and per combat skill. */
	static final class Proof
	{
		final int mod; int[] of; int seq = Integer.MIN_VALUE, hits, dmg, lessHp, lessSt; boolean bad;      // bad: the bonus itself did not explain a hit
		final int[] more = new int[3], hp = new int[STEPS.length + 1], at = new int[5];
		final int[][] skill = new int[5][];
		Proof(int mod) { this.mod = mod; }

		/** The tenths after a hit of t tenths that showed delta whole XP. */
		static int left(int mask, int delta, int t)
		{
			int n = 0;
			for (int f = 0; f < 10; f++) if ((mask >> f & 1) != 0 && (f + t) / 10 == delta) n |= 1 << (f + t) % 10;
			return n;
		}

		/** One combat skill's XP: which steps does its run of hits rule out? num / den: tenths per damage. */
		void style(int s, int delta, int d, int num, int den, boolean[] out)
		{
			int own = STEPS.length;
			if (skill[s] == null) skill[s] = new int[own + 1];
			int[] k = skill[s];
			if (at[s] != seq - 1 || left(k[own], delta, StyleXp.tenthsOf(d, num, den, mod)) == 0) Arrays.fill(k, Decoder.ALL);      // the first of a run, or XP of something else came in between
			at[s] = seq;
			for (int i = 0; i <= own; i++)
			{
				k[i] = left(k[i], delta, StyleXp.tenthsOf(d, num, den, mod + (i < own ? STEPS[i] : 0)));
				if (k[i] == 0) { if (i < own) out[i] = true; k[i] = Decoder.ALL; }
			}
		}
	}

	/** A hit of mine has landed, its damage is known. */
	private void proof(Model m, Pending p, int actual)
	{
		int kind = m.npcId, own = STEPS.length;
		if (p.multi || !inTable(kind) && !zero(kind) || learned.containsKey(kind)) return;
		if (p.ran) { proofs.remove(kind); return; }             // judged again: what was counted may be wrong
		p.ran = true;
		int[] c = checks.get(kind);
		Proof r = proofs.get(kind);
		if (r == null || r.mod != p.mod || r.of != null && r.of != c) proofs.put(kind, r = new Proof(p.mod));
		r.of = c;
		if (p.voided || p.mod != bonusFor(kind) || !clean(m, p) || actual < p.amount || actual > p.hi) { r.seq = Integer.MIN_VALUE; return; }   // its damage is not known for sure
		if (p.seq != r.seq + 1) Arrays.fill(r.hp, Decoder.ALL);     // another drop came between: the tenths are unknown again
		r.seq = p.seq;
		StyleXp.Reading s = p.sec == null ? null : StyleXp.read(p.sec, p.mod);
		boolean read = s != null && s.ok != null && !s.wiki;
		if (Proof.left(r.hp[own], p.delta, Hits.tenths(actual, p.mod)) == 0 || s != null && "nofit".equals(s.why) || read && !s.allows(actual)) { r.bad = true; zeroEnds(kind); return; }
		if (p.amount == p.hi) { r.hits++; r.dmg += actual; }
		boolean[] byHp = new boolean[own], by = new boolean[own];
		for (int i = 0; i <= own; i++)
		{
			r.hp[i] = Proof.left(r.hp[i], p.delta, Hits.tenths(actual, p.mod + (i < own ? STEPS[i] : 0)));
			if (r.hp[i] == 0) { byHp[i] = by[i] = true; r.hp[i] = Decoder.ALL; }
		}
		if (read) for (int[] rd : p.sec.split.reads) r.style(rd[0], p.sec.deltas[rd[0]], actual, rd[1], rd[2], by);
		if (m.hp > 0) for (int i = 0; i < 3; i++) if (by[i]) r.more[i]++;          // not a killing hit: it may show 1 HP that came back in flight
		if (byHp[3]) r.lessHp++;
		StyleXp.Reading o = read ? StyleXp.read(p.sec, p.mod - DOWN_STEP) : null;
		if (o != null && (o.why == null || o.why.equals("nofit")) && !o.allows(actual)) r.lessSt++;
	}

	/** XP bonuses measured on public recordings (own count, id=permille). Only the added DEADs use them, and only while none of my hits contradicts them. */
	static final Map<Integer, Integer> MEASURED = new HashMap<>();
	static
	{
		for (String e : ("105=1000;486=1000;8611=1025;417=1000;956=1000;487=1000;7251=1025;7252=1025;1277=1000;2841=1000;7244=1000;2096=1000;419=1000;2082=1000;936=1000;7259=1000;7245=1000;110=1000;2083=100" +
		"0;2095=1000;2843=1000;429=1000;7664=1000;7277=1000;7260=1000;430=1000;3286=1000;937=1000;4184=1000;289=1000;2081=1000;433=1000;2007=1000;940=1000;2006=1000;2005=1000;7257=1000;464=" +
		"1000;2008=1000;2032=1000;7656=1000;10722=1000;442=1000;434=1000;438=1000;2093=1000;435=1000;410=1000;441=1000;938=1000;2091=1000;423=1000;436=1000;10374=1000;3289=1000;3292=1000;20" +
		"31=1000;14779=875;270=1025;2834=1000;2018=1000;792=1025;791=1025;440=1000;2089=1000;2838=1000;939=1000;7247=1000;265=1000;2090=1000;2101=1000;2840=1000;6=1000;4185=1000;7657=1000;1" +
		"0435=1000;267=1000;3=1000;11949=1000;2466=1000;5=1000;421=1000;3288=1000;5874=1000;2085=1000;6762=1000;3024=1000;10376=1000;428=1000;6795=1000;268=1000;2519=1000;4813=1000;439=1000" +
		";2102=1000;2088=1000;11582=1000;2453=1000;437=1000;7=1000;2517=1000;2=1000;3287=1000;941=1000;7261=1000;109=1000;2092=1000;3237=1000;2030=1000;2087=1000;266=1000;3050=1000;2842=100" +
		"0;2103=1000;955=1000;2464=1000;2593=1000;2518=1000;2025=1000;2099=1000;2602=1000;7248=1000;2080=1000;2454=1000;4=1000;3049=1000;5935=1000;2601=1000;2078=1000;411=1000;11911=1000;72" +
		"65=1000;242=1000;2027=1000;2098=1000;2467=1000;11917=1000;427=1000;2079=1000;4501=1000;7206=1000;11943=1000;2026=1000;7246=1000;2465=1000;3269=1000;70=1000;537=1000;11916=1000;2606" +
		"=1000;11946=1000;2595=1000;2100=1000;7397=1000;1872=1000;2919=1050;241=1000;2599=1000;2611=1000;2140=1000;3271=1000;3234=1000;1276=1000;2597=1000;73=1000;7399=1000;5877=1000;2608=1" +
		"000;7262=1000;2139=1000;11581=1000;11912=1000;2086=1000;406=1000;2028=1000;3020=1000;10718=1000;10397=1025;2604=1000;1024=1000;88=1000;89=1000;263=1000;2141=1000;7402=1000;87=1000;" +
		"90=1000;10720=1000;7268=1000;2463=1000;2137=1000;789=1025;13815=1050;2468=1000;2609=1000;86=1000;243=1000;").split(";")) { int i = e.indexOf('='); MEASURED.put(Integer.valueOf(e.substring(0, i)), Integer.valueOf(e.substring(i + 1))); }
	}
	private final java.util.Set<Integer> measured = new java.util.HashSet<>();

	void seesBonus(int raw, int kind)
	{
		Integer b = MEASURED.get(raw);
		if (b != null && b == bonusFor(kind)) measured.add(kind); else measured.remove(kind);
	}

	boolean proven(int kind)
	{
		int[] seen = checks.get(kind);
		Proof mine = proofs.get(kind);
		if (measured.contains(kind) && (seen == null || seen[1] == 0) && (mine == null || !mine.bad) && !learned.containsKey(kind)) return true;
		Proof r = proofs.get(kind);
		int[] c = checks.get(kind);
		boolean zero = zero(kind);
		if (r == null || r.bad || c == null || r.of != c || c[1] != 0 || r.mod != bonusFor(kind) || learned.containsKey(kind) || !zero && !inTable(kind)) return false;
		if ((c[0] < TRUST_MATCHES || c[2] < TRUST_DAMAGE) && (r.hits < TRUST_MATCHES || r.dmg < TRUST_DAMAGE)) return false;
		for (int n : r.more) if (n < PROOFS) return false;
		return zero || r.lessHp >= PROOFS && r.lessSt >= PROOFS;
	}

	/** how well each healing clock (1 HP every 5 .. 100 ticks) explains the finished kills of one raw id (log). */
	static final class Regains
	{
		static final int FASTEST = 5, CLOCKS = QUIET_PERIOD - FASTEST + 1;
		final int max; final double[] fit = new double[CLOCKS];
		Regains(int max) { this.max = max; }

		/** k regains in n ticks: a clock of p gives n / p of them, or one more. */
		void add(int k, int n)
		{
			for (int i = 0; i < CLOCKS; i++)
			{
				int p = FASTEST + i, q = n / p, rest = n % p;
				fit[i] += Math.log(Math.max(1e-3, k == q ? (double) (p - rest) / p : k == q + 1 ? (double) rest / p : 0));
			}
		}
	}
	final Map<Integer, Regains> regains = new HashMap<>();

	private Regains regainsOf(Model m)
	{
		if (regains.size() >= 1000) regains.clear();
		Regains g = regains.get(m.raw);
		if (g == null || g.max != m.maxHp) regains.put(m.raw, g = new Regains(m.maxHp));
		return g;
	}

	/** Healing clocks measured in public recordings: the monster's exact name:ticks per HP. A name whose measured ids disagree is left out (skeleton, guard). */
	static final String CLOCKS =
		"aberrant spectre:5,abhorrent spectre:5,al kharid warrior:100,animated mithril armour:100,ankou:100,baby black dragon:20,baby blue dragon:20,baby red dragon:20,banshee:5,barbarian:100,basilisk:100,battle mage:100,big frog:100,big wolf:50,black demon:20,bloodveld:100,blue dragon:20,bronze dragon:20,cave crawler:5,chaos druid:100,cockatrice:100,crocodile:50,cyclops:100,dad:10,dagannoth:20,dust devil:100,earth warrior:100,fire giant:100,ghoul:90,giant bat:100,greater demon:20,green dragon:20,grizzly bear:100,harpie bug swarm:100,hellhound:50,hill giant:100,hobgoblin:100,ice giant:100,ice spider:100,ice warrior:100,icefiend:100,insatiable bloodveld:100,iorwerth archer:20,iorwerth warrior:20,iron dragon:20,jelly:100,kalphite worker:100,kurask:5,leech:100,lesser demon:20,minotaur:50,mithril dragon:20,moss giant:100,mountain troll:50,nezikchened:20,ogre:100,otherworldly being:100,possessed pickaxe:100,pyrefiend:100,pyrelord:100,rockslug:100,sand crab:100,scorpion:50,clock wyrm:5,sourhog:100,spiked turoth:5,suqah:50,turoth:100,warped jelly:100,werewolf:100,white knight:100,wolf:50,wyrm:100,zulrah:5";
	static final int SLACK = 2;                        // a measured clock may run this many ticks faster than its number
	static final Map<String, Integer> CLOCKED = clocks(CLOCKS);
	final Map<Integer, Integer> clockAt = new HashMap<>();                                          // raw id -> ticks per HP, for monsters seen
	final java.util.Set<Integer> misled = new java.util.TreeSet<>();                                // ids that outlived a DEAD of an added rule: none of them speaks for it again (saved with the stops)
	final java.util.Set<Integer> clockOff = new java.util.HashSet<>();                              // ids that did not keep to their clock (saved with the stops)

	static Map<String, Integer> clocks(String s)
	{
		Map<String, Integer> m = new HashMap<>();
		for (String c : s.split(",")) { int i = c.indexOf(':'); if (i > 0) m.put(c.substring(0, i), Integer.parseInt(c.substring(i + 1))); }
		return m;
	}

	void seesClock(int raw, String name)
	{
		Integer k = name == null ? null : CLOCKED.get(name.toLowerCase(java.util.Locale.ROOT).replace('\u00a0', ' '));
		if (k == null) k = CLOCKED.get("all");
		if (k != null) clockAt.put(raw, k);
	}

	int clockOf(int raw)
	{
		return clockOff.contains(raw) ? 0 : clockAt.getOrDefault(raw, 0);
	}

	void clockEnds(int raw, String why)
	{
		if (clockOff.size() >= 2000 || !clockOff.add(raw)) return;
		earlyStops.merge("clock " + why, 1, Integer::sum);
		onStop.run();
		if (debug) log.debug("KPDBG clock-off raw={} why={} t={}", raw, why, now);
	}

	/** Its clock is known, the position is not. Does one that fits every bar and the XP leave it alive when my last hit lands? */
	private boolean mayLive(Model m, int k)
	{
		if (!m.fresh) return true;
		int sum = 0, end = now;
		for (Pending p : m.pend)
		{
			sum += p.left;
			end = Math.max(end, landsAt(p));
		}
		int spare = sum - m.hp0();
		if (spare < 0) return true;
		if (m.t0 < 0) return false;                       // at full HP until my first hit lands
		boolean any = false;
		for (int p = Math.max(1, k - SLACK); p <= k; p++)
			for (int ph = 0; ph < p; ph++)
			{
				int from = Math.floorDiv(m.t0 - 1 - ph, p);
				boolean fits = true;
				for (int[] o : m.paid) fits &= Math.floorDiv(o[0] - ph, p) - from >= o[1];
				for (int[] o : m.back)
				{
					int n = Math.floorDiv(o[0] - ph, p) - from;
					if (n < o[1] || n - 1 > o[2] && o[2] < m.firstDmg) { fits = false; break; }      // the tick of the first wound may count or not; back at full HP it may have let regains go by
				}
				if (!fits) continue;
				any = true;
				if (Math.floorDiv(end - ph, p) - from > spare) return true;
			}
		if (!any && !m.turned) clockEnds(m.raw, "bars");     // (or its HP after the change of form was not what I took it for)
		return !any;
	}

	/** May it, by a clock that fits all that was seen, have more HP left than my hits in the air take? */
	private boolean clockDoubt(Model m)
	{
		int spare = -m.hp0();                              // it dies if it regains no more than this
		for (Pending p : m.pend) spare += p.left;
		long ask = ((long) now << 32 | (spare & 0xffff) << 8 | m.back.size()) + 1;       // asked again for every frame
		if (m.unsureFor != ask) { m.unsure = doubt(m, spare); m.unsureFor = ask; }
		return m.unsure;
	}

	private boolean doubt(Model m, int spare)
	{
		if (m.t0 < 0) return false;                       // not wounded yet: nothing regained
		int end = now;
		for (Pending p : m.pend) end = Math.max(end, landsAt(p));
		Regains g = regains.get(m.raw);
		double[] l = g == null || g.max != m.maxHp ? null : g.fit;
		double top = Double.NEGATIVE_INFINITY, all = 0, live = 0, sum = 0;
		if (l != null) for (double v : l) top = Math.max(top, v);
		for (int p = Regains.FASTEST; p < QUIET_PERIOD; p++) sum += 1.0 / p;
		for (int p = Regains.FASTEST; p <= QUIET_PERIOD; p++)
		{
			double w = (p == QUIET_PERIOD ? 0.5 : 0.5 / p / sum) / p * (l == null ? 1 : Math.exp(l[p - Regains.FASTEST] - top));
			for (int ph = 0; ph < p; ph++)
			{
				int from = Math.floorDiv(m.t0 - ph, p);
				boolean fits = true;
				for (int[] o : m.paid) fits &= Math.floorDiv(o[0] - ph, p) - Math.floorDiv(m.t0 - 1 - ph, p) >= o[1];
				for (int[] o : m.back)
				{
					int n = Math.floorDiv(o[0] - ph, p) - from;
					if (n < o[1] || n > o[2] && o[2] < m.firstDmg) { fits = false; break; }      // back at full HP it may have let regains go by
				}
				if (!fits) continue;
				all += w;
				if (Math.floorDiv(end - ph, p) - from > spare) live += w;
			}
		}
		return all == 0 || live * 1000 > all * DOUBT;       // no clock explains it: it regains in a way I do not know
	}

	/** The monsters I faced lately, with the tick. */
	private final java.util.IdentityHashMap<Object, Integer> faced = new java.util.IdentityHashMap<>();

	private Object faces;
	int turnedAt = Integer.MIN_VALUE / 2;                  // the last tick that ended with another monster, or none, before me than the tick before

	void face(Object a, int tick)
	{
		if (a != faces) { faces = a; turnedAt = tick; }
		if (a != null) faced.put(a, tick);
		faced.entrySet().removeIf(e -> { SafeCore.Life o = core.lives.get(e.getKey()); return tick - e.getValue() > FACED || o != null && o.ended; });
	}

	int wrongAt = Integer.MIN_VALUE / 2;                   // the last splat of mine that nothing booked on its monster explains

	/** Is every hit the count rests on still in the air? What was booked on this monster and no splat has shown yet must cover its HP. */
	private boolean baseless(Model m)
	{
		Due d = dues.get(m.idx);
		if (d == null || d.kind != m.npcId) return true;
		int air = 0;
		for (int[] h : d.hits) air += h[2];
		return air < Math.min(m.hp, d.max - d.dmg);
	}

	/** The last tick this hit can land. One that did not show when it had to gets its PENDING_TICKS again. */
	static final int SEEN_TIMES = 4;
	private final Map<Integer, Integer> onTimes = new HashMap<>();      // type -> exact hits of mine that landed to the tick; -1: one came later

	private final Map<Long, Integer> ways = new HashMap<>();              // way -> exact hits that landed to the tick, on any type (this session)

	/** What must have been on time before: a stranger's shot from my tile, another weapon's or one whose end moved is none of these. */
	private static long way(FlightCtx fc, int shot, int flight)
	{
		return fc == null || shot < -1 ? -1 : (((fc.weapon & 0xffffL) << 16 | shot & 0xffffL) << 8 | (shot < 0 ? 0 : fc.dist & 0xff)) << 8 | flight;
	}

	private boolean known(Pending x) { return x.raw >= 0 && onTimes.getOrDefault(x.raw, 0) >= SEEN_TIMES && ways.getOrDefault(x.way, 0) >= 1; }

	private boolean onTime(Pending x) { return x.land > settled && known(x); }

	/** An exact hit of mine landed: in the tick it was due? */
	private void arrived(Pending p, int amount, int tick)
	{
		if (p.raw < 0 || p.multi || !p.exact || amount != p.amount) return;
		int n = onTimes.getOrDefault(p.raw, 0);
		if (n >= 0) onTimes.put(p.raw, tick > p.land ? -1 : tick == p.land ? Math.min(n + 1, 99) : n);
		if (n >= 0 && tick > p.land) onStop.run();
		if (tick == p.land && p.way >= 0 && (ways.size() < 5000 || ways.containsKey(p.way))) ways.merge(p.way, 1, (a, b) -> Math.min(99, a + b));
	}

	private int landsAt(Pending x) { return onTime(x) ? x.land : x.tick + PENDING_TICKS; }

	/** The clock stories, asked with the true landing ticks. */
	boolean storySafe(Model m) { boolean was = near; near = true; boolean safe = clockSafe(m); near = was; return safe; }

	/** do the clock stories give it more than an even chance to outlive my hits (or explain nothing it did)? Then a listed clock alone is not enough. */
	private boolean likelyLives(Model m)
	{
		Tale t = tales.get(m.raw);
		if (t == null || m.odd) return false;
		int sum = 0, b = now;
		for (Pending x : m.pend) { sum += x.left; b = Math.max(b, landsAt(x)); }
		long ask = ((((now * 131L + sum) * 131L + b) * 131L + m.hp0()) * 131L + m.high.size()) * 131L + tells;     // asked again for every frame
		if (m.livesFor != ask) { m.lives = sum >= m.hp0() && outlives(m, t, sum, sum - m.hp0(), b, m.t0 >= 0 ? m.t0 : now) > .5; m.livesFor = ask; }
		return m.lives;
	}

	/** Exactly one hit of mine is in the air, read exactly, and it was made in this tick (or the DEAD it began is still up): no older hit that never fitted its splat is counted along. */
	private static boolean oneNow(Model m, int now)
	{
		Pending p = m.pend.size() == 1 ? m.pend.peekFirst() : null;
		return p != null && p.exact && !p.multi && p.left == p.amount && (p.tick == now || m.showing);
	}

	private final java.util.Set<Integer> outHealed = new java.util.HashSet<>();   // raw ids the strict core gave up this session because no healing it allows explained the fight

	/** Would the clock stories say so without the healing list's word? The listed rate at its ordinary starting weight: only what the fights have shown counts. */
	private boolean ownWord(Model m, int clock)
	{
		Tale t = tales.get(m.raw);
		if (t == null || m.odd || !m.fresh) return false;
		int sum = 0, b = now;
		for (Pending x : m.pend) { sum += x.left; b = Math.max(b, landsAt(x)); }
		long ask = ((((now * 131L + sum) * 131L + b) * 131L + m.hp0()) * 131L + m.high.size()) * 131L + tells;     // asked again for every frame
		if (m.ownFor == ask) return m.own2;
		m.ownFor = ask;
		Tale u = new Tale(null);
		u.share = t.share;
		for (int s = 0; s < 4; s++)
		{
			System.arraycopy(t.log[s], 0, u.log[s], 0, u.log[s].length);
			for (int i = 0; i < PERIODS.length; i++) if (PERIODS[i] == clock) u.log[s][i] -= Math.log(LISTED);
			u.pos[s] = t.pos[s];
		}
		return m.own2 = sum >= m.hp0() && outlives(m, u, sum, sum - m.hp0(), b, m.t0 >= 0 ? m.t0 : now) <= CLOCK_DOUBT;
	}

	/** A listed fast healer where the core gave up: one fresh hit, and the clock stories agree, with the list's word and without it. If the type had no story yet, none stays behind: this kill may still refute the list. */
	private boolean opened(Model m, int clock)
	{
		if (!oneNow(m, now)) return false;
		boolean had = tales.containsKey(m.raw), safe = storySafe(m) && ownWord(m, clock);
		if (!had) tales.remove(m.raw);
		return safe;
	}

	/*
	 * IMPOSSIBLE DAMAGE. On a monster with negative flat armour every melee or Ranged hit that succeeds deals that much more, so the smallest damages can not be rolled; the leaf-bladed battleaxe multiplies the
	 * roll itself on turoth and kurask, so some damages never come out. XP for such a damage means it was cut to the HP the monster had left and the roll was larger: it dies of that hit, a heal in flight or not.
	 * 1,757 of 1,757 in the known recordings. Only what was measured there is listed.
	 */
	private static final int AXE = 20727;
	private final java.util.Set<Integer> cutOff = new java.util.TreeSet<>();             // the laws a monster has disproved by living on (saved with the stops)
	/** Which law speaks for monsters of this name: 1, 2 the flat armour of Loar Shades and otherworldly beings, 3 the axe, 0 none. */
	static int law(String name) { return "Loar Shade".equals(name) ? 1 : armour(name) > 0 ? 2 : leafy(name) ? 3 : 0; }
	private static int armour(String name) { return "Loar Shade".equals(name) ? 3 : "Otherworldly being".equalsIgnoreCase(name) ? 2 : 0; }
	private static boolean leafy(String name) { return name != null && (name.equalsIgnoreCase("Turoth") || name.equalsIgnoreCase("Kurask") || name.equalsIgnoreCase("Spiked Turoth")); }

	static boolean impossible(String name, int weapon, int damage)
	{
		if (damage <= 0) return false;
		if (damage <= armour(name)) return true;
		if (weapon != AXE || !leafy(name) || damage > 40) return false;      // (no larger one was ever seen)
		for (int roll = damage * 40 / 47; roll * 47 / 40 <= damage; roll++) if (roll * 47 / 40 == damage) return false;
		return true;
	}

	/** My one hit in the air was paid for a damage it can not have rolled: it was cut to the last HP. */
	private boolean cut(int idx, Model m)
	{
		int law = law(called.get(m.raw));
		if (law == 0 || cutOff.contains(law) || !oneNow(m, now)) return false;
		Pending p = m.pend.peekFirst();
		if (p.voided || p.over || p.turned || p.sec == null || p.fc == null || p.sec.cannon || p.sec.maxed || p.sec.multiHit || p.sec.deltas[StyleXp.MAG] != 0) return false;
		StyleXp.Reading own = StyleXp.read(p.sec, p.mod);                          // a stray Hitpoints XP does not touch the style's
		return own.ok != null && own.lo == p.amount && own.hi == p.amount && impossible(called.get(m.raw), p.fc.swapped ? -1 : p.fc.weapon, p.amount) && p.hi == p.amount && m.hp0() <= p.amount
			&& (faced.size() <= 1 || m.showing) && now - wrongAt > PENDING_TICKS && !landed(m) && !baseless(m) && !coreVeto(idx);
	}

	/** The early DEAD, and the one where the core gave up. */
	private boolean counted(int idx, Model m)
	{
		if (m == null || !extra() || m.maxHp <= SMALL || regenDefault <= 1 || modeFor(m.npcId) != BALANCED || raidOnlyCore || !boundOk(idx) || m.unreliable || m.zeroBar || m.healed || m.pend.isEmpty() || m.predicted() > 0 || m.doubt || m.doubtful()
			|| m.maxHp >= BIG && m.seenOk * 5 < m.maxHp || earlyOff.contains(m.raw) || misled.contains(m.raw) || noPredict(m.npcId) || holding(m.npcId) || sessionUntrusted.containsKey(m.npcId)) return false;
		boolean own = checked(m.npcId);
		m.byCut = (own || proven(m.npcId)) && cut(idx, m);
		if (m.byCut) return true;
		int clock = clockOf(m.raw);
		Object a = coreActorAt(idx);
		SafeCore.Life life = a == null ? null : core.lives.get(a);
		// "recert": the core had assumed 100 ticks and met a faster heal. Where the list says so, that heal was expected; the clock stories have to agree then
		boolean expected = clock > 0 && clock < regenDefault && (life == null ? outHealed.contains(m.raw) : "recert".equals(life.broken));     // (no life at all: the core has given the type up for the same reason)
		if (life == null && !expected || life != null && (life.ended || life.broken != null && !expected) || (own ? clock == 0 && life.collapses == 0 : !proven(m.npcId)) || certHealer(m.raw)) return false;
		// where a faster clock was measured, 1.0.1's 100 ticks are expected to fail
		if ((clock == 0 || clock >= regenDefault) && (safeBad.contains(m.raw) || certPeriod(m.raw) != regenDefault)) return false;
		HpInfo h = hpInfo.get(m.raw);
		if (h != null && h.broken) return false;
		int sum = 0, b = now;
		for (Pending p : m.pend) { if (p.multi || p.voided || p.over || p.turned) return false; sum += p.left; b = Math.max(b, landsAt(p)); }
		if (clock > 0) return (faced.size() <= 1 || m.showing) && now - wrongAt > PENDING_TICKS && !landed(m) && !baseless(m) && !coreVeto(idx) && (!expected && !mayLive(m, clock) && (m.showing || !likelyLives(m)) || (expected ? opened(m, clock) : storySafe(m)));
		int per = own ? regenDefault : SOFT, u = upper(m, b, per);
		// upper() starts again from every health bar (30 steps: a little too high). Counted from full HP it is often sharper: all damage seen, and at most 1 HP per clock since the first wound
		if (m.fresh && m.t0 >= 0) u = Math.min(u, m.hp0() + (b - m.t0) / per + 1);
		if (faced.size() > 1 && !m.showing || now - wrongAt <= PENDING_TICKS || landed(m) || baseless(m) || coreVeto(idx)) return false;
		if (storySafe(m)) return true;
		if (sum < (m.pend.size() == 1 ? Math.min(m.maxHp, u) : u)) return false;
		if (m.showing || !clockDoubt(m)) return true;
		nDoubt++;
		return false;
	}

	static final String SAVED_E1 = "e1;";

	String saveEarlyOff()
	{
		StringBuilder sb = new StringBuilder(SAVED_E1);
		for (int r : new java.util.TreeSet<>(earlyOff)) sb.append(r).append(';');
		for (int r : new java.util.TreeSet<>(clockOff)) sb.append('-').append(r).append(';');
		for (int r : misled) sb.append('~').append(r).append(';');
		for (int l : cutOff) sb.append('^').append(l).append(';');
		for (Map.Entry<Integer, Integer> e : new java.util.TreeMap<>(onTimes).entrySet()) if (e.getValue() < 0) sb.append('+').append(e.getKey()).append(';');
		return sb.toString();
	}

	void loadEarlyOff(String s)
	{
		earlyOff.clear(); clockOff.clear(); misled.clear(); cutOff.clear();
		joinEarlyOff(s);
	}

	/** the stops of a saved list on top of those known now. */
	void joinEarlyOff(String s)
	{
		if (s == null || !s.startsWith(SAVED_E1)) return;
		for (String e : s.substring(SAVED_E1.length()).split(";"))
		{
			if (e.isEmpty() || earlyOff.size() >= 2000) continue;
			if (e.charAt(0) == '^') { try { cutOff.add(Integer.parseInt(e.substring(1))); } catch (NumberFormatException ignored) { } continue; }
			if (e.charAt(0) == '~') { try { misled.add(Integer.parseInt(e.substring(1))); } catch (NumberFormatException ignored) { } continue; }
			try { int r = Integer.parseInt(e); if (e.charAt(0) == '+') onTimes.put(r, -1); else if (r < 0) clockOff.add(-r); else earlyOff.add(r); } catch (NumberFormatException ignored) { }
		}
	}

	boolean checked(int npcId)
	{
		if (trusted.containsKey(npcId)) return true;
		int[] c = checks.get(npcId);
		if (c == null || c[1] != 0) return false;
		int[] b = need(npcId);
		return c[0] >= b[0] && c[2] >= b[1] && c[3] >= b[2];
	}

	/**
	 * How far a kind is from its bar, for the "3/8" next to the HP: {done, of}. of = the exact hits plus the proofs
	 * the kind needs (6 + 2 for the 1.0 guess, 4 + 2 for a table or learned bonus, 5 for a low monster); done = the
	 * hits and proofs it has, each capped at its need. It stays below "of" until checked() really says yes (damage
	 * still short, for instance), so it never shows full without the DEAD mark. null = already trusted;
	 * {-1, of} = blocked by a miss (shown as "?").
	 */
	int[] progress(int npcId)
	{
		if (checked(npcId) || noPredict(npcId)) return null;
		int[] b = need(npcId), c = checks.get(npcId);
		int of = b[0] + b[2];
		if (c == null) return new int[]{0, of};
		if (c[1] != 0) return new int[]{-1, of};
		int done = Math.min(c[0], b[0]) + Math.min(c[3], b[2]);
		return new int[]{Math.min(done, of - 1), of};
	}

	void resetChain()
	{
		decoder.reset();
		down.reset();
		for (Decoder a : alts) a.reset();
	}

	/** Every damage some higher-bonus chain allows for the last drop; null if a list was cut short (tiny bonuses). */
	int[] altOptions()
	{
		int n = 0;
		for (Decoder a : alts)
		{
			if (a.optN >= a.optD.length) return null;
			n += a.optN;
		}
		int[] o = new int[n];
		n = 0;
		for (Decoder a : alts) { System.arraycopy(a.optD, 0, o, n, a.optN); n += a.optN; }
		return o;
	}

	/** D4: the "Learn unknown XP bonuses" setting, applied at once. Off also stops the learners already running. */
	void setLearn(boolean on)
	{
		learn = on;
		if (!on) { learners.clear(); learnFrom.clear(); }
	}

	Model model(int idx, int npcId, int maxHp, int startHp)
	{
		Model m = models.get(idx);
		if (m != null && m.npcId == npcId) return m;
		if (maxHp <= 0) return null;
		m = new Model(npcId, maxHp, Math.max(0, Math.min(maxHp, startHp)));
		m.idx = idx;
		m.raw = rawIds.getOrDefault(idx, npcId);
		m.born = now; m.aTick = now;
		m.fresh = m.base >= maxHp;                    // at full HP when first seen (an assumption the bar may correct)
		goOn(m, startHp);
		models.put(idx, m);
		final Model fm = m;
		clk(() -> clock.newFight(fm, idx));
		if (debug) log.debug("KPDBG new npc={} maxHp={} idx={} startHp={} bonus={} checked={}", npcId, maxHp, idx, startHp, bonusFor(npcId), checked(npcId));
		return m;
	}

	/**
	 * TURNS: these change their form when somebody first hits them (villagers into werewolves, Loar Shadows, wyrms), and the new form has its own full HP less the damage so far:
	 * so the game's own numbers said in 5,435 of 6,018 changes to the point, and in 242 more with one HP regained.
	 */
	private static final java.util.Set<String> TURNS = new java.util.HashSet<>(java.util.Arrays.asList("Werewolf", "Loar Shade", "Wyrm"));
	static final int TURN_TICKS = 3;                               // from the first wound to the change
	private final Map<Integer, int[]> before = new HashMap<>();    // its number -> {tick of the change, damage before it, tick of the first damage, damage in that tick, its new id}

	/** It is about to be the monster `name`. Called before its old model goes. */
	void turning(int idx, int id, String name)
	{
		before.remove(idx);
		if (!plus || name == null || !TURNS.contains(name)) return;
		Model o = models.get(idx);
		if (o == null) before.put(idx, new int[]{now, 0, -1, 0, id});      // nobody ever hit the form before: any splat would have made a model
		else if (o.fresh && !o.unreliable && !o.healed && !o.deadSeen && (o.t0 < 0 || now - o.t0 <= TURN_TICKS)) before.put(idx, new int[]{now, o.dmgSum, o.t0, o.firstDmg, id});
	}

	/** Its life goes on in the new form, if the bar (startHp: its top, the splat of the moment added) does not say otherwise. */
	private void goOn(Model m, int startHp)
	{
		int[] b = before.remove(m.idx);
		int left = b == null ? 0 : m.maxHp - b[1];
		if (left <= 0 || m.raw != b[4] || b[0] > now || now - b[0] > 100 || startHp < left || startHp - left > m.maxHp / 29 + 2) return;
		m.turned = b[1] > 0; m.base = m.maxHp; m.fresh = true; m.hp = left; m.dmgSum = m.aDmg = b[1]; m.aU = Math.max(left, startHp);
		if (b[1] > 0) { m.t0 = b[2]; m.firstDmg = b[3]; m.seen = b[1]; }
	}

	void remove(int idx) { remove(idx, now); }

	void remove(int idx, int tick)
	{
		Model m = models.remove(idx);
		risen.remove(idx);
		dues.remove(idx);                                // whatever was booked on it goes with it
		rawIds.remove(idx);
		hitActor.remove(idx);
		thrallWins.remove(idx);
		clk(() -> clock.gone(m, idx, tick));
		if (m == null) return;
		if (debug) log.debug("KPDBG gone npc={} idx={} t={}", m.npcId, idx, tick);
		// the monster is gone, no later splat can show the pairing was off: held verdicts are judged now
		for (Pending h : m.held) { why = "gone-" + h.holdWhy; resolve(m, h, -1); }
		if (!m.held.isEmpty()) maybeTrust(m.npcId);
	}

	/**
	 * A new session (login screen, world hop, plugin switched off): forgets the fights, and keeps exactly what a
	 * restart keeps, the clean progress saveProgress() stores. It once used to empty the progress too,
	 * and the next exact hit then saved the emptied list over the stored one, so every logout or hop threw away all
	 * counts short of the bar, also the ones loaded at the start.
	 */
	void clear()
	{
		String keep = saveProgress();
		clk(() -> { for (Model m : models.values()) clock.gone(m, m.idx, now); clock.session(); });
		models.clear(); dues.clear(); before.clear(); risen.clear(); wrongAt = Integer.MIN_VALUE / 2; settled = astray = Integer.MIN_VALUE; learners.clear(); learnFrom.clear(); checks.clear(); learned.clear(); resetChain(); rawIds.clear();
		core.loading(); coreInfo.clear(); hitActor.clear(); faced.clear();
		thrallWins.clear(); reflects.clear();
		// (fixes): the tick count may start over (a new session): a model made before the first tick()
		// must not anchor at the old session's tick (upper() then counted no regen at all: found in the 11-30 log)
		now = -1;
		loadProgress(keep);   // hpInfo is kept (what a monster id's HP does does not change with the session)
		if (debug) log.debug("KPDBG session");
	}

	/*
	 * (features, item 4; Kill Shot's saveTenths / loadTenths, BSD-2): the hidden Hitpoints tenths kept over a
	 * logout or world hop, with the Hitpoints XP total they belong to and the kind and bonus the chain was read under
	 * (the chain only carries over to the same kind at the same bonus, see xp()). Loaded only if the total is exactly
	 * the same (no XP came meanwhile): else unknown, as before. The higher / lower bonus chains (proofs) start over,
	 * which only delays proofs. "" = nothing worth keeping.
	 */
	static final String SAVED_T1 = "t1;";

	String saveTenths(int hpTotal)
	{
		if (hpTotal <= 0 || lastMod <= 0 || lastKind == Integer.MIN_VALUE || decoder.mask == Decoder.ALL || decoder.mask == 0) return "";
		return SAVED_T1 + hpTotal + ":" + decoder.mask + ":" + lastKind + ":" + lastMod;
	}

	/** true = the saved tenths were taken (see saveTenths). A damaged or stale value is ignored. */
	boolean loadTenths(String saved, int hpTotal)
	{
		if (saved == null || !saved.startsWith(SAVED_T1) || hpTotal <= 0) return false;
		try
		{
			String[] f = saved.substring(SAVED_T1.length()).split(":");
			if (f.length != 4) return false;
			int total = Integer.parseInt(f[0]), mask = Integer.parseInt(f[1]), kind = Integer.parseInt(f[2]), mod = Integer.parseInt(f[3]);
			if (total != hpTotal || mask <= 0 || (mask & ~Decoder.ALL) != 0 || mod <= 0 || mod > 10000) return false;
			resetChain();
			decoder.mask = mask; lastKind = kind; lastMod = mod;
			if (debug) log.debug("KPDBG tenths-load total={} mask={} kind={} mod={}", total, Integer.toBinaryString(mask), kind, mod);
			return true;
		}
		catch (NumberFormatException e) { return false; }
	}

	/** D3: forget everything about one kind (trusted bonus, learned bonus, checks, learner). */
	boolean forget(int npcId)
	{
		boolean had = trusted.remove(npcId) != null | learned.remove(npcId) != null | checks.remove(npcId) != null
			| learners.remove(npcId) != null | sessionUntrusted.remove(npcId) != null;
		learnFrom.remove(npcId); restarts.remove(npcId); exhausted.remove(npcId);
		had |= recovery.remove(npcId) != null;
		resetChain();
		forgetFights(npcId, null);                         // (item 10)
		return had;
	}

	/** D3: forget every kind. The fights on screen keep their HP tracking. */
	void forgetAll()
	{
		trusted.clear(); learned.clear(); checks.clear(); learners.clear(); learnFrom.clear(); restarts.clear(); exhausted.clear(); resetChain();
		hpInfo.clear();
		prior.clear();
		earlyOff.clear(); clockOff.clear(); misled.clear(); cutOff.clear(); tales.clear(); Arrays.fill(told, 0); tells++; biggest.clear(); ways.clear(); onTimes.clear(); if (clock != null) { clock.rests.clear(); for (HealClock.Chain c : clock.chains.values()) c.pos = c.pos2 = null; }
		outlived.clear(); zeroOff.clear(); regains.clear(); proofs.clear();
		recovery.clear();
		if (clock != null) clock.forgetOwn(null);       // Balanced's clock record goes with it
		sessionUntrusted.clear();                         // (item 10)
		forgetFights(null, null);
	}

	/**
	 * (fixes, item 10): what a reset forgot must not come back from the fights on screen: their hits in flight
	 * give no verdicts (voided) and their kills no HP or clock evidence (forgotten). kind / raw null = every fight.
	 */
	void forgetFights(Integer kind, Integer raw)
	{
		coreWithdraw(kind, raw);                       // release review: the core's lives read under the old premise too
		for (Model m : models.values())
		{
			if (kind != null && m.npcId != kind || raw != null && m.raw != raw) continue;
			m.forgotten = true;
			for (Pending x : m.pend) x.voided = true;
			for (Pending x : m.wait) x.voided = true;
			for (Pending x : m.held) x.voided = true;
			for (Pending x : m.limbo) x.voided = true;
		}
	}

	/**
	 * a Hitpoints XP drop that cannot be put on one monster (no target, target just changed, a special attack,
	 * an area attack in multi-way combat, 200M XP, a league or Deadman world). Nothing is queued and the hidden
	 * tenths start over: the drop moved them by an amount read under a bonus that may not be the right one.
	 */
	final java.util.Map<String, Integer> nSkip = new java.util.TreeMap<>();   // tests, by reason

	void skip(int delta, int tick, String why, int tgt)
	{
		if (nSkip.size() < 64) nSkip.merge(why, 1, Integer::sum);
		resetChain();
		lastKind = Integer.MIN_VALUE;
		lastMod = -1;
		if (debug) log.debug("KPDBG skip delta={} why={} tgt={} t={}", delta, why, tgt, tick);
	}

	boolean knows(int npcId)
	{
		return trusted.containsKey(npcId) || learned.containsKey(npcId) || checks.containsKey(npcId) || learners.containsKey(npcId);
	}

	/**
	 * A Hitpoints XP drop. npcId &lt; 0 = not attacking an NPC. predict = false for area attacks or raids: the
	 * drop still moves the hidden tenths, but no hit is queued.
	 */
	/** the predicted hit splat's number for the last xp() call (-1: none). */
	int lastLikely = -1;

	/**
	 * The most likely damage in lo..hi of a decoded drop: the one the most hidden tenths before the drop lead to (each
	 * equally likely; optMask = the tenths after it, one per tenth before it); a tie shows the lower number.
	 */
	static int likely(int[] optD, int[] optMask, int n, int lo, int hi)
	{
		int best = lo, bc = -1;
		for (int i = 0; i < n; i++)
		{
			if (optD[i] < lo || optD[i] > hi) continue;
			int c = Integer.bitCount(optMask[i]);
			if (c > bc || c == bc && optD[i] < best) { bc = c; best = optD[i]; }
		}
		return best;
	}

	/** HealClock mode: the attack behind the next xp() call (the plugin sets it just before; xp() always takes it). */
	FlightCtx nextFlight;
	/** (item 1): the combat-skill XP behind the next xp() call (the plugin sets it just before; always taken). */
	StyleXp.Input nextSec;
	/** Ticks until the shot behind the next xp() call lands (0: no shot). */
	int nextLand, nextShot = -1;                       // and that shot's id, -1: none seen, -2: more than one
	boolean nextForeign;

	void xp(int delta, int idx, int npcId, int maxHp, int startHp, boolean multi, boolean predict, int tick)
	{
		lastLikely = -1;                                // set below only when this drop reads a damage
		FlightCtx fc = nextFlight;
		nextFlight = null;
		StyleXp.Input sec = nextSec;
		nextSec = null;
		int land = nextLand, shot = nextShot;
		nextLand = 0; nextShot = -1;
		boolean foreign = nextForeign;
		nextForeign = false;
		now = Math.max(now, tick);
		if (npcId >= 0 && noPredict(npcId))
		{
			// no prediction for this kind. Its drop moved the hidden tenths by an amount nothing can read: start over.
			skip(delta, tick, "nopredict", idx);
			if (maxHp > 0) model(idx, npcId, maxHp, startHp);     // its HP still shows (from splats, grey)
			return;
		}
		int mod = npcId < 0 ? 1000 : bonusFor(npcId);
		// The hidden tenths only carry over from drops read with a checked bonus (or the same bonus): a chain read
		// with a wrong bonus would leave the decoder sure of the wrong tenths, and then it could guess too high.
		// Since the chain never crosses to another monster type, checked or not: a bonus can pass its
		// checks and still be a step off (small hits fit several bonuses; a hidden +0.025 barely shows), and its
		// tenths then spoiled the next monster's decodes (the simulator: early marks on goblins and 50 HP monsters).
		if (mod != lastMod || npcId != lastKind) resetChain();
		lastKind = npcId;
		boolean fresh = decoder.mask == Decoder.ALL;      // item 1 bookkeeping: read right after a reset
		int[] r = decoder.decode(delta, mod, multi ? 3 : 0);
		lastRead = r;
		if (r == null) nMisfit++;                          // (item 3): no hidden tenth fitted: reset
		for (int i = 0; i < alts.length; i++)
			alts[i].decode(delta, mod + ALT_STEPS[i], multi ? 3 : 0);   // null there = that bonus can't explain the chain
		down.decode(delta, Math.max(1, mod - DOWN_STEP), multi ? 3 : 0);
		lastMod = mod;
		int[] hpRead = r;
		if (sec != null && r != null && npcId >= 0 && predict && !multi)
		{
			r = second(sec, mod, r, delta, idx, tick);
			if (r == null)
			{
				// the combat XP fits a damage, but none the Hitpoints XP allows: one of them is not (only) this hit's
				// (foreign XP that passed the gates). Use neither: nothing queued, the tenths start over.
				lastRead = null;
				skip(delta, tick, "second", idx);
				return;
			}
			lastRead = r;
		}
		if (npcId >= 0 && predict && !multi && hpRead != null)
		{
			if (fresh) { nFresh++; if (hpRead[0] == hpRead[1]) nFreshExactHp++; if (r[0] == r[1]) nFreshExact++; }
			else { nSteady++; if (hpRead[0] == hpRead[1]) nSteadyExactHp++; if (r[0] == r[1]) nSteadyExact++; }
		}
		// (predicted hit splat): ONE number, the exact one or the most likely (never a range)
		int likelyNow = r == null ? -1 : r[0] == r[1] ? r[0] : likely(decoder.optD, decoder.optMask, decoder.optN, r[0], r[1]);
		if (debug && npcId >= 0) log.debug("KPDBG xp npc={} delta={} idx={} mod={} dmg={} predict={} multi={} max={} start={} table={} t={}", npcId, delta, idx, mod,
			r == null ? "?" : r[0] + ".." + r[1], predict, multi, maxHp, startHp, tableBonus(npcId) == null ? "g" : tableBonus(npcId), tick);
		if (r == null || npcId < 0 || !predict) return;
		Model m = model(idx, npcId, maxHp, startHp);
		if (m == null || m.unreliable) return;
		// (fixes, item 2): the game caps the XP at the HP when the attack is decided, so a reading whose
		// lowest damage is above the most HP the target can have now is not (only) my hit on it (a lamp, a book, a
		// quest reward while fighting): nothing is queued and the hidden tenths start over
		// (splats landing this tick may come before the XP in the same tick: their damage was still there at decision)
		if (tick == now && r[0] > Math.min(m.maxHp, upper(m, now) + (m.dmgTick == now ? m.dmgSum - m.dmgTickStart : 0)))
		{
			skip(delta, tick, "above-hp", idx);
			return;
		}
		lastLikely = likelyNow;                         // a drop that is queued on its target: its splat
		m.foreign |= foreign;
		// A hit that only saw smaller splats and is 4+ ticks old leaves the queue when the next hit comes, so the splats
		// after it pair with the right hits (a reading too high, from a wrong bonus, would block the queue: the learner
		// then got the wrong samples). it is no longer judged here (that was most false "?" with long flights,
		// Tumeken's shadow + a thrall): it waits in limbo for its own splat, and only its timeout makes it a miss.
		for (Pending old : m.pend.toArray(new Pending[0]))
			if (old.sawSmaller && old.got == 0 && !old.multi && tick - old.tick >= 4)
			{
				m.pend.remove(old);
				m.limbo.add(old);
				done(m, old, old.tick + PENDING_TICKS);   // its real splat may still come: judge the mark only after that
				if (debug) log.debug("KPDBG limbo npc={} idx={} read={} smaller={} t={}", m.npcId, m.idx, old.amount, old.bestSmaller, tick);
			}
		// (item 1): amount / hi carry the second reading (the HP shown, marks, pairing); exact stays the
		// Hitpoints XP's own, so every verdict (match, miss, hold, the learner) is what it was without the second
		// reading. Exact by narrowing made capped killing splats (another hit took the HP first: the splat shows less
		// than the damage the XP was given for) into misses with the right bonus, where the Hitpoints range's low end
		// had matched them: in the simulator, misses with the right bonus 188 -> 245. Both sides stay as before (a one-sided excuse would let a
		// wrong bonus be trusted, see stray()).
		Pending p = new Pending(r[0], delta, decoder.seq, hpRead == null ? r[0] == r[1] : hpRead[0] == hpRead[1], multi, tick);
		p.narrowed = hpRead != null && r[0] == r[1] && hpRead[0] != hpRead[1];
		p.sec = sec;
		p.over = r[0] > Math.min(m.maxHp, upper(m, now, SOFT) + (m.dmgTick == now ? m.dmgSum - m.dmgTickStart : 0));      // the game caps the XP at the HP left: this hit was on another monster
		p.turned = tick - turnedAt <= 1;                   // it may have been meant for the monster before
		if (!multi && !p.over && r[0] > m.hp0() && m.paid.size() < 50) m.paid.add(new int[]{tick, r[0] - m.hp0()});
		p.alt = altOptions(); p.mod = mod; p.strays = m.strays; p.hi = r[1];
		p.altDown = down.optN >= down.optD.length ? null : Arrays.copyOf(down.optD, down.optN);
		p.fc = fc;
		if (!multi && (land > 0 || melee(sec))) { p.land = tick + Math.min(PENDING_TICKS, Math.max(1, land)); p.raw = m.raw; p.way = way(fc, shot, p.land - tick); }
		if (m.thrallTick == tick && m.thrallAmt > 0)
		{
			// regen2: a splat labelled my thrall's this tick may have been this hit's own (its splat came first): it
			// goes back to being a stray, as before labelling, and this hit may take it
			int a = m.thrallAmt;
			m.thrallAmt = 0; nThrallBack++;
			stray(m, a, tick);
			if (debug) log.debug("KPDBG thrall-back npc={} idx={} amount={} t={}", m.npcId, m.idx, a, tick);
		}
		if (m.reflTick == tick && m.reflAmt > 0)
		{
			// item 6: the same for a splat labelled recoil / Vengeance this tick (it may have been this hit's own)
			int a = m.reflAmt;
			m.reflAmt = 0; nReflectBack++;
			stray(m, a, tick);
			if (debug) log.debug("KPDBG reflect-back npc={} idx={} amount={} t={}", m.npcId, m.idx, a, tick);
		}
		if (m.strayTick == tick && m.stray > 0)
		{
			// its splat may have come first, this same tick: don't take the damage off twice
			int take = Math.min(m.stray, p.left);
			m.stray -= take; p.left -= take; p.got += take; p.strayTaken = take; p.learnable = false;
			if (p.left == 0) { m.last = p; m.lastTick = tick; why = "straytake"; resolve(m, p, p.got); audit(); return; }
		}
		m.pend.add(p);
		if (!multi && r[0] == r[1] && fc != null && (biggest.size() < 1000 || biggest.containsKey(tool(fc, m.raw)))) biggest.merge(tool(fc, m.raw), r[0], Math::max);   // CLOCK STORIES
		m.lastQueued = tick;
		audit();
	}

	/*
	 * (features, item 1): the second reading (StyleXp) against this drop's Hitpoints options. Real-log rates
	 * (one skill, powered staff accurate and defensive): the options it rules out go, the hidden tenths with them
	 * (one left = confirm()); none left = abstain (null: the caller uses neither reading). Wiki-only rates (controlled,
	 * longrange, defensive casting, salamanders) only narrow this hit's reading, never the tenths, and never abstain
	 * (a wrong wiki rate must not outlive the hit). Every reading writes a "sec" line to the detail log, so later real
	 * logs can confirm the wiki rates.
	 */
	int nSecUsed, nSecNarrow, nSecExact, nSecLowUp, nSecAbstain, nSecWikiContra, nSecNone;
	int nMisfit;
	int nFresh, nFreshExactHp, nFreshExact, nSteady, nSteadyExactHp, nSteadyExact;
	final Map<String, Integer> secWhy = new java.util.TreeMap<>();

	int[] second(StyleXp.Input in, int mod, int[] r, int delta, int idx, int tick)
	{
		StyleXp.Reading sr = StyleXp.read(in, mod);
		if (sr.ok == null || decoder.optN >= decoder.optD.length)
		{
			String w = sr.ok == null ? sr.why : "cut";
			nSecNone++;
			if (secWhy.size() < 32) secWhy.merge(w, 1, Integer::sum);
			if (debug) log.debug("KPDBG sec why={} split={} deltas={} delta={} idx={} mod={} hp={}..{} t={}", w, sr.split,
				in.deltas == null ? "-" : Arrays.toString(in.deltas), delta, idx, mod, r[0], r[1], tick);
			return r;
		}
		nSecUsed++;
		int keep = 0, lo = Integer.MAX_VALUE, hi = -1, n = 0;
		for (int i = 0; i < decoder.optN; i++)
			if (sr.allows(decoder.optD[i])) { n++; keep |= decoder.optMask[i]; lo = Math.min(lo, decoder.optD[i]); hi = Math.max(hi, decoder.optD[i]); }
		String res;
		int[] out = r;
		// none left: abstain (use neither, the tenths start over), a wiki-only rate too (review it would also
		// be the one sign of tenths cut wrong by an earlier reading); its count shows how often a wiki rate disagrees
		if (n == 0) { if (sr.wiki) nSecWikiContra++; nSecAbstain++; res = sr.wiki ? "contra-wiki" : "abstain"; out = null; }
		else if (n == decoder.optN) res = "same";
		else
		{
			if (!sr.wiki) decoder.mask = keep;               // one option left = decoder.confirm()
			nSecNarrow++;
			if (lo == hi && r[0] != r[1]) nSecExact++;
			if (lo > r[0]) nSecLowUp++;
			res = sr.wiki ? "narrow-wiki" : "narrow";
			out = new int[]{lo, hi};
		}
		if (debug) log.debug("KPDBG sec why=ok split={} wiki={} deltas={} delta={} idx={} mod={} hp={}..{} sec={}..{} n={} res={} t={}", sr.split, sr.wiki,
			Arrays.toString(in.deltas), delta, idx, mod, r[0], r[1], sr.lo, sr.hi, sr.n, res, tick);
		return out;
	}

	boolean debug;

	void splat(int idx, int npcId, int maxHp, int startHp, int type, int amount, boolean mine, int tick)
	{
		splat(idx, npcId, maxHp, startHp, type, amount, mine, tick, -1, -1);
	}

	/** ratio, scale: the health bar as the splat came (detail log only). */
	void splat(int idx, int npcId, int maxHp, int startHp, int type, int amount, boolean mineIn, int tick, int ratio, int scale)
	{
		dueSplat(idx, npcId, maxHp, type, amount, mineIn, tick);
		boolean mine = mineIn;
		now = Math.max(now, tick);
		Model m = model(idx, npcId, maxHp, startHp);
		if (m == null) return;
		m.anySplat = tick;                             // regen2: any splat (a miss or heal too) comes with a fresh bar
		if (amount > 0 && Hits.isDamage(type)) { Integer form = risen.remove(idx); if (form != null) phases.add(form); }
		// regen2 THRALL: a splat of mine of 0-3 while my thrall's hit is due is labelled the thrall's (see THRALL)
		boolean thrall = mine && type != 6 && amount <= THRALL_MAX && thrallLabel(m, idx, amount, tick, Hits.isDamage(type) && Hits.isMyHitType(type));
		if (thrall) mine = false;
		// (item 6): a splat of mine the size of the recoil / Vengeance a hit I took last tick sends back
		boolean refl = mine && type != 6 && amount > 0 && Hits.isDamage(type) && Hits.isMyHitType(type) && reflectLabel(m, amount, tick);
		if (refl) { mine = false; thrall = true; }      // from here on treated exactly as a labelled thrall splat
		if (type == 6)
		{
			m.hp = Math.min(m.maxHp, m.hp + amount);
			// it heals in ways no plugin can foresee (a heal may land while my killing hit flies): never marked
			// again unless the hits cover its max HP. The first heal a kind ever shows can't be foreseen (README).
			m.healSum += amount; m.healed = true;
			hp(m.raw).heals++;
			onHpInfo.run();
			if (debug) log.debug("KPDBG healer npc={} raw={} idx={} amount={} t={}", npcId, m.raw, idx, amount, tick);
		}
		else if (Hits.isDamage(type) && amount > 0)
		{
			m.hp -= amount; m.seen += amount;
			if (m.dmgTick != tick) { m.dmgTick = tick; m.dmgTickStart = m.dmgSum; }   // item 2
			m.dmgSum += amount; m.lastSplat = tick;
			if (m.t0 < 0) m.t0 = tick;
			if (tick == m.t0) m.firstDmg += amount;
			boolean mineHit = mine && Hits.isMyHitType(type);
			clk(() -> clock.splat(m, amount, mineHit, tick));
		}
		Pending p = m.pend.peek();
		if (debug) log.debug("KPDBG splat npc={} amount={} idx={} type={} mine={} hpNow={} expect={} ratio={} scale={} t={}", npcId, amount, idx, type, mine,
			m.hp, p == null ? "none" : p.left + (p.exact ? "x" : "?"), ratio, scale, tick);
		// regen2: a splat labelled my thrall's after the marked hit landed still shows the monster alive below)
		if (thrall && m.markLast != null && !m.earlyDone && !m.deadSeen && m.markDone >= 0 && tick > m.markDone) early(m, "splat", ratio, tick);
		if (thrall) if (m.addLast != null && !m.deadSeen && m.addDone >= 0 && tick > m.addDone) addedWrong(m, tick);
		if (type == 6 || !Hits.isDamage(type) || amount <= 0 || !mine || !Hits.isMyHitType(type)) return;
		// a splat of mine in a later tick than the one where the marked hit landed: the monster was not dead
		if (m.markLast != null && !m.earlyDone && !m.deadSeen && m.markDone >= 0 && tick > m.markDone) early(m, "splat", ratio, tick);
		if (m.addLast != null && !m.deadSeen && m.addDone >= 0 && tick > m.addDone) addedWrong(m, tick);
		try { splatMine(m, amount, tick); } finally { clk(() -> clock.landed(m, tick)); audit(); }
	}

	private void splatMine(Model m, int amount, int tick)
	{
		Pending p = m.pend.peek();
		// a hit in limbo whose own splat came after all (a long flight): paired to it, not to the next hit (it is
		// older, and my splats land in the order the hits were decided)
		for (Pending l : m.limbo)
			if (amount == l.left || !l.exact && amount > l.left && amount <= l.hi && !(p != null && p.exact && amount == p.left))
			{
				m.limbo.remove(l);
				l.got = amount; l.left = 0;
				m.last = l; m.lastTick = tick;
				why = "limbo"; resolve(m, l, l.got);
				return;
			}
		if (p == null)
		{
			if (m.last != null && m.lastTick == tick && m.last.multi)
			{
				// one more splat of a multi-hit attack than the low guess allowed for
				took(m.last, tick); m.last.got += amount; m.last.learnable = false;
				why = "multiextra"; resolve(m, m.last, m.last.got);
			}
			else stray(m, amount, tick);
			return;
		}
		if (p.strayTaken > 0 && !p.multi && amount == p.left + p.strayTaken)
		{
			// the stray taken at the XP drop was someone else's (thrall, recoil): this is the real hit
			p.left += p.strayTaken; p.got -= p.strayTaken; p.strayTaken = 0; p.learnable = true;
		}
		if (p.exact && !p.multi && p.got == 0 && p.strayTaken == 0 && amount > p.amount && amount <= p.amount + KILL_REGEN)
		{
			if (thrallDue(m.idx, tick)) p.dirty = true;   // regen2: it may be my thrall's splat
			// one above an exact reading. The XP takes the HP when the hit is decided, the splat the HP when it
			// lands: the monster may have regained 1 HP in flight and died to it (both guard "?" on. The
			// verdict waits for the end of this tick: seen dead = neutral (no miss, no credit), alive = a miss as before.
			if (p.sawSmaller || p.thrallTaken > 0) m.doubt = true;   // (item 10): a thrall label too
			p.got = amount; p.left = 0; p.learnable = false; p.waitTick = tick;
			closeWindow(m, p);
			m.pend.poll();
			m.last = p; m.lastTick = tick;
			m.wait.add(p);
			done(m, p, tick);
			if (debug) log.debug("KPDBG wait npc={} idx={} read={} splat={} t={}", m.npcId, m.idx, p.amount, amount, tick);
			return;
		}
		if (amount >= p.left)
		{
			// regen2: a splat other than this hit's reading while my thrall's hit is due may be the thrall's (its real
			// splat then comes later): not clean (before labelling the thrall's other splats made it so)
			if (amount != p.left && thrallDue(m.idx, tick)) p.dirty = true;
			if (p.multi) took(p, tick);
			if (p.sawSmaller || p.thrallTaken > 0) m.doubt = true;   // (item 10): as the sawSmaller path it replaced
			if (amount > p.left || p.got > 0) p.learnable = false;
			if (amount > p.left && !p.exact && !p.multi && p.got == 0) p.learnable = true;   // the low guess, settled
			arrived(p, amount, tick);
			p.got += amount; p.left = 0;
			m.pend.poll();
			m.last = p; m.lastTick = tick;
			done(m, p, tick);
			why = "splat";
			if (p.narrowed && p.got != p.amount) resetChain();   // (review): its tenths came from the second reading
			if (p.exact && p.got != p.amount && clean(m, p)) { closeWindow(m, p); hold(m, p); } else resolve(m, p, p.got);
		}
		else if (p.multi) { took(p, tick); p.left -= amount; p.got += amount; }
		else
		{
			// too small to be this hit: a thrall or recoil splat, or the guess was too high (wrong bonus, or the
			// decoder lost track): forget the hidden tenths and don't mark this monster until it is settled
			// (review): a hit narrowed to one damage by the second reading too (no verdict, but its tenths came
			// from that reading: a smaller splat means they may be wrong)
			if (p.exact || p.narrowed) resetChain();
			p.sawSmaller = true;
			p.bestSmaller = Math.max(p.bestSmaller, amount);
			stray(m, amount, tick);
		}
	}

	/**
	 * a clean contradiction (a splat bigger than an exact reading, or a kill blow + 1 on a monster that lived)
	 * is judged only when the hit's window is over (its tick + PENDING_TICKS). A thrall or recoil splat bigger than
	 * a small hit gets paired as that hit, and the real splat comes later as a stray: then it is neutral, not a miss.
	 * Meanwhile the kind gets no marks (holding()). Only a stray equal to the hit's reading excuses it (see stray()).
	 */
	private void hold(Model m, Pending p)
	{
		p.holdUntil = p.tick + PENDING_TICKS;
		p.holdWhy = why;
		m.held.add(p);
		if (debug) log.debug("KPDBG hold npc={} idx={} read={} got={} why={} until={} t={}", m.npcId, m.idx, p.amount, p.got, why, p.holdUntil, now);
	}

	/** a verdict of this kind is being held: no marks on it until it is settled. */
	boolean holding(int npcId)
	{
		for (Model m : models.values()) if (m.npcId == npcId && !m.held.isEmpty()) return true;
		return false;
	}

	/**
	 * a contradiction's window closes at its own splat: what came before decides whether it is clean; a stray after
	 * it does not (a match is credited at its splat too), unless that stray is the hit's own reading (after()).
	 */
	private static void closeWindow(Model m, Pending p)
	{
		if (m.strays != p.strays) p.dirty = true;
		p.strays = m.strays;
	}

	/** a stray after a held contradiction's splat: only its own reading arriving now excuses it (see stray()). */
	private static void after(Pending h, int amount)
	{
		h.strays++;
		if (amount == h.amount) h.dirty = true;
	}

	/** a multi-hit's splats all come in one tick; one from another tick was something else (a thrall). */
	private static void took(Pending p, int tick)
	{
		if (p.gotTick >= 0 && p.gotTick != tick) p.dirty = true;
		if (p.gotTick < 0) p.gotTick = tick;
	}

	/**
	 * no other splat of mine mixed into this hit's window (no thrall or recoil splat on the monster while it
	 * flew, none smaller than it, none taken at its XP drop). Only a clean hit may be a miss; a contradiction with
	 * other splats about is neutral, because the pairing itself may be what went wrong. Multi-hits (scythe) are never
	 * clean, so they never give a miss; they never gave proofs either (see PROOFS).
	 */
	static boolean clean(Model m, Pending p)
	{
		// a multi-hit is never clean: a thrall splat in the same tick as its splats cannot be told apart from them
		return !p.multi && !p.dirty && !p.sawSmaller && p.strayTaken == 0 && m.strays == p.strays;
	}

	private static void stray(Model m, int amount, int tick)
	{
		m.noisy = true;
		m.strays++;
		// a held contradiction stays clean through other strays; only its own reading arriving now (its real splat,
		// after a thrall or recoil splat was paired as it) turns it neutral. Any stray would be one-sided: a match is
		// credited at once, so a contradiction must not be excused by unrelated splats after it (a wrong bonus fought
		// with a thrall out was trusted in 50 of 500 test runs that way).
		for (Pending h : m.held) after(h, amount);
		for (Pending h : m.wait) after(h, amount);
		if (m.strayTick != tick) { m.strayTick = tick; m.stray = 0; }
		m.stray += amount;
	}

	/*
	 * THRALL (regen2,; Thrall In One, BSD-2, ThrallDamage.java): my thrall's hitsplats look exactly like
	 * mine (the same "mine" type), and so far every one of them was a stray: the fight got noisy and its verdicts
	 * neutral. The plugin now tells the Brain when my thrall's hit is due (thrallAttack): a ghostly or skeletal
	 * thrall's projectile from its tile = a splat of 0-3 due from the fire tick to its landing + 1; a zombified
	 * thrall's attack animation = due 1-2 ticks later, never the same tick. A splat of mine of 0-3 in such a window
	 * is labelled the thrall's (one splat per attack) and counted as someone else's damage, but only where it cannot
	 * be my own hit: no hit of mine in limbo it fits, the hit next in line not multi-splat and at least 2 above it (a
	 * reading one off is the decoder losing track; that still goes the old way), no multi-hit of mine taking extra
	 * splats this tick. An XP drop of mine later in the same tick turns the tick's labels back into strays (its splat
	 * may have come first, as before). A hit of mine that then gets no splat of its own is judged at expiry as if
	 * the labelled splat had been a smaller one of its (as before labelling). Unknown target, or not my thrall for
	 * sure: no window, the splat stays a stray.
	 */
	static final int THRALL_MAX = 3, THRALL_WINDOWS = 8;
	final Map<Integer, ArrayDeque<int[]>> thrallWins = new HashMap<>();   // NPC index -> due windows {from, to}
	int nThrall, nThrallBack;                                               // labelled; taken back by an XP drop

	/** My thrall's hit on NPC idx is due in ticks from..to (the plugin, see THRALL). */
	void thrallAttack(int idx, int from, int to)
	{
		if (idx < 0 || to < from) return;
		if (thrallWins.size() > 200) thrallWins.clear();
		ArrayDeque<int[]> w = thrallWins.computeIfAbsent(idx, k -> new ArrayDeque<>());
		while (!w.isEmpty() && (w.size() >= THRALL_WINDOWS || w.peekFirst()[1] < now - 1)) w.pollFirst();
		w.add(new int[]{from, to});
		if (debug) log.debug("KPDBG thrall-due idx={} from={} to={} t={}", idx, from, to, now);
	}

	/** Is my thrall's hit due on NPC idx at this tick (an open window)? */
	boolean thrallDue(int idx, int tick)
	{
		ArrayDeque<int[]> w = thrallWins.get(idx);
		if (w != null) for (int[] x : w) if (x[0] <= tick && tick <= x[1]) return true;
		return false;
	}

	/** Could a splat of mine of this size be my own hit's? (THRALL; also recoil / Vengeance labels) */
	private static boolean mayBeMine(Model m, int amount, int tick)
	{
		for (Pending l : m.limbo) if (amount == l.left || !l.exact && amount > l.left && amount <= l.hi) return true;
		for (Pending h : m.held) if (amount == h.amount) return true;   // its own reading: may be its real splat
		for (Pending h : m.wait) if (amount == h.amount) return true;
		Pending p = m.pend.peek();
		if (p == null && m.last != null && m.lastTick == tick && m.last.multi) return true;
		// a multi-splat hit of mine whose splats began on an earlier tick: a later small one may still be its (a dark
		// bow's second arrow) or the thrall's; labelled the thrall's, the hit judges exactly as when it is (not clean)
		if (p != null && p.multi && !(p.gotTick >= 0 && p.gotTick < tick && amount + 2 <= p.left)) return true;
		return p != null && !p.multi && (amount + 2 > p.left || p.strayTaken > 0 && amount == p.left + p.strayTaken);
	}

	/*
	 * (features, item 6; Thrall In One by Mylosis, BSD-2, ZombieTarget.reflects): recoil and Vengeance land
	 * a tick after I am hit, on whatever hit me, as ordinary splats of mine: recoil is a tenth of the damage I took
	 * plus one, Vengeance three quarters of it. The plugin reports each hit I take (taken(); recoil only while a recoil
	 * ring is worn, Vengeance only while it is cast); a splat of mine of exactly such a size on the next tick is
	 * labelled theirs (counted as someone else's damage: not my hit, not unexplained) where it cannot be my own hit
	 * (the thrall guards, mayBeMine). An XP drop of mine later in the same tick turns the label back into a stray.
	 */
	final ArrayDeque<int[]> reflects = new ArrayDeque<>();   // {tick the splat is due, size}
	int nReflect, nReflectBack;

	void taken(int amount, int tick, boolean recoil, boolean veng)
	{
		while (!reflects.isEmpty() && (reflects.size() >= 16 || reflects.peekFirst()[0] < tick)) reflects.pollFirst();
		if (amount <= 0) return;
		if (recoil) reflects.add(new int[]{tick + 1, amount / 10 + 1});
		if (veng && amount * 3 / 4 > 0) reflects.add(new int[]{tick + 1, amount * 3 / 4});
	}

	private boolean reflectLabel(Model m, int amount, int tick)
	{
		int[] hit = null;
		for (int[] x : reflects) if (x[0] == tick && x[1] == amount) { hit = x; break; }
		if (hit == null || mayBeMine(m, amount, tick)) return false;
		// stricter than the thrall's guard: only while no hit of mine is queued on it (limbo, held and waiting hits are
		// mayBeMine's). A size guard is not enough: with a wrong bonus my reading is too high, so my own hit's splat
		// can be the size of a recoil or Vengeance due then; labelled, it never pairs and its hit stays queued (the
		// simulator: a monster type with a wrong table bonus marked DEAD at 17 HP, with the thrall
		// label's hold too). With no hit queued nothing can wait for this splat, so no hold is needed. An XP drop of
		// mine later in the tick takes the label back (xp()).
		if (!m.pend.isEmpty()) return false;
		reflects.remove(hit);
		if (m.reflTick != tick) { m.reflTick = tick; m.reflAmt = 0; }
		m.reflAmt += amount;
		nReflect++;
		if (debug) log.debug("KPDBG reflect npc={} idx={} amount={} t={}", m.npcId, m.idx, amount, tick);
		return true;
	}

	/** A splat of mine of 0-3: my thrall's? (see THRALL). damage: a damage splat (a 0 only uses up the window). */
	private boolean thrallLabel(Model m, int idx, int amount, int tick, boolean damage)
	{
		ArrayDeque<int[]> w = thrallWins.get(idx);
		if (w == null) return false;
		int[] win = null;
		for (int[] x : w) if (x[0] <= tick && tick <= x[1]) { win = x; break; }
		if (win == null) return false;
		if (!damage || amount <= 0) { w.remove(win); return false; }   // a 0 (or a block) may be the thrall's: window used
		if (mayBeMine(m, amount, tick)) return false;
		Pending p = m.pend.peek();
		w.remove(win);
		if (m.thrallTick != tick) { m.thrallTick = tick; m.thrallAmt = 0; }
		m.thrallAmt += amount;
		if (p != null) p.thrallTaken = Math.max(p.thrallTaken, amount);
		nThrall++;
		if (debug) log.debug("KPDBG thrall npc={} idx={} amount={} t={}", m.npcId, idx, amount, tick);
		return true;
	}

	void tick(int now)
	{
		this.now = now;
		settle(now);
		for (Model m : models.values())
		{
			// a killing-blow verdict that got no health bar at the end of its tick: held, as when it lived
			while (!m.wait.isEmpty() && m.wait.peek().waitTick < now) { why = "waitnobar"; hold(m, m.wait.poll()); }
			// one tick later than the queue, so a death at the end of its last tick is seen first (settle())
			for (Pending l : m.limbo.toArray(new Pending[0]))
				if (now - l.tick > PENDING_TICKS + 1) { m.limbo.remove(l); why = "expire8"; expire(m, l, now); }
			for (Pending h : m.held.toArray(new Pending[0]))
				if (now > h.holdUntil) { m.held.remove(h); why = "held-" + h.holdWhy; resolve(m, h, -1); maybeTrust(m.npcId); }
			while (!m.pend.isEmpty() && now - m.pend.peek().tick > PENDING_TICKS)
			{
				Pending p = m.pend.poll();
				done(m, p, now);
				why = "expire8"; expire(m, p, now);
			}
			// a multi-target hit that left damage unclaimed: treat as the guess too high (review
			for (Pending x : m.pend) if (x.multi && x.got > 0 && x.left > 0) x.sawSmaller = true;
		}
		audit();
		for (Map.Entry<Integer, Due> e : dues.entrySet()) { Model m = models.get(e.getKey()); e.getValue().was = m != null && m.showing && landed(m); }
	}

	private void expire(Model m, Pending p, int tick)
	{
		if (debug) log.debug("KPDBG expire npc={} idx={} read={} got={} smaller={} t={}", m.npcId, m.idx, p.amount, p.got, p.sawSmaller ? p.bestSmaller : 0, tick);
		if (p.got > 0) { p.learnable = false; resolve(m, p, p.got); return; }
		// regen2: no splat of its own came; one labelled my thrall's in its window may have been it after all
		if (!p.sawSmaller && p.thrallTaken > 0) { p.sawSmaller = true; p.bestSmaller = Math.max(p.bestSmaller, p.thrallTaken); }
		if (!p.sawSmaller) return;
		// only smaller splats came: the guess was too high, so the bonus is likely wrong. The biggest of those
		// splats was most likely the real hit (thralls and recoil hit small): that is what the learner gets.
		if (p.exact && !p.voided && (p.mod == 0 || p.mod == bonusFor(m.npcId))) count(m.npcId, p, false);   // untrusts too
		feed(m.npcId, p.delta, p.multi ? 0 : p.bestSmaller);
	}

	private void feed(int npcId, int delta, int actual)
	{
		Learner l = learners.get(npcId);
		if (l == null || actual <= 0) return;
		int mod = l.add(delta, actual);
		if (mod <= 0) return;
		learners.remove(npcId);
		Integer from = learnFrom.remove(npcId);
		int[] c = checks.get(npcId);
		if (from != null && Math.abs(from) == mod && restartSame)
		{
			// experiment: the learner found the very bonus the miss was counted under, so the miss was most likely
			// not the bonus's fault. The kind starts over from zero under the same bonus (same bar, same proofs), at
			// most MAX_RESTARTS times a session; after that it stays blocked ("?") until the next session.
			if (c == null || c[1] == 0) return;          // nothing to forgive (no miss since): keep the checks
			int n = restarts.merge(npcId, 1, Integer::sum);
			if (n > MAX_RESTARTS) { exhausted.add(npcId); if (debug) log.debug("KPDBG restart npc={} refused n={}", npcId, n); return; }
			if (from < 0) learned.put(npcId, mod);
			checks.remove(npcId);
			voidKind(npcId);
			resetChain();
			nRestart++;
			if (debug) log.debug("KPDBG restart npc={} bonus={} n={}", npcId, mod, n);
			onProgress.run();
			return;
		}
		learned.put(npcId, mod);
		checks.remove(npcId);
		voidKind(npcId);
		resetChain();
	}

	/**
	 * Health bar after this tick's splats; only used while nothing of mine is in flight. Keeps the HP inside what
	 * the bar allows and adds up how far it had to move it: a bar that keeps disagreeing in one direction means
	 * RuneLite's max HP is wrong for this monster (party-scaled bosses), and it is left alone from then on.
	 */
	void bar(int idx, int ratio, int scale) { bar(idx, ratio, scale, ratio == 0); }

	/**
	 * (fixes, item 8): dying = the plugin's death flag (NpcUtil.isDying / despawn), apart from the bar. An
	 * empty bar on an NPC that is not dying (a phase change: Kalphite Queen's first form) is no death: no verdicts, no
	 * kill evidence, and no DEAD while it lasts (Model.zeroBar), until a death or a new form settles it.
	 */
	void bar(int idx, int ratioIn, int scale, boolean dying)
	{
		Model m = models.get(idx);
		if (m == null) return;
		if (!dying && ratioIn == 0 && !m.zeroBar && debug) log.debug("KPDBG zerobar npc={} idx={} t={}", m.npcId, idx, now);
		if (!dying) m.zeroBar = ratioIn == 0;
		int ratio = dying ? 0 : ratioIn == 0 ? -1 : ratioIn;
		if (debug && (ratio != m.lastRatio || scale != m.lastScale))
			log.debug("KPDBG bar npc={} idx={} ratio={} scale={} hp={} t={}", m.npcId, idx, ratio, scale, m.hp, now);
		m.lastRatio = ratio; m.lastScale = scale;
		// (fixes, item 1): the game sends the bar with a hitsplat; between splats the client keeps showing
		// the old one (hidden ~10 ticks later). Fresh = a splat on it this tick, or a change from the last bar seen.
		// A stale bar is only a LOWER bound (no damage since, HP only rose): never an anchor, pin, sync or upper bound.
		boolean fresh = m.anySplat == now || ratio > 0 && m.lastPos > 0 && (ratio != m.lastPos || scale != m.lastPosScale);
		if (ratio > 0) { m.lastPos = ratio; m.lastPosScale = scale; }
		m.barFresh = fresh;
		boolean dead = ratio == 0;
		if (dead && !m.deadSeen)
		{
			m.deadSeen = true;
			if (debug) log.debug("KPDBG dead npc={} idx={} t={}", m.npcId, idx, now);
			learnKill(m);
			if (m.markLast != null && !m.earlyDone) cleanMark(m);
		}
		int[] bb = dead ? null : Hits.barBounds(m.maxHp, ratio, scale);
		if (bb != null && ratio > 0 && m.anySplat == now && m.back.size() < 200) m.back.add(new int[]{now, bb[0] - m.hp0(), bb[1] - m.hp0()});
		if (bb != null && ratio > 0) observe(m, bb, fresh);
		if (bb != null && ratio > 0 && fresh) clockBar(m, bb, now);
		settle(m, dead);
		// every hit of mine that the mark counted on has landed (or timed out) and the bar still shows HP
		if (m.markLast != null && !m.earlyDone && ratio > 0 && m.markDone >= 0 && now >= m.markDone) early(m, "alive", ratio, now);
		if (m.addLast != null && ratio > 0 && m.addDone >= 0 && now >= m.addDone) addedWrong(m, now);
		if (dead) withdraw(m);
		sync(m, ratio > 0 ? bb : null, fresh);
		audit(idx, m);
		clk(() -> clock.bar(m, ratio, scale, now));
	}

	/**
	 * at the end of a tick: the killing blows waiting for their verdict, and hits whose only splat
	 * was smaller than the reading. If the monster is seen dead (health bar 0) they are neutral: no miss, no credit
	 * towards trust, nothing for the learner (an earlier hit of mine may have taken the HP first, or it regained 1 HP
	 * in flight). Alive: the waiting ones count as before; the smaller-splat ones stay until their splat or expiry.
	 */
	private void settle(Model m, boolean dead)
	{
		while (!m.wait.isEmpty())
		{
			Pending p = m.wait.poll();
			if (dead) neutral(m, p, "kill+" + (p.got - p.amount));
			else { why = "waitalive"; hold(m, p); }
		}
		if (!dead) return;
		for (Pending p : m.pend.toArray(new Pending[0]))
			if (!p.multi && p.sawSmaller && p.got == 0) { m.pend.remove(p); done(m, p, now); neutral(m, p, "smaller"); }
		for (Pending p : m.limbo) neutral(m, p, "smaller");   // hits in limbo only ever saw smaller splats
		m.limbo.clear();
	}

	private void neutral(Model m, Pending p, String reason)
	{
		nNeutral++;
		neutralWhy.merge(reason.equals("mixed") ? reason + "/" + why : reason.equals("gone") ? reason + "/" + p.holdWhy : reason, 1, Integer::sum);
		p.counted = 3;
		if (debug) log.debug("KPDBG neutral npc={} idx={} read={} got={} why={} t={}", m.npcId, m.idx, p.amount, p.got > 0 ? p.got : p.bestSmaller, reason, now);
	}

	/** The marked hit has landed or was given up on: the EARLY check may judge from tick t on. */
	private static void done(Model m, Pending p, int t)
	{
		if (p == m.markLast && m.markDone < 0) m.markDone = t;
		if (p == m.addLast && m.addDone < 0) m.addDone = t;
	}

	/**
	 * a marked monster survived every hit the mark counted on. Written once per monster as KPDBG EARLY.
	 * no lockout any more. The kind steps down one level for itself and earns its way back:
	 *  - a Fast mark: the kind is treated as one that regains HP and uses Balanced (its id's healing timer must prove
	 *    itself again, HealClock.reprove), until FORGIVE clean marks lift it back to Fast;
	 *  - a Balanced mark: the timer is wrong; the clock scores its would-mark early and discards the timer (relearned,
	 *    with a higher proof bar, HealClock.proven); Safest marks keep showing meanwhile;
	 *  - a Safest mark (should not happen): the kind loses its trust and its checks start from zero; it marks again
	 *    once checked again (its bonus is kept for that, sessionUntrusted).
	 * The HP text always shows, and only the level that was wrong is taken away.
	 */
	private void early(Model m, String why, int ratio, int tick)
	{
		m.earlyDone = true;
		m.earlyNoisy = m.noisy;
		nEarly++;
		int kind = m.npcId, bonus = bonusFor(kind);
		m.earlyTrust = false; m.earlyChecks = null; m.earlyRecSet = false; m.earlyOk = -1; m.earlyOkCarry = -1;
		String step;
		if ((m.markRule == LOOSE_CORE || m.markRule == LOOSE_TABLE) && safeBad.add(m.raw)) onSafeBad.run();   // a premise was false
		if (m.markBy == SAFEST || m.markRule == LOOSE_HP)
		{
			m.earlyTrust = trusted.remove(kind) != null;
			if (m.earlyTrust) { m.earlyBonus = bonus; sessionUntrusted.put(kind, bonus); onTrustChange.run(); coreWithdraw(kind, null); }
			m.earlyChecks = checks.remove(kind);
			onProgress.run();
			step = "recheck";
		}
		else
		{
			Recovery r = recovery.get(kind);
			m.earlyRecSet = true;
			m.earlyRec = r == null ? null : copy(r);
			if (r == null) recovery.put(kind, r = new Recovery());
			r.cap = BALANCED;
			r.clean = 0;
			if (m.markBy == FAST && clock != null) { m.earlyOk = clock.reprove(m.raw); m.earlyOkCarry = clock.reproveCarry(m.raw); }
			// a Balanced mark whose would-mark is already settled: the clock will not score it, so discard here
			// the clock that made it: own, carry, or the 100-tick prior)
			if (m.markBy == BALANCED && m.markRule == LOOSE_CARRY) clockWrong(m.raw);   // CLOCK STORIES: silent for this type
			if (m.markBy == BALANCED && m.markRule == LOOSE_PRIOR) demotePrior(m.raw, "early");
			else if (m.markBy == BALANCED && m.markRule == LOOSE_QUIET) { hp(m.raw).high++; onHpInfo.run(); }   // item 5: not quiet after all
			else if (m.markBy == BALANCED && m.markRule == LOOSE_CARRY && clock != null && (m.sf == null || m.sf.marks[HealClock.CARRY] == null)) clock.discardCarry(m.raw, "early");
			else if (m.markBy == BALANCED && m.markRule != LOOSE_CARRY && clock != null && (m.sf == null || m.sf.marks[HealClock.OWN] == null)) clock.discard(m.raw, "early");
			onRecovery.run();
			step = m.markBy == FAST ? "fast->balanced" : "balanced-relearn";
		}
		if (debug) log.debug("KPDBG EARLY npc={} idx={} why={} ratio={} hp={} predicted={} trusted={} noisy={} by={} step={} t={}", m.npcId, m.idx, why, ratio, m.hp,
			m.predicted(), m.earlyTrust, m.noisy, m.markBy, step, tick);
	}

	/** 1.0.1 would not have shown this DEAD. Only the added rule that made it falls silent for the type, 1.0.1's own state stays as it was. */
	private void addedWrong(Model m, int tick)
	{
		nAddedWrong++;
		if (m.addCut)                                    // only this rule was wrong, and it is one law for all ids of the name
		{
			if (cutOff.add(law(called.get(m.raw)))) onStop.run();
			m.addLast = null; m.addDone = -1;
			return;
		}
		if (m.addStory) clockWrong(m.raw); else earlyStop(m.raw, "early");
		mislead(m.raw);
		m.addLast = null; m.addDone = -1;
		if (debug) log.debug("KPDBG added-wrong npc={} idx={} story={} t={}", m.npcId, m.idx, m.addStory, tick);
	}

	int nAddedWrong, nStory;
	private static Recovery copy(Recovery r)
	{
		Recovery c = new Recovery();
		c.cap = r.cap; c.clean = r.clean;
		return c;
	}

	/**
	 * An EARLY judged where thrall or recoil splats are about is taken back when the monster dies within the marked
	 * hit's flight window and no hit of mine was decided after it: one of those splats was then paired as the marked
	 * hit and the real one killed it (the simulator: 16 such false verdicts in 36,000 fights before this). what the
	 * EARLY changed is put back (a timer the clock discarded stays discarded: the safe side).
	 */
	private void withdraw(Model m)
	{
		if (!m.earlyDone || !m.earlyNoisy || m.markLast == null || now - m.markLast.tick > PENDING_TICKS || m.lastQueued > m.markLast.tick) return;
		m.earlyNoisy = false;
		nEarly--; nWithdrawn++;
		int kind = m.npcId;
		if (m.earlyTrust && !trusted.containsKey(kind)) { trusted.put(kind, m.earlyBonus); sessionUntrusted.remove(kind); onTrustChange.run(); }
		if (m.earlyChecks != null && !checks.containsKey(kind)) { checks.put(kind, m.earlyChecks); onProgress.run(); }
		if (m.earlyRecSet)
		{
			if (m.earlyRec == null) recovery.remove(kind); else recovery.put(kind, m.earlyRec);
			if (m.earlyOk >= 0 && clock != null) clock.restoreOk(m.raw, m.earlyOk);
			if (m.earlyOkCarry >= 0 && clock != null) clock.restoreCarryOk(m.raw, m.earlyOkCarry);
			onRecovery.run();
		}
		if (debug) log.debug("KPDBG EARLY-withdrawn npc={} idx={} t={}", m.npcId, m.idx, now);
	}

	/** a marked monster died as marked: one clean mark towards lifting its kind's step-down. */
	private void cleanMark(Model m)
	{
		Recovery r = recovery.get(m.npcId);
		if (r == null) return;
		if (++r.clean >= FORGIVE)
		{
			r.clean = 0;
			r.cap++;
			if (r.cap >= FAST) recovery.remove(m.npcId);
			if (debug) log.debug("KPDBG forgive npc={} cap={} t={}", m.npcId, r.cap, now);
		}
		onRecovery.run();
	}

	static final String SAVED_R1 = "r1;";

	/** "r1;kind=cap:clean;" */
	String saveRecovery()
	{
		StringBuilder sb = new StringBuilder(SAVED_R1);
		for (Map.Entry<Integer, Recovery> e : new java.util.TreeMap<>(recovery).entrySet())
			sb.append(e.getKey()).append('=').append(e.getValue().cap).append(':').append(e.getValue().clean).append(';');
		return sb.toString();
	}

	void loadRecovery(String s)
	{
		recovery.clear();
		if (s == null || !s.startsWith(SAVED_R1)) return;
		for (String part : s.substring(SAVED_R1.length()).split(";"))
		{
			try
			{
				int eq = part.indexOf('='), c = part.indexOf(':');
				if (eq <= 0 || c <= eq) continue;
				Recovery r = new Recovery();
				r.cap = Integer.parseInt(part.substring(eq + 1, c));
				r.clean = Integer.parseInt(part.substring(c + 1));
				if (r.cap >= SAFEST && r.cap < FAST && r.clean >= 0) recovery.put(Integer.parseInt(part.substring(0, eq)), r);
			}
			catch (RuntimeException ignored) { }   // a corrupt saved value is skipped
		}
	}

	/*
	 * LANDING. Only a heal that comes before a hit lands can save the monster from it, and when it lands is known: a melee hit in the tick after its XP, a shot or spell when its projectile says so (Drop.land).
	 * The rules above let every hit take PENDING_TICKS. So each monster is asked a second time, with the true landing ticks. That answer is only shown: 1.0.1's own marks, the way it judges them and all it learns never
	 * hear of it, so it can not cost one of them. If a monster ever outlives a DEAD that rests on this answer alone, its type is not asked a second time again (this session).
	 */
	private boolean near;                                // this is the second time
	private final java.util.Set<Integer> outlived = new java.util.HashSet<>();

	/** The last tick this hit can land. One that did not show when it had to gets its PENDING_TICKS again. */
	private int landBy(Pending x) { return near && onTime(x) ? x.land : x.tick + PENDING_TICKS; }

	private void near(int idx, Model m, boolean dead)
	{
		if (m.lands > 0 && now > m.lands + 1 && !m.deadSeen && m.lastRatio > 0) { outlived.add(m.raw); mislead(m.raw); m.lands = 0; }
		int rule = looseRule;
		near = true;
		m.soon = !dead && extra() && m.maxHp > SMALL && !raidOnlyCore && !outlived.contains(m.raw) && !misled.contains(m.raw) && !m.pend.isEmpty() && markable(m) && boundOk(idx) && !coreVeto(idx) && (hpSafe(m) || (m.foreign ? clockSafe(m) : looseSafe(m)));
		if (m.soon && m.lands == 0) for (Pending x : m.pend) m.lands = Math.max(m.lands, landBy(x));
		near = false;
		looseRule = rule;
	}

	/** DEAD came on (KPDBG MARK) or went off, for every monster; called after every change. */
	private void audit()
	{
		for (Map.Entry<Integer, Model> e : models.entrySet()) audit(e.getKey(), e.getValue());
	}

	private void audit(int idx, Model m)
	{
		// the core first (Safest: nothing else), then the counted HP rule (hpSafe), the clock's clocks, the
		// setting's looser rules; those two only where the core is not sure the NPC survives (veto)
		boolean core = coreDead(idx, m), strict = markable(m) && hpSafe(m) && boundOk(idx), d = core;
		if (!strict && clock != null) clk(() -> clock.audit(m, false, markable(m)));
		boolean counted = (healMode != SAFEST || countedSafest) && !raidOnlyCore, veto = !core && healMode != SAFEST && coreVeto(idx);
		int rule = healMode == SAFEST ? LOOSE_CORE : LOOSE_TABLE;
		if (!d && counted && strict && !veto) { d = true; rule = LOOSE_HP; }
		if (!d && healMode != SAFEST && !raidOnlyCore && !veto && boundOk(idx) && markable(m) && looseSafe(m)) { d = true; rule = looseRule; }
		if (veto && !m.showing && (strict || markable(m) && looseSafe(m))) nVeto++;
		// which level made the mark (an EARLY steps that level down); a core mark is SAFEST's
		// (item 10): always the rule that keeps it now (a Safest mark only Balanced still backs is Balanced's)
		if (d && m.foreign && extra() && rule != LOOSE_HP && rule != LOOSE_STORY) { d = clockSafe(m); rule = LOOSE_STORY; }
		boolean story = d && rule == LOOSE_STORY, own = d && !story, count = !d && counted(idx, m), added = story || count;
		near(idx, m, own || added);
		if (added && !m.added)
		{
			m.addLast = m.pend.peekLast(); m.addDone = -1; m.addStory = story; m.addCut = count && m.byCut;
			if (story) nStory++; else nCounted++;
			if (debug) log.debug("KPDBG added npc={} idx={} story={} hp={} predicted={} t={}", m.npcId, idx, story, m.hp, m.predicted(), now);
		}
		// one of 1.0.1's own rules may take the DEAD over (own && m.added): it is judged as 1.0.1's then, and addLast stays: the added rule spoke first, it answers for it too
		m.added = added;
		m.showing = own || added;
		d = own;
		if (d) { m.markBy = healMode == SAFEST ? SAFEST : modeFor(m.npcId); m.markRule = rule; }
		if (d == m.own) return;
		m.own = d;
		if (!d) { if (debug) log.debug("KPDBG unmark npc={} idx={} t={}", m.npcId, idx, now); return; }
		nMark++;
		nMarkRule[m.markRule]++;
		if (m.markRule == LOOSE_CORE || m.markRule == LOOSE_TABLE) nCoreMark++;
		m.markLast = m.pend.peekLast();
		m.markDone = -1;
		if (debug)
		{
			StringBuilder sb = new StringBuilder();
			for (Pending x : m.pend) sb.append(x.amount).append(x.exact ? "x" : "?").append('@').append(x.tick).append(',');
			log.debug("KPDBG MARK npc={} idx={} hp={} predicted={} pend={} t={}", m.npcId, idx, m.hp, m.predicted(), sb, now);
		}
	}

	/**
	 * Keeps the shown HP inside what the bar allows and adds up how far it had to move it: a bar that keeps disagreeing
	 * means RuneLite's max HP is wrong for this monster (party-scaled bosses), and it is left alone from then on.
	 * critique 1B: while hits of mine fly the bar may only RAISE the HP (lowering could count a hit
	 * twice), and not on the tick a splat of mine landed (a bar a tick late shows the HP before it). Raises up to what
	 * regaining 1 HP per REGEN_PRIOR ticks (or the id's proven period) since its first damage allows, plus one, are
	 * not drift (the idle guard came back with + 6); anything beyond still is, so a scaled boss still goes unreliable.
	 * Its first settled bar sets the HP of a monster first seen without one (or through a splat) and is not drift.
	 */
	private void sync(Model m, int[] b, boolean fresh)
	{
		if (m.unreliable) return;
		boolean flying = !m.pend.isEmpty();
		if (!flying) m.doubt = false;
		if (b == null) return;
		int off = m.hp < b[0] ? b[0] - m.hp : m.hp > b[1] ? b[1] - m.hp : 0;   // + = the bar says more HP
		// (item 1): a stale bar may only raise the HP (it is a lower bound), and proves nothing (synced, seenOk)
		if (!fresh && off <= 0) return;
		if (off < 0)
		{
			if (flying) return;
			m.hp += off;
			if (m.synced) m.drift += off;
			else { m.base += off; m.fresh = false; }  // it was wounded when first seen: the bar sets its HP, not drift
		}
		else if (off > 0)
		{
			if (flying && m.lastSplat == now) return;
			int p = period(m.raw), per = p > 0 ? p : REGEN_PRIOR;
			int since = m.fresh && m.t0 >= 0 ? m.t0 : m.born;
			int ex = Math.max(0, Math.min(off, (now - since) / per + 1 - m.exempt));
			m.exempt += ex;
			m.drift += off - ex;
			m.hp += off;
		}
		if (!flying && fresh) m.synced = true;
		if (Math.abs(m.drift) > Math.max(3, m.maxHp / 20)) m.unreliable = true;
		else if (!flying && fresh) m.seenOk = m.seen;
	}

	// ---- HP the plugin can trust ----

	HpInfo hp(int raw) { return hpInfo.computeIfAbsent(raw, k -> new HpInfo()); }

	/** The proven lower bound on this id's regen period (0 = none yet). */
	int period(int raw)
	{
		HpInfo h = hpInfo.get(raw);
		return h == null ? 0 : h.p2;
	}

	/** Clean kills showed this id does not regain HP (statistically, see QUIET_TICKS) and it never healed. */
	boolean quietOk(int raw)
	{
		HpInfo h = hpInfo.get(raw);
		return h != null && h.high == 0 && h.heals == 0 && !h.broken && h.quiet >= QUIET_TICKS && h.quietKills >= QUIET_KILLS && !scripted.contains(raw);
	}

	/** Most regens at ticks from..to (inclusive), none before first, at least p ticks apart. */
	static int regens(int from, int to, int first, int p)
	{
		int s = Math.max(from, first);
		if (to < s) return 0;
		return p <= 1 ? to - s + 1 : (to - s) / p + 1;
	}

	/**
	 * The most HP my hits in flight must take before tick b: its HP now at most (the last bound the bar gave, or what
	 * it started from, minus the damage and plus the heals seen since, plus every regen that may have come, never above
	 * its max HP), plus every regen that may still come by b, NOT capped at the max HP: once my first hit lands it
	 * regains HP again (the simulator: 4 + 3 decided on a full 7 HP monster, 1 regen between the splats, it lived). Regens
	 * come at the id's proven period (one every tick while none is proven), at the phase worst for me, starting with
	 * the first damage on a monster first seen at full HP. b = now: just its HP now.
	 */
	int upper(Model m, int b) { return upper(m, b, period(m.raw)); }

	/** upper() with regens at most every p ticks (p <= 1: every tick). */
	int upper(Model m, int b, int p)
	{
		int from = m.aIncl ? m.aTick : m.aTick + 1;
		int first = Math.max(Math.max(m.nextReg, from), m.fresh ? (m.t0 >= 0 ? m.t0 : now) : m.born);
		long hpNow = (long) m.aU - (m.dmgSum - m.aDmg) + (m.healSum - m.aHeal);
		if (p <= 1)
			return (int) Math.max(0, Math.min(m.maxHp, hpNow + Math.max(0, now - first + 1)) + Math.max(0, b - Math.max(now, first - 1)));
		// (item 9): phases past b give no regen at all (the start value): never loop over a huge period
		long worst = Math.min(m.maxHp, hpNow);
		int lim = (int) Math.min(p, Math.max(0L, (long) b - first) + 2);
		for (int ph = 0; ph < lim; ph++)              // the first regen at first + ph, then every p ticks
		{
			int s0 = first + ph;
			int before = now < s0 ? 0 : (now - s0) / p + 1;
			int all = b < s0 ? 0 : (b - s0) / p + 1;
			worst = Math.max(worst, Math.min(m.maxHp, hpNow + before) + (all - before));
		}
		return (int) Math.max(0, worst);
	}

	/**
	 * The hits in flight kill it whatever its HP did meanwhile. A quiet id (QUIET_TICKS): upper() at one regen per
	 * QUIET_PERIOD ticks; QUIET_SURE quiet ticks: the old rule (the model's HP) within its longest regen-free kill. Until
	 * regen2 the old rule came at QUIET_TICKS, which a 100-tick monster passed by chance.
	 * Otherwise they must cover upper() at the latest tick any of them can land (decided + PENDING_TICKS); an id that
	 * healed (or whose bound broke): its max HP. Critique 1A: the XP of a killing blow is capped at the HP when it was
	 * decided, so on a monster that regains HP this mostly holds only when the bar or the reading has shown the regen
	 * already came; a regen while the last hit flies is the one case no plugin can see coming.
	 */
	boolean hpSafe(Model m)
	{
		HpInfo h = hpInfo.get(m.raw);
		boolean quiet = !m.healed && quietOk(m.raw);
		int sum = 0, b = now;
		for (Pending x : m.pend) { sum += x.left; b = Math.max(b, landBy(x)); }
		// the old rule (it does not regain HP), and only for a wounded span no longer than its longest regen-free
		// kill (p1): the e^-7 assumes the regen clock's phase is unrelated to the fight; a clock that restarts at
		// spawn, fought only in short fights from spawn, never shows its regen, but then never within p1 either
		// (not hurt yet: the span starts when the first hit lands, not before now)
		// (item 5): sure = the product rule (quietS), the guard kept at this (Safest's) rule
		if (quiet && h.quietS >= QUIET_SURE_S && b - (m.t0 >= 0 ? m.t0 : now) <= h.p1) return true;
		if (quiet)
		{
			// regen2: at most one regen per QUIET_PERIOD ticks (see QUIET_PERIOD), not none
			int uq = upper(m, b, Math.max(QUIET_PERIOD, period(m.raw)));
			return sum >= (m.pend.size() == 1 && !m.pend.peekFirst().multi ? Math.min(m.maxHp, uq) : uq);
		}
		// it heals (or its bound broke): only one hit that takes its max HP is sure (a heal between two splats isn't)
		// a healer: one hit that takes all its max HP at once (a multi-splat hit can have a heal land between its splats)
		if (m.healed || scripted.contains(m.raw) || h != null && (h.heals > 0 || h.broken)) return m.pend.size() == 1 && !m.pend.peekFirst().multi && sum >= m.maxHp;
		// one hit in flight: whatever it regains before that lands, it never has more than its max HP
		int u = upper(m, b);
		// one single-splat hit can't leave more than max HP; a multi-splat hit can (HP returns between its splats)
		return sum >= (m.pend.size() == 1 && !m.pend.peekFirst().multi ? Math.min(m.maxHp, u) : u);
	}

	/**
	 * Every tick the bar shows (not the death tick): a bar below upper() is the new bound; a bar above everything the
	 * model allows shows regained HP (the id is "HP runs high" from then on, and on a monster first seen at full HP it
	 * also tells when the last regen came: none before that + the period); a bar above upper() means the proven
	 * period was wrong (broken). Not on the tick a splat landed (a bar a tick late would look like regained HP).
	 */
	private void observe(Model m, int[] bb, boolean fresh)
	{
		if (m.healed) return;
		int u = upper(m, now);
		boolean landed = m.lastSplat == now;
		if (!landed && bb[0] > u && !m.unreliable)
		{
			HpInfo h = hp(m.raw);
			if (!h.broken)
			{
				h.broken = true;
				onHpInfo.run();
				if (debug) log.debug("KPDBG hpbroken npc={} raw={} idx={} barLow={} upper={} period={} t={}", m.npcId, m.raw, m.idx, bb[0], u, period(m.raw), now);
			}
		}
		// (item 1): only a fresh bar is an upper bound (anchor); a stale one is the HP some ticks ago
		if (fresh && bb[1] < u) { m.aTick = now; m.aU = bb[1]; m.aDmg = m.dmgSum; m.aHeal = m.healSum; m.aIncl = false; }
		if (landed) return;
		int low = m.hp0() + m.rSeen;
		if (bb[0] > low)
		{
			int k = bb[0] - low, p = period(m.raw);
			m.rSeen += k;
			if (fresh && m.fresh && m.t0 >= 0 && p > 0)
			{
				// the latest of these k regens came at pin + 1 + (k - 1) p or later, so the next one not before pin + 1 + k p.
				// That says nothing about regens up to now (more than k may have come unseen): the bound is first fixed
				// at its value now, and nextReg only holds back the ones after it (the simulator: 8 regens where 6 were allowed).
				int uNow = Math.min(bb[1], upper(m, now));
				m.aTick = now; m.aU = uNow; m.aDmg = m.dmgSum; m.aHeal = m.healSum; m.aIncl = false;
				m.nextReg = Math.max(m.nextReg, Math.max(m.pinTick, m.t0) + 1 + k * p);
			}
			hp(m.raw).high++;
			onHpInfo.run();
			if (debug) log.debug("KPDBG regen npc={} raw={} idx={} seen={} hp0={} barLow={} next={} t={}", m.npcId, m.raw, m.idx, k, m.hp0(), bb[0], m.nextReg, now);
			// more regens since its first damage than the prior allows: the prior is wrong for this id
			if (m.fresh && m.t0 >= 0) priorCheck(m.raw, m.rSeen, now - m.t0, "bar");
			low = bb[0];
		}
		if (fresh && bb[1] == low) m.pinTick = now;
	}

	/**
	 * (fixes, item 1, coordinator): a boss HP HUD (varbits HPBAR_HUD_HP 6099 / HPBAR_HUD_BASEHP 6100, NPC
	 * in varp HPBAR_HUD_NPC 1683) shows the exact HP. The plugin calls this only on a tick the value changed and only
	 * when one NPC on screen matches; it is fresh evidence like a bar (bounds hp..hp), never more: it does not lift
	 * unreliable or the big-monster rule, and a max that differs from the model's is ignored.
	 */
	void hud(int idx, int hp, int max)
	{
		Model m = models.get(idx);
		if (m == null || m.unreliable || hp <= 0 || max != m.maxHp || hp > max) return;
		if (debug) log.debug("KPDBG hud npc={} idx={} hp={} max={} t={}", m.npcId, idx, hp, max, now);
		int[] bb = {hp, hp};
		observe(m, bb, true);
		sync(m, bb, true);
		audit(idx, m);
	}

	/**
	 * A monster first seen at full HP died: how much HP it regained (the damage splats beyond what it started with)
	 * over how many ticks since its first damage. None: the id gets the window as quiet ticks; some: it runs high. Either
	 * way the window bounds the regen period from below: k regens in the n ticks strictly between first damage and
	 * death means a period above n / (k + 1).
	 */
	private void learnKill(Model m)
	{
		if (!m.fresh || m.t0 < 0 || m.unreliable || m.healed || m.forgotten) return;
		int k = -m.hp0(), n = now - m.t0 - 1;
		if (k < 0 || n < 1) return;                   // damage the model never saw, or a one-tick fight: nothing to learn
		HpInfo h = hp(m.raw);
		priorKill(m.raw, k, n);                       // the 100-tick prior's evidence
		regainsOf(m).add(k, n + 1);
		int q = clockOf(m.raw) - SLACK;
		if (q > 0 && k > (n + 1 + q) / q) clockEnds(m.raw, "kill");      // more regains than its clock can give in that time
		clockKill(m, k);
		if (k == 0)
		{
			if (n >= QUIET_MIN_WINDOW) { h.quiet += n; h.quietKills++; }
			h.quietS = Math.min(QUIET_S_MAX, h.quietS + (n >= 100 ? QUIET_S_MAX : -Math.log(1 - n / 100.0)));   // item 5
		}
		else h.high++;
		// the period bound holds only if it was below its max HP all the time (no regen at full HP): it had at most
		// max - first damage + k (the simulator: a man healed to full while I waited, 5 regens in 150 ticks read as
		// "period above 26" for a 22-tick regen)
		if (k == 0 || m.firstDmg > k)
		{
			int c = Math.min(MAX_PERIOD, n / (k + 1) + 1);   // item 9
			if (c > h.p1) { h.p2 = h.p1; h.p1 = c; }
			else if (c > h.p2) h.p2 = c;
		}
		onHpInfo.run();
		if (debug) log.debug("KPDBG hpkill npc={} raw={} idx={} regained={} window={} quiet={} high={} period>={} t={}", m.npcId, m.raw, m.idx, k, n, h.quiet, h.high, h.p2, now);
		if (h.high > 0 && !m.turned) clk(() -> clock.kill(m));   // (its clock fight does not know the damage before the change)
	}

	/** forget what one NPC id's HP does (Shift + right-click "Forget kill data"). */
	boolean forgetHp(int raw)
	{
		if (clock != null) clock.forgetOwn(raw);        // Balanced's clock record for this id too
		forgetFights(null, raw);                          // (item 10)
		forgetTale(raw);
		if (prior.remove(raw) != null) onPrior.run();     // and the prior's evidence
		regains.remove(raw);
		if (earlyOff.remove(raw) | clockOff.remove(raw) | misled.remove(raw) | outlived.remove(raw) | cutOff.remove(law(called.get(raw)))) onStop.run();
		return hpInfo.remove(raw) != null;
	}

	static final String SAVED_HP = "h1;";

	/** raw=quiet:quietKills:high:heals:p1:p2:broken; after "h1;" (at most 400 ids) */
	String saveHp()
	{
		StringBuilder sb = new StringBuilder(SAVED_HP);
		int n = 0;
		for (Map.Entry<Integer, HpInfo> e : hpInfo.entrySet())
		{
			if (n++ >= 400) break;
			HpInfo h = e.getValue();
			sb.append(e.getKey()).append('=').append(h.quiet).append(':').append(h.quietKills).append(':').append(h.high).append(':')
				.append(h.heals).append(':').append(h.p1).append(':').append(h.p2).append(':').append(h.broken ? 1 : 0)
				.append(':').append(String.format(java.util.Locale.ROOT, "%.4f", h.quietS)).append(';');   // item 5
		}
		return sb.toString();
	}

	void loadHp(String s)
	{
		hpInfo.clear();
		if (s == null || !s.startsWith(SAVED_HP)) return;
		for (String e : s.substring(SAVED_HP.length()).split(";"))
		{
			int i = e.indexOf('=');
			if (i <= 0) continue;
			try
			{
				String[] v = e.substring(i + 1).trim().split(":");
				if (v.length != 7 && v.length != 8) continue;   // 7: saved before the product rule (quietS 0: earned again)
				HpInfo h = new HpInfo();
				h.quiet = Integer.parseInt(v[0]); h.quietKills = Integer.parseInt(v[1]); h.high = Integer.parseInt(v[2]);
				h.heals = Integer.parseInt(v[3]); h.p1 = Integer.parseInt(v[4]); h.p2 = Integer.parseInt(v[5]); h.broken = !v[6].equals("0");
				if (v.length == 8) h.quietS = Double.parseDouble(v[7]);
				if (h.quiet < 0 || h.p2 < 0 || h.p1 < h.p2) continue;
				// item 9: a sane range, else unknown (an edited or damaged entry must not stall upper() or lift the rules)
				if (h.quietKills < 0 || h.high < 0 || h.heals < 0 || h.p1 > MAX_PERIOD || !(h.quietS >= 0 && h.quietS <= QUIET_S_MAX)) continue;
				hpInfo.put(Integer.parseInt(e.substring(0, i).trim()), h);
			}
			catch (RuntimeException ignored) { }   // a corrupt saved value is skipped, never stops startUp
		}
	}

	/** the last bar's LOWEST HP is more than all my hits in the air can take: it cannot die of them, whatever the count says (a monster first met under several splats at once was counted 16 HP too low). */
	private static boolean barAlive(Model m)
	{
		int[] b = m.lastPos > 0 && !m.pend.isEmpty() ? Hits.barBounds(m.maxHp, m.lastPos, m.lastPosScale) : null;
		if (b == null) return false;
		int sum = 0;
		for (Pending x : m.pend) sum += Math.max(x.left, x.hi);
		return sum < b[0];
	}

	boolean predictedDead(int idx)
	{
		Model m = models.get(idx);
		if (landed(m)) return false;                   // only what is shown: the marks the plugin judges itself by stay as they were
		if (m != null && extra() && phases.contains(m.raw)) return false;   // PHASES
		if (m != null && m.soon && extra()) return true;   // LANDING
		if ((m == null || !m.foreign || !extra()) && coreDead(idx, m) || counted(idx, m)) return true;             // Safest = the proven core (every level marks with it)
		if (m == null || !markable(m) || healMode == SAFEST && !countedSafest || !boundOk(idx) || raidOnlyCore) return false;
		if (healMode != SAFEST && coreVeto(idx)) return false;   // the core is sure it survives: no looser mark
		if (hpSafe(m)) return true;
		if (healMode == SAFEST) return false;
		int keep = looseRule;                          // a query must not change which rule made the mark
		boolean d = looseSafe(m);
		if (d && m.foreign && extra() && looseRule != LOOSE_STORY) d = clockSafe(m);
		looseRule = keep;
		return d;
	}

	/*
	 * "Kill marks on healing monsters". SAFEST: hpSafe only sure whatever the monster
	 * regains). BALANCED: also where the clock's "own" clock (a phase of its own per monster, the period learned from
	 * kills, flight bounds) would mark, once that rule has BALANCED_PROOF scored would-marks on this raw id and none bad
	 * (HealClock.proven). FAST: ignore regen nobody has seen in flight (the pre-rule, predicted() <= 0); monsters seen
	 * healing (heal splats) or whose bound broke keep hpSafe's healer rule. Every mode keeps markable() (trust, silence
	 * rules, EARLY stopping the kind for the session).
	 */
	static final int SAFEST = 0, BALANCED = 1, FAST = 2;
	int healMode = SAFEST;

	/** The level this kind uses: the setting, or lower while it recovers from an EARLY. */
	/** are the added rules used? Not at Fast: its careless rule would speak on everything they make readable. Fast stays as it was. */
	static final int SMALL = 20;                    // no added rule on a monster of so little HP: one regained HP is a large part of it, and its hits say little about my max hit
	boolean plus;                                   // this is the second copy, the one with the added rules
	boolean extra() { return plus && healMode == BALANCED; }

	int modeFor(int kind)
	{
		Recovery r = recovery.get(kind);
		return r == null ? healMode : Math.min(healMode, r.cap);
	}

	/** Which looser rule said yes last (looseSafe): LOOSE_OWN / LOOSE_CARRY / LOOSE_PRIOR (Balanced), LOOSE_NONE otherwise. */
	// LOOSE_CORE = the core (Safest), LOOSE_HP = the counted HP rule (hpSafe: Safest's rule before the core)
	// RULING LOOSE_TABLE = the core at Balanced / Fast, whose worlds assume the regen table (baseline 100 +
	// data/regen.csv) and no unlisted healer: a counted hypothesis, Balanced's, never Safest's proof
	static final int LOOSE_NONE = 0, LOOSE_OWN = 1, LOOSE_CARRY = 2, LOOSE_PRIOR = 3, LOOSE_QUIET = 4, LOOSE_CORE = 5, LOOSE_HP = 6, LOOSE_TABLE = 7, LOOSE_STORY = 8;   // LOOSE_STORY: the clock stories, an added rule
	int looseRule;
	final int[] nMarkRule = new int[8];            // tests and the detail log: marks shown, by the rule that made them

	boolean looseSafe(Model m)
	{
		looseRule = LOOSE_NONE;
		int mode = modeFor(m.npcId);
		if (mode == FAST)
		{
			HpInfo h = hpInfo.get(m.raw);
			if (m.healed || scripted.contains(m.raw) || h != null && (h.heals > 0 || h.broken)) return hpSafe(m);
			return true;
		}
		if (mode != BALANCED || scripted.contains(m.raw)) return false;   // item 5: no clock on scripted healers
		// (item 5): the product rule's sure without Safest's longest-kill guard
		HpInfo hq = hpInfo.get(m.raw);
		if (!m.healed && quietOk(m.raw) && hq.quietS >= QUIET_SURE_S) { looseRule = LOOSE_QUIET; return true; }
		HealClock s = clock;
		if (s == null || m.sf == null) return false;
		// the own clock (phase from this fight's bar), proven on this id
		if (m.sf.marks[HealClock.OWN] != null && s.proven(m.raw)) { looseRule = LOOSE_OWN; return true; }
		// carry: the phase this monster's earlier lives fixed (from its first hit on), proven on this id
		if (m.sf.marks[HealClock.CARRY] != null && s.carryProven(m.raw)) { looseRule = LOOSE_CARRY; return true; }
		// the 100-tick prior (or the listed fast rate), while nothing this id did contradicts it
		if (priorSafe(m)) { looseRule = LOOSE_PRIOR; return true; }
		if (clockSafe(m)) { looseRule = LOOSE_STORY; return true; }   // CLOCK STORIES: last, so that every rule of 1.0.1 is asked before
		return false;
	}

	/*
	 * REGEN PRIOR, Balanced only. Mod Ash (Discord 9 Jul 2026, on the wiki's Guardian (CoX) page): an
	 * NPC regains 1 HP every 100 ticks unless its type has its own rate; rsmod (rate + 1 ticks) and LostCity (rate
	 * ticks) agree on the default 100: the shorter, 100, is used. Kinds the reports list as faster use their listed
	 * rate (listed: CoX guardians 8, Vasa 10, Vespula 10, Tekton 15, muttadiles 15, shamans 20, mystics 25, jewelled
	 * crabs 1, cave bugs / cave crawlers / banshees / deviant spectres 5, Count Draynor 5; the Colosseum minotaur heals
	 * 5 HP at once every 20 ticks: no prior). The prior's mark = hpSafe's with regens at most every prior ticks. Any
	 * sign of faster regen drops the id back to learning for good (saved): a bar or a kill that shows more regens since
	 * the first damage than the prior allows, regens over all its kills that fit a 5x faster clock 10x better,
	 * or a wrong DEAD made by the prior. The Prifddinas guards (~20 ticks, on no list) are dropped this way.
	 */
	static final int PRIOR = 100, PRIOR_SLACK = 2;
	static final double PRIOR_LR = 10;           // evidence for a 5x faster clock over the prior's, to drop it
	final Map<Integer, Integer> listed = new HashMap<>();   // raw id -> listed regen period (0: no prior)
	final Map<Integer, int[]> prior = new HashMap<>();      // raw id -> {regens seen in kills, their wounded ticks, dropped}
	Runnable onPrior = () -> { };
	static final String[][] LISTED_REGEN = {
		{"guardian", "8"}, {"vasa nistirio", "10"}, {"vespula", "10"}, {"vespine soldier", "10"}, {"glowing crystal", "9"},
		{"tekton", "15"}, {"muttadile", "15"}, {"lizardman shaman", "20"}, {"skeletal mystic", "25"}, {"abyssal portal", "45"},
		{"jewelled crab", "1"}, {"cave bug", "5"}, {"cave crawler", "5"}, {"banshee", "5"}, {"deviant spectre", "5"},
		{"count draynor", "5"}, {"minotaur", "0"}};

	/** The listed regen period for an NPC name (null: not listed). Names match in part, so variants are listed too. */
	static Integer listedRegen(String name)
	{
		if (name == null) return null;
		String n = name.toLowerCase();
		for (String[] e : LISTED_REGEN) if (n.contains(e[0])) return Integer.valueOf(e[1]);
		return null;
	}

	int priorPeriod(int raw)
	{
		Integer l = listed.get(raw);
		return l != null ? l : PRIOR;
	}

	boolean priorDropped(int raw)
	{
		int[] p = prior.get(raw);
		return p != null && p[2] != 0;
	}

	/*
	 * CLOCK STORIES. When does a monster regain its next HP? Four stories: RUNS one clock per monster that runs on from life to life and stands still while it is dead (but for PAUSE ticks), ANY every
	 * life starts anywhere, SPAWN the clock starts at the spawn, FIRST at the first damage. Each starts with every period of PERIODS and every position. A fight shows how many heals came by when: the health bar
	 * after every splat, the exact number at the death. Each story foretold that from the kills before and gains or loses weight by it, per type (raw id); a new type starts with what the other types showed.
	 * DEAD when the chance that the monster outlives the hits in the air (over all stories, periods and positions) is at most CLOCK_DOUBT. So a clock that runs on helps only as far as the player's own kills have
	 * proven it. Measured on 2,528 linked kills in 39 public recordings: one exact position per monster fits 2,527, with periods of 100, 50, 20 and 5 ticks. Kept for the session only, nothing is saved.
	 * A single hit whose XP names exactly the HP left was most likely cut to it, and the game cuts it again when it lands: a heal in flight saves the monster only if the roll was that very number (46 of 475 real cases).
	 */
	static final int RUNS = 0, ANY = 1, SPAWN = 2, FIRST = 3, PAUSE = 2;
	static final double CLOCK_DOUBT = 1e-3, BREAK = 1e-4, ODD = 3e-5, START = .1, WEAK = 2 / 3.;  // most doubt for a DEAD; a return breaks the clock; something no clock explains; the weight of RUNS before any kill (its rivals: the rest); my max hit now, at least this much of the biggest one seen
	static final double LISTED = 1e5;              // how much likelier a listed rate starts
	static final int[] PERIODS = {4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 27, 30, 33, 36, 40, 45, 50, 55, 60, 66, 75, 80, 90, 100};
	static final int[] POS = new int[PERIODS.length + 1];                          // where a period's positions start
	static { for (int i = 0; i < PERIODS.length; i++) POS[i + 1] = POS[i] + PERIODS[i]; }
	/** Weight of a period before any kill: as often as found on real monsters (100 and 20 ticks most, 50 and 5 some), a little for those the reports list, least for any other. */
	private static double often(int p) { return p == 100 || p == 20 ? 20 : p == 50 || p == 5 ? 5 : p >= 8 && p <= 10 || p == 15 || p == 25 || p == 45 ? .5 : .1; }

	/** What the finished kills of one type say about its clock. */
	static final class Tale
	{
		final double[][] log = new double[4][PERIODS.length];                      // per story and period: how well it foretold them (log likelihood, the period's start weight in it)
		final float[][] pos = new float[4][];                                      // SPAWN, FIRST: weight of every position (null: nothing known); RUNS has them per monster (HealClock.Chain)
		double[] share;                                                            // the stories' weights by these kills alone
		boolean off;                                                               // a DEAD by this rule was wrong: silent for this type
		Tale(Integer rate) { for (double[] l : log) for (int i = 0; i < l.length; i++) l[i] = Math.log(often(PERIODS[i]) * (rate != null && rate == PERIODS[i] ? LISTED : 1)); }
	}
	final Map<Integer, Tale> tales = new HashMap<>();                              // raw id -> its tale (this session)
	final double[] told = new double[4];                                           // the shares of all types added up
	final Map<Long, Integer> biggest = new HashMap<>();                            // my weapon and style on a type -> the biggest hit read exactly (this session)
	int turned = Integer.MIN_VALUE;                                                // the last tick whose end found me facing another monster (or none) than the tick before

	private static double sum(double[] log) { double s = 0; for (double v : log) s += Math.exp(v); return s; }

	/** The weight of a story before a type's own kills: START for RUNS, the rest for its rivals, plus what the other types showed. */
	private double start(int story, Tale t, int idx)
	{
		double sure = idx < HealClock.STATIC ? LAW : START;
		return (story == RUNS ? sure : (1 - sure) / 3) + (idx < HealClock.STATIC ? 0 : Math.max(0, told[story] - (t.share == null ? 0 : t.share[story])));
	}
	/** The weight of RUNS before any kill for a monster of the map: every one of 54 types measured in 950 public recordings keeps one clock (21,953 lives). Made ones (death spawns, armours, instances) start theirs anew. */
	static final double LAW = .997;

	/** The health bar after a splat (a miss too): so many heals have come since the first damage, at least and at most. */
	private static void clockBar(Model m, int[] bb, int now)
	{
		if (!m.fresh || m.t0 < 0 || m.healed) return;
		if (bb[1] < m.hp0()) m.odd = true;                                         // the bar does not fit the damage: this fight says nothing
		else heals(m.low, m.high, now - m.t0, bb[0] - m.hp0(), bb[1] - m.hp0());
	}

	private static void heals(List<int[]> low, List<int[]> high, int ticks, int least, int most)
	{
		if (least > (low.isEmpty() ? 0 : low.get(low.size() - 1)[1])) low.add(new int[]{ticks, least});
		while (!high.isEmpty() && high.get(high.size() - 1)[1] >= most) high.remove(high.size() - 1);
		high.add(new int[]{ticks, most});
	}

	/**
	 * A story's positions weighed by what a fight showed: old (null: nothing known) x how well each fits, every period's adding up to 1; log gets every period's likelihood. shift: the clock heals at ticks = position + shift
	 * (mod period), t0: the first damage. A monster back at full HP lets heals go by unseen, so as many heals as its first damage or more are only a lower bound.
	 */
	private static float[] weigh(float[] old, int shift, int t0, List<int[]> low, List<int[]> high, int firstDmg, double[] log)
	{
		float[] w = new float[POS[PERIODS.length]];
		for (int i = 0; i < PERIODS.length; i++)
		{
			int p = PERIODS[i], j = Math.floorMod(shift - t0 - 1, p);              // j: ticks from the one after the first damage to this position's first heal
			double sum = 0;
			int below = Integer.MAX_VALUE, from = Integer.MIN_VALUE;                      // j must be under this, that many heals by then; and at least this, not one more
			for (int[] q : low) below = Math.min(below, q[0] - (q[1] - 1) * p);
			for (int[] q : high) if (q[1] < firstDmg) from = Math.max(from, q[0] - q[1] * p);
			for (int x = POS[i]; x < POS[i + 1]; x++, j = j + 1 == p ? 0 : j + 1)
			{
				boolean fits = j < below && j >= from;
				double v = (old == null ? 1.0 / p : (1 - BREAK) * old[x] + BREAK / p) * (fits ? 1 : ODD);
				w[x] = (float) v;
				sum += v;
			}
			for (int x = POS[i]; x < POS[i + 1]; x++) w[x] /= sum;
			log[i] += Math.log(sum);
		}
		return w;
	}

	boolean lagging;                                                               // LOST TICKS: a gap came, not known yet whether a tick is missing

	/** k ticks went by uncounted, most likely (or the world itself stood still for them): every clock kept from before may stand k ticks earlier in my count now. */
	void lostTick(int k)
	{
		for (Model m : models.values()) if (m.t0 >= 0) m.odd = true;               // the fights going on say nothing about their clocks
		if (clock == null) return;
		for (HealClock.Chain c : clock.chains.values()) { c.pos = either(c.pos, k); c.pos2 = either(c.pos2, k); }
		for (Map.Entry<Integer, HealClock.Rest> e : clock.rests.entrySet()) e.setValue(new HealClock.Rest(e.getValue(), either(e.getValue().pos, k), either(e.getValue().pos2, k)));
		tells++;
	}

	/** Half as it was, half k ticks earlier. */
	private static float[] either(float[] w, int k)
	{
		if (w == null) return null;
		float[] r = new float[w.length];
		for (int i = 0; i < PERIODS.length; i++) for (int x = 0; x < PERIODS[i]; x++) r[POS[i] + x] = (w[POS[i] + x] + w[POS[i] + Math.floorMod(x + k, PERIODS[i])]) / 2;
		return r;
	}

	/** The connection broke off: ticks went by uncounted, so no clock position holds any more. */
	void lostTicks() { clk(() -> { for (HealClock.Chain c : clock.chains.values()) c.pos = c.pos2 = null; clock.rests.clear(); }); }

	/** Ticks from death (0 HP) to the return, measured per monster id in 950 public recordings (always the same: 96,484 returns, 95% to the tick). */
	static final Map<Integer, Integer> RETURNS = new HashMap<>();
	static
	{
		for (String e : ("2=17;3=17;4=17;5=17;6=14;7=14;70=75;71=75;72=75;73=75;88=44;89=44;105=20;109=95;110=95;241=36;242=36;260=20;263=20;264=20;265=36;266=36;267=36;268=36;270=35;406=17;408=17;410=17;41" +
		"1=17;417=17;419=17;423=17;427=17;428=17;429=17;430=17;433=17;434=17;435=17;436=17;437=17;438=17;439=17;440=17;441=17;442=17;443=17;445=17;446=17;447=17;464=27;486=22;487=22;520=27;" +
		"531=52;791=27;792=27;936=52;937=52;938=52;939=52;940=52;941=52;946=43;955=54;956=20;1277=37;1293=27;1294=27;1297=27;1298=27;1610=152;1612=152;1798=52;1872=22;2005=35;2006=35;2007=3" +
		"5;2008=35;2018=35;2025=35;2026=35;2027=35;2028=35;2029=35;2030=21;2031=21;2032=21;2078=34;2079=34;2080=34;2081=20;2082=20;2083=20;2085=36;2086=36;2087=36;2088=36;2089=36;2090=36;20" +
		"91=36;2092=36;2093=36;2095=32;2096=32;2098=34;2099=34;2100=34;2101=34;2102=34;2103=34;2137=17;2138=17;2139=17;2140=17;2141=17;2142=17;2463=32;2464=32;2465=32;2466=32;2467=32;2468=3" +
		"2;2517=18;2518=18;2519=18;2593=32;2594=32;2595=32;2597=32;2599=32;2601=32;2602=32;2604=32;2606=32;2608=32;2611=32;2834=37;2838=55;2840=32;2841=32;2842=32;2843=22;2919=35;3020=35;30" +
		"29=40;3030=40;3031=40;3032=40;3033=40;3034=40;3049=37;3050=37;3060=52;3061=52;3064=52;3065=52;3070=52;3071=52;3072=52;3106=27;3108=27;3233=52;3237=52;3269=52;3271=52;3274=52;3286=3" +
		"7;3287=37;3288=37;3289=37;3292=27;4184=42;4185=55;4501=34;5874=35;5877=35;5935=52;6762=17;6795=17;7206=52;7242=35;7244=35;7245=35;7246=35;7247=35;7248=35;7251=34;7252=34;7257=52;72" +
		"59=32;7260=32;7261=34;7265=75;7268=32;7277=17;7656=35;7657=35;7664=35;8611=19;8701=52;10374=34;10376=34;10435=21;10722=33;11581=42;11911=52;11916=52;11917=52;11943=52;11944=52;1194" +
		"6=52;11948=52;11949=52;").split(";")) { int i = e.indexOf('='); RETURNS.put(Integer.valueOf(e.substring(0, i)), Integer.valueOf(e.substring(i + 1))); }
	}

	private static int gcd(int a, int b) { return b == 0 ? a : gcd(b, a % b); }

	/** The ticks a death stops the clock of this type (0: not known): its usual return time, seen twice, less PAUSE. */
	private int still(int raw)
	{
		int[] g = clock.gaps.get(raw);
		if (g == null || g[1] < 2) { Integer k = RETURNS.get(raw); return k == null ? 0 : k - PAUSE; }
		return g[0] < 10 ? 0 : g[0] - PAUSE;
	}

	/** A clock's weights over its positions, laid together modulo g. */
	private static double[] fold(float[] pos, int i, int shift, int g)
	{
		double[] f = new double[g];
		for (int x = 0; x < PERIODS[i]; x++) f[Math.floorMod(x + shift, g)] += pos[POS[i] + x];
		return f;
	}
	static final double SAME_LOSS = .01;                                           // the same number, but another clock

	/** Back at the measured return time of its type, though this session has not seen that time twice yet: its clock went on, less the ticks it lay dead (null: not so). For the stories alone, 1.0.1's carry rule starts a new chain as ever. */
	float[] homeAgain(HealClock.Chain c, int raw, boolean second)
	{
		float[] at = c == null ? null : c.at(second);
		if (c == null || c.alive || at == null || c.respawn < 0 || c.raw != raw || c.respawn - c.dead != RETURNS.getOrDefault(raw, 0)) return null;
		int shift = HealClock.shift(c, PAUSE) + c.respawn - c.dead - PAUSE;
		float[] w = new float[at.length];
		for (int i = 0; i < PERIODS.length; i++) for (int x = 0; x < PERIODS[i]; x++) w[POS[i] + Math.floorMod(x + shift, PERIODS[i])] = at[POS[i] + x];
		return w;
	}

	/** Where the clock of a monster can stand whose chain starts anew: what its last chain left (SAME CLOCK), else null: nothing known. */
	float[] again(int idx, int raw, boolean second)
	{
		if (idx >= HealClock.STATIC) return null;
		HealClock.Rest r = clock.rests.get(idx);
		int still = r != null && r.raw == raw && r.gap >= 10 ? r.gap - PAUSE : still(raw);
		if (still <= 0) return null;
		if (r == null || r.raw != raw || r.at(second) == null) return null;
		float[] w = new float[POS[PERIODS.length]];
		for (int i = 0; i < PERIODS.length; i++)
		{
			int p = PERIODS[i], g = gcd(still, p);
			double[] f = fold(r.at(second), i, r.shift, g);
			for (int x = 0; x < p; x++) w[POS[i] + x] = (float) ((1 - SAME_LOSS) * f[x % g] * g / p + SAME_LOSS / p);
		}
		return w;
	}

	static final boolean WORLD = true;
	/** WORLD CLOCK: how far a monster's clock has drifted from the common start of its world (128 well known clocks in 950 public recordings): 0, 1, 2 .. 8 ticks to one side; the rest anywhere. */
	private static final double[] DRIFT = {.70, .05, .03, .025, .01, .004, .004, .004, .004};
	private static final double ANYWHERE = 1 - .70 - 2 * (.05 + .03 + .025 + .01 + 4 * .004);
	final Map<Integer, String> called = new HashMap<>();                           // raw id -> name

	/** What is known of this monster's own clock (heals at ticks = position + shift), times what the others of its name show (WORLD CLOCK). Only for the question, never kept: the others would count twice. */
	private float[] blend(Model m, float[] own, int shift)
	{
		if (m.idx >= HealClock.STATIC || clock == null) return own;
		if (second)                                                                   // the second memory: asked seldom, worked out anew
		{
			HealClock.Rest r = clock.rests.get(m.idx);
			int still = r != null && r.raw == m.raw && r.gap >= 10 ? r.gap - PAUSE : still(m.raw);
			float[] w = still <= 0 ? null : world(m.idx, m.raw, still);
			return w == null ? own : blend(own, shift, w);
		}
		if (m.worldAt != tells)
		{
			HealClock.Rest r = clock.rests.get(m.idx);
			int still = r != null && r.raw == m.raw && r.gap >= 10 ? r.gap - PAUSE : still(m.raw);
			m.world = still <= 0 ? null : world(m.idx, m.raw, still);
			m.worldAt = tells;
		}
		return m.world == null ? own : blend(own, shift, m.world);
	}

	private static float[] blend(float[] own, int shift, float[] world)
	{
		float[] w = new float[world.length];
		for (int i = 0; i < PERIODS.length; i++)
		{
			int p = PERIODS[i];
			double sum = 0;
			for (int x = 0; x < p; x++)
			{
				double v = (own == null ? 1.0 / p : own[POS[i] + x]) * world[POS[i] + Math.floorMod(x + shift, p)];
				w[POS[i] + x] = (float) v;
				sum += v;
			}
			for (int x = 0; x < p; x++) w[POS[i] + x] = sum > 0 ? (float) (w[POS[i] + x] / sum) : 1f / p;
		}
		return w;
	}

	private static double[] drift(double[] f)
	{
		int g = f.length;
		double[] r = new double[g];
		for (int y = 0; y < g; y++)
		{
			double v = DRIFT[0] * f[y] + ANYWHERE / g;
			for (int d = 1; d < DRIFT.length; d++) v += DRIFT[d] * (f[Math.floorMod(y + d, g)] + f[Math.floorMod(y - d, g)]);
			r[y] = v;
		}
		return r;
	}

	/** WORLD CLOCK: all clocks of a world were started together, and every death moves one by the same number of ticks. So a monster never met has the others' position modulo gcd(standstill, period), but for some drift. */
	private float[] world(int idx, int raw, int still)
	{
		String name = called.get(raw);
		if (name == null) return null;
		List<float[]> pos = new ArrayList<>();
		List<Integer> shift = new ArrayList<>();
		for (Map.Entry<Integer, HealClock.Chain> e : clock.chains.entrySet())
		{
			HealClock.Chain c = e.getValue();
			if (e.getKey() != idx && e.getKey() < HealClock.STATIC && c.at(second) != null && name.equals(called.get(c.raw)) && still(c.raw) == still) { pos.add(c.at(second)); shift.add(HealClock.shift(c, PAUSE)); }
		}
		for (Map.Entry<Integer, HealClock.Rest> e : clock.rests.entrySet())
		{
			HealClock.Rest c = e.getValue();
			HealClock.Chain on = clock.chains.get(e.getKey());
			if (e.getKey() != idx && c.at(second) != null && (on == null || on.at(second) == null) && name.equals(called.get(c.raw)) && still(c.raw) == still) { pos.add(c.at(second)); shift.add(c.shift); }
		}
		if (pos.isEmpty()) return null;
		float[] w = new float[POS[PERIODS.length]];
		for (int i = 0; i < PERIODS.length; i++)
		{
			int p = PERIODS[i], g = gcd(still, p);
			double[] l = new double[g];
			for (int k = 0; k < pos.size(); k++)
			{
				double[] f = drift(fold(pos.get(k), i, shift.get(k), g));
				for (int y = 0; y < g; y++) l[y] += Math.log(f[y]);
			}
			double top = Double.NEGATIVE_INFINITY, sum = 0;
			for (double v : l) top = Math.max(top, v);
			for (int y = 0; y < g; y++) sum += l[y] = Math.exp(l[y] - top);
			for (int y = 0; y < g; y++) l[y] /= sum;
			l = drift(l);
			for (int x = 0; x < p; x++) w[POS[i] + x] = (float) (l[x % g] * g / p);
		}
		return w;
	}

	/** Where a story's clock stands for this fight: its shift; the weights of its positions go to pos[0] (null: nothing known). */
	private int stands(int story, Model m, Tale t, float[][] pos)
	{
		HealClock.Chain c = m.sf == null ? null : m.sf.chain;
		boolean whole = c != null && c.raw == m.raw && clock != null && clock.chains.get(m.idx) == c;
		int spawn = m.sf == null ? Integer.MIN_VALUE : m.sf.spawn;
		pos[0] = story == RUNS && whole ? c.at(second) : story == SPAWN && spawn != Integer.MIN_VALUE || story == FIRST && m.t0 >= 0 ? t.pos[story] : null;
		return story == RUNS && whole ? HealClock.shift(c, PAUSE) : story == SPAWN && spawn != Integer.MIN_VALUE ? spawn : story == FIRST ? m.t0 : 0;
	}

	/*
	 * SECOND MEMORY. Monsters that change form when first hit begin a life in the new form with an HP that is worked out, not seen. Such lives tell where a clock stands (the first memory uses them all), but a few are misread and
	 * speak against the right story. So their types have a second one, taught by the other lives alone. Either may say DEAD; the second has to be twice as sure.
	 */
	static final int SECOND = 1 << 29;
	private boolean second;                                                        // the second memory is asked or taught

	private void teach(Model m, Tale t)
	{
		float[][] pos = new float[1][];
		for (int s = 0; s < 4; s++)
		{
			int shift = stands(s, m, t, pos);
			float[] w = weigh(pos[0], shift, m.t0, m.low, m.high, m.firstDmg, t.log[s]);
			if (s == RUNS && m.sf != null && m.sf.chain != null) { if (second) m.sf.chain.pos2 = w; else m.sf.chain.pos = w; }   // (a broken chain is never asked again)
			else if (s == FIRST || s == SPAWN && m.sf != null && m.sf.spawn != Integer.MIN_VALUE) t.pos[s] = w;
		}
	}

	private boolean secondSays(Model m, int sum, int spare, int b, int t0)
	{
		Tale t = TURNS.contains(called.get(m.raw)) ? tales.get(m.raw | SECOND) : null;
		if (t == null) return false;
		second = true;
		try { return outlives(m, t, sum, spare, b, t0) <= CLOCK_DOUBT / 2; }
		finally { second = false; }
	}

	/** A clean kill: k HP came back between its first damage and its death. */
	private void clockKill(Model m, int k)
	{
		Tale t = tales.get(m.raw);
		if (m.odd || t == null && tales.size() >= 300) return;
		if (t == null) tales.put(m.raw, t = new Tale(listed.containsKey(m.raw) ? listed.get(m.raw) : clockOf(m.raw)));
		if (clock != null) for (Map.Entry<Integer, HealClock.Chain> e : clock.chains.entrySet())
		{
			HealClock.Chain c = e.getValue();
			if (!c.alive && c.gone >= 0 && c.respawn < 0 && now - c.gone > HealClock.RESPAWN_GAP) { clock.rest(e.getKey(), c); c.pos = c.pos2 = null; }   // it will not be linked any more
		}
		int bars = m.high.size();
		heals(m.low, m.high, now - m.t0, k, k);
		teach(m, t);
		if (TURNS.contains(called.get(m.raw)) && !m.turned)                          // SECOND MEMORY: only lives that did not change form
		{
			Tale t2 = tales.get(m.raw | SECOND);
			if (t2 == null) tales.put(m.raw | SECOND, t2 = new Tale(listed.containsKey(m.raw) ? listed.get(m.raw) : clockOf(m.raw)));
			second = true;
			try { teach(m, t2); } finally { second = false; }
			double high = Double.NEGATIVE_INFINITY;
			for (double[] l : t2.log) for (double v : l) high = Math.max(high, v);
			for (double[] l : t2.log) for (int i = 0; i < l.length; i++) l[i] -= high;
		}
		double top = Double.NEGATIVE_INFINITY, all = 0;                              // keep the numbers near 0
		for (double[] l : t.log) for (double v : l) top = Math.max(top, v);
		for (double[] l : t.log) for (int i = 0; i < l.length; i++) l[i] -= top;
		double[] w = new double[4];
		for (int s = 0; s < 4; s++) all += w[s] = (s == RUNS ? START : (1 - START) / 3) * sum(t.log[s]);
		for (int s = 0; s < 4; s++) w[s] /= all;
		tell(t, t.off ? new double[]{0, 1, 0, 0} : w);
		if (debug) log.debug("KPDBG clock npc={} raw={} idx={} regained={} ticks={} bars={} links={} runs={} any={} spawn={} first={} period={} t={}", m.npcId, m.raw, m.idx, k, now - m.t0, bars,
			m.sf == null || m.sf.chain == null ? -1 : m.sf.chain.links, say(w[RUNS]), say(w[ANY]), say(w[SPAWN]), say(w[FIRST]), best(t.log[RUNS]), now);
	}

	private static String say(double v) { return String.format(java.util.Locale.ROOT, "%.4f", v); }

	private static int best(double[] log) { int b = 0; for (int i = 1; i < log.length; i++) if (log[i] > log[b]) b = i; return PERIODS[b]; }

	private int tells;                                                             // changes with every kill that counts

	private void tell(Tale t, double[] share)
	{
		tells++;
		for (int s = 0; s < 4; s++) told[s] += (share == null ? 0 : share[s]) - (t.share == null ? 0 : t.share[s]);
		t.share = share;
	}

	/** A DEAD by this rule was wrong: silent for this type, and a word against RUNS for the others. */
	private void clockWrong(int raw) { Tale t = tales.get(raw); if (t != null) { t.off = true; tell(t, new double[]{0, 1, 0, 0}); } }

	private void forgetTale(int raw) { tales.remove(raw | SECOND); Tale t = tales.remove(raw); if (t != null) tell(t, null); }

	/** Heals in the first len ticks after the first damage when the first of them comes j ticks after the start. */
	private static int beats(int j, int p, int len) { return j >= len ? 0 : (len - 1 - j) / p + 1; }

	/** The latest a hit can land, in ticks after its XP: melee MELEE_TICKS, a shot or spell as long as five clean ones of its kind took and one more (HealClock.flightBound), else PENDING_TICKS. */
	private int lands(Pending x, boolean quick)
	{
		if (quick) return MELEE_TICKS;
		int f = clock != null ? clock.flightBound(x.fc) : PENDING_TICKS;
		return x.tick + f < now ? PENDING_TICKS : f;
	}

	/** All damage it took after a tick. */
	private static int since(Model m, int tick)
	{
		int s = 0;
		if (m.sf != null) for (int i = m.sf.n - 1; i >= 0 && m.sf.dt[i] > tick; i--) s += m.sf.da[i];
		return s;
	}

	/** My weapon and style on one type of monster. */
	private static long tool(FlightCtx c, int raw) { return (long) raw << 32 | c.weapon * 31L + c.style & 0xffffffffL; }

	/** Balanced: the hits in the air are enough at every healing clock that still has a say (see CLOCK STORIES). */
	private boolean clockSafe(Model m)
	{
		if (!extra() || m.maxHp <= SMALL || misled.contains(m.raw)) return false;
		Tale t = tales.get(m.raw);
		if (t == null && clockOf(m.raw) > 0) tales.put(m.raw, t = new Tale(clockOf(m.raw)));   // its period is measured
		HpInfo h = hpInfo.get(m.raw);
		Integer rate = listed.get(m.raw);
		if (t == null || t.off || !m.fresh || m.healed || m.earlyDone || rate != null && rate <= 0 || h != null && (h.heals > 0 || h.broken)) return false;
		if (lagging || turned >= now - 1 && !m.showing || now - wrongAt <= PENDING_TICKS) return false;                                       // I turned this tick or the last, so this hit may be on another monster
		Due d = dues.get(m.idx);
		boolean quick = d != null && !d.hits.isEmpty();                            // only melee hits in the air: they land within MELEE_TICKS
		if (quick) for (int[] x : d.hits) quick &= x[3] == 1;
		if (quick) for (Pending x : m.pend) quick &= known(x);
		int sum = 0, b = now, t0 = m.t0 >= 0 ? m.t0 : now;
		for (Pending x : m.pend) { sum += x.left; b = Math.max(b, near && onTime(x) ? x.land : x.tick + lands(x, quick)); }
		int spare = sum - m.hp0();                                                 // so many heals may come before the last hit lands
		if (spare < 0) return false;
		if (m.pend.size() == 1 && !m.pend.peekFirst().multi && sum >= m.maxHp) return true;
		if (m.odd) return false;
		long asked = ((((now * 131L + sum) * 131L + b) * 131L + m.hp0()) * 131L + m.high.size()) * 131L + tells;   // drawn many times a tick, worked out once
		int q = near ? 1 : 0;
		if (asked != m.clockAsked[q]) { m.clockSays[q] = outlives(m, t, sum, spare, b, t0) <= CLOCK_DOUBT || secondSays(m, sum, spare, b, t0); m.clockAsked[q] = asked; }
		return m.clockSays[q];
	}

	/** The chance that a monster outlives the hits in the air (sum damage, the last lands by tick b, spare heals may come by then), over all stories, periods and positions. 1: no clock explains what this fight showed. */
	private double outlives(Model m, Tale t, int sum, int spare, int b, int t0)
	{
		// one single hit: the HP it was rolled on (was + the heals by then) is at least its damage. Read exactly and equal to that HP, it was cut there from any of `room` higher rolls (or was that very roll)
		Pending one = m.pend.size() == 1 ? m.pend.peekFirst() : null;
		if (one != null && (one.multi || one.left != one.amount || one.tick < t0)) one = null;
		int was = one == null ? 0 : m.hp0() + since(m, one.tick), room = one == null || one.hi != one.amount || one.fc == null ? 1 : Math.max(1, (int) (biggest.getOrDefault(tool(one.fc, m.raw), 0) * WEAK) - one.amount + 1);
		float[][] pos = new float[1][];
		double lives = 0, all = 0, before = 0;
		for (int s = 0; s < 4; s++)
		{
			double[] l = t.log[s].clone();
			int shift = stands(s, m, t, pos);
			if (s == RUNS) pos[0] = blend(m, pos[0], shift);
			float[] w = weigh(pos[0], shift, t0, m.low, m.high, m.firstDmg, l);
			double start = start(s, t, m.idx);
			before += start * sum(t.log[s]);
			for (int i = 0; i < PERIODS.length; i++)
			{
				double each = start * Math.exp(l[i]), saved = 0, total = 0;
				int p = PERIODS[i], j = Math.floorMod(shift - t0 - 1, p);
				for (int x = POS[i]; x < POS[i + 1]; x++, j = j + 1 == p ? 0 : j + 1)
				{
					if (one == null) { total += w[x]; if (j + spare * p < b - t0) saved += w[x]; continue; }   // spare + 1 heals by then
					int then = beats(j, p, one.tick - t0), had = was + then;         // its HP when that hit was rolled
					double v = w[x] * (one.amount > had ? ODD : one.amount == had ? room : 1);
					total += v;
					saved += one.amount < had ? v : one.amount == had ? v * Math.min(1, (beats(j, p, b - t0) - then) / (double) room) : 0;
				}
				all += each * total;
				lives += each * saved;
			}
		}
		return all > 1e-3 * before ? lives / all : 1;
	}

	/** Balanced: hpSafe's rule with regens at most every priorPeriod ticks (see REGEN PRIOR), on kinds never seen regen. */
	boolean priorSafe(Model m)
	{
		int p = priorPeriod(m.raw);
		if (p <= 0 || m.healed || priorDropped(m.raw)) return false;
		HpInfo h = hpInfo.get(m.raw);
		// only kinds without a learned period: once regens were seen 's period bounds), Safest's rule knows more
		if (h != null && (h.heals > 0 || h.broken || h.high > 0 || h.p2 > 0)) return false;
		int sum = 0, b = now;
		for (Pending x : m.pend) { sum += x.left; b = Math.max(b, landBy(x)); }
		int u = upper(m, b, p);
		return sum >= (m.pend.size() == 1 && !m.pend.peekFirst().multi ? Math.min(m.maxHp, u) : u);
	}

	/** k regens seen within window ticks since its first damage: more than the prior allows drops it. */
	void priorCheck(int raw, int k, int window, String why)
	{
		int p = priorPeriod(raw);
		if (p > 0 && k >= 2 && (long) (k - 1) * p > window + PRIOR_SLACK) demotePrior(raw, why);
	}

	/** A clean kill of a monster first seen at full HP: k regens in the n ticks between its first damage and death. */
	void priorKill(int raw, int k, int n)
	{
		int[] e = prior.get(raw);
		if (e == null) { if (prior.size() >= 400) return; prior.put(raw, e = new int[3]); }
		if (e[2] != 0) return;
		e[0] += k; e[1] += n + PRIOR_SLACK;
		onPrior.run();
		priorCheck(raw, k, n, "kill");
		int p = priorPeriod(raw);
		if (e[2] == 0 && p > 0 && fasterOdds(p, e[0], e[1]) > PRIOR_LR) demotePrior(raw, "rate " + e[0] + "/" + e[1]);
	}

	/**
	 * How much better k regens in t wounded ticks fit a clock 5x faster than every p ticks (Poisson likelihood ratio;
	 * the Prifddinas guards: 20 ticks against the default 100). A real p-tick kind passes 10 with chance under 1 in 10
	 * however long it is watched (a likelihood ratio's bound), and that only costs its prior marks.
	 */
	static double fasterOdds(int p, int k, int t)
	{
		double q = Math.max(1, p / 5.0);
		return Math.exp(k * Math.log(p / q) - t * (1 / q - 1.0 / p));
	}

	void demotePrior(int raw, String why)
	{
		int[] e = prior.get(raw);
		if (e == null) { if (prior.size() >= 400) return; prior.put(raw, e = new int[3]); }
		if (e[2] != 0) return;
		e[2] = 1;
		onPrior.run();
		if (debug) log.debug("KPDBG prior-drop raw={} why={} regens={} ticks={} t={}", raw, why, e[0], e[1], now);
	}

	static final String SAVED_P1 = "p1;";

	/** "p1;raw=regens:ticks:dropped;" */
	String savePrior()
	{
		StringBuilder sb = new StringBuilder(SAVED_P1);
		for (Map.Entry<Integer, int[]> e : new java.util.TreeMap<>(prior).entrySet())
			sb.append(e.getKey()).append('=').append(e.getValue()[0]).append(':').append(e.getValue()[1]).append(':').append(e.getValue()[2]).append(';');
		return sb.toString();
	}

	void loadPrior(String s)
	{
		prior.clear();
		if (s == null || !s.startsWith(SAVED_P1)) return;
		for (String part : s.substring(SAVED_P1.length()).split(";"))
		{
			try
			{
				int eq = part.indexOf('=');
				if (eq <= 0) continue;
				String[] v = part.substring(eq + 1).split(":");
				if (v.length != 3) continue;
				int[] e = {Integer.parseInt(v[0]), Integer.parseInt(v[1]), Integer.parseInt(v[2]) != 0 ? 1 : 0};
				if (e[0] < 0 || e[1] < 0 || prior.size() >= 400) continue;
				prior.put(Integer.parseInt(part.substring(0, eq)), e);
			}
			catch (RuntimeException ignored) { }   // a corrupt saved value is skipped
		}
	}

	/*
	 * party damage sharing (PartyLedger): the HP rule with teammates' hits in flight. Read only: it
	 * changes nothing the solo rules read. team = the LOW ends of the teammate hits counted, horizon = the latest tick
	 * any of them can land (its expiry in my ticks). Teammate hits are multi-hit pendings here: no single-hit or max-HP
	 * shortcut, and a healer (or a broken bound) is never marked. My own hits count only where the solo rule would
	 * count them (a checked kind, no verdict held); else they are left out (a mark only comes later). partyB: the
	 * horizon b the last call used (the would-mark is judged after it).
	 */
	int partyB = -1;

	boolean partySafe(Model m, int team, int horizon)
	{
		partyB = -1;
		if (m == null || team <= 0 || m.unreliable || m.zeroBar || m.doubt || m.doubtful() || m.maxHp >= BIG && m.seenOk * 5 < m.maxHp) return false;
		boolean mine = !m.pend.isEmpty() && checked(m.npcId) && !holding(m.npcId);
		long sum = team;
		int b = Math.max(now, horizon);
		if (mine) for (Pending x : m.pend) { sum += x.left; b = Math.max(b, x.tick + PENDING_TICKS); }
		partyB = b;
		HpInfo h = hpInfo.get(m.raw);
		if (m.healed || scripted.contains(m.raw) || h != null && (h.heals > 0 || h.broken)) return false;
		boolean quiet = quietOk(m.raw);
		// hpSafe's old rule (the model's HP, within the longest regen-free kill), its quiet rule, else upper()
		if (quiet && h.quietS >= QUIET_SURE_S && b - (m.t0 >= 0 ? m.t0 : now) <= h.p1) return m.hp - sum <= 0;
		if (quiet) return sum >= upper(m, b, Math.max(QUIET_PERIOD, period(m.raw)));
		return sum >= upper(m, b);
	}

	/** the sender rule: a hit of mine others may count = one my own marks count (single, trusted, in flight, no doubt). */
	boolean shareable(Model m, Pending p)
	{
		return m != null && p != null && !p.multi && p.amount >= 1 && p.got == 0 && !p.sawSmaller && !p.voided && m.pend.contains(p)
			&& !m.unreliable && !m.doubt && !m.doubtful() && checked(m.npcId) && !holding(m.npcId);
	}

	/** the HP bound now and the model's HP, for "a bar / HUD lowered it" (null: no model). */
	int[] bound(int idx)
	{
		Model m = models.get(idx);
		return m == null ? null : new int[]{upper(m, now), m.hp};
	}

	/** Every condition of predictedDead but hpSafe (the healing clock asks its candidate clocks in place of hpSafe). */
	boolean markable(Model m)
	{
		return !m.unreliable && !m.zeroBar && !m.pend.isEmpty() && m.predicted() <= 0 && checked(m.npcId)
			&& !holding(m.npcId)
			&& !m.doubt && !m.doubtful() && (m.maxHp < BIG || m.seenOk * 5 >= m.maxHp);
	}

	private void resolve(Model m, Pending p, int actual)
	{
		if (actual < 0) actual = p.got;
		// no decoder.confirm(): a thrall splat of the right size would teach it the wrong tenths (tested: that
		// is how early marks happened). The XP chain alone pins single hits down.
		if (p.exact && !p.voided && (p.mod == 0 || p.mod == bonusFor(m.npcId)))   // no credit across a bonus change
		{
			p.cleanAtVerdict = clean(m, p);
			if (actual == p.amount || p.cleanAtVerdict) count(m.npcId, p, actual == p.amount);
			else if (p.counted == 0) neutral(m, p, "mixed");                       // other splats of mine in its window
		}
		proof(m, p, actual);
		if (p.learnable) feed(m.npcId, p.delta, actual);
	}

	void countForTest(int npcId, Pending p, boolean match) { count(npcId, p, match); }
	void feedForTest(int npcId, int delta, int actual) { feed(npcId, delta, actual); }

	/** d is in the list; a null list (cut short) holds everything. */
	private static boolean has(int[] list, int d)
	{
		if (list == null) return true;
		for (int x : list) if (x == d) return true;
		return false;
	}

	private void count(int npcId, Pending p, boolean match)
	{
		int[] c = checks.computeIfAbsent(npcId, k -> new int[4]);
		if (p.counted == 1) { c[0]--; c[2] -= p.amount; if (p.proof) c[3]--; nMatch--; }   // a late extra splat: not a match after all
		else if (p.counted == 2) { c[1]--; nMiss--; }
		p.counted = match ? 1 : 2;
		p.proof = false;
		if (debug) log.debug("KPDBG check npc={} match={} matches={} misses={} damage={}", npcId, match, c[0] + (match ? 1 : 0), c[1] + (match ? 0 : 1), c[2] + (match ? p.amount : 0));
		if (match)
		{
			nMatch++;
			c[0]++; c[2] += p.amount;
			// table and learned bonuses must also rule out one step lower (see need())
			boolean possible = has(p.alt, p.amount) || (learned.containsKey(npcId) || inTable(npcId)) && has(p.altDown, p.amount);
			// clean single hits only (see PROOFS)
			// and a clean window (no other splat of mine while it flew), as for a miss
			if (!possible && !p.multi && p.strayTaken == 0 && !p.sawSmaller && p.cleanAtVerdict) { c[3]++; p.proof = true; }
			maybeTrust(npcId);
			onProgress.run();
			return;
		}
		c[1]++;
		nMiss++;
		zeroEnds(npcId);                               // the first contradiction ends the listed 0%
		missWhy.merge(why + (p.sawSmaller ? "+smaller" : "") + (p.strayTaken > 0 ? "+stray" : "") + (p.multi ? "+multi" : ""), 1, Integer::sum);
		onProgress.run();
		resetChain();
		// a trusted kind stops at its first miss (only clean contradictions and "only smaller splats
		// by the 8-tick timeout" are misses now). It used to keep its trust until misses outnumbered a quarter of its
		// matches: with 100 matches it could absorb 24 misses while a changed bonus kept marking.
		if (trusted.remove(npcId) != null | sessionUntrusted.remove(npcId) != null)
		{
			if (debug) log.debug("KPDBG untrust npc={} why=miss matches={} misses={}", npcId, c[0], c[1]);
			onTrustChange.run();
		}
		voidKind(npcId);
		coreWithdraw(npcId, null);                     // release review: its core lives read the old bonus
		// The learner starts at the first miss ; it waited for a second one). Low monsters never get a learner:
		// their bonus is 1.0 (level gate above), and with hits of 1-3 nearly every bonus fits the samples, so the
		// learner picked too-high ones (the simulator: goblins "learned" 1.1-1.475). A wrong learned bonus also feeds the
		// shared hidden-tenths chain and spoiled decodes on other monsters.
		if (learn && !small.contains(npcId) && !learners.containsKey(npcId) && !exhausted.contains(npcId))
		{
			Integer was = learned.remove(npcId);
			learnFrom.put(npcId, was != null ? -was : baseBonus(npcId));   // negative: it was a learned bonus
			learners.put(npcId, new Learner());
		}
	}

	/** Trust a kind that met its bar, but not while a contradiction of it is held that may still be a miss. */
	private void maybeTrust(int npcId)
	{
		if (!trusted.containsKey(npcId) && checked(npcId) && !holding(npcId)) { trusted.put(npcId, bonusFor(npcId)); sessionUntrusted.remove(npcId); onTrustChange.run(); }
	}

	/**
	 * the hits of this kind still in flight were read under the bonus a miss just disproved: they give no more
	 * verdicts (they can't count towards a fresh start) and, with the kind's trust gone, no marks. Their splats are
	 * still paired to them and their samples still go to the learner.
	 */
	private void voidKind(int npcId)
	{
		for (Model m : models.values())
			if (m.npcId == npcId)
			{
				for (Pending x : m.pend) x.voided = true;
				for (Pending x : m.wait) x.voided = true;
				for (Pending x : m.held) x.voided = true;
			}
	}

	/** The bonus a kind has without anything learned or trusted: the table's, else the 1.0 guess. */
	int baseBonus(int npcId)
	{
		Integer t = tableBonus(npcId);
		return t == null ? 1000 : t;
	}

	/**
	 * the table's bonus for a kind key: a look-alike kind registered by the plugin (kinds), else a raw NPC id
	 * (the tests, the simulator and old logs use raw ids). null = not in the table (the 1.0 guess); 0 = no prediction.
	 */
	Integer tableBonus(int key)
	{
		Integer v = kinds.get(key);
		return v != null ? v : table.get(key);
	}

	/** A real table bonus (not the guess, not "no prediction"). */
	boolean inTable(int key)
	{
		Integer v = tableBonus(key);
		return v != null && v > 0;
	}

	/** the plugin never predicts this kind (no or reduced XP, or a bonus that depends on the monster's state). */
	boolean noPredict(int key)
	{
		Integer v = tableBonus(key);
		return v != null && v <= 0;
	}

	/**
	 * both saved lists start with "v3;". Older lists (no version, or "v2;") were made under older
	 * rules and other kind numbers (the kind now includes the bonus, table monsters share look-alike kinds too):
	 * they load as empty, once (every kind starts over).
	 */
	static final String SAVED_V3 = "v3;";

	String saveTrusted()
	{
		StringBuilder sb = new StringBuilder(SAVED_V3);
		int n = 0;
		Map<Integer, Integer> all = new java.util.LinkedHashMap<>(trusted);   // an EARLY's untrusted kinds stay untrusted
		for (Map.Entry<Integer, Integer> e : all.entrySet())
		{
			if (n++ >= 400) break;
			sb.append(e.getKey()).append('=').append(e.getValue()).append(';');
		}
		return sb.toString();
	}

	/** A list without "v3;" is older and loads as empty (see SAVED_V3). */
	void loadTrusted(String s)
	{
		trusted.clear();
		sessionUntrusted.clear();
		if (!s.startsWith(SAVED_V3)) return;
		for (Map.Entry<Integer, Integer> e : Hits.parse(s.substring(SAVED_V3.length())).entrySet())
			if (e.getValue() > 0) trusted.put(e.getKey(), e.getValue());
	}

	/**
	 * Checks still short of the bar, kept between sessions ~12 cows in one session never reached the
	 * 6 hits / 120 damage a 1.0-guess monster needs, and the count started from zero at every start). Only kinds
	 * without a single miss are kept, so a miss still wipes the progress, as it does inside one session.
	 * Value = matches:damage:proofs, after "v3;" (older lists load as empty, see SAVED_V3).
	 */
	String saveProgress()
	{
		StringBuilder sb = new StringBuilder(SAVED_V3);
		int n = 0;
		for (Map.Entry<Integer, int[]> e : checks.entrySet())
		{
			int[] c = e.getValue();
			if (c[1] != 0 || c[0] <= 0 || trusted.containsKey(e.getKey())) continue;
			// counted under a bonus the learner found, which is not kept: after a restart these matches would count
			// for the table's / the 1.0 guess's bonus instead, the very bonus the splats had disproved
			if (learned.containsKey(e.getKey())) continue;
			if (n++ >= 400) break;
			sb.append(e.getKey()).append('=').append(c[0]).append(':').append(c[2]).append(':').append(c[3]).append(';');
		}
		return sb.toString();
	}

	void loadProgress(String s)
	{
		if (!s.startsWith(SAVED_V3)) return;
		for (String e : s.substring(SAVED_V3.length()).split(";"))
		{
			int i = e.indexOf('=');
			if (i <= 0) continue;
			try
			{
				int id = Integer.parseInt(e.substring(0, i).trim());
				String[] v = e.substring(i + 1).trim().split(":");
				if (v.length != 3) continue;
				int[] c = {Integer.parseInt(v[0]), 0, Integer.parseInt(v[1]), Integer.parseInt(v[2])};
				if (c[0] <= 0 || c[2] < 0 || c[3] < 0 || trusted.containsKey(id)) continue;
				checks.put(id, c);
			}
			catch (RuntimeException ignored) { }   // a corrupt saved value is skipped, never stops startUp
		}
	}
}
