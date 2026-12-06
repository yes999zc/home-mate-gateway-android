// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.protocol;

/**
 * Pure-Java validation and security gate for local ADB / headless speaker provisioning
 * (Phase 2 zero-scrcpy setup) and local R1 hardware control commands.
 *
 * Security boundary:
 * - {@code Settings.Global} ({@code hm_provision_nonce}) can ONLY be written by processes holding
 *   {@code WRITE_SECURE_SETTINGS} ({@code shell}/ADB UID 2000 or {@code system}/root). Untrusted
 *   third-party apps can never set or spoof it.
 * - Callers must supply a fresh cryptographic nonce (16..128 safe ASCII chars) matching the
 *   privileged global setting via constant-time comparison.
 */
public final class LocalProvisioningPolicy {

    public static final String ACTION_LOCAL_PROVISION = "homes.mymate.gateway.ACTION_LOCAL_PROVISION";
    public static final String ACTION_R1_CONTROL = "homes.mymate.gateway.ACTION_R1_CONTROL";
    public static final String GLOBAL_SETTING_NONCE = "hm_provision_nonce";
    /**
     * Settings.Global key holding the PROVISIONED semantic device id (issue {@code #40}, stable
     * id). Written only by the provisioning host ({@code tools/provision_r1.py --device-id} via
     * {@code adb shell settings put global}); read by the gateway for its Hello {@code stable_id}.
     * The system settings store survives {@code pm install -r} upgrades AND uninstall/reinstall
     * cycles — SharedPreferences (2.5.1) die with the app data, which is exactly why the id
     * changed to a fresh random suffix on every reinstall and left orphan rows on other cores.
     */
    public static final String GLOBAL_SETTING_DEVICE_ID = "hm_provision_device_id";

    public static final int MIN_NONCE_LEN = 16;
    public static final int MAX_NONCE_LEN = 128;

    /**
     * Allowed {@code gateway_vad_mode} values (issue {@code #40} A1 switch; shipped default is
     * {@code triggered}). Exposed to the provisioning host via
     * {@code tools/provision_r1.py --gateway-vad-mode}; the gateway itself never accepts others.
     */
    public static boolean isValidGatewayVadMode(String value) {
        return "triggered".equals(value) || "reduced".equals(value) || "continuous".equals(value);
    }

    public static final class ProvisionRequest {
        public final boolean valid;
        public final String errorReason;
        public final String coreHost;
        public final int gatewayPort;
        public final int webPort;
        public final String bearerToken;
        public final String roomName;
        public final String deviceId;
        public final String language;
        public final String profileId;
        public final Boolean r1AmbientLight;
        public final Boolean r1AudioReactive;
        public final Boolean r1StockSoundEffect;
        public final Boolean r1ExternalStandby;
        public final String r1EqPreset;
        /** {@code null} = the {@code gateway_vad} extra was omitted (keep the current switch). */
        public final Boolean gatewayVadEnabled;
        /** Empty = the {@code gateway_vad_mode} extra was omitted or unknown (keep current mode). */
        public final String gatewayVadMode;

        public ProvisionRequest(
                boolean valid,
                String errorReason,
                String coreHost,
                int gatewayPort,
                int webPort,
                String bearerToken,
                String roomName,
                String deviceId,
                String language,
                String profileId,
                Boolean r1AmbientLight,
                Boolean r1AudioReactive,
                Boolean r1StockSoundEffect,
                Boolean r1ExternalStandby,
                String r1EqPreset,
                Boolean gatewayVadEnabled,
                String gatewayVadMode) {
            this.valid = valid;
            this.errorReason = errorReason;
            this.coreHost = coreHost;
            this.gatewayPort = gatewayPort;
            this.webPort = webPort;
            this.bearerToken = bearerToken;
            this.roomName = roomName;
            this.deviceId = deviceId;
            this.language = language;
            this.profileId = profileId;
            this.r1AmbientLight = r1AmbientLight;
            this.r1AudioReactive = r1AudioReactive;
            this.r1StockSoundEffect = r1StockSoundEffect;
            this.r1ExternalStandby = r1ExternalStandby;
            this.r1EqPreset = r1EqPreset;
            this.gatewayVadEnabled = gatewayVadEnabled;
            this.gatewayVadMode = gatewayVadMode;
        }
    }

    private LocalProvisioningPolicy() {
    }

    public static boolean isValidNonceFormat(String nonce) {
        if (nonce == null) {
            return false;
        }
        int len = nonce.length();
        if (len < MIN_NONCE_LEN || len > MAX_NONCE_LEN) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            char c = nonce.charAt(i);
            boolean ok = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || c == '-' || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /**
     * Constant-time verification of the intent nonce against the ADB-written
     * {@code Settings.Global} nonce. Rejects null, empty, malformed, or mismatched values.
     */
    public static boolean verifyPrivilegedNonce(String intentNonce, String globalSettingNonce) {
        if (!isValidNonceFormat(intentNonce) || !isValidNonceFormat(globalSettingNonce)) {
            return false;
        }
        if (intentNonce.length() != globalSettingNonce.length()) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < intentNonce.length(); i++) {
            diff |= (intentNonce.charAt(i) ^ globalSettingNonce.charAt(i));
        }
        return diff == 0;
    }

