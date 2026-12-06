// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure device isolation & utterance/control routing policy shared by {@code GatewayService},
 * {@code MainActivity}, and JVM regression tests (MG-P0-01 & MG-P0-02).
 *
 * <p>Invariants:
 * <ul>
 *   <li>A Voice Gateway profile ({@code manageOnly == false}) MUST NEVER fall back to a
 *       sibling speaker device (e.g. {@code dot2-d}) on transient {@code :8932} disconnect —
 *       for polling, mode PUTs, stop/retreat, volume read/write, or MediaSession controls.</li>
 *   <li>A Voice Gateway profile MUST NEVER silently fall back to unbound HTTP
 *       {@code POST /api/v0/chat} while disconnected.</li>
 *   <li>Sibling fallback ({@code snap.devices[0]} / {@code allowSiblingMediaFallback}) and
 *       Manage-Only HTTP chat/remote stop/remote volume are enabled ONLY when the active
 *       profile is explicitly configured as Manage-Only ({@code manageOnly == true}).</li>
 *   <li>Switching active Core from an offline, loading, or auth-gated room summary card
 *       returns {@code null} for {@code manageOnly} so saved Voice Gateway profiles are
 *       never silently overwritten to {@code manageOnly = true}.</li>
 * </ul>
 */
public final class DeviceRoutingPolicy {

    public enum UtteranceRoute {
        NORTHBOUND_SESSION,
        MANAGE_ONLY_MEDIA_CONTROL,
        MANAGE_ONLY_HTTP_CHAT,
        REJECT_VOICE_DISCONNECTED
    }

    public enum StopRoute {
        LOCAL_RETREAT_NORTHBOUND,
        MANAGE_ONLY_REMOTE_STOP,
        LOCAL_ONLY_DISCONNECTED
    }

    private DeviceRoutingPolicy() {
    }

    /**
     * Sibling media/conversation fallback is permitted ONLY in explicit Manage-Only mode.
     * Transient {@code :8932} disconnects on a Voice Gateway profile MUST return {@code false}.
     */
    public static boolean allowSiblingMediaFallback(boolean manageOnly) {
        return manageOnly;
    }

    /**
     * Resolves the target device ID for HTTP polling, mode PUTs, and remote media actions.
     * In Voice Gateway mode ({@code !manageOnly}), ALWAYS returns {@code ownDeviceId}, even
     * when {@code :8932} is transiently disconnected.
     */
    public static String resolveEffectiveDeviceId(
            String ownDeviceId,
            boolean manageOnly,
            CoreApiClient.CoreSnapshot snapshot) {
        if (manageOnly) {
            String remote = resolvePrimaryRemoteDeviceId(true, snapshot);
            if (!remote.isEmpty()) {
                return remote;
            }
        }
        return ownDeviceId;
    }

    /**
     * Resolves the primary speaker device ID on the active Core for Manage-Only remote actions
     * (stop, volume). Returns {@code ""} whenever {@code manageOnly == false} so Voice Gateway
     * profiles can NEVER target a sibling speaker.
     */
    public static String resolvePrimaryRemoteDeviceId(
            boolean manageOnly,
            CoreApiClient.CoreSnapshot snapshot) {
        if (!manageOnly || snapshot == null || snapshot.devices == null || snapshot.devices.isEmpty()) {
            return "";
        }
        for (CoreApiClient.DeviceInfo d : snapshot.devices) {
            if (d != null && d.connected && d.id != null && !d.id.isEmpty()) {
                return d.id;
            }
        }
        CoreApiClient.DeviceInfo first = snapshot.devices.get(0);
        return (first != null && first.id != null) ? first.id : "";
    }

    /**
     * Determines how an outbound user text utterance or MediaSession command must be routed.
     */
    public static UtteranceRoute resolveUtteranceRoute(
            boolean manageOnly,
            boolean northboundConnected,
            boolean isDirectMediaAction) {
        if (!manageOnly) {
            return northboundConnected
                    ? UtteranceRoute.NORTHBOUND_SESSION
                    : UtteranceRoute.REJECT_VOICE_DISCONNECTED;
        }
        return isDirectMediaAction
                ? UtteranceRoute.MANAGE_ONLY_MEDIA_CONTROL
                : UtteranceRoute.MANAGE_ONLY_HTTP_CHAT;
    }

