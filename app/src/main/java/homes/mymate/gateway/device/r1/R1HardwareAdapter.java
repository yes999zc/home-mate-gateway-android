// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.device.r1;

import android.content.Context;
import android.util.Log;

import homes.mymate.gateway.HardwareAdapter;
import homes.mymate.gateway.protocol.NorthboundSession;

/**
 * Isolated Phicomm R1 Hardware Adapter ({@code homes.mymate.gateway.device.r1}).
 *
 * Composes:
 * - {@link R1MsgCenterBus}: reflection bridge to stock R1 {@code msgcenter} Binder
 * - {@link R1LightController}: voice-state LED ring + stock ambient & audio-reactive lighting
 * - {@link R1ExternalMediaController}: stock Bluetooth 4.2 A2DP Sink + DLNA + AirPlay via EchoService
 * - {@link R1AudioEqController}: stock DSP sound effect + 5-band Equalizer & BassBoost presets
 * - Physical top-button event subscription ({@code DOMAIN_KEY_EVENT = 256})
 */
public final class R1HardwareAdapter implements HardwareAdapter {

    private static final String TAG = "HomeMateR1Adapter";

    private final R1MsgCenterBus bus = new R1MsgCenterBus();
    private final R1LightController lightController = new R1LightController(bus);
    private final R1ExternalMediaController externalMedia = new R1ExternalMediaController(bus);
    private final R1AudioEqController audioEq = new R1AudioEqController(bus);

    private volatile Context appContext;
    private volatile ActionCallback actionCallback;
    private volatile boolean attached = false;

    public R1HardwareAdapter() {
    }

    @Override
    public String getAdapterName() {
        if (!isSpecializedHardwareDetected()) {
            return "Phicomm-R1 (unavailable)";
        }
        String lightMode = lightController.isSysfsWritable() ? "msgcenter+sysfs" : "msgcenter";
        return "Phicomm-R1 (" + lightMode + " · BT/DLNA/AirPlay)";
    }

    @Override
    public boolean isSpecializedHardwareDetected() {
        return attached && bus.isAvailable();
    }

    @Override
    public void attach() {
        attach(null, null, true, true, true, R1LightingMath.DEFAULT_LUMA_GAIN,
                R1LightingMath.DEFAULT_CHROMA_GAIN, R1LightingMath.DEFAULT_AMBIENT_COLOR_RGB,
                R1LightingMath.EqPreset.FLAT.id, true);
    }

    @Override
    public void attach(
            Context context,
            ActionCallback callback,
            boolean ambientLightEnabled,
            boolean audioReactiveEnabled,
            boolean stockSoundEffectEnabled,
            int ambientLuma,
            int ambientChroma,
            int ambientColorRgb,
            String eqPresetId,
            boolean externalMediaStandby) {
        this.appContext = context != null ? context.getApplicationContext() : null;
        this.actionCallback = callback;

        if (!bus.attach(this.appContext)) {
            this.attached = false;
            return;
        }
        this.attached = true;

        lightController.setVisualizerCarrierListener(new R1LightController.VisualizerCarrierListener() {
            @Override
            public void onVisualizerCarrierActiveChanged(boolean active) {
                externalMedia.setInternalVisualizerCarrierActive(active);
            }
        });
        lightController.attach(
                ambientLightEnabled,
                audioReactiveEnabled,
                ambientLuma,
                ambientChroma,
                ambientColorRgb,
                externalMediaStandby);
        audioEq.attach(stockSoundEffectEnabled, eqPresetId);
        externalMedia.attach(this.appContext, externalMediaStandby, new R1ExternalMediaController.StatusListener() {
            @Override
            public void onExternalMediaStateChanged(String modeSummary) {
                ActionCallback cb = actionCallback;
                if (cb != null) {
                    cb.onHardwareStatusChanged();
                }
            }

            @Override
            public void onExternalStandbyArmed() {
                lightController.scheduleReassertAfterExternalStandby();
            }

            @Override
            public void onBluetoothSinkStateChanged(
                    boolean enabled, boolean connected, String peerName, boolean discoverable) {
                lightController.onBluetoothSinkStateChanged(enabled, connected);
            }
        });

        // Subscribe to stock R1 physical top-button events (single / double / triple / long click)
        bus.registerReceiver(R1LightingMath.DOMAIN_KEY_EVENT, new R1MsgCenterBus.MsgListener() {
            @Override
            public void onMessage(int what, int arg1, int arg2, Object unwrappedPayload) {
                handleTopButton(arg1);
            }
        });

        Log.i(TAG, "Phicomm R1 adapter active: " + getAdapterName());
    }

