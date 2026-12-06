// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.protocol;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Pure-Java Whole-Home LAN Auto-Discovery Engine for Home Mate Core nodes (v2.3.0).
 *
 * v2.3.0 upgrades:
 * - Zero raw TCP :8932 probing: reads {@code voice_gateway_open}, {@code core_id}, and
 *   {@code lan_gateway_exempt} exclusively from UDP 8933 beacons and HTTP {@code /api/v0/auth}
 *   / {@code /api/v0/status}, eliminating {@code connection closed before hello} warnings on hm-core.
 * - Multi-IP / Tailscale deduplication by persistent {@code core_id}: collapses dual-homed LAN +
 *   Tailscale ({@code 100.64.0.0/10}) endpoints for the same Core into one logical node, choosing
 *   the lowest-RTT RFC1918 LAN IP as primary and preserving fallback addresses in {@code alternateHosts}.
 */
public final class CoreDiscovery {

    public static final int DISCOVERY_UDP_PORT = 8933;
    private static final byte[] UDP_DISCOVER_PAYLOAD =
            "{\"type\":\"home_mate_discover\"}".getBytes(StandardCharsets.UTF_8);

    public static final class DiscoveredCore {
        public final String host;
        public final int webPort;
        public final int gatewayPort;
        public final String assistantName;
        public final String version;
        public final long rttMs;
        public final boolean authRequired;
        public final boolean voiceGatewayOpen;
        public final String roomName;
        public final String coreId;
        public final boolean lanGatewayExempt;
        public final List<String> alternateHosts;

        public DiscoveredCore(
                String host,
                int webPort,
                int gatewayPort,
                String assistantName,
                String version,
                long rttMs,
                boolean authRequired,
                boolean voiceGatewayOpen,
                String roomName,
                String coreId,
                boolean lanGatewayExempt,
                List<String> alternateHosts) {
            this.host = host != null ? host.trim() : "";
            this.webPort = webPort > 0 ? webPort : 8930;
            this.gatewayPort = gatewayPort > 0 ? gatewayPort : 8932;
            this.assistantName = (assistantName != null && !assistantName.trim().isEmpty())
                    ? assistantName.trim() : "Home Mate";
            this.version = version != null ? version.trim() : "";
            this.rttMs = Math.max(1L, rttMs);
            this.authRequired = authRequired;
            this.voiceGatewayOpen = voiceGatewayOpen;
            this.roomName = roomName != null ? roomName.trim() : "";
            this.coreId = coreId != null ? coreId.trim() : "";
            this.lanGatewayExempt = lanGatewayExempt;
            List<String> alts = new ArrayList<String>();
            if (alternateHosts != null) {
                for (String alt : alternateHosts) {
                    if (alt != null) {
                        String clean = alt.trim();
                        if (!clean.isEmpty() && !clean.equalsIgnoreCase(this.host) && !alts.contains(clean)) {
                            alts.add(clean);
                        }
                    }
                }
            }
            this.alternateHosts = Collections.unmodifiableList(alts);
        }

        public DiscoveredCore(
                String host,
                int webPort,
                int gatewayPort,
                String assistantName,
                String version,
                long rttMs,
                boolean authRequired,
                boolean voiceGatewayOpen,
                String roomName) {
            this(host, webPort, gatewayPort, assistantName, version, rttMs,
                    authRequired, voiceGatewayOpen, roomName, "", false, null);
        }

        public DiscoveredCore(
                String host,
                int webPort,
                int gatewayPort,
                String assistantName,
                String version,
                long rttMs,
                boolean authRequired) {
            this(host, webPort, gatewayPort, assistantName, version, rttMs,
                    authRequired, !authRequired, "", "", false, null);
        }

        public DiscoveredCore(
                String host,
                int webPort,
                int gatewayPort,
                String assistantName,
                String version,
                long rttMs) {
            this(host, webPort, gatewayPort, assistantName, version, rttMs,
                    false, true, "", "", false, null);
        }

        public String displayLabel() {
            if (!roomName.isEmpty()) {
                return roomName;
            }
            String shortOctet = host;
            int dot = host != null ? host.lastIndexOf('.') : -1;
            if (dot > 0 && dot + 1 < host.length()) {
                shortOctet = "." + host.substring(dot + 1);
            }
            return assistantName + " (" + shortOctet + ")";
        }

        @Override
        public String toString() {
            String title = !roomName.isEmpty() ? (roomName + " · " + assistantName) : assistantName;
            String mode = voiceGatewayOpen ? "Voice+Manage" : "Manage";
            String authTag = lanGatewayExempt ? " · LAN-exempt" : (authRequired ? " · paired" : "");
            String altTag = !alternateHosts.isEmpty() ? (" +" + alternateHosts.size() + " route") : "";
            return title + " (" + host + " · " + mode + authTag + altTag + " · " + rttMs + "ms)";
        }
    }

    private CoreDiscovery() {
    }

