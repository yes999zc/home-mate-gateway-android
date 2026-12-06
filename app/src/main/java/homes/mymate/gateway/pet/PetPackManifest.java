// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.pet;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import homes.mymate.gateway.protocol.MiniJson;

/**
 * Pure-JVM parser & validator for Cross-Platform Pet Pack Spec v1 ({@code manifest.json}).
 * Reuses {@link MiniJson} with zero Android dependencies so Desktop/Core/JVM tests share one contract.
 */
public final class PetPackManifest {

    public static final int SUPPORTED_SPEC_VERSION = 1;
    public static final int DEFAULT_CORE_GLOW_ARGB = 0xFFE5A952;

    public static final class StateSpec {
        public final String name;
        public final String spritePath;
        public final int frames;
        public final double fps;
        public final boolean loop;
        public final String focus;
        public final String audioReactive;
        public final boolean mirrorOnLeftEdge;

        public StateSpec(
                String name,
                String spritePath,
                int frames,
                double fps,
                boolean loop,
                String focus,
                String audioReactive,
                boolean mirrorOnLeftEdge) {
            this.name = name;
            this.spritePath = spritePath;
            this.frames = frames;
            this.fps = fps;
            this.loop = loop;
            this.focus = focus;
            this.audioReactive = audioReactive;
            this.mirrorOnLeftEdge = mirrorOnLeftEdge;
        }

        public boolean isAudioReactiveVoice() {
            return "voice".equalsIgnoreCase(audioReactive);
        }

        public boolean isAudioReactiveBass() {
            return "bass".equalsIgnoreCase(audioReactive);
        }

        public boolean isAudioReactive() {
            return isAudioReactiveVoice() || isAudioReactiveBass();
        }
    }

    public final int specVersion;
    public final String id;
    public final String nameZh;
    public final String nameEn;
    public final int frameWidth;
    public final int frameHeight;
    public final boolean pixelArt;
    public final int coreAnchorX;
    public final int coreAnchorY;
    public final String coreGlowColorHex;
    public final int coreGlowColorArgb;
    public final Map<String, StateSpec> states;
    public final List<String> reservedBStates;

    private PetPackManifest(
            int specVersion,
            String id,
            String nameZh,
            String nameEn,
            int frameWidth,
            int frameHeight,
            boolean pixelArt,
            int coreAnchorX,
            int coreAnchorY,
            String coreGlowColorHex,
            int coreGlowColorArgb,
            Map<String, StateSpec> states,
            List<String> reservedBStates) {
        this.specVersion = specVersion;
        this.id = id;
        this.nameZh = nameZh;
        this.nameEn = nameEn;
        this.frameWidth = frameWidth;
        this.frameHeight = frameHeight;
        this.pixelArt = pixelArt;
        this.coreAnchorX = coreAnchorX;
        this.coreAnchorY = coreAnchorY;
        this.coreGlowColorHex = coreGlowColorHex;
        this.coreGlowColorArgb = coreGlowColorArgb;
        this.states = Collections.unmodifiableMap(states);
        this.reservedBStates = Collections.unmodifiableList(reservedBStates);
    }

    public static PetPackManifest parse(String json) {
        if (json == null || json.trim().isEmpty()) {
            throw new IllegalArgumentException("Pet pack manifest JSON is empty");
        }
        Map<String, Object> root = MiniJson.parseObject(json);

        int specVersion = MiniJson.getInt(root, "spec_version", -1);
        if (specVersion != SUPPORTED_SPEC_VERSION) {
            throw new IllegalArgumentException("Unsupported pet pack spec_version: " + specVersion);
        }

        String id = MiniJson.getString(root, "id", "").trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("Pet pack manifest missing required 'id'");
        }

        String nameZh = MiniJson.getString(root, "name_zh", id).trim();
        String nameEn = MiniJson.getString(root, "name_en", nameZh).trim();

        int frameW = MiniJson.getInt(root, "frame_width", 0);
        int frameH = MiniJson.getInt(root, "frame_height", 0);
        if (frameW <= 0 || frameH <= 0 || frameW > 1024 || frameH > 1024) {
            throw new IllegalArgumentException("Invalid frame dimensions: " + frameW + "x" + frameH);
        }

        boolean pixelArt = MiniJson.getBoolean(root, "pixel_art", true);

        int anchorX = frameW / 2;
        int anchorY = (frameH * 2) / 3;
        List<Object> anchorArr = MiniJson.getArray(root, "core_anchor");
        if (anchorArr != null && anchorArr.size() >= 2) {
            int parsedX = toIntSafe(anchorArr.get(0), anchorX);
            int parsedY = toIntSafe(anchorArr.get(1), anchorY);
            anchorX = clamp(parsedX, 0, frameW);
            anchorY = clamp(parsedY, 0, frameH);
        }

        String glowHex = MiniJson.getString(root, "core_glow_color", "#E5A952").trim();
        int glowArgb = parseHexColorArgb(glowHex, DEFAULT_CORE_GLOW_ARGB);

        Map<String, Object> rawStates = MiniJson.getObject(root, "states");
        if (rawStates == null || rawStates.isEmpty()) {
            throw new IllegalArgumentException("Pet pack manifest missing required 'states' table");
        }
        if (rawStates.size() > 64) {
            throw new IllegalArgumentException("Pet pack manifest exceeds max 64 states: " + rawStates.size());
        }

