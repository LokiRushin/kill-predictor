package com.killpredictor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

/**
 * Three real fights, logged by the detail log (one event per line: XP drops, hitsplats, health bars, deaths), replayed
 * through the Brain as the plugin feeds it. Each must give exactly the recorded reference: the DEAD state of every
 * monster after every event, the counters and the saved data, at each "Kill marks on healing monsters" level. The
 * references come from the original single-file build, so this also proves the split into classes changed nothing.
 */
public class FixtureReplayTest
{
	static final String[] FIXTURES = {"kpdbg-2026-11-30", "kpdbg-2026-12-05-live1", "kpdbg-2026-12-06-live2"};

	static final class Ev
	{
		final String kind;
		final Map<String, String> f = new LinkedHashMap<>();
		final int line;

		Ev(String kind, int line) { this.kind = kind; this.line = line; }

		int i(String k, int def) { String v = f.get(k); return v == null ? def : Integer.parseInt(v); }

		boolean b(String k, boolean def) { String v = f.get(k); return v == null ? def : Boolean.parseBoolean(v); }

		int t() { return i("t", -1); }
	}

	static List<String> lines(String name) throws IOException
	{
		InputStream in = FixtureReplayTest.class.getResourceAsStream(name);
		assertNotNull("resource " + name, in);
		List<String> out = new ArrayList<>();
		try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)))
		{
			for (String l; (l = r.readLine()) != null; ) out.add(l);
		}
		return out;
	}

	static List<Ev> load(String name) throws IOException
	{
		List<Ev> out = new ArrayList<>();
		int n = 0;
		for (String l : lines(name))
		{
			n++;
			l = l.trim();
			if (l.isEmpty() || l.startsWith("#")) continue;
			String[] p = l.split("\\s+");
			Ev e = new Ev(p[0], n);
			for (int i = 1; i < p.length; i++)
			{
				int eq = p[i].indexOf('=');
				if (eq > 0) e.f.put(p[i].substring(0, eq), p[i].substring(eq + 1));
			}
			out.add(e);
		}
		resolveIdx(out);
		return out;
	}

	/** Old logs carry no NPC index (each "new" line starts a monster) and no deaths (the last splat of a monster is its death). */
	static void resolveIdx(List<Ev> evs)
	{
		Map<Integer, Integer> cur = new HashMap<>();
		int next = 1;
		boolean hasIdx = false, hasDeath = false;
		for (Ev e : evs)
		{
			if (e.f.containsKey("idx")) hasIdx = true;
			if (e.kind.equals("bar") || e.kind.equals("dead")) hasDeath = true;
		}
		for (Ev e : evs)
		{
			if (e.kind.equals("session")) { cur.clear(); continue; }
			if (hasIdx || !e.f.containsKey("npc")) continue;
			int npc = e.i("npc", -1);
			if (e.kind.equals("new"))
			{
				Integer old = cur.get(npc);
				if (old != null) e.f.put("prevIdx", String.valueOf(old));
				cur.put(npc, next++);
			}
			else if (!cur.containsKey(npc)) cur.put(npc, next++);
			e.f.put("idx", String.valueOf(cur.get(npc)));
		}
		if (hasDeath) return;
		Map<Integer, Ev> lastSplat = new HashMap<>();
		for (Ev e : evs)
		{
			if (e.kind.equals("session")) { for (Ev s : lastSplat.values()) s.f.put("kill", "true"); lastSplat.clear(); }
			else if (e.kind.equals("splat") && e.b("mine", true)) lastSplat.put(e.i("idx", -1), e);
			else if (e.kind.equals("new") && e.f.containsKey("prevIdx"))
			{
				Ev s = lastSplat.remove(Integer.parseInt(e.f.get("prevIdx")));
				if (s != null) s.f.put("kill", "true");
			}
		}
		for (Ev s : lastSplat.values()) s.f.put("kill", "true");
	}

	private static void endTick(Brain b, int t, Map<Integer, int[]> bars, Set<Integer> dying)
	{
		b.tick(t);
		for (Map.Entry<Integer, int[]> e : bars.entrySet()) if (!dying.contains(e.getKey())) b.bar(e.getKey(), e.getValue()[0], e.getValue()[1]);
		for (int idx : dying) { b.bar(idx, 0, 30); bars.put(idx, new int[]{0, 30}); }
		dying.clear();
	}

	/** The events through the Brain, as the plugin feeds it. Returns the reference text. */
	static Brain last;                                     // the last replay's Brain (its counters)

	static String replay(List<Ev> evs, int mode)
	{
		Brain b = new Brain(BonusTable.BONUS);
		b.countedSafest = true;                    // 2026-12-13: the references were made with the counted rules at Safest
		last = b;
		if (mode != Brain.SAFEST) b.clock = new HealClock(b);
		b.healMode = mode;
		Map<Integer, Integer> rawOf = new HashMap<>();
		for (Ev e : evs)
			if ((e.kind.equals("spawn") && e.f.containsKey("id")) || e.f.containsKey("raw"))
				rawOf.putIfAbsent(e.i("idx", -1), e.kind.equals("spawn") ? e.i("id", -1) : e.i("raw", -1));
		Map<Integer, Integer> maxHp = new HashMap<>(), startHp = new HashMap<>();
		Map<Integer, int[]> bars = new HashMap<>();
		Set<Integer> dying = new HashSet<>();
		Map<Integer, ArrayDeque<Integer>> dropLines = new HashMap<>();
		StringBuilder trace = new StringBuilder();
		int curT = -1;
		Ev lastDrop = null;
		for (Ev e : evs)
		{
			if (e.kind.equals("session"))
			{
				if (curT >= 0) endTick(b, curT, bars, dying);
				b.clear(); curT = -1; bars.clear(); dying.clear(); maxHp.clear(); startHp.clear(); dropLines.clear();
				continue;
			}
			int t = e.t();
			if (t >= 0)
			{
				if (curT >= 0 && t > curT)
				{
					endTick(b, curT, bars, dying);
					for (int k = curT + 1; k < t; k++) endTick(b, k, bars, dying);
				}
				if (t > curT) curT = t;
			}
			int idx = e.i("idx", -1);
			if (rawOf.containsKey(idx) && (e.kind.equals("xp") || e.kind.equals("splat"))) b.rawIds.put(idx, rawOf.get(idx));
			switch (e.kind)
			{
				case "spawn":
					b.spawned(idx, t);
					break;
				case "drop":
					lastDrop = e;
					break;
				case "new":
					if (e.f.containsKey("prevIdx")) { int p = Integer.parseInt(e.f.get("prevIdx")); b.remove(p); bars.remove(p); }
					maxHp.put(idx, e.i("maxHp", 0));
					startHp.put(idx, e.i("startHp", e.i("maxHp", 0)));
					break;
				case "xp":
				{
					String tb = e.f.get("table");
					if (tb != null && !tb.equals("g") && e.i("npc", -1) >= 1_000_000) b.kinds.put(e.i("npc", -1), Integer.parseInt(tb));
					int npc = e.i("npc", -1), max = e.i("max", maxHp.getOrDefault(idx, 0));
					if (b.clock != null && lastDrop != null && lastDrop.t() == t && lastDrop.i("delta", -1) == e.i("delta", -2) && lastDrop.i("tgt", -1) == idx)
						b.nextFlight = new FlightCtx(lastDrop.i("weapon", -1), lastDrop.i("style", -1), lastDrop.i("anim", -1), lastDrop.i("dist", -1))
							.proj(lastDrop.i("proj", -1), lastDrop.i("pland", -1));
					lastDrop = null;
					b.xp(e.i("delta", 0), idx, npc, max, e.i("start", startHp.getOrDefault(idx, max)), e.b("multi", false), e.b("predict", true), t);
					dropLines.computeIfAbsent(idx, k -> new ArrayDeque<>()).add(e.line);
					break;
				}
				case "skip":
					b.skip(e.i("delta", 0), t, e.f.getOrDefault("why", "?"), e.i("tgt", -1));
					break;
				case "gone":
					b.remove(idx); bars.remove(idx);
					break;
				case "splat":
				{
					int npc = e.i("npc", -1), max = maxHp.getOrDefault(idx, e.i("max", 0));
					b.splat(idx, npc, max, startHp.getOrDefault(idx, max), e.i("type", 16), e.i("amount", 0), e.b("mine", true), t);
					if (e.b("mine", true) && Hits.isMyHitType(e.i("type", 16)))
					{
						ArrayDeque<Integer> dl = dropLines.get(idx);
						if (dl != null) dl.poll();
					}
					if (e.b("kill", false)) dying.add(idx);
					break;
				}
				case "bar":
					bars.put(idx, new int[]{e.i("ratio", -1), e.i("scale", -1)});
					break;
				default:
					break;
			}
			for (Map.Entry<Integer, Model> m : b.models.entrySet())
				trace.append(e.line).append(':').append(m.getKey()).append(b.predictedDead(m.getKey()) ? '+' : '-').append(' ');
		}
		if (curT >= 0) endTick(b, curT, bars, dying);
		StringBuilder sb = new StringBuilder();
		sb.append("counters matches=").append(b.nMatch).append(" misses=").append(b.nMiss).append(" neutral=").append(b.nNeutral)
			.append(" marks=").append(b.nMark).append(" early=").append(b.nEarly).append('\n');
		sb.append("trusted ").append(b.saveTrusted()).append('\n');
		sb.append("progress ").append(b.saveProgress()).append('\n');
		sb.append("hpinfo ").append(b.saveHp()).append('\n');
		sb.append("recovery ").append(b.saveRecovery()).append('\n');
		if (b.clock != null) sb.append("healclock ").append(b.clock.saveOwn()).append('\n');
		if (b.clock != null) sb.append("healcarry ").append(b.clock.saveCarry()).append('\n');
		sb.append("healprior ").append(b.savePrior()).append('\n');
		sb.append("trace ").append(trace).append('\n');
		return sb.toString();
	}

	static void check(String fixture, String level, int mode) throws IOException
	{
		String want = String.join("\n", lines(fixture + "." + level + ".expected")) + "\n";
		String got = replay(load(fixture + ".txt"), mode);
		String[] w = want.split("\n"), g = got.split("\n");
		for (int i = 0; i < Math.min(w.length, g.length); i++) assertEquals(fixture + " " + level + " line " + (i + 1), w[i], g[i]);
		assertEquals(fixture + " " + level, want, got);
	}

	@Test
	public void safestMatchesTheReference() throws IOException
	{
		for (String f : FIXTURES) check(f, "safest", Brain.SAFEST);
	}

	@Test
	public void balancedMatchesTheReference() throws IOException
	{
		for (String f : FIXTURES) check(f, "balanced", Brain.BALANCED);
	}

	@Test
	public void fastMatchesTheReference() throws IOException
	{
		for (String f : FIXTURES) check(f, "fast", Brain.FAST);
	}

	/** The 40/3 decoder with one floor reads every drop of the real logs (defensive Tumeken's shadow in live2) with no misfit. */
	@Test
	public void realLogsDecodeWithoutAMisfit() throws IOException
	{
		for (String f : FIXTURES)
		{
			replay(load(f + ".txt"), Brain.SAFEST);
			assertEquals(f + ": misfit resets", 0, last.nMisfit);
			assertTrue(f, last.nMatch > 0);
		}
	}

	@Test
	public void realLogsHaveNoMissAndNoWrongMarkAtSafest() throws IOException
	{
		for (String f : FIXTURES)
		{
			String first = lines(f + ".safest.expected").get(0);
			assertTrue(f + ": " + first, first.contains(" misses=0 ") && first.endsWith(" early=0"));
		}
	}
}