    /**
     * Parses a UDP {@code home_mate_beacon} JSON packet emitted by hm-core.
     */
    public static DiscoveredCore parseUdpBeacon(String rawJson, String senderHost, long rttMs) {
        if (rawJson == null || !rawJson.trim().startsWith("{")) {
            return null;
        }
        try {
            Map<String, Object> obj = MiniJson.parseObject(rawJson);
            String type = MiniJson.getString(obj, "type", "");
            if (!"home_mate_beacon".equalsIgnoreCase(type)) {
                return null;
            }
            // Security (P0-1): ALWAYS bind UDP discovery strictly to the actual UDP packet
            // source IP (`senderHost`) — never trust an untrusted JSON `"host"` field, and
            // accept only RFC1918 / Tailscale CGNAT / loopback senders.
            String host = senderHost != null ? senderHost.trim() : "";
            if (host.isEmpty()) {
                return null;
            }
            if (!isPrivateOrTailscaleIp(host)
                    && !"127.0.0.1".equals(host)
                    && !"localhost".equalsIgnoreCase(host)) {
                return null;
            }
            int webPort = MiniJson.getInt(obj, "web_port", 8930);
            int gwPort = MiniJson.getInt(obj, "gateway_port", 8932);
            String assistant = MiniJson.getString(obj, "assistant_name", "Home Mate");
            String room = MiniJson.getString(obj, "room_name", "");
            String version = MiniJson.getString(obj, "version", "");
            String coreId = MiniJson.getString(obj, "core_id", "");
            boolean authReq = MiniJson.getBoolean(obj, "auth_required", false);
            boolean lanExempt = MiniJson.getBoolean(obj, "lan_gateway_exempt", false);
            boolean voiceOpen = MiniJson.getBoolean(obj, "voice_gateway_open", false);
            return new DiscoveredCore(
                    host, webPort, gwPort, assistant, version, rttMs,
                    authReq, voiceOpen, room, coreId, lanExempt, null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Sends a UDP discovery probe on port 8933 and collects {@code home_mate_beacon} replies
     * for {@code listenMs} milliseconds. Fails gracefully to empty list when UDP broadcast is blocked.
     */
    public static List<DiscoveredCore> discoverViaUdpBeacon(int listenMs) {
        Map<String, DiscoveredCore> byHost = new LinkedHashMap<String, DiscoveredCore>();
        int waitMs = Math.max(80, Math.min(1500, listenMs));
        try (DatagramSocket sock = new DatagramSocket()) {
            sock.setBroadcast(true);
            sock.setSoTimeout(Math.min(120, waitMs));

            Set<String> targets = new LinkedHashSet<String>();
            targets.add("255.255.255.255");
            for (String prefix : detectRfc1918LanPrefixes()) {
                targets.add(prefix + ".255");
            }
            long startNs = System.nanoTime();
            for (String target : targets) {
                try {
                    InetAddress addr = InetAddress.getByName(target);
                    DatagramPacket probe = new DatagramPacket(
                            UDP_DISCOVER_PAYLOAD, UDP_DISCOVER_PAYLOAD.length, addr, DISCOVERY_UDP_PORT);
                    sock.send(probe);
                } catch (Throwable ignored) {
                }
            }

            byte[] buf = new byte[2048];
            long deadlineNs = startNs + Math.max(0L, (long) waitMs) * 1_000_000L;
            while ((System.nanoTime() - deadlineNs) < 0L) {
                try {
                    DatagramPacket reply = new DatagramPacket(buf, buf.length);
                    sock.receive(reply);
                    long rtt = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
                    String json = new String(reply.getData(), reply.getOffset(), reply.getLength(), StandardCharsets.UTF_8);
                    String senderIp = reply.getAddress() != null ? reply.getAddress().getHostAddress() : "";
                    DiscoveredCore core = parseUdpBeacon(json, senderIp, rtt);
                    if (core != null) {
                        byHost.put(core.host, core);
                    }
                } catch (SocketTimeoutException ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return new ArrayList<DiscoveredCore>(byHost.values());
    }

    /**
     * Probes a single host over HTTP ONLY ({@code /api/v0/status} and {@code /api/v0/auth}).
     * Never opens a raw TCP socket to the voice gateway port (:8932).
     */
    public static DiscoveredCore probeHost(String host, int webPort, int defaultGatewayPort, int timeoutMs) {
        return probeHost(host, webPort, defaultGatewayPort, timeoutMs, null, null);
    }

    /**
     * Identity-verified HTTP probe:
     * 1. Queries unauthenticated {@code GET /api/v0/auth} FIRST (never transmits {@code Authorization}).
     * 2. If {@code expectedCoreId} is set and does not match the responder's {@code core_id},
     *    aborts immediately without ever transmitting {@code bearerToken}.
     * 3. Only attaches {@code Authorization: Bearer} to {@code /api/v0/status} when {@code expectedCoreId}
     *    was explicitly verified against {@code /api/v0/auth} (preventing token exfiltration on foreign
     *    Wi-Fi IP collisions or spoofed LAN hosts).
     */
    public static DiscoveredCore probeHost(
            String host,
            int webPort,
            int defaultGatewayPort,
            int timeoutMs,
            String bearerToken,
            String expectedCoreId) {
        if (host == null || host.trim().isEmpty()) {
            return null;
        }
        String expectedId = expectedCoreId != null ? expectedCoreId.trim() : "";
        String cleanToken = CoreApiClient.sanitizeBearerToken(bearerToken);
        String urlHost = DeviceRoutingPolicy.formatHostForUrl(host.trim());
        long startNs = System.nanoTime();

        // Step 1: Unauthenticated identity preflight via GET /api/v0/auth
        String authCoreId = "";
        boolean authPaired = false;
        boolean authLanExempt = false;
        boolean authVoiceOpen = false;
        int authGwPort = defaultGatewayPort;
        String authRoomName = "";
        String authAssistantName = "Home Mate";
        boolean authOk = false;
        boolean authHttpResponded = false;

        HttpURLConnection authConn = null;
        try {
            URL authUrl = new URL("http://" + urlHost + ":" + webPort + "/api/v0/auth");
            authConn = (HttpURLConnection) authUrl.openConnection(Proxy.NO_PROXY);
            authConn.setConnectTimeout(timeoutMs);
            authConn.setReadTimeout(timeoutMs);
            authConn.setRequestMethod("GET");
            authConn.setInstanceFollowRedirects(false);
            authConn.setUseCaches(false);
            int authCode = authConn.getResponseCode();
            authHttpResponded = (authCode > 0);
            if (authCode == 200) {
                String authBody = readBody(authConn);
                if (authBody.trim().startsWith("{")) {
                    Map<String, Object> authObj = MiniJson.parseObject(authBody);
                    if (authObj.containsKey("configured")) {
                        authCoreId = MiniJson.getString(authObj, "core_id", "").trim();
                        authPaired = MiniJson.getBoolean(authObj, "configured", false);
                        authLanExempt = MiniJson.getBoolean(authObj, "lan_gateway_exempt", false);
                        authVoiceOpen = MiniJson.getBoolean(authObj, "voice_gateway_open", false);
                        authGwPort = MiniJson.getInt(authObj, "gateway_port", defaultGatewayPort);
                        authRoomName = MiniJson.getString(authObj, "room_name", "");
                        authAssistantName = MiniJson.getString(authObj, "assistant_name", "Home Mate");
                        authOk = true;
                    }
                }
            }
        } catch (Throwable ignored) {
            // Transport-level failure (SocketTimeoutException, ConnectException,
            // NoRouteToHostException, IOException): authHttpResponded stays false.
        } finally {
            if (authConn != null) {
                authConn.disconnect();
            }
        }

        // Fast-fail on transport-level unreachable/dead IP: do not waste a second full timeout
        // attempting /api/v0/status when /api/v0/auth never received an HTTP response.
        if (!authHttpResponded) {
            return null;
        }

        boolean coreIdVerified = !expectedId.isEmpty()
                && !authCoreId.isEmpty()
                && authCoreId.equalsIgnoreCase(expectedId);
        if (!expectedId.isEmpty() && !coreIdVerified) {
            // Identity mismatch (or non-Home-Mate host at same RFC1918 IP): refuse without sending token.
            return null;
        }
        // Only send a saved Bearer token after verifying core_id matches expectedCoreId.
        String tokenToSend = (coreIdVerified && !cleanToken.isEmpty()) ? cleanToken : "";
        if (authOk && authPaired && !authLanExempt && tokenToSend.isEmpty()) {
            long rttMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
            return new DiscoveredCore(
                    host, webPort, authGwPort,
                    authAssistantName, "", rttMs,
                    true, authVoiceOpen, authRoomName, authCoreId, authLanExempt, null);
        }

        // Step 2: Query /api/v0/status (unauthenticated unless core_id matched expectedCoreId)
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + urlHost + ":" + webPort + "/api/v0/status");
            conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            if (!tokenToSend.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + tokenToSend);
            }
            int code = conn.getResponseCode();
            long rttMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);

            if (code == 401 || code == 403) {
                if (authOk) {
                    return new DiscoveredCore(
                            host, webPort, authGwPort,
                            authAssistantName, "", rttMs,
                            true, authVoiceOpen, authRoomName, authCoreId, authLanExempt, null);
                }
                return null;
            }
            if (code != 200) {
                return null;
            }

            String body = readBody(conn);
            if (body.isEmpty() || !body.trim().startsWith("{")) {
                return null;
            }
            Map<String, Object> obj = MiniJson.parseObject(body);
            String product = MiniJson.getString(obj, "product", "");
            String assistantName = MiniJson.getString(obj, "assistant_name", "");
            if (!"Home Mate".equalsIgnoreCase(product) && assistantName.isEmpty() && !obj.containsKey("gateway")) {
                return null;
            }
            String version = MiniJson.getString(obj, "version", "");
            String roomName = MiniJson.getString(obj, "room_name", "");
            String coreId = MiniJson.getString(obj, "core_id", "").trim();
            if (coreId.isEmpty()) {
                coreId = authCoreId;
            }
            if (!expectedId.isEmpty() && !coreId.equalsIgnoreCase(expectedId)) {
                return null;
            }
            Map<String, Object> authObj = MiniJson.getObject(obj, "auth");
            boolean paired = authObj != null && MiniJson.getBoolean(authObj, "configured", authPaired);
            boolean lanExempt = authObj != null && MiniJson.getBoolean(authObj, "lan_gateway_exempt", authLanExempt);
            int gwPort = resolveGatewayPort(host, obj, defaultGatewayPort, 0);
            boolean voiceOpen = inferVoiceGatewayOpenFromStatus(host, obj);
            boolean hasToken = !tokenToSend.isEmpty();
            boolean authRequiredForPeer = paired && !lanExempt && !hasToken;
            return new DiscoveredCore(
                    host,
                    webPort,
                    gwPort,
                    assistantName.isEmpty() ? "Home Mate" : assistantName,
                    version,
                    rttMs,
                    authRequiredForPeer,
                    voiceOpen,
                    roomName,
                    coreId,
                    lanExempt,
                    null);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * Infers whether a Core accepts LAN voice gateways on its Northbound TCP port using ONLY
     * {@code /api/v0/status} metadata (never opens a raw TCP probe socket).
     */
    public static boolean inferVoiceGatewayOpenFromStatus(String host, Map<String, Object> statusObj) {
        if (statusObj == null) {
            return false;
        }
        Map<String, Object> gw = MiniJson.getObject(statusObj, "gateway");
        if (gw == null) {
            return false;
        }
        if (gw.containsKey("voice_gateway_open")) {
            return MiniJson.getBoolean(gw, "voice_gateway_open", false);
        }
        String bindAddr = MiniJson.getString(gw, "bind_addr", "").trim();
        if (bindAddr.isEmpty()) {
            return false;
        }
        int colon = bindAddr.lastIndexOf(':');
        String bindHost = colon > 0 ? bindAddr.substring(0, colon).trim() : bindAddr;
        boolean bindIsLoopback = bindHost.startsWith("127.") || "localhost".equalsIgnoreCase(bindHost) || "[::1]".equals(bindHost);
        boolean targetIsLoopback = host != null && (host.startsWith("127.") || "localhost".equalsIgnoreCase(host));
        return !bindIsLoopback || targetIsLoopback;
    }

    /**
     * Resolves the externally reachable gateway port from {@code /api/v0/status}.
     * Never adopts a loopback {@code bind_addr} port (e.g. {@code 127.0.0.1:8931}) for a remote
     * LAN host and never issues raw TCP probes.
     */
    public static int resolveGatewayPort(String host, Map<String, Object> statusObj, int defaultGatewayPort, int tcpTimeoutMs) {
        int gwPort = defaultGatewayPort > 0 ? defaultGatewayPort : 8932;
        if (statusObj == null) {
            return gwPort;
        }
        Map<String, Object> gw = MiniJson.getObject(statusObj, "gateway");
        if (gw == null) {
            return gwPort;
        }
        int explicitPort = MiniJson.getInt(gw, "port", 0);
        String bindAddr = MiniJson.getString(gw, "bind_addr", "").trim();
        int colon = bindAddr.lastIndexOf(':');
        if (colon <= 0 || colon + 1 >= bindAddr.length()) {
            return explicitPort > 0 ? explicitPort : gwPort;
        }
        String bindHost = bindAddr.substring(0, colon).trim();
        boolean bindIsLoopback = bindHost.startsWith("127.") || "localhost".equalsIgnoreCase(bindHost) || "[::1]".equals(bindHost);
        boolean targetIsLoopback = host != null && (host.startsWith("127.") || "localhost".equalsIgnoreCase(host));
        if (bindIsLoopback && !targetIsLoopback) {
            return gwPort;
        }
        try {
            int parsed = Integer.parseInt(bindAddr.substring(colon + 1));
            if (parsed > 0 && parsed <= 65535) {
                return parsed;
            }
        } catch (NumberFormatException ignored) {
        }
        return gwPort;
    }

    /**
     * Deduplicates discovered Cores by persistent {@code core_id} (falling back to normalized host
     * for older Cores without {@code core_id}). When the same Core is reachable over both RFC1918 LAN
     * and Tailscale ({@code 100.64.0.0/10}), picks the lowest-RTT RFC1918 LAN IP as primary and keeps
     * secondary routes in {@code alternateHosts}.
     */
    public static List<DiscoveredCore> deduplicateByCoreId(List<DiscoveredCore> rawList) {
        if (rawList == null || rawList.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, List<DiscoveredCore>> groups = new LinkedHashMap<String, List<DiscoveredCore>>();
        for (DiscoveredCore c : rawList) {
            if (c == null || c.host.isEmpty()) {
                continue;
            }
            String key = !c.coreId.isEmpty()
                    ? ("id:" + c.coreId.toLowerCase(java.util.Locale.US))
                    : ("host:" + c.host.toLowerCase(java.util.Locale.US) + ":" + c.webPort);
            List<DiscoveredCore> bucket = groups.get(key);
            if (bucket == null) {
                bucket = new ArrayList<DiscoveredCore>();
                groups.put(key, bucket);
            }
            bucket.add(c);
        }

        List<DiscoveredCore> merged = new ArrayList<DiscoveredCore>(groups.size());
        for (List<DiscoveredCore> bucket : groups.values()) {
            Collections.sort(bucket, new Comparator<DiscoveredCore>() {
                @Override
                public int compare(DiscoveredCore a, DiscoveredCore b) {
                    int ra = hostRouteRank(a.host);
                    int rb = hostRouteRank(b.host);
                    if (ra != rb) {
                        return Integer.compare(ra, rb);
                    }
                    return Long.compare(a.rttMs, b.rttMs);
                }
            });
            DiscoveredCore primary = bucket.get(0);
            String assistant = primary.assistantName;
            String version = primary.version;
            String room = primary.roomName;
            String coreId = primary.coreId;
            boolean voiceOpen = primary.voiceGatewayOpen;
            boolean lanExempt = primary.lanGatewayExempt;
            boolean authRequired = primary.authRequired;
            long bestRtt = primary.rttMs;
            int gwPort = primary.gatewayPort;
            int webPort = primary.webPort;

            List<String> alts = new ArrayList<String>(primary.alternateHosts);
            for (int i = 1; i < bucket.size(); i++) {
                DiscoveredCore other = bucket.get(i);
                if (!other.host.equalsIgnoreCase(primary.host) && !alts.contains(other.host)) {
                    alts.add(other.host);
                }
                for (String oa : other.alternateHosts) {
                    if (!oa.equalsIgnoreCase(primary.host) && !alts.contains(oa)) {
                        alts.add(oa);
                    }
                }
                if (room.isEmpty() && !other.roomName.isEmpty()) room = other.roomName;
                if ("Home Mate".equals(assistant) && !"Home Mate".equals(other.assistantName)) assistant = other.assistantName;
                if (version.isEmpty() && !other.version.isEmpty()) version = other.version;
                if (coreId.isEmpty() && !other.coreId.isEmpty()) coreId = other.coreId;
                voiceOpen = voiceOpen || other.voiceGatewayOpen;
                lanExempt = lanExempt || other.lanGatewayExempt;
                // If any route to this Core succeeded without auth (HTTP 200), clear authRequired.
                // Never override an actual 401 solely from lanExempt (e.g. Tailscale or stale token).
                authRequired = authRequired && other.authRequired;
                bestRtt = Math.min(bestRtt, other.rttMs);
            }
            merged.add(new DiscoveredCore(
                    primary.host, webPort, gwPort, assistant, version, bestRtt,
                    authRequired, voiceOpen, room, coreId, lanExempt, alts));
        }

        Collections.sort(merged, new Comparator<DiscoveredCore>() {
            @Override
            public int compare(DiscoveredCore a, DiscoveredCore b) {
                if (a.voiceGatewayOpen != b.voiceGatewayOpen) {
                    return a.voiceGatewayOpen ? -1 : 1;
                }
                if (a.authRequired != b.authRequired) {
                    return a.authRequired ? 1 : -1;
                }
                return Long.compare(a.rttMs, b.rttMs);
            }
        });
        return merged;
    }

    /** Route priority: 0 = RFC1918 LAN, 1 = Tailscale CGNAT (100.64.0.0/10), 2 = loopback/other. */
    public static int hostRouteRank(String host) {
        if (isRfc1918PrivateIp(host)) {
            return 0;
        }
        if (isTailscaleIp(host)) {
            return 1;
        }
        return 2;
    }

    private static int[] parseIpv4Octets(String ip) {
        if (ip == null) {
            return null;
        }
        String trimmed = ip.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        String[] parts = trimmed.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        int[] out = new int[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) {
                return null;
            }
            int val = 0;
            for (int j = 0; j < p.length(); j++) {
                char c = p.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                val = val * 10 + (c - '0');
            }
            if (val > 255) {
                return null;
            }
            out[i] = val;
        }
        return out;
    }

    public static boolean isLoopbackIpv4(String ip) {
        int[] oct = parseIpv4Octets(ip);
        return oct != null && oct[0] == 127;
    }

    public static boolean isPrivateOrTailscaleIp(String ip) {
        return isRfc1918PrivateIp(ip) || isTailscaleIp(ip);
    }

    public static boolean isTailscaleIp(String ip) {
        int[] oct = parseIpv4Octets(ip);
        return oct != null && oct[0] == 100 && oct[1] >= 64 && oct[1] <= 127;
    }

    public static boolean isRfc1918PrivateIp(String ip) {
        int[] oct = parseIpv4Octets(ip);
        if (oct == null) {
            return false;
        }
        if (oct[0] == 10) {
            return true;
        }
        if (oct[0] == 192 && oct[1] == 168) {
            return true;
        }
        return oct[0] == 172 && oct[1] >= 16 && oct[1] <= 31;
    }

    public static List<DiscoveredCore> scanLan(
            String preferredHost,
            int webPort,
            int defaultGatewayPort,
            int timeoutMs) {
        return scanLan(preferredHost, null, webPort, defaultGatewayPort, timeoutMs);
    }

    /**
     * Backward-compatible overload; unauthenticated LAN scans NEVER transmit saved Bearer tokens
     * (P0-1 fail-closed), so any {@code tokensByHost} argument is ignored.
     */
    public static List<DiscoveredCore> scanLan(
            String preferredHost,
            List<String> extraCandidateHosts,
            Map<String, String> ignoredTokensByHost,
            int webPort,
            int defaultGatewayPort,
            int timeoutMs) {
        return scanLan(preferredHost, extraCandidateHosts, webPort, defaultGatewayPort, timeoutMs);
    }

    /**
     * Queries a discovered Core's {@code GET /api/v0/fleet} endpoint to discover sibling household
     * Cores (enabling full-house discovery even over Tailscale when LAN broadcasts cannot traverse
     * routed subnets). Only accepts RFC1918 or Tailscale peer IPs (or loopback when the seed itself
     * is loopback in local tests) to prevent SSRF toward public internet addresses.
     */
    public static List<String[]> fetchFleetPeerEndpoints(
            String host, int webPort, String ignoredBearerToken, int timeoutMs) {
        return fetchFleetPeerEndpoints(host, webPort, timeoutMs);
    }

    public static List<String[]> fetchFleetPeerEndpoints(String host, int webPort, int timeoutMs) {
        List<String[]> peers = new ArrayList<String[]>();
        if (host == null || host.trim().isEmpty()) {
            return peers;
        }
        String cleanHost = host.trim();
        boolean seedIsLoopback = "127.0.0.1".equals(cleanHost) || "localhost".equalsIgnoreCase(cleanHost);
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + cleanHost + ":" + webPort + "/api/v0/fleet");
            conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
            int effTimeout = Math.max(timeoutMs, 1500);
            conn.setConnectTimeout(effTimeout);
            conn.setReadTimeout(effTimeout);
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            // Security (P0-1): discovery fleet expansion MUST remain unauthenticated so an
            // unverified LAN host can never capture saved Bearer credentials.
            if (conn.getResponseCode() != 200) {
                return peers;
            }
            String body = readBody(conn);
            if (body.isEmpty() || !body.trim().startsWith("{")) {
                return peers;
            }
            Map<String, Object> obj = MiniJson.parseObject(body);
            List<Object> nodes = MiniJson.getArray(obj, "nodes");
            if (nodes == null) {
                return peers;
            }
            Set<String> seen = new LinkedHashSet<String>();
            for (Object item : nodes) {
                if (!(item instanceof Map)) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> node = (Map<String, Object>) item;
                String baseUrl = MiniJson.getString(node, "base_url", "").trim();
                if (baseUrl.isEmpty()) {
                    continue;
                }
                try {
                    URL peerUrl = new URL(baseUrl);
                    String peerHost = peerUrl.getHost() != null ? peerUrl.getHost().trim() : "";
                    int peerPort = peerUrl.getPort() > 0 ? peerUrl.getPort() : 8930;
                    boolean allowed = isPrivateOrTailscaleIp(peerHost)
                            || (seedIsLoopback && ("127.0.0.1".equals(peerHost) || "localhost".equalsIgnoreCase(peerHost)));
                    if (!allowed) {
                        continue;
                    }
                    String key = peerHost.toLowerCase(java.util.Locale.US) + ":" + peerPort;
                    if (seen.add(key)) {
                        peers.add(new String[]{peerHost, String.valueOf(peerPort)});
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
        return peers;
    }

    /**
     * Probes explicit saved/preferred hosts with a Tailscale/DERP-friendly timeout and expands
     * reachable household peers via bounded 2-hop unauthenticated {@code /api/v0/fleet}.
     * Security (P0-1): strictly unauthenticated — never transmits saved Bearer tokens.
     */
    public static List<DiscoveredCore> probeSavedHostsWithFleetFallback(
            List<String> candidateHosts,
            int webPort,
            int defaultGatewayPort,
            int timeoutMs) {
        Set<String> explicitCandidates = new LinkedHashSet<String>();
        if (candidateHosts != null) {
            for (String h : candidateHosts) {
                if (h != null && !h.trim().isEmpty()) {
                    explicitCandidates.add(h.trim());
                }
            }
        }
        if (explicitCandidates.isEmpty()) {
            return Collections.emptyList();
        }
        final int effectiveTimeoutMs = Math.max(timeoutMs, 4500);
        List<DiscoveredCore> raw = new ArrayList<DiscoveredCore>();
        Set<String> probedEndpoints = new LinkedHashSet<String>();

        int poolSize = Math.min(12, explicitCandidates.size());
        ExecutorService pool = Executors.newFixedThreadPool(poolSize);
        try {
            List<Future<DiscoveredCore>> futures = new ArrayList<Future<DiscoveredCore>>(explicitCandidates.size());
            for (final String ip : explicitCandidates) {
                probedEndpoints.add(ip.toLowerCase(java.util.Locale.US) + ":" + webPort);
                futures.add(pool.submit(new Callable<DiscoveredCore>() {
                    @Override
                    public DiscoveredCore call() {
                        return probeHost(ip, webPort, defaultGatewayPort, effectiveTimeoutMs);
                    }
                }));
            }
            int batches = (explicitCandidates.size() + poolSize - 1) / poolSize;
            long deadlineNs = System.nanoTime()
                    + Math.min(20_000L, batches * (long) effectiveTimeoutMs + 2500L) * 1_000_000L;
            for (Future<DiscoveredCore> f : futures) {
                long remainingMs = Math.max(1L, (deadlineNs - System.nanoTime()) / 1_000_000L);
                try {
                    DiscoveredCore c = f.get(remainingMs, TimeUnit.MILLISECONDS);
                    if (c != null) {
                        raw.add(c);
                    }
                } catch (Throwable ignored) {
                }
            }
        } finally {
            pool.shutdownNow();
        }

        expandFleetPeers(raw, probedEndpoints, defaultGatewayPort, effectiveTimeoutMs);
        return deduplicateByCoreId(raw);
    }

    public static List<DiscoveredCore> scanLan(
            String preferredHost,
            List<String> extraCandidateHosts,
            int webPort,
            int defaultGatewayPort,
            int timeoutMs) {
        List<DiscoveredCore> raw = new ArrayList<DiscoveredCore>();
        int udpListenMs = Math.max(300, Math.min(500, timeoutMs));
        final int remoteTimeoutMs = Math.max(timeoutMs, 3000);
        final int lanTimeoutMs = Math.max(timeoutMs, 450);

        // 1. Instant UDP beacon discovery (for hm-core builds supporting UDP 8933 active beacons)
        raw.addAll(discoverViaUdpBeacon(udpListenMs));

        // 2. Explicit saved/preferred candidates on a dedicated pool (never queued behind 254 LAN IPs)
        //    running concurrently with a 48-thread RFC1918 LAN sweep.
        Set<String> explicitCandidates = new LinkedHashSet<String>();
        if (preferredHost != null && !preferredHost.trim().isEmpty()) {
            explicitCandidates.add(preferredHost.trim());
        }
        if (extraCandidateHosts != null) {
            for (String h : extraCandidateHosts) {
                if (h != null && !h.trim().isEmpty()) {
                    explicitCandidates.add(h.trim());
                }
            }
        }

        Set<String> lanSweepCandidates = new LinkedHashSet<String>();
        List<String> prefixes = detectRfc1918LanPrefixes();
        for (String prefix : prefixes) {
            for (int lastOctet = 1; lastOctet <= 254; lastOctet++) {
                String ip = prefix + "." + lastOctet;
                if (!explicitCandidates.contains(ip)) {
                    lanSweepCandidates.add(ip);
                }
            }
        }

        Set<String> probedEndpoints = new LinkedHashSet<String>();
        for (DiscoveredCore c : raw) {
            probedEndpoints.add(c.host.toLowerCase(java.util.Locale.US) + ":" + c.webPort);
        }

        ExecutorService explicitPool = null;
        ExecutorService lanPool = null;
        try {
            long sweepStartNs = System.nanoTime();
            List<Future<DiscoveredCore>> explicitFutures = new ArrayList<Future<DiscoveredCore>>(explicitCandidates.size());
            int explicitThreads = 0;
            if (!explicitCandidates.isEmpty()) {
                explicitThreads = Math.min(12, explicitCandidates.size());
                explicitPool = Executors.newFixedThreadPool(explicitThreads);
                for (final String ip : explicitCandidates) {
                    probedEndpoints.add(ip.toLowerCase(java.util.Locale.US) + ":" + webPort);
                    explicitFutures.add(explicitPool.submit(new Callable<DiscoveredCore>() {
                        @Override
                        public DiscoveredCore call() {
                            return probeHost(ip, webPort, defaultGatewayPort, remoteTimeoutMs);
                        }
                    }));
                }
            }

            List<Future<DiscoveredCore>> lanFutures = new ArrayList<Future<DiscoveredCore>>(lanSweepCandidates.size());
            int lanThreads = 0;
            if (!lanSweepCandidates.isEmpty()) {
                lanThreads = Math.min(48, lanSweepCandidates.size());
                lanPool = Executors.newFixedThreadPool(lanThreads);
                for (final String ip : lanSweepCandidates) {
                    probedEndpoints.add(ip.toLowerCase(java.util.Locale.US) + ":" + webPort);
                    lanFutures.add(lanPool.submit(new Callable<DiscoveredCore>() {
                        @Override
                        public DiscoveredCore call() {
                            return probeHost(ip, webPort, defaultGatewayPort, lanTimeoutMs);
                        }
                    }));
                }
            }

            if (!explicitFutures.isEmpty()) {
                int explicitBatches = (explicitCandidates.size() + explicitThreads - 1) / explicitThreads;
                long explicitDeadlineNs = sweepStartNs
                        + Math.min(15_000L, explicitBatches * (long) remoteTimeoutMs + 2500L) * 1_000_000L;
                for (Future<DiscoveredCore> f : explicitFutures) {
                    long remainingMs = Math.max(1L, (explicitDeadlineNs - System.nanoTime()) / 1_000_000L);
                    try {
                        DiscoveredCore c = f.get(remainingMs, TimeUnit.MILLISECONDS);
                        if (c != null) {
                            raw.add(c);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }

            if (!lanFutures.isEmpty()) {
                int lanBatches = (lanSweepCandidates.size() + lanThreads - 1) / lanThreads;
                long lanDeadlineNs = sweepStartNs
                        + Math.min(12_000L, lanBatches * (long) lanTimeoutMs + 2000L) * 1_000_000L;
                for (Future<DiscoveredCore> f : lanFutures) {
                    long remainingMs = Math.max(1L, (lanDeadlineNs - System.nanoTime()) / 1_000_000L);
                    try {
                        DiscoveredCore c = f.get(remainingMs, TimeUnit.MILLISECONDS);
                        if (c != null) {
                            raw.add(c);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } finally {
            if (explicitPool != null) {
                explicitPool.shutdownNow();
            }
            if (lanPool != null) {
                lanPool.shutdownNow();
            }
        }

        // 3. Bounded 2-hop /api/v0/fleet peer expansion (max 32 peers) so remote Tailscale users
        //    who reach ANY single home Core automatically discover the entire household fleet.
        expandFleetPeers(raw, probedEndpoints, defaultGatewayPort, remoteTimeoutMs);
        return deduplicateByCoreId(raw);
    }

    private static void expandFleetPeers(
            List<DiscoveredCore> raw,
            Set<String> probedEndpoints,
            final int defaultGatewayPort,
            final int remoteTimeoutMs) {
        Set<String> fleetQueried = new LinkedHashSet<String>();
        int totalExpanded = 0;
        for (int hop = 0; hop < 2 && totalExpanded < 32; hop++) {
            List<DiscoveredCore> seeds = new ArrayList<DiscoveredCore>(raw);
            List<String[]> nextTargets = new ArrayList<String[]>();
            for (DiscoveredCore seed : seeds) {
                String seedKey = seed.host.toLowerCase(java.util.Locale.US) + ":" + seed.webPort;
                if (!fleetQueried.add(seedKey)) {
                    continue;
                }
                List<String[]> peers = fetchFleetPeerEndpoints(seed.host, seed.webPort, remoteTimeoutMs);
                for (String[] ep : peers) {
                    if (totalExpanded >= 32) {
                        break;
                    }
                    String epKey = ep[0].toLowerCase(java.util.Locale.US) + ":" + ep[1];
                    if (probedEndpoints.add(epKey)) {
                        nextTargets.add(ep);
                        totalExpanded++;
                    }
                }
            }
            if (nextTargets.isEmpty()) {
                break;
            }
            int poolSize = Math.min(12, nextTargets.size());
            ExecutorService pool = Executors.newFixedThreadPool(poolSize);
            try {
                List<Future<DiscoveredCore>> futures = new ArrayList<Future<DiscoveredCore>>(nextTargets.size());
                for (final String[] ep : nextTargets) {
                    final String pHost = ep[0];
                    final int pPort = Integer.parseInt(ep[1]);
                    futures.add(pool.submit(new Callable<DiscoveredCore>() {
                        @Override
                        public DiscoveredCore call() {
                            return probeHost(pHost, pPort, defaultGatewayPort, remoteTimeoutMs);
                        }
                    }));
                }
                int batches = (nextTargets.size() + poolSize - 1) / poolSize;
                long deadlineNs = System.nanoTime()
                        + Math.min(15_000L, batches * (long) remoteTimeoutMs + 1500L) * 1_000_000L;
                for (Future<DiscoveredCore> f : futures) {
                    long remainingMs = Math.max(1L, (deadlineNs - System.nanoTime()) / 1_000_000L);
                    try {
                        DiscoveredCore c = f.get(remainingMs, TimeUnit.MILLISECONDS);
                        if (c != null) {
                            raw.add(c);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    public static List<String> detectRfc1918LanPrefixes() {
        Set<String> prefixes = new LinkedHashSet<String>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) {
                    continue;
                }
                String name = iface.getName() != null ? iface.getName().toLowerCase() : "";
                // Skip Tailscale/VPN tunnels and cellular interfaces
                if (name.startsWith("tun") || name.startsWith("tap") || name.startsWith("tailscale")
                        || name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp")) {
                    continue;
                }
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && addr.isSiteLocalAddress()) {
                        String ip = addr.getHostAddress();
                        if (ip != null) {
                            int lastDot = ip.lastIndexOf('.');
                            if (lastDot > 0) {
                                prefixes.add(ip.substring(0, lastDot));
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return new ArrayList<String>(prefixes);
    }

    private static final int MAX_PROBE_BODY_CHARS = 16 * 1024;

    private static String readBody(HttpURLConnection conn) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            char[] buf = new char[2048];
            int r;
            while ((r = br.read(buf)) != -1 && sb.length() < MAX_PROBE_BODY_CHARS) {
                int take = Math.min(r, MAX_PROBE_BODY_CHARS - sb.length());
                sb.append(buf, 0, take);
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    /**
     * Standalone CLI entry point for smoke tests ({@code tools/smoke_with_core.py}) and LAN probing.
     */
    public static void main(String[] args) {
        String probeHostArg = null;
        int webPort = 8930;
        int gwPort = 8932;
        int timeoutMs = 1500;
        String token = null;
        String expectedCoreId = null;

        for (int i = 0; i < args.length; i++) {
            if ("--probe".equals(args[i]) && i + 1 < args.length) {
                probeHostArg = args[++i];
            } else if ("--web-port".equals(args[i]) && i + 1 < args.length) {
                webPort = Integer.parseInt(args[++i]);
            } else if ("--gw-port".equals(args[i]) && i + 1 < args.length) {
                gwPort = Integer.parseInt(args[++i]);
            } else if ("--timeout-ms".equals(args[i]) && i + 1 < args.length) {
                timeoutMs = Integer.parseInt(args[++i]);
            } else if ("--token".equals(args[i]) && i + 1 < args.length) {
                token = args[++i];
            } else if ("--core-id".equals(args[i]) && i + 1 < args.length) {
                expectedCoreId = args[++i];
            }
        }

        if (probeHostArg != null && !probeHostArg.trim().isEmpty()) {
            DiscoveredCore found = probeHost(probeHostArg.trim(), webPort, gwPort, timeoutMs, token, expectedCoreId);
            if (found == null) {
                System.err.println("NOT_FOUND: " + probeHostArg + ":" + webPort);
                System.exit(1);
                return;
            }
            System.out.println("DISCOVERED: " + found.toString()
                    + " [web=" + found.webPort + " gw=" + found.gatewayPort + "]");
            return;
        }

        List<DiscoveredCore> cores = scanLan(null, webPort, gwPort, timeoutMs);
        for (DiscoveredCore c : cores) {
            System.out.println("DISCOVERED: " + c.toString()
                    + " [web=" + c.webPort + " gw=" + c.gatewayPort + "]");
        }
    }
}