    private void handleTopButton(int keyArg1) {
        R1LightingMath.ButtonAction action = R1LightingMath.mapTopButtonEvent(keyArg1);
        Log.i(TAG, "Top button keyArg1=" + keyArg1 + " -> " + action);
        ActionCallback cb = this.actionCallback;
        switch (action) {
            case INTERRUPT_OR_WAKE:
                if (externalMedia.isExternalPlaybackActive()) {
                    externalMedia.stopExternalPlayback();
                } else if (cb != null) {
                    cb.onHardwareInterruptOrWake();
                }
                break;
            case TOGGLE_AMBIENT_LIGHT: {
                boolean next = !lightController.isAmbientLightEnabled();
                lightController.setAmbientLightEnabled(next);
                if (cb != null) {
                    cb.onHardwareAmbientLightToggled(next);
                }
                break;
            }
            case TOGGLE_EXTERNAL_MEDIA: {
                if (!externalMedia.isExternalModeActive()) {
                    lightController.prepareForBluetoothSinkEnable();
                }
                externalMedia.toggleExternalConnect();
                if (cb != null) {
                    cb.onHardwareExternalMediaToggled(externalMedia.isKeepStandbyEnabled());
                }
                break;
            }
            case TOGGLE_MIC_MUTE:
                if (cb != null) {
                    cb.onHardwareToggleMicMute();
                }
                break;
            default:
                break;
        }
    }

    @Override
    public void syncAssistantLedState(String assistantState, boolean muted, boolean connected) {
        if (!isSpecializedHardwareDetected()) {
            return;
        }
        lightController.syncAssistantLedState(assistantState, muted, connected);
    }

    @Override
    public void onLiveAudioEnergy(double rmsDbfs, double bassDbfs, boolean isMusic) {
        if (!isSpecializedHardwareDetected()) {
            return;
        }
        lightController.onLiveAudioEnergy(rmsDbfs, bassDbfs, isMusic);
    }

    @Override
    public void onPlaybackStopped() {
        if (!isSpecializedHardwareDetected()) {
            return;
        }
        lightController.onPlaybackStopped();
    }

    @Override
    public void onVoiceTurnStarted() {
        if (!isSpecializedHardwareDetected()) {
            return;
        }
        externalMedia.pauseExternalForVoice();
    }

    @Override
    public void onVoiceTurnFinished() {
        if (!isSpecializedHardwareDetected()) {
            return;
        }
        externalMedia.resumeExternalAfterVoice();
    }

    @Override
    public void onRetreatTriggered() {
        if (!isSpecializedHardwareDetected()) {
            return;
        }
        externalMedia.stopExternalPlayback();
    }

    @Override
    public boolean isAmbientLightEnabled() {
        return lightController.isAmbientLightEnabled();
    }

    @Override
    public void setAmbientLightEnabled(boolean enabled) {
        if (!isSpecializedHardwareDetected()) {
            return;
        }
        lightController.setAmbientLightEnabled(enabled);
    }

    @Override
    public boolean isAudioReactiveLightEnabled() {
        return lightController.isAudioReactiveEnabled();
    }

    @Override
    public void setAudioReactiveLightEnabled(boolean enabled) {
        if (!isSpecializedHardwareDetected()) {
            return;
        }
        lightController.setAudioReactiveEnabled(enabled);
    }

    @Override
    public boolean isStockSoundEffectEnabled() {
        return audioEq.isStockSoundEffectEnabled();
    }

    @Override
    public void setStockSoundEffectEnabled(boolean enabled) {
        if (!isSpecializedHardwareDetected()) {
            return;
        }
        audioEq.setStockSoundEffectEnabled(enabled);
    }

    @Override
    public String getEqPresetId() {
        return audioEq.getActivePreset().id;
    }

    @Override
    public void setEqPresetId(String presetId) {
        if (!isSpecializedHardwareDetected()) {
            return;
        }
        audioEq.applyPreset(R1LightingMath.EqPreset.fromId(presetId));
    }