    public static String sanitizeSafeText(String raw, int maxLen) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < maxLen; i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '|' || c == '\r' || c == '\n') {
                continue;
            }
            sb.append(c);
        }
        return sb.toString().trim();
    }

    public static String sanitizeDeviceId(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < 64; i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || c == '-' || c == '_';
            if (ok) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * {@code true} when {@code value} is a valid PROVISIONED semantic device id: 1-64 chars of
     * {@code [a-z0-9-_]} — stricter than {@link #sanitizeDeviceId} (no uppercase), matching the
     * shape Core uses for stable ids and what {@code provision_r1.py --device-id} validates.
     * Pure static so the app, the provisioning tool and the JVM tests agree on one definition.
     */
    public static boolean isValidProvisionedDeviceId(String value) {
        if (value == null) {
            return false;
        }
        String v = value.trim();
        if (v.isEmpty() || v.length() > 64) {
            return false;
        }
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /**
     * Resolves the Hello {@code stable_id}: the PROVISIONED semantic id (Settings.Global
     * {@code hm_provision_device_id}) wins over everything because it survives reinstall; the
     * prefs value (2.5.1 behaviour, the derived {@code android-<model>-<rand>} id) is the
     * fallback when the device was never provisioned.
     *
     * @param provisionedGlobal raw Settings.Global value ({@code null} = not set)
     * @param prefsValue        the stored derived id
     */
    public static String resolveDeviceId(String provisionedGlobal, String prefsValue) {
        if (isValidProvisionedDeviceId(provisionedGlobal)) {
            return provisionedGlobal.trim();
        }
        if (prefsValue != null && !prefsValue.trim().isEmpty()) {
            return prefsValue.trim();
        }
        return "android-panel-1";
    }

    public static ProvisionRequest validateRequest(
            String intentNonce,
            String globalSettingNonce,
            String rawHost,
            int rawGatewayPort,
            int rawWebPort,
            String rawToken,
            String rawRoom,
            String rawDeviceId,
            String rawLang,
            String rawProfile,
            Boolean r1AmbientLight,
            Boolean r1AudioReactive,
            Boolean r1StockSoundEffect,
            Boolean r1ExternalStandby,
            String rawEqPreset,
            Boolean rawGatewayVad,
            String rawGatewayVadMode) {
        if (!verifyPrivilegedNonce(intentNonce, globalSettingNonce)) {
            return new ProvisionRequest(false, "invalid_or_missing_nonce",
                    "", 8932, 8930, "", "", "", "", "", null, null, null, null, "", null, "");
        }
        String host = DeviceRoutingPolicy.normalizeAndValidateHost(rawHost);
        if (host.isEmpty()) {
            return new ProvisionRequest(false, "invalid_core_host",
                    "", 8932, 8930, "", "", "", "", "", null, null, null, null, "", null, "");
        }
        int gwPort = DeviceRoutingPolicy.validatePort(rawGatewayPort, 8932);
        int webPort = DeviceRoutingPolicy.validatePort(rawWebPort, 8930);
        // Preserve null when bearer_token extra was omitted so re-provisioning an existing host
        // without --token retains its previously saved Bearer token instead of wiping it.
        String token = (rawToken != null) ? CoreApiClient.sanitizeBearerToken(rawToken) : null;
        String room = sanitizeSafeText(rawRoom, 48);
        String devId = sanitizeDeviceId(rawDeviceId);
        String lang = sanitizeSafeText(rawLang, 8);
        String profile = sanitizeSafeText(rawProfile, 32);
        String eqPreset = sanitizeSafeText(rawEqPreset, 32);
        // gateway_vad switch: null = extra omitted (keep the current switch); the mode is kept
        // unless it is one of the three exact ids — an unknown extra never silently applies a
        // default, it is simply not applied (the provisioning CLI rejects it earlier anyway).
        String vadMode = isValidGatewayVadMode(
                rawGatewayVadMode != null ? rawGatewayVadMode.trim() : null)
                ? rawGatewayVadMode.trim() : "";

        return new ProvisionRequest(
                true,
                "ok",
                host,
                gwPort,
                webPort,
                token,
                room,
                devId,
                lang,
                profile,
                r1AmbientLight,
                r1AudioReactive,
                r1StockSoundEffect,
                r1ExternalStandby,
                eqPreset,
                rawGatewayVad,
                vadMode);
    }
}
