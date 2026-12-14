package com.killpredictor;

/** The plugin's saved data (learned checks, bonuses, HP behaviour), read and written directly; tests swap in a map. */
interface Store
{
	String get(String key);

	void set(String key, String value);

	/** Kept per game account (RuneLite's profile); tests keep it in the same map. An empty value removes it. */
	default String getProfile(String key) { return get("profile." + key); }

	default void setProfile(String key, String value) { set("profile." + key, value); }
}
