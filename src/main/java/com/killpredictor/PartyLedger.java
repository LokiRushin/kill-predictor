package com.killpredictor;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/*
 * PARTY DAMAGE SHARING. Pure logic, no client code: the plugin feeds it, the tests drive it directly.
 *
 * Teammates running Kill Predictor send each hit their own marks count (KpPartyHit: NPC index, world view, id, the
 * damage range of their XP reading, the tick it was decided) and a hello every HELLO_EVERY ticks while fighting
 * (KpPartyHello: their tick count, for the calibration). A teammate hit can only ADD kill coverage, so every ambiguity
 * (late, lost, an unknown player, a dropped splat) ends as "not counted": a mark may come late, never early.
 *   calibration  off = the smallest (my receive tick - their tick) over the last CAL_N hellos; a member counts from
 *                CAL_MIN hellos on; a jump of more than CAL_JUMP (a relog, a new tick count) starts it over. Ticks are
 *                never compared raw.
 *   a hit        accepted only for my tracked NPC at that index (world view resolved by the plugin) with the same id,
 *                alive LIFE_MIN+ ticks; counted (at its LOW end) from receipt until its splat takes it or until
 *                max(e + off, d + off + PENDING_TICKS) + 1 in my ticks; past that on arrival: stale
 *   claim        a foreign damage splat v takes the hit with the LARGEST lo among those with lo <= v <= hi (a wrong
 *                pair only lowers the count); no hit: an orphan, kept WINDOW ticks
 *   late         a hit whose orphan is already there (lo <= v <= hi) takes it and is never counted
 *   void         a bar / HUD that lowered my HP bound, a tick with CAP+ splats client-wide (the client may have
 *                dropped a splat), a join / part / party change: every teammate hit received by then stops counting
 *   taint        a heal splat or a form change: no party mark for the rest of that life
 * A party mark (PARTYMARK rule=party) needs Brain.partySafe (lows only) AND, for the window WINDOW: no orphan, late
 * hit or void on that NPC, no CAP tick; no other version about; no more other players on the NPC than KP members heard
 * from in the last RECENT ticks; the kind never marked early by this rule this session. Outcome: ok = seen dying by
 * its horizon + 1; early = alive after it (the kind then loses party marks for the session); void = gone first.
 * The marks are logged (debug) and shown only with "Show party kill marks (experimental)"; sharing is off by default.
 */
final class PartyLedger
{
	static final int V = 1, CAL_N = 20, CAL_MIN = 5, CAL_JUMP = 5, WINDOW = 30, LIFE_MIN = 8, CAP = 16, RECENT = 8, HELLO_EVERY = 3, MAX_HITS = 64;
	static final int OK = 0, VERSION = 1, WORLD_ = 2, UNKNOWN = 3, ID = 4, YOUNG = 5, RANGE = 6, CLOCK = 7, STALE = 8, LATE = 9, DUP = 10;
	static final String[] WHY = {"ok", "version", "world", "unknown", "id", "young", "range", "clock", "stale", "late", "dup"};
	/** Hits already seen per member (decided tick): a message twice (resent, duplicated) is never counted twice. */
	final Map<Long, ArrayDeque<Integer>> seenD = new HashMap<>();

	static final class Member
	{
		final long id;
		final ArrayDeque<Integer> diffs = new ArrayDeque<>();
		int off, lastT = Integer.MIN_VALUE, seen = Integer.MIN_VALUE;
		Member(long id) { this.id = id; }
	}

	static final class Hit
	{
		final long member; final int lo, hi, d, recv, expiry; final boolean counted;
		boolean claimed, voided;
		Hit(long member, int lo, int hi, int d, int recv, int expiry, boolean counted)
		{
			this.member = member; this.lo = lo; this.hi = hi; this.d = d; this.recv = recv; this.expiry = expiry; this.counted = counted;
		}
	}

	static final class Orphan { final int v, tick; boolean claimed; Orphan(int v, int tick) { this.v = v; this.tick = tick; } }

	/** One would-mark, from its first tick to its result. */
	static final class Episode { int tick, until, raw; boolean showing, solo; String result; }

	static final class Life
	{
		final int idx, born;
		int raw = -1, block = Integer.MIN_VALUE;
		String blockWhy = "", taint, gate = "";
		boolean dead;
		final List<Hit> hits = new ArrayList<>();
		final List<Orphan> orphans = new ArrayList<>();
		Episode ep;
		Life(int idx, int born) { this.idx = idx; this.born = born; }
	}

