package com.killpredictor;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * The per-monster Hitpoints XP bonus (NPC id -> thousandths, 0 = no prediction), read from the resource xp_bonus.txt
 * that tools/gen_table.py makes from the OSRS Wiki. An id not listed uses the 1.0 guess.
 */
final class BonusTable
{
	static final Map<Integer, Integer> BONUS = load();

	private BonusTable() { }

	static Map<Integer, Integer> load()
	{
		try (InputStream in = BonusTable.class.getResourceAsStream("xp_bonus.txt"))
		{
			if (in == null) return Collections.emptyMap();
			return Collections.unmodifiableMap(parse(new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))));
		}
		catch (IOException e)
		{
			return Collections.emptyMap();
		}
	}

	static Map<Integer, Integer> parse(BufferedReader r) throws IOException
	{
		Map<Integer, Integer> out = new HashMap<>();
		for (String line; (line = r.readLine()) != null; )
		{
			int i = line.indexOf('=');
			if (line.startsWith("#") || i <= 0) continue;
			try { out.put(Integer.parseInt(line.substring(0, i).trim()), Integer.parseInt(line.substring(i + 1).trim())); }
			catch (NumberFormatException ignored) { }
		}
		return out;
	}
}
