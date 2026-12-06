// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.pet;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Android {@link AssetManager}-backed {@link PetSkinProvider} with:
 * - Zero-cost runtime feature probe ({@code assets/pet/default/manifest.json} -> {@code false} on slim APK)
 * - Async off-main-thread raw pixel decoding ({@code inScaled=false}, {@code ARGB_8888})
 * - Ref-counted shared Bitmap cache so MainActivity, StandBy, and FloatingPet share one 11KB pack safely
 *   without recycling Bitmaps while another consumer is still active.
 */
public final class AssetPetSkinProvider implements PetSkinProvider {

    public static final String DEFAULT_SKIN_ID = "default";
    private static final String ASSET_PREFIX = "pet/";
    private static final String MANIFEST_FILE = "manifest.json";

    private static final Object CACHE_LOCK = new Object();
    private static final Map<String, CacheEntry> SKIN_CACHE = new HashMap<String, CacheEntry>();
    private static volatile Boolean cachedDefaultAvailable = null;

    private static final ExecutorService LOADER_EXECUTOR = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "hm-pet-asset-loader");
            t.setDaemon(true);
            return t;
        }
    });

    private static final class CacheEntry {
        final LoadedSkin skin;
        int refCount;

        CacheEntry(LoadedSkin skin) {
            this.skin = skin;
            this.refCount = 0;
        }
    }

    private final Context appContext;
    private final String skinId;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean released = false;
    private boolean holdsCacheRef = false;
    private volatile LoadedSkin loadedSkin = null;

    public AssetPetSkinProvider(Context context) {
        this(context, DEFAULT_SKIN_ID);
    }

    public AssetPetSkinProvider(Context context, String skinId) {
        this.appContext = context.getApplicationContext();
        this.skinId = PetPackManifest.sanitizeSkinId(skinId, DEFAULT_SKIN_ID);
    }

    /**
     * Runtime availability check: returns {@code true} only when {@code assets/pet/default/manifest.json}
     * is packaged into the APK ({@code full-arm64} / {@code universal}), and {@code false} on {@code slim}.
     */
    public static boolean isPetFeatureAvailable(Context context) {
        Boolean cached = cachedDefaultAvailable;
        if (cached != null) {
            return cached.booleanValue();
        }
        if (context == null) {
            return false;
        }
        boolean found = probeAssetExists(context.getApplicationContext().getAssets(),
                ASSET_PREFIX + DEFAULT_SKIN_ID + "/" + MANIFEST_FILE);
        cachedDefaultAvailable = Boolean.valueOf(found);
        return found;
    }

    private static boolean probeAssetExists(AssetManager assets, String path) {
        if (assets == null) {
            return false;
        }
        InputStream in = null;
        try {
            in = assets.open(path);
            return true;
        } catch (IOException ignored) {
            return false;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    @Override
    public boolean isPetFeatureAvailable() {
        if (DEFAULT_SKIN_ID.equals(skinId)) {
            return isPetFeatureAvailable(appContext);
        }
        return probeAssetExists(appContext.getAssets(), ASSET_PREFIX + skinId + "/" + MANIFEST_FILE);
    }

    @Override
    public String getActiveSkinId() {
        return skinId;
    }

    @Override
    public LoadedSkin getLoadedSkin() {
        return released ? null : loadedSkin;
    }

    @Override
    public void loadAsync(final LoadCallback callback) {
        if (released) {
            return;
        }
        if (!isPetFeatureAvailable()) {
            deliverFailure(callback, "Pet assets not packaged in this APK");
            return;
        }

        LoadedSkin cachedNow = null;
        synchronized (CACHE_LOCK) {
            CacheEntry entry = SKIN_CACHE.get(skinId);
            if (entry != null) {
                if (!holdsCacheRef) {
                    entry.refCount++;
                    holdsCacheRef = true;
                }
                cachedNow = entry.skin;
                loadedSkin = cachedNow;
            }
        }
        if (cachedNow != null) {
            deliverSuccess(callback, cachedNow);
            return;
        }

        LOADER_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                if (released) {
                    return;
                }
                try {
                    LoadedSkin decoded = decodeSkinFromAssets(appContext.getAssets(), skinId);
                    LoadedSkin activeSkin;
                    synchronized (CACHE_LOCK) {
                        if (released) {
                            decoded.recycleAll();
                            return;
                        }
                        CacheEntry existing = SKIN_CACHE.get(skinId);
                        if (existing != null) {
                            decoded.recycleAll();
                            activeSkin = existing.skin;
                            if (!holdsCacheRef) {
                                existing.refCount++;
                                holdsCacheRef = true;
                            }
                        } else {
                            CacheEntry created = new CacheEntry(decoded);
                            created.refCount = 1;
                            holdsCacheRef = true;
                            SKIN_CACHE.put(skinId, created);
                            activeSkin = decoded;
                        }
                        loadedSkin = activeSkin;
                    }
                    deliverSuccess(callback, activeSkin);
                } catch (Throwable t) {
                    deliverFailure(callback, t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                }
            }
        });
    }

    @Override
    public void release() {
        synchronized (CACHE_LOCK) {
            released = true;
            loadedSkin = null;
            if (holdsCacheRef) {
                holdsCacheRef = false;
                CacheEntry entry = SKIN_CACHE.get(skinId);
                if (entry != null) {
                    entry.refCount = Math.max(0, entry.refCount - 1);
                    if (entry.refCount == 0) {
                        SKIN_CACHE.remove(skinId);
                        entry.skin.recycleAll();
                    }
                }
            }
        }
    }

    private void deliverSuccess(final LoadCallback callback, final LoadedSkin skin) {
        if (callback == null || released) {
            return;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!released) {
                callback.onSkinLoaded(skin);
            }
        } else {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (!released) {
                        callback.onSkinLoaded(skin);
                    }
                }
            });
        }
    }

    private void deliverFailure(final LoadCallback callback, final String reason) {
        if (callback == null || released) {
            return;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!released) {
                callback.onSkinLoadFailed(reason);
            }
        } else {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (!released) {
                        callback.onSkinLoadFailed(reason);
                    }
                }
            });
        }
    }

    private static LoadedSkin decodeSkinFromAssets(AssetManager assets, String skinId) throws IOException {
        String basePath = ASSET_PREFIX + skinId + "/";
        String manifestJson = readAssetUtf8(assets, basePath + MANIFEST_FILE);
        PetPackManifest manifest = PetPackManifest.parse(manifestJson);

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inScaled = false;
        opts.inDither = false;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;

        Map<String, Bitmap> bitmaps = new LinkedHashMap<String, Bitmap>();
        Map<String, Bitmap> pathCache = new HashMap<String, Bitmap>();
        try {
            for (PetPackManifest.StateSpec spec : manifest.states.values()) {
                Bitmap bmp = pathCache.get(spec.spritePath);
                if (bmp == null) {
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    InputStream probe = assets.open(basePath + spec.spritePath);
                    try {
                        BitmapFactory.decodeStream(probe, null, bounds);
                    } finally {
                        probe.close();
                    }
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0
                            || bounds.outWidth > MAX_STRIP_WIDTH
                            || bounds.outHeight > MAX_STRIP_HEIGHT
                            || (long) bounds.outWidth * (long) bounds.outHeight > MAX_STRIP_PIXELS) {
                        throw new IOException("Sprite sheet dimensions out of bounds ("
                                + bounds.outWidth + "x" + bounds.outHeight + "): " + spec.spritePath);
                    }
                    InputStream in = assets.open(basePath + spec.spritePath);
                    try {
                        bmp = BitmapFactory.decodeStream(in, null, opts);
                    } finally {
                        in.close();
                    }
                    if (bmp == null) {
                        throw new IOException("Failed to decode sprite sheet: " + spec.spritePath);
                    }
                    pathCache.put(spec.spritePath, bmp);
                }
                bitmaps.put(spec.name, bmp);
            }
        } catch (IOException | RuntimeException err) {
            for (Bitmap bmp : pathCache.values()) {
                if (bmp != null && !bmp.isRecycled()) {
                    bmp.recycle();
                }
            }
            throw err;
        }
        return new LoadedSkin(skinId, manifest, bitmaps);
    }

    private static final int MAX_MANIFEST_BYTES = 256 * 1024;
    private static final int MAX_STRIP_WIDTH = 16384;
    private static final int MAX_STRIP_HEIGHT = 2048;
    private static final long MAX_STRIP_PIXELS = 8L * 1024L * 1024L;

    private static String readAssetUtf8(AssetManager assets, String path) throws IOException {
        InputStream in = assets.open(path);
        ByteArrayOutputStream out = new ByteArrayOutputStream(2048);
        try {
            byte[] buf = new byte[2048];
            int total = 0;
            int r;
            while ((r = in.read(buf)) >= 0) {
                total += r;
                if (total > MAX_MANIFEST_BYTES) {
                    throw new IOException("Pet manifest exceeds " + MAX_MANIFEST_BYTES + " bytes: " + path);
                }
                out.write(buf, 0, r);
            }
        } finally {
            in.close();
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
