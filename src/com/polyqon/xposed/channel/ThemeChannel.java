// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module — original code, no third-party sources.
package com.polyqon.xposed.channel;

import android.app.WallpaperColors;
import android.app.WallpaperManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.Settings;
import android.util.Base64;
import android.util.TypedValue;
import android.util.Xml;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.StringReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

/**
 * Module side of the theme family channel.
 *
 * <p>Wire contract (fixed): the app calls {@code ConfigProvider.call(method, arg)}
 * with {@code method = "theme.<action>"} and a JSON object as {@code arg}; this
 * class answers with a {@link Bundle} whose {@code "json"} key holds
 * {@code {"ok":true,...}} or {@code {"ok":false,"error":"..."}}. Every action
 * either uses a framework API or reports why it cannot; nothing here starts a
 * process, runs a shell, or asks for {@code su}.
 *
 * <p>Where the old app.js did privileged file/overlay work through
 * {@code sh()} (staging under {@code /data/local/tmp}, {@code cmd overlay
 * fabricate/enable/disable}, timer scripts), this channel does the same work
 * in-process:
 * <ul>
 *   <li>staging and persistence live in the module host's private data dir
 *       ({@code Context#getFilesDir()/polyqon-theme}) instead of a world
 *       readable tmp dir;</li>
 *   <li>overlays are registered and enabled through
 *       {@code OverlayManager}/{@code FabricatedOverlay} (the API SystemUI
 *       itself uses for Monet), never through {@code cmd overlay};</li>
 *   <li>preview timers are {@link Handler} callbacks in the SystemUI process,
 *       not detached shell scripts;</li>
 *   <li>wallpaper colours come from {@link WallpaperManager}, not from
 *       {@code /data/system} files.</li>
 * </ul>
 *
 * <p>The overlay classes are hidden platform API, so they are resolved
 * reflectively and cached, exactly like the module's existing {@code RroEngine}
 * does; any refusal is reported as an error string, never thrown into
 * SystemUI. Module config access ({@code Prefs}/{@code Config}) is resolved
 * reflectively too, so this file compiles on its own against the public SDK
 * and degrades to the file transport when the remote store is absent.
 */
public final class ThemeChannel {

    /** Overlay owner for everything this channel fabricates. */
    private static final String OWNER = "com.polyqon.xposed";

    /** Target packages the PolyQon theme may overlay (app.js OVERLAY_TARGETS values). */
    private static final Set<String> TARGETS = new HashSet<>(Arrays.asList(
            "android", "com.android.systemui"));

    /** Fixed persisted file names, app.js THEME_FILE (415-419). */
    private static final Map<String, String> THEME_FILE = new HashMap<>();

    /** Material colour tokens probed for per-app overlays, app.js APPTHEME_TOKENS (3630-3637). */
    private static final String[] APPTHEME_TOKENS = {
            "color/m3_sys_color_light_primary", "color/m3_sys_color_light_secondary",
            "color/m3_sys_color_light_tertiary", "color/m3_sys_color_light_primary_container",
            "color/m3_sys_color_dark_primary", "color/m3_sys_color_dark_secondary",
            "color/m3_sys_color_dark_tertiary", "color/m3_sys_color_dark_primary_container",
            "color/system_accent1_500", "color/system_accent1_200", "color/system_accent1_100",
            "color/system_accent2_500", "color/system_accent3_500", "color/system_neutral1_500"
    };

    static {
        THEME_FILE.put("PolyQonSystem", "framework.xml");
        THEME_FILE.put("PolyQonSystemUI", "systemui.xml");
        THEME_FILE.put("PolyQonGradient", "gradient.xml");
    }

    /** Preview timers, keyed by overlay name, so a second preview cancels the first. */
    private static final Map<String, Runnable> TIMERS = new HashMap<>();

    private static volatile OverlayApi OVERLAY;
    private static final Object OVERLAY_LOCK = new Object();

    private ThemeChannel() {
    }

    // ------------------------------------------------------------------ entry

    /** The one entry the shared registrar calls. */
    public static Bundle dispatch(String action, String argJson) {
        try {
            JSONObject arg = (argJson == null || argJson.trim().isEmpty())
                    ? new JSONObject() : new JSONObject(argJson);
            String a = action == null ? "" : action;
            if (a.startsWith("theme.")) a = a.substring("theme.".length());
            switch (a) {
                case "get":            return get(arg);
                case "set":            return set(arg);
                case "stage":          return stage(arg);
                case "persist":        return persist(arg);
                case "preview":        return preview(arg);
                case "gradient":       return gradient(arg);
                case "app-apply":      return appApply(arg);
                case "app-preview":    return appPreview(arg);
                case "app-remove":     return appRemove(arg);
                case "mark-enabled":   return markEnabled();
                case "clean":          return clean();
                case "clear-files":    return clearFiles();
                case "wallpaper":      return wallpaper();
                case "qonnect-status": return qonnectStatus();
                default:               return fail("unknown theme action: " + action);
            }
        } catch (Throwable t) {
            return fail(describe(t));
        }
    }

    // -------------------------------------------------------- config get/set

