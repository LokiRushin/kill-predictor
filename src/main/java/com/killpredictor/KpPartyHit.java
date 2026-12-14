package com.killpredictor;

import net.runelite.client.party.messages.PartyMemberMessage;

/** A predicted hit of mine party members running Kill Predictor may count (short field names keep the message small). v 0 = a missing field: invalid. */
public class KpPartyHit extends PartyMemberMessage
{
	public int v, w, wv, t, i, n, a, lo, hi, d, e, f;
}
