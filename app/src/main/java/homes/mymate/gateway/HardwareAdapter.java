// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway;

import android.content.Context;

import homes.mymate.gateway.device.r1.R1HardwareAdapter;
import homes.mymate.gateway.device.r1.R1LightingMath;
import homes.mymate.gateway.protocol.NorthboundSession;

/**
 * Pluggable Hardware Adapter abstraction so one universal APK supports standard Android
 * phones/tablets alongside specialized smart speakers (e.g., Phicomm R1 in {@code device/r1/}).
 */
public interface HardwareAdapter {

    interface ActionCallback {
        void onHardwareInterruptOrWake();
        void onHardwareAmbientLightToggled(boolean enabled);
        void onHardwareExternalMediaToggled(boolean enabled);
        void onHardwareToggleMicMute();
        void onHardwareStatusChanged();
    }

    String getAdapterName();

    boolean isSpecializedHardwareDetected();

    void attach();

    void attach(
            Context context,
            ActionCallback callback,
            boolean ambientLightEnabled,
            boolean audioReactiveEnabled,
            boolean stockSoundEffectEnabled,
            int ambientLuma,
            int ambientChroma,
            int ambientColorRgb,
            String eqPresetId,
            boolean externalMediaStandby);

    void syncAssistantLedState(String assistantState, boolean muted, boolean connected);

    void onLiveAudioEnergy(double rmsDbfs, double bassDbfs, boolean isMusic);

    void onPlaybackStopped();

    void onVoiceTurnStarted();

    void onVoiceTurnFinished();

    void onRetreatTriggered();

    boolean isAmbientLightEnabled();

    void setAmbientLightEnabled(boolean enabled);

    boolean isAudioReactiveLightEnabled();

    void setAudioReactiveLightEnabled(boolean enabled);

    boolean isStockSoundEffectEnabled();

    void setStockSoundEffectEnabled(boolean enabled);

    String getEqPresetId();

    void setEqPresetId(String presetId);

    /**
     * Apply a Core output-tone curve through this device's sound pipeline (issue {@code #40},
     * applying Core {@code audio_eq}). MUST be honest: the returned {@code activeValues}
     * describe what really renders ({@link homes.mymate.gateway.protocol.AudioEqPolicy}) —
     * {@code off} releases the software effects (passthrough); a Core voicing the Android
     * platform equalizer cannot reproduce keeps the device's own preset with
     * {@code bands_rendered:false}, never a claimed equivalence.
     */
    NorthboundSession.AudioEqApplyResult applyCoreAudioEq(String curve, java.util.List<Object> bands);

    boolean isExternalMediaActive();

    String getExternalMediaStatus();

    boolean startExternalMedia(boolean keepStandby);

    boolean stopExternalMedia();

    boolean supportsBluetoothSink();

    boolean isBluetoothSinkEnabled();

    boolean isBluetoothSinkConnected();

    String getBluetoothSinkPeerName();

    boolean isBluetoothSinkDiscoverable();

    boolean setBluetoothSinkEnabled(boolean enabled);

    void detach();

    final class Factory {
        private Factory() {
        }

        public static HardwareAdapter createAndAttach(boolean allowVendorHooks) {
            return createAndAttach(
                    null,
                    allowVendorHooks,
                    null,
                    true,
                    true,
                    true,
                    R1LightingMath.DEFAULT_LUMA_GAIN,
                    R1LightingMath.DEFAULT_CHROMA_GAIN,
                    R1LightingMath.DEFAULT_AMBIENT_COLOR_RGB,
                    R1LightingMath.EqPreset.FLAT.id,
                    true);
        }

        public static HardwareAdapter createAndAttach(
                Context context,
                boolean allowVendorHooks,
                ActionCallback callback,
                boolean ambientLightEnabled,
                boolean audioReactiveEnabled,
                boolean stockSoundEffectEnabled,
                int ambientLuma,
                int ambientChroma,
                int ambientColorRgb,
                String eqPresetId,
                boolean externalMediaStandby) {
            if (allowVendorHooks && context != null) {
                R1HardwareAdapter r1 = new R1HardwareAdapter();
                r1.attach(
                        context,
                        callback,
                        ambientLightEnabled,
                        audioReactiveEnabled,
                        stockSoundEffectEnabled,
                        ambientLuma,
                        ambientChroma,
                        ambientColorRgb,
                        eqPresetId,
                        externalMediaStandby);
                if (r1.isSpecializedHardwareDetected()) {
                    return r1;
                }
                r1.detach();
            }
            GenericAndroidAdapter generic = new GenericAndroidAdapter();
            generic.attach();
            return generic;
        }
    }

    final class GenericAndroidAdapter implements HardwareAdapter {
        @Override
        public String getAdapterName() {
            return "Generic-Android";
        }

        @Override
        public boolean isSpecializedHardwareDetected() {
            return false;
        }

        @Override
        public void attach() {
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
        }

        @Override
        public void syncAssistantLedState(String assistantState, boolean muted, boolean connected) {
        }

        @Override
        public void onLiveAudioEnergy(double rmsDbfs, double bassDbfs, boolean isMusic) {
        }

        @Override
        public void onPlaybackStopped() {
        }

        @Override
        public void onVoiceTurnStarted() {
        }

        @Override
        public void onVoiceTurnFinished() {
        }

        @Override
        public void onRetreatTriggered() {
        }

        @Override
        public boolean isAmbientLightEnabled() {
            return false;
        }

        @Override
        public void setAmbientLightEnabled(boolean enabled) {
        }

        @Override
        public boolean isAudioReactiveLightEnabled() {
            return false;
        }

        @Override
        public void setAudioReactiveLightEnabled(boolean enabled) {
        }

        @Override
        public boolean isStockSoundEffectEnabled() {
            return false;
        }

        @Override
        public void setStockSoundEffectEnabled(boolean enabled) {
        }

        @Override
        public String getEqPresetId() {
            return R1LightingMath.EqPreset.FLAT.id;
        }

        @Override
        public void setEqPresetId(String presetId) {
        }

        @Override
        public NorthboundSession.AudioEqApplyResult applyCoreAudioEq(String curve, java.util.List<Object> bands) {
            return NorthboundSession.AudioEqApplyResult.failure(
                    "audio_eq_unsupported", "no device sound pipeline on generic adapter");
        }

        @Override
        public boolean isExternalMediaActive() {
            return false;
        }

        @Override
        public String getExternalMediaStatus() {
            return "Unavailable";
        }

        @Override
        public boolean startExternalMedia(boolean keepStandby) {
            return false;
        }

        @Override
        public boolean stopExternalMedia() {
            return false;
        }

        @Override
        public boolean supportsBluetoothSink() {
            return false;
        }

        @Override
        public boolean isBluetoothSinkEnabled() {
            return false;
        }

        @Override
        public boolean isBluetoothSinkConnected() {
            return false;
        }

        @Override
        public String getBluetoothSinkPeerName() {
            return "";
        }

        @Override
        public boolean isBluetoothSinkDiscoverable() {
            return false;
        }

        @Override
        public boolean setBluetoothSinkEnabled(boolean enabled) {
            return false;
        }

        @Override
        public void detach() {
        }
    }
}
