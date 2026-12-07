// SPDX-License-Identifier: AGPL-3.0-only OR Apache-2.0

package homes.mymate.gateway.protocol;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure Home Mate Northbound Protocol v2 wire constants, capability vocabulary, and JSON frame
 * map builders. Contains no session state, sockets, or runtime hardware/audio/OTA logic.
 */
public final class NorthboundFrames {

    public static final int PROTOCOL_V2 = 2;
    public static final int MIN_PROTOCOL = 0;
    public static final String GATEWAY_VERSION = "2.6.4";
    public static final String GATEWAY_NAME = "home-mate-gateway-android " + GATEWAY_VERSION;
    public static final String PROFILE_VERSION = "android-v2";
    public static final String AUDIO_PROFILE = "android_farfield_v1";

    private NorthboundFrames() {
    }

    public static List<String> getDeviceCapabilities() {
        return getDeviceCapabilities(false);
    }

    public static List<String> getDeviceCapabilities(boolean bluetoothSinkSupported) {
        return getDeviceCapabilities(bluetoothSinkSupported, false);
    }

    public static List<String> getDeviceCapabilities(boolean bluetoothSinkSupported, boolean gatewayVad) {
        return getDeviceCapabilities(bluetoothSinkSupported, gatewayVad, false);
    }

    public static List<String> getDeviceCapabilities(
            boolean bluetoothSinkSupported,
            boolean gatewayVad,
            boolean otaSelfInstall) {
        List<String> caps = new ArrayList<String>(Arrays.asList(
                "audio_in",
                "mic_input",
                "audio_out",
                "play_stream",
                "button",
                "led",
                "volume",
                "volume_control",
                "remote_mute",
                "kws_reconfigure",
                "kws_intents",
                "config_apply_v2",
                "config_block_kws",
                "config_block_duplex",
                // Contract v2: this device parses config_apply(block=audio_eq) and answers with
                // a receipt whose active_values say what really renders (AudioEqPolicy).
                "config_block_audio_eq"
        ));
        if (bluetoothSinkSupported) {
            caps.add("bluetooth_sink");
        }
        // Additive, only when the gateway VAD engine is verified and published: Core needs no
        // flag to CONSUME vad_speech, the capability lets a console distinguish "declared but
        // not yet seen" from "unsupported".
        if (gatewayVad) {
            caps.add("gateway_vad");
        }
        // Additive, only when the OTA self-install manager is attached: Core gates ota_upgrade
        // on this so non-R1 paths (browser download page) stay distinguishable.
        if (otaSelfInstall) {
            caps.add("ota_self_install");
        }
        return caps;
    }

