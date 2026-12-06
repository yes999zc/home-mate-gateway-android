// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.protocol;

import java.util.Collection;
import java.util.Locale;

/**
 * How Core's {@code audio_eq} reaches an Android device.
 *
 * <p>Core is the single source of truth for whether output processing is on. Its
 * {@code curve} vocabulary ({@code echomuse | official | rui | custom | off}) names Linux gateway
 * voicings, which an Android device cannot render sample-for-sample, so the curve is resolved
 * here into one of the device's own presets:
 * <ul>
 *   <li>{@code off} &mdash; passthrough: release the software {@code Equalizer}/{@code BassBoost}
 *       (the device's {@code flat} preset).</li>
 *   <li>a curve that names one of the device's presets &mdash; that preset.</li>
 *   <li>any other curve &mdash; processing is on; the device plays the preset selected on it.
 *       The device does not invent an equivalence between a Linux voicing and one of its own
 *       presets; it reports what it really renders (see {@code active_values.preset}).</li>
 *   <li>no Core curve applied yet ({@code null}) &mdash; the device's selected preset is the
 *       bootstrap default ({@code r1_eq_preset} on the R1).</li>
 * </ul>
 * Core's {@code bands} are not rendered on Android (the platform equalizer has fixed bands).
 */
public final class AudioEqPolicy {

    public static final String CURVE_OFF = "off";
    public static final String PRESET_FLAT = "flat";
    public static final String RENDER_PASSTHROUGH = "passthrough";
    public static final String RENDER_DEVICE_PRESET = "device_preset";

    private AudioEqPolicy() {
    }

    /** {@code true} for the passthrough curve, case-insensitive; {@code false} for absent text. */
    public static boolean isOff(String curve) {
        return curve != null && CURVE_OFF.equals(curve.trim().toLowerCase(Locale.US));
    }

    /** A curve Core may legitimately send: trimmed and non-empty. */
    public static boolean isValidCurve(String curve) {
        return curve != null && !curve.trim().isEmpty();
    }

    /**
     * @param coreCurve        Core's applied curve, or {@code null} before Core applied any
     * @param devicePresetId   the preset selected on the device (bootstrap default / flavour)
     * @param devicePresetIds  the preset ids this device can render (may be {@code null})
     * @return the preset id to apply
     */
    public static String resolvePresetId(String coreCurve, String devicePresetId, Collection<String> devicePresetIds) {
        String device = (devicePresetId != null && !devicePresetId.trim().isEmpty())
                ? devicePresetId.trim()
                : PRESET_FLAT;
        if (coreCurve == null || coreCurve.trim().isEmpty()) {
            return device;
        }
        String curve = coreCurve.trim();
        if (isOff(curve)) {
            return PRESET_FLAT;
        }
        if (devicePresetIds != null) {
            for (String id : devicePresetIds) {
                if (id != null && id.equalsIgnoreCase(curve)) {
                    return id;
                }
            }
        }
        return device;
    }

    /** What the device really renders for a Core curve: {@code passthrough} or {@code device_preset}. */
    public static String rendering(String coreCurve) {
        return isOff(coreCurve) ? RENDER_PASSTHROUGH : RENDER_DEVICE_PRESET;
    }
}
