// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.pet;

import java.util.Locale;

/**
 * Canonical visual states for Xiao Rui (Pet Pack Spec v1).
 * Pure JVM enum with zero Android SDK dependencies.
 */
public enum PetVisualState {
    IDLE("idle"),
    LISTENING("listening"),
    THINKING("thinking"),
    SPEAKING("speaking"),
    MUSIC("music"),
    SLEEP("sleep"),
    DRAG("drag"),
    PEEK("peek");

    public final String key;

    PetVisualState(String key) {
        this.key = key;
    }

    public boolean isVoiceActive() {
        return this == LISTENING || this == THINKING || this == SPEAKING;
    }

    public static PetVisualState fromKey(String key) {
        if (key == null) {
            return IDLE;
        }
        String clean = key.trim().toLowerCase(Locale.US);
        if ("hearing".equals(clean)) {
            return LISTENING;
        }
        if ("remind".equals(clean)) {
            return SPEAKING;
        }
        for (PetVisualState s : values()) {
            if (s.key.equals(clean)) {
                return s;
            }
        }
        return IDLE;
    }
}