	final java.util.function.Consumer<String> out;
	final Map<Long, Member> members = new HashMap<>();
	final Map<Integer, Life> lives = new HashMap<>();
	final java.util.Set<Integer> lost = new java.util.HashSet<>();    // raw ids that marked early (no party marks this session)
	int now = Integer.MIN_VALUE, capBlock = Integer.MIN_VALUE, versionBlock = Integer.MIN_VALUE, splatTick = Integer.MIN_VALUE, splatN;
	int nHello, nHit, nOrphan, nClaim, nVoid, nWould, nOk, nEarly, nVoidResult, nGate;
	final int[] nWhy = new int[WHY.length];

	PartyLedger(java.util.function.Consumer<String> out) { this.out = out; }

	private void log(String s) { if (out != null) out.accept(s); }

	private Life life(int idx, int tick)
	{
		Life l = lives.get(idx);
		if (l == null)
		{
			if (lives.size() > 2000) lives.clear();
			l = new Life(idx, tick);
			lives.put(idx, l);
		}
		return l;
	}

	boolean calibrated(long member)
	{
		Member m = members.get(member);
		return m != null && m.diffs.size() >= CAL_MIN;
	}

	int offset(long member) { Member m = members.get(member); return m == null ? 0 : m.off; }

	/** KpPartyHello {v, w, t} from member, received at my tick recv. */
	void hello(long member, int v, int w, int t, int myWorld, int recv)
	{
		nHello++;
		if (v != V) { versionBlock = recv + WINDOW; log("phello member=" + member + " v=" + v + " why=version t=" + recv); return; }
		if (w != myWorld) return;
		Member m = members.computeIfAbsent(member, Member::new);
		int diff = recv - t;
		if (!m.diffs.isEmpty() && (t < m.lastT || Math.abs(diff - m.off) > CAL_JUMP))
		{
			log("precal member=" + member + " off=" + m.off + " diff=" + diff + " t=" + recv);
			m.diffs.clear();
		}
		m.diffs.add(diff);
		while (m.diffs.size() > CAL_N) m.diffs.poll();
		int off = Integer.MAX_VALUE;
		for (int x : m.diffs) off = Math.min(off, x);
		m.off = off; m.lastT = t; m.seen = Math.max(m.seen, recv);
	}

	/**
	 * KpPartyHit from member, received at my tick recv. raw: the id of MY tracked NPC at that index in the message's
	 * world view (-1: none, unresolved or dying). Returns OK or why it was dropped (WHY).
	 */
	int hit(long member, int v, int w, int raw, int idx, int n, int lo, int hi, int d, int e, int myWorld, int recv)
	{
		nHit++;
		int why = hit0(member, v, w, raw, idx, n, lo, hi, d, e, myWorld, recv);
		nWhy[why]++;
		log("phit member=" + member + " idx=" + idx + " npc=" + n + " lo=" + lo + " hi=" + hi + " d=" + d + " why=" + WHY[why] + " t=" + recv);
		return why;
	}

	private int hit0(long member, int v, int w, int raw, int idx, int n, int lo, int hi, int d, int e, int myWorld, int recv)
	{
		if (v != V) { versionBlock = recv + WINDOW; return VERSION; }
		if (w != myWorld) return WORLD_;
		if (raw < 0) return UNKNOWN;
		if (raw != n) return ID;
		Life l = life(idx, recv);
		if (l.raw < 0) l.raw = raw;
		else if (l.raw != raw) return ID;
		if (recv - l.born < LIFE_MIN) return YOUNG;
		if (lo < 1 || hi < lo) return RANGE;
		// one attack a tick per player (multi-hits are never sent): the same member and decided tick twice is a duplicate
		ArrayDeque<Integer> sd = seenD.computeIfAbsent(member, k -> new ArrayDeque<>());
		if (sd.contains(d)) return DUP;
		sd.add(d);
		while (sd.size() > 64) sd.poll();
		Member m = members.get(member);
		boolean cal = m != null && m.diffs.size() >= CAL_MIN;
		int off = cal ? m.off : recv - d;                // uncalibrated: kept for claims only (never counted)
		if (cal && recv - (d + off) < -1)
		{
			log("precal member=" + member + " off=" + off + " hit-ahead=" + (d + off - recv) + " t=" + recv);
			m.diffs.clear();
			return CLOCK;
		}
		int ee = Math.max(d, Math.min(e, d + Brain.PENDING_TICKS));
		int expiry = Math.max(ee + off, d + off + Brain.PENDING_TICKS) + 1;
		if (recv > expiry) return STALE;
		if (m != null) m.seen = Math.max(m.seen, recv);
		// late: its splat came first (an orphan it fits): it takes the orphan and is never counted
		for (Orphan o : l.orphans)
			if (!o.claimed && recv - o.tick <= WINDOW && o.v >= lo && o.v <= hi)
			{
				o.claimed = true;
				block(l, recv, "late");
				return LATE;
			}
		for (Orphan o : l.orphans) if (!o.claimed && recv - o.tick <= WINDOW) { block(l, recv, "orphans"); break; }
		if (l.hits.size() >= MAX_HITS) l.hits.remove(0);
		l.hits.add(new Hit(member, lo, hi, d, recv, expiry, cal));
		return OK;
	}