    /**
     * Determines how the UI Stop button / Orb long-press must act on the active Core.
     */
    public static StopRoute resolveActiveCoreStopRoute(boolean manageOnly, boolean northboundConnected) {
        if (manageOnly) {
            return StopRoute.MANAGE_ONLY_REMOTE_STOP;
        }
        return northboundConnected
                ? StopRoute.LOCAL_RETREAT_NORTHBOUND
                : StopRoute.LOCAL_ONLY_DISCONNECTED;
    }

    /**
     * Whether the active-Core volume slider reads/writes a remote speaker device via HTTP
     * instead of local Android hardware volume. Strictly {@code true} ONLY in Manage-Only mode.
     */
    public static boolean shouldUseRemoteVolumeControl(boolean manageOnly) {
        return manageOnly;
    }

    /**
     * Returns {@code true} when {@code host} points to local loopback (standalone on-device Core).
     * Auto-failover must NEVER defect away from loopback onto a saved remote LAN/NAS Core during
     * brief local Core restarts or APK upgrades.
     */
    public static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        String h = host.trim().toLowerCase(java.util.Locale.US);
        return "127.0.0.1".equals(h) || "localhost".equals(h) || "::1".equals(h) || "[::1]".equals(h);
    }

    /**
     * Resolves the remote speaker's reported volume for UI display in Manage-Only mode.
     * Always returns {@code null} for Voice Gateway profiles ({@code !manageOnly}) so the UI
     * never displays a sibling speaker's volume on transient {@code :8932} disconnect.
     */
    public static Double resolveRemoteDisplayVolume(
            boolean manageOnly,
            CoreApiClient.CoreSnapshot snapshot) {
        if (!manageOnly || snapshot == null || snapshot.devices == null) {
            return null;
        }
        for (CoreApiClient.DeviceInfo d : snapshot.devices) {
            if (d != null && d.connected && d.volume != null) {
                return d.volume;
            }
        }
        for (CoreApiClient.DeviceInfo d : snapshot.devices) {
            if (d != null && d.volume != null) {
                return d.volume;
            }
        }
        return null;
    }

    public static final float DOT2_DEFAULT_KWS_THRESHOLD = 0.32f;
    public static final float DOT2_DEFAULT_KWS_SCORE = 2.50f;
    public static final float MOBILE_CALIBRATED_KWS_THRESHOLD = 0.22f;
    public static final float MOBILE_CALIBRATED_KWS_SCORE = 3.00f;

    /**
     * Returns {@code true} when a KWS sensitivity pair matches Core's generic Dot2 7-mic default
     * ({@code threshold ~0.32, score ~2.50}), which degrades mid-playback wake/barge-in recall
     * on single/dual-mic Android phones.
     */
    public static boolean isDot2DefaultKwsSensitivity(double threshold, double score) {
        return Math.abs(threshold - DOT2_DEFAULT_KWS_THRESHOLD) < 0.015
                && Math.abs(score - DOT2_DEFAULT_KWS_SCORE) < 0.05;
    }

    /**
     * One-time v2.3.9 migration helper: restores KWS sensitivity clobbered to Dot2's generic
     * {@code 0.32 / 2.50} back to mobile-calibrated {@code 0.22 / 3.00}, while preserving any
     * deliberate custom user or per-device tuning.
     */
    public static float[] migrateClobberedDot2KwsSensitivity(float threshold, float score) {
        if (isDot2DefaultKwsSensitivity(threshold, score)) {
            return new float[]{MOBILE_CALIBRATED_KWS_THRESHOLD, MOBILE_CALIBRATED_KWS_SCORE};
        }
        return new float[]{threshold, score};
    }

    /**
     * Returns whether raw PCM uplink should stay open during active playback for mid-playback
     * barge-in. Strictly {@code true} ONLY in {@code full} duplex: in {@code half} duplex,
     * {@code hm-core} defaults {@code barge_in=true} while suppressing direct near-end barge-in
     * (relying on local KWS keywords), so half-duplex uplink MUST remain gated during playback.
     */
    public static boolean shouldAllowBargeInUplink(String duplexMode, boolean anyPlayback) {
        return anyPlayback && "full".equalsIgnoreCase(duplexMode);
    }

    /**
     * Returns whether {@code AcousticGuard} near-end energy barge-in detection should fire.
     * Enabled strictly in {@code full} duplex during active playback when Core's {@code barge_in}
     * flag is enabled; half-duplex interrupts via local KWS keywords instead.
     */
    public static boolean shouldAllowAcousticBargeIn(
            String duplexMode, boolean coreBargeInEnabled, boolean anyPlayback) {
        return anyPlayback && "full".equalsIgnoreCase(duplexMode) && coreBargeInEnabled;
    }

    /**
     * Resolves the pinned {@code core_id} for a saved server profile after live token verification:
     * adopts a non-empty {@code verifiedCoreId} returned by an authenticated HTTP 200 response,
     * or preserves {@code existingCoreId} otherwise.
     */
    public static String resolvePinnedCoreId(String existingCoreId, String verifiedCoreId) {
        if (verifiedCoreId != null && !verifiedCoreId.trim().isEmpty()) {
            return verifiedCoreId.trim();
        }
        return existingCoreId != null ? existingCoreId.trim() : "";
    }

    /**
     * Resolves the {@code manageOnly} override when tapping "Set Active" on a Whole-Home
     * room summary card. Returns {@code null} (preserving the saved profile's existing
     * {@code manageOnly} setting, or defaulting to {@code false} for new profiles) whenever
     * the card is offline, still loading, or auth-gated ({@code !online || authRequired}).
     */
    public enum WebNavigationAction {
        ALLOW_IN_WEBVIEW,
        OPEN_EXTERNAL_BROWSER,
        BLOCK
    }

    public enum WebConsolePreloadDecision {
        ALLOW_LOAD,
        REQUIRE_CORE_ID_PROBE,
        BLOCK_AND_PURGE_ORIGIN,
        BLOCK_INVALID_URL
    }

    /**
     * Pure pre-load identity gate for the embedded WebView console (H-1).
     *
     * <p>Prevents a rogue host occupying a colliding LAN IP/port from reading a previously
     * persisted {@code localStorage['hm.api.token']} during HTML parsing before
     * {@code onPageFinished}:
     * <ul>
     *   <li>Invalid or non-http(s) {@code targetUrl} -> {@link WebConsolePreloadDecision#BLOCK_INVALID_URL}</li>
     *   <li>Pinned {@code expectedCoreId} with {@code coreIdProbeVerified == null} (not yet probed)
     *       -> {@link WebConsolePreloadDecision#REQUIRE_CORE_ID_PROBE} (MUST NOT call {@code loadUrl} yet)</li>
     *   <li>Pinned {@code expectedCoreId} with {@code coreIdProbeVerified == Boolean.FALSE}
     *       -> {@link WebConsolePreloadDecision#BLOCK_AND_PURGE_ORIGIN} (MUST purge origin WebStorage
     *       before any navigation, load {@code about:blank}, and refuse {@code loadUrl(targetUrl)})</li>
     *   <li>Pinned {@code expectedCoreId} with {@code coreIdProbeVerified == Boolean.TRUE}, or
     *       unpinned ({@code expectedCoreId} empty) -> {@link WebConsolePreloadDecision#ALLOW_LOAD}</li>
     * </ul>
     */
    public static WebConsolePreloadDecision decideWebConsolePreload(
            String targetUrl,
            String expectedCoreId,
            Boolean coreIdProbeVerified) {
        if (normalizedOrigin(targetUrl).isEmpty()) {
            return WebConsolePreloadDecision.BLOCK_INVALID_URL;
        }
        String expId = expectedCoreId != null ? expectedCoreId.trim() : "";
        if (expId.isEmpty()) {
            return WebConsolePreloadDecision.ALLOW_LOAD;
        }
        if (coreIdProbeVerified == null) {
            return WebConsolePreloadDecision.REQUIRE_CORE_ID_PROBE;
        }
        return coreIdProbeVerified.booleanValue()
                ? WebConsolePreloadDecision.ALLOW_LOAD
                : WebConsolePreloadDecision.BLOCK_AND_PURGE_ORIGIN;
    }

    /**
     * Guards asynchronous WebView pre-load verification callbacks against stale generations or
     * mid-flight active profile/URL/host/port/core_id changes (H-1).
     */
    public static boolean shouldApplyConsolePreloadResult(
            long requestGen,
            long currentGen,
            String expectedUrl,
            String currentUrl,
            String expectedHost,
            String currentHost,
            int expectedWebPort,
            int currentWebPort,
            String expectedCoreId,
            String currentCoreId) {
        if (requestGen != currentGen || requestGen <= 0L) {
            return false;
        }
        String expUrl = expectedUrl != null ? expectedUrl.trim() : "";
        String curUrl = currentUrl != null ? currentUrl.trim() : "";
        String expHost = expectedHost != null ? expectedHost.trim() : "";
        String curHost = currentHost != null ? currentHost.trim() : "";
        String expCore = expectedCoreId != null ? expectedCoreId.trim() : "";
        String curCore = currentCoreId != null ? currentCoreId.trim() : "";
        return !expUrl.isEmpty()
                && expUrl.equals(curUrl)
                && !expHost.isEmpty()
                && expHost.equalsIgnoreCase(curHost)
                && expectedWebPort == currentWebPort
                && expectedWebPort >= 1 && expectedWebPort <= 65535
                && !expCore.isEmpty()
                && expCore.equalsIgnoreCase(curCore);
    }

    /**
     * Returns all origin string variants that should be passed to Android
     * {@code WebStorage.getInstance().deleteOrigin(...)} for {@code rawUrl}, including the
     * RFC 6454 default-port-omitted origin when the URL uses {@code http://...:80} or
     * {@code https://...:443}. Returns an empty list for invalid or non-http(s) URLs.
     */
    public static List<String> webStorageOriginsToDelete(String rawUrl) {
        String norm = normalizedOrigin(rawUrl);
        if (norm.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> origins = new ArrayList<String>(2);
        origins.add(norm);
        if (norm.startsWith("http://") && norm.endsWith(":80")) {
            origins.add(norm.substring(0, norm.length() - 3));
        } else if (norm.startsWith("https://") && norm.endsWith(":443")) {
            origins.add(norm.substring(0, norm.length() - 4));
        }
        return Collections.unmodifiableList(origins);
    }

    /**
     * Guards {@code WebView.goBack()} in the Console tab so pressing Back after a blocked
     * pre-load check (when WebView was redirected to {@code about:blank} and loaded state was
     * cleared) can NEVER navigate back to a previously loaded or blocked origin (H-1).
     */
    public static boolean canNavigateWebConsoleBack(String lastLoadedConsoleUrl, boolean webViewCanGoBack) {
        return webViewCanGoBack && !normalizedOrigin(lastLoadedConsoleUrl).isEmpty();
    }

    /**
     * Normalizes an HTTP(S) URL to {@code scheme://host:port} (lowercased, default port resolved,
     * IPv6 bracketed consistently) for strict same-origin WebView checks. Returns {@code ""} on invalid
     * or non-http(s) URLs.
     */
    public static String normalizedOrigin(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            return "";
        }
        try {
            java.net.URI u = new java.net.URI(rawUrl.trim());
            String scheme = u.getScheme() != null ? u.getScheme().toLowerCase(java.util.Locale.US) : "";
            String host = u.getHost() != null ? u.getHost().toLowerCase(java.util.Locale.US) : "";
            if ((!"http".equals(scheme) && !"https".equals(scheme)) || host.isEmpty()) {
                return "";
            }
            int port = u.getPort();
            if (port < 0) {
                port = "https".equals(scheme) ? 443 : 80;
            }
            return scheme + "://" + host + ":" + port;
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * WebView navigation policy (H-2):
     * - Same origin as active Core Web Console -> {@link WebNavigationAction#ALLOW_IN_WEBVIEW}
     * - External {@code http://} or {@code https://} URL -> {@link WebNavigationAction#OPEN_EXTERNAL_BROWSER}
     * - Any other scheme ({@code file://}, {@code content://}, {@code intent://}, {@code javascript:}, etc.)
     *   -> {@link WebNavigationAction#BLOCK}
     */
    public static WebNavigationAction decideWebConsoleNavigation(String expectedConsoleUrl, String targetUrl) {
        if (targetUrl == null || targetUrl.trim().isEmpty()) {
            return WebNavigationAction.BLOCK;
        }
        String targetOrigin = normalizedOrigin(targetUrl);
        if (targetOrigin.isEmpty()) {
            return WebNavigationAction.BLOCK;
        }
        String expectedOrigin = normalizedOrigin(expectedConsoleUrl);
        if (!expectedOrigin.isEmpty() && expectedOrigin.equals(targetOrigin)) {
            return WebNavigationAction.ALLOW_IN_WEBVIEW;
        }
        return ReleaseUpdater.isHttpUrl(targetUrl)
                ? WebNavigationAction.OPEN_EXTERNAL_BROWSER
                : WebNavigationAction.BLOCK;
    }

    /**
     * Validates and normalizes a user-entered Core host/IP (M-2):
     * - Strips optional leading {@code http://} or {@code https://}
     * - Rejects path/query/userinfo/delimiter/whitespace/control characters ({@code / ? # @ \r \n | , \})
     * - Handles IPv6 literals with or without surrounding brackets (returns canonical unbracketed IPv6)
     * - Rejects single-colon {@code host:port} injection
     * Returns {@code ""} if invalid.
     */
    public static String normalizeAndValidateHost(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return "";
        }
        String lower = s.toLowerCase(java.util.Locale.US);
        if (lower.startsWith("http://")) {
            s = s.substring(7).trim();
        } else if (lower.startsWith("https://")) {
            s = s.substring(8).trim();
        }
        if (s.isEmpty() || s.length() > 255) {
            return "";
        }
        if (s.startsWith("[") && s.endsWith("]")) {
            s = s.substring(1, s.length() - 1).trim();
            if (s.isEmpty() || !isValidIpv6Literal(s)) {
                return "";
            }
            return s;
        }
        int colonCount = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7F || Character.isWhitespace(c)
                    || c == '/' || c == '?' || c == '#' || c == '@'
                    || c == '|' || c == ',' || c == '\\' || c == ';'
                    || c == '[' || c == ']' || c == '"' || c == '\'' || c == '<' || c == '>') {
                return "";
            }
            if (c == ':') {
                colonCount++;
            }
        }
        if (colonCount > 0) {
            return isValidIpv6Literal(s) ? s : "";
        }
        if (s.startsWith(".") || s.contains("..")) {
            return "";
        }
        return s;
    }

    private static boolean isValidIpv6Literal(String s) {
        if (s == null || s.length() < 2 || s.length() > 45) {
            return false;
        }
        int colons = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F')
                    || c == ':' || c == '.';
            if (!ok) {
                return false;
            }
            if (c == ':') {
                colons++;
            }
        }
        return colons >= 2;
    }

    /** Formats a validated host for inclusion in a URL authority (wrapping bare IPv6 in brackets). */
    public static String formatHostForUrl(String host) {
        if (host == null) {
            return "";
        }
        String h = host.trim();
        if (h.contains(":") && !(h.startsWith("[") && h.endsWith("]"))) {
            return "[" + h + "]";
        }
        return h;
    }

    /** Validates a TCP port is within {@code 1..65535}, returning {@code fallback} otherwise. */
    public static int validatePort(int port, int fallback) {
        return (port >= 1 && port <= 65535) ? port : fallback;
    }

    public static Boolean resolveManageOnlyForRoomSwitch(
            boolean online,
            boolean authRequired,
            boolean voiceGatewayOpen) {
        if (!online || authRequired) {
            return null;
        }
        return Boolean.valueOf(!voiceGatewayOpen);
    }
}