    /**
     * {@code theme.get} - {@code {keys:[...]} or {all:true}}.
     *
     * <p>Replaces the config-file read ({@code cat /data/local/tmp/polyqon-xposed.conf},
     * app.js:6878): the remote store is the module's source of truth and the
     * file is only its fallback.
     */
    private static Bundle get(JSONObject arg) throws Exception {
        JSONObject values = new JSONObject();
        JSONArray missing = new JSONArray();
        if (arg.optBoolean("all", false)) {
            Map<String, String> all = prefsAll();
            if (all == null) return fail("all:true needs the remote store (pass explicit keys)");
            for (Map.Entry<String, String> e : all.entrySet()) values.put(e.getKey(), e.getValue());
        } else {
            JSONArray keys = arg.optJSONArray("keys");
            if (keys == null) return fail("pass keys:[...] or all:true");
            for (int i = 0; i < keys.length(); i++) {
                String key = keys.optString(i, "");
                if (key.isEmpty()) continue;
                String value = cfgGet(key);
                if (value == null) missing.put(key);
                else values.put(key, value);
            }
        }
        JSONObject out = okJson();
        out.put("values", values);
        out.put("missing", missing);
        out.put("source", cfgSource());
        return reply(out);
    }

    /**
     * {@code theme.set} - {@code {pairs:{key:"value",...}}}.
     *
     * <p>Replaces the remote push + file rewrite of the tweak writer
     * (app.js:7104-7136). Null values are skipped exactly like
     * {@code pqPushRemote} does (app.js:131-135). Each key is written through
     * the module's {@code Prefs.put}, so the live listener re-applies the
     * change without a restart.
     */
    private static Bundle set(JSONObject arg) throws Exception {
        JSONObject pairs = arg.optJSONObject("pairs");
        if (pairs == null) return fail("pass pairs:{key:value}");
        int written = 0;
        JSONArray failed = new JSONArray();
        java.util.Iterator<String> it = pairs.keys();
        while (it.hasNext()) {
            String key = it.next();
            Object value = pairs.opt(key);
            if (key.isEmpty() || value == null || value == JSONObject.NULL) continue;
            if (cfgPut(key, String.valueOf(value))) written++;
            else failed.put(key);
        }
        if (written == 0 && failed.length() > 0) {
            return fail("the remote store is not bound; nothing was written");
        }
        JSONObject out = okJson();
        out.put("written", written);
        out.put("failed", failed);
        out.put("source", cfgSource());
        return reply(out);
    }

    // ----------------------------------------------------- staging / persist

    /**
     * {@code theme.stage} - {@code {name,target,xml}}.
     *
     * <p>Replaces {@code stageOverlay} (app.js:371-412), which wrote the XML to
     * {@code /data/local/tmp/polyqon-stage} through root. The XML is validated
     * here with the same rules as {@code validateOverlayXml} (app.js:272-322):
     * fixed target allow-list, well-formed {@code <overlay><item target value/>},
     * unique targets, {@code color/*} values #AARRGGBB, {@code drawable/*}
     * values inside the module's own theme dir.
     */
    private static Bundle stage(JSONObject arg) throws Exception {
        Context ctx = context();
        if (ctx == null) return fail("no context");
        String name = arg.optString("name", "");
        String target = arg.optString("target", "");
        String xml = arg.optString("xml", "");
        if (!validName(name)) return fail("invalid overlay name");
        List<Item> items = parseItems(ctx, xml, target);
        File file = new File(stageDir(ctx), name + ".xml");
        writeText(file, xml);
        JSONObject out = okJson();
        out.put("name", name);
        out.put("target", target);
        out.put("path", file.getAbsolutePath());
        out.put("bytes", file.length());
        out.put("items", itemsJson(items));
        return reply(out);
    }

    /**
     * {@code theme.persist} - {@code {name}}.
     *
     * <p>Replaces {@code persistThemeFile} (app.js:420-425): copies the staged
     * XML into the theme dir under the fixed name the boot guard reads.
     */
    private static Bundle persist(JSONObject arg) throws Exception {
        Context ctx = context();
        if (ctx == null) return fail("no context");
        String name = arg.optString("name", "");
        if (!validName(name)) return fail("invalid overlay name");
        File staged = new File(stageDir(ctx), name + ".xml");
        if (!staged.isFile()) return fail("nothing staged for " + name);
        String file = THEME_FILE.containsKey(name) ? THEME_FILE.get(name) : name + ".xml";
        File dest = new File(themeDir(ctx), file);
        copy(staged, dest);
        JSONObject out = okJson();
        out.put("name", name);
        out.put("path", dest.getAbsolutePath());
        out.put("bytes", dest.length());
        return reply(out);
    }

    // ------------------------------------------------------------ previews

