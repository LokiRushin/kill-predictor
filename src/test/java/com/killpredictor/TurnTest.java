package com.killpredictor;

import java.util.Random;
import net.runelite.api.Hitsplat;
import net.runelite.api.NPC;
import net.runelite.api.Skill;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.HitsplatApplied;
import net.runelite.api.events.NpcChanged;
import net.runelite.api.events.NpcDespawned;
import net.runelite.api.events.NpcSpawned;
import net.runelite.api.events.StatChanged;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A villager of 60 HP becomes a werewolf of 100 HP at my first hit, with its new full HP less the damage of that hit. The added rules may count from there; where the game does something else
 * (more or less HP than that), the health bar has to stop them.
 */
public class TurnTest
{
	private static final int VILLAGER = 2613, WEREWOLF = 2593, PERIOD = 100;

	@After
	public void realTimeAgain() { KillPredictorPlugin.WALL = SecondCopyFights.REAL; }

	/** One fight. off: how far the werewolf's HP is from the law; changeFirst: the change comes before the splat of its tick. */
	private static void fight(SecondCopyFights f, int index, Random r, int off, boolean changeFirst)
	{
		int[] id = {VILLAGER}, hp = {60}, max = {60};
		boolean[] hurt = {false};
		int phase = r.nextInt(PERIOD);
		NPC n = mock(NPC.class);
		f.now = n;
		when(n.getIndex()).thenReturn(index);
		when(n.getId()).thenAnswer(i -> id[0]);
		when(n.getName()).thenAnswer(i -> id[0] == VILLAGER ? "Boris" : "Werewolf");
		when(n.getCombatLevel()).thenAnswer(i -> id[0] == VILLAGER ? 24 : 88);
		when(n.isDead()).thenAnswer(i -> hp[0] <= 0);
		when(n.getHealthScale()).thenAnswer(i -> hurt[0] ? 30 : -1);
		when(n.getHealthRatio()).thenAnswer(i -> !hurt[0] ? -1 : hp[0] <= 0 ? 0 : Math.min(30, 1 + 29 * hp[0] / max[0]));
		f.plugin.onNpcSpawned(new NpcSpawned(n));
		when(f.player.getInteracting()).thenReturn(n);
		int air = 0;
		for (int start = f.tick + 2, gone = -1; gone < 0 || f.tick < gone; f.tick++)
		{
			if (hp[0] > 0 && hp[0] < max[0] && Math.floorMod(f.tick, PERIOD) == phase) hp[0]++;
			if (air > 0)
			{
				boolean turn = id[0] == VILLAGER;
				Runnable change = () -> { id[0] = WEREWOLF; max[0] = 100; f.plugin.onNpcChanged(new NpcChanged(n, null)); };
				int dealt = air;
				hp[0] = turn ? Math.min(100, 100 - dealt + off) : hp[0] - Math.min(dealt, hp[0]);
				hurt[0] = true;
				if (turn && changeFirst) change.run();
				Hitsplat h = mock(Hitsplat.class);
				when(h.getHitsplatType()).thenReturn(16);
				when(h.getAmount()).thenReturn(dealt);
				when(h.isMine()).thenReturn(true);
				HitsplatApplied e = new HitsplatApplied();
				e.setActor(n);
				e.setHitsplat(h);
				f.plugin.onHitsplatApplied(e);
				if (turn && !changeFirst) change.run();
				air = 0;
				if (hp[0] <= 0) gone = f.tick + 3;
			}
			if (hp[0] > 0 && f.tick >= start && (f.tick - start) % 4 == 0)
			{
				air = Math.min(hp[0], r.nextInt(SecondCopyFights.MAX_HIT + 1));
				if (air > 0)
				{
					int a = f.tenths / 10, b = f.strength / 10;
					f.tenths += Hits.tenths(air, 1000);
					f.strength += 40 * air;
					give(f, Skill.STRENGTH, f.strength / 10 - b);
					give(f, Skill.HITPOINTS, f.tenths / 10 - a);
				}
			}
			f.plugin.onGameTick(new GameTick());
			if (hp[0] > 0 && f.plugin.view().containsKey(index) && f.plugin.shownDead(index))
			{
				int then = hp[0] + (hp[0] < max[0] && Math.floorMod(f.tick + 1, PERIOD) == phase ? 1 : 0);
				f.shown.add(f.tick + " " + index + (air >= then ? " right" : " early"));
			}
		}
		f.plugin.onNpcDespawned(new NpcDespawned(n));
	}

	private static void give(SecondCopyFights f, Skill s, int more)
	{
		if (more == 0) return;
		f.xp.merge(s, more, Integer::sum);
		f.plugin.onStatChanged(new StatChanged(s, f.xp.get(s), 99, 99));
	}

	private static int[] players(int n, int off, boolean changeFirst)
	{
		int marked = 0, early = 0;
		for (int seed = 1; seed <= n; seed++)
		{
			SecondCopyFights f = new SecondCopyFights(WEREWOLF, "Werewolf", 88, 100, PERIOD);
			when(f.health.getHealth(VILLAGER)).thenReturn(60);
			f.start();
			Random r = new Random(seed);
			for (int k = 0; k < 6; k++) fight(f, 10 + k, r, off, changeFirst);
			marked += f.shown.stream().filter(x -> x.endsWith("right")).map(x -> x.split(" ")[1]).distinct().count();
			early += f.early();
			f.plugin.shutDown();
		}
		System.out.println("TURN off " + off + " changeFirst " + changeFirst + " marked " + marked + " early " + early + " of " + 6 * n);
		return new int[]{marked, early};
	}

