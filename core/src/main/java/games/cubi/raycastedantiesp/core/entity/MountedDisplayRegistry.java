/*
 * SPDX-License-Identifier: AGPL-3.0-only
 * Copyright © 2026 ZentrixMC.
 * This file is part of RaycastedAntiESP-zentrix, a modified version of RaycastedAntiESP by Cubicake.
 * It is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General Public License v3.0 only, which can be accessed at https://www.gnu.org/licenses/agpl-3.0.html.
 * See README.md for warranty disclaimer and further information.
 */

package games.cubi.raycastedantiesp.core.entity;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Text displays that ride a player, such as name tags. They are part of how the player looks, so even when their type is
 * excluded they are shown and hidden with their vehicle. Every other excluded display is untouched.
 */
public final class MountedDisplayRegistry {
    /** How long a display that spawned next to a player is held back while it may still be mounted. */
    public static final int PENDING_TICKS = 2;

    private static final Set<Integer> PENDING = ConcurrentHashMap.newKeySet();
    private static final Set<Integer> MOUNTED = ConcurrentHashMap.newKeySet();

    private MountedDisplayRegistry() {
    }

    public static void addPending(int entityID) {
        PENDING.add(entityID);
    }

    public static void addMounted(int entityID) {
        MOUNTED.add(entityID);
        PENDING.remove(entityID);
    }

    public static void markEntityDespawned(int entityID) {
        MOUNTED.remove(entityID);
        PENDING.remove(entityID);
    }

    public static boolean isMounted(int entityID) {
        return MOUNTED.contains(entityID);
    }

    /** Mounted on a player at least once, or possibly about to be. */
    public static boolean isManaged(int entityID) {
        return MOUNTED.contains(entityID) || PENDING.contains(entityID);
    }

    public static boolean containsMounted(int[] entityIDs) {
        if (entityIDs == null) {
            return false;
        }
        for (int entityID : entityIDs) {
            if (isMounted(entityID)) {
                return true;
            }
        }
        return false;
    }
}