    /**
     * {@code theme.preview} - {@code {name,target,xml,seconds}}.
     *
     * <p>Replaces {@code previewOnPhone} (app.js:3416-3450): fabricate + enable
     * the overlay and revert on a timer. The timer is a Handler callback in
     * this process, so the revert no longer needs a detached shell script.
     */
    private static Bundle preview(JSONObject arg) throws Exception {
        Context ctx = context();
        if (ctx == null) return fail("no context");
        String name = arg.optString("name", "PolyQonPreview");
        String target = arg.optString("target", "");
        String xml = arg.optString("xml", "");
        int seconds = clamp(arg.optInt("seconds", 10), 3, 60);
        if (!validName(name)) return fail("invalid overlay name");
        List<Item> items = parseItems(ctx, xml, target);
        applyOverlay(ctx, name, target, items, true);
        scheduleRevert(ctx, target, name, seconds);
        JSONObject out = okJson();
        out.put("name", name);
        out.put("target", target);
        out.put("seconds", seconds);
        out.put("revert", true);
        return reply(out);
    }

    // ------------------------------------------------------------ gradient

    /**
     * {@code theme.gradient} - {@code {pngBase64,xml,enable}}.
     *
     * <p>Replaces the write half of {@code applyGradientCmd}
     * (app.js:1454-1502): the WebView still draws the PNG (canvas), the module
     * verifies its signature, stores it in the theme dir and applies the
     * {@code PolyQonGradient} overlay in-process.
     */
    private static Bundle gradient(JSONObject arg) throws Exception {
        Context ctx = context();
        if (ctx == null) return fail("no context");
        String b64 = arg.optString("pngBase64", "");
        String xml = arg.optString("xml", "");
        boolean enable = arg.optBoolean("enable", true);
        if (b64.isEmpty()) return fail("pngBase64 is required");
        byte[] png = Base64.decode(b64, Base64.DEFAULT);
        if (png.length < 8 || (png[0] & 0xff) != 0x89 || png[1] != 0x50 || png[2] != 0x4e
                || png[3] != 0x47 || png[4] != 0x0d || png[5] != 0x0a
                || png[6] != 0x1a || png[7] != 0x0a) {
            return fail("gradient PNG is not valid");
        }
        File pngFile = new File(themeDir(ctx), "gradient.png");
        writeBytes(pngFile, png);
        List<Item> items = parseItems(ctx, xml, "android");
        boolean applied = false;
        if (enable) {
            applyOverlay(ctx, "PolyQonGradient", "android", items, true);
            applied = true;
        }
        JSONObject out = okJson();
        out.put("path", pngFile.getAbsolutePath());
        out.put("bytes", png.length);
        out.put("applied", applied);
        return reply(out);
    }

    // ------------------------------------------------------------ per-app

    /**
     * {@code theme.app-apply} - {@code {pkg,colour,tokens?,seconds?}}.
     *
     * <p>Replaces {@code applyAppThemeTo} (app.js:3696-3745): probes the Material
     * tokens the package publishes, fabricates one overlay for that package,
     * enables it and reads the first token back. The overlay name matches
     * {@code appOverlayName} (app.js:3644) so an old app overlay is replaced,
     * not duplicated.
     */
    private static Bundle appApply(JSONObject arg) throws Exception {
        Context ctx = context();
        if (ctx == null) return fail("no context");
        String pkg = arg.optString("pkg", "");
        String hex = arg.optString("colour", "").trim();
        if (!pkg.matches("[A-Za-z0-9_.]{1,120}")) return fail("bad package");
        if (!hex.matches("#[0-9a-fA-F]{6}")) return fail("colour must be #rrggbb");
        String name = arg.optString("name", appOverlayName(pkg));
        if (!validName(name)) return fail("invalid overlay name");
        List<String> tokens = new ArrayList<>();
        JSONArray given = arg.optJSONArray("tokens");
        if (given != null) {
            for (int i = 0; i < given.length(); i++) tokens.add(given.optString(i, ""));
        } else {
            tokens = probeTokens(ctx, pkg);
        }
        tokens.removeAll(Arrays.asList("", null));
        if (tokens.isEmpty()) return fail("no Material colour tokens found in " + pkg);
        int argb = 0xff000000 | Integer.parseInt(hex.substring(1), 16);
        List<Item> items = new ArrayList<>();
        for (String token : tokens) items.add(new Item(token, String.format(Locale.US, "#%08x", argb)));
        applyOverlay(ctx, name, pkg, items, true);
        String lookup = lookup(ctx, pkg, tokens.get(0));
        JSONObject out = okJson();
        out.put("pkg", pkg);
        out.put("name", name);
        out.put("tokens", tokens.size());
        out.put("enabled", true);
        out.put("lookup", lookup == null ? JSONObject.NULL : lookup);
        return reply(out);
    }

