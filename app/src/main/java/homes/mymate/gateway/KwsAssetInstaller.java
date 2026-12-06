// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;
import android.os.Build;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import homes.mymate.gateway.protocol.LocalKwsEngine;
import homes.mymate.gateway.protocol.NorthboundSession;

/**
 * Unpacks bundled Sherpa-ONNX WenetSpeech Streaming Zipformer int8 KWS model assets
 * ({@code assets/kws/model/*}) into app-private storage cleanly on a background thread.
 *
 * v2.0 hardening:
 * - Atomic copy via {@code .tmp} + {@code renameTo} with byte-length verification against
 *   {@link AssetFileDescriptor#getLength()} so interrupted installs never leave truncated ONNX files.
 * - Versioned {@code kw.txt} upgrade: tracks {@code kws_bundled_hash} in prefs so upgrading the APK
 *   automatically refreshes bundled defaults (e.g. adding "退下吧") while preserving Core-deployed tables.
 */
public final class KwsAssetInstaller {

    private static final String TAG = "HomeMateKwsInstall";
    private static final String PREFS_NAME = "home_mate_kws_assets";
    private static final String KEY_BUNDLED_KW_HASH = "kws_bundled_hash";
    private static final String KEY_MODEL_APK_STAMP = "kws_model_apk_stamp";
    private static final String KEY_MODEL_LEN_PREFIX = "kws_model_len_";

    private static final String[] MODEL_FILES = new String[]{
            "tokens.txt",
            "encoder-epoch-13-avg-2-chunk-16-left-64.int8.onnx",
            "decoder-epoch-13-avg-2-chunk-16-left-64.onnx",
            "joiner-epoch-13-avg-2-chunk-16-left-64.int8.onnx"
    };

    /**
     * Gateway Silero VAD model (issue {@code #40}), OPTIONAL: slim APKs without it keep the
     * energy VAD (the sha256 gate at load time refuses anything but the pinned file anyway, so
     * the installer only needs the atomic-copy + length discipline, never a hard presence).
     */
    public static final String VAD_MODEL_FILE = "silero_vad.onnx";

    private static final String[][] LEGACY_SIDECAR_SYMLINKS = new String[][]{
            {"libhm_ld_linux.so", "ld-linux-aarch64.so.1"},
            {"libhm_kws_driver.so", "hm-kws"},
            {"libhm_libc.so", "libc.so.6"},
            {"libhm_libm.so", "libm.so.6"},
            {"libhm_libstdc++.so", "libstdc++.so.6"},
            {"libhm_libgcc_s.so", "libgcc_s.so.1"},
            {"libhm_libpthread.so", "libpthread.so.0"},
            {"libhm_libdl.so", "libdl.so.2"},
            {"libhm_librt.so", "librt.so.1"},
            {"libsherpa-onnx-c-api.so", "libsherpa-onnx-c-api.so"},
            {"libonnxruntime.so", "libonnxruntime.so"}
    };

    private KwsAssetInstaller() {
    }

    public static File getKwsWorkDir(Context context) {
        return new File(context.getFilesDir(), "kws");
    }

    public static File prepareKwsWorkspace(Context context) {
        return prepareKwsWorkspace(context, null);
    }

    public static File prepareKwsWorkspace(Context context, LocalKwsEngine engine) {
        File kwsDir = getKwsWorkDir(context);
        File modelDir = new File(kwsDir, "model");
        File libDir = new File(kwsDir, "lib");
        if (!modelDir.exists()) {
            modelDir.mkdirs();
        }
        if (!libDir.exists()) {
            libDir.mkdirs();
        }

        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String currentApkStamp = computeApkInstallStamp(context);
        String savedApkStamp = prefs.getString(KEY_MODEL_APK_STAMP, "");
        boolean apkUpgraded = !currentApkStamp.isEmpty() && !currentApkStamp.equals(savedApkStamp);

        AssetManager am = context.getAssets();
        boolean allModelsValid = true;
        SharedPreferences.Editor modelEd = prefs.edit();
        for (String modelName : MODEL_FILES) {
            String assetPath = "kws/model/" + modelName;
            File target = new File(modelDir, modelName);
            long expectedLen = getAssetLength(am, assetPath);
            long savedLen = prefs.getLong(KEY_MODEL_LEN_PREFIX + modelName, -1L);
            boolean lengthMatches = target.exists() && target.length() > 0
                    && (expectedLen > 0 ? target.length() == expectedLen : (savedLen > 0 && target.length() == savedLen));
            if (!apkUpgraded && lengthMatches) {
                continue;
            }
            long copied = copyAssetAtomically(am, assetPath, target, expectedLen);
            if (copied > 0L) {
                modelEd.putLong(KEY_MODEL_LEN_PREFIX + modelName, copied);
            } else {
                allModelsValid = false;
            }
        }
        if (allModelsValid && !currentApkStamp.isEmpty()) {
            modelEd.putString(KEY_MODEL_APK_STAMP, currentApkStamp);
        }
        modelEd.apply();

        copyVadModelIfPresent(am, modelDir, prefs, apkUpgraded);

        syncDefaultKeywordsFile(context, new File(kwsDir, "kw.txt"), engine);

        String nativeDirPath = context.getApplicationInfo().nativeLibraryDir;
        if (nativeDirPath != null) {
            File nativeDir = new File(nativeDirPath);
            for (String[] pair : LEGACY_SIDECAR_SYMLINKS) {
                File src = new File(nativeDir, pair[0]);
                File dst = new File(libDir, pair[1]);
                if (src.exists()) {
                    try {
                        if (dst.exists()) {
                            dst.delete();
                        }
                        Os.symlink(src.getAbsolutePath(), dst.getAbsolutePath());
                    } catch (Throwable t) {
                        Log.w(TAG, "symlink " + pair[1] + " skipped: " + t.getMessage());
                    }
                }
            }
        }

        return kwsDir;
    }

