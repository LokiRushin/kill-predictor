package com.killpredictor;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Damages that can not be rolled, and what one mistake of that rule may cost. */
public class CutTest
{
	private static final int AXE = 20727, WHIP = 4151;

	@Test
	public void theAxeSkipsSixDamages()
	{
		java.util.Set<Integer> can = new java.util.TreeSet<>(), holes = new java.util.TreeSet<>();
		for (int roll = 1; roll <= 60; roll++) can.add(roll * 1175 / 1000);
		for (int d = 1; d <= 60; d++) if (Brain.impossible("Turoth", AXE, d)) holes.add(d);
		assertEquals(new java.util.TreeSet<>(java.util.Arrays.asList(6, 13, 20, 26, 33, 40)), holes);
		for (int d : holes) assertFalse("" + d, can.contains(d));
	}

	@Test
	public void onlyWhatWasMeasured()
	{
		for (int d = 0; d <= 60; d++)
		{
			assertEquals(d >= 1 && d <= 3, Brain.impossible("Loar Shade", WHIP, d));
			assertEquals(d >= 1 && d <= 2, Brain.impossible("Otherworldly being", WHIP, d));
			assertFalse(Brain.impossible("Turoth", WHIP, d));
			assertFalse(Brain.impossible("Goblin", AXE, d));
			assertFalse(Brain.impossible("King kurask", AXE, d));
			assertFalse(Brain.impossible("Gargoyle", WHIP, d));
			assertFalse(Brain.impossible("Loar Shadow", WHIP, d));
			assertFalse(Brain.impossible(null, AXE, d));
		}
	}

	/** Its stop is saved with the others, comes back, and touches no other rule; an old list without it still loads. */
	@Test
	public void itsStopIsSavedAndStandsAlone() throws Exception
	{
		Brain a = new Brain(new java.util.HashMap<>());
		java.lang.reflect.Field f = Brain.class.getDeclaredField("cutOff");
		f.setAccessible(true);
		@SuppressWarnings("unchecked") java.util.Set<Integer> off = (java.util.Set<Integer>) f.get(a);
		off.add(Brain.law("Kurask"));
		a.earlyOff.add(77);
		String s = a.saveEarlyOff();
		Brain b = new Brain(new java.util.HashMap<>());
		b.loadEarlyOff(s);
		assertEquals(off, f.get(b));
		assertTrue(b.earlyOff.contains(77));
		assertTrue(b.misled.isEmpty());
		assertEquals(s, b.saveEarlyOff());
		b.loadEarlyOff("e1;5;~6;");
		assertTrue(((java.util.Set<?>) f.get(b)).isEmpty());
		assertTrue(b.earlyOff.contains(5) && b.misled.contains(6));
	}

	@Test
	public void oneLawForAllIdsOfAName()
	{
		assertEquals(Brain.law("Turoth"), Brain.law("Kurask"));
		assertEquals(Brain.law("Turoth"), Brain.law("Spiked Turoth"));
		assertFalse(Brain.law("Loar Shade") == Brain.law("Otherworldly being"));
		assertEquals(0, Brain.law("Goblin"));
		assertEquals(0, Brain.law(null));
	}

	private static Object call(Brain b, String name, Class<?>[] types, Object... args) throws Exception
	{
		java.lang.reflect.Method m = Brain.class.getDeclaredMethod(name, types);
		m.setAccessible(true);
		return m.invoke(b, args);
	}

	/** Its wrong DEAD stops this rule for its law and nothing else; a wrong DEAD of another added rule stops the type as before. */
	@Test
	public void aWrongOneStopsOnlyThisRule() throws Exception
	{
		for (boolean cut : new boolean[]{true, false})
		{
			Brain b = new Brain(new java.util.HashMap<>());
			b.plus = true;
			b.called.put(1277, "Loar Shade");
			int[] told = {0};
			b.onStop = () -> told[0]++;
			Model m = new Model(1277, 38, 38);
			m.raw = 1277;
			m.addCut = cut;
			call(b, "addedWrong", new Class<?>[]{Model.class, int.class}, m, 10);
			String s = b.saveEarlyOff();
			assertEquals(cut, s.contains("^1;"));
			assertEquals(!cut, b.earlyOff.contains(1277));
			assertEquals(!cut, b.misled.contains(1277));
			assertTrue("saved at the end of the tick", told[0] > 0);
		}
	}

	/** Bars that fit no clock switch the list's clock off, but not when the monster changed its form: then my idea of its HP may be wrong. */
	@Test
	public void aChangedLifeKeepsTheClock() throws Exception
	{
		for (boolean turned : new boolean[]{true, false})
		{
			Brain b = new Brain(new java.util.HashMap<>());
			b.plus = true;
			b.now = 30;
			Model m = new Model(1277, 38, 38);
			m.raw = 1277;
			m.fresh = true;
			m.turned = turned;
			m.t0 = 10;
			m.hp = 1;
			m.dmgSum = 37;
			m.base = 38;
			m.pend.add(new Pending(5, 0, 0, true, false, 30));
			m.paid.add(new int[]{12, 30});                                        // 30 HP regained in two ticks: no clock of 50 ticks does that
			call(b, "mayLive", new Class<?>[]{Model.class, int.class}, m, 50);
			assertEquals(!turned, b.clockOff.contains(1277));
		}
	}
}