    @Override
    public NorthboundSession.AudioEqApplyResult applyCoreAudioEq(String curve, java.util.List<Object> bands) {
        if (!isSpecializedHardwareDetected()) {
            return NorthboundSession.AudioEqApplyResult.failure(
                    "audio_eq_unsupported", "R1 hardware adapter not attached");
        }
        if (curve == null || curve.trim().isEmpty()) {
            return NorthboundSession.AudioEqApplyResult.failure("invalid_audio_eq_curve", "missing curve");
        }
        String requested = curve.trim();
        java.util.LinkedHashMap<String, Object> active = new java.util.LinkedHashMap<String, Object>();
        active.put("curve", requested);
        active.put("bands", bands != null ? bands : new java.util.ArrayList<Object>());
        // off -> FLAT passthrough: release the software Equalizer/BassBoost so AudioFlinger
        // feeds the AK7755 clean (the ONE Core voicing this device renders exactly).
        boolean off = homes.mymate.gateway.protocol.AudioEqPolicy.isOff(requested);
        String presetId = homes.mymate.gateway.protocol.AudioEqPolicy.resolvePresetId(
                requested, audioEq.getActivePreset().id, java.util.Arrays.asList(
                        R1LightingMath.EqPreset.FLAT.id,
                        R1LightingMath.EqPreset.HARMAN_VOCAL.id,
                        R1LightingMath.EqPreset.DEEP_BASS.id,
                        R1LightingMath.EqPreset.NIGHT_SOFT.id));
        boolean ok;
        try {
            audioEq.applyPreset(R1LightingMath.EqPreset.fromId(presetId));
            ok = true;
        } catch (Throwable t) {
            ok = false;
            Log.w(TAG, "applyCoreAudioEq failed for curve=" + requested + ": " + t.getMessage());
        }
        if (!ok) {
            return NorthboundSession.AudioEqApplyResult.failure(
                    "audio_eq_apply_failed", "preset apply threw for curve=" + requested);
        }
        active.put("rendering", homes.mymate.gateway.protocol.AudioEqPolicy.rendering(requested));
        active.put("preset", audioEq.getActivePreset().id);
        active.put("bands_rendered", Boolean.FALSE);
        if (off) {
            active.put("detail", "passthrough: software Equalizer/BassBoost released");
        } else {
            // Honest, per the owner rule: the receipt says what is NOT representable instead of
            // claiming a Linux voicing was reproduced on a 5-band Android platform EQ.
            active.put("detail", "core curve voicing not representable on the android platform "
                    + "equalizer; device keeps its selected preset (harman dsp stays opt-in)");
        }
        return new NorthboundSession.AudioEqApplyResult(true, null, null, active);
    }

    @Override
    public boolean isExternalMediaActive() {
        return externalMedia.isExternalModeActive();
    }

    @Override
    public String getExternalMediaStatus() {
        return externalMedia.getStatusSummary();
    }

    @Override
    public boolean startExternalMedia(boolean keepStandby) {
        if (!isSpecializedHardwareDetected()) {
            return false;
        }
        lightController.prepareForBluetoothSinkEnable();
        return externalMedia.startExternalConnect(keepStandby);
    }

    @Override
    public boolean stopExternalMedia() {
        if (!isSpecializedHardwareDetected()) {
            return false;
        }
        return externalMedia.stopExternalConnect();
    }

    @Override
    public boolean supportsBluetoothSink() {
        return isSpecializedHardwareDetected();
    }

    @Override
    public boolean isBluetoothSinkEnabled() {
        return isSpecializedHardwareDetected() && externalMedia.isBluetoothSinkEnabled();
    }

    @Override
    public boolean isBluetoothSinkConnected() {
        return isSpecializedHardwareDetected() && externalMedia.isBluetoothSinkConnected();
    }

    @Override
    public String getBluetoothSinkPeerName() {
        return isSpecializedHardwareDetected() ? externalMedia.getBluetoothSinkPeerName() : "";
    }

    @Override
    public boolean isBluetoothSinkDiscoverable() {
        return isSpecializedHardwareDetected() && externalMedia.isBluetoothSinkDiscoverable();
    }

    @Override
    public boolean setBluetoothSinkEnabled(boolean enabled) {
        if (!isSpecializedHardwareDetected()) {
            return false;
        }
        if (enabled) {
            lightController.prepareForBluetoothSinkEnable();
            return externalMedia.startExternalConnect(true);
        }
        return externalMedia.stopExternalConnect();
    }

    @Override
    public void detach() {
        attached = false;
        externalMedia.detach();
        audioEq.detach();
        lightController.detach();
        bus.detach();
        actionCallback = null;
        appContext = null;
    }
}
