// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026, Unbolt Inc.
// PolyQon Xposed module - original code, no third-party sources.
package com.polyqon.xposed.channel;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.os.Bundle;
import android.os.Process;
import android.os.UserHandle;
import android.util.Log;
import android.util.TypedValue;
import java.io.StringReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import org.json.JSONArray;
import org.json.JSONObject;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/**
 * Module side of the {@code overlay} channel family.
 *
 * <p>Replaces every {@code cmd overlay ...} call in app.js with the platform
 * API the shell command itself drives: {@code OverlayManager},
 * {@code OverlayManagerTransaction} and {@code FabricatedOverlay}. The same
 * classes are already used in this module by {@code RroEngine}, which is the
 * in-tree proof of the reflective signatures resolved below (it runs inside
 * SystemUI, holder of {@code CHANGE_OVERLAY_PACKAGES}).
 *
 * <p>Wire contract: {@link #dispatch(String, String)} is called from
 * {@code ConfigProvider.call()} with the method name ({@code overlay.<action>})
 * and a JSON string. The returned {@link Bundle} always has the single key
 * {@code "json"} whose value is {@code {"ok":true,...}} or
 * {@code {"ok":false,"error":"..."}}.
 *
 * <p>No shell, no exec, no su. Every call is reflective and cached per call;
 * nothing here may throw into ConfigProvider or SystemUI.
 */
public final class OverlayChannel {

    private static final String TAG = "PolyQonOverlayChannel";

    /** Upper bound for one XML payload: the provider must not buffer an unbounded blob. */
    private static final int MAX_XML_BYTES = 2 * 1024 * 1024;
    /** Upper bound for one overlay's item count (the SystemUI overlay has ~150). */
    private static final int MAX_ITEMS = 10000;

    /** Same grammar as validateOverlayXml in app.js (272-322). */
    private static final Pattern RESOURCE = Pattern.compile("(?:color|drawable)/[A-Za-z0-9_.]+");
    private static final Pattern COLOUR = Pattern.compile("(?:#|0x)[0-9a-fA-F]{8}");

    private OverlayChannel() {
    }

    // ------------------------------------------------------------------ entry

    /**
     * @param action  {@code overlay.<action>} (or {@code overlay} with an
     *                {@code op} field in the argument)
     * @param argJson JSON object, may be null or empty
     */
    public static Bundle dispatch(String action, String argJson) {
        String op = action == null ? "" : action.trim();
        JSONObject arg;
        try {
            arg = (argJson == null || argJson.trim().isEmpty())
                    ? new JSONObject() : new JSONObject(argJson);
        } catch (Throwable t) {
            return error("invalid JSON argument: " + describe(t));
        }
        if (op.startsWith("overlay.")) op = op.substring("overlay.".length());
        else if ("overlay".equals(op)) op = arg.optString("op", "");
        try {
            if ("list".equals(op)) return list(arg);
            if ("lookup".equals(op)) return lookup(arg);
            if ("fabricate".equals(op)) return fabricate(arg);
            if ("enable".equals(op)) return setEnabled(arg, true);
            if ("disable".equals(op)) return setEnabled(arg, false);
            if ("disable-all".equals(op)) return disableAll(arg);
            if ("probe".equals(op)) return probe(arg);
            return error("unknown overlay action: " + action);
        } catch (Throwable t) {
            Log.w(TAG, "overlay action " + action + " failed", t);
            return error(describe(t));
        }
    }

    // ------------------------------------------------------------- operations

