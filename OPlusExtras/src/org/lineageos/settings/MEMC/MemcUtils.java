package org.lineageos.settings.memc;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Log;

import androidx.preference.PreferenceManager;

import java.util.ArrayList;
import java.util.List;

public final class MemcUtils {

    private static final String TAG = "MemcUtils";
    private static final String MEMC_CONTROL = "memc_control";
    private static final String PROP_MEMC_REQUEST = "sys.display.iris.memc_request";
    private static final String PROP_AUTO_VIDEO_MEMC = "persist.sys.display.iris.auto_memc";
    private static final String MEMC_OFF = "off";
    private static final int MAX_MEMC_VALS = 8;
    private static final int MAX_PROP_VALUE_LEN = 91;
    private static final long RR_SETTLE_DELAY_MS = 150L;
    private static final long MEMC_UNWIND_DELAY_MS = 250L;

    private static final String KEY_PEAK_REFRESH_RATE = Settings.System.PEAK_REFRESH_RATE;
    private static final String KEY_MIN_REFRESH_RATE = Settings.System.MIN_REFRESH_RATE;
    private static final float MEMC_REFRESH_RATE = 120f;

    private static final Object sLock = new Object();
    private static float sSavedMinRefreshRate = 0f;
    private static float sSavedPeakRefreshRate = 120f;
    private static boolean sSavedRefreshRate = false;

    private final Context mContext;
    private final SharedPreferences mSharedPrefs;
    protected static volatile boolean isAppInList = false;

    protected MemcUtils(Context context) {
        mContext = context;
        mSharedPrefs = PreferenceManager.getDefaultSharedPreferences(context);
    }

    public static void startService(Context context) {
        context.startServiceAsUser(new android.content.Intent(context, MemcService.class),
                UserHandle.CURRENT);
    }

    public static boolean isAutoVideoMemcEnabled() {
        return !"0".equals(SystemProperties.get(PROP_AUTO_VIDEO_MEMC, "1"));
    }

    public static void setAutoVideoMemcEnabled(boolean enabled) {
        try {
            SystemProperties.set(PROP_AUTO_VIDEO_MEMC, enabled ? "1" : "0");
        } catch (Exception e) {
            Log.w(TAG, "Failed to set " + PROP_AUTO_VIDEO_MEMC, e);
        }
    }

    /**
     * Normalizes either a direct type-258 payload ("10,-1,50,-1,0,60" or space-separated)
     * or a legacy irisConfig script line ("258 6 10 -1 50 -1 0 60" / "258 10 -1 50 -1 0 60")
     * into a comma-separated payload accepted by sys.display.iris.memc_request.
     * Returns null if malformed or disabled (first value == 0).
     */
    public static String normalizeMemcRequest(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }

        String[] lines = trimmed.split("\\r?\\n");
        List<String> activeLines = new ArrayList<>();
        for (String line : lines) {
            String s = line == null ? "" : line.trim();
            if (!s.isEmpty() && !s.startsWith("#")) {
                activeLines.add(s);
            }
        }
        if (activeLines.isEmpty()) {
            return null;
        }

        // Prefer an explicit legacy "258 ..." line if multiple lines are present.
        String targetLine = null;
        if (activeLines.size() == 1) {
            targetLine = activeLines.get(0);
        } else {
            for (String line : activeLines) {
                String[] tokens = line.split("\\s+");
                if (tokens.length > 0 && "258".equals(tokens[0])) {
                    if (targetLine != null) {
                        return null;
                    }
                    targetLine = line;
                }
            }
            if (targetLine == null) {
                return null;
            }
        }

        String[] wsTokens = targetLine.split("\\s+");
        String[] valueTokens;
        if (wsTokens.length > 0 && "258".equals(wsTokens[0])) {
            if (wsTokens.length < 2) {
                return null;
            }
            int startIdx = 1;
            if (wsTokens.length >= 3) {
                try {
                    int maybeCount = Integer.parseInt(wsTokens[1]);
                    if (maybeCount == wsTokens.length - 2) {
                        startIdx = 2;
                    }
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            valueTokens = new String[wsTokens.length - startIdx];
            System.arraycopy(wsTokens, startIdx, valueTokens, 0, valueTokens.length);
        } else {
            String stripped = targetLine.replaceAll("^[,\\s]+", "").replaceAll("[,\\s]+$", "");
            if (stripped.isEmpty()) {
                return null;
            }
            valueTokens = stripped.split("[,\\s]+");
        }

        if (valueTokens.length == 0 || valueTokens.length > MAX_MEMC_VALS) {
            return null;
        }

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < valueTokens.length; i++) {
            String tok = valueTokens[i].trim();
            if (tok.isEmpty()) {
                return null;
            }
            int val;
            try {
                val = Integer.parseInt(tok);
            } catch (NumberFormatException e) {
                return null;
            }
            if (i == 0 && val == 0) {
                return null;
            }
            if (i > 0) {
                sb.append(',');
            }
            sb.append(val);
        }
        return sb.length() <= MAX_PROP_VALUE_LEN ? sb.toString() : null;
    }

