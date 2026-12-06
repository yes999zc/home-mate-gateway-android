// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.pet;

/**
 * Pure-JVM persistence & eligibility store for Xiao Rui preferences.
 * Backed by {@link GatewayConfig}'s {@code SharedPreferences} on Android and by an in-memory
 * adapter in pure JVM unit tests so serialization, defaults, and clamping are tested directly.
 */
public final class PetConfigStore {

    public static final String KEY_VOICE_VISUAL_MODE = "pet_voice_visual_mode";
    public static final String KEY_FLOATING_PET_ENABLED = "pet_floating_enabled";
    public static final String KEY_FLOATING_PET_TAP_ACTION = "pet_floating_tap_action";
    public static final String KEY_FLOATING_PET_BUBBLE_ENABLED = "pet_floating_bubble_enabled";
    public static final String KEY_FLOATING_PET_EDGE_SIDE = "pet_floating_edge_side";
    public static final String KEY_FLOATING_PET_EDGE_Y_FRACTION = "pet_floating_edge_y_fraction";

    public static final String VISUAL_MODE_ORB = "orb";
    public static final String VISUAL_MODE_PET = "pet";

    public static final String TAP_ACTION_HALF_DUPLEX = "half_duplex";
    public static final String TAP_ACTION_FULL_DUPLEX = "full_duplex";

    public static final String EDGE_LEFT = "left";
    public static final String EDGE_RIGHT = "right";
    public static final float DEFAULT_EDGE_Y_FRACTION = 0.38f;

    public interface KeyValueBackend {
        String getString(String key, String defValue);
        void putString(String key, String value);
        boolean getBoolean(String key, boolean defValue);
        void putBoolean(String key, boolean value);
        float getFloat(String key, float defValue);
        void putFloat(String key, float value);
    }

    private final KeyValueBackend backend;

    public PetConfigStore(KeyValueBackend backend) {
        if (backend == null) {
            throw new IllegalArgumentException("KeyValueBackend cannot be null");
        }
        this.backend = backend;
    }

    public String getVoiceVisualMode() {
        return normalizeVisualMode(backend.getString(KEY_VOICE_VISUAL_MODE, VISUAL_MODE_ORB));
    }

    public void setVoiceVisualMode(String mode) {
        backend.putString(KEY_VOICE_VISUAL_MODE, normalizeVisualMode(mode));
    }

    public boolean isFloatingPetEnabled() {
        return backend.getBoolean(KEY_FLOATING_PET_ENABLED, false);
    }

    public void setFloatingPetEnabled(boolean enabled) {
        backend.putBoolean(KEY_FLOATING_PET_ENABLED, enabled);
    }

    public String getFloatingPetTapAction() {
        return normalizeTapAction(backend.getString(KEY_FLOATING_PET_TAP_ACTION, TAP_ACTION_HALF_DUPLEX));
    }

    public void setFloatingPetTapAction(String tapAction) {
        backend.putString(KEY_FLOATING_PET_TAP_ACTION, normalizeTapAction(tapAction));
    }

    public boolean isFloatingPetBubbleEnabled() {
        return backend.getBoolean(KEY_FLOATING_PET_BUBBLE_ENABLED, true);
    }

    public void setFloatingPetBubbleEnabled(boolean enabled) {
        backend.putBoolean(KEY_FLOATING_PET_BUBBLE_ENABLED, enabled);
    }

    public String getFloatingPetEdgeSide() {
        return normalizeEdgeSide(backend.getString(KEY_FLOATING_PET_EDGE_SIDE, EDGE_RIGHT));
    }

    public void setFloatingPetEdgeSide(String side) {
        backend.putString(KEY_FLOATING_PET_EDGE_SIDE, normalizeEdgeSide(side));
    }

    public float getFloatingPetEdgeYFraction() {
        return PetGesturePolicy.clampEdgeYFraction(
                backend.getFloat(KEY_FLOATING_PET_EDGE_Y_FRACTION, DEFAULT_EDGE_Y_FRACTION));
    }

    public void setFloatingPetEdgeYFraction(float fraction) {
        backend.putFloat(KEY_FLOATING_PET_EDGE_Y_FRACTION, PetGesturePolicy.clampEdgeYFraction(fraction));
    }

    public static String normalizeVisualMode(String raw) {
        if (raw != null && VISUAL_MODE_PET.equalsIgnoreCase(raw.trim())) {
            return VISUAL_MODE_PET;
        }
        return VISUAL_MODE_ORB;
    }

    public static String normalizeTapAction(String raw) {
        if (raw != null && TAP_ACTION_FULL_DUPLEX.equalsIgnoreCase(raw.trim())) {
            return TAP_ACTION_FULL_DUPLEX;
        }
        return TAP_ACTION_HALF_DUPLEX;
    }

    public static String normalizeEdgeSide(String raw) {
        if (raw != null && EDGE_LEFT.equalsIgnoreCase(raw.trim())) {
            return EDGE_LEFT;
        }
        return EDGE_RIGHT;
    }

    /**
     * Device-profile & APK-packaging eligibility gate for Floating Xiao Rui:
     * - Hidden on {@code slim} APKs ({@code !petAssetsAvailable})
     * - Hidden on {@code headless_speaker} (e.g. Phicomm R1)
     * - Hidden on Kiosk-mode 86 wall panels (or whenever Kiosk Home Mode is active)
     */
    public static boolean shouldAllowFloatingPet(
            String formFactorId,
            boolean kioskHomeEnabled,
            boolean petAssetsAvailable) {
        if (!petAssetsAvailable) {
            return false;
        }
        if (kioskHomeEnabled) {
            return false;
        }
        if (formFactorId != null && "headless_speaker".equalsIgnoreCase(formFactorId.trim())) {
            return false;
        }
        return true;
    }
}