    /**
     * {@code theme.app-preview} - {@code {pkg,colour,tokens?,seconds}}.
     *
     * <p>Replaces {@code previewAppTheme} (app.js:3748-3786): same overlay with a
     * {@code pq_prev_*} name and a Handler timer that disables it.
     */
    private static Bundle appPreview(JSONObject arg) throws Exception {
        Context ctx = context();
        if (ctx == null) return fail("no context");
        String pkg = arg.optString("pkg", "");
        String hex = arg.optString("colour", "").trim();
        if (!pkg.matches("[A-Za-z0-9_.]{1,120}")) return fail("bad package");
        if (!hex.matches("#[0-9a-fA-F]{6}")) return fail("colour must be #rrggbb");
        int seconds = clamp(arg.optInt("seconds", 10), 3, 60);
        String name = "pq_prev_" + sanitize(pkg, 30);
        List<String> tokens = new ArrayList<>();
        JSONArray given = arg.optJSONArray("tokens");
        if (given != null) {
            for (int i = 0; i < given.length(); i++) tokens.add(given.optString(i, ""));
        } else {
            tokens = probeTokens(ctx, pkg);
        }
        tokens.removeAll(Arrays.asList("", null));
        if (tokens.isEmpty()) return fail("no Material colour tokens found in " + pkg);
        int argb = 0xff000000 | Integer.parseInt(hex.substring(1), 16);
        List<Item> items = new ArrayList<>();
        for (String token : tokens) items.add(new Item(token, String.format(Locale.US, "#%08x", argb)));
        applyOverlay(ctx, name, pkg, items, true);
        scheduleRevert(ctx, pkg, name, seconds);
        JSONObject out = okJson();
        out.put("pkg", pkg);
        out.put("name", name);
        out.put("tokens", tokens.size());
        out.put("seconds", seconds);
        out.put("revert", true);
        return reply(out);
    }

    /**
     * {@code theme.app-remove} - {@code {pkg}}.
     *
     * <p>Replaces {@code removeAppTheme} and the disable loop in
     * {@code renderAppThemeList} (app.js:3788-3821): disables the app's
     * overlays and deletes their staged XML.
     */
    private static Bundle appRemove(JSONObject arg) throws Exception {
        Context ctx = context();
        if (ctx == null) return fail("no context");
        String pkg = arg.optString("pkg", "");
        if (!pkg.matches("[A-Za-z0-9_.]{1,120}")) return fail("bad package");
        String applied = appOverlayName(pkg);
        String previewName = "pq_prev_" + sanitize(pkg, 30);
        boolean a = disableOverlay(ctx, pkg, applied);
        boolean b = disableOverlay(ctx, pkg, previewName);
        JSONArray removed = new JSONArray();
        for (String name : new String[]{applied, previewName}) {
            File f = new File(themeDir(ctx), name + ".xml");
            if (f.delete()) removed.put(f.getAbsolutePath());
        }
        JSONObject out = okJson();
        out.put("pkg", pkg);
        out.put("disabled", (a ? 1 : 0) + (b ? 1 : 0));
        out.put("removed", removed);
        return reply(out);
    }

    // ---------------------------------------------------- markers and files

    /**
     * {@code theme.mark-enabled} - replaces {@code echo 1 > .../enabled}
     * (app.js:3527, 668). The marker lives in the module's theme dir.
     */
    private static Bundle markEnabled() throws Exception {
        Context ctx = context();
        if (ctx == null) return fail("no context");
        File marker = new File(themeDir(ctx), "enabled");
        writeText(marker, "1\n");
        JSONObject out = okJson();
        out.put("path", marker.getAbsolutePath());
        return reply(out);
    }

    /**
     * {@code theme.clean} - replaces {@code rm -rf /data/local/tmp/polyqon-theme}
     * (app.js:5580). Only the module's own theme dir is touched.
     */
    private static Bundle clean() throws Exception {
        Context ctx = context();
        if (ctx == null) return fail("no context");
        int removed = deleteTree(themeDir(ctx));
        JSONObject out = okJson();
        out.put("removed", removed);
        out.put("path", themeDir(ctx).getAbsolutePath());
        return reply(out);
    }

    /**
     * {@code theme.clear-files} - the file half of "undo tweaks"
     * (app.js:10254). The remote store is cleared by the provider's existing
     * {@code clear} method; this deletes the config mirrors that live inside
     * the module host's own data dir. {@code /data/local/tmp} is deliberately
     * not touched: SystemUI cannot reach it under SELinux, which is the whole
     * reason the transport exists.
     */
    private static Bundle clearFiles() throws Exception {
        Context ctx = context();
        if (ctx == null) return fail("no context");
        JSONArray removed = new JSONArray();
        for (File f : new File[]{new File(ctx.getDataDir(), "polyqon-xposed.conf"),
                                 new File(ctx.getFilesDir(), "polyqon-xposed.conf")}) {
            if (f.isFile() && f.delete()) removed.put(f.getAbsolutePath());
        }
        JSONObject out = okJson();
        out.put("removed", removed);
        out.put("note", "/data/local/tmp is owned by the root helper, not the module process");
        return reply(out);
    }

    // ------------------------------------------------------------ wallpaper

