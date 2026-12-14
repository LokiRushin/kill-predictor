package com.killpredictor;

import net.runelite.client.party.messages.PartyMemberMessage;

/** Sent every few ticks while fighting: my tick count, for the receivers' clock calibration. */
public class KpPartyHello extends PartyMemberMessage
{
	public int v, w, t;
}
