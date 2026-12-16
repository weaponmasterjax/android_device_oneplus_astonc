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
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class MemcUtils {

    private static final String TAG = "MemcUtils";
    private static final String MEMC_CONTROL = "memc_control";
    private static final String PROP_MEMC_REQUEST = "sys.display.iris.memc_request";
    private static final String PROP_AUTO_VIDEO_MEMC = "persist.sys.display.iris.auto_memc";
    private static final String MEMC_OFF = "off";
    private static final int IRIS_TYPE_MEMC = 258;
    private static final int IRIS_TYPE_SR = 273;
    private static final int MAX_CMDS = 8;
    private static final int MAX_CMD_VALS = 8;
    private static final int MAX_PROP_VALUE_LEN = 91;
    private static final long RR_SETTLE_DELAY_MS = 150L;
    private static final long MEMC_UNWIND_DELAY_MS = 250L;

    private static final Pattern PARAMS_PREFIX_PATTERN =
            Pattern.compile("^params_[a-zA-Z0-9_]+\\s*:\\s*(.*)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern IRISCONFIG_PREFIX_PATTERN =
            Pattern.compile("^(?:/(?:odm|vendor)/bin/)?irisConfig\\s+(.*)$", Pattern.CASE_INSENSITIVE);

    private static final String KEY_PEAK_REFRESH_RATE = Settings.System.PEAK_REFRESH_RATE;
    private static final String KEY_MIN_REFRESH_RATE = Settings.System.MIN_REFRESH_RATE;
    private static final float MEMC_REFRESH_RATE = 120f;

    private static final Object sLock = new Object();
    private static float sSavedMinRefreshRate = 0f;
    private static float sSavedPeakRefreshRate = 120f;
    private static boolean sSavedRefreshRate = false;
    private static long sRefreshRateGen = 0L;

    private final Context mContext;
    private final SharedPreferences mSharedPrefs;
    protected static volatile boolean isAppInList = false;

    private static final class IrisCommand {
        final int type;
        final int[] values;

        IrisCommand(int type, int[] values) {
            this.type = type;
            this.values = values;
        }
    }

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
     * Parses full Iris per-app configuration text into normalized IrisCommand entries.
     * Supports:
     * - Full irisConfig / Iris Helper lines: "258 4 40 -1 34 -1 3 60", "267 2 3 17", "273 2 1 3", "47 1 13"
     * - Iris Helper file lines: "app: ...", "params_a: ...", "END", "# comment"
     * - Commands without params_amount: "258 40 -1 34 -1 3 60", "267 3 17"
     * - Compact wire format: "258:40,-1,34,-1,3,60;267:3,17"
     * - Legacy bare type-258 payload: "10,-1,50,-1,0,60" or "10 -1 50 -1 0 60"
     */
    private static List<IrisCommand> parseCommands(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || "off".equalsIgnoreCase(trimmed) || "0".equals(trimmed)) {
            return null;
        }

        List<IrisCommand> commands = new ArrayList<>();
        String[] lines = trimmed.split("\\r?\\n");
        for (String rawLine : lines) {
            String line = rawLine == null ? "" : rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String lower = line.toLowerCase(Locale.ROOT);
            if ("end".equals(lower) || lower.startsWith("app:") || lower.matches("^app\\s*:.*")) {
                continue;
            }

            Matcher paramsMatcher = PARAMS_PREFIX_PATTERN.matcher(line);
            if (paramsMatcher.matches()) {
                line = paramsMatcher.group(1).trim();
                if (line.isEmpty()) {
                    return null;
                }
            }

            String[] segments = line.split(";");
            for (String rawSeg : segments) {
                String seg = rawSeg == null ? "" : rawSeg.trim();
                if (seg.isEmpty()) {
                    return null;
                }
                IrisCommand cmd = parseSingleCommand(seg);
                if (cmd == null) {
                    return null;
                }
                commands.add(cmd);
                if (commands.size() > MAX_CMDS) {
                    return null;
                }
            }
        }

        if (commands.isEmpty()) {
            return null;
        }
        if (commands.size() == 1 && commands.get(0).type == IRIS_TYPE_MEMC
                && commands.get(0).values[0] <= 0) {
            return null;
        }
        return commands;
    }

    private static IrisCommand parseSingleCommand(String segment) {
        String seg = segment.trim();
        Matcher irisCfgMatcher = IRISCONFIG_PREFIX_PATTERN.matcher(seg);
        if (irisCfgMatcher.matches()) {
            seg = irisCfgMatcher.group(1).trim();
        }
        if (seg.isEmpty()) {
            return null;
        }

        int colonIdx = seg.indexOf(':');
        if (colonIdx >= 0) {
            String typeStr = seg.substring(0, colonIdx).trim();
            String valsStr = seg.substring(colonIdx + 1).trim();
            if (typeStr.isEmpty() || valsStr.isEmpty()) {
                return null;
            }
            int type;
            try {
                type = Integer.parseInt(typeStr);
            } catch (NumberFormatException e) {
                return null;
            }
            if (type < 0) {
                return null;
            }
            String stripped = valsStr.replaceAll("^[,\\s]+", "").replaceAll("[,\\s]+$", "");
            if (stripped.isEmpty()) {
                return null;
            }
            int[] values = parseIntArray(stripped.split("[,\\s]+"), 0);
            return values != null ? new IrisCommand(type, values) : null;
        }

        if (seg.indexOf(',') >= 0) {
            String stripped = seg.replaceAll("^[,\\s]+", "").replaceAll("[,\\s]+$", "");
            if (stripped.isEmpty()) {
                return null;
            }
            String[] tokens = stripped.split("[,\\s]+");
            if (tokens.length >= 2 && "258".equals(tokens[0])) {
                int startIdx = resolveCommandStartIndex(IRIS_TYPE_MEMC, tokens);
                if (startIdx < 0) {
                    return null;
                }
                int[] values = parseIntArray(tokens, startIdx);
                return values != null ? new IrisCommand(IRIS_TYPE_MEMC, values) : null;
            }
            // Bare legacy comma-separated type-258 payloads either have 1 value or Param 1 == -1.
            // Reject ambiguous non-258 comma inputs (e.g. "267,3,17" missing ':').
            if (tokens.length >= 2 && !"-1".equals(tokens[1])) {
                return null;
            }
            int[] values = parseIntArray(tokens, 0);
            return values != null ? new IrisCommand(IRIS_TYPE_MEMC, values) : null;
        }

        String[] wsTokens = seg.split("\\s+");
        if (wsTokens.length == 1) {
            int[] values = parseIntArray(wsTokens, 0);
            return values != null ? new IrisCommand(IRIS_TYPE_MEMC, values) : null;
        }

        // Legacy bare space-separated 258 payload ("10 -1 50 -1 0 60"): Param 1 is -1.
        if (!"258".equals(wsTokens[0]) && "-1".equals(wsTokens[1])) {
            int[] values = parseIntArray(wsTokens, 0);
            return values != null ? new IrisCommand(IRIS_TYPE_MEMC, values) : null;
        }

        int type;
        try {
            type = Integer.parseInt(wsTokens[0]);
        } catch (NumberFormatException e) {
            return null;
        }
        if (type < 0) {
            return null;
        }

        int startIdx = resolveCommandStartIndex(type, wsTokens);
        if (startIdx < 0) {
            return null;
        }
        int[] values = parseIntArray(wsTokens, startIdx);
        return values != null ? new IrisCommand(type, values) : null;
    }

    private static int resolveCommandStartIndex(int type, String[] tokens) {
        if (tokens.length < 2) {
            return -1;
        }
        if (tokens.length < 3) {
            return 1;
        }

        // For type 258, Param 1 is always -1; if tokens[2] is -1, tokens[1] is Param 0 (no count).
        if (type == IRIS_TYPE_MEMC && "-1".equals(tokens[2])) {
            return 1;
        }

        int maybeCount;
        int firstRest;
        try {
            maybeCount = Integer.parseInt(tokens[1]);
            firstRest = Integer.parseInt(tokens[2]);
        } catch (NumberFormatException e) {
            return -1;
        }

        int remCount = tokens.length - 2;
        int nonMinusOne = 0;
        for (int i = 2; i < tokens.length; i++) {
            try {
                if (Integer.parseInt(tokens[i]) != -1) {
                    nonMinusOne++;
                }
            } catch (NumberFormatException e) {
                return -1;
            }
        }

        // Disambiguate "273 1 3" (type=273, p0=1, p1=3) from "273 1 0" / "273 1 1".
        boolean srTwoArgShorthand = (type == IRIS_TYPE_SR && remCount == 1
                && maybeCount == 1 && firstRest > 1);
        if (!srTwoArgShorthand && (maybeCount == remCount
                || (maybeCount >= 0 && maybeCount == nonMinusOne))) {
            return 2;
        }

        // Handle irisConfig examples where params_amount is slightly smaller than tokens
        // (e.g. "258 6 10 -1 3 -1 1 30 0" or "273 1 1 0").
        if (type == IRIS_TYPE_MEMC && remCount >= 2 && "-1".equals(tokens[3])
                && maybeCount >= 1 && maybeCount <= remCount + 1) {
            return 2;
        }
        if (type == IRIS_TYPE_SR && maybeCount == 1 && remCount == 2
                && (firstRest == 0 || firstRest == 1)) {
            return 2;
        }
        return 1;
    }

    private static int[] parseIntArray(String[] tokens, int startIdx) {
        int count = tokens.length - startIdx;
        if (count <= 0 || count > MAX_CMD_VALS) {
            return null;
        }
        int[] values = new int[count];
        for (int i = 0; i < count; i++) {
            String tok = tokens[startIdx + i].trim();
            if (tok.isEmpty()) {
                return null;
            }
            try {
                values[i] = Integer.parseInt(tok);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return values;
    }

    private static String serializeCommands(List<IrisCommand> commands) {
        StringBuilder sb = new StringBuilder();
        if (commands.size() == 1 && commands.get(0).type == IRIS_TYPE_MEMC) {
            int[] values = commands.get(0).values;
            for (int i = 0; i < values.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(values[i]);
            }
        } else {
            for (int c = 0; c < commands.size(); c++) {
                if (c > 0) {
                    sb.append(';');
                }
                IrisCommand cmd = commands.get(c);
                sb.append(cmd.type).append(':');
                for (int i = 0; i < cmd.values.length; i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    sb.append(cmd.values[i]);
                }
            }
        }
        return sb.length() <= MAX_PROP_VALUE_LEN ? sb.toString() : null;
    }

    /**
     * Normalizes full Iris commands (258/267/273/47/etc.) or legacy type-258 payloads
     * into a compact wire payload accepted by sys.display.iris.memc_request.
     * Returns null if malformed, disabled, or exceeding property length limits.
     */
    public static String normalizeMemcRequest(String raw) {
        List<IrisCommand> commands = parseCommands(raw);
        if (commands == null) {
            return null;
        }
        return serializeCommands(commands);
    }

    private static boolean needsRefreshRatePin(String normalizedPayload) {
        List<IrisCommand> commands = parseCommands(normalizedPayload);
        if (commands == null) {
            return false;
        }
        for (IrisCommand cmd : commands) {
            if (cmd.type == IRIS_TYPE_MEMC && cmd.values.length > 0 && cmd.values[0] != 0) {
                return true;
            }
        }
        return false;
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
        executeDefaultConfigAsync();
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

    private static boolean commandsMatch(IrisCommand a, IrisCommand b) {
        if (a == null || b == null || a.type != b.type || a.values.length != b.values.length) {
            return false;
        }
        for (int i = 0; i < a.values.length; i++) {
            if (a.values[i] != b.values[i]) {
                return false;
            }
        }
        return true;
    }

    protected String getEditableConfigForPackage(String packageName) {
        String cfg = getConfigForPackage(packageName);
        if (cfg == null) {
            return null;
        }
        List<IrisCommand> commands = parseCommands(cfg);
        if (commands == null) {
            return cfg;
        }
        StringBuilder sb = new StringBuilder();
        for (int c = 0; c < commands.size(); c++) {
            if (c > 0) {
                sb.append('\n');
            }
            IrisCommand cmd = commands.get(c);
            StringBuilder line = new StringBuilder();
            line.append(cmd.type).append(' ').append(cmd.values.length);
            for (int v : cmd.values) {
                line.append(' ').append(v);
            }
            String candidate = line.toString();
            if (commandsMatch(cmd, parseSingleCommand(candidate))) {
                sb.append(candidate);
            } else {
                sb.append(cmd.type).append(':');
                for (int i = 0; i < cmd.values.length; i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    sb.append(cmd.values[i]);
                }
            }
        }
        return sb.toString();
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
        long gen;
        synchronized (sLock) {
            needRestore = sSavedRefreshRate;
            gen = sRefreshRateGen;
        }
        if (needRestore) {
            try {
                Thread.sleep(MEMC_UNWIND_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            restoreOriginalRefreshRate(gen);
        }
    }

    protected void executeDefaultConfigAsync() {
        isAppInList = false;
        setPropertyValue(PROP_MEMC_REQUEST, MEMC_OFF);
        final boolean needRestore;
        final long gen;
        synchronized (sLock) {
            needRestore = sSavedRefreshRate;
            gen = sRefreshRateGen;
        }
        if (needRestore) {
            new Thread(() -> {
                try {
                    Thread.sleep(MEMC_UNWIND_DELAY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                restoreOriginalRefreshRate(gen);
            }, "MemcUnwindRestore").start();
        }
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

        isAppInList = true;
        if (needsRefreshRatePin(payload)) {
            synchronized (sLock) {
                sRefreshRateGen++;
                if (!sSavedRefreshRate) {
                    saveOriginalRefreshRate();
                }
            }
            // Pin 120 Hz before writing memc_request so HWC sees stable timing first.
            setRefreshRateFixed();
            try {
                Thread.sleep(RR_SETTLE_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            setPropertyValue(PROP_MEMC_REQUEST, payload);
        } else {
            setPropertyValue(PROP_MEMC_REQUEST, payload);
            boolean needRestore;
            long gen;
            synchronized (sLock) {
                needRestore = sSavedRefreshRate;
                gen = sRefreshRateGen;
            }
            if (needRestore) {
                try {
                    Thread.sleep(MEMC_UNWIND_DELAY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                restoreOriginalRefreshRate(gen);
            }
        }
    }

    private void saveOriginalRefreshRate() {
        try {
            float min = Settings.System.getFloat(mContext.getContentResolver(), KEY_MIN_REFRESH_RATE, 0f);
            float peak = Settings.System.getFloat(mContext.getContentResolver(), KEY_PEAK_REFRESH_RATE, 120f);
            sSavedMinRefreshRate = min;
            sSavedPeakRefreshRate = peak;
            sSavedRefreshRate = true;
        } catch (Exception e) {
            sSavedRefreshRate = false;
        }
    }

    private void restoreOriginalRefreshRate(long expectedGen) {
        synchronized (sLock) {
            if (!sSavedRefreshRate || sRefreshRateGen != expectedGen) {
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