    /**
     * {@code theme.wallpaper} - replaces the {@code /data/system} reads in
     * {@code wallpaperImagePicks}/{@code wallpaperPicks} (app.js:6141-6210).
     * The system's own palette answers first ({@code WallpaperManager.getWallpaperColors});
     * only when it is empty is the wallpaper bitmap sampled in-process.
     */
    private static Bundle wallpaper() throws Exception {
        Context ctx = context();
        if (ctx == null) return fail("no context");
        JSONArray colors = new JSONArray();
        String source = "none";
        WallpaperManager wm = (WallpaperManager) ctx.getSystemService(Context.WALLPAPER_SERVICE);
        if (wm == null) return fail("no WallpaperManager");
        if (Build.VERSION.SDK_INT >= 27) {
            try {
                WallpaperColors wc = wm.getWallpaperColors(WallpaperManager.FLAG_SYSTEM);
                if (wc == null) wc = wm.getWallpaperColors(WallpaperManager.FLAG_LOCK);
                if (wc != null) {
                    addColor(colors, wc.getPrimaryColor());
                    addColor(colors, wc.getSecondaryColor());
                    addColor(colors, wc.getTertiaryColor());
                    if (colors.length() > 0) source = "wallpaper-colors";
                }
            } catch (Throwable ignored) {
                // fall through to the bitmap sample
            }
        }
        if (colors.length() == 0) {
            try {
                Drawable d = wm.getDrawable();
                if (d != null) {
                    colors = samplePicks(d);
                    if (colors.length() > 0) source = "wallpaper-bitmap";
                }
            } catch (Throwable ignored) {
                // report what we have
            }
        }
        JSONObject out = okJson();
        out.put("colors", colors);
        out.put("source", source);
        return reply(out);
    }

    /** Hue-bucket picker over an 84x84 copy of the wallpaper, weights by saturation. */
    private static JSONArray samplePicks(Drawable d) {
        JSONArray out = new JSONArray();
        try {
            int n = 84;
            Bitmap bmp = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            d.setBounds(0, 0, n, n);
            d.draw(canvas);
            float[][] buckets = new float[30][4];
            float[] hsv = new float[3];
            for (int y = 0; y < n; y++) {
                for (int x = 0; x < n; x++) {
                    int px = bmp.getPixel(x, y);
                    Color.colorToHSV(px, hsv);
                    if (hsv[1] < 0.15f || hsv[2] < 0.08f) continue;
                    int k = Math.round(hsv[0] / 12f) % 30;
                    buckets[k][0] += Color.red(px) * hsv[1];
                    buckets[k][1] += Color.green(px) * hsv[1];
                    buckets[k][2] += Color.blue(px) * hsv[1];
                    buckets[k][3] += hsv[1];
                }
            }
            bmp.recycle();
            boolean[] used = new boolean[30];
            for (int pick = 0; pick < 3; pick++) {
                int best = -1;
                for (int k = 0; k < 30; k++) {
                    if (used[k] || buckets[k][3] <= 0) continue;
                    if (best < 0 || buckets[k][3] > buckets[best][3]) best = k;
                }
                if (best < 0) break;
                used[best] = true;
                float w = buckets[best][3];
                int r = Math.round(buckets[best][0] / w);
                int g = Math.round(buckets[best][1] / w);
                int b = Math.round(buckets[best][2] / w);
                int max = Math.max(r, Math.max(g, b));
                if (max > 224) { r = r * 224 / max; g = g * 224 / max; b = b * 224 / max; }
                int min = Math.min(r, Math.min(g, b));
                if (min < 40 && max > 0) {
                    int bump = 40 - min;
                    r = Math.min(255, r + bump); g = Math.min(255, g + bump); b = Math.min(255, b + bump);
                }
                out.put(String.format(Locale.US, "#%02x%02x%02x", r, g, b));
            }
        } catch (Throwable ignored) {
            // an empty array is an honest answer
        }
        return out;
    }