    protected boolean writePackageConfig(String packageName, String config) {
        if (config == null || config.trim().isEmpty()) {
            removePackageConfig(packageName);
            return true;
        }
        String normalized = normalizeMemcRequest(config);
        if (normalized == null) {
            return false;
        }
        mSharedPrefs.edit().putString(MEMC_CONTROL + ":" + packageName, normalized).apply();
        return true;
    }

    protected void removePackageConfig(String packageName) {
        mSharedPrefs.edit().remove(MEMC_CONTROL + ":" + packageName).apply();
    }

    protected void resetAllConfigs() {
        SharedPreferences.Editor editor = mSharedPrefs.edit();
        for (String key : mSharedPrefs.getAll().keySet()) {
            if (key != null && key.startsWith(MEMC_CONTROL + ":")) {
                editor.remove(key);
            }
        }
        editor.apply();
        executeDefaultConfig();
    }

    protected String getConfigForPackage(String packageName) {
        String cfg = mSharedPrefs.getString(MEMC_CONTROL + ":" + packageName, null);
        if (cfg == null) {
            return null;
        }
        String normalized = normalizeMemcRequest(cfg);
        if (normalized == null) {
            removePackageConfig(packageName);
            return null;
        }
        if (!normalized.equals(cfg)) {
            mSharedPrefs.edit().putString(MEMC_CONTROL + ":" + packageName, normalized).apply();
        }
        return normalized;
    }

    protected boolean hasPackageConfig(String packageName) {
        String cfg = getConfigForPackage(packageName);
        return cfg != null && !cfg.isEmpty();
    }

    public static boolean hasPackageConfig(Context context, String packageName) {
        SharedPreferences sharedPrefs = PreferenceManager.getDefaultSharedPreferences(context);
        String cfg = sharedPrefs.getString(MEMC_CONTROL + ":" + packageName, null);
        return normalizeMemcRequest(cfg) != null;
    }

    protected void executeDefaultConfig() {
        isAppInList = false;
        setPropertyValue(PROP_MEMC_REQUEST, MEMC_OFF);
        boolean needRestore;
        synchronized (sLock) {
            needRestore = sSavedRefreshRate;
        }
        if (needRestore) {
            try {
                Thread.sleep(MEMC_UNWIND_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        restoreOriginalRefreshRate();
    }

    private void setPropertyValue(String key, String value) {
        try {
            SystemProperties.set(key, value);
        } catch (Exception e) {
            Log.w(TAG, "Failed to set " + key + "=" + value, e);
        }
    }

    protected void executeConfig(String packageName) {
        String payload = getConfigForPackage(packageName);
        if (payload == null || payload.isEmpty()) return;
        synchronized (sLock) {
            if (!sSavedRefreshRate) {
                saveOriginalRefreshRate();
            }
        }
        isAppInList = true;
        // Pin 120 Hz before writing memc_request so HWC sees stable timing first.
        setRefreshRateFixed();
        try {
            Thread.sleep(RR_SETTLE_DELAY_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        setPropertyValue(PROP_MEMC_REQUEST, payload);
    }

    private void saveOriginalRefreshRate() {
        try {
            float min = Settings.System.getFloat(mContext.getContentResolver(), KEY_MIN_REFRESH_RATE, 0f);
            float peak = Settings.System.getFloat(mContext.getContentResolver(), KEY_PEAK_REFRESH_RATE, 120f);
            if (min != MEMC_REFRESH_RATE) {
                sSavedMinRefreshRate = min;
            }
            if (peak != MEMC_REFRESH_RATE) {
                sSavedPeakRefreshRate = peak;
            }
            sSavedRefreshRate = true;
        } catch (Exception e) {
            sSavedRefreshRate = false;
        }
    }

    private void restoreOriginalRefreshRate() {
        synchronized (sLock) {
            float curMin = Settings.System.getFloat(mContext.getContentResolver(), KEY_MIN_REFRESH_RATE, 0f);
            if (!sSavedRefreshRate && curMin != MEMC_REFRESH_RATE) {
                return;
            }
            try {
                Settings.System.putFloat(mContext.getContentResolver(), KEY_MIN_REFRESH_RATE, sSavedMinRefreshRate);
                Settings.System.putFloat(mContext.getContentResolver(), KEY_PEAK_REFRESH_RATE, sSavedPeakRefreshRate);
            } catch (Exception e) {
                // ignore
            } finally {
                sSavedRefreshRate = false;
            }
        }
    }

    private void setRefreshRateFixed() {
        try {
            Settings.System.putFloat(mContext.getContentResolver(), KEY_MIN_REFRESH_RATE, MEMC_REFRESH_RATE);
            Settings.System.putFloat(mContext.getContentResolver(), KEY_PEAK_REFRESH_RATE, MEMC_REFRESH_RATE);
        } catch (Exception e) {
            // ignore
        }
    }
}
