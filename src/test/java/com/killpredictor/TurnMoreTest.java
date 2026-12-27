package com.killpredictor;

import net.runelite.api.GameState;
import net.runelite.api.Hitsplat;
import net.runelite.api.NPC;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.HitsplatApplied;
import net.runelite.api.events.NpcChanged;
import net.runelite.api.events.NpcDespawned;
import net.runelite.api.events.NpcSpawned;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** h-review2: can the note on a change of form reach another life? A Loar Shadow (38) is hit for 10 and turns; then something happens; then a full Shade (38) with the same number is hit for 5. */
public class TurnMoreTest
{
	private static final int SHADOW = 1276, SHADE = 1277;

	@After
	public void realTimeAgain() { KillPredictorPlugin.WALL = SecondCopyFights.REAL; }

	private static final class P
	{
		final SecondCopyFights f; final NPC n = mock(NPC.class); final int index; int id, hp, ratio = -1;

		P(SecondCopyFights f, int index, int id, boolean event)
		{
			this.f = f; this.index = index; this.id = id; hp = 38;
			when(n.getIndex()).thenReturn(index);
			when(n.getId()).thenAnswer(i -> this.id);
			when(n.getName()).thenAnswer(i -> this.id == SHADOW ? "Loar Shadow" : "Loar Shade");
			when(n.getCombatLevel()).thenReturn(40);
			when(n.isDead()).thenAnswer(i -> hp <= 0);
			when(n.getHealthScale()).thenAnswer(i -> ratio < 0 ? -1 : 30);
			when(n.getHealthRatio()).thenAnswer(i -> ratio);
			if (event) f.plugin.onNpcSpawned(new NpcSpawned(n));
		}

		void splat(int d)
		{
			hp -= d; ratio = 1 + 29 * hp / 38;
			Hitsplat h = mock(Hitsplat.class);
			when(h.getHitsplatType()).thenReturn(16); when(h.getAmount()).thenReturn(d); when(h.isMine()).thenReturn(true);
			HitsplatApplied e = new HitsplatApplied(); e.setActor(n); e.setHitsplat(h);
			f.plugin.onHitsplatApplied(e);
		}

		void turn() { id = SHADE; f.plugin.onNpcChanged(new NpcChanged(n, null)); }
		int hp0() { return f.plugin.more.brain.models.get(index).hp0(); }
	}

	private static SecondCopyFights start() { return new SecondCopyFights(SHADE, "Loar Shade", 40, 38, 100).start(); }
	private static void ticks(SecondCopyFights f, int k) { for (int i = 0; i < k; i++) { f.plugin.onGameTick(new GameTick()); f.tick++; } }
	private static void state(SecondCopyFights f, GameState s) { GameStateChanged e = new GameStateChanged(); e.setGameState(s); f.plugin.onGameStateChanged(e); }

	/** The damage carried into the life hit for 5: 0 is right. */
	private static int carried(java.util.function.BiConsumer<SecondCopyFights, P> between, boolean spawnEvent)
	{
		SecondCopyFights f = start();
		P p = new P(f, 77, SHADOW, true);
		ticks(f, 2);
		p.splat(10); p.turn();
		ticks(f, 1);
		between.accept(f, p);
		P q = new P(f, 77, SHADE, spawnEvent);
		ticks(f, 1);
		q.splat(5);
		int c = q.hp - q.hp0();
		f.plugin.shutDown();
		return c;
	}

	@Test
	public void control()
	{
		SecondCopyFights f = start();
		P p = new P(f, 77, SHADOW, true);
		ticks(f, 2); p.splat(10); p.turn(); ticks(f, 1); p.splat(5);
		assertEquals("goes on with both hits", 23, p.hp0());
		assertTrue(f.plugin.more.brain.models.get(77).turned);
	}

	@Test
	public void nothingIsCarriedIntoAnotherLife()
	{
		StringBuilder o = new StringBuilder();
		int bad = 0;
		String[] name = {"hop", "login screen", "loading", "despawn + spawn", "spawn only", "spawn while the old one is still there, 2 ticks later"};
		java.util.List<java.util.function.BiConsumer<SecondCopyFights, P>> how = java.util.Arrays.asList(
			(f, p) -> { state(f, GameState.HOPPING); f.tick = 10; f.login(); },
			(f, p) -> { state(f, GameState.LOGIN_SCREEN); f.tick = 10; f.login(); },
			(f, p) -> state(f, GameState.LOADING),
			(f, p) -> f.plugin.onNpcDespawned(new NpcDespawned(p.n)),
			(f, p) -> { },
			(f, p) -> ticks(f, 2));
		for (int i = 0; i < name.length; i++) { int c = carried(how.get(i), true); o.append(name[i]).append('=').append(c).append("; "); if (c != 0) bad++; }
		int d = carried((f, p) -> { f.plugin.shutDown(); f.plugin = f.made(); f.plugin.startUp(); f.login(); }, true); o.append("new plugin=").append(d).append("; "); if (d != 0) bad++;
		d = carried((f, p) -> { f.plugin.shutDown(); f.plugin.startUp(); f.login(); }, false); o.append("off and on, no spawn event=").append(d).append("; "); if (d != 0) bad++;
		d = carried((f, p) -> state(f, GameState.LOADING), false); o.append("loading, no spawn event=").append(d).append("; "); if (d != 0) bad++;
		d = carried((f, p) -> f.plugin.onNpcDespawned(new NpcDespawned(p.n)), false); o.append("despawn, no spawn event=").append(d);
		System.out.println("R2 carried damage: " + o);
		assertEquals(0, bad);
	}

	@Test
	public void twoChangeInOneTick()
	{
		SecondCopyFights f = start();
		P a = new P(f, 77, SHADOW, true), b = new P(f, 78, SHADOW, true);
		ticks(f, 2);
		a.splat(10); b.splat(3); b.turn(); a.turn();
		ticks(f, 1);
		b.splat(2); a.splat(5);
		System.out.println("R2 two in one tick: " + a.hp0() + "/" + a.hp + " and " + b.hp0() + "/" + b.hp);
		assertEquals(a.hp, a.hp0()); assertEquals(b.hp, b.hp0());
	}
}
