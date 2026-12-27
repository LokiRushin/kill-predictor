package com.killpredictor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** RuneLite may write its file, or change the profile, between two keys of one save, and never repeats a write that failed: what was learned must not get there without the stops known then. */
public class StopOrderTest
{
	private static final String KEY = "plus.earlyoff", ID = "~2090;";

	/** SecondCopyFights whose store can be watched, and changed, before every write. */
	private static final class Watched extends SecondCopyFights
	{
		final List<String> writes = new ArrayList<>();
		final Map<String, String> changed = new HashMap<>();
		Runnable before = () -> { };

		Watched() { super(2090, "Moss giant", 42, 60, 100); }

		@Override KillPredictorPlugin made()
		{
			KillPredictorPlugin p = super.made();
			p.store = new Store()
			{
				@Override public String get(String k) { return saved.get(k); }
				@Override public void set(String k, String v) { before.run(); writes.add(k); if (!v.equals(saved.put(k, v))) changed.put(k, v); }
			};
			return p;
		}

		Watched begin() { start(); return this; }
	}

	@After
	public void realTimeAgain() { KillPredictorPlugin.WALL = SecondCopyFights.REAL; }

	private static void wrong(Watched f, int raw) throws Exception
	{
		Model m = new Model(1, raw, 60);
		m.raw = raw;
		m.addStory = true;
		java.lang.reflect.Method w = Brain.class.getDeclaredMethod("addedWrong", Model.class, int.class);
		w.setAccessible(true);
		w.invoke(f.plugin.more.brain, m, 10);
	}

	private static boolean stopped(Map<String, String> saved) { return saved.getOrDefault(KEY, "").contains(ID); }

	/** What was learned with the added rules, as it is saved. */
	private static Map<String, String> learned(Map<String, String> saved)
	{
		Map<String, String> m = new HashMap<>(saved);
		m.keySet().removeIf(k -> !k.startsWith("plus.") || k.equals(KEY));
		return m;
	}

	private static void oneTick(Watched f) { f.plugin.onGameTick(new net.runelite.api.events.GameTick()); f.tick++; }

	@Test
	public void nothingLearnedIsSavedBeforeTheStopOfItsTick() throws Exception
	{
		Watched f = new Watched().begin();
		f.kills(6, 5);
		Map<String, String> was = learned(f.saved);
		wrong(f, 2090);
		f.before = () -> assertTrue("the file could be written here", stopped(f.saved) || learned(f.saved).equals(was));
		oneTick(f);
		assertTrue(stopped(f.saved));
		assertFalse("the tick saved something learned too", learned(f.saved).equals(was));
	}

	@Test
	public void aProfileChangeInTheMiddleOfASaveLeavesTheStopInTheNewOne() throws Exception
	{
		for (int at = 1; at <= 6; at++)
		{
			Watched f = new Watched().begin();
			f.kills(6, 5);
			wrong(f, 2090);
			int[] left = {at};
			f.before = () -> { if (--left[0] == 0) f.saved.clear(); };
			oneTick(f);
			f.before = () -> { };
			if (left[0] > 0) f.saved.clear();
			f.plugin.onConfigChanged(changed());                // RuneLite tells of every key that differs
			oneTick(f);
			assertTrue("changed before write " + at, stopped(f.saved));
		}
	}

	/** RuneLite hands on only values that changed since its last write; a write or an upload that failed is not repeated. */
	@Test
	public void aFailedWriteIsMadeGoodByTheNextOne() throws Exception
	{
		Watched f = new Watched().begin();
		f.kills(3, 5);
		wrong(f, 2090);
		oneTick(f);
		assertEquals(Brain.SAVED_E1 + ID, f.saved.get(KEY));
		f.changed.clear();                                      // this write never reached the disk
		f.kills(6, 6);
		assertFalse("something learned came after it", learned(f.changed).isEmpty());
		assertTrue("the next write brings the stop", stopped(f.changed));
		Brain b = new Brain(new HashMap<>());
		b.loadEarlyOff(f.changed.get(KEY));
		assertEquals("the mark is no id", java.util.Collections.singleton(2090), b.misled);
		assertTrue(b.earlyOff.isEmpty() && b.clockOff.isEmpty());
	}

	@Test
	public void withoutAStopNothingMoreIsWritten()
	{
		Watched f = new Watched().begin();
		f.writes.clear();
		f.kills(12, 5);
		assertFalse(f.writes.contains(KEY));
	}

	private static net.runelite.client.events.ConfigChanged changed()
	{
		net.runelite.client.events.ConfigChanged e = new net.runelite.client.events.ConfigChanged();
		e.setGroup(KillPredictorPlugin.GROUP);
		e.setKey(KEY);
		return e;
	}
}
