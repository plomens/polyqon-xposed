// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module - original code, no third-party sources.
package com.polyqon.xposed.channel;

import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.system.Os;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Boot family of the engine channel: boot-animation status/detection, the
 * external engine-install handoff and the boot-time state a module can report.
 *
 * <p><b>Wire contract.</b> {@code ConfigProvider.call("boot.<op>", argJson)} ->
 * {@code Bundle["json"]} = {@code {"ok":true,...}} or
 * {@code {"ok":false,"error":"..."}}. {@link #dispatch(String, String)} returns
 * that JSON string; the shared registrar puts it in the Bundle. The prefix is
 * accepted with or without the family name ({@code "boot.status"} and
 * {@code "status"} are the same op).
 *
 * <p><b>Ops</b> (the catalog in REINVENTION-PLAN.md section 2.3):
 * {@code status}, {@code verify}, {@code install}, {@code restore},
 * {@code remove}.
 *
 * <p><b>No shell, ever.</b> There is no Runtime.exec, no ProcessBuilder and no
 * su in this class, and no op runs a command. Everything is done with files,
 * hashes, {@link android.system.Os} metadata calls and org.json.
 *
 * <p><b>Where it runs.</b> The provider lives in the module's app process
 * (uid of com.polyqon.xposed), so /data/adb is normally unreadable there.
 * Every reader distinguishes "absent" from "unreadable" and reports the real
 * reason instead of guessing. When the same dispatch runs inside the engine's
 * root helper, the reads and writes succeed because the process is root; the
 * code paths are identical.
 *
 * <p><b>What Java cannot do.</b> There is no mount(2) or umount(2) in the
 * public Android API ({@code android.system.Os} has chmod/chown/setxattr but no
 * mount), so {@code install} stages the payload for the boot module's own
 * post-fs-data.sh to mount at the next boot, and {@code restore}/{@code remove}
 * disable the module without ripping a live bind mount out from under the
 * running system. Both replies say exactly that; nothing reports a mount that
 * was not verified.
 */
public final class BootChannel {

    /**
     * The one entry point the shared registrar calls: the family reply wrapped
     * in a Bundle under {@code "json"} (PROTOCOL.md section 4.2).
     */
    public static Bundle dispatch(String method, String argJson) {
        String json;
        try {
            json = dispatchJson(method, argJson);
        } catch (Throwable t) {
            try {
                json = new JSONObject().put("ok", false).put("error", "internal: " + t).toString();
            } catch (Throwable ignored) {
                json = "{\"ok\":false,\"error\":\"internal\"}";
            }
        }
        if (json == null) json = "{\"ok\":false,\"error\":\"no reply\"}";
        Bundle out = new Bundle();
        out.putString("json", json);
        return out;
    }

    /** Family name on the wire: "boot.<op>". */
    public static final String FAMILY = "boot";

    /** Systemless module written by bootanim-module.sh. */
    private static final String MODULE_DIR = "/data/adb/modules/polyqon_bootanim";
    /** State directory written by bootanim-module.sh. */
    private static final String STATE_DIR = "/data/adb/polyqon_bootanim";
    /** External install page (the user's rule: modules never come from the Play app). */
    private static final String ENGINE_URL = "https://www.getyahrootback.com/";

    /** Every place the firmware may keep a boot animation (bootanim-module.sh:186). */
    private static final String[] MEDIA_DIRS = {
            "/system/media", "/product/media", "/system_ext/media", "/vendor/media"
    };

    /** The only names the firmware plays (bootanim-module.sh valid_name, :124-130). */
    private static final Set<String> ALLOWED_NAMES = new HashSet<>(Arrays.asList(
            "bootanimation.zip",
            "bootsamsung.qmg", "bootsamsungloop.qmg", "bootsamsungloop2.qmg", "shutdown.qmg",
            "sub_bootsamsung.qmg", "sub_bootsamsungloop.qmg", "sub_bootsamsungloop2.qmg",
            "sub_shutdown.qmg"));

    /** Same caps as bootanim-module.sh (MAX_PACK_FILES / MAX_PACK_BYTES). */
    private static final int MAX_FILES = 8;
    private static final long MAX_FILE_BYTES = 64L * 1024 * 1024;
    private static final int MAX_ZIP_ENTRIES = 1000;
    private static final long MAX_ZIP_UNPACKED = 64L * 1024 * 1024;

    private static final String SELINUX_SYSTEM_FILE = "u:object_r:system_file:s0";

    private BootChannel() {
    }

    /**
     * Module side of the wire. Returns the JSON the registrar puts in
     * {@code Bundle["json"]}. Never throws.
     */
    private static String dispatchJson(String action, String argJson) {
        String op = action == null ? "" : action.trim();
        if (op.startsWith(FAMILY + ".")) {
            op = op.substring(FAMILY.length() + 1);
        }
        try {
            JSONObject arg = parseArg(argJson);
            switch (op) {
                case "status":
                    return status();
                case "verify":
                    return verify(arg);
                case "install":
                    return install(arg);
                case "restore":
                    return restore(arg);
                case "remove":
                    return remove(arg);
                default:
                    return error("unknown boot action: '" + op + "'");
            }
        } catch (Throwable t) {
            return error(op + " failed: " + describe(t));
        }
    }

    // ------------------------------------------------------------------ status

    /**
     * Read-only snapshot: module state, installed pack, last boot check,
     * device profile and the external-install handoff. This is the replacement
     * for the old {@code sh()} read in app.js:4198-4205.
     */
    private static String status() throws Exception {
        JSONObject out = ok();
        out.put("family", FAMILY);
        out.put("uid", Process.myUid());
        out.put("root", Process.myUid() == 0);

        JSONObject module = moduleState();
        out.put("module", module);
        out.put("pack", installConf());
        out.put("check", bootCheck());
        JSONObject profile = profile();
        out.put("profile", profile);

        String state = module.optString("state", "unknown");
        JSONObject handoff = new JSONObject();
        handoff.put("url", ENGINE_URL);
        handoff.put("needed", !"installed".equals(state));
        if ("installed".equals(state)) {
            handoff.put("hint", "the boot-animation component is installed");
        } else if ("disabled".equals(state) || "remove-pending".equals(state)) {
            handoff.put("hint", "the boot-animation component is installed but " + state
                    + " - re-enable it (or reinstall the engine) at " + ENGINE_URL);
        } else if ("unreadable".equals(state)) {
            handoff.put("hint", "cannot read " + MODULE_DIR + " without root; the engine root helper answers this state");
        } else {
            handoff.put("hint", "open " + ENGINE_URL + ", install the PolyQon Engine there, come back and re-check");
        }
        out.put("handoff", handoff);
        return out.toString();
    }

    /** Same fields app.js bootStatus read from /data/adb (app.js:4198-4205). */
    private static JSONObject moduleState() {
        JSONObject o = new JSONObject();
        try {
            o.put("dir", MODULE_DIR);
            File mod = new File(MODULE_DIR);
            File adb = new File("/data/adb");
            if (mod.isDirectory() && !isLink(mod)) {
                String state;
                if (new File(mod, "remove").exists()) {
                    state = "remove-pending";
                } else if (new File(mod, "disable").exists()) {
                    state = "disabled";
                } else {
                    state = "installed";
                }
                o.put("state", state);
                String version = propValue(new File(mod, "module.prop"), "version");
                if (version != null) o.put("version", version);

                JSONArray media = new JSONArray();
                File mediaDir = new File(mod, "system/media");
                String[] names = mediaDir.isDirectory() ? mediaDir.list() : null;
                if (names != null) {
                    Arrays.sort(names);
                    for (String n : names) media.put(n);
                }
                o.put("media", media);
            } else if (mod.exists()) {
                o.put("state", "not-a-directory");
            } else if (adb.exists() && adb.canRead()) {
                o.put("state", "absent");
            } else {
                o.put("state", "unreadable");
                o.put("error", "cannot read /data/adb as uid " + Process.myUid()
                        + " (directory unreadable); the engine root helper answers this state");
            }
        } catch (Throwable t) {
            try {
                o.put("state", "unknown");
                o.put("error", describe(t));
            } catch (Throwable ignored) {
            }
        }
        return o;
    }

    /** PQ_PACK / PQ_PACK_ID / PQ_MODE from $STATE_DIR/install.conf. */
    private static JSONObject installConf() {
        JSONObject o = new JSONObject();
        try {
            File conf = new File(STATE_DIR, "install.conf");
            o.put("path", conf.getAbsolutePath());
            if (!conf.isFile()) {
                o.put("present", false);
                return o;
            }
            o.put("present", true);
            List<String> lines = readLines(conf);
            String name = "";
            String id = "";
            String mode = "";
            JSONArray files = new JSONArray();
            for (String line : lines) {
                int i = line.indexOf('=');
                if (i <= 0) continue;
                String key = line.substring(0, i).trim();
                String value = line.substring(i + 1).trim();
                if ("PQ_PACK".equals(key)) name = value;
                else if ("PQ_PACK_ID".equals(key)) id = value;
                else if ("PQ_MODE".equals(key)) mode = value;
                else if ("PQ_FILE".equals(key)) files.put(value);
            }
            o.put("name", name);
            o.put("id", id);
            o.put("mode", mode);
            o.put("files", files);
        } catch (Throwable t) {
            try {
                o.put("error", describe(t));
            } catch (Throwable ignored) {
            }
        }
        return o;
    }

    /** $STATE_DIR/status.txt as written by post-fs-data.sh / service.sh / verify. */
    private static JSONObject bootCheck() {
        JSONObject o = new JSONObject();
        try {
            File status = new File(STATE_DIR, "status.txt");
            o.put("path", status.getAbsolutePath());
            if (!status.isFile()) {
                o.put("present", false);
                return o;
            }
            o.put("present", true);
            JSONArray files = new JSONArray();
            for (String line : readLines(status)) {
                int i = line.indexOf('=');
                if (i <= 0) continue;
                String key = line.substring(0, i).trim();
                String value = line.substring(i + 1).trim();
                if ("FILE".equals(key)) {
                    String[] parts = value.split("\\|", -1);
                    JSONObject f = new JSONObject();
                    f.put("name", parts.length > 0 ? parts[0] : "");
                    f.put("target", parts.length > 1 ? parts[1] : "");
                    f.put("bytes", parts.length > 2 ? parts[2] : "");
                    f.put("sha256", parts.length > 3 ? parts[3] : "");
                    f.put("state", parts.length > 4 ? parts[4] : "");
                    files.put(f);
                } else if ("MOUNT".equals(key)) {
                    o.put("mount", value);
                } else if ("MODE".equals(key)) {
                    o.put("mode", value);
                } else if ("TIME".equals(key)) {
                    o.put("time", value);
                } else if ("STOCK".equals(key)) {
                    o.put("stock", value);
                } else if ("WILLPLAY".equals(key)) {
                    o.put("willPlay", value);
                } else if ("MODULE".equals(key)) {
                    o.put("module", value);
                }
            }
            o.put("files", files);
        } catch (Throwable t) {
            try {
                o.put("error", describe(t));
            } catch (Throwable ignored) {
            }
        }
        return o;
    }

    // ------------------------------------------------------------------ verify

    /**
     * Read-only form of {@code bootanim-module.sh verify}: for each staged
     * animation file, is it mounted over the firmware file (same SHA-256), and
     * what plays on the next boot. It does not write status.txt - the boot
     * hooks own that file.
     */
    private static String verify(JSONObject arg) throws Exception {
        String mode = resolveMode(arg);
        String req = requiredStock(mode);

        JSONObject out = ok();
        out.put("mode", mode);
        out.put("required", req);
        String stock = findStock(req);
        out.put("stock", stock == null ? "" : stock);

        JSONObject module = moduleState();
        String state = module.optString("state", "unknown");
        out.put("module", state);
        if ("unreadable".equals(state)) {
            out.put("error", module.optString("error", ""));
            out.remove("ok");
            out.put("ok", false);
            return out.toString();
        }

        JSONArray files = new JSONArray();
        boolean allOk = true;
        int staged = 0;
        File media = new File(MODULE_DIR, "system/media");
        String[] names = media.isDirectory() ? media.list() : null;
        if (names != null) {
            Arrays.sort(names);
            for (String name : names) {
                File f = new File(media, name);
                if (isLink(f) || !f.isFile()) {
                    allOk = false;
                    continue;
                }
                staged++;
                JSONObject row = new JSONObject();
                row.put("name", name);
                File dst = findMediaFile(name);
                row.put("target", dst == null ? "none" : dst.getAbsolutePath());
                String want = sha256(f);
                String got = dst == null ? "" : sha256(dst);
                row.put("want", want);
                row.put("got", got);
                String s = (dst != null && !want.isEmpty() && want.equals(got)) ? "ok" : "mismatch";
                if (dst == null) s = "nodest";
                row.put("state", s);
                if (!"ok".equals(s)) allOk = false;
                files.put(row);
            }
        }
        out.put("files", files);

        String willPlay;
        if ("installed".equals(state)) {
            willPlay = (!allOk || staged == 0)
                    ? "stock (the custom files are staged but not mounted)"
                    : "the custom animation (" + staged + " file(s))";
        } else if ("disabled".equals(state) || "remove-pending".equals(state)) {
            willPlay = "the stock " + req + " - the module is disabled";
        } else {
            willPlay = "the stock " + req + " - no PolyQon module installed";
        }
        if ("installed".equals(state) && stock == null) {
            out.put("warning", "no stock " + req + " found on this device");
        }
        out.put("willPlay", willPlay);
        out.put("ok", allOk || !"installed".equals(state));
        return out.toString();
    }

    // ----------------------------------------------------------------- install

    /**
     * Stage a verified animation pack into the boot module for the next boot.
     *
     * <p>arg: {@code {"pack","id","mode","version","versionCode",
     * "files":[{"name","path"}]}}. Every file is validated before anything is
     * written (allow-listed name, mode fit, regular non-symlink source, QMG
     * magic or bootanimation.zip structure). The payload goes to
     * {@code $MODULE_DIR/system/media}; install.conf and mode are updated. The
     * bind mount itself is done by the module's post-fs-data.sh at boot - Java
     * has no mount API - so the reply says {@code "applied":"next-boot"}.
     */
    private static String install(JSONObject arg) throws Exception {
        String mode = resolveMode(arg);
        if (!"samsung".equals(mode) && !"aosp".equals(mode)) {
            return error("unknown device family '" + mode + "'");
        }
        JSONArray files = arg.optJSONArray("files");
        if (files == null || files.length() == 0) {
            return error("no animation files to install");
        }
        if (files.length() > MAX_FILES) {
            return error("more than " + MAX_FILES + " animation files in one install");
        }

        // ---- validate everything first: nothing is written on a refusal ----
        List<Source> sources = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < files.length(); i++) {
            JSONObject item = files.optJSONObject(i);
            if (item == null) return error("files[" + i + "] is not an object");
            String name = item.optString("name", "");
            String path = item.optString("path", "");
            if (!ALLOWED_NAMES.contains(name)) {
                return error("refusing unknown animation file name '" + name + "'");
            }
            if (!seen.add(name)) {
                return error(name + " is listed more than once");
            }
            if ("samsung".equals(mode) && "bootanimation.zip".equals(name)) {
                return error("bootanimation.zip is ignored by One UI - install a QMG pack on this phone");
            }
            if ("aosp".equals(mode) && name.endsWith(".qmg")) {
                return error("this device plays bootanimation.zip, not QMG - QMG would be ignored");
            }
            Source src = inspectSource(name, path);
            if (src.error != null) return error(src.error);
            sources.add(src);
        }

        // ---- the boot-animation component must already be installed ----
        File mod = new File(MODULE_DIR);
        if (isLink(mod)) {
            return error("refusing the symlinked module path " + MODULE_DIR);
        }
        if (!mod.isDirectory()) {
            return error("the boot-animation component is not installed under " + MODULE_DIR
                    + "; install the engine from " + ENGINE_URL + " and re-check");
        }
        File media = new File(mod, "system/media");
        if (isLink(media)) {
            return error("refusing the symlinked module media path " + media);
        }
        if (!media.isDirectory() && !media.mkdirs()) {
            return error(accessReason(media, true));
        }
        if (!media.canWrite()) {
            return error(accessReason(media, true));
        }
        File state = new File(STATE_DIR);
        if (isLink(state)) {
            return error("refusing the symlinked state directory " + STATE_DIR);
        }
        if (!state.isDirectory() && !state.mkdirs()) {
            return error(accessReason(state, true));
        }
        if (!state.canWrite()) {
            return error(accessReason(state, true));
        }

        // ---- stage into a private subdir, then move into place ----
        File staging = new File(media, ".pq-staging-" + Process.myPid());
        if (staging.exists() && !staging.isDirectory()) {
            return error("refusing to reuse " + staging);
        }
        if (!staging.isDirectory() && !staging.mkdirs()) {
            return error(accessReason(staging, true));
        }
        JSONArray installed = new JSONArray();
        List<String> warnings = new ArrayList<>();
        try {
            for (Source src : sources) {
                File tmp = new File(staging, src.name);
                String hash = copyAndHash(src.file, tmp);
                if (!src.sha256.isEmpty() && !src.sha256.equals(hash)) {
                    return error(src.name + " changed while it was read (expected " + src.sha256
                            + ", got " + hash + ") - the pack was not fully installed");
                }
                File dst = new File(media, src.name);
                if (isLink(dst)) {
                    return error("refusing a symlinked destination " + dst);
                }
                if (dst.exists() && !dst.delete()) {
                    return error("cannot replace " + dst);
                }
                if (!tmp.renameTo(dst)) {
                    return error("cannot move " + tmp + " to " + dst);
                }
                applyMeta(dst, warnings);
                JSONObject row = new JSONObject();
                row.put("name", src.name);
                row.put("sha256", hash);
                row.put("bytes", dst.length());
                installed.put(row);
            }

            // A file from a previous pack would still be mounted at boot.
            JSONArray stale = new JSONArray();
            String[] existing = media.list();
            if (existing != null) {
                for (String n : existing) {
                    if (seen.contains(n)) continue;
                    File f = new File(media, n);
                    if (f.isDirectory()) continue;
                    if (isLink(f)) {
                        warnings.add("left the symlink " + f + " alone");
                        continue;
                    }
                    if (f.delete()) stale.put(n);
                    else warnings.add("could not remove the stale staged file " + f);
                }
            }
            JSONObject out = ok();
            out.put("installed", installed);
            out.put("staleRemoved", stale);
            out.put("mode", mode);
            out.put("applied", "next-boot");
            out.put("note", "the payload is staged; the boot module's post-fs-data.sh performs the bind mount"
                    + " at the next boot. Java has no mount API, so no live mount is claimed here.");
            if (!warnings.isEmpty()) out.put("warnings", new JSONArray(warnings));
            writeText(new File(state, "mode"), mode + "\n");
            writeText(new File(state, "install.conf"), installConfText(arg, mode, sources));
            return out.toString();
        } finally {
            deleteQuietly(staging);
        }
    }

    /** A validated animation source: name, canonical path, SHA-256. */
    private static final class Source {
        final String name;
        final File file;
        final String sha256;

        Source(String name, File file, String sha256) {
            this.name = name;
            this.file = file;
            this.sha256 = sha256;
        }

        String error;
    }

    /**
     * Checks one {name, path} pair without writing anything. Mirrors the
     * refusals of bootanim-module.sh do_install (:991-1030): regular file,
     * non-symlink, > 1024 bytes, <= 64 MiB, QMG magic or a structured zip.
     */
    private static Source inspectSource(String name, String path) {
        Source src = new Source(name, null, "");
        try {
            if (path == null || path.isEmpty()) {
                src.error = "no path for " + name;
                return src;
            }
            if (!path.startsWith("/")) {
                src.error = "the path for " + name + " is not absolute - refusing a relative path";
                return src;
            }
            if (path.length() > 1024) {
                src.error = "the path for " + name + " is too long";
                return src;
            }
            if (path.indexOf('\u0000') >= 0 || path.indexOf('\n') >= 0 || path.indexOf('\u007c') >= 0) {
                src.error = "the path for " + name + " contains a forbidden character";
                return src;
            }
            File raw = new File(path);
            File parent = raw.getAbsoluteFile().getParentFile();
            if (parent == null) {
                src.error = "the path for " + name + " has no directory";
                return src;
            }
            String realDir = parent.getCanonicalPath();
            File file = new File(realDir, raw.getName());
            if (isLink(file)) {
                src.error = "refusing a symlinked animation source for " + name;
                return src;
            }
            if (!file.isFile()) {
                src.error = "the source file for " + name + " does not exist";
                return src;
            }
            long size = file.length();
            if (size <= 1024) {
                src.error = name + " is empty or truncated (" + size + " bytes)";
                return src;
            }
            if (size > MAX_FILE_BYTES) {
                src.error = name + " is larger than " + MAX_FILE_BYTES + " bytes";
                return src;
            }
            if (name.endsWith(".qmg")) {
                byte[] magic = head(file, 2);
                if (magic.length < 2 || magic[0] != 'Q' || magic[1] != 'M') {
                    src.error = name + " is not a valid QMG (bad magic)";
                    return src;
                }
            } else if (name.endsWith(".zip")) {
                byte[] magic = head(file, 2);
                if (magic.length < 2 || magic[0] != 'P' || magic[1] != 'K') {
                    src.error = name + " is not a valid zip";
                    return src;
                }
                inspectZip(file);
            }
            src = new Source(name, file, sha256(file));
            return src;
        } catch (Throwable t) {
            src.error = "cannot inspect " + name + ": " + describe(t);
            return src;
        }
    }

    /**
     * bootanimation.zip structure check, entry by entry - the same refusals as
     * bootanim-module.sh inspect_zip (:495-646): zip-slip, zip-bomb, unknown
     * entries, no desc.txt, no frames.
     */
    private static void inspectZip(File f) throws IOException {
        int count = 0;
        int desc = 0;
        int frames = 0;
        long total = 0;
        try (ZipFile zip = new ZipFile(f)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String n = e.getName();
                count++;
                if (count > MAX_ZIP_ENTRIES) {
                    throw new IOException("more than " + MAX_ZIP_ENTRIES + " entries - refusing");
                }
                long size = e.getSize();
                if (size < 0) {
                    throw new IOException("entry '" + n + "' has no readable size - refusing");
                }
                if (size > MAX_FILE_BYTES) {
                    throw new IOException("entry '" + n + "' would expand to " + size + " bytes - refusing");
                }
                total += size;
                if (total > MAX_ZIP_UNPACKED) {
                    throw new IOException("archive would expand to more than "
                            + MAX_ZIP_UNPACKED + " bytes - refusing (zip-bomb guard)");
                }
                checkEntryName(n);
                if ("desc.txt".equals(n)) {
                    desc++;
                    if (desc > 1) throw new IOException("more than one desc.txt - refusing");
                } else if (!n.endsWith("/")) {
                    frames++;
                }
            }
        }
        if (count == 0) throw new IOException("the archive has no entries - refusing");
        if (desc != 1) throw new IOException("no desc.txt at its root - not a bootanimation.zip");
        if (frames == 0) throw new IOException("no partN frames - not a bootanimation.zip");
    }

    /** bootanim-module.sh check_entry_name (:539-590), same rules. */
    private static void checkEntryName(String n) throws IOException {
        if (n.isEmpty()) throw new IOException("an archive entry has an empty name");
        if (n.length() > 200) throw new IOException("an archive entry name is longer than 200 characters");
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                throw new IOException("entry '" + n + "' contains a control character");
            }
        }
        if (n.startsWith("/")) throw new IOException("entry '" + n + "' is an absolute path");
        if (n.length() >= 2 && isAsciiLetter(n.charAt(0)) && n.charAt(1) == ':') {
            throw new IOException("entry '" + n + "' is a drive-letter path");
        }
        if (n.indexOf('\\') >= 0) throw new IOException("entry '" + n + "' contains a backslash");
        if (("/" + n + "/").contains("/../")) {
            throw new IOException("entry '" + n + "' contains a '..' component");
        }
        if (n.contains("//")) throw new IOException("entry '" + n + "' contains an empty path component");
        if ("desc.txt".equals(n)) return;

        int slash = n.indexOf('/');
        if (slash <= 0) {
            throw new IOException("entry '" + n + "' is not desc.txt or partN/<frame>");
        }
        String partDir = n.substring(0, slash);
        if (!partDir.startsWith("part")) {
            throw new IOException("entry '" + n + "' is not desc.txt or partN/<frame>");
        }
        String number = partDir.substring(4);
        if (number.isEmpty() || !digitsOnly(number)) {
            throw new IOException("entry '" + n + "' has a part directory '" + partDir + "' that is not partN");
        }
        if (number.length() > 3) {
            throw new IOException("entry '" + n + "' has a part number that is too long");
        }
        String rest = n.substring(slash + 1);
        if (rest.isEmpty()) return;
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (!(isAsciiLetter(c) || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-')) {
                throw new IOException("frame name '" + n + "' contains characters that are not allowed");
            }
        }
        String lower = rest.toLowerCase(Locale.US);
        if (!(lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg"))) {
            throw new IOException("frame '" + n + "' is not a png/jpg image");
        }
    }

    // ----------------------------------------------------- restore and remove

    /**
     * Disable the animation and put the stock one back in charge. The live bind
     * mount cannot be removed from Java (no umount), so it clears at the next
     * reboot; the reply never claims otherwise.
     */
    private static String restore(JSONObject arg) throws Exception {
        JSONObject out = ok();
        File mod = new File(MODULE_DIR);
        if (isLink(mod)) {
            return error("refusing the symlinked module path " + MODULE_DIR);
        }
        if (!mod.isDirectory()) {
            out.put("restored", false);
            out.put("note", "no boot-animation module is installed");
            return out.toString();
        }
        String mode = resolveMode(arg);
        String req = requiredStock(mode);
        String stock = findStock(req);
        if (stock == null) {
            return error("cannot restore: no stock " + req
                    + " on this device - refusing to remove the animation that works");
        }
        if (!mod.canWrite()) {
            return error(accessReason(mod, true));
        }
        File media = new File(mod, "system/media");
        List<String> warnings = new ArrayList<>();
        if (media.isDirectory() && !isLink(media)) {
            String[] names = media.list();
            if (names != null) {
                for (String n : names) {
                    File f = new File(media, n);
                    if (f.isDirectory()) continue;
                    if (isLink(f)) {
                        warnings.add("refusing to delete the symlink " + f);
                        continue;
                    }
                    if (!f.delete()) warnings.add("could not delete " + f);
                }
            }
            media.delete();
        }
        writeText(new File(mod, "disable"), "disabled by PolyQon " + date() + "\n");

        File state = new File(STATE_DIR);
        if (isLink(state)) {
            return error("refusing the symlinked state directory " + STATE_DIR);
        }
        if (!state.isDirectory() && !state.mkdirs()) {
            return error(accessReason(state, true));
        }
        StringBuilder status = new StringBuilder();
        status.append("MODE=").append(mode).append('\n');
        status.append("MODULE=disabled\n");
        status.append("MOUNT=restart-pending\n");
        status.append("STOCK=").append(stock).append('\n');
        status.append("WILLPLAY=stock ").append(req).append(" after the next reboot\n");
        status.append("TIME=").append(date()).append('\n');
        writeText(new File(state, "status.txt"), status.toString());

        out.put("restored", true);
        out.put("module", "disabled");
        out.put("stock", stock);
        out.put("note", "an active bind mount cannot be removed from Java; it clears on the next reboot,"
                + " when the stock animation plays again");
        if (!warnings.isEmpty()) out.put("warnings", new JSONArray(warnings));
        return out.toString();
    }

    /**
     * Restore, then delete the module and state directories (guarded: real
     * directories at the exact owned paths, never a symlink).
     */
    private static String remove(JSONObject arg) throws Exception {
        JSONObject restoreReply = new JSONObject(restore(arg));
        if (!restoreReply.optBoolean("ok", false)) {
            return restoreReply.toString();
        }
        JSONArray removed = new JSONArray();
        List<String> warnings = new ArrayList<>();
        File mod = new File(MODULE_DIR);
        File state = new File(STATE_DIR);
        for (File dir : new File[]{mod, state}) {
            try {
                for (String p : deleteOwned(dir)) removed.put(p);
            } catch (IOException e) {
                warnings.add(describe(e));
            }
        }
        File legacy = new File("/data/adb/polyqon/bootanim-backup");
        try {
            if (legacy.isDirectory()) {
                for (String p : deleteOwned(legacy)) removed.put(p);
                File parent = legacy.getParentFile();
                if (parent != null && parent.isDirectory() && parent.list() != null
                        && parent.list().length == 0) {
                    parent.delete();
                }
            }
        } catch (IOException e) {
            warnings.add(describe(e));
        }
        File tmp = new File("/data/local/tmp");
        String[] leftovers = tmp.list();
        if (leftovers != null) {
            for (String n : leftovers) {
                if (!n.startsWith("pq-boot-")) continue;
                File f = new File(tmp, n);
                if (isLink(f) || !f.isFile()) {
                    warnings.add("left " + f + " alone");
                    continue;
                }
                if (f.delete()) removed.put(f.getAbsolutePath());
                else warnings.add("could not remove " + f);
            }
        }
        JSONObject out = ok();
        out.put("restored", restoreReply.optBoolean("restored", false));
        out.put("removed", removed);
        out.put("note", "the module and staged files are gone; a live bind mount clears on the next reboot");
        if (!warnings.isEmpty()) out.put("warnings", new JSONArray(warnings));
        return out.toString();
    }

    // ------------------------------------------------------------------ helpers

    private static JSONObject parseArg(String argJson) throws Exception {
        if (argJson == null || argJson.trim().isEmpty()) {
            return new JSONObject();
        }
        Object parsed = new org.json.JSONTokener(argJson).nextValue();
        if (parsed instanceof JSONObject) {
            return (JSONObject) parsed;
        }
        throw new IOException("the argument is not a JSON object");
    }

    private static JSONObject ok() throws Exception {
        return new JSONObject().put("ok", true);
    }

    private static String error(String message) {
        try {
            return new JSONObject().put("ok", false)
                    .put("error", message == null ? "unknown error" : message).toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"could not build the error reply\"}";
        }
    }

    /** Device family: arg override, then the same detection as BootBridge.profile. */
    private static String resolveMode(JSONObject arg) {
        String mode = arg == null ? "" : arg.optString("mode", "").trim().toLowerCase(Locale.US);
        if ("samsung".equals(mode) || "aosp".equals(mode)) {
            return mode;
        }
        try {
            if (profile().optBoolean("samsung", false)) return "samsung";
        } catch (Throwable ignored) {
        }
        return "aosp";
    }

    private static String requiredStock(String mode) {
        return "samsung".equals(mode) ? "bootsamsung.qmg" : "bootanimation.zip";
    }

    /**
     * Device family and firmware animation files, read-only. Same inputs as
     * BootBridge.profile (app.js:4152-4179) but without any shell fallback.
     */
    private static JSONObject profile() throws Exception {
        JSONObject out = new JSONObject();
        String brand = lower(Build.BRAND);
        String manufacturer = lower(Build.MANUFACTURER);
        String oneui = systemProperty("ro.build.version.oneui");
        String sem = systemProperty("ro.build.version.sem");
        String qmg = findStock("bootsamsung.qmg");
        boolean samsung = brand.contains("samsung") || manufacturer.contains("samsung")
                || qmg != null || !oneui.isEmpty() || !sem.isEmpty();
        out.put("samsung", samsung);
        out.put("family", samsung ? "samsung" : "aosp");
        out.put("format", samsung ? "qmg-pack" : "zip");
        out.put("brand", Build.BRAND == null ? "" : Build.BRAND);
        out.put("model", Build.MODEL == null ? "" : Build.MODEL);
        out.put("oneui", oneui);
        out.put("sem", sem);
        JSONObject stock = new JSONObject();
        for (String name : ALLOWED_NAMES) {
            String path = findStock(name);
            if (path != null) stock.put(name, path);
        }
        out.put("stock", stock);
        return out;
    }

    private static String findStock(String name) {
        for (String dir : MEDIA_DIRS) {
            File f = new File(dir, name);
            if (f.isFile()) return f.getAbsolutePath();
        }
        return null;
    }

    private static File findMediaFile(String name) {
        String path = findStock(name);
        return path == null ? null : new File(path);
    }

    private static String installConfText(JSONObject arg, String mode, List<Source> sources)
            throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("PQ_MODE=").append(mode).append('\n');
        sb.append("PQ_VERSION=").append(cleanVersion(arg.optString("version", "0"))).append('\n');
        sb.append("PQ_VERSION_CODE=").append(Math.max(1, arg.optInt("versionCode", 1))).append('\n');
        sb.append("PQ_PACK=").append(cleanText(arg.optString("pack", "boot animation"), 64)).append('\n');
        sb.append("PQ_PACK_ID=").append(cleanId(arg.optString("id", "local"))).append('\n');
        for (Source src : sources) {
            sb.append("PQ_FILE=").append(src.name).append('|').append(src.file.getAbsolutePath())
                    .append('\n');
        }
        return sb.toString();
    }

    /** PQ_PACK is printable, single-line, no '|', at most 64 chars (bootanim-module.sh:424-431). */
    private static String cleanText(String value, int max) {
        String v = value == null ? "" : value.replace('\r', ' ').replace('\n', ' ').replace('|', ' ');
        StringBuilder sb = new StringBuilder(v.length());
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            sb.append(c >= 0x20 && c <= 0x7e ? c : ' ');
        }
        v = sb.toString().trim();
        return v.length() > max ? v.substring(0, max) : v;
    }

    /** PQ_VERSION: A-Z a-z 0-9 . _ + - only (bootanim-module.sh:408-415). */
    private static String cleanVersion(String value) {
        String v = value == null ? "" : value.trim();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.length() && sb.length() < 32; i++) {
            char c = v.charAt(i);
            if (isAsciiLetter(c) || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '+' || c == '-') {
                sb.append(c);
            }
        }
        return sb.length() == 0 ? "0" : sb.toString();
    }

    /** PQ_PACK_ID: A-Z a-z 0-9 . _ - only (bootanim-module.sh:432-439). */
    private static String cleanId(String value) {
        String v = value == null ? "" : value.trim();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.length() && sb.length() < 64; i++) {
            char c = v.charAt(i);
            if (isAsciiLetter(c) || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-') {
                sb.append(c);
            }
        }
        return sb.length() == 0 ? "local" : sb.toString();
    }

    private static void applyMeta(File f, List<String> warnings) {
        try {
            Os.chmod(f.getAbsolutePath(), 0644);
        } catch (Throwable t) {
            warnings.add("chmod 0644 " + f + ": " + describe(t));
        }
        try {
            Os.chown(f.getAbsolutePath(), 0, 0);
        } catch (Throwable t) {
            warnings.add("chown 0:0 " + f + ": " + describe(t));
        }
        try {
            Os.setxattr(f.getAbsolutePath(), "security.selinux",
                    SELINUX_SYSTEM_FILE.getBytes("UTF-8"), 0);
        } catch (Throwable t) {
            // post-fs-data.sh sets the context before mounting; record, never fail the install.
            warnings.add("selinux context " + f + ": " + describe(t));
        }
    }

    private static void writeText(File f, String text) throws IOException {
        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException(accessReason(parent, true));
        }
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes("UTF-8"));
        }
    }

    private static List<String> readLines(File f) throws IOException {
        List<String> lines = new ArrayList<>();
        try (InputStream in = new FileInputStream(f)) {
            java.io.BufferedReader reader =
                    new java.io.BufferedReader(new java.io.InputStreamReader(in, "UTF-8"));
            String line;
            while ((line = reader.readLine()) != null) lines.add(line);
        }
        return lines;
    }

    private static String propValue(File f, String key) {
        try {
            for (String line : readLines(f)) {
                int i = line.indexOf('=');
                if (i > 0 && line.substring(0, i).trim().equals(key)) {
                    return line.substring(i + 1).trim();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static byte[] head(File f, int count) throws IOException {
        byte[] buffer = new byte[count];
        try (InputStream in = new FileInputStream(f)) {
            int off = 0;
            while (off < count) {
                int n = in.read(buffer, off, count - off);
                if (n <= 0) break;
                off += n;
            }
            if (off < count) {
                byte[] shorter = new byte[off];
                System.arraycopy(buffer, 0, shorter, 0, off);
                return shorter;
            }
        }
        return buffer;
    }

    private static String copyAndHash(File src, File dst) throws IOException {
        MessageDigest md = sha();
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                md.update(buffer, 0, read);
                out.write(buffer, 0, read);
            }
        }
        return hex(md.digest());
    }

    private static String sha256(File f) {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = sha();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) md.update(buffer, 0, read);
            return hex(md.digest());
        } catch (Throwable t) {
            return "";
        }
    }

    private static MessageDigest sha() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is missing", e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }

    private static boolean isLink(File f) {
        try {
            return java.nio.file.Files.isSymbolicLink(f.toPath());
        } catch (Throwable t) {
            return false;
        }
    }

    /** rm -rf with the same guards as bootanim-module.sh check_owned_dir (:1299-1314). */
    private static List<String> deleteOwned(File f) throws IOException {
        List<String> removed = new ArrayList<>();
        if (isLink(f)) {
            throw new IOException("refusing to delete the symlinked path " + f);
        }
        if (!f.exists()) {
            return removed;
        }
        String canonical = f.getCanonicalPath();
        if (!canonical.equals(f.getAbsolutePath())) {
            throw new IOException("refusing to delete " + f + ": it resolves to " + canonical);
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children == null) {
                throw new IOException("cannot list " + f);
            }
            for (File child : children) {
                if (isLink(child)) {
                    if (!child.delete()) {
                        throw new IOException("could not remove the symlink " + child);
                    }
                    removed.add(child.getAbsolutePath());
                } else {
                    removed.addAll(deleteOwned(child));
                }
            }
        }
        if (!f.delete()) {
            throw new IOException("cannot delete " + f);
        }
        removed.add(f.getAbsolutePath());
        return removed;
    }

    private static void deleteQuietly(File f) {
        try {
            if (f != null && f.isDirectory() && !isLink(f)) {
                File[] children = f.listFiles();
                if (children != null) {
                    for (File child : children) deleteQuietly(child);
                }
            }
            if (f != null) f.delete();
        } catch (Throwable ignored) {
        }
    }

    private static String accessReason(File f, boolean write) {
        return "cannot " + (write ? "write" : "read") + " " + f.getAbsolutePath()
                + " as uid " + Process.myUid()
                + (Process.myUid() == 0 ? "" : " (root is required; the engine root helper performs boot writes)");
    }

    private static String systemProperty(String key) {
        try {
            Class<?> c = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = c.getMethod("get", String.class);
            Object value = get.invoke(null, key);
            return value == null ? "" : String.valueOf(value);
        } catch (Throwable t) {
            return "";
        }
    }

    private static String describe(Throwable t) {
        if (t == null) return "unknown error";
        String message = t.getMessage();
        String name = t.getClass().getSimpleName();
        return message == null || message.isEmpty() ? name : name + ": " + message;
    }

    private static String date() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.US);
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean digitsOnly(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) < '0' || s.charAt(i) > '9') return false;
        }
        return s.length() > 0;
    }
}