    /**
     * {@code cmd overlay list}.
     *
     * <p>Args: {@code target} (one package) or {@code targets} (array, or
     * {@code "all"}), {@code prefix}, {@code name}, {@code enabled} (boolean),
     * {@code user}. Everything is listed by default, matching the bare shell
     * command; when the platform has no all-overlays query the installed
     * packages are walked one target at a time.
     */
    private static Bundle list(JSONObject arg) throws Exception {
        Context context = requireContext();
        Api api = Api.resolve(context);
        List<Entry> entries = collect(context, api, arg);
        JSONArray overlays = new JSONArray();
        String prefix = arg.optString("prefix", "");
        String name = arg.optString("name", "");
        if (entries.isEmpty() && !name.isEmpty() && api.getOverlayInfo != null) {
            // The walk can come back empty on a locked-down build (Samsung OMS
            // answers nothing to an app caller). One known name still resolves
            // through getOverlayInfo, which is what the app needs to see the
            // enabled state of its own overlays.
            try {
                Object info = api.getOverlayInfo.invoke(api.manager, name, userId(arg));
                if (info != null) add(api, entries, info);
            } catch (Throwable t) {
                Log.w(TAG, "could not read one OverlayInfo", t);
            }
        }
        boolean enabledOnly = arg.has("enabled") && arg.optBoolean("enabled", true);
        boolean disabledOnly = arg.has("enabled") && !arg.optBoolean("enabled", true);
        for (Entry entry : entries) {
            if (!prefix.isEmpty() && !entry.name.startsWith(prefix)
                    && !entry.identifier.startsWith(prefix)) continue;
            if (!name.isEmpty() && !entry.name.equals(name)
                    && !entry.identifier.equals(name)) continue;
            if (enabledOnly && !entry.enabled) continue;
            if (disabledOnly && entry.enabled) continue;
            overlays.put(entry.json());
        }
        return ok(new JSONObject().put("overlays", overlays).put("count", overlays.length())
                .put("diag", api.diag(entries.size())));
    }

    /**
     * {@code cmd overlay lookup <target> <target>:<resource>}.
     *
     * <p>Args: {@code target}, {@code resources} (array) and/or {@code resource}.
     * Returns the resolved values and the names that do not exist in the target.
     */
    private static Bundle lookup(JSONObject arg) throws Exception {
        Context context = requireContext();
        String target = arg.optString("target", "");
        if (target.isEmpty()) return error("lookup needs target");
        List<String> resources = strings(arg, "resources");
        String single = arg.optString("resource", "");
        if (!single.isEmpty() && !resources.contains(single)) resources.add(single);
        if (resources.isEmpty()) return error("lookup needs resources");
        JSONObject values = new JSONObject();
        JSONArray missing = new JSONArray();
        for (String resource : resources) {
            String value = lookupValue(context, target, resource);
            if (value == null) missing.put(resource);
            else values.put(resource, value);
        }
        return ok(new JSONObject().put("target", target)
                .put("values", values).put("missing", missing));
    }

    /**
     * {@code cmd overlay fabricate --target <t> --name <n> --file <xml>}.
     *
     * <p>Args: {@code target}, {@code name}, {@code xml} (overlay XML text),
     * {@code owner} (default: this process's package), {@code enable}
     * (default false, the non-enabling pre-flight probe), {@code user}.
     */
    private static Bundle fabricate(JSONObject arg) throws Exception {
        Context context = requireContext();
        Api api = Api.resolve(context);
        String target = arg.optString("target", "");
        String name = arg.optString("name", "");
        String xml = arg.optString("xml", "");
        if (target.isEmpty()) return error("fabricate needs target");
        if (name.isEmpty()) return error("fabricate needs name");
        if (xml.isEmpty()) return error("fabricate needs xml");
        if (xml.length() > MAX_XML_BYTES) return error("overlay XML is too large");
        List<Item> items = parseOverlay(xml);
        if (items.isEmpty()) return error("the overlay writes no resources");
        String owner = arg.optString("owner", context.getPackageName());
        int user = userId(arg);
        boolean enable = arg.optBoolean("enable", false);

        Object builder = api.newOverlayBuilder;
        for (Item item : items) {
            if (item.target.startsWith("color/")) {
                api.setResourceValueInt.invoke(builder, item.target,
                        TypedValue.TYPE_INT_COLOR_ARGB8, parseColour(item.value));
            } else {
                if (api.setResourceValueString == null) {
                    return error("this build cannot set " + item.target);
                }
                // Mirrors the shell command's TYPE_MAP: a drawable is handed to
                // the overlay as the staged file path (TYPE_STRING).
                api.setResourceValueString.invoke(builder, item.target,
                        TypedValue.TYPE_STRING, item.value);
            }
        }
        Object overlay = api.overlayBuild.invoke(builder);
        Object identifier = api.overlayGetIdentifier.invoke(overlay);
        if (enable && api.txSetEnabled == null) return error("this build cannot enable during fabricate");
        api.commitFabricated(overlay, enable ? identifier : null, user);

        return ok(new JSONObject().put("target", target).put("name", name)
                .put("owner", owner).put("identifier", String.valueOf(identifier))
                .put("items", items.size()).put("enabled", enable).put("user", user));
    }