        Map<String, StateSpec> parsedStates = new LinkedHashMap<String, StateSpec>();
        for (Map.Entry<String, Object> entry : rawStates.entrySet()) {
            String rawKey = entry.getKey();
            if (rawKey == null || rawKey.trim().isEmpty()) {
                continue;
            }
            if (!(entry.getValue() instanceof Map)) {
                throw new IllegalArgumentException("State entry '" + rawKey + "' must be a JSON object");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> stMap = (Map<String, Object>) entry.getValue();
            String stateKey = rawKey.trim().toLowerCase(Locale.US);
            String sprite = MiniJson.getString(stMap, "sprite", "").trim();
            validateRelativeAssetPath(sprite, stateKey);

            int frames = MiniJson.getInt(stMap, "frames", 0);
            if (frames < 1 || frames > 256 || (long) frameW * (long) frames > 16384L) {
                throw new IllegalArgumentException("Invalid frame count or strip width for state '" + stateKey + "': " + frames);
            }
            double fps = MiniJson.getDouble(stMap, "fps", 0.0);
            if (fps <= 0.0 || fps > 120.0 || Double.isNaN(fps) || Double.isInfinite(fps)) {
                throw new IllegalArgumentException("Invalid fps for state '" + stateKey + "': " + fps);
            }
            boolean loop = MiniJson.getBoolean(stMap, "loop", true);
            String focus = normalizeToken(MiniJson.getString(stMap, "focus", "none"), "none");
            String audioReactive = normalizeToken(MiniJson.getString(stMap, "audio_reactive", "none"), "none");
            boolean mirrorOnLeft = MiniJson.getBoolean(stMap, "mirror_on_left_edge", false);

            parsedStates.put(stateKey, new StateSpec(
                    stateKey, sprite, frames, fps, loop, focus, audioReactive, mirrorOnLeft));
        }

        if (!parsedStates.containsKey(PetVisualState.IDLE.key)) {
            throw new IllegalArgumentException("Pet pack manifest must define an 'idle' state");
        }

        List<String> reservedB = new ArrayList<String>();
        List<Object> rawReserved = MiniJson.getArray(root, "reserved_b_states");
        if (rawReserved != null) {
            for (Object o : rawReserved) {
                if (o != null) {
                    String s = String.valueOf(o).trim().toLowerCase(Locale.US);
                    if (!s.isEmpty() && !reservedB.contains(s)) {
                        reservedB.add(s);
                    }
                }
            }
        }

        return new PetPackManifest(
                specVersion, id, nameZh, nameEn,
                frameW, frameH, pixelArt,
                anchorX, anchorY, glowHex, glowArgb,
                parsedStates, reservedB);
    }

    public StateSpec resolveState(PetVisualState state) {
        if (state == null) {
            return states.get(PetVisualState.IDLE.key);
        }
        StateSpec exact = states.get(state.key);
        if (exact != null) {
            return exact;
        }
        return resolveStateName(state.key);
    }

    /**
     * Resolves a state name (including Phase-B reserved states) to a concrete {@link StateSpec},
     * gracefully falling back to {@code speaking} (for {@code remind}) or {@code idle}.
     */
    public StateSpec resolveStateName(String rawName) {
        if (rawName != null) {
            String key = rawName.trim().toLowerCase(Locale.US);
            StateSpec exact = states.get(key);
            if (exact != null) {
                return exact;
            }
            if ("remind".equals(key)) {
                StateSpec speaking = states.get(PetVisualState.SPEAKING.key);
                if (speaking != null) {
                    return speaking;
                }
            }
            if ("hearing".equals(key)) {
                StateSpec listening = states.get(PetVisualState.LISTENING.key);
                if (listening != null) {
                    return listening;
                }
            }
        }
        return states.get(PetVisualState.IDLE.key);
    }

    public String getDisplayName(String lang) {
        return "en".equalsIgnoreCase(lang) ? nameEn : nameZh;
    }

    /**
     * Validates a Pet skin identifier against {@code ^[a-zA-Z0-9._-]+$} (also rejecting {@code .} and
     * {@code ..} traversal tokens), falling back to {@code fallback} when invalid (M-6).
     */
    public static String sanitizeSkinId(String raw, String fallback) {
        String def = (fallback != null && !fallback.trim().isEmpty()) ? fallback.trim() : "default";
        if (raw == null) {
            return def;
        }
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 64 || ".".equals(s) || s.contains("..")) {
            return def;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-';
            if (!ok) {
                return def;
            }
        }
        return s;
    }

    private static void validateRelativeAssetPath(String path, String stateKey) {
        if (path == null || path.isEmpty() || path.length() > 128) {
            throw new IllegalArgumentException("State '" + stateKey + "' invalid 'sprite' path length");
        }
        if (path.startsWith("/") || path.contains("\\") || path.contains("..") || path.contains(":")) {
            throw new IllegalArgumentException("Unsafe sprite path for state '" + stateKey + "': " + path);
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException("Control character in sprite path for state '" + stateKey + "'");
            }
        }
    }

    private static String normalizeToken(String raw, String fallback) {
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        return raw.trim().toLowerCase(Locale.US);
    }

    private static int toIntSafe(Object value, int fallback) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value instanceof String) {
            try {
                return Integer.parseInt(((String) value).trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    /** Pure-JVM #RRGGBB / #AARRGGBB hex parser (no android.graphics.Color dependency). */
    public static int parseHexColorArgb(String hex, int fallback) {
        if (hex == null) {
            return fallback;
        }
        String clean = hex.trim();
        if (clean.startsWith("#")) {
            clean = clean.substring(1);
        }
        try {
            if (clean.length() == 6) {
                int rgb = Integer.parseInt(clean, 16);
                return 0xFF000000 | (rgb & 0x00FFFFFF);
            }
            if (clean.length() == 8) {
                return (int) Long.parseLong(clean, 16);
            }
        } catch (NumberFormatException ignored) {
        }
        return fallback;
    }
}