    private static void addColor(JSONArray out, Color c) {
        if (c == null) return;
        try {
            out.put(String.format(Locale.US, "#%06x", c.toArgb() & 0xffffff));
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------- qonnect

    /**
     * {@code theme.qonnect-status} - the readable half of the desktop link
     * (app.js:5115-5227, 5468-5475). The Play build guides the user to
     * Developer options for the toggle; the address and port are reported here
     * from the framework instead of {@code ip addr} / {@code getprop}.
     */
    private static Bundle qonnectStatus() throws Exception {
        Context ctx = context();
        if (ctx == null) return fail("no context");
        String address = null;
        try {
            WifiManager wifi = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            WifiInfo info = wifi == null ? null : wifi.getConnectionInfo();
            int ip = info == null ? 0 : info.getIpAddress();
            if (ip != 0) {
                address = String.format(Locale.US, "%d.%d.%d.%d",
                        ip & 0xff, (ip >> 8) & 0xff, (ip >> 16) & 0xff, (ip >> 24) & 0xff);
            }
        } catch (Throwable ignored) {
        }
        String wireless = null;
        try {
            wireless = Settings.Global.getString(ctx.getContentResolver(), "adb_wifi_enabled");
        } catch (Throwable ignored) {
        }
        String port = systemProperty("service.adb.tcp.port");
        JSONObject out = okJson();
        out.put("wifiAddress", address == null ? JSONObject.NULL : address);
        out.put("wirelessAdb", wireless == null ? JSONObject.NULL : "1".equals(wireless));
        out.put("port", port == null || port.isEmpty() ? JSONObject.NULL : port);
        out.put("hint", "adb_wifi_enabled and the wireless-debugging port are owned by the system; "
                + "the port is shown on the phone under Developer options > Wireless debugging");
        return reply(out);
    }

    private static String systemProperty(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class);
            Object value = get.invoke(null, key);
            return value instanceof String ? (String) value : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // --------------------------------------------------------- overlay core

    private static void applyOverlay(Context ctx, String name, String target,
                                    List<Item> items, boolean enable) throws Exception {
        OverlayApi api = overlayApi(ctx.getClassLoader());
        Object om = ctx.getSystemService("overlay");
        if (om == null) throw new IllegalStateException("no OverlayManager service");
        Object builder = newBuilder(api, OWNER, name, target);
        List<ParcelFileDescriptor> open = new ArrayList<>();
        try {
            for (Item item : items) {
                String resource = target + ":" + item.target;
                if (item.target.startsWith("color/")) {
                    long value = Long.parseLong(stripHex(item.value), 16);
                    api.setInt.invoke(builder, resource, TypedValue.TYPE_INT_COLOR_ARGB8, (int) value);
                } else {
                    if (api.setPfd == null) {
                        throw new IllegalStateException("this build's overlay API cannot write file resources");
                    }
                    File file = resolveThemeFile(ctx, item.value);
                    ParcelFileDescriptor fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
                    open.add(fd);
                    api.setPfd.invoke(builder, resource, fd, null);
                }
            }
            Object overlay = api.build.invoke(builder);
            Object identifier = api.getIdentifier.invoke(overlay);
            Object txBuilder = api.txBuilderCtor.newInstance();
            api.txRegister.invoke(txBuilder, overlay);
            if (enable) api.txSetEnabled.invoke(txBuilder, identifier, true, 0);
            Object transaction = api.txBuild.invoke(txBuilder);
            api.commit.invoke(om, transaction);
        } finally {
            for (ParcelFileDescriptor fd : open) {
                try {
                    fd.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Builds a FabricatedOverlay.Builder with the parameters this release has.

     * The constructor is not stable across Android releases (API 37 dropped the
      * 3-String one), so the shortest constructor that starts with the three
      * strings is used and any extra parameter gets a default.
     */
    private static Object newBuilder(OverlayApi api, String owner, String name, String target)
            throws Exception {
        Class<?>[] params = api.builderCtor.getParameterTypes();
        Object[] values = new Object[params.length];
        values[0] = owner;
        values[1] = name;
        values[2] = target;
        for (int i = 3; i < params.length; i++) {
            Class<?> p = params[i];
            if (p == String.class) values[i] = "";
            else if (p == int.class) values[i] = 0;
            else if (p == boolean.class) values[i] = false;
            else values[i] = null;
        }
        return api.builderCtor.newInstance(values);
    }

    private static boolean disableOverlay(Context ctx, String target, String name) {
        try {
            OverlayApi api = overlayApi(ctx.getClassLoader());
            Object om = ctx.getSystemService("overlay");
            if (om == null) return false;
            Object identifier = findIdentifier(om, target, name);
            if (identifier == null) identifier = makeIdentifier(api, name);
            if (identifier == null) return false;
            Object txBuilder = api.txBuilderCtor.newInstance();
            api.txSetEnabled.invoke(txBuilder, identifier, false, 0);
            Object transaction = api.txBuild.invoke(txBuilder);
            api.commit.invoke(om, transaction);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Object findIdentifier(Object om, String target, String name) {
        try {
            Method m = om.getClass().getMethod("getOverlayInfosForTarget", String.class);
            Object list = m.invoke(om, target);
            if (!(list instanceof List)) return null;
            for (Object info : (List<?>) list) {
                Method n = info.getClass().getMethod("getOverlayName");
                Method id = info.getClass().getMethod("getOverlayIdentifier");
                if (name.equals(n.invoke(info))) return id.invoke(info);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object makeIdentifier(OverlayApi api, String name) {
        if (api.identifierCtor == null) return null;
        try {
            if (api.identifierCtor.getParameterCount() == 2) {
                return api.identifierCtor.newInstance(OWNER, name);
            }
            return api.identifierCtor.newInstance(OWNER + ":" + name);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void scheduleRevert(Context ctx, String target, String name, int seconds) {
        Handler handler = new Handler(Looper.getMainLooper());
        Runnable previous;
        synchronized (TIMERS) {
            previous = TIMERS.remove(name);
        }
        if (previous != null) handler.removeCallbacks(previous);
        final Context app = ctx;
        Runnable revert = new Runnable() {
            @Override
            public void run() {
                disableOverlay(app, target, name);
                synchronized (TIMERS) {
                    TIMERS.remove(name);
                }
            }
        };
        synchronized (TIMERS) {
            TIMERS.put(name, revert);
        }
        handler.postDelayed(revert, seconds * 1000L);
    }

    /** Resolved once; hidden platform API, so every member is optional. */
    private static final class OverlayApi {
        Constructor<?> builderCtor;
        Constructor<?> txBuilderCtor;
        Constructor<?> identifierCtor;
        Method build;
        Method setInt;
        Method setPfd;
        Method getIdentifier;
        Method txRegister;
        Method txSetEnabled;
        Method txBuild;
        Method commit;
    }

    private static OverlayApi overlayApi(ClassLoader cl) throws Exception {
        synchronized (OVERLAY_LOCK) {
            if (OVERLAY != null) return OVERLAY;
            OverlayApi a = new OverlayApi();
            Class<?> overlay = Class.forName("android.content.om.FabricatedOverlay", false, cl);
            Class<?> builder = Class.forName("android.content.om.FabricatedOverlay$Builder", false, cl);
            Class<?> transaction = Class.forName("android.content.om.OverlayManagerTransaction", false, cl);
            Class<?> manager = Class.forName("android.content.om.OverlayManager", false, cl);
            Class<?> txBuilder = Class.forName("android.content.om.OverlayManagerTransaction$Builder", false, cl);
            Class<?> identifier = Class.forName("android.content.om.OverlayIdentifier", false, cl);
            for (Constructor<?> candidate : builder.getDeclaredConstructors()) {
                Class<?>[] ps = candidate.getParameterTypes();
                if (ps.length >= 3 && ps[0] == String.class && ps[1] == String.class
                        && ps[2] == String.class) {
                    if (a.builderCtor == null || ps.length < a.builderCtor.getParameterTypes().length) {
                        a.builderCtor = candidate;
                    }
                }
            }
            if (a.builderCtor != null) a.builderCtor.setAccessible(true);
            a.build = builder.getMethod("build");
            a.setInt = builder.getMethod("setResourceValue", String.class, int.class, int.class);
            try {
                a.setPfd = builder.getMethod("setResourceValue", String.class, ParcelFileDescriptor.class, String.class);
            } catch (NoSuchMethodException ignored) {
                a.setPfd = null;
            }
            a.txBuilderCtor = txBuilder.getConstructor();
            a.txRegister = txBuilder.getMethod("registerFabricatedOverlay", overlay);
            a.txSetEnabled = txBuilder.getMethod("setEnabled", identifier, boolean.class, int.class);
            a.txBuild = txBuilder.getMethod("build");
            a.getIdentifier = overlay.getMethod("getIdentifier");
            a.commit = manager.getMethod("commit", transaction);
            try {
                a.identifierCtor = identifier.getConstructor(String.class, String.class);
            } catch (NoSuchMethodException e) {
                try {
                    a.identifierCtor = identifier.getConstructor(String.class);
                } catch (NoSuchMethodException ignored) {
                }
            }
            OVERLAY = a;
            return a;
        }
    }

    // ------------------------------------------------------- XML validation

    /** One {@code <item>} of a theme overlay. */
    private static final class Item {
        final String target;
        final String value;

        Item(String target, String value) {
            this.target = target;
            this.value = value;
        }
    }

    /** Same rules as validateOverlayXml (app.js:272-322), enforced on the module side too. */
    private static List<Item> parseItems(Context ctx, String xml, String target) throws Exception {
        if (xml == null || xml.trim().isEmpty()) throw new IllegalArgumentException("the overlay is empty");
        if (target == null || !TARGETS.contains(target)) {
            throw new IllegalArgumentException("target package '" + target + "' is not part of the PolyQon theme");
        }
        List<Item> items = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        XmlPullParser parser = Xml.newPullParser();
        parser.setInput(new StringReader(xml));
        boolean root = false;
        for (int event = parser.getEventType(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
            if (event == XmlPullParser.START_TAG) {
                String tag = parser.getName();
                if (!root) {
                    if (!"overlay".equals(tag)) throw new IllegalArgumentException("root element is <" + tag + ">, expected <overlay>");
                    root = true;
                } else if (!"item".equals(tag)) {
                    throw new IllegalArgumentException("unexpected element <" + tag + "> inside <overlay>");
                } else {
                    String t = trim(parser.getAttributeValue(null, "target"));
                    String v = trim(parser.getAttributeValue(null, "value"));
                    if (!t.matches("(color|drawable)/[A-Za-z0-9_.]+")) {
                        throw new IllegalArgumentException("invalid resource target '" + t + "'");
                    }
                    if (!seen.add(t)) throw new IllegalArgumentException("resource '" + t + "' is written more than once");
                    if (t.startsWith("color/")) {
                        if (!v.matches("(#|0x)[0-9a-fA-F]{8}")) {
                            throw new IllegalArgumentException(t + " has an invalid colour value '" + v + "' (need #AARRGGBB or 0xAARRGGBB)");
                        }
                    } else {
                        resolveThemeFile(ctx, v); // throws when outside the theme dir
                    }
                    items.add(new Item(t, v));
                }
            }
        }
        if (!root) throw new IllegalArgumentException("the overlay XML is not well formed");
        if (items.isEmpty()) throw new IllegalArgumentException("the overlay writes no resources");
        return items;
    }

    // ------------------------------------------------------------- helpers

    private static Context context() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            return app instanceof Context ? (Context) app : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static File themeDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "polyqon-theme");
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    private static File stageDir(Context ctx) {
        File dir = new File(themeDir(ctx), "stage");
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    /** Drawable values are bare file names or paths inside the module's theme dir. */
    private static File resolveThemeFile(Context ctx, String value) {
        if (value == null || value.isEmpty()) throw new IllegalArgumentException("empty file value");
        File dir = themeDir(ctx);
        File file = new File(value);
        if (!file.isAbsolute()) file = new File(dir, value);
        try {
            if (!file.getCanonicalPath().startsWith(dir.getCanonicalPath() + File.separator)) {
                throw new IllegalArgumentException("file value '" + value + "' is outside the theme directory");
            }
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("cannot resolve file value '" + value + "'");
        }
        if (!file.isFile()) throw new IllegalArgumentException("file value '" + value + "' does not exist in the theme directory");
        return file;
    }

    private static boolean validName(String name) {
        return name != null && name.matches("[A-Za-z0-9_.]{1,64}");
    }

    /** app.js appOverlayName (3644-3646). */
    private static String appOverlayName(String pkg) {
        return "pq_app_" + sanitize(pkg, 40);
    }

    private static String sanitize(String value, int max) {
        String s = String.valueOf(value).replaceAll("[^a-z0-9]", "_");
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static List<String> probeTokens(Context ctx, String pkg) {
        List<String> found = new ArrayList<>();
        try {
            Context pc = ctx.createPackageContext(pkg, 0);
            Resources res = pc.getResources();
            for (String token : APPTHEME_TOKENS) {
                int slash = token.indexOf('/');
                String type = token.substring(0, slash);
                String name = token.substring(slash + 1);
                if (res.getIdentifier(name, type, pkg) != 0) found.add(token);
            }
        } catch (Throwable ignored) {
        }
        return found;
    }

    private static String lookup(Context ctx, String pkg, String token) {
        try {
            Context pc = ctx.createPackageContext(pkg, 0);
            Resources res = pc.getResources();
            int slash = token.indexOf('/');
            String type = token.substring(0, slash);
            String name = token.substring(slash + 1);
            int id = res.getIdentifier(name, type, pkg);
            if (id == 0) return null;
            if ("color".equals(type)) {
                return String.format(Locale.US, "#%08x", res.getColor(id, null));
            }
            return "0x" + Integer.toHexString(id);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static String stripHex(String value) {
        String v = trim(value);
        if (v.startsWith("#")) return v.substring(1);
        if (v.startsWith("0x")) return v.substring(2);
        return v;
    }

    private static JSONArray itemsJson(List<Item> items) throws Exception {
        JSONArray out = new JSONArray();
        for (Item item : items) {
            out.put(new JSONObject().put("target", item.target).put("value", item.value));
        }
        return out;
    }

    private static void writeText(File file, String text) throws Exception {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes("UTF-8"));
        }
    }

    private static void writeBytes(File file, byte[] bytes) throws Exception {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
    }

    private static void copy(File from, File to) throws Exception {
        File parent = to.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        try (FileInputStream in = new FileInputStream(from); FileOutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static int deleteTree(File file) {
        if (file == null || !file.exists()) return 0;
        int count = 0;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) count += deleteTree(child);
            }
        }
        if (file.delete()) count++;
        return count;
    }

    // ------------------------------------------------- module config access

    private static Object invokeStatic(String className, String method, Class<?>[] types, Object... args) {
        try {
            Class<?> c = Class.forName(className, true, ThemeChannel.class.getClassLoader());
            return c.getMethod(method, types).invoke(null, args);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String cfgGet(String key) {
        Object remote = invokeStatic("com.polyqon.xposed.Prefs", "get",
                new Class<?>[]{String.class}, key);
        if (remote instanceof String) return (String) remote;
        Object file = invokeStatic("com.polyqon.xposed.Config", "get",
                new Class<?>[]{String.class, String.class}, key, null);
        return file instanceof String ? (String) file : null;
    }

    private static boolean cfgPut(String key, String value) {
        Object r = invokeStatic("com.polyqon.xposed.Prefs", "put",
                new Class<?>[]{String.class, String.class}, key, value);
        return Boolean.TRUE.equals(r);
    }

    private static String cfgSource() {
        Object remote = invokeStatic("com.polyqon.xposed.Prefs", "describe", new Class<?>[]{});
        if (remote instanceof String && !((String) remote).isEmpty()) return (String) remote;
        Object file = invokeStatic("com.polyqon.xposed.Config", "source", new Class<?>[]{});
        return file instanceof String ? (String) file : "file";
    }

    /** Snapshot of the remote store; the store field is the only public way to all keys. */
    private static Map<String, String> prefsAll() {
        try {
            Class<?> c = Class.forName("com.polyqon.xposed.Prefs", true, ThemeChannel.class.getClassLoader());
            Field field = c.getDeclaredField("store");
            field.setAccessible(true);
            Object store = field.get(null);
            if (!(store instanceof SharedPreferences)) return null;
            Map<String, ?> raw = ((SharedPreferences) store).getAll();
            if (raw == null) return null;
            Map<String, String> out = new HashMap<>();
            for (Map.Entry<String, ?> e : raw.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) out.put(e.getKey(), String.valueOf(e.getValue()));
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------- replies

    private static JSONObject okJson() throws Exception {
        return new JSONObject().put("ok", true);
    }

    private static Bundle reply(JSONObject json) {
        Bundle out = new Bundle();
        out.putString("json", json.toString());
        return out;
    }

    private static Bundle fail(String error) {
        try {
            return reply(new JSONObject().put("ok", false).put("error", error == null ? "" : error));
        } catch (Throwable t) {
            Bundle out = new Bundle();
            out.putString("json", "{\"ok\":false,\"error\":\"reply failed\"}");
            return out;
        }
    }

    private static String describe(Throwable t) {
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null || m.isEmpty() ? "" : ": " + m);
    }
}