    /**
     * {@code cmd overlay enable/disable [--user N] <package>}. Args:
     * {@code identifier} ({@code owner:name}) or {@code name} (resolved from the
     * live overlay list), {@code user}.
     */
    private static Bundle setEnabled(JSONObject arg, boolean enabled) throws Exception {
        Context context = requireContext();
        Api api = Api.resolve(context);
        int user = userId(arg);
        String identifier = arg.optString("identifier", arg.optString("package", ""));
        String name = arg.optString("name", "");
        if (identifier.isEmpty()) {
            if (name.isEmpty()) return error("enable/disable needs name or identifier");
            Entry found = find(context, api, arg, name);
            if (found != null) {
                identifier = found.identifier;
            } else if (name.indexOf(':') >= 0) {
                // Already a full identifier: nothing to resolve.
                identifier = name;
            } else {
                // The list query can come back empty on a locked-down build
                // (Samsung OMS answers nothing to an app caller), but a name is
                // still an own fabricated overlay: its identifier is owner:name.
                identifier = context.getPackageName() + ":" + name;
            }
        }
        api.setEnabledString.invoke(api.manager, identifier, enabled, userHandle(user));
        return ok(new JSONObject().put("identifier", identifier)
                .put("enabled", enabled).put("user", user));
    }

    /**
     * {@code for n in $(cmd overlay list | grep ...); do cmd overlay disable "$n"; done}.
     *
     * <p>Args: {@code prefix} (default {@code PolyQon}), same target/user filters
     * as {@link #list(JSONObject)}.
     */
    private static Bundle disableAll(JSONObject arg) throws Exception {
        Context context = requireContext();
        Api api = Api.resolve(context);
        int user = userId(arg);
        String prefix = arg.optString("prefix", "PolyQon");
        List<Entry> entries = collect(context, api, arg);
        JSONArray disabled = new JSONArray();
        JSONArray failed = new JSONArray();
        for (Entry entry : entries) {
            if (!entry.enabled) continue;
            if (!prefix.isEmpty() && !entry.name.startsWith(prefix)
                    && !entry.identifier.startsWith(prefix)) continue;
            try {
                api.setEnabledString.invoke(api.manager, entry.identifier, false, userHandle(user));
                disabled.put(entry.identifier);
            } catch (Throwable t) {
                failed.put(new JSONObject().put("identifier", entry.identifier)
                        .put("error", describe(t)));
            }
        }
        return ok(new JSONObject().put("prefix", prefix)
                .put("disabled", disabled).put("failed", failed).put("user", user));
    }

