package com.killpredictor;

import org.junit.After;
import org.junit.Test;

/** h-review2: the healing list says 20 (or 50) ticks, the truth is faster; RuneLite's maximum is right. */
public class RefutedListTest
{
	@After
	public void realTimeAgain() { KillPredictorPlugin.WALL = SecondCopyFights.REAL; }

	@Test
	public void grid()
	{
		int players = Integer.getInteger("players", 60), kills = Integer.getInteger("kills", 8);
		long from = Long.getLong("from", 1), t = System.currentTimeMillis();
		boolean lines = Boolean.getBoolean("lines");
		String who = System.getProperty("who", "Lesser demon,2005,82,79");
		String[] w = who.split(",");
		int id = Integer.parseInt(w[1]);
		for (String p : System.getProperty("periods", "5,8,10,12,15,17").split(","))
		{
			int right = 0, early = 0, wrong = 0, off = 0;
			for (long seed = from; seed < from + players; seed++)
			{
				SecondCopyFights f = new SecondCopyFights(id, w[0], Integer.parseInt(w[2]), Integer.parseInt(w[3]), Integer.parseInt(p)).start();
				f.friend = Boolean.getBoolean("friend");
				f.kills(kills, seed);
				right += f.shown.stream().filter(x -> x.endsWith("right")).map(x -> x.split(" ")[1]).distinct().count();
				early += f.shown.stream().filter(x -> x.endsWith("early")).map(x -> x.split(" ")[1]).distinct().count();
				wrong += f.plugin.more.brain.nAddedWrong;
				if (f.plugin.more.brain.clockOff.contains(id)) off++;
				if (lines) for (String x : f.shown) System.out.println("R2 line p" + p + " s" + seed + " " + x);
				f.plugin.shutDown();
			}
			System.out.println("R2 " + w[0] + " heals every " + p + ": fights " + players * kills + " right " + right + " early " + early + " added-wrong " + wrong + " list refuted for " + off + " of " + players + " players");
		}
		System.out.println("R2 seconds " + (System.currentTimeMillis() - t) / 1000);
	}
}
