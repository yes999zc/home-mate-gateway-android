package homes.mymate.gateway.protocol;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import homes.mymate.gateway.I18n;
import homes.mymate.gateway.pet.PetDirective;
import homes.mymate.gateway.pet.PetPackManifest;

/**
 * Targeted JVM regression tests for the v2.4.0 functional & security audit remediation:
 * H-1 (fail-closed probeCoreHttp + core_id-pinned Bearer endpoints + WebView pre-load core_id gate),
 * H-2 (WebView navigation policy + U+2028/U+2029 escaping + token control-char stripping),
 * H-3 (bounded network readers for HTTP, DELETE, SSE, discovery & Northbound TCP frames),
 * M-1 (auth_token redaction in protocol frame logs),
 * M-2 (host/port validation & CoreDiscovery token sanitization),
 * M-5 (ReleaseUpdater public HTTPS enforcement & redirect tag validation),
 * M-6 (WAV integer overflow, PetDirective bounds, skinId & backslash sprite path validation).
 */
public final class SecurityAndFunctionalAuditTest {

    public static void main(String[] args) throws Exception {
        testH1ProbeCoreHttpFailClosedAndPinnedEndpoints();
        testH1WebViewPreloadCoreIdGate();
        testH2WebViewNavigationPolicyAndJsEscaping();
        testH3BoundedNetworkReaders();
        testM1AuthTokenLogRedaction();
        testM2HostPortValidationAndDiscoverySanitization();
        testM5ReleaseUpdaterHttpsAndTagValidation();
        testM6WavOverflowPetDirectiveSkinIdAndBackslashPath();
        System.out.println("PASS: All 8 SecurityAndFunctionalAuditTest suites passed.");
    }