	void spawn(int idx, int tick) { gone(idx, tick); lives.put(idx, new Life(idx, tick)); }

	/** Despawn (or a new life at the index): its would-mark is void unless it was seen dying. */
	void gone(int idx, int tick)
	{
		Life l = lives.remove(idx);
		if (l != null && l.ep != null && l.ep.result == null) result(l, l.dead ? "ok" : "void", tick);
	}

	/** A loading screen (indexes start over) or a logout: every life ends. */
	void loading(int tick)
	{
		for (Integer idx : new ArrayList<>(lives.keySet())) gone(idx, tick);
	}

	/** A form change (NpcChanged): no party mark for the rest of that life. */
	void changed(int idx, int tick) { taint(life(idx, tick), "changed", tick); }

	/** Seen dying (empty bar with the death flag): its would-mark is ok if it is not judged yet. */
	void dead(int idx, int tick)
	{
		Life l = lives.get(idx);
		if (l == null || l.dead) return;
		l.dead = true;
		if (l.ep != null && l.ep.result == null) result(l, tick <= l.ep.until + 1 ? "ok" : "early", tick);
	}

	/** Every hitsplat the client shows (all actors): CAP or more in one tick may have dropped some. */
	void splatSeen(int tick)
	{
		if (tick != splatTick) { splatTick = tick; splatN = 0; }
		if (++splatN != CAP) return;
		capBlock = tick + WINDOW;
		for (Life l : lives.values()) voidHits(l, tick, "cap");
	}

	/** A hitsplat on an NPC. Only foreign damage (not mine) is paired with teammate hits; a heal taints. */
	void splat(int idx, int type, int amount, boolean mine, int tick)
	{
		if (type == 6) { taint(life(idx, tick), "heal", tick); return; }
		if (mine || amount <= 0 || !Hits.isDamage(type)) return;
		Life l = life(idx, tick);
		Hit best = null;
		for (Hit h : l.hits)
			if (!h.claimed && h.lo <= amount && amount <= h.hi && (best == null || h.lo > best.lo)) best = h;
		if (best != null) { best.claimed = true; nClaim++; log("pclaim idx=" + idx + " v=" + amount + " lo=" + best.lo + " hi=" + best.hi + " t=" + tick); return; }
		nOrphan++;
		if (l.orphans.size() >= MAX_HITS) l.orphans.remove(0);
		l.orphans.add(new Orphan(amount, tick));
		block(l, tick, "orphan");
	}

	/** A bar or HUD value lowered my HP bound (or the model's HP): it may hold a hit counted here. */
	void lowered(int idx, int tick, String why)
	{
		Life l = lives.get(idx);
		if (l != null) voidHits(l, tick, why);
	}

	/** UserJoin / UserPart / a reconnect / a party change: every teammate hit stops counting (calibration kept). */
	void reset(String why, int tick)
	{
		log("preset why=" + why + " t=" + tick);
		for (Life l : lives.values()) voidHits(l, tick, why);
	}

	/** A member left: his hits and calibration go. */
	void part(long member, int tick)
	{
		members.remove(member);
		seenD.remove(member);
		for (Life l : lives.values())
		{
			boolean any = false;
			for (Hit h : l.hits) if (h.member == member && !h.voided) { h.voided = true; any = true; }
			if (any) block(l, tick, "part");
		}
	}

	private void voidHits(Life l, int tick, String why)
	{
		boolean any = false;
		for (Hit h : l.hits) if (!h.voided && !h.claimed && h.recv <= tick) { h.voided = true; any = true; nVoid++; }
		if (any || l.ep != null && l.ep.showing) block(l, tick, "void-" + why);
	}

	private void block(Life l, int tick, String why)
	{
		if (tick + WINDOW >= l.block) { l.block = tick + WINDOW; l.blockWhy = why; }
		unshow(l, why, tick);
	}

	private void taint(Life l, String why, int tick)
	{
		if (l.taint == null) { l.taint = why; log("ptaint idx=" + l.idx + " why=" + why + " t=" + tick); }
		unshow(l, why, tick);
	}

