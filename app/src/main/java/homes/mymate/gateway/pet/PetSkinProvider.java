// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.pet;

import android.graphics.Bitmap;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Extensible skin pack provider interface for Xiao Rui (Phase-A built-in assets + Phase-B multi-skin packs).
 */
public interface PetSkinProvider {

    interface LoadCallback {
        void onSkinLoaded(LoadedSkin skin);
        void onSkinLoadFailed(String reason);
    }

    final class LoadedSkin {
        public final String skinId;
        public final PetPackManifest manifest;
        private final Map<String, Bitmap> stateBitmaps;

        public LoadedSkin(String skinId, PetPackManifest manifest, Map<String, Bitmap> stateBitmaps) {
            this.skinId = skinId;
            this.manifest = manifest;
            this.stateBitmaps = Collections.unmodifiableMap(new LinkedHashMap<String, Bitmap>(stateBitmaps));
        }

        public Bitmap getSpriteBitmap(PetPackManifest.StateSpec spec) {
            if (spec != null) {
                Bitmap exact = stateBitmaps.get(spec.name);
                if (exact != null && !exact.isRecycled()) {
                    return exact;
                }
            }
            Bitmap idle = stateBitmaps.get(PetVisualState.IDLE.key);
            return (idle != null && !idle.isRecycled()) ? idle : null;
        }

        public Bitmap getSpriteBitmap(String stateName) {
            if (stateName != null) {
                Bitmap exact = stateBitmaps.get(stateName.trim().toLowerCase(Locale.US));
                if (exact != null && !exact.isRecycled()) {
                    return exact;
                }
            }
            Bitmap idle = stateBitmaps.get(PetVisualState.IDLE.key);
            return (idle != null && !idle.isRecycled()) ? idle : null;
        }

        void recycleAll() {
            for (Bitmap bmp : stateBitmaps.values()) {
                if (bmp != null && !bmp.isRecycled()) {
                    bmp.recycle();
                }
            }
        }
    }

    boolean isPetFeatureAvailable();

    String getActiveSkinId();

    LoadedSkin getLoadedSkin();

    void loadAsync(LoadCallback callback);

    void release();
}