    /**
     * Copies the optional {@code silero_vad.onnx} asset with the same atomic copy + length
     * discipline as the KWS models. Missing asset (slim APK): silently skipped — the loader's
     * sha256 gate decides usability, never the installer.
     */
    private static void copyVadModelIfPresent(
            AssetManager am, File modelDir, SharedPreferences prefs, boolean apkUpgraded) {
        String assetPath = "kws/model/" + VAD_MODEL_FILE;
        long expectedLen = getAssetLength(am, assetPath);
        if (expectedLen <= 0L) {
            return;
        }
        File target = new File(modelDir, VAD_MODEL_FILE);
        long savedLen = prefs.getLong(KEY_MODEL_LEN_PREFIX + VAD_MODEL_FILE, -1L);
        boolean lengthMatches = target.exists() && target.length() == expectedLen
                && (savedLen <= 0L || target.length() == savedLen);
        if (!apkUpgraded && lengthMatches) {
            return;
        }
        long copied = copyAssetAtomically(am, assetPath, target, expectedLen);
        if (copied > 0L) {
            prefs.edit().putLong(KEY_MODEL_LEN_PREFIX + VAD_MODEL_FILE, copied).apply();
        }
    }

    private static void syncDefaultKeywordsFile(Context context, File kwFile, LocalKwsEngine engine) {
        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String prevDefaultHash = prefs.getString(KEY_BUNDLED_KW_HASH, "");

        if (engine != null) {
            String writtenHash = engine.syncDefaultKeywordsIfNotCustom(prevDefaultHash);
            if (writtenHash != null && !writtenHash.isEmpty()) {
                prefs.edit().putString(KEY_BUNDLED_KW_HASH, writtenHash).apply();
            }
            return;
        }

        File customMarker = new File(kwFile.getParentFile(), ".kw.custom");
        if (customMarker.exists()) {
            return;
        }
        String newDefaultHash = NorthboundSession.fnv1a64Hex(LocalKwsEngine.DEFAULT_KEYWORDS_TXT);
        boolean shouldWrite = false;
        if (!kwFile.exists() || kwFile.length() == 0) {
            shouldWrite = true;
        } else if (!prevDefaultHash.isEmpty() && !newDefaultHash.equals(prevDefaultHash)) {
            // Upgrade bundled kw.txt ONLY if the current on-disk file matches a previously recorded
            // bundled default hash; NEVER overwrite an unknown or Core-deployed kw.txt!
            String currentDiskHash = readFileHash(kwFile);
            if (prevDefaultHash.equals(currentDiskHash)) {
                shouldWrite = true;
            }
        }

        if (shouldWrite) {
            File tmp = new File(kwFile.getParentFile(), "kw.default.tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(LocalKwsEngine.DEFAULT_KEYWORDS_TXT.getBytes(StandardCharsets.UTF_8));
                fos.flush();
                fos.getFD().sync();
            } catch (IOException e) {
                Log.w(TAG, "Failed writing default kw.txt: " + e.getMessage());
                tmp.delete();
                return;
            }
            if (kwFile.exists()) {
                kwFile.delete();
            }
            if (!tmp.renameTo(kwFile)) {
                tmp.delete();
                return;
            }
            prefs.edit().putString(KEY_BUNDLED_KW_HASH, newDefaultHash).apply();
        }
    }

    private static String readFileHash(File file) {
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] data = new byte[(int) Math.min(file.length(), 131072L)];
            int off = 0;
            int n;
            while (off < data.length && (n = fis.read(data, off, data.length - off)) > 0) {
                off += n;
            }
            return NorthboundSession.fnv1a64Hex(new String(data, 0, off, StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            return "";
        }
    }

    @SuppressWarnings("deprecation")
    private static String computeApkInstallStamp(Context context) {
        try {
            PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            long vc = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                    ? pi.getLongVersionCode()
                    : (long) pi.versionCode;
            return vc + ":" + pi.lastUpdateTime;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static long getAssetLength(AssetManager am, String assetPath) {
        try (AssetFileDescriptor afd = am.openFd(assetPath)) {
            return afd.getLength();
        } catch (IOException ignored) {
            return -1L; // Compressed asset; length unknown upfront
        }
    }

    private static long copyAssetAtomically(AssetManager am, String assetPath, File dest, long expectedLen) {
        File tmp = new File(dest.getParentFile(), dest.getName() + ".tmp");
        long copied = 0L;
        try (InputStream is = am.open(assetPath);
             FileOutputStream fos = new FileOutputStream(tmp)) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = is.read(buf)) > 0) {
                fos.write(buf, 0, n);
                copied += n;
            }
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (IOException ignored) {
            }
        } catch (IOException e) {
            Log.w(TAG, "copyAssetAtomically failed for " + assetPath + ": " + e.getMessage());
            tmp.delete();
            return -1L;
        }
        if (copied <= 0 || (expectedLen > 0 && copied != expectedLen)) {
            Log.w(TAG, "Asset length mismatch for " + assetPath + ": copied=" + copied + " expected=" + expectedLen);
            tmp.delete();
            return -1L;
        }
        if (dest.exists()) {
            dest.delete();
        }
        if (!tmp.renameTo(dest)) {
            Log.w(TAG, "renameTo failed for " + dest.getName());
            tmp.delete();
            return -1L;
        }
        return copied;
    }
}