    public static String computeCapabilityFingerprint(List<String> caps) {
        List<String> sorted = new ArrayList<String>(caps != null ? caps : getDeviceCapabilities());
        Collections.sort(sorted);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(sorted.get(i));
        }
        return fnv1a64Hex(sb.toString());
    }

    public static boolean isBackoffRejectReason(String reason) {
        if (reason == null) {
            return false;
        }
        String r = reason.trim().toLowerCase(Locale.US);
        return "unauthorized".equals(r)
                || "device_id_reserved".equals(r)
                || r.startsWith("protocol_no_intersection");
    }

    public static String redactSensitiveFrameJson(String rawJson) {
        if (rawJson == null || rawJson.isEmpty()) {
            return "";
        }
        if (!rawJson.contains("\"auth_token\"")) {
            return rawJson;
        }
        return rawJson.replaceAll(
                "\"auth_token\"\\s*:\\s*\"(?:\\\\.|[^\"\\\\])*\"",
                "\"auth_token\":\"[REDACTED]\"");
    }

    public static String fnv1a64Hex(String input) {
        long hash = 0xcbf29ce484222325L;
        byte[] bytes = (input != null ? input : "").getBytes(StandardCharsets.UTF_8);
        for (byte b : bytes) {
            hash ^= (b & 0xffL);
            hash *= 0x100000001b3L;
        }
        return String.format(Locale.US, "%016x", hash);
    }

    public static String computeBlockHash(String blockName, Map<String, Object> values) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            String canonical = blockName + ":" + MiniJson.stringify(values);
            byte[] digest = md.digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format(Locale.US, "%02x", digest[i] & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(MiniJson.stringify(values).hashCode());
        }
    }

    public static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    /**
     * Builds an exact {@code hm-core} {@code InputOrigin::Audio} JSON map matching
     * {@code crates/hm-core/src/gateway/frames.rs}.
     */
    public static Map<String, Object> buildAudioOrigin(
            String captureEpoch,
            String ticket,
            String inputId,
            long startSample,
            long endSample) {
        Map<String, Object> origin = new LinkedHashMap<String, Object>();
        origin.put("kind", "audio");
        origin.put("capture_epoch", captureEpoch);
        origin.put("ticket", ticket);
        origin.put("input_id", inputId);
        origin.put("start_sample", Long.valueOf(startSample));
        origin.put("end_sample", Long.valueOf(endSample));
        return origin;
    }

    /**
     * Builds an exact {@code hm-core} {@code InputOrigin::Leased} wrapping
     * {@code InputOrigin::Audio} matching {@code crates/hm-core/src/gateway/frames.rs}.
     */
    public static Map<String, Object> buildLeasedAudioOrigin(
            String lease,
            String captureEpoch,
            String ticket,
            String inputId,
            long startSample,
            long endSample) {
        Map<String, Object> leased = new LinkedHashMap<String, Object>();
        leased.put("kind", "leased");
        leased.put("lease", lease);
        leased.put("origin", buildAudioOrigin(captureEpoch, ticket, inputId, startSample, endSample));
        return leased;
    }

    public static Map<String, Object> buildPlaybackOverlap(
            String playId,
            String captureEpoch,
            String ticket,
            long startSample,
            long endSample) {
        Map<String, Object> overlap = new LinkedHashMap<String, Object>();
        overlap.put("play_id", playId);
        overlap.put("capture_epoch", captureEpoch);
        overlap.put("ticket", ticket);
        overlap.put("start_sample", Long.valueOf(startSample));
        overlap.put("end_sample", Long.valueOf(endSample));
        return overlap;
    }

    public static Map<String, Object> buildHelloFrame(
            Integer gatewayVersionCode,
            int aecTailMs,
            String authToken,
            String deviceId,
            String deviceModel,
            String firmwareVersion,
            List<String> capabilities,
            Map<String, Object> vadFacts) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("type", "hello");
        frame.put("protocol", Integer.valueOf(PROTOCOL_V2));
        frame.put("min_protocol", Integer.valueOf(MIN_PROTOCOL));
        frame.put("supported_versions", Arrays.asList(Integer.valueOf(0), Integer.valueOf(2)));
        frame.put("gateway", GATEWAY_NAME);
        frame.put("gateway_version", GATEWAY_VERSION);
        if (gatewayVersionCode != null) {
            frame.put("gateway_version_code", gatewayVersionCode);
        }
        frame.put("aec_tail_ms", Integer.valueOf(aecTailMs));
        frame.put("profile_version", PROFILE_VERSION);
        if (authToken != null && !authToken.isEmpty()) {
            frame.put("auth_token", authToken);
        }

        Map<String, Object> dev = new LinkedHashMap<String, Object>();
        dev.put("stable_id", deviceId);
        dev.put("model", deviceModel);
        dev.put("firmware", firmwareVersion);
        dev.put("capabilities", new ArrayList<String>(capabilities));
        dev.put("audio_profile", AUDIO_PROFILE);
        if (vadFacts != null) {
            dev.put("vad", vadFacts);
        }

        List<Object> devices = new ArrayList<Object>(1);
        devices.add(dev);
        frame.put("devices", devices);
        return frame;
    }

    public static Map<String, Object> buildMicReportFrame(String deviceId, boolean active) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("type", "mic_report");
        frame.put("device", deviceId);
        frame.put("active", Boolean.valueOf(active));
        frame.put("layout", "mono");
        frame.put("sample_rate", Integer.valueOf(16000));
        frame.put("channels", Integer.valueOf(1));
        return frame;
    }

    public static Map<String, Object> buildModeReportFrame(String deviceId, String mode) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("type", "mode_report");
        frame.put("device", deviceId);

        Map<String, Object> duplex = new LinkedHashMap<String, Object>();
        duplex.put("capability", "full");
        duplex.put("requested", mode);
        duplex.put("negotiated", mode);
        duplex.put("effective", mode);
        frame.put("duplex", duplex);

        Map<String, Object> aec = new LinkedHashMap<String, Object>();
        aec.put("owner", "device");
        aec.put("reference", "voice_communication");
        frame.put("aec", aec);
        return frame;
    }

    public static Map<String, Object> buildMuteStateFrame(
            String deviceId,
            long tsMs,
            long seq,
            boolean muted,
            String source,
            String taskId) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("type", "mute_state");
        frame.put("device", deviceId);
        frame.put("ts", Long.valueOf(tsMs));
        frame.put("seq", Long.valueOf(seq));
        frame.put("muted", Boolean.valueOf(muted));
        frame.put("source", source != null ? source : "user");
        if (taskId != null) {
            frame.put("task_id", taskId);
        }
        return frame;
    }

    public static Map<String, Object> buildBluetoothStateFrame(
            String deviceId,
            long tsMs,
            long seq,
            boolean enabled,
            boolean connected,
            String peerName,
            boolean discoverable,
            String source,
            String taskId) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("type", "bluetooth_state");
        frame.put("device", deviceId);
        frame.put("ts", Long.valueOf(tsMs));
        frame.put("seq", Long.valueOf(seq));
        frame.put("enabled", Boolean.valueOf(enabled));
        frame.put("connected", Boolean.valueOf(connected));
        frame.put("peer_name", peerName != null ? peerName : "");
        frame.put("discoverable", Boolean.valueOf(discoverable));
        frame.put("source", source != null ? source : "hardware");
        if (taskId != null) {
            frame.put("task_id", taskId);
        }
        return frame;
    }

    public static Map<String, Object> buildVolumeReceiptFrame(
            String deviceId,
            String taskId,
            double effectiveVolume,
            String stage) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("type", "volume_receipt");
        frame.put("task_id", taskId);
        frame.put("effective", Double.valueOf(effectiveVolume));
        frame.put("unit", "linear");
        frame.put("stage", stage);
        frame.put("device", deviceId);
        return frame;
    }

    public static Map<String, Object> buildPlayReceiptFrame(
            String taskId,
            String stage,
            String detail,
            long tsMs) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("type", "play_receipt");
        frame.put("task_id", taskId);
        frame.put("stage", stage);
        if (detail != null) {
            frame.put("detail", detail);
        }
        frame.put("ts", Long.valueOf(tsMs));
        return frame;
    }

    public static Map<String, Object> buildPlayFinishedFrame(
            String deviceId,
            String taskId,
            long playedMs,
            String progressBasis,
            long tsMs) {
        String basis = ("written".equals(progressBasis) || "hw_delay".equals(progressBasis))
                ? progressBasis : "written";
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("type", "play_finished");
        frame.put("device", deviceId);
        frame.put("task_id", taskId);
        frame.put("played_ms", Long.valueOf(playedMs));
        frame.put("consumed_ms", Long.valueOf(playedMs));
        frame.put("progress_basis", basis);
        frame.put("ts", Long.valueOf(tsMs));
        return frame;
    }

    public static Map<String, Object> buildStopReceiptFrame(
            String taskId,
            String stage,
            long playedMs,
            long consumedMs,
            String basis,
            String detail) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("type", "stop_receipt");
        frame.put("task_id", taskId != null ? taskId : "stop:0");
        frame.put("stage", stage);
        frame.put("played_ms", Long.valueOf(playedMs));
        frame.put("consumed_ms", Long.valueOf(consumedMs));
        frame.put("progress_basis", basis != null ? basis : "hw_delay");
        if (detail != null) {
            frame.put("detail", detail);
        }
        return frame;
    }

    public static Map<String, Object> buildStopReceiptUnknownFrame(String taskId, String detail) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("type", "stop_receipt");
        frame.put("task_id", taskId != null ? taskId : "stop:0");
        frame.put("stage", "unknown");
        frame.put("detail", detail != null ? detail : "not_found");
        return frame;
    }

    public static Map<String, Object> buildKwsDeployReceiptFrame(
            String deviceId,
            boolean accepted,
            String hash,
            int keywordCount,
            String detail,
            int localExitCount,
            String intentsHash,
            double threshold,
            double score) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("type", "kws_deploy_receipt");
        frame.put("device", deviceId);
        frame.put("accepted", Boolean.valueOf(accepted));
        frame.put("hash", hash);
        frame.put("keywords", Integer.valueOf(keywordCount));
        frame.put("detail", detail);
        frame.put("local_exit", Integer.valueOf(localExitCount));
        frame.put("intents_hash", intentsHash != null ? intentsHash : "");
        frame.put("threshold", Double.valueOf(threshold));
        frame.put("score", Double.valueOf(score));
        return frame;
    }

    public static Map<String, Object> buildOtaProgressFrame(
            String stage,
            Long percent,
            String error,
            Long versionCode) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("type", "ota_progress");
        frame.put("stage", stage);
        frame.put("percent", percent);
        frame.put("error", error);
        frame.put("version_code", versionCode);
        return frame;
    }

    public static Map<String, Object> buildKwsReportFrame(
            String deviceId,
            String state,
            String detail,
            String loadedHash,
            long loadedMs,
            int localExit,
            double threshold,
            double score,
            Long detections,
            Long restarts) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("type", "kws_report");
        frame.put("device", deviceId);
        frame.put("state", state);
        frame.put("detail", detail);
        frame.put("loaded_hash", loadedHash);
        frame.put("loaded_ms", Long.valueOf(loadedMs));
        frame.put("local_exit", Integer.valueOf(localExit));
        frame.put("threshold", Double.valueOf(threshold));
        frame.put("score", Double.valueOf(score));
        if (detections != null) {
            frame.put("detections", detections);
        }
        if (restarts != null) {
            frame.put("restarts", restarts);
        }
        return frame;
    }

    public static Map<String, Object> buildEchoHealthFrame(
            String deviceId,
            String effectiveHealth,
            long degradedMs,
            String effectiveReason) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("type", "echo_health");
        frame.put("device", deviceId);
        frame.put("health", effectiveHealth);
        frame.put("degraded_ms", Long.valueOf(Math.max(0L, degradedMs)));
        frame.put("reason", effectiveReason);
        return frame;
    }

    public static Map<String, Object> buildAudioChunkFrame(
            String deviceId,
            Map<String, Object> origin,
            long tsMs,
            long seq,
            String pcmB64,
            Boolean echoGated,
            Boolean vadSpeech) {
        Map<String, Object> chunkFrame = new LinkedHashMap<String, Object>();
        chunkFrame.put("type", "audio_chunk");
        chunkFrame.put("device", deviceId);
        if (origin != null) {
            chunkFrame.put("origin", origin);
        }
        chunkFrame.put("ts", Long.valueOf(tsMs));
        chunkFrame.put("seq", Long.valueOf(seq));
        chunkFrame.put("pcm_b64", pcmB64);
        chunkFrame.put("format", "s16le");
        chunkFrame.put("sample_rate", Integer.valueOf(16000));
        chunkFrame.put("channels", Integer.valueOf(1));
        chunkFrame.put("layout", "mono");
        if (echoGated != null) {
            chunkFrame.put("echo_gated", echoGated);
        }
        if (vadSpeech != null) {
            chunkFrame.put("vad_speech", vadSpeech);
        }
        return chunkFrame;
    }

    public static Map<String, Object> buildNearEndPresenceFrame(
            String deviceId,
            long tsMs,
            long durationMs,
            double rmsDbfs,
            double noiseFloorDbfs,
            double snrDb,
            boolean clipped,
            String echoHealth) {
        Map<String, Object> presenceFrame = new LinkedHashMap<String, Object>();
        presenceFrame.put("type", "near_end_presence");
        presenceFrame.put("device", deviceId);
        presenceFrame.put("ts_ms", Long.valueOf(tsMs));
        presenceFrame.put("duration_ms", Long.valueOf(durationMs));
        presenceFrame.put("rms_dbfs", Double.valueOf(round2(rmsDbfs)));
        presenceFrame.put("noise_floor_dbfs", Double.valueOf(round2(noiseFloorDbfs)));
        presenceFrame.put("snr_db", Double.valueOf(round2(snrDb)));
        presenceFrame.put("clipped", Boolean.valueOf(clipped));
        presenceFrame.put("echo_health", echoHealth);
        presenceFrame.put("profile_version", PROFILE_VERSION);
        return presenceFrame;
    }

    public static Map<String, Object> buildWakeFrame(String deviceId, long tsMs, long seq) {
        Map<String, Object> wakeFrame = new LinkedHashMap<String, Object>();
        wakeFrame.put("type", "wake");
        wakeFrame.put("device", deviceId);
        wakeFrame.put("ts", Long.valueOf(tsMs));
        wakeFrame.put("seq", Long.valueOf(seq));
        return wakeFrame;
    }

    public static Map<String, Object> buildKeywordFrame(
            String deviceId,
            Map<String, Object> origin,
            long tsMs,
            long seq,
            String keyword,
            long fedMs,
            boolean selfHeard,
            double rmsDbfs,
            long lagMs,
            String tier,
            String wireClass,
            long wakeDurMs,
            long maxGapMs,
            Boolean l2Passed) {
        Map<String, Object> kwFrame = new LinkedHashMap<String, Object>();
        kwFrame.put("type", "keyword");
        kwFrame.put("device", deviceId);
        if (origin != null) {
            kwFrame.put("origin", origin);
        }
        kwFrame.put("ts", Long.valueOf(tsMs));
        kwFrame.put("seq", Long.valueOf(seq));
        kwFrame.put("keyword", keyword);
        if (fedMs > 0) {
            kwFrame.put("fed_ms", Long.valueOf(fedMs));
        }
        kwFrame.put("self_heard", Boolean.valueOf(selfHeard));
        kwFrame.put("rms_dbfs", Double.valueOf(round2(rmsDbfs)));
        kwFrame.put("lag_ms", Long.valueOf(Math.max(0L, lagMs)));
        if (tier != null && !tier.isEmpty()) {
            kwFrame.put("kws_tier", tier);
        }
        if (wireClass != null && !wireClass.isEmpty()) {
            kwFrame.put("class", wireClass);
        }
        if (wakeDurMs > 0) {
            kwFrame.put("wake_dur_ms", Long.valueOf(wakeDurMs));
        }
        if (maxGapMs > 0) {
            kwFrame.put("max_gap_ms", Long.valueOf(maxGapMs));
        }
        if (l2Passed != null) {
            kwFrame.put("l2_passed", l2Passed);
        }
        return kwFrame;
    }

    public static Map<String, Object> buildStoppedLocallyFrame(
            String deviceId,
            String taskId,
            String reason,
            long playedMs,
            long latencyMs,
            long tsMs) {
        Map<String, Object> stoppedFrame = new LinkedHashMap<String, Object>();
        stoppedFrame.put("type", "stopped_locally");
        stoppedFrame.put("device", deviceId);
        stoppedFrame.put("task_id", taskId);
        stoppedFrame.put("reason", reason);
        stoppedFrame.put("played_ms", Long.valueOf(playedMs));
        stoppedFrame.put("latency_ms", Long.valueOf(Math.max(1L, latencyMs)));
        stoppedFrame.put("ahead_ms", Long.valueOf(0L));
        stoppedFrame.put("ts", Long.valueOf(tsMs));
        return stoppedFrame;
    }

    public static Map<String, Object> buildBargeInFrame(
            String deviceId,
            long tsMs,
            long seq,
            String pcmB64,
            double corr,
            double energyDb,
            double refDb,
            double residualDb,
            boolean refLocked) {
        Map<String, Object> bargeFrame = new LinkedHashMap<String, Object>();
        bargeFrame.put("type", "barge_in");
        bargeFrame.put("device", deviceId);
        bargeFrame.put("ts", Long.valueOf(tsMs));
        bargeFrame.put("seq", Long.valueOf(seq));
        bargeFrame.put("pcm_b64", pcmB64);
        bargeFrame.put("sample_rate", Integer.valueOf(16000));
        bargeFrame.put("channels", Integer.valueOf(1));
        bargeFrame.put("corr", Double.valueOf(round2(corr)));
        bargeFrame.put("energy_db", Double.valueOf(round2(energyDb)));
        bargeFrame.put("ref_db", Double.valueOf(round2(refDb)));
        bargeFrame.put("residual_db", Double.valueOf(round2(residualDb)));
        bargeFrame.put("ref_locked", Boolean.valueOf(refLocked));
        return bargeFrame;
    }

    public static Map<String, Object> buildLocalExitFlushedFrame(
            String deviceId,
            String keyword,
            long tsMs,
            long latencyMs,
            List<String> channels) {
        Map<String, Object> exitFrame = new LinkedHashMap<String, Object>();
        exitFrame.put("type", "local_exit_flushed");
        exitFrame.put("device", deviceId);
        exitFrame.put("keyword", keyword);
        exitFrame.put("ts", Long.valueOf(tsMs));
        exitFrame.put("latency_ms", Long.valueOf(Math.max(1L, latencyMs)));
        exitFrame.put("channels", channels);
        return exitFrame;
    }

    public static Map<String, Object> buildButtonFrame(
            String deviceId,
            long tsMs,
            long seq,
            String action) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("type", "button");
        frame.put("device", deviceId);
        frame.put("ts", Long.valueOf(tsMs));
        frame.put("seq", Long.valueOf(seq));
        frame.put("action", action);
        return frame;
    }

    public static Map<String, Object> buildUtteranceFrame(
            String deviceId,
            long tsMs,
            long seq,
            String source,
            String text) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("type", "utterance");
        frame.put("device", deviceId);
        frame.put("ts", Long.valueOf(tsMs));
        frame.put("seq", Long.valueOf(seq));
        frame.put("source", source != null ? source : "android_ui");
        frame.put("text", text);
        return frame;
    }

    public static Map<String, Object> buildConfigValidatedFrame(
            String requestId,
            String deviceId,
            String block,
            int schemaVersion,
            String blockHash,
            boolean supported,
            List<String> blockers,
            boolean fenceFailed,
            String gatewayBootId,
            long stateRevision,
            String capabilityFingerprint,
            long tsMs) {
        Map<String, Object> resp = new LinkedHashMap<String, Object>();
        resp.put("type", "config_validated");
        resp.put("request_id", requestId);
        resp.put("device", deviceId);
        resp.put("block", block);
        resp.put("schema_version", Integer.valueOf(schemaVersion));
        resp.put("block_hash", blockHash);
        resp.put("ok", Boolean.valueOf(supported && blockers.isEmpty()));
        resp.put("supported", Boolean.valueOf(supported));
        resp.put("blockers", blockers);
        resp.put("state", !supported ? "unsupported" : (blockers.isEmpty() ? "validated" : "failed"));
        if (supported && !blockers.isEmpty()) {
            resp.put("retryable", Boolean.valueOf(fenceFailed));
        }
        resp.put("gateway_boot_id", gatewayBootId);
        resp.put("state_revision", Long.valueOf(stateRevision));
        resp.put("capability_fingerprint", capabilityFingerprint);
        resp.put("ts", Long.valueOf(tsMs));
        return resp;
    }

    public static Map<String, Object> buildConfigReceiptFrame(
            String deviceId,
            String coreNodeId,
            long dataEpoch,
            String applicationId,
            String operationId,
            long desiredRevision,
            long blockGen,
            String block,
            int schemaVersion,
            String hash,
            String overallStatus,
            String overallErrorCode,
            Map<String, Object> evidence,
            boolean fenceFailed,
            boolean overallFailed,
            String gatewayBootId,
            long stateRevision,
            String persistedOrActiveHash,
            Map<String, Object> activeMap,
            long tsMs) {
        Map<String, Object> receipt = new LinkedHashMap<String, Object>();
        receipt.put("type", "config_receipt");
        receipt.put("device", deviceId);
        receipt.put("core_node_id", coreNodeId);
        receipt.put("data_epoch", Long.valueOf(dataEpoch));
        receipt.put("application_id", applicationId);
        receipt.put("operation_id", operationId);
        receipt.put("desired_revision", Long.valueOf(desiredRevision));
        receipt.put("block_generation", Long.valueOf(blockGen));
        receipt.put("block", block);
        receipt.put("schema_version", Integer.valueOf(schemaVersion));
        receipt.put("block_hash", hash);
        receipt.put("status", overallStatus);
        if (overallErrorCode != null) {
            receipt.put("error_code", overallErrorCode);
        }
        if (evidence != null) {
            receipt.put("evidence", evidence);
        }
        if (fenceFailed) {
            receipt.put("retryable", Boolean.TRUE);
        } else if (overallFailed) {
            receipt.put("retryable", Boolean.FALSE);
        }
        receipt.put("gateway_boot_id", gatewayBootId);
        receipt.put("state_revision", Long.valueOf(stateRevision));
        if (persistedOrActiveHash != null && !persistedOrActiveHash.isEmpty()) {
            receipt.put("persisted_hash", persistedOrActiveHash);
            receipt.put("active_hash", persistedOrActiveHash);
        }
        receipt.put("active_values", activeMap);
        receipt.put("ts", Long.valueOf(tsMs));
        return receipt;
    }

    public static Map<String, Object> buildConfigStateFrame(
            String requestId,
            String deviceId,
            String gatewayBootId,
            long stateRevision,
            List<String> caps,
            List<Object> blocksList,
            long tsMs) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("type", "config_state");
        if (requestId != null && !requestId.trim().isEmpty()) {
            frame.put("request_id", requestId.trim());
        }
        frame.put("device", deviceId);
        frame.put("gateway_boot_id", gatewayBootId);
        frame.put("state_revision", Long.valueOf(stateRevision));
        frame.put("capability_fingerprint", computeCapabilityFingerprint(caps));
        frame.put("capabilities", new ArrayList<String>(caps));

        Map<String, Object> blockSchemas = new LinkedHashMap<String, Object>();
        blockSchemas.put("kws", Integer.valueOf(1));
        blockSchemas.put("duplex", Integer.valueOf(1));
        frame.put("block_schemas", blockSchemas);

        Map<String, Object> bounds = new LinkedHashMap<String, Object>();
        Map<String, Object> kwsBounds = new LinkedHashMap<String, Object>();
        kwsBounds.put("threshold", Arrays.asList(Double.valueOf(0.0), Double.valueOf(1.0)));
        kwsBounds.put("score", Arrays.asList(Double.valueOf(0.0), Double.valueOf(20.0)));
        bounds.put("kws", kwsBounds);
        Map<String, Object> duplexBounds = new LinkedHashMap<String, Object>();
        duplexBounds.put("modes", Arrays.asList("half", "full"));
        bounds.put("duplex", duplexBounds);
        frame.put("bounds", bounds);

        frame.put("blocks", blocksList);
        frame.put("ts", Long.valueOf(tsMs));
        return frame;
    }
}