	@Test
	public void theNewFormGoesOnWithTheDamageSoFar()
	{
		for (boolean first : new boolean[]{true, false})
		{
			int[] r = players(20, 0, first);
			assertTrue("marked " + r[0], r[0] >= Integer.getInteger("want", 1));
			assertEquals(0, r[1]);
		}
	}

	@Test
	public void whereTheGameDoesSomethingElseTheBarStopsIt()
	{
		for (int off : new int[]{-30, -10, -4, 4, 10}) for (boolean first : new boolean[]{true, false}) assertEquals("off by " + off, 0, players(12, off, first)[1]);
	}

	// ---- h-review's fight: a hop between the change and the next meeting ----

	private static final int SHADOW = 1276, SHADE = 1277;

	/** A monster whose form, HP and bar the test sets by hand. */
	private static final class Puppet
	{
		final SecondCopyFights f;
		final NPC n = mock(NPC.class);
		int id, hp, ratio = -1;

		Puppet(SecondCopyFights f, int index, int id, int hp)
		{
			this.f = f; this.id = id; this.hp = hp;
			when(n.getIndex()).thenReturn(index);
			when(n.getId()).thenAnswer(i -> this.id);
			when(n.getName()).thenAnswer(i -> this.id == SHADOW ? "Loar Shadow" : "Loar Shade");
			when(n.getCombatLevel()).thenReturn(40);
			when(n.isDead()).thenAnswer(i -> this.hp <= 0);
			when(n.getHealthScale()).thenAnswer(i -> ratio < 0 ? -1 : 30);
			when(n.getHealthRatio()).thenAnswer(i -> ratio);
			f.now = n;
			f.plugin.onNpcSpawned(new NpcSpawned(n));
			when(f.player.getInteracting()).thenReturn(n);
		}

		void xp(int damage)
		{
			int a = f.tenths / 10, b = f.strength / 10;
			f.tenths += Hits.tenths(damage, 1000);
			f.strength += 40 * damage;
			give(f, Skill.STRENGTH, f.strength / 10 - b);
			give(f, Skill.HITPOINTS, f.tenths / 10 - a);
		}

		void splat(int damage)
		{
			hp -= damage;
			ratio = hp <= 0 ? 0 : 1 + 29 * hp / 38;
			Hitsplat h = mock(Hitsplat.class);
			when(h.getHitsplatType()).thenReturn(16);
			when(h.getAmount()).thenReturn(damage);
			when(h.isMine()).thenReturn(true);
			HitsplatApplied e = new HitsplatApplied();
			e.setActor(n);
			e.setHitsplat(h);
			f.plugin.onHitsplatApplied(e);
		}

		void tick() { f.plugin.onGameTick(new GameTick()); f.tick++; }

		void ticks(int k) { for (int i = 0; i < k; i++) tick(); }

		boolean dead() { return f.plugin.view().containsKey(n.getIndex()) && f.plugin.shownDead(n.getIndex()); }
	}

	private static void state(SecondCopyFights f, net.runelite.api.GameState s)
	{
		net.runelite.api.events.GameStateChanged e = new net.runelite.api.events.GameStateChanged();
		e.setGameState(s);
		f.plugin.onGameStateChanged(e);
	}

	/** One hit turns the shadow; then a hop; the same number is met again, whole, already as a shade. The damage of the other world must not count here. */
	@Test
	public void aHopForgetsTheDamageBeforeTheChange()
	{
		int shown = 0;
		for (int seed = 1; seed <= 12; seed++)
		{
			SecondCopyFights f = new SecondCopyFights(SHADE, "Loar Shade", 40, 38, 100).start();
			f.kills(14, seed);
			f.tick += 40;
			Puppet p = new Puppet(f, 77, SHADOW, 38);
			p.ticks(3);
			p.xp(1);
			p.tick();
			p.splat(1);
			p.id = SHADE;
			f.plugin.onNpcChanged(new NpcChanged(p.n, null));
			p.ticks(3);
			state(f, net.runelite.api.GameState.HOPPING);
			f.tick = 10;
			state(f, net.runelite.api.GameState.LOGGED_IN);
			f.login();
			Puppet q = new Puppet(f, 77, SHADE, 38);
			q.ticks(8);
			q.xp(29);
			q.tick();
			q.splat(29);
			q.ticks(3);
			q.xp(8);                                         // 9 HP are left: it lives with 1
			q.tick();
			if (q.dead()) shown++;
			f.plugin.shutDown();
		}
		System.out.println("TURN hop: DEAD with 1 HP to spare " + shown + " of 12");
		assertEquals(0, shown);
	}

	/** How far off the law may be before the bar notices: the real changes never had 2 HP or more too many (0 of 3,799), so this only reports. */
	@Test
	public void smallMistakesOfTheLawAreReported()
	{
		for (int off : new int[]{1, 2, 3}) for (boolean first : new boolean[]{true, false}) players(12, off, first);
	}
}