    /**
     * The throwaway-overlay capability probe (app.js probeOne, 3843-3859):
     * fabricate one colour, enable it, read it back, disable and unregister.
     *
     * <p>Args: {@code target}, {@code resource}, {@code value} (default
     * {@code 0xFF010203}), {@code name}, {@code owner}, {@code user}.
     */
    private static Bundle probe(JSONObject arg) throws Exception {
        Context context = requireContext();
        Api api = Api.resolve(context);
        String target = arg.optString("target", "");
        String resource = arg.optString("resource", "");
        if (target.isEmpty() || resource.isEmpty()) return error("probe needs target and resource");
        int expected = arg.has("value") ? parseColour(arg.optString("value")) : 0xFF010203;
        String name = arg.optString("name",
                "pq_probe_" + Integer.toHexString((int) (System.currentTimeMillis() & 0xffffff)));
        String owner = arg.optString("owner", context.getPackageName());
        int user = userId(arg);
        String expectedText = String.format(Locale.US, "#%08x", expected);

        Object identifier = null;
        try {
            Object builder = api.newOverlayBuilder;
            api.setResourceValueInt.invoke(builder, resource,
                    TypedValue.TYPE_INT_COLOR_ARGB8, expected);
            Object overlay = api.overlayBuild.invoke(builder);
            identifier = api.overlayGetIdentifier.invoke(overlay);
            if (api.txSetEnabled == null) return error("this build cannot enable during probe");
            api.commitFabricated(overlay, identifier, user);

            String got = lookupValue(context, target, resource);
            boolean allowed = got != null && got.equalsIgnoreCase(expectedText);
            return ok(new JSONObject().put("target", target).put("resource", resource)
                    .put("allowed", allowed).put("expected", expectedText)
                    .put("value", got == null ? JSONObject.NULL : got));
        } finally {
            if (identifier != null) {
                try {
                    api.setEnabledString.invoke(api.manager, String.valueOf(identifier),
                            false, userHandle(user));
                } catch (Throwable ignored) {
                }
                try {
                    if (api.txNewInstance != null && api.txUnregister != null) {
                        Object transaction = api.txNewInstance.invoke(null);
                        api.txUnregister.invoke(transaction, identifier);
                        api.txCommit.invoke(api.manager, transaction);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ---------------------------------------------------------------- listing

    /** One live overlay, flattened from OverlayInfo. */
    private static final class Entry {
        final String identifier;
        final String name;
        final String target;
        final boolean enabled;

        Entry(String identifier, String name, String target, boolean enabled) {
            this.identifier = identifier;
            this.name = name;
            this.target = target;
            this.enabled = enabled;
        }

        JSONObject json() throws Exception {
            return new JSONObject().put("identifier", identifier).put("name", name)
                    .put("target", target).put("enabled", enabled);
        }
    }

    private static List<Entry> collect(Context context, Api api, JSONObject arg) throws Exception {
        int user = userId(arg);
        List<String> targets = targets(arg);
        List<Entry> entries = new ArrayList<>();

        if (targets.isEmpty()) {
            // Everything: one all-overlays query when the build has it,
            // otherwise walk every installed package.
            List<?> infos = null;
            if (api.getAllOverlaysUser != null) {
                infos = (List<?>) api.getAllOverlaysUser.invoke(api.manager, user);
            } else if (api.getAllOverlays != null) {
                infos = (List<?>) api.getAllOverlays.invoke(api.manager);
            }
            if (infos != null) {
                api.raw += infos.size();
                for (Object info : infos) add(api, entries, info);
                return entries;
            }
            targets = allTargets(context);
        } else if (api.getInfosForTargetUser == null && api.getInfosForTarget == null) {
            throw new IllegalStateException("this build cannot list overlays for one target");
        }

        Set<String> seen = new HashSet<>();
        JSONArray errors = new JSONArray();
        for (String target : targets) {
            if (!seen.add(target)) continue;
            try {
                List<?> infos;
                if (api.getInfosForTargetUser != null) {
                    infos = (List<?>) api.getInfosForTargetUser.invoke(api.manager, target, user);
                } else {
                    infos = (List<?>) api.getInfosForTarget.invoke(api.manager, target);
                }
                if (infos == null) continue;
                api.raw += infos.size();
                for (Object info : infos) add(api, entries, info);
            } catch (Throwable t) {
                errors.put(new JSONObject().put("target", target).put("error", describe(t)));
            }
        }
        if (errors.length() > 0) Log.w(TAG, "overlay list errors: " + errors);
        return entries;
    }

    /** Explicit target/targets, or empty for "everything". */
    private static List<String> targets(JSONObject arg) throws Exception {
        Object raw = arg.opt("target");
        if (raw == null || raw == JSONObject.NULL) raw = arg.opt("targets");
        if (raw == null || raw == JSONObject.NULL) return new ArrayList<>();
        List<String> out = new ArrayList<>();
        if (raw instanceof JSONArray) {
            JSONArray array = (JSONArray) raw;
            for (int i = 0; i < array.length(); i++) {
                String value = array.optString(i, "");
                if ("all".equals(value)) return new ArrayList<>();
                if (!value.isEmpty()) out.add(value);
            }
        } else {
            String value = String.valueOf(raw);
            if ("all".equals(value)) return new ArrayList<>();
            if (!value.isEmpty()) out.add(value);
        }
        return out;
    }

    private static List<String> allTargets(Context context) {
        Set<String> out = new LinkedHashSet<>();
        out.add("android");
        try {
            PackageManager pm = context.getPackageManager();
            for (android.content.pm.PackageInfo info : pm.getInstalledPackages(0)) {
                if (info.packageName != null) out.add(info.packageName);
            }
        } catch (Throwable t) {
            Log.w(TAG, "could not enumerate packages", t);
        }
        return new ArrayList<>(out);
    }

    private static void add(Api api, List<Entry> entries, Object info) {
        try {
            String identifier = "";
            if (api.infoGetIdentifier != null) {
                identifier = String.valueOf(api.infoGetIdentifier.invoke(info));
            } else if (api.infoGetPackageName != null) {
                identifier = String.valueOf(api.infoGetPackageName.invoke(info));
            }
            String target = api.infoGetTargetPackageName == null
                    ? "" : String.valueOf(api.infoGetTargetPackageName.invoke(info));
            if (identifier.isEmpty() || "null".equals(identifier)) {
                // Hidden-API enforcement blocks the getters on new releases, but
                // toString() is public and carries the same fields (AOSP format:
                // "OverlayInfo {packageName=..., overlayName=..., targetPackage=...,
                // state=N (STATE_X), ...}"). Parse it instead of dropping every row.
                String text = String.valueOf(info);
                String pkg = field(text, "packageName=");
                String ovl = field(text, "overlayName=");
                if (target.isEmpty() || "null".equals(target)) {
                    target = field(text, "targetPackage=");
                }
                if (pkg.isEmpty()) return;
                identifier = (ovl.isEmpty() || "null".equals(ovl)) ? pkg : pkg + ":" + ovl;
            }
            int colon = identifier.indexOf(':');
            String name = colon >= 0 ? identifier.substring(colon + 1) : identifier;
            entries.add(new Entry(identifier, name, target, enabled(api, info)));
        } catch (Throwable t) {
            Log.w(TAG, "could not read OverlayInfo", t);
        }
    }

    /** One key=value field from an object's toString text; empty when absent. */
    private static String field(String text, String key) {
        int i = text.indexOf(key);
        if (i < 0) return "";
        int start = i + key.length();
        int end = text.indexOf(',', start);
        int brace = text.indexOf('}', start);
        if (end < 0 || (brace >= 0 && brace < end)) end = brace;
        return (end < 0 ? text.substring(start) : text.substring(start, end)).trim();
    }

    private static boolean enabled(Api api, Object info) {
        if (api.infoIsEnabled != null) {
            try {
                return Boolean.TRUE.equals(api.infoIsEnabled.invoke(info));
            } catch (Throwable ignored) {
            }
        }
        // Last resort only when isEnabled() is absent: the AOSP toString
        // carries the state name.
        String text = String.valueOf(info);
        return text.contains("STATE_ENABLED") && !text.contains("STATE_DISABLED");
    }

    private static Entry find(Context context, Api api, JSONObject arg, String name)
            throws Exception {
        for (Entry entry : collect(context, api, arg)) {
            if (entry.identifier.equals(name) || entry.name.equals(name)) return entry;
        }
        return null;
    }

    // ----------------------------------------------------------------- values

    /** Effective value of one resource, the way {@code cmd overlay lookup} reads it. */
    private static String lookupValue(Context context, String target, String resource) {
        try {
            Resources resources = context.getPackageManager().getResourcesForApplication(target);
            String name = resource.startsWith(target + ":")
                    ? resource.substring(target.length() + 1) : resource;
            int id = resources.getIdentifier(name, null, target);
            // verifyOverlayResources (app.js:335) sends bare names after
            // slicing "color/"; they can only be colours.
            if (id == 0 && name.indexOf('/') < 0) {
                id = resources.getIdentifier("color/" + name, null, target);
            }
            if (id == 0) return null;
            TypedValue value = new TypedValue();
            try {
                resources.getValue(id, value, true);
            } catch (Throwable t) {
                return null;
            }
            if (value.type >= TypedValue.TYPE_FIRST_COLOR_INT
                    && value.type <= TypedValue.TYPE_LAST_COLOR_INT) {
                return String.format(Locale.US, "#%08x", value.data);
            }
            CharSequence text = value.coerceToString();
            return text == null ? null : text.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    // -------------------------------------------------------------------- XML

    private static final class Item {
        final String target;
        final String value;

        Item(String target, String value) {
            this.target = target;
            this.value = value;
        }
    }

    /**
     * Structural parse of the overlay XML. app.js validateOverlayXml stays the
     * authoritative gate; this is the minimum the provider needs before it
     * hands anything to FabricatedOverlay.
     */
    private static List<Item> parseOverlay(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(false);
        try {
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        } catch (Throwable ignored) {
        }
        try {
            factory.setExpandEntityReferences(false);
        } catch (Throwable ignored) {
        }
        Document document = factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
        Element root = document.getDocumentElement();
        if (root == null || !"overlay".equals(root.getNodeName())) {
            throw new IllegalArgumentException("root element must be <overlay>");
        }
        List<Item> items = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        NodeList children = root.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            if (!"item".equals(node.getNodeName())) {
                throw new IllegalArgumentException("unexpected element <" + node.getNodeName() + ">");
            }
            Element element = (Element) node;
            String target = element.getAttribute("target").trim();
            String value = element.getAttribute("value").trim();
            if (!RESOURCE.matcher(target).matches()) {
                throw new IllegalArgumentException("invalid resource target '" + target + "'");
            }
            if (!seen.add(target)) {
                throw new IllegalArgumentException("resource '" + target + "' is written more than once");
            }
            if (target.startsWith("color/") && !COLOUR.matcher(value).matches()) {
                throw new IllegalArgumentException(target + " has an invalid colour value '" + value + "'");
            }
            items.add(new Item(target, value));
            if (items.size() > MAX_ITEMS) throw new IllegalArgumentException("too many overlay items");
        }
        return items;
    }

    private static int parseColour(String value) {
        String text = value == null ? "" : value.trim();
        if (text.startsWith("#")) text = text.substring(1);
        else if (text.startsWith("0x") || text.startsWith("0X")) text = text.substring(2);
        if (text.length() != 8) {
            throw new IllegalArgumentException("colour must be #AARRGGBB or 0xAARRGGBB: " + value);
        }
        return (int) Long.parseLong(text, 16);
    }

    // -------------------------------------------------------------- reflection

    /** Reflective handles for the hidden overlay API of this build. */
    private static final class Api {
        final Object manager;
        final Class<?> identifierClass;
        final Constructor<?> overlayBuilderCtor;
        final Method overlayBuild;
        final Method overlayGetIdentifier;
        final Method setResourceValueInt;
        final Method setResourceValueString;
        final Constructor<?> txBuilderCtor;
        final Method txRegister;
        final Method txSetEnabled;
        final Method txBuild;
        final Method txCommit;
        final Method txNewInstance;
        final Method txUnregister;
        final Method setEnabledString;
        final Method getInfosForTargetUser;
        final Method getInfosForTarget;
        final Method getAllOverlaysUser;
        final Method getAllOverlays;
        final Method infoIsEnabled;
        final Method infoGetIdentifier;
        final Method infoGetTargetPackageName;
        final Method infoGetPackageName;
        final Method getOverlayInfo;
        int raw;

        /** What the query returned before filtering, and which handles resolved. */
        JSONObject diag(int entries) {
            JSONObject d = new JSONObject();
            try {
                d.put("raw", raw);
                d.put("entries", entries);
                d.put("getAllOverlaysUser", getAllOverlaysUser != null);
                d.put("getAllOverlays", getAllOverlays != null);
                d.put("getInfosForTargetUser", getInfosForTargetUser != null);
                d.put("getInfosForTarget", getInfosForTarget != null);
                d.put("infoGetIdentifier", infoGetIdentifier != null);
                d.put("infoGetPackageName", infoGetPackageName != null);
                d.put("infoGetTargetPackageName", infoGetTargetPackageName != null);
                d.put("infoIsEnabled", infoIsEnabled != null);
            } catch (Exception ignored) {
            }
            return d;
        }

        /** Registers one fabricated overlay in a transaction; names what this build lacks. */
        void commitFabricated(Object overlay, Object identifier, int user) throws Exception {
            if (txBuilderCtor == null || txRegister == null || txBuild == null || txCommit == null) {
                throw new NoSuchMethodException("this Android build has no usable overlay transaction API");
            }
            Object txBuilder = txBuilderCtor.newInstance();
            txRegister.invoke(txBuilder, overlay);
            if (identifier != null && txSetEnabled != null) {
                txSetEnabled.invoke(txBuilder, identifier, true, user);
            }
            txCommit.invoke(manager, txBuild.invoke(txBuilder));
        }

        /** Builds a FabricatedOverlay.Builder with the parameters this release has. */
        Object newOverlayBuilder(String owner, String name, String target) throws Exception {
            if (overlayBuilderCtor == null) {
                throw new NoSuchMethodException("FabricatedOverlay$Builder is not constructible on this Android build");
            }
            Class<?>[] params = overlayBuilderCtor.getParameterTypes();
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
            return overlayBuilderCtor.newInstance(values);
        }

        private Api(Object manager, Class<?> identifierClass, Constructor<?> overlayBuilderCtor,
                    Method overlayBuild, Method overlayGetIdentifier,
                    Method setResourceValueInt, Method setResourceValueString,
                    Constructor<?> txBuilderCtor, Method txRegister, Method txSetEnabled,
                    Method txBuild, Method txCommit, Method txNewInstance, Method txUnregister,
                    Method setEnabledString, Method getInfosForTargetUser,
                    Method getInfosForTarget, Method getAllOverlaysUser, Method getAllOverlays,
                    Method infoIsEnabled, Method infoGetIdentifier,
                    Method infoGetTargetPackageName, Method infoGetPackageName,
                    Method getOverlayInfo) {
            this.manager = manager;
            this.identifierClass = identifierClass;
            this.overlayBuilderCtor = overlayBuilderCtor;
            this.overlayBuild = overlayBuild;
            this.overlayGetIdentifier = overlayGetIdentifier;
            this.setResourceValueInt = setResourceValueInt;
            this.setResourceValueString = setResourceValueString;
            this.txBuilderCtor = txBuilderCtor;
            this.txRegister = txRegister;
            this.txSetEnabled = txSetEnabled;
            this.txBuild = txBuild;
            this.txCommit = txCommit;
            this.txNewInstance = txNewInstance;
            this.txUnregister = txUnregister;
            this.setEnabledString = setEnabledString;
            this.getInfosForTargetUser = getInfosForTargetUser;
            this.getInfosForTarget = getInfosForTarget;
            this.getAllOverlaysUser = getAllOverlaysUser;
            this.getAllOverlays = getAllOverlays;
            this.infoIsEnabled = infoIsEnabled;
            this.infoGetIdentifier = infoGetIdentifier;
            this.infoGetTargetPackageName = infoGetTargetPackageName;
            this.infoGetPackageName = infoGetPackageName;
            this.getOverlayInfo = getOverlayInfo;
        }

        static Api resolve(Context context) throws Exception {
            ClassLoader loader = context.getClassLoader();
            if (loader == null) loader = OverlayChannel.class.getClassLoader();
            Object manager = context.getSystemService(Context.OVERLAY_SERVICE);
            if (manager == null) throw new IllegalStateException("no OverlayManager service");
            Class<?> managerClass = manager.getClass();
            Class<?> overlayClass = Class.forName("android.content.om.FabricatedOverlay", false, loader);
            Class<?> builderClass = Class.forName("android.content.om.FabricatedOverlay$Builder", false, loader);
            Class<?> transactionClass = Class.forName("android.content.om.OverlayManagerTransaction", false, loader);
            Class<?> transactionBuilderClass = Class.forName(
                    "android.content.om.OverlayManagerTransaction$Builder", false, loader);
            Class<?> identifierClass = Class.forName(
                    "android.content.om.OverlayIdentifier", false, loader);
            Class<?> infoClass = Class.forName("android.content.om.OverlayInfo", false, loader);

 // The constructor is not stable across Android releases (API 37 dropped
 // the 3-String one), so take the shortest one that starts with the three
 // strings this code passes and fill any extra parameters with defaults.
            Constructor<?> overlayBuilderCtor = null;
            for (Constructor<?> candidate : builderClass.getDeclaredConstructors()) {
                Class<?>[] params = candidate.getParameterTypes();
                if (params.length >= 3 && params[0] == String.class
                        && params[1] == String.class && params[2] == String.class) {
                    if (overlayBuilderCtor == null
                            || params.length < overlayBuilderCtor.getParameterTypes().length) {
                        overlayBuilderCtor = candidate;
                    }
                }
            }
 // List/lookup only need the manager; a platform that dropped the Builder
            // constructors must not take those down with it.
            if (overlayBuilderCtor != null) overlayBuilderCtor.setAccessible(true);
 // Every handle below is optional at resolve time: the query actions
            // (list/lookup) must keep working on a build where the write API
            // changed; the mutating actions check for null and say what is missing.
            Constructor<?> txBuilderCtor = null;
            try { txBuilderCtor = transactionBuilderClass.getConstructor(); } catch (NoSuchMethodException ignored) {}
            Method overlayBuild = method(builderClass, "build");
            Method overlayGetIdentifier = method(overlayClass, "getIdentifier");
            Method txRegister = method(transactionBuilderClass, "registerFabricatedOverlay", overlayClass);
            Method txBuild = method(transactionBuilderClass, "build");
            Method txCommit = method(managerClass, "commit", transactionClass);
            Method setEnabledString = method(managerClass,
                    "setEnabled", String.class, boolean.class, UserHandle.class);

            Method getInfosForTargetUser = method(managerClass,
                    "getOverlayInfosForTarget", String.class, int.class);
            Method getInfosForTarget = method(managerClass,
                    "getOverlayInfosForTarget", String.class);
            Method getAllOverlaysUser = method(managerClass, "getAllOverlays", int.class);
            Method getAllOverlays = method(managerClass, "getAllOverlays");
            if (getInfosForTargetUser == null && getInfosForTarget == null
                    && getAllOverlaysUser == null && getAllOverlays == null) {
                throw new IllegalStateException("this build exposes no overlay query API");
            }

            return new Api(manager, identifierClass,
                    overlayBuilderCtor, overlayBuild, overlayGetIdentifier,
                    method(builderClass, "setResourceValue", String.class, int.class, int.class),
                    method(builderClass, "setResourceValue", String.class, int.class, String.class),
                    txBuilderCtor, txRegister,
                    method(transactionBuilderClass, "setEnabled",
                            identifierClass, boolean.class, int.class),
                    txBuild, txCommit,
                    method(transactionClass, "newInstance"),
                    method(transactionClass, "unregisterFabricatedOverlay", identifierClass),
                    setEnabledString, getInfosForTargetUser, getInfosForTarget,
                    getAllOverlaysUser, getAllOverlays,
                    method(infoClass, "isEnabled"),
                    method(infoClass, "getOverlayIdentifier"),
                    method(infoClass, "getTargetPackageName"),
                    method(infoClass, "getPackageName"),
                    method(managerClass, "getOverlayInfo", String.class, int.class));
        }
    }

    private static Method method(Class<?> owner, String name, Class<?>... params) {
        try {
            return owner.getMethod(name, params);
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------ common

    /** The process Context, however late the class is first used. */
    private static Context context() {
        try {
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Object application = thread.getMethod("currentApplication").invoke(null);
            if (application instanceof Context) {
                return ((Context) application).getApplicationContext();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Context requireContext() {
        Context context = context();
        if (context == null) throw new IllegalStateException("no application context in this process");
        return context;
    }

    /** userId = uid / 100000 (Android's per-user uid range); explicit {@code user} wins. */
    private static int userId(JSONObject arg) {
        if (arg.has("user") && !arg.isNull("user")) return arg.optInt("user", 0);
        return Process.myUid() / 100000;
    }

    private static UserHandle userHandle(int user) {
        if (user == Process.myUid() / 100000) return Process.myUserHandle();
        try {
            Method of = UserHandle.class.getMethod("of", int.class);
            return (UserHandle) of.invoke(null, user);
        } catch (Throwable t) {
            return UserHandle.getUserHandleForUid(user * 100000);
        }
    }

    private static List<String> strings(JSONObject arg, String key) {
        List<String> out = new ArrayList<>();
        Object raw = arg.opt(key);
        if (raw instanceof JSONArray) {
            JSONArray array = (JSONArray) raw;
            for (int i = 0; i < array.length(); i++) {
                String value = array.optString(i, "");
                if (!value.isEmpty()) out.add(value);
            }
        } else if (raw != null && raw != JSONObject.NULL) {
            String value = String.valueOf(raw);
            if (!value.isEmpty()) out.add(value);
        }
        return out;
    }

    private static Bundle ok(JSONObject data) {
        try {
            JSONObject out = new JSONObject();
            out.put("ok", true);
            if (data != null) {
                Iterator<String> keys = data.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    out.put(key, data.get(key));
                }
            }
            Bundle bundle = new Bundle();
            bundle.putString("json", out.toString());
            return bundle;
        } catch (Throwable t) {
            return error("could not build reply: " + describe(t));
        }
    }

    private static Bundle error(String message) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            out.put("error", message == null ? "unknown error" : message);
        } catch (Throwable ignored) {
        }
        Bundle bundle = new Bundle();
        bundle.putString("json", out.toString());
        return bundle;
    }

    private static String describe(Throwable throwable) {
        Throwable cause = throwable;
        while (cause instanceof java.lang.reflect.InvocationTargetException
                && cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        String name = cause.getClass().getSimpleName();
        return message == null || message.isEmpty() ? name : name + ": " + message;
    }
}
