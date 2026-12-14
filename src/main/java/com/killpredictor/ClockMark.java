package com.killpredictor;

/** HealClock mode: one rule's would-mark on one monster. done: the tick its newest hit landed (or was given up on). */
final class ClockMark
{
	Pending last;
	int tick, done = -1;
	int[] hyp;
}