	private void unshow(Life l, String why, int tick)
	{
		if (l.ep == null || !l.ep.showing) return;
		l.ep.showing = false;
		log("punmark idx=" + l.idx + " why=" + why + " t=" + tick);
	}

	private void result(Life l, String how, int tick)
	{
		Episode e = l.ep;
		e.result = how;
		e.showing = false;
		if (how.equals("ok")) nOk++;
		else if (how.equals("early")) { nEarly++; lost.add(e.raw); }
		else nVoidResult++;
		log("PARTYMARK_RESULT rule=party idx=" + l.idx + " npc=" + e.raw + " result=" + how + " marked=" + e.tick + " until=" + e.until + " t=" + tick);
	}

	/** End of a tick: hits past their window and old orphans go; a would-mark alive after its horizon + 1 is early. */
	void tick(int now)
	{
		this.now = now;
		for (Life l : lives.values())
		{
			l.hits.removeIf(h -> h.claimed || h.voided || h.expiry < now);
			l.orphans.removeIf(o -> o.claimed || now - o.tick > WINDOW);
			if (l.ep != null && l.ep.result == null && !l.dead && now > l.ep.until + 1) result(l, "early", now);
		}
	}

	/** The teammate damage counted on idx now (low ends). */
	int team(int idx, int now)
	{
		Life l = lives.get(idx);
		int s = 0;
		if (l != null) for (Hit h : l.hits) if (counts(h, now)) s += h.lo;
		return s;
	}

	private boolean counts(Hit h, int now)
	{
		return h.counted && !h.claimed && !h.voided && h.expiry >= now && members.containsKey(h.member);
	}

	int orphans(int idx)
	{
		Life l = lives.get(idx);
		int n = 0;
		if (l != null) for (Orphan o : l.orphans) if (!o.claimed) n++;
		return n;
	}

	String lastGate(int idx) { Life l = lives.get(idx); return l == null ? "" : l.gate; }

	boolean showing(int idx)
	{
		Life l = lives.get(idx);
		return l != null && l.ep != null && l.ep.showing && l.ep.result == null;
	}

	/** KP members heard from in the last RECENT ticks (calibrated, this version). */
	int active(int now)
	{
		int n = 0;
		for (Member m : members.values()) if (m.diffs.size() >= CAL_MIN && m.seen >= now - RECENT) n++;
		return n;
	}

	/**
	 * The party rule for idx at my tick now. others: other players whose target is this NPC (the plugin counts them);
	 * solo: the solo rule marks it already (logged only). True = a party would-mark (shown only with the setting).
	 */
	boolean evaluate(int idx, Brain brain, int others, boolean solo, int now)
	{
		Life l = lives.get(idx);
		Model m = brain.models.get(idx);
		if (l == null || m == null || l.dead) return false;
		int team = 0, horizon = now, n = 0;
		StringBuilder hs = new StringBuilder();
		for (Hit h : l.hits)
			if (counts(h, now)) { team += h.lo; horizon = Math.max(horizon, h.expiry); n++; hs.append(h.lo).append('@').append(h.recv).append(','); }
		if (n == 0 || !brain.partySafe(m, team, horizon)) { unshow(l, "cover", now); return false; }
		int until = brain.partyB;
		String why = l.taint != null ? "taint-" + l.taint
			: lost.contains(m.raw) ? "lost"
			: versionBlock >= now ? "version"
			: capBlock >= now ? "cap"
			: l.block >= now ? l.blockWhy
			: others > active(now) ? "attackers"
			: null;
		if (why != null)
		{
			unshow(l, why, now);
			if (!why.equals(l.gate))
			{
				l.gate = why; nGate++;
				log("PARTYGATE why=" + why + " idx=" + idx + " npc=" + m.raw + " team=" + team + " others=" + others + " active=" + active(now) + " t=" + now);
			}
			return false;
		}
		l.gate = "";
		if (l.ep != null && l.ep.result == null)
		{
			if (!l.ep.showing) { l.ep.showing = true; log("premark idx=" + idx + " t=" + now); }
			return true;
		}
		Episode e = new Episode();
		e.tick = now; e.until = until; e.raw = m.raw; e.showing = true; e.solo = solo;
		l.ep = e;
		nWould++;
		log("PARTYMARK rule=party idx=" + idx + " npc=" + m.raw + " hp=" + m.hp + " team=" + team + " hits=" + hs + " mine=" + m.pend.size()
			+ " until=" + until + " solo=" + (solo ? 1 : 0) + " others=" + others + " t=" + now);
		return true;
	}
}
