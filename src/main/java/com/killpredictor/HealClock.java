package com.killpredictor;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The healing timer behind "Kill marks on healing monsters: Balanced". Some monsters regain 1 HP every so many ticks
 * (Prifddinas guards: about every 20-23 ticks, each with a phase of its own), so a DEAD mark that is sure whatever the
 * monster regains while the killing hits fly (Safest) is rare on them. This class learns each NPC id's regen period
 * from its clean kills (hypotheses: a period of 12-40 ticks, a phase, a regen before or after that tick's hitsplats;
 * HP errors summed over the killing splat, the killing hit's XP and the health bar) and, in a fight, the phase from
 * that monster's own bar. Where every best-fitting hypothesis agrees the hits in flight cover the most HP the monster
 * can have when they land, it has a would-mark (KPDBG CLOCKMARK in the detail log), scored later: ok, lucky (died, but
 * with more HP than the clock allowed), early or void. Balanced marks with it only on ids whose timer has proven itself
 * (ownScore, proven()); a lucky or early one discards the timer, which is then learned again.
 */
final class HealClock
{
	private static final Logger log = LoggerFactory.getLogger(HealClock.class);

	static final int PMIN = 12, PMAX = 40, PN = PMAX - PMIN + 1;
	static final String[] RULES = {"global", "spawn", "firstdmg", "own", "carry"};
	static final int GLOBAL = 0, SPAWN = 1, FIRSTDMG = 2, OWN = 3, CARRY = 4, NR = 5;
	static final int MIN_KILLS = 2, RESPAWN_GAP = 60, MAX_IDS = 200;
	static final int[] OFF = new int[PN + 1];               // hypothesis (P, phase): OFF[P - PMIN] + phase
	static { for (int i = 0; i < PN; i++) OFF[i + 1] = OFF[i] + PMIN + i; }
	static final int H = OFF[PN];                            // 754 (x2 orders)
	static final int LAND = 0, END = 1;

	final Brain brain;
	/** raw id -> {global, spawn, firstdmg} error sums over 2 * H hypotheses, own: 2 * PN (per period and order) */
	final Map<Integer, int[][]> acc = new HashMap<>();
	/** raw id -> kills counted per rule (global: this session) */
	final Map<Integer, int[]> kills = new HashMap<>();
	final Map<Integer, Integer> lastGone = new HashMap<>(), spawnAt = new HashMap<>();
	final java.util.Set<String> refutedLogged = new java.util.HashSet<>();
	final int[] would = new int[NR], ok = new int[NR], early = new int[NR], lucky = new int[NR], voids = new int[NR];
	java.util.List<String> lines;                  // tests: the KPDBG lines are also kept here (the simulator prints them)
	int nKills, nEvals;                            // tests: kills taken as evidence, evaluations (the healing clock not idle)

	/*
	 * FLIGHT when can the hits in flight land? hpSafe allows PENDING_TICKS (8) after the XP; the 3 logs
	 * show far less. Tumeken's shadow: XP to splat = 3 + floor((1 + dist) / 3) ticks (the wiki's magic hit delay
	 * 1 + floor((1 + dist) / 3), +1 for the splat after the XP tick, +1 on NPCs): exactly that in 106 of 108 landings,
	 * one tick less in 2 (dist 8 and 11: the monster or I moved), never more. Other attacks (weapon, style, animation,
	 * dist): the longest of LEARN_N+ clean landings + 1. Unknown (or over MAX_DIST tiles, another plane): 8. A clean
	 * landing later than its bound sends that key back to 8 for good, and FORMULA_OVERS such keys the whole formula
	 * (one splat paired with the wrong hit must not cost every distance); a hit not landed by its bound gets 8 again.
	 */
	static final int TUMEKEN = 27275, LEARN_N = 5, MAX_FLIGHT_KEYS = 500, MAX_DIST = 30, FORMULA_OVERS = 3;
	final Map<String, int[]> flights = new HashMap<>();             // FlightCtx key -> {clean landings, longest ticks}
	final java.util.Set<String> over = new java.util.HashSet<>();  // keys ("w:27275": the formula) a landing outran
	final int[] gained = new int[NR];              // would-marks that the old 8-tick window would not have made
	int nTimed, nOver, formulaOvers;               // landings timed, later than their bound (Tumeken's: formulaOvers)
	int nProjOver;                                 // projectile ids a landing outran

	HealClock(Brain brain) { this.brain = brain; }

	/*
	 * the "own" rule's record per raw id, for "Kill marks on healing monsters: Balanced". ownScore =
	 * {ok, strikes, ok since the last strike}. A would-mark scored ok counts for it. A lucky one (died, but with more
	 * HP than the clock allowed) or an early one means the timer is wrong: it is discarded and learned again
	 * (discard: the own rule's evidence for that id goes, a strike is added). Balanced marks with the own clock only
	 * on ids with BALANCED_PROOF << strikes ok would-marks since then (3, 6, 12, 24); FORGIVE ok ones in a row take a
	 * strike back. The record is saved (saveOwn, key "healclock"), so it is learned once, not per start.
	 */
	static int BALANCED_PROOF = 3;
	static final int MAX_STRIKES = 3;
	final Map<Integer, int[]> ownScore = new HashMap<>();   // raw id -> {ok, strikes, ok since the last strike}
	Runnable onChange = () -> { };
	static final String SAVED_C1 = "c1;";

	boolean proven(int raw)
	{
		int[] s = ownScore.get(raw);
		return s != null && s[0] >= BALANCED_PROOF << Math.min(s[1], MAX_STRIKES);
	}

	private void scoreOwn(Model m, boolean ok)
	{
		if (!ok) { discard(m.raw, "wrong"); return; }
		int[] sc = ownScore.computeIfAbsent(m.raw, x -> new int[3]);
		sc[0]++;
		if (++sc[2] >= Brain.FORGIVE && sc[1] > 0) { sc[1]--; sc[2] = 0; }
		onChange.run();
	}

	/** The own timer of this id was wrong: its evidence goes (learned again from the next kills), one strike more. */
	void discard(int raw, String why)
	{
		int[] sc = ownScore.computeIfAbsent(raw, x -> new int[3]);
		sc[0] = 0; sc[1] = Math.min(sc[1] + 1, 30); sc[2] = 0;
		int[][] a = acc.get(raw);
		if (a != null) Arrays.fill(a[OWN], 0);
		int[] n = kills.get(raw);
		if (n != null) n[OWN] = 0;
		if (logging()) emit("CLOCK own-discard raw=" + raw + " why=" + why + " strikes=" + sc[1] + " t=" + brain.now);
		onChange.run();
	}

	/** A Fast mark was wrong: the timer must prove itself again before Balanced uses it. Returns the old ok count. */
	int reprove(int raw)
	{
		int[] sc = ownScore.get(raw);
		if (sc == null) return 0;
		int was = sc[0];
		sc[0] = 0;
		onChange.run();
		return was;
	}

	void restoreOk(int raw, int ok)
	{
		int[] sc = ownScore.get(raw);
		if (sc != null) { sc[0] = Math.max(sc[0], ok); onChange.run(); }
	}

	/** Forget the own rule's record of one raw id (null: of every id). */
	void forgetOwn(Integer raw)
	{
		if (raw == null) { ownScore.clear(); acc.clear(); kills.clear(); carryScore.clear(); carryAcc.clear(); gaps.clear(); chains.clear(); }
		else { ownScore.remove(raw); acc.remove(raw); kills.remove(raw); carryScore.remove(raw); carryAcc.remove(raw); gaps.remove(raw); chains.values().removeIf(c -> c.raw == raw); }
		onChange.run();
	}

	/** "c1;raw=kills:ok:strikes:since:e0,e1,..;" (e = the own rule's error sum per period and order, 2 * PN values). */
	String saveOwn()
	{
		java.util.TreeSet<Integer> ids = new java.util.TreeSet<>(ownScore.keySet());
		for (Map.Entry<Integer, int[]> e : kills.entrySet()) if (e.getValue()[OWN] > 0) ids.add(e.getKey());
		StringBuilder sb = new StringBuilder(SAVED_C1);
		for (int raw : ids)
		{
			int[] n = kills.get(raw), sc = ownScore.get(raw);
			int[][] a = acc.get(raw);
			sb.append(raw).append('=').append(n == null ? 0 : n[OWN]);
			for (int i = 0; i < 3; i++) sb.append(':').append(sc == null ? 0 : sc[i]);
			sb.append(':');
			if (a != null) for (int i = 0; i < 2 * PN; i++) sb.append(i > 0 ? "," : "").append(a[OWN][i]);
			sb.append(';');
		}
		return sb.toString();
	}

	void loadOwn(String s)
	{
		if (s == null || !s.startsWith(SAVED_C1)) return;
		for (String part : s.substring(SAVED_C1.length()).split(";"))
		{
			try
			{
				int eq = part.indexOf('=');
				if (eq <= 0) continue;
				int raw = Integer.parseInt(part.substring(0, eq));
				String[] f = part.substring(eq + 1).split(":", -1);
				int k = Integer.parseInt(f[0]), ok = Integer.parseInt(f[1]), st = Integer.parseInt(f[2]), since = Integer.parseInt(f[3]);
				if (ok < 0 || st < 0 || since < 0) continue;
				if (ok > 0 || st > 0 || since > 0) ownScore.put(raw, new int[]{ok, st, since});
				if (k > 0 && !f[4].isEmpty() && acc.size() < MAX_IDS)
				{
					String[] v = f[4].split(",");
					if (v.length != 2 * PN) continue;
					int[] own = new int[2 * PN];
					for (int i = 0; i < own.length; i++) own[i] = Integer.parseInt(v[i]);
					acc.put(raw, new int[][]{null, null, null, own});
					int[] n = new int[4];
					n[OWN] = k;
					kills.put(raw, n);
				}
			}
			catch (RuntimeException ignored) { }   // a corrupt saved value is skipped
		}
	}

	private boolean logging() { return brain.debug || lines != null; }

	private void emit(String s)
	{
		if (brain.debug) log.debug("KPDBG {}", s);
		if (lines != null) lines.add("KPDBG " + s);
	}

	/*
	 * CARRY rsmod (ISC) and LostCity (MIT) both keep one regen clock per NPC that damage and respawn never
	 * reset; it only runs while the NPC is alive (it stops while dying and dead), and NPC Health Regen Timer (BSD-2)
	 * models the same. So a monster's phase carries over from one life to the next, shifted by the ticks it was dead
	 * (respawn tick - death tick - adj, adj 0..2 learned): its chain of lives in this session has ONE phase. The 3 real
	 * logs (splat-tick bars, chains only over clean links): error 0 over all 25 guard fights at P=20 pre-hit, adj 2 (the
	 * only fit; the clock stops 30 ticks per death = the wiki's respawn time). Hypotheses (order, adj, P, phase in alive
	 * time) per chain; the raw id's sum over its chains of each chain's best per (order, adj, P). A life links only
	 * after a seen death, its despawn, and the first spawn after that within RESPAWN_GAP ticks whose gap from the death
	 * is this id's usual one (seen before); a despawn while alive, a second spawn, another id, a new form, a loading
	 * screen or a new session break the chain (the monster may have died unseen or been seen late).
	 */
	static final int NADJ = 3;
	static final class Chain
	{
		final int raw;
		float[] pos;                               // CLOCK STORIES: weight of every position of its clock that runs on (null: nothing known)
		float[] pos2;                              // ... by the lives that did not change form (SECOND MEMORY)
		float[] at(boolean second) { return second ? pos2 : pos; }
		int cum, links, kills;                     // clock ticks stopped before this life (gaps summed), links, evidence kills
		int dead = -1, gone = -1, respawn = -1;    // after a death: its tick, the despawn, the respawn
		int gap;                                   // SAME CLOCK: ticks from its death to its return, as seen at a link
		boolean alive;
		final int[] err = new int[2 * NADJ * H];  // error per (order, adj, P, phase in alive time)
		final int[] min = new int[2 * NADJ * PN]; // its best per (order, adj, P), as added to the raw id's sum
		Chain(int raw) { this.raw = raw; }
	}
	final Map<Integer, Chain> chains = new HashMap<>();          // NPC index -> its chain (this session)
	final Map<Integer, int[]> carryAcc = new HashMap<>();        // raw id -> sum over its chains of their best errors
	/** raw id -> {ok would-marks, strikes, ok since the last strike, evidence kills} (as ownScore) */
	final Map<Integer, int[]> carryScore = new HashMap<>();
	final Map<Integer, int[]> gaps = new HashMap<>();            // raw id -> {its usual respawn gap, times seen}
	int nLinks, nBreaks, nCarryKills;

	/**
	 * SAME CLOCK. What stays known of a monster's clock when its chain ends without a proper return (it left view alive, a loading screen, an unusual return). Every death stops the clock for the same
	 * number of ticks, its return time less PAUSE. So however often it dies unseen, its position stays the same modulo the greatest common divisor of that number and the period: 450 of 450 monsters met twice in
	 * 950 public recordings (45 by chance).
	 */
	static final class Rest
	{
		final int raw, shift, gap;
		final float[] pos, pos2;
		Rest(Chain c) { raw = c.raw; shift = shift(c, Brain.PAUSE); gap = c.gap; pos = c.pos; pos2 = c.pos2; }
		Rest(Rest r, float[] w, float[] w2) { raw = r.raw; shift = r.shift; gap = r.gap; pos = w; pos2 = w2; }
		float[] at(boolean second) { return second ? pos2 : pos; }
	}
	static final int STATIC = 33000;                             // numbers of the monsters that belong to the map: they keep their number for good, made ones have higher numbers and hand them on
	final Map<Integer, Rest> rests = new HashMap<>();            // NPC index -> the rest of its last chain (this session)

	void rest(int idx, Chain c)
	{
		if (c != null && (c.pos != null || c.pos2 != null) && idx < STATIC && (rests.size() < 400 || rests.containsKey(idx))) rests.put(idx, new Rest(c));
	}

	/** Is gap (respawn - death) this id's usual one? The first gap seen is only noted; a different one replaces a gap seen once. */
	boolean usualGap(int raw, int gap)
	{
		int[] g = gaps.get(raw);
		if (g != null && g[0] == gap) { g[1]++; return true; }
		if (g == null || g[1] <= 1) { if (gaps.size() < MAX_IDS || g != null) gaps.put(raw, new int[]{gap, 1}); onChange.run(); }
		return false;
	}

	void breakChain(int idx, String why)
	{
		Chain c = chains.remove(idx);
		if (c == null) return;
		rest(idx, c);
		if (c.dead >= 0 || c.links > 0) nBreaks++;
		if (logging() && c.kills > 0) emit("CLOCK carry-break raw=" + c.raw + " idx=" + idx + " why=" + why + " links=" + c.links + " t=" + brain.now);
	}

	/** A loading screen (the plugin drops every model without a despawn): every chain breaks. */
	void loading()
	{
		for (Map.Entry<Integer, Chain> e : chains.entrySet()) rest(e.getKey(), e.getValue());
		chains.clear();
	}

	/** The monster was seen dead (bar 0): its chain waits for the respawn. */
	private void carryDead(Model m, int now)
	{
		Chain c = m.sf == null ? null : m.sf.chain;
		if (c == null || !c.alive || chains.get(m.idx) != c) return;
		c.alive = false; c.dead = now; c.gone = -1; c.respawn = -1;
	}

	static int shift(Chain c, int adj) { return c.cum - c.links * adj; }

	/** A clean kill (HealClock.kill): its errors per absolute phase e go to its chain at the phase in alive time. */
	private void carryKill(Model m, ClockFight f, int[] e)
	{
		Chain c = f.chain;
		if (c == null || c.raw != m.raw) return;
		int[] acc = carryAcc.get(m.raw);
		if (acc == null)
		{
			if (carryAcc.size() >= MAX_IDS) return;
			carryAcc.put(m.raw, acc = new int[2 * NADJ * PN]);
		}
		for (int o = 0; o < 2; o++)
			for (int adj = 0; adj < NADJ; adj++)
			{
				int sh = shift(c, adj), oa = o * NADJ + adj;
				for (int p = PMIN; p <= PMAX; p++)
				{
					int base = oa * H + OFF[p - PMIN], eb = o * H + OFF[p - PMIN], best = Integer.MAX_VALUE;
					for (int ph = 0; ph < p; ph++)
					{
						int v = c.err[base + ph] += e[eb + Math.floorMod(ph + sh, p)];
						if (v < best) best = v;
					}
					int mi = oa * PN + p - PMIN;
					acc[mi] += best - c.min[mi];
					c.min[mi] = best;
				}
			}
		c.kills++; nCarryKills++;
		int[] sc = carryScore.computeIfAbsent(m.raw, k -> new int[4]);
		sc[3]++;
		int min = Integer.MAX_VALUE;
		for (int v : acc) min = Math.min(min, v);
		if (min > 0 && refutedLogged.add(RULES[CARRY] + ":" + m.raw) && logging())
			emit("CLOCK rule=carry raw=" + m.raw + " refuted err=" + min + " kills=" + sc[3] + " t=" + brain.now);
		onChange.run();
	}

	boolean carryProven(int raw)
	{
		int[] s = carryScore.get(raw);
		return s != null && s[0] >= BALANCED_PROOF << Math.min(s[1], MAX_STRIKES);
	}

	private void scoreCarry(int raw, boolean ok)
	{
		if (!ok) { discardCarry(raw, "wrong"); return; }
		int[] sc = carryScore.computeIfAbsent(raw, x -> new int[4]);
		sc[0]++;
		if (++sc[2] >= Brain.FORGIVE && sc[1] > 0) { sc[1]--; sc[2] = 0; }
		onChange.run();
	}

	/** The carry clock of this id was wrong: its evidence goes (the chains start over), one strike more. */
	void discardCarry(int raw, String why)
	{
		int[] sc = carryScore.computeIfAbsent(raw, x -> new int[4]);
		sc[0] = 0; sc[1] = Math.min(sc[1] + 1, 30); sc[2] = 0; sc[3] = 0;
		carryAcc.remove(raw);
		chains.values().removeIf(c -> c.raw == raw);
		if (logging()) emit("CLOCK carry-discard raw=" + raw + " why=" + why + " strikes=" + sc[1] + " t=" + brain.now);
		onChange.run();
	}

	/** A Fast mark was wrong: the carry clock must prove itself again too. Returns the old ok count. */
	int reproveCarry(int raw)
	{
		int[] sc = carryScore.get(raw);
		if (sc == null) return 0;
		int was = sc[0];
		sc[0] = 0;
		onChange.run();
		return was;
	}

	void restoreCarryOk(int raw, int ok)
	{
		int[] sc = carryScore.get(raw);
		if (sc != null) { sc[0] = Math.max(sc[0], ok); onChange.run(); }
	}

	static final String SAVED_K1 = "k1;";

	/** "k1;raw=kills:ok:strikes:since:gap:gapSeen:e0,..;" (e = the raw id's carry sums, 2 * NADJ * PN values). Chains are per session: not saved. */
	String saveCarry()
	{
		java.util.TreeSet<Integer> ids = new java.util.TreeSet<>(carryScore.keySet());
		ids.addAll(carryAcc.keySet()); ids.addAll(gaps.keySet());
		StringBuilder sb = new StringBuilder(SAVED_K1);
		for (int raw : ids)
		{
			int[] sc = carryScore.get(raw), a = carryAcc.get(raw), g = gaps.get(raw);
			sb.append(raw).append('=');
			for (int i = 0; i < 4; i++) sb.append(sc == null ? 0 : sc[i]).append(':');
			sb.append(g == null ? 0 : g[0]).append(':').append(g == null ? 0 : g[1]).append(':');
			if (a != null) for (int i = 0; i < a.length; i++) sb.append(i > 0 ? "," : "").append(a[i]);
			sb.append(';');
		}
		return sb.toString();
	}

	void loadCarry(String s)
	{
		carryScore.clear(); carryAcc.clear(); gaps.clear();
		if (s == null || !s.startsWith(SAVED_K1)) return;
		for (String part : s.substring(SAVED_K1.length()).split(";"))
		{
			try
			{
				int eq = part.indexOf('=');
				if (eq <= 0) continue;
				int raw = Integer.parseInt(part.substring(0, eq));
				String[] f = part.substring(eq + 1).split(":", -1);
				if (f.length != 7) continue;
				int[] sc = new int[4];
				for (int i = 0; i < 4; i++) { sc[i] = Integer.parseInt(f[i]); if (sc[i] < 0) throw new NumberFormatException(); }
				int gap = Integer.parseInt(f[4]), gapN = Integer.parseInt(f[5]);
				int[] a = null;
				if (!f[6].isEmpty())
				{
					String[] v = f[6].split(",");
					if (v.length != 2 * NADJ * PN) continue;
					a = new int[v.length];
					for (int i = 0; i < a.length; i++) { a[i] = Integer.parseInt(v[i]); if (a[i] < 0) throw new NumberFormatException(); }
				}
				if (carryScore.size() >= MAX_IDS) break;
				carryScore.put(raw, sc);
				if (a != null) carryAcc.put(raw, a);
				if (gap > 0 && gapN > 0) gaps.put(raw, new int[]{gap, gapN});
			}
			catch (RuntimeException ignored) { }   // a corrupt saved value is skipped
		}
	}

	/** carry's would-mark (in audit, after the other rules): this chain's earlier lives fix the phase from the first hit on. */
	private void auditCarry(Model m, ClockFight f, int sum, int b, int b8, boolean single)
	{
		Chain c = f.chain;
		int[] acc = carryAcc.get(m.raw), sc = carryScore.get(m.raw);
		if (f.marks[CARRY] != null || c == null || c.raw != m.raw || c.kills < 1 || chains.get(m.idx) != c || acc == null || sc == null || sc[3] < MIN_KILLS) return;
		int min = Integer.MAX_VALUE, now = brain.now;
		int[] tot = new int[2 * NADJ * H];
		for (int o = 0; o < 2; o++)
			for (int adj = 0; adj < NADJ; adj++)
			{
				int sh = shift(c, adj), oa = o * NADJ + adj;
				for (int p = PMIN; p <= PMAX; p++)
				{
					int base = oa * H + OFF[p - PMIN], cb = o * H + OFF[p - PMIN], mi = oa * PN + p - PMIN, rest = acc[mi] - c.min[mi];
					for (int ph = 0; ph < p; ph++)
					{
						int v = rest + c.err[base + ph] + f.cur[cb + Math.floorMod(ph + sh, p)];
						tot[base + ph] = v;
						if (v < min) min = v;
					}
				}
			}
		if (min > 0) return;                         // refuted: its best clock is wrong somewhere
		boolean[] seen = new boolean[2 * H];
		int[] hyp = new int[2 * H];
		int worst = Integer.MIN_VALUE, worst8 = Integer.MIN_VALUE, cnt = 0, pLo = PMAX, pHi = PMIN;
		for (int o = 0; o < 2; o++)
			for (int adj = 0; adj < NADJ; adj++)
			{
				int sh = shift(c, adj), oa = o * NADJ + adj;
				for (int p = PMIN; p <= PMAX; p++)
				{
					int base = oa * H + OFF[p - PMIN];
					for (int ph = 0; ph < p; ph++)
					{
						if (tot[base + ph] != 0) continue;
						int abs = Math.floorMod(ph + sh, p), j = o * H + OFF[p - PMIN] + abs;
						if (seen[j]) continue;
						seen[j] = true;
						int w = f.hpNow[j] + (int) (Math.floorDiv((long) b - abs, p) - Math.floorDiv((long) now - abs, p));
						int w8 = f.hpNow[j] + (int) (Math.floorDiv((long) b8 - abs, p) - Math.floorDiv((long) now - abs, p));
						if (single) { w = Math.min(m.maxHp, w); w8 = Math.min(m.maxHp, w8); }
						worst = Math.max(worst, w); worst8 = Math.max(worst8, w8);
						hyp[cnt++] = j;
						pLo = Math.min(pLo, p); pHi = Math.max(pHi, p);
					}
				}
			}
		if (cnt == 0 || sum < worst) return;
		offer(m, f, CARRY, hyp, cnt, worst, sum < worst8, pLo, pHi, sc[3], b);
	}

	/** Records rule r's would-mark (and logs it). */
	private void offer(Model m, ClockFight f, int r, int[] hyp, int cnt, int worst, boolean gainedIt, int pLo, int pHi, int kills, int b)
	{
		ClockMark k = new ClockMark();
		k.last = m.pend.peekLast(); k.tick = brain.now; k.hyp = Arrays.copyOf(hyp, cnt);
		f.marks[r] = k;
		would[r]++;
		if (gainedIt) gained[r]++;
		if (logging())
		{
			StringBuilder sb = new StringBuilder();
			for (Pending x : m.pend) sb.append(x.amount).append(x.exact ? "x" : "?").append('@').append(x.tick).append(',');
			emit("CLOCKMARK rule=" + RULES[r] + " npc=" + m.npcId + " raw=" + m.raw + " idx=" + m.idx + " hp=" + m.hp + " pend=" + sb + " worst=" + worst
				+ " hyps=" + cnt + " P=" + pLo + "-" + pHi + " kills=" + kills + " fl=" + (b - brain.now) + (gainedIt ? " gained=1" : "") + (r == CARRY ? " links=" + f.chain.links : "") + " t=" + brain.now);
		}
	}

	/** A logout or hop: client ticks start over, so the global phase is forgotten; open would-marks are void. */
	void session()
	{
		// own rule only: nothing is counted per session
		refutedLogged.removeIf(s -> s.startsWith("global:"));
		lastGone.clear(); spawnAt.clear();
		chains.clear(); rests.clear();                 // carry: client ticks start over, the NPCs are new ones
	}

	void spawned(int idx, int tick)
	{
		spawnAt.put(idx, tick);
		Chain c = chains.get(idx);
		if (c == null || c.alive) return;
		// carry: the first spawn after the seen death and its despawn is the respawn; any other spawn breaks the chain
		// (a second one: it left view and came back, or the first was only a sighting of a respawn out of view)
		if (c.gone >= 0 && c.respawn < 0 && tick > c.dead && tick - c.gone <= RESPAWN_GAP) c.respawn = tick;
		else breakChain(idx, "spawn");
	}

	void newFight(Model m, int idx)
	{
		ClockFight f = new ClockFight();
		Integer s = spawnAt.get(idx), g = lastGone.get(idx);
		if (s != null && g != null && s > g && s - g <= RESPAWN_GAP && s <= brain.now) f.spawn = s;
		m.sf = f;
		// carry: a new life of a monster whose death and respawn were seen links to its chain when the gap is this id's
		// usual one (learned: seen before); otherwise its chain starts here
		Chain c = chains.get(idx);
		if (c != null && !c.alive && c.respawn >= 0 && c.raw == m.raw && usualGap(m.raw, c.respawn - c.dead))
		{
			if (c.respawn - c.dead < 10) c.pos = c.pos2 = null;     // CLOCK STORIES: too soon for a return (real ones took 14 to 54 ticks), another monster has this number
			c.gap = c.respawn - c.dead;
			c.cum += c.respawn - c.dead; c.links++; c.alive = true; nLinks++;
			if (logging()) emit("CLOCK carry-link raw=" + m.raw + " idx=" + idx + " gap=" + (c.respawn - c.dead) + " links=" + c.links + " t=" + brain.now);
		}
		else
		{
			if (c != null && c.dead >= 0) nBreaks++;
			float[] on = brain.homeAgain(c, m.raw, false), on2 = brain.homeAgain(c, m.raw, true);
			rest(idx, c);
			c = null;
			if (chains.size() < MAX_IDS) { c = new Chain(m.raw); c.alive = true; c.pos = on != null ? on : brain.again(idx, m.raw, false); c.pos2 = on2 != null ? on2 : brain.again(idx, m.raw, true); chains.put(idx, c); }
			else chains.remove(idx);
		}
		f.chain = c;
	}

	void gone(Model m, int idx, int tick)
	{
		lastGone.put(idx, tick);
		Chain c = chains.get(idx);
		if (c != null)
		{
			if (!c.alive && c.gone < 0 && c.respawn < 0) c.gone = tick;   // its death went out of view: wait for the respawn
			else breakChain(idx, "gone");                                // gone alive (or again): it may die unseen
		}
		if (m != null && m.sf != null) for (int r = 0; r < NR; r++) resolve(m, r, "void", 0, tick);
	}

	/** Every damage splat (before the strict rule pairs it): a later splat of mine after a would-mark's hits landed = early. */
	void splat(Model m, int amount, boolean mine, int tick)
	{
		ClockFight f = m.sf;
		if (f == null) return;
		if (mine && !m.deadSeen)
			for (int r = 0; r < NR; r++)
			{
				ClockMark k = f.marks[r];
				if (k != null && k.done >= 0 && tick > k.done) resolve(m, r, "early", 0, tick);
			}
		f.addDmg(tick, amount);
	}

	/*
	 * PROJECTILES my projectile at the monster, fired on the XP's tick, says when it ends: the client's
	 * remaining cycles / 30 (Sleepwalkers: (remaining + 29) / 30 ticks). Its splat comes then or a tick later (the
	 * splat can also come first: Thrall In One). Bound = projLand + PROJ_SLACK, used for a projectile id only after
	 * LEARN_N clean landings within it; PROJ_OVERS landings later turn that id off for good (key "p:id"; one is
	 * allowed: in the simulator about 1 in 10,000 clean pairings takes another hit's splat). Never longer than the
	 * bound without it.
	 */
	static final int PROJ_SLACK = 1, MAX_PROJ_IDS = 200, PROJ_OVERS = 2;
	final Map<Integer, Integer> projOk = new HashMap<>();   // projectile id -> clean landings within its bound
	final Map<Integer, Integer> projOver = new HashMap<>(); // projectile id -> clean landings later than it (PROJ_OVERS: off)

	/** The longest XP-to-splat ticks this attack can take (see FLIGHT, PROJECTILES); 8 when unknown. */
	int flightBound(FlightCtx c)
	{
		int b = flightBound0(c);
		if (c == null || c.proj < 0 || c.projLand < 0 || over.contains("p:" + c.proj)) return b;
		Integer n = projOk.get(c.proj);
		return n != null && n >= LEARN_N ? Math.min(b, c.projLand + PROJ_SLACK) : b;
	}

	/** flightBound without projectiles. */
	int flightBound0(FlightCtx c)
	{
		if (c == null || c.dist < 0 || c.dist > MAX_DIST) return Brain.PENDING_TICKS;
		String k = c.key();
		if (over.contains(k)) return Brain.PENDING_TICKS;
		if (c.weapon == TUMEKEN && !over.contains("w:" + TUMEKEN)) return Math.min(Brain.PENDING_TICKS, 3 + (1 + c.dist) / 3);
		int[] l = flights.get(k);
		return l != null && l[0] >= LEARN_N ? Math.min(Brain.PENDING_TICKS, l[1] + 1) : Brain.PENDING_TICKS;
	}

	/** The hit the strict rule just paired with a splat: time its flight (a clean pairing teaches, and breaks a bound it outran). */
	private void flew(Model m, int tick)
	{
		Pending p = m.last;
		if (p == null || m.lastTick != tick || p.flown || p.fc == null) return;
		p.flown = true;
		// only clean pairings (the splat within its reading): a splat taken for another hit says nothing about the flight
		if (p.multi || p.sawSmaller || p.strayTaken > 0 || p.dirty || p.got < p.amount || p.got > p.hi) return;
		nTimed++;
		int gap = tick - p.tick, bound = flightBound0(p.fc);
		String k = p.fc.key();
		if (p.fc.proj >= 0 && p.fc.projLand >= 0 && !over.contains("p:" + p.fc.proj))
		{
			// (fixes, item 7): a late landing never counts as a good one; it stops the shortened bound until
			// LEARN_N good landings re-establish it (PROJ_OVERS late ones: off for good)
			if (gap > p.fc.projLand + PROJ_SLACK)
			{
				if (projOk.containsKey(p.fc.proj)) projOk.put(p.fc.proj, 0);
				if (projOver.merge(p.fc.proj, 1, Integer::sum) >= PROJ_OVERS)
				{
					over.add("p:" + p.fc.proj);
					nProjOver++;
					if (logging()) emit("CLOCK proj-over id=" + p.fc.proj + " gap=" + gap + " land=" + p.fc.projLand + " idx=" + m.idx + " t=" + tick);
				}
			}
			else if (projOk.containsKey(p.fc.proj) || projOk.size() < MAX_PROJ_IDS) projOk.merge(p.fc.proj, 1, Integer::sum);
		}
		if (gap > bound)
		{
			nOver++;
			over.add(k);
			if (p.fc.weapon == TUMEKEN && ++formulaOvers >= FORMULA_OVERS) over.add("w:" + TUMEKEN);
			if (logging()) emit("CLOCK flight-over key=" + k + " gap=" + gap + " bound=" + bound + " idx=" + m.idx + " t=" + tick);
		}
		int[] l = flights.get(k);
		if (l == null)
		{
			if (flights.size() >= MAX_FLIGHT_KEYS) return;
			flights.put(k, l = new int[2]);
		}
		l[0]++;
		l[1] = Math.max(l[1], gap);
	}

	/** After the strict rule took a splat: the marked hits that left the queue have landed. */
	void landed(Model m, int tick)
	{
		ClockFight f = m.sf;
		flew(m, tick);
		if (f == null) return;
		for (ClockMark k : f.marks) if (k != null && k.done < 0 && !m.pend.contains(k.last)) k.done = m.limbo.contains(k.last) ? k.last.tick + Brain.PENDING_TICKS : tick;
	}

	/**
	 * End of a tick: the bar is evidence, and it settles would-marks. only on a tick a damage splat landed.
	 * In two real logs all 132 bar changes came on splat ticks: the game sends the health bar with a hitsplat, so
	 * between splats it is stale and says nothing about a regen since (it refuted the right carry clock in one guard
	 * fight: a splat tick's bar still showed 1-4 ticks later, after a regen). Before: every tick but those.
	 * regen2: a bar that changes two ticks or more after the last splat shows this session's bars are live (never in
	 * the real logs; the simulator's default worlds): from then on the older rule (every tick but splat ticks).
	 */
	void bar(Model m, int ratio, int scale, int now)
	{
		ClockFight f = m.sf;
		if (f == null) return;
		landed(m, now);
		boolean dead = ratio == 0;
		// (fixes, item 10): per NPC (ClockFight), not a session latch: one boss reset or scripted heal must not
		// turn every other monster's stale bars into evidence
		if (!dead && ratio > 0 && f.prevRatio > 0 && ratio != f.prevRatio && m.anySplat < now - 1 && !f.liveBars)
		{
			f.liveBars = true;
			if (logging()) emit("CLOCK live-bars idx=" + m.idx + " t=" + now);
		}
		if (ratio > 0) f.prevRatio = ratio;
		// (item 1): live bars count only when fresh (changed); an unchanged re-read says nothing
		if (!dead && ratio > 0 && m.fresh && m.t0 >= 0 && (f.liveBars ? m.lastSplat != now && m.barFresh : m.lastSplat == now) && !m.healed)
		{
			int[] b = Hits.barBounds(m.maxHp, ratio, scale);
			if (b != null) f.addBar(now, b[0], b[1]);
		}
		if (dead) carryDead(m, now);
		for (int r = 0; r < NR; r++)
		{
			ClockMark k = f.marks[r];
			if (k == null) continue;
			if (dead) judgeKill(m, r, now);
			else if (ratio > 0 && k.done >= 0 && now >= k.done) resolve(m, r, "early", 0, now);
		}
	}

	/** The killing splat came at m.lastSplat: was the HP then within what the rule's clocks allowed? */
	private void judgeKill(Model m, int r, int now)
	{
		ClockMark k = m.sf.marks[r];
		ClockFight f = m.sf;
		int t = m.lastSplat, real = f.dmgAt(t), pred = Integer.MIN_VALUE;
		int[] out = new int[1];
		for (int i = 0; i < k.hyp.length; i++)
		{
			int h = k.hyp[i], o = h / H, x = h % H, p = period(x), ph = x - OFF[p - PMIN];
			walk(f, m.maxHp, p, ph, o == 0, t, true, out);
			pred = Math.max(pred, out[0]);
		}
		resolve(m, r, real > pred ? "lucky" : "ok", pred - real, now);
	}

	private void resolve(Model m, int r, String how, int margin, int tick)
	{
		ClockMark k = m.sf.marks[r];
		if (k == null) return;
		m.sf.marks[r] = null;
		switch (how)
		{
			case "ok": ok[r]++; break;
			case "lucky": lucky[r]++; break;
			case "early": early[r]++; break;
			default: voids[r]++; break;
		}
		if (r == OWN && !how.equals("void")) scoreOwn(m, how.equals("ok"));
		if (r == CARRY && !how.equals("void")) scoreCarry(m.raw, how.equals("ok"));
		if (logging()) emit("CLOCKMARK_RESULT rule=" + RULES[r] + " npc=" + m.npcId + " raw=" + m.raw + " idx=" + m.idx + " " + how
			+ " margin=" + (how.equals("ok") || how.equals("lucky") ? String.valueOf(margin) : "-") + " marked=" + k.tick + " t=" + tick);
	}

	static int period(int x)
	{
		int i = 0;
		while (OFF[i + 1] <= x) i++;
		return PMIN + i;
	}

	/** A clean kill of a monster first seen at full HP (learnKill's conditions): evidence for every rule. */
	void kill(Model m)
	{
		ClockFight f = m.sf;
		HpInfo hi = brain.hpInfo.get(m.raw);
		if (f == null || hi == null || hi.heals > 0 || hi.broken || f.n == 0) return;
		int t = m.lastSplat;
		if (m.strays > 0 || m.noisy || m.foreign)
		{
			// carry only: a kill with a thrall or recoil splat about still shows the HP when the killing splat
			// landed (if it was that tick's only splat) and the splat-tick bars; not the killing hit's XP (pairing)
			if (f.chain == null || f.splatsAt(t) != 1) return;
			f.closeBar();
			f.addObs(t, LAND, f.dmgAt(t), f.dmgAt(t));
			carryKill(m, f, table(f, m.maxHp, Integer.MAX_VALUE, null));
			return;
		}
		f.closeBar();
		f.addObs(t, LAND, f.dmgAt(t), f.dmgAt(t));
		Pending p = m.last;
		if (p != null && m.lastTick == t && !p.multi && p.tick < t && p.amount > 0 && p.got == f.dmgAt(t) && !f.dmgBetween(p.tick, t))
			f.addObs(p.tick, END, p.amount, Math.max(p.amount, p.hi));
		if (!acc.containsKey(m.raw) && acc.size() >= MAX_IDS) return;
		int[][] a = acc.computeIfAbsent(m.raw, k -> new int[][]{null, null, null, new int[2 * PN]});
		int[] n = kills.computeIfAbsent(m.raw, k -> new int[4]);
		int[] e = table(f, m.maxHp, Integer.MAX_VALUE, null);
		for (int o = 0; o < 2; o++)
			for (int p0 = PMIN; p0 <= PMAX; p0++)
			{
				int base = o * H + OFF[p0 - PMIN], best = Integer.MAX_VALUE;
				for (int c = 0; c < p0; c++)
				{
					best = Math.min(best, e[base + c]);
				}
				a[OWN][o * PN + p0 - PMIN] += best;
			}
		n[OWN]++; nKills++;
		onChange.run();
		carryKill(m, f, e);
		for (int r = OWN; r <= OWN; r++)
		{
			int min = Integer.MAX_VALUE, len = 2 * PN;
			for (int i = 0; i < len; i++) min = Math.min(min, a[r][i]);
			if (min > 0 && n[r] > 0 && refutedLogged.add(RULES[r] + ":" + m.raw) && logging())
				emit("CLOCK rule=" + RULES[r] + " raw=" + m.raw + " refuted err=" + min + " kills=" + n[r] + " t=" + brain.now);
		}
	}

	/**
	 * HP error of every hypothesis (P, phase, order) over this fight's observations up to tick upTo, as an absolute
	 * phase (regens at ticks = phase mod P). hp (if not null) gets each one's HP at the end of upTo.
	 */
	static int[] table(ClockFight f, int max, int upTo, int[] hp)
	{
		int[] e = new int[2 * H], out = new int[1];
		int end = upTo == Integer.MAX_VALUE ? f.lastTick() : upTo;
		for (int[][] q : ASKED)
			if (q[0][0] == max && q[0][1] == end && (hp == null || q[8] != null) && same(q[1], f.dt, f.n) && same(q[2], f.da, f.n) && same(q[3], f.ot, f.no) && same(q[4], f.ok, f.no) && same(q[5], f.olo, f.no) && same(q[6], f.ohi, f.no))
			{
				if (hp != null) System.arraycopy(q[8], 0, hp, 0, 2 * H);
				return q[7].clone();
			}
		for (int o = 0; o < 2; o++)
			for (int p = PMIN; p <= PMAX; p++)
				for (int c = 0; c < p; c++)
				{
					int i = o * H + OFF[p - PMIN] + c;
					e[i] = walk(f, max, p, c, o == 0, end, false, out);
					if (hp != null) hp[i] = out[0];
				}
		if (ASKED.size() >= 4) ASKED.removeLast();
		ASKED.addFirst(new int[][]{{max, end}, Arrays.copyOf(f.dt, f.n), Arrays.copyOf(f.da, f.n), Arrays.copyOf(f.ot, f.no), Arrays.copyOf(f.ok, f.no), Arrays.copyOf(f.olo, f.no), Arrays.copyOf(f.ohi, f.no), e.clone(), hp == null ? null : Arrays.copyOf(hp, 2 * H)});
		return e;
	}

	/** The last few answers of table(), for both copies (client thread only). */
	private static final java.util.ArrayDeque<int[][]> ASKED = new java.util.ArrayDeque<>();

	private static boolean same(int[] was, int[] is, int n)
	{
		if (was.length != n) return false;
		for (int i = n - 1; i >= 0; i--) if (was[i] != is[i]) return false;
		return true;
	}

	/**
	 * One fight's HP under one clock (a regen at every tick = phase mod p while 0 &lt; HP &lt; max; pre: before that tick's
	 * splats), from full HP: the error over the observations up to tick upTo, and in out[0] the HP at the end of upTo
	 * (land: just before upTo's splats land).
	 */
	static int walk(ClockFight f, int max, int p, int phase, boolean pre, int upTo, boolean land, int[] out)
	{
		int hp = max, di = 0, oi = 0, err = 0;
		int start = Math.min(upTo, Math.min(f.n > 0 ? f.dt[0] : upTo, f.no > 0 ? f.ot[0] : upTo));
		long nr = start + Math.floorMod(phase - start, p);
		while (true)
		{
			int t = upTo;
			if (di < f.n) t = Math.min(t, f.dt[di]);
			if (oi < f.no) t = Math.min(t, f.ot[oi]);
			if (nr < t)
			{
				long k = (t - nr + p - 1) / p;                    // heals before t
				if (hp > 0 && hp < max) hp = (int) Math.min(max, hp + k);
				nr += k * p;
			}
			boolean reg = nr == t;
			if (reg && pre) { if (hp > 0 && hp < max) hp++; nr += p; }
			while (oi < f.no && f.ot[oi] == t && f.ok[oi] == LAND) { err += dist(hp, f.olo[oi], f.ohi[oi]); oi++; }
			if (t == upTo && land) { out[0] = hp; return err; }
			while (di < f.n && f.dt[di] == t) hp -= f.da[di++];
			if (reg && !pre) { if (hp > 0 && hp < max) hp++; nr += p; }
			while (oi < f.no && f.ot[oi] == t) { if (f.ok[oi] == END) err += dist(hp, f.olo[oi], f.ohi[oi]); oi++; }
			if (t >= upTo) break;
		}
		out[0] = hp;
		return err;
	}

	static int dist(int hp, int lo, int hi) { return hp < lo ? lo - hp : hp > hi ? hp - hi : 0; }

	/**
	 * After the strict verdict for this monster: where every condition but hpSafe holds and the strict rule says
	 * no, does a rule say yes? Its best-fitting hypotheses must all agree that the hits in flight take the most HP
	 * the monster can have when the last of them lands (decided + PENDING_TICKS, as hpSafe).
	 */
	void audit(Model m, boolean strict, boolean markable)
	{
		ClockFight f = m.sf;
		if (f == null || strict || !markable || !m.fresh || m.t0 < 0 || m.healed) return;
		// carry may judge a fight with a thrall or recoil splat in it (the strict rule does too: the clock's
		// HP walk takes every damage splat, mine or not); the older rules keep their stray-free fights (and every rule's
		// evidence stays stray-free, HealClock.kill)
		boolean strayFree = m.strays == 0;
		HpInfo hi = brain.hpInfo.get(m.raw);
		int[][] a = acc.get(m.raw);
		int[] n = kills.get(m.raw);
		if (hi == null || hi.heals > 0 || hi.broken || a == null || n == null || brain.quietOk(m.raw)) return;
		int sum = 0, b = brain.now, b8 = brain.now;
		for (Pending x : m.pend)
		{
			sum += x.left;
			int fl = flightBound(x.fc);
			if (x.tick + fl < brain.now) fl = Brain.PENDING_TICKS;   // not landed by its bound: the old window again
			b = Math.max(b, x.tick + fl);
			b8 = Math.max(b8, x.tick + Brain.PENDING_TICKS);
		}
		boolean single = m.pend.size() == 1 && !m.pend.peekFirst().multi;
		int now = brain.now;
		long key = ((((((now * 131L + f.n) * 131L + f.no) * 131L + f.barFrom) * 131L + f.barTo) * 131L + sum) * 131L + b) * 131L + m.pend.size();
		if (key != f.key)
		{
			f.key = key;
			nEvals++;
			f.closeBarTemp();
			f.hpNow = new int[2 * H];
			f.cur = table(f, m.maxHp, now, f.hpNow);
			f.reopenBar();
		}
		for (int r = 0; r < 4; r++)
		{
			if (r != OWN || !strayFree || f.marks[r] != null || n[r] < MIN_KILLS) continue;
			int[] tot = totals(r, a[r], f, m.t0);
			int min = Integer.MAX_VALUE;
			for (int v : tot) min = Math.min(min, v);
			if (min > 0) continue;                       // refuted: its best clock is wrong somewhere
			int worst = Integer.MIN_VALUE, worst8 = Integer.MIN_VALUE, cnt = 0, pLo = PMAX, pHi = PMIN;
			int[] hyp = new int[tot.length];
			for (int i = 0; i < tot.length; i++)
			{
				if (tot[i] != min) continue;
				int o = i / H, x = i % H, p = period(x), c = x - OFF[p - PMIN];
				int ph = r == GLOBAL || r == OWN ? c : Math.floorMod((r == SPAWN ? f.spawn : m.t0) + c, p);
				int j = o * H + OFF[p - PMIN] + ph;
				int w = f.hpNow[j] + (int) (Math.floorDiv((long) b - ph, p) - Math.floorDiv((long) now - ph, p));
				int w8 = f.hpNow[j] + (int) (Math.floorDiv((long) b8 - ph, p) - Math.floorDiv((long) now - ph, p));
				if (single) { w = Math.min(m.maxHp, w); w8 = Math.min(m.maxHp, w8); }
				worst = Math.max(worst, w);
				worst8 = Math.max(worst8, w8);
				hyp[cnt++] = j;
				pLo = Math.min(pLo, p); pHi = Math.max(pHi, p);
			}
			if (cnt == 0 || sum < worst) continue;
			ClockMark k = new ClockMark();
			k.last = m.pend.peekLast(); k.tick = now; k.hyp = Arrays.copyOf(hyp, cnt);
			f.marks[r] = k;
			would[r]++;
			if (sum < worst8) gained[r]++;
			if (logging())
			{
				StringBuilder sb = new StringBuilder();
				for (Pending x : m.pend) sb.append(x.amount).append(x.exact ? "x" : "?").append('@').append(x.tick).append(',');
				emit("CLOCKMARK rule=" + RULES[r] + " npc=" + m.npcId + " raw=" + m.raw + " idx=" + m.idx + " hp=" + m.hp + " pend=" + sb + " worst=" + worst
					+ " hyps=" + cnt + " P=" + pLo + "-" + pHi + " kills=" + n[r] + " fl=" + (b - now) + (sum < worst8 ? " gained=1" : "") + " t=" + now);
			}
		}
		auditCarry(m, f, sum, b, b8, single);
	}

	/** The rule's error sums plus this fight's so far, over its own hypothesis space (own: per period and phase). */
	private static int[] totals(int r, int[] acc, ClockFight f, int t0)
	{
		int[] tot = new int[2 * H];
		for (int o = 0; o < 2; o++)
			for (int p = PMIN; p <= PMAX; p++)
			{
				int base = o * H + OFF[p - PMIN];
				for (int c = 0; c < p; c++)
				{
					int ph = r == SPAWN ? Math.floorMod(f.spawn + c, p) : r == FIRSTDMG ? Math.floorMod(t0 + c, p) : c;
					tot[base + c] = (r == OWN ? acc[o * PN + p - PMIN] : acc[base + c]) + f.cur[base + ph];
				}
			}
		return tot;
	}
}
