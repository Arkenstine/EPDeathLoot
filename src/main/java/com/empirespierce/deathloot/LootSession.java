package com.empirespierce.deathloot;

import java.util.UUID;

/** One kill: the killer may take one item from the victim's escrowed inventory. */
final class LootSession {

    final String id;
    final UUID killer;
    final UUID victim;
    final String victimName;
    int secondsLeft;
    boolean resolved;

    LootSession(String id, UUID killer, UUID victim, String victimName, int secondsLeft) {
        this.id = id;
        this.killer = killer;
        this.victim = victim;
        this.victimName = victimName;
        this.secondsLeft = secondsLeft;
    }
}