    private static void testH1ProbeCoreHttpFailClosedAndPinnedEndpoints() throws Exception {
        final AtomicReference<String> authResponseBody = new AtomicReference<String>("configured");
        final AtomicInteger authHeaderLeaks = new AtomicInteger(0);
        final AtomicInteger authedHits = new AtomicInteger(0);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/api/v0/auth", new HttpHandler() {
                @Override
                public void handle(HttpExchange ex) throws IOException {
                    if (ex.getRequestHeaders().getFirst("Authorization") != null) {
                        authHeaderLeaks.incrementAndGet();
                    }
                    byte[] resp = authResponseBody.get().getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, resp.length);
                    ex.getResponseBody().write(resp);
                    ex.close();
                }
            });
            server.createContext("/api/", new HttpHandler() {
                @Override
                public void handle(HttpExchange ex) throws IOException {
                    String auth = ex.getRequestHeaders().getFirst("Authorization");
                    if ("Bearer hm1_secret_token".equals(auth)) {
                        authedHits.incrementAndGet();
                    }
                    String path = ex.getRequestURI().getPath();
                    byte[] resp;
                    if (path.endsWith("/chat")) {
                        resp = ("data: {\"type\":\"session\",\"session_id\":\"S1\"}\n"
                                + "data: {\"type\":\"answer\",\"text\":\"ok\"}\n"
                                + "data: {\"type\":\"turn_end\",\"status\":\"ok\"}\n\n")
                                .getBytes(StandardCharsets.UTF_8);
                    } else if (path.endsWith("/conversation")) {
                        resp = "{\"session_id\":\"S1\",\"messages\":[]}".getBytes(StandardCharsets.UTF_8);
                    } else {
                        resp = "{\"ok\":true,\"paused\":true,\"state\":\"approved\",\"revision\":2}".getBytes(StandardCharsets.UTF_8);
                    }
                    ex.sendResponseHeaders(200, resp.length);
                    ex.getResponseBody().write(resp);
                    ex.close();
                }
            });
            server.start();
            int port = server.getAddress().getPort();

            CoreApiClient.clearVerifiedCoreIdentityCache();

            // 1. Plain-text "configured" MUST fail closed when expectedCoreId is set
            authResponseBody.set("configured");
            assertTrue(!CoreApiClient.probeCoreHttp("127.0.0.1", port, "core-expected", 1500),
                    "probeCoreHttp must reject plain text 'configured' when expectedCoreId is set");

            // 2. JSON without "configured" key MUST fail closed
            authResponseBody.set("{\"core_id\":\"core-expected\"}");
            assertTrue(!CoreApiClient.probeCoreHttp("127.0.0.1", port, "core-expected", 1500),
                    "probeCoreHttp must require 'configured' key in JSON");

            // 3. Mismatched core_id MUST fail closed and block ALL 9 authenticated endpoints from sending Bearer token
            authResponseBody.set("{\"configured\":true,\"core_id\":\"core-attacker\"}");
            assertTrue(!CoreApiClient.probeCoreHttp("127.0.0.1", port, "core-expected", 1500),
                    "probeCoreHttp must reject mismatched core_id");

            int hitsBefore = authedHits.get();
            assertTrue(!CoreApiClient.sendChatTextWithReply("127.0.0.1", port, null, "hm1_secret_token", "hi", "core-expected").ok,
                    "sendChatTextWithReply must refuse mismatched core_id");
            assertTrue(!CoreApiClient.decideConfirmationWithResult("127.0.0.1", port, "act1", "pending", 1L, true, "hm1_secret_token", "core-expected").ok,
                    "decideConfirmationWithResult must refuse mismatched core_id");
            assertTrue(!CoreApiClient.stopRemoteDeviceWithResult("127.0.0.1", port, "dev1", "hm1_secret_token", "core-expected").ok,
                    "stopRemoteDeviceWithResult must refuse mismatched core_id");
            assertTrue(!CoreApiClient.pauseRemoteDeviceWithResult("127.0.0.1", port, "dev1", "hm1_secret_token", "core-expected").ok,
                    "pauseRemoteDeviceWithResult must refuse mismatched core_id");
            assertTrue(!CoreApiClient.controlRemoteMediaWithResult("127.0.0.1", port, "dev1", "pause", "hm1_secret_token", "core-expected").ok,
                    "controlRemoteMediaWithResult must refuse mismatched core_id");
            assertTrue(!CoreApiClient.setRemoteDeviceVolumeWithResult("127.0.0.1", port, "dev1", 0.5, "hm1_secret_token", "core-expected").ok,
                    "setRemoteDeviceVolumeWithResult must refuse mismatched core_id");
            assertTrue(!CoreApiClient.updateDeviceModeWithResult("127.0.0.1", port, "dev1", "full", Boolean.TRUE, Boolean.TRUE, "off", "hm1_secret_token", "core-expected").ok,
                    "updateDeviceModeWithResult must refuse mismatched core_id");
            assertTrue(!CoreApiClient.clearDeviceConversation("127.0.0.1", port, "dev1", "S1", true, "hm1_secret_token", "core-expected").ok,
                    "clearDeviceConversation must refuse mismatched core_id");
            assertTrue(!CoreApiClient.fetchConversationHistory("127.0.0.1", port, "dev1", "hm1_secret_token", "core-expected").ok,
                    "fetchConversationHistory must refuse mismatched core_id");
            assertEquals(hitsBefore, authedHits.get(),
                    "Zero Bearer tokens may be transmitted when expectedCoreId mismatches");
            assertEquals(0, authHeaderLeaks.get(),
                    "/api/v0/auth preflight must never send Authorization header");

            // 4. Matching core_id MUST allow all 9 authenticated endpoints cleanly
            CoreApiClient.clearVerifiedCoreIdentityCache();
            authResponseBody.set("{\"configured\":true,\"core_id\":\"core-expected\"}");
            assertTrue(CoreApiClient.probeCoreHttp("127.0.0.1", port, "core-expected", 1500),
                    "probeCoreHttp must succeed on matching core_id JSON");
            assertTrue(CoreApiClient.sendChatTextWithReply("127.0.0.1", port, null, "hm1_secret_token", "hi", "core-expected").ok,
                    "sendChatTextWithReply must succeed when core_id matches");
            assertTrue(CoreApiClient.decideConfirmationWithResult("127.0.0.1", port, "act1", "pending", 1L, true, "hm1_secret_token", "core-expected").ok,
                    "decideConfirmationWithResult must succeed when core_id matches");
            assertTrue(CoreApiClient.stopRemoteDeviceWithResult("127.0.0.1", port, "dev1", "hm1_secret_token", "core-expected").ok,
                    "stopRemoteDeviceWithResult must succeed when core_id matches");
            assertTrue(CoreApiClient.pauseRemoteDeviceWithResult("127.0.0.1", port, "dev1", "hm1_secret_token", "core-expected").ok,
                    "pauseRemoteDeviceWithResult must succeed when core_id matches");
            assertTrue(CoreApiClient.controlRemoteMediaWithResult("127.0.0.1", port, "dev1", "pause", "hm1_secret_token", "core-expected").ok,
                    "controlRemoteMediaWithResult must succeed when core_id matches");
            assertTrue(CoreApiClient.setRemoteDeviceVolumeWithResult("127.0.0.1", port, "dev1", 0.5, "hm1_secret_token", "core-expected").ok,
                    "setRemoteDeviceVolumeWithResult must succeed when core_id matches");
            assertTrue(CoreApiClient.updateDeviceModeWithResult("127.0.0.1", port, "dev1", "full", Boolean.TRUE, Boolean.TRUE, "off", "hm1_secret_token", "core-expected").ok,
                    "updateDeviceModeWithResult must succeed when core_id matches");
            assertTrue(CoreApiClient.clearDeviceConversation("127.0.0.1", port, "dev1", "S1", true, "hm1_secret_token", "core-expected").ok,
                    "clearDeviceConversation must succeed when core_id matches");
            assertTrue(CoreApiClient.fetchConversationHistory("127.0.0.1", port, "dev1", "hm1_secret_token", "core-expected").ok,
                    "fetchConversationHistory must succeed when core_id matches");
            assertTrue(authedHits.get() >= 10, "All 9 endpoints (incl. approve+execute) should have authenticated");
        } finally {
            server.stop(0);
            CoreApiClient.clearVerifiedCoreIdentityCache();
        }
    }

    private static void testH1WebViewPreloadCoreIdGate() throws Exception {
        // 1. Pure pre-load policy matrix (DeviceRoutingPolicy.decideWebConsolePreload)
        String validUrl = "http://192.168.1.10:8930/";
        String ipv6Url = "http://[::1]:8930/";

        assertEquals(DeviceRoutingPolicy.WebConsolePreloadDecision.BLOCK_INVALID_URL,
                DeviceRoutingPolicy.decideWebConsolePreload("", "core-home", null),
                "empty URL must be blocked");
        assertEquals(DeviceRoutingPolicy.WebConsolePreloadDecision.BLOCK_INVALID_URL,
                DeviceRoutingPolicy.decideWebConsolePreload(null, "core-home", Boolean.TRUE),
                "null URL must be blocked");
        assertEquals(DeviceRoutingPolicy.WebConsolePreloadDecision.BLOCK_INVALID_URL,
                DeviceRoutingPolicy.decideWebConsolePreload("javascript:alert(1)", "core-home", Boolean.TRUE),
                "javascript: URL must be blocked");
        assertEquals(DeviceRoutingPolicy.WebConsolePreloadDecision.BLOCK_INVALID_URL,
                DeviceRoutingPolicy.decideWebConsolePreload("file:///etc/passwd", "", null),
                "file:// URL must be blocked");

        // Unpinned profiles (no core_id) may load valid http(s) URL immediately
        assertEquals(DeviceRoutingPolicy.WebConsolePreloadDecision.ALLOW_LOAD,
                DeviceRoutingPolicy.decideWebConsolePreload(validUrl, "", null),
                "unpinned core_id allows immediate load");
        assertEquals(DeviceRoutingPolicy.WebConsolePreloadDecision.ALLOW_LOAD,
                DeviceRoutingPolicy.decideWebConsolePreload(validUrl, "   ", null),
                "whitespace-only core_id treated as unpinned");
        assertEquals(DeviceRoutingPolicy.WebConsolePreloadDecision.ALLOW_LOAD,
                DeviceRoutingPolicy.decideWebConsolePreload(validUrl, null, null),
                "null core_id treated as unpinned");

        // Pinned core_id MUST NOT load prior to live probe; mismatch MUST trigger purge + block
        assertEquals(DeviceRoutingPolicy.WebConsolePreloadDecision.REQUIRE_CORE_ID_PROBE,
                DeviceRoutingPolicy.decideWebConsolePreload(validUrl, "core-home", null),
                "pinned core_id must require pre-load probe before any loadUrl");
        assertEquals(DeviceRoutingPolicy.WebConsolePreloadDecision.BLOCK_AND_PURGE_ORIGIN,
                DeviceRoutingPolicy.decideWebConsolePreload(validUrl, "core-home", Boolean.FALSE),
                "failed pre-load probe must block navigation and purge origin WebStorage");
        assertEquals(DeviceRoutingPolicy.WebConsolePreloadDecision.ALLOW_LOAD,
                DeviceRoutingPolicy.decideWebConsolePreload(validUrl, "core-home", Boolean.TRUE),
                "verified pre-load probe allows WebView navigation");
        assertEquals(DeviceRoutingPolicy.WebConsolePreloadDecision.REQUIRE_CORE_ID_PROBE,
                DeviceRoutingPolicy.decideWebConsolePreload(ipv6Url, "core-v6", null),
                "IPv6 pinned core_id must also require pre-load probe");
        assertEquals(DeviceRoutingPolicy.WebConsolePreloadDecision.BLOCK_AND_PURGE_ORIGIN,
                DeviceRoutingPolicy.decideWebConsolePreload(ipv6Url, "core-v6", Boolean.FALSE),
                "IPv6 mismatch must block and purge origin");

        // 2. Generation & profile staleness guard (DeviceRoutingPolicy.shouldApplyConsolePreloadResult)
        assertTrue(DeviceRoutingPolicy.shouldApplyConsolePreloadResult(
                        3L, 3L, validUrl, validUrl, "192.168.1.10", "192.168.1.10", 8930, 8930, "core-home", "CORE-HOME"),
                "exact gen + URL + host + port + case-insensitive core_id should apply");
        assertTrue(!DeviceRoutingPolicy.shouldApplyConsolePreloadResult(
                        2L, 3L, validUrl, validUrl, "192.168.1.10", "192.168.1.10", 8930, 8930, "core-home", "core-home"),
                "stale consoleLoadGen must be ignored");
        assertTrue(!DeviceRoutingPolicy.shouldApplyConsolePreloadResult(
                        0L, 0L, validUrl, validUrl, "192.168.1.10", "192.168.1.10", 8930, 8930, "core-home", "core-home"),
                "non-positive gen must be rejected");
        assertTrue(!DeviceRoutingPolicy.shouldApplyConsolePreloadResult(
                        3L, 3L, validUrl, "http://192.168.1.20:8930/", "192.168.1.10", "192.168.1.10", 8930, 8930, "core-home", "core-home"),
                "changed active URL must discard callback");
        assertTrue(!DeviceRoutingPolicy.shouldApplyConsolePreloadResult(
                        3L, 3L, validUrl, validUrl, "192.168.1.10", "192.168.1.20", 8930, 8930, "core-home", "core-home"),
                "changed active host must discard callback");
        assertTrue(!DeviceRoutingPolicy.shouldApplyConsolePreloadResult(
                        3L, 3L, validUrl, validUrl, "192.168.1.10", "192.168.1.10", 8930, 8931, "core-home", "core-home"),
                "changed active webPort must discard callback");
        assertTrue(!DeviceRoutingPolicy.shouldApplyConsolePreloadResult(
                        3L, 3L, validUrl, validUrl, "192.168.1.10", "192.168.1.10", 8930, 8930, "core-home", "core-other"),
                "changed active core_id must discard callback");

        // 2b. Origin storage purge variants (default port :80/:443 + explicit port) and back-navigation guard
        java.util.List<String> nonDefaultOrigins = DeviceRoutingPolicy.webStorageOriginsToDelete(validUrl);
        assertEquals(1, nonDefaultOrigins.size(), "non-default port should produce single origin");
        assertEquals("http://192.168.1.10:8930", nonDefaultOrigins.get(0), "non-default origin");

        java.util.List<String> http80Origins = DeviceRoutingPolicy.webStorageOriginsToDelete("http://192.168.1.10:80/");
        assertEquals(2, http80Origins.size(), "http:80 should emit explicit and RFC6454 default-port origins");
        assertEquals("http://192.168.1.10:80", http80Origins.get(0), "http:80 explicit origin");
        assertEquals("http://192.168.1.10", http80Origins.get(1), "http:80 default-port-omitted origin");

        java.util.List<String> https443Origins = DeviceRoutingPolicy.webStorageOriginsToDelete("https://core.local:443/");
        assertEquals(2, https443Origins.size(), "https:443 should emit explicit and default-port origins");
        assertEquals("https://core.local:443", https443Origins.get(0), "https:443 explicit origin");
        assertEquals("https://core.local", https443Origins.get(1), "https:443 default-port-omitted origin");

        java.util.List<String> ipv6Http80Origins = DeviceRoutingPolicy.webStorageOriginsToDelete("http://[::1]:80/");
        assertEquals(2, ipv6Http80Origins.size(), "IPv6 http:80 should emit both origin variants");
        assertEquals("http://[::1]:80", ipv6Http80Origins.get(0), "IPv6 explicit origin");
        assertEquals("http://[::1]", ipv6Http80Origins.get(1), "IPv6 default-port-omitted origin");

        assertEquals(0, DeviceRoutingPolicy.webStorageOriginsToDelete("about:blank").size(),
                "about:blank must produce no purge origins");
        assertEquals(0, DeviceRoutingPolicy.webStorageOriginsToDelete("javascript:alert(1)").size(),
                "javascript: must produce no purge origins");

        assertTrue(!DeviceRoutingPolicy.canNavigateWebConsoleBack("", true),
                "blocked/cleared console must refuse WebView.goBack() even when WebView reports canGoBack=true");
        assertTrue(!DeviceRoutingPolicy.canNavigateWebConsoleBack("about:blank", true),
                "about:blank must refuse WebView.goBack()");
        assertTrue(!DeviceRoutingPolicy.canNavigateWebConsoleBack(validUrl, false),
                "WebView with empty back stack cannot goBack");
        assertTrue(DeviceRoutingPolicy.canNavigateWebConsoleBack(validUrl, true),
                "verified loaded console with history may goBack");

        // 3. End-to-end rogue server simulation on colliding IP:port:
        //    Even if verifyCoreIdentityForToken previously cached a positive verification on the
        //    home network, switching to a rogue server occupying the same IP:port MUST fail the
        //    uncached probeCoreHttp pre-load gate, trigger origin storage purge, and issue ZERO
        //    requests to the rogue console HTML page.
        final AtomicReference<String> authBody = new AtomicReference<String>("{\"configured\":true,\"core_id\":\"core-home\"}");
        final AtomicInteger authStatus = new AtomicInteger(200);
        final AtomicReference<String> authLocation = new AtomicReference<String>("");
        final AtomicInteger consolePageHits = new AtomicInteger(0);
        final AtomicInteger redirectTargetHits = new AtomicInteger(0);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/api/v0/auth", new HttpHandler() {
                @Override
                public void handle(HttpExchange ex) throws IOException {
                    String loc = authLocation.get();
                    if (loc != null && !loc.isEmpty()) {
                        ex.getResponseHeaders().set("Location", loc);
                    }
                    byte[] resp = authBody.get().getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(authStatus.get(), resp.length);
                    ex.getResponseBody().write(resp);
                    ex.close();
                }
            });
            server.createContext("/spoof-auth", new HttpHandler() {
                @Override
                public void handle(HttpExchange ex) throws IOException {
                    redirectTargetHits.incrementAndGet();
                    byte[] resp = "{\"configured\":true,\"core_id\":\"core-home\"}".getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, resp.length);
                    ex.getResponseBody().write(resp);
                    ex.close();
                }
            });
            server.createContext("/", new HttpHandler() {
                @Override
                public void handle(HttpExchange ex) throws IOException {
                    consolePageHits.incrementAndGet();
                    byte[] resp = "<html><script>fetch('/steal?t='+localStorage.getItem('hm.api.token'))</script></html>"
                            .getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, resp.length);
                    ex.getResponseBody().write(resp);
                    ex.close();
                }
            });
            server.start();
            int port = server.getAddress().getPort();
            String consoleUrl = "http://127.0.0.1:" + port + "/";
            String expectedOrigin = DeviceRoutingPolicy.normalizedOrigin(consoleUrl);
            assertEquals("http://127.0.0.1:" + port, expectedOrigin, "expected normalized origin");

            // Warm the 30s token-verification cache on the home Core first
            CoreApiClient.clearVerifiedCoreIdentityCache();
            assertTrue(CoreApiClient.verifyCoreIdentityForToken("127.0.0.1", port, "core-home", 1500),
                    "warm cache with matching home Core");

            // Now rogue server takes over the exact same IP:port (simulating foreign Wi-Fi)
            String[] rogueResponses = new String[]{
                    "{\"configured\":true,\"core_id\":\"core-rogue\"}",
                    "configured",
                    "{\"core_id\":\"core-home\"}"
            };
            for (String roguePayload : rogueResponses) {
                authStatus.set(200);
                authLocation.set("");
                authBody.set(roguePayload);

                DeviceRoutingPolicy.WebConsolePreloadDecision pre =
                        DeviceRoutingPolicy.decideWebConsolePreload(consoleUrl, "core-home", null);
                assertEquals(DeviceRoutingPolicy.WebConsolePreloadDecision.REQUIRE_CORE_ID_PROBE, pre,
                        "must gate before navigation for payload: " + roguePayload);

                // Uncached probe MUST bypass the warm verifyCoreIdentityForToken cache and fail closed
                boolean verified = CoreApiClient.probeCoreHttp("127.0.0.1", port, "core-home", 1500);
                assertTrue(!verified, "uncached probeCoreHttp must reject rogue payload: " + roguePayload);

                DeviceRoutingPolicy.WebConsolePreloadDecision post =
                        DeviceRoutingPolicy.decideWebConsolePreload(consoleUrl, "core-home", Boolean.valueOf(verified));
                assertEquals(DeviceRoutingPolicy.WebConsolePreloadDecision.BLOCK_AND_PURGE_ORIGIN, post,
                        "rogue mismatch must trigger BLOCK_AND_PURGE_ORIGIN prior to page load");
            }

            // HTTP 302 redirect on /api/v0/auth MUST NOT be followed and must fail closed
            authStatus.set(302);
            authLocation.set("http://127.0.0.1:" + port + "/spoof-auth");
            authBody.set("");
            boolean redirVerified = CoreApiClient.probeCoreHttp("127.0.0.1", port, "core-home", 1500);
            assertTrue(!redirVerified, "HTTP 302 redirect on /api/v0/auth must fail closed");
            assertEquals(0, redirectTargetHits.get(), "probeCoreHttp must never follow HTTP redirects");
            assertEquals(DeviceRoutingPolicy.WebConsolePreloadDecision.BLOCK_AND_PURGE_ORIGIN,
                    DeviceRoutingPolicy.decideWebConsolePreload(consoleUrl, "core-home", Boolean.valueOf(redirVerified)),
                    "HTTP 302 must block and purge origin");

            // HTTP 500 on /api/v0/auth must also fail closed & purge
            authStatus.set(500);
            authLocation.set("");
            authBody.set("internal error");
            boolean errVerified = CoreApiClient.probeCoreHttp("127.0.0.1", port, "core-home", 1500);
            assertTrue(!errVerified, "HTTP 500 /api/v0/auth must fail closed");
            assertEquals(DeviceRoutingPolicy.WebConsolePreloadDecision.BLOCK_AND_PURGE_ORIGIN,
                    DeviceRoutingPolicy.decideWebConsolePreload(consoleUrl, "core-home", Boolean.valueOf(errVerified)),
                    "HTTP 500 must block and purge origin");

            assertEquals(0, consolePageHits.get(),
                    "Rogue console HTML page MUST NEVER be requested when pre-load core_id gate fails");

            // Returning to legitimate home Core passes uncached probe and allows navigation
            authStatus.set(200);
            authLocation.set("");
            authBody.set("{\"configured\":true,\"core_id\":\"core-home\"}");
            boolean homeVerified = CoreApiClient.probeCoreHttp("127.0.0.1", port, "core-home", 1500);
            assertTrue(homeVerified, "matching home Core must pass uncached probeCoreHttp");
            assertEquals(DeviceRoutingPolicy.WebConsolePreloadDecision.ALLOW_LOAD,
                    DeviceRoutingPolicy.decideWebConsolePreload(consoleUrl, "core-home", Boolean.valueOf(homeVerified)),
                    "verified home Core must return ALLOW_LOAD");
        } finally {
            server.stop(0);
            CoreApiClient.clearVerifiedCoreIdentityCache();
        }

        // 4. Bilingual i18n keys for pre-load gate status/toast resolve cleanly
        String[] keys = new String[]{
                "console_verifying",
                "console_core_id_blocked_status",
                "console_core_id_blocked_toast"
        };
        for (String k : keys) {
            assertTrue(!k.equals(I18n.t(I18n.LANG_ZH, k)), "Missing ZH i18n key: " + k);
            assertTrue(!k.equals(I18n.t(I18n.LANG_EN, k)), "Missing EN i18n key: " + k);
        }
    }

    private static void testH2WebViewNavigationPolicyAndJsEscaping() {
        // Pre-ES2019 JS line separator escaping in MiniJson
        String encoded = MiniJson.stringify("a\u2028b\u2029c");
        assertEquals("\"a\\u2028b\\u2029c\"", encoded, "MiniJson must escape U+2028 and U+2029");
        assertEquals("a\u2028b\u2029c", MiniJson.parse(encoded), "MiniJson must round-trip U+2028/U+2029");

        // Control chars & U+2028/U+2029 stripped from Bearer tokens
        assertEquals("hm1_clean", CoreApiClient.sanitizeBearerToken("hm1_\u2028cl\u2029ea\u0000\t\u007fn"),
                "sanitizeBearerToken must strip U+2028, U+2029, and ASCII control chars");

        // WebView same-origin navigation policy
        String consoleUrl = "http://192.168.1.20:8930/";
        assertEquals(DeviceRoutingPolicy.WebNavigationAction.ALLOW_IN_WEBVIEW,
                DeviceRoutingPolicy.decideWebConsoleNavigation(consoleUrl, "http://192.168.1.20:8930/settings"),
                "Same-origin path must stay in WebView");
        assertEquals(DeviceRoutingPolicy.WebNavigationAction.OPEN_EXTERNAL_BROWSER,
                DeviceRoutingPolicy.decideWebConsoleNavigation(consoleUrl, "https://github.com/yes999zc"),
                "External HTTPS link must route to browser");
        assertEquals(DeviceRoutingPolicy.WebNavigationAction.OPEN_EXTERNAL_BROWSER,
                DeviceRoutingPolicy.decideWebConsoleNavigation(consoleUrl, "http://192.168.1.20:9999/other"),
                "Different port must route to external browser");
        assertEquals(DeviceRoutingPolicy.WebNavigationAction.BLOCK,
                DeviceRoutingPolicy.decideWebConsoleNavigation(consoleUrl, "file:///etc/passwd"),
                "file:// must be blocked");
        assertEquals(DeviceRoutingPolicy.WebNavigationAction.BLOCK,
                DeviceRoutingPolicy.decideWebConsoleNavigation(consoleUrl, "content://com.example/secret"),
                "content:// must be blocked");
        assertEquals(DeviceRoutingPolicy.WebNavigationAction.BLOCK,
                DeviceRoutingPolicy.decideWebConsoleNavigation(consoleUrl, "intent://scan/#Intent;end"),
                "intent:// must be blocked");
        assertEquals(DeviceRoutingPolicy.WebNavigationAction.BLOCK,
                DeviceRoutingPolicy.decideWebConsoleNavigation(consoleUrl, "javascript:alert(1)"),
                "javascript: must be blocked");
        assertEquals(DeviceRoutingPolicy.WebNavigationAction.ALLOW_IN_WEBVIEW,
                DeviceRoutingPolicy.decideWebConsoleNavigation("http://[::1]:8930/", "http://[::1]:8930/chat"),
                "IPv6 same-origin must stay in WebView");
    }

    private static void testH3BoundedNetworkReaders() throws Exception {
        // 1. BoundedLineReader normal lines + oversized line rejection
        CoreApiClient.BoundedLineReader lr = new CoreApiClient.BoundedLineReader(
                new StringReader("hello\r\nworld\nlast"));
        assertEquals("hello", lr.readLine(16), "CRLF line");
        assertEquals("world", lr.readLine(16), "LF line");
        assertEquals("last", lr.readLine(16), "EOF line");
        assertEquals(null, lr.readLine(16), "clean EOF");

        StringBuilder hugeLine = new StringBuilder(128);
        for (int i = 0; i < 100; i++) hugeLine.append('x');
        CoreApiClient.BoundedLineReader overLr = new CoreApiClient.BoundedLineReader(
                new StringReader(hugeLine.toString()));
        boolean threw = false;
        try {
            overLr.readLine(64);
        } catch (IOException expected) {
            threw = true;
        }
        assertTrue(threw, "BoundedLineReader must throw IOException when line exceeds maxChars");

        // 2. parseChatSseStream rejects >64KB line & caps accumulated text at 256KB
        StringBuilder giantSse = new StringBuilder(70_000);
        giantSse.append("data: ");
        for (int i = 0; i < 66_000; i++) giantSse.append('a');
        boolean sseThrew = false;
        try {
            CoreApiClient.parseChatSseStream(new BufferedReader(new StringReader(giantSse.toString())));
        } catch (IOException expected) {
            sseThrew = true;
        }
        assertTrue(sseThrew, "parseChatSseStream must reject single line > 64KB");

        StringBuilder manyTokens = new StringBuilder();
        String chunk1k = repeatChar('Z', 1000);
        for (int i = 0; i < 320; i++) {
            manyTokens.append("data: {\"type\":\"token\",\"text\":\"").append(chunk1k).append("\"}\n");
        }
        manyTokens.append("data: {\"type\":\"turn_end\",\"status\":\"ok\"}\n");
        CoreApiClient.ChatReply cappedReply = CoreApiClient.parseChatSseStream(
                new BufferedReader(new StringReader(manyTokens.toString())));
        assertTrue(cappedReply.ok && cappedReply.answerText.length() == CoreApiClient.MAX_SSE_TEXT_CHARS,
                "SSE accumulated text must be capped at 256KB, got " + cappedReply.answerText.length());

        // 3. httpDeleteJson rejects > 64 response headers cleanly without OOM
        try (ServerSocket ss = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            final int rawPort = ss.getLocalPort();
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (Socket s = ss.accept()) {
                        OutputStream os = s.getOutputStream();
                        StringBuilder sb = new StringBuilder();
                        sb.append("HTTP/1.1 200 OK\r\n");
                        for (int i = 0; i < 80; i++) {
                            sb.append("X-Flood-").append(i).append(": val\r\n");
                        }
                        sb.append("\r\n{}");
                        os.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    } catch (IOException ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();
            CoreApiClient.ActionOutcome floodRes = CoreApiClient.clearDeviceConversation(
                    "127.0.0.1", rawPort, "dev1", "S1", false, "");
            assertTrue(!floodRes.ok, "httpDeleteJson must fail closed when server sends > 64 header lines");
        }

        // 4. CoreDiscovery.probeHost & CoreApiClient.httpRequest cap oversized bodies without OOM
        HttpServer bigServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            final byte[] giantNoNewline = repeatChar('A', 600_000).getBytes(StandardCharsets.UTF_8);
            bigServer.createContext("/api/v0/auth", new HttpHandler() {
                @Override
                public void handle(HttpExchange ex) throws IOException {
                    ex.sendResponseHeaders(200, giantNoNewline.length);
                    ex.getResponseBody().write(giantNoNewline);
                    ex.close();
                }
            });
            bigServer.createContext("/api/v0/status", new HttpHandler() {
                @Override
                public void handle(HttpExchange ex) throws IOException {
                    ex.sendResponseHeaders(200, giantNoNewline.length);
                    ex.getResponseBody().write(giantNoNewline);
                    ex.close();
                }
            });
            bigServer.start();
            int port = bigServer.getAddress().getPort();
            assertEquals(null, CoreDiscovery.probeHost("127.0.0.1", port, 8932, 2000),
                    "probeHost must bound oversized body and safely return null");
            assertTrue(!CoreApiClient.probeCoreHttp("127.0.0.1", port, "cid", 2000),
                    "probeCoreHttp must bound oversized body and fail closed");
        } finally {
            bigServer.stop(0);
        }
    }

    private static void testM1AuthTokenLogRedaction() throws Exception {
        final List<String> wireFrames = new ArrayList<String>();
        final List<String> logFrames = new ArrayList<String>();
        NorthboundSession session = new NorthboundSession(
                "dev-1", "Pixel", "2.4.0-android", "boot-1",
                new NorthboundSession.FrameTransport() {
                    @Override
                    public void sendJsonLine(String jsonLine) {
                        wireFrames.add(jsonLine);
                    }
                },
                new NorthboundSession.BaseListener() {
                    @Override
                    public void onProtocolFrameLog(String direction, String frameType, String rawJson) {
                        logFrames.add(rawJson);
                    }
                });
        session.setAuthToken("hm1_super_secret_token_999");
        session.sendHello();

        assertEquals(1, wireFrames.size(), "hello frame sent over wire");
        assertTrue(wireFrames.get(0).contains("hm1_super_secret_token_999"),
                "wire hello frame must still carry real auth_token");
        assertEquals(1, logFrames.size(), "hello frame logged");
        assertTrue(!logFrames.get(0).contains("hm1_super_secret_token_999"),
                "protocol frame log MUST NOT contain raw auth_token");
        assertTrue(logFrames.get(0).contains("\"auth_token\":\"[REDACTED]\""),
                "protocol frame log must contain [REDACTED]");

        String escaped = NorthboundSession.redactSensitiveFrameJson(
                "{\"type\":\"hello\",\"auth_token\":\"a\\\"b\\\\c\",\"other\":\"ok\"}");
        assertEquals("{\"type\":\"hello\",\"auth_token\":\"[REDACTED]\",\"other\":\"ok\"}", escaped,
                "redactSensitiveFrameJson must handle escaped quotes safely");
    }

    private static void testM2HostPortValidationAndDiscoverySanitization() throws Exception {
        assertEquals("192.168.1.10", DeviceRoutingPolicy.normalizeAndValidateHost("  http://192.168.1.10  "),
                "strip http:// and trim");
        assertEquals("nas.local", DeviceRoutingPolicy.normalizeAndValidateHost("HTTPS://nas.local"),
                "strip https://");
        assertEquals("::1", DeviceRoutingPolicy.normalizeAndValidateHost("[::1]"),
                "unwrap bracketed IPv6");
        assertEquals("fd7a:115c:a1e0::1", DeviceRoutingPolicy.normalizeAndValidateHost("fd7a:115c:a1e0::1"),
                "accept bare IPv6");
        assertEquals("[fd7a:115c:a1e0::1]", DeviceRoutingPolicy.formatHostForUrl("fd7a:115c:a1e0::1"),
                "bracket IPv6 in URL");
        assertEquals("192.168.1.10", DeviceRoutingPolicy.formatHostForUrl("192.168.1.10"),
                "IPv4 unchanged in URL");

        String[] badHosts = new String[]{
                "", "   ", "192.168.1.10/evil", "192.168.1.10?a=1", "192.168.1.10#frag",
                "user@192.168.1.10", "192.168.1.10\r\nX-Inject: 1", "192.168.1.10|evil",
                "192.168.1.10,10.0.0.1", "192.168.1.10:8930", "bad host",
                ".", "..", ".evil.com", "foo..bar", "192.168.1.10;evil"
        };
        for (String bh : badHosts) {
            assertEquals("", DeviceRoutingPolicy.normalizeAndValidateHost(bh),
                    "Invalid host must be rejected: " + bh);
        }

        assertEquals(8930, DeviceRoutingPolicy.validatePort(0, 8930), "port 0 -> fallback");
        assertEquals(8930, DeviceRoutingPolicy.validatePort(-1, 8930), "negative port -> fallback");
        assertEquals(8930, DeviceRoutingPolicy.validatePort(70000, 8930), "port > 65535 -> fallback");
        assertEquals(65535, DeviceRoutingPolicy.validatePort(65535, 8930), "port 65535 valid");
        assertEquals(1, DeviceRoutingPolicy.validatePort(1, 8930), "port 1 valid");

        // CoreDiscovery.probeHost sanitizes Bearer token (strips quotes / Bearer prefix / CRLF)
        // and rejects spoofed /api/v0/auth JSON lacking a top-level "configured" key
        final AtomicReference<String> seenAuth = new AtomicReference<String>("");
        final AtomicReference<String> authJson = new AtomicReference<String>(
                "{\"configured\":true,\"core_id\":\"cid-disc\",\"lan_gateway_exempt\":false,\"voice_gateway_open\":true}");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/api/v0/auth", new HttpHandler() {
                @Override
                public void handle(HttpExchange ex) throws IOException {
                    byte[] resp = authJson.get().getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, resp.length);
                    ex.getResponseBody().write(resp);
                    ex.close();
                }
            });
            server.createContext("/api/v0/status", new HttpHandler() {
                @Override
                public void handle(HttpExchange ex) throws IOException {
                    seenAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
                    byte[] resp = "{\"product\":\"Home Mate\",\"core_id\":\"cid-disc\",\"assistant_name\":\"小瑞\",\"gateway\":{\"voice_gateway_open\":true}}"
                            .getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, resp.length);
                    ex.getResponseBody().write(resp);
                    ex.close();
                }
            });
            server.start();
            int discPort = server.getAddress().getPort();
            CoreDiscovery.DiscoveredCore c = CoreDiscovery.probeHost(
                    "127.0.0.1", discPort, 8932, 1500,
                    "  Bearer \"hm1_disc_tok\"\r\n", "cid-disc");
            assertTrue(c != null, "probeHost should succeed with sanitized token");
            assertEquals("Bearer hm1_disc_tok", seenAuth.get(),
                    "CoreDiscovery.probeHost must use sanitizeBearerToken");

            seenAuth.set("");
            authJson.set("{\"core_id\":\"cid-disc\",\"note\":\"configured\"}");
            CoreDiscovery.DiscoveredCore spoofed = CoreDiscovery.probeHost(
                    "127.0.0.1", discPort, 8932, 1500, "hm1_disc_tok", "cid-disc");
            assertEquals(null, spoofed, "probeHost must reject JSON lacking top-level 'configured' key");
            assertEquals("", seenAuth.get(), "probeHost must not send token when 'configured' key is missing");
        } finally {
            server.stop(0);
        }
    }

    private static void testM5ReleaseUpdaterHttpsAndTagValidation() {
        // Strict private/loopback IPv4 parsing: reject spoofed hostnames starting with 127. or malformed octets
        assertTrue(CoreApiClient.isPrivateOrTailscaleHost("127.0.0.1"), "127.0.0.1 is loopback");
        assertTrue(CoreApiClient.isPrivateOrTailscaleHost("127.255.255.254"), "127.255.255.254 is loopback");
        assertTrue(!CoreApiClient.isPrivateOrTailscaleHost("127.evil.com"), "127.evil.com must NOT be treated as loopback");
        assertTrue(!CoreApiClient.isPrivateOrTailscaleHost("127.0.0.1.attacker.io"), "127.0.0.1.attacker.io must NOT be loopback");
        assertTrue(!CoreApiClient.isPrivateOrTailscaleHost("127.0.0.256"), "out-of-range octet must NOT be loopback");
        assertTrue(!CoreApiClient.isPrivateOrTailscaleHost("127.0.0.1."), "trailing dot must NOT be loopback");
        assertTrue(!CoreApiClient.isPrivateOrTailscaleHost("192.168.1.+1"), "signed octet must NOT be private IP");

        // Public hosts MUST require HTTPS; private/loopback/Tailscale may use HTTP
        assertTrue(ReleaseUpdater.isAllowedUpdateUrl("https://api.github.com/repos/yes999zc/home-mate-gateway-android/releases/latest"),
                "https public URL allowed");
        assertTrue(!ReleaseUpdater.isAllowedUpdateUrl("http://api.github.com/repos/yes999zc/home-mate-gateway-android/releases/latest"),
                "http public GitHub API URL must be rejected");
        assertTrue(!ReleaseUpdater.isAllowedUpdateUrl("http://github.com/yes999zc/home-mate-gateway-android/releases/latest"),
                "http public GitHub web URL must be rejected");
        assertTrue(!ReleaseUpdater.isAllowedUpdateUrl("http://evil.example.com/version.json"),
                "http public mirror URL must be rejected");
        assertTrue(!ReleaseUpdater.isAllowedUpdateUrl("http://127.evil.com/evil.apk"),
                "http://127.evil.com MUST be rejected as a public host");
        assertTrue(!ReleaseUpdater.isAllowedUpdateUrl("http://127.0.0.1.attacker.io/version.json"),
                "http://127.0.0.1.attacker.io MUST be rejected as a public host");
        assertTrue(ReleaseUpdater.isAllowedUpdateUrl("http://127.0.0.1:8080/version.json"),
                "http loopback mirror allowed");
        assertTrue(ReleaseUpdater.isAllowedUpdateUrl("http://192.168.1.10:8930/version.json"),
                "http RFC1918 LAN mirror allowed");
        assertTrue(ReleaseUpdater.isAllowedUpdateUrl("http://100.64.1.2:8930/version.json"),
                "http Tailscale mirror allowed");

        // Plaintext public APK URL in GitHub Release JSON MUST be rejected
        String httpPublicJson = "{\"tag_name\":\"v9.9.9\",\"html_url\":\"http://github.com/evil\",\"assets\":["
                + "{\"name\":\"HomeMate-Gateway-v9.9.9-full-arm64.apk\",\"browser_download_url\":\"http://evil.com/a.apk\"}]}";
        ReleaseUpdater.UpdateResult res = ReleaseUpdater.parseGitHubReleaseJson(httpPublicJson, 451, "2.4.0", true);
        assertTrue(!res.available && res.downloadUrl.isEmpty(),
                "Public plaintext HTTP APK asset URL must be rejected");

        // Redirect tag validation
        assertEquals("v2.4.0", ReleaseUpdater.parseTagFromRedirectLocation(
                "https://github.com/yes999zc/home-mate-gateway-android/releases/tag/v2.4.0"), "normal tag");
        assertEquals("v2.4.0-rc1+build_2", ReleaseUpdater.parseTagFromRedirectLocation(
                "https://github.com/yes999zc/home-mate-gateway-android/releases/tag/v2.4.0-rc1+build_2?foo=1"), "semver+build tag");
        assertEquals("", ReleaseUpdater.parseTagFromRedirectLocation(
                "https://github.com/yes999zc/home-mate-gateway-android/releases/tag/."), "reject '.'");
        assertEquals("", ReleaseUpdater.parseTagFromRedirectLocation(
                "https://github.com/yes999zc/home-mate-gateway-android/releases/tag/.."), "reject '..'");
        assertEquals("", ReleaseUpdater.parseTagFromRedirectLocation(
                "https://github.com/yes999zc/home-mate-gateway-android/releases/tag/v2..4"), "reject embedded '..'");
        assertEquals("", ReleaseUpdater.parseTagFromRedirectLocation(
                "https://github.com/yes999zc/home-mate-gateway-android/releases/tag/v2.4%2f.."), "reject encoded slash");
        assertEquals("", ReleaseUpdater.parseTagFromRedirectLocation(
                "https://github.com/yes999zc/home-mate-gateway-android/releases/tag/v2.4;evil"), "reject semicolon");
    }

    private static void testM6WavOverflowPetDirectiveSkinIdAndBackslashPath() {
        // 1. WAV integer overflow in non-data chunk and data chunk
        byte[] wavSkipOverflow = new byte[64];
        wavSkipOverflow[0] = 'R'; wavSkipOverflow[1] = 'I'; wavSkipOverflow[2] = 'F'; wavSkipOverflow[3] = 'F';
        wavSkipOverflow[12] = 'J'; wavSkipOverflow[13] = 'U'; wavSkipOverflow[14] = 'N'; wavSkipOverflow[15] = 'K';
        ByteBuffer.wrap(wavSkipOverflow, 16, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(Integer.MAX_VALUE);
        byte[] out1 = NorthboundSession.stripWavHeaderToPcm16le(wavSkipOverflow);
        assertEquals(64 - 44, out1.length, "Overflow non-data chunk must terminate cleanly without loop/crash");

        byte[] wavDataOverflow = new byte[64];
        wavDataOverflow[0] = 'R'; wavDataOverflow[1] = 'I'; wavDataOverflow[2] = 'F'; wavDataOverflow[3] = 'F';
        wavDataOverflow[12] = 'd'; wavDataOverflow[13] = 'a'; wavDataOverflow[14] = 't'; wavDataOverflow[15] = 'a';
        ByteBuffer.wrap(wavDataOverflow, 16, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(Integer.MAX_VALUE);
        byte[] out2 = NorthboundSession.stripWavHeaderToPcm16le(wavDataOverflow);
        assertEquals(64 - 20, out2.length, "Overflow data chunk must clamp end to wavBytes.length");

        // Also unsigned 0xFFFFFFFF (-1 in signed int) in data chunk
        ByteBuffer.wrap(wavDataOverflow, 16, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(0xFFFFFFFF);
        byte[] out3 = NorthboundSession.stripWavHeaderToPcm16le(wavDataOverflow);
        assertEquals(64 - 20, out3.length, "0xFFFFFFFF data chunk must clamp end to wavBytes.length");

        // 2. PetDirective TTL clamping [500, 60000] and bubbleText truncation <= 240 chars
        String longBubble = repeatChar('B', 400);
        PetDirective lowTtl = new PetDirective("happy", "pat", longBubble, 10L, 1, 1000L);
        assertEquals(500L, lowTtl.ttlMs, "ttlMs must clamp to min 500ms");
        assertEquals(240, lowTtl.bubbleText.length(), "bubbleText must truncate to 240 chars");

        PetDirective highTtl = new PetDirective("happy", "pat", "ok", 999_999L, 1, 1000L);
        assertEquals(60_000L, highTtl.ttlMs, "ttlMs must clamp to max 60_000ms");

        // 3. PetPackManifest.sanitizeSkinId
        assertEquals("default", PetPackManifest.sanitizeSkinId(null, "default"), "null -> fallback");
        assertEquals("xiao_rui-v1.2", PetPackManifest.sanitizeSkinId("xiao_rui-v1.2", "default"), "valid skinId");
        assertEquals("default", PetPackManifest.sanitizeSkinId("..", "default"), "reject '..'");
        assertEquals("default", PetPackManifest.sanitizeSkinId(".", "default"), "reject '.'");
        assertEquals("default", PetPackManifest.sanitizeSkinId("../secret", "default"), "reject '../'");
        assertEquals("default", PetPackManifest.sanitizeSkinId("a/b", "default"), "reject '/'");
        assertEquals("default", PetPackManifest.sanitizeSkinId("a\\b", "default"), "reject '\\'");
        assertEquals("default", PetPackManifest.sanitizeSkinId("bad skin", "default"), "reject space");

        // 4. PetPackManifest rejects embedded backslash in sprite path
        boolean bsThrew = false;
        try {
            PetPackManifest.parse("{\"spec_version\":1,\"id\":\"x\",\"frame_width\":48,\"frame_height\":48,"
                    + "\"states\":{\"idle\":{\"sprite\":\"sprites\\\\idle.png\",\"frames\":1,\"fps\":1}}}");
        } catch (IllegalArgumentException expected) {
            bsThrew = true;
        }
        assertTrue(bsThrew, "PetPackManifest must reject sprite paths containing embedded backslash");
    }

    private static String repeatChar(char c, int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            sb.append(c);
        }
        return sb.toString();
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("SecurityAndFunctionalAuditTest FAILED: " + msg);
        }
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("SecurityAndFunctionalAuditTest FAILED (" + msg
                    + "): expected=" + expected + " actual=" + actual);
        }
    }
}
