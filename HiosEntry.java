package dev.colorcc;

import android.content.ComponentName;
import android.content.Context;
import android.content.res.Resources;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

/**
 * Entry point for the patched ColorCC. On Samsung it hands over to the
 * original Hook untouched. On HiOS (detected by Transsion's control center
 * class) it installs a separate path: the same Panel is placed in the HiOS
 * control center root, fed by HiOS shade expansion and tile data.
 */
public class HiosEntry implements IXposedHookLoadPackage {
    static final String SUI = "com.android.systemui";

    private static final String CCC = "com.transsion.systemui.controlcenter.ControlCenterController";
    private static final String QCP = "com.transsion.systemui.controlcenter.QCPanelView";
    private static final String CTI =
            "com.android.systemui.qs.pipeline.domain.interactor.CurrentTilesInteractorImpl";
    private static final int MAX_CRASHES = 3;
    private static final String TAG = "[ColorCC-HiOS] ";

    private static final HiosAdapter ADAPTER = new HiosAdapter();
    private static final HiosHost HOST = new HiosHost();

    private static boolean hiosInstalled;
    private static boolean firstExpansionLogged;
    private static WeakReference<ViewGroup> root = new WeakReference<ViewGroup>(null);
    private static WeakReference<Object> controller = new WeakReference<Object>(null);
    private static Method onShadeExpansion;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        if (!SUI.equals(lp.packageName)) return;
        if (lp.processName != null && !SUI.equals(lp.processName)) return;

        if (exists(CCC, lp.classLoader)) {
            try {
                installHios(lp.classLoader);
            } catch (Throwable t) {
                log("install failed, stock panel stays: " + t);
            }
        } else {
            // Not HiOS: run the original ColorCC exactly as before.
            Object original = Class.forName("dev.colorcc.Hook").getDeclaredConstructor().newInstance();
            ((IXposedHookLoadPackage) original).handleLoadPackage(lp);
        }
    }

    private static synchronized void installHios(ClassLoader cl) throws Throwable {
        if (hiosInstalled) return;
        hiosInstalled = true;

        int crashes = readCrashes();
        if (crashes >= MAX_CRASHES) {
            log("disabled after repeated crashes. Delete colorcc_crashes in SystemUI files to re-enable.");
            return;
        }

        hookCrashCounter();

        // Panel reads these three statics instead of Samsung's objects.
        setHookStatic("oneUi8", Boolean.TRUE);
        setHookStatic("adapter", ADAPTER);

        // ColorCC groups tiles into Wi-Fi / Bluetooth / SIM cards by spec name. HiOS
        // names mobile data "dataconnection", which Logic.kind does not know.
        try {
            Class<?> logic = Class.forName("dev.colorcc.Logic", false, HiosEntry.class.getClassLoader());
            XposedBridge.hookAllMethods(logic, "kind", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object r = param.getResult();
                        if (param.args.length == 1 && r instanceof Integer && ((Integer) r).intValue() == 0
                                && "dataconnection".equalsIgnoreCase(String.valueOf(param.args[0]))) {
                            param.setResult(Integer.valueOf(3));
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            log("kind hook not installed: " + t);
        }

        XposedBridge.hookAllConstructors(Class.forName(CTI, false, cl), new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    HOST.bind(param.thisObject, param.thisObject.getClass().getClassLoader());
                    setHookStatic("host", HOST);
                    log("tile host bound to " + param.thisObject.getClass().getSimpleName());
                } catch (Throwable t) {
                    log("tile host: " + t);
                }
            }
        });

        Class<?> ccc = Class.forName(CCC, false, cl);
        XposedBridge.hookAllMethods(ccc, "onFragmentViewCreated", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    attach(param.thisObject);
                } catch (Throwable t) {
                    log("attach: " + t);
                }
            }
        });
        XposedBridge.hookAllMethods(ccc, "setExpandedHeightInternal", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    expansion(param.thisObject);
                } catch (Throwable t) {
                    log("expansion: " + t);
                }
            }
        });

        // Let our panel receive touches once the shade is open (same idea as iControlCenter).
        try {
            Class<?> qcp = Class.forName(QCP, false, cl);
            XposedBridge.hookAllMethods(qcp, "onInterceptTouchEvent", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!Boolean.TRUE.equals(param.getResult())) return;
                        MotionEvent ev = (MotionEvent) param.args[0];
                        if (ev.getActionMasked() == MotionEvent.ACTION_CANCEL) return;
                        View v = (View) param.thisObject;
                        Object ctl = controller.get();
                        float fraction = floatField(ctl, "mExpandedFraction", -1f);
                        boolean tracking = boolField(ctl, "mTracking");
                        if (v.getVisibility() == View.VISIBLE && fraction >= 0.5f && !tracking) {
                            param.setResult(Boolean.FALSE);
                        }
                    } catch (Throwable t) {
                        log("intercept: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            log("touch hook not installed: " + t);
        }

        log("HiOS path installed");
    }

    /** Puts ColorCC's Panel into the HiOS control center root view. */
    private static void attach(Object ctl) throws Throwable {
        controller = new WeakReference<Object>(ctl);
        Object rootObj = field(ctl, "mRootView");
        if (!(rootObj instanceof ViewGroup)) {
            log("ControlCenterController.mRootView is " + (rootObj == null ? "null" : rootObj.getClass().getName()));
            return;
        }
        ViewGroup vg = (ViewGroup) rootObj;
        root = new WeakReference<ViewGroup>(vg);

        for (int i = 0; i < vg.getChildCount(); i++) {
            if (vg.getChildAt(i).getClass().getName().equals("dev.colorcc.Panel")) {
                return; // already placed in this root
            }
        }
        log("placing panel in " + vg.getClass().getName() + " (" + vg.getChildCount() + " children)");
        Method place = Class.forName("dev.colorcc.Hook").getDeclaredMethod("place", ViewGroup.class);
        place.setAccessible(true);
        place.invoke(null, vg);
    }

    private static void expansion(Object ctl) throws Throwable {
        float fraction = floatField(ctl, "mExpandedFraction", 0f);
        ADAPTER.expansionFraction.value = Float.valueOf(fraction);
        setHookStatic("qsExpansion", Float.valueOf(fraction));

        Object panel = getHookStatic("panel");
        if (panel != null) {
            if (onShadeExpansion == null) {
                onShadeExpansion = panel.getClass().getMethod("onShadeExpansion", float.class);
            }
            onShadeExpansion.invoke(panel, Float.valueOf(fraction));
        }
        if (!firstExpansionLogged && fraction > 0f) {
            firstExpansionLogged = true;
            log("first expansion " + fraction + ", panel " + (panel != null ? "present" : "missing"));
        }
    }

    // ---- crash guard (shares ColorCC's counter and limit) ----

    private static void hookCrashCounter() {
        try {
            XposedBridge.hookAllMethods(Thread.class, "dispatchUncaughtException", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Class<?> hook = Class.forName("dev.colorcc.Hook");
                        Method isOurs = hook.getDeclaredMethod("isOurs", Throwable.class);
                        isOurs.setAccessible(true);
                        if (Boolean.TRUE.equals(isOurs.invoke(null, param.args[0]))) {
                            Method write = hook.getDeclaredMethod("writeCrashes", int.class);
                            write.setAccessible(true);
                            write.invoke(null, Integer.valueOf(readCrashes() + 1));
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            log("crash counter not hooked: " + t);
        }
    }

    private static int readCrashes() {
        try {
            Method m = Class.forName("dev.colorcc.Hook").getDeclaredMethod("readCrashes");
            m.setAccessible(true);
            return ((Integer) m.invoke(null)).intValue();
        } catch (Throwable t) {
            return 0;
        }
    }

    // ---- reflection helpers ----

    static View rootView() {
        return root.get();
    }

    static void log(String s) {
        XposedBridge.log(TAG + s);
    }

    /**
     * Calls the first non-bridge method with this name and argument count.
     * Public methods are tried first because they include interface default
     * methods (getCurrentQSTiles and friends live on the interface).
     */
    static Object call(Object target, String name, Object... args) throws Exception {
        java.util.ArrayList<Method> candidates = new java.util.ArrayList<Method>();
        for (Method m : target.getClass().getMethods()) candidates.add(m);
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) candidates.add(m);
        }
        for (Method m : candidates) {
            if (!m.getName().equals(name) || m.getParameterTypes().length != args.length) continue;
            if (m.isBridge() || m.isSynthetic()) continue;
            m.setAccessible(true);
            try {
                return m.invoke(target, args);
            } catch (IllegalArgumentException wrongTypes) {
                // try the next overload
            }
        }
        throw new NoSuchMethodException(target.getClass().getName() + "." + name);
    }

    private static boolean exists(String name, ClassLoader cl) {
        try {
            Class.forName(name, false, cl);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Object field(Object obj, String name) {
        if (obj == null) return null;
        for (Class<?> c = obj.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static float floatField(Object obj, String name, float fallback) {
        Object v = field(obj, name);
        return v instanceof Number ? ((Number) v).floatValue() : fallback;
    }

    private static boolean boolField(Object obj, String name) {
        return Boolean.TRUE.equals(field(obj, name));
    }

    private static Object getHookStatic(String name) throws Exception {
        Field f = Class.forName("dev.colorcc.Hook").getDeclaredField(name);
        f.setAccessible(true);
        return f.get(null);
    }

    private static void setHookStatic(String name, Object value) throws Exception {
        Field f = Class.forName("dev.colorcc.Hook").getDeclaredField(name);
        f.setAccessible(true);
        f.set(null, value);
    }
}

/** Minimal stand-in for a Kotlin StateFlow: Panel only calls getValue(). */
final class Flow {
    public volatile Object value;

    public Flow(Object initial) {
        this.value = initial;
    }

    public Object getValue() {
        return value;
    }
}

/**
 * Stands in for Samsung's SecQSPanelComposeAdapter. Panel reads fields by name
 * through reflection and treats missing ones as "none", so only the shade
 * position is provided here.
 */
final class HiosAdapter {
    public final Flow expansionFraction = new Flow(Float.valueOf(0f));
}

/**
 * Stands in for Samsung's QSHostAdapter on HiOS. Panel calls these methods by
 * name, so the names and argument types must stay as they are. Everything is
 * forwarded to the AOSP CurrentTilesInteractor that HiOS SystemUI ships.
 *
 * HiOS draws Wi-Fi and mobile data in its own cards, so they are not in the
 * current tile list. getTiles() adds them (created once, then reused) so
 * Panel can fill its Wi-Fi, Bluetooth and SIM cards.
 */
final class HiosHost {
    private static final String TILE_SPEC = "com.android.systemui.qs.pipeline.shared.TileSpec";
    private static final int MAX_TRIES = 4;
    /** Specs tried, in order, for card kind 1 (Wi-Fi), 2 (Bluetooth), 3 (mobile data). */
    private static final String[][] KIND_SPECS = {
        {}, {"wifi", "internet"}, {"bt"}, {"dataconnection", "cell", "mobile_data"}
    };

    /** Panel reads this field by name, then calls getTileBySpecString on it. */
    public final Lookup interactor = new Lookup(this);

    private volatile Object real;
    private volatile ClassLoader loader;
    private int lastCount = -1;
    private final HashMap<Integer, Object> extra = new HashMap<Integer, Object>();
    private final int[] tries = new int[4];
    private final HashSet<String> failed = new HashSet<String>();

    void bind(Object realInteractor, ClassLoader cl) {
        real = realInteractor;
        loader = cl;
        synchronized (this) {
            extra.clear();
            for (int i = 0; i < tries.length; i++) tries[i] = 0;
        }
    }

    /** Same grouping as ColorCC's Logic.kind. */
    static int kindOf(String spec) {
        if (spec == null) return 0;
        if ("wifi".equalsIgnoreCase(spec) || "internet".equalsIgnoreCase(spec)) return 1;
        if ("bt".equalsIgnoreCase(spec) || "Bluetooth".equalsIgnoreCase(spec)) return 2;
        if ("dataconnection".equalsIgnoreCase(spec) || "cell".equalsIgnoreCase(spec)
                || "cellular".equalsIgnoreCase(spec) || "mobile_data".equalsIgnoreCase(spec)
                || "MobileData".equalsIgnoreCase(spec)) return 3;
        return 0;
    }

    /** Samsung-style names that Panel may ask for, mapped to AOSP spec strings. */
    private static String alias(String spec) {
        if ("Wifi".equals(spec)) return "wifi";
        if ("Bluetooth".equals(spec)) return "bt";
        if ("MobileData".equals(spec) || "Cellular".equals(spec) || "cell".equals(spec)) return "dataconnection";
        return spec;
    }

    private ArrayList<Object> realTiles() {
        ArrayList<Object> out = new ArrayList<Object>();
        Object r = real;
        if (r == null) return out;
        try {
            Object v = HiosEntry.call(r, "getCurrentQSTiles");
            if (v instanceof Collection) out.addAll((Collection<?>) v);
        } catch (Throwable t) {
            HiosEntry.log("getTiles: " + t);
        }
        return out;
    }

    private static boolean hasKind(List<Object> tiles, int kind) {
        for (Object tile : tiles) {
            try {
                Object s = HiosEntry.call(tile, "getTileSpec");
                if (!(s instanceof String) || kindOf((String) s) != kind) continue;
                // a tile that reports itself unavailable never fills a card
                if (!Boolean.FALSE.equals(HiosEntry.call(tile, "isAvailable"))) return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /** Creates the missing Wi-Fi / Bluetooth / data tile once and keeps it. */
    private synchronized Object makeKind(int kind) {
        Object have = extra.get(Integer.valueOf(kind));
        if (have != null) return have;
        if (tries[kind] >= MAX_TRIES) return null;
        tries[kind]++;
        for (String spec : KIND_SPECS[kind]) {
            Object tile = createTile(spec);
            if (tile != null) {
                extra.put(Integer.valueOf(kind), tile);
                HiosEntry.log("added missing '" + spec + "' tile for card kind " + kind);
                return tile;
            }
        }
        if (tries[kind] >= MAX_TRIES) {
            HiosEntry.log("gave up creating a tile for card kind " + kind + " (see createTile lines above)");
        }
        return null;
    }

    public Collection<Object> getTiles() {
        ArrayList<Object> out = realTiles();
        if (!out.isEmpty()) {
            boolean mainThread = Looper.myLooper() == Looper.getMainLooper();
            for (int kind = 1; kind <= 3; kind++) {
                if (hasKind(out, kind)) continue;
                Object t;
                synchronized (this) {
                    t = extra.get(Integer.valueOf(kind));
                }
                if (t == null && mainThread) t = makeKind(kind);
                if (t != null) out.add(t);
            }
        }
        if (out.size() != lastCount) {
            lastCount = out.size();
            StringBuilder names = new StringBuilder();
            for (Object tile : out) {
                try {
                    names.append(names.length() == 0 ? "" : ", ").append(HiosEntry.call(tile, "getTileSpec"));
                } catch (Throwable ignored) {
                }
            }
            HiosEntry.log("tiles now " + out.size() + ": " + names);
        }
        return out;
    }

    public List<Object> getSpecs() {
        ArrayList<Object> out = new ArrayList<Object>();
        Object r = real;
        if (r == null) return out;
        try {
            Object v = HiosEntry.call(r, "getCurrentTilesSpecs");
            if (v instanceof Collection) out.addAll((Collection<?>) v);
        } catch (Throwable t) {
            HiosEntry.log("getSpecs: " + t);
        }
        return out;
    }

    public Object createTile(String spec) {
        Object r = real;
        if (r == null) return null;
        try {
            Object ts = toSpec(alias(spec));
            if (ts == null) {
                fail(spec, "not a valid tile spec");
                return null;
            }
            Object tile = HiosEntry.call(r, "createTileSync", ts);
            if (tile == null) fail(spec, "createTileSync returned null");
            return tile;
        } catch (Throwable t) {
            Throwable c = t;
            if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) {
                c = t.getCause();
            }
            fail(spec, c.toString());
            return null;
        }
    }

    /** Logs each failing spec once, so the log stays readable. */
    private void fail(String spec, String why) {
        synchronized (failed) {
            if (failed.add(spec)) HiosEntry.log("createTile " + spec + ": " + why);
        }
    }

    public void changeTilesByUser(List<?> before, List<?> after) {
        Object r = real;
        if (r == null) return;
        try {
            ArrayList<Object> specs = new ArrayList<Object>();
            for (Object o : after) {
                Object ts = toSpec(String.valueOf(o));
                if (ts != null) specs.add(ts);
            }
            HiosEntry.call(r, "setTiles", specs);
        } catch (Throwable t) {
            HiosEntry.log("changeTilesByUser: " + t);
        }
    }

    public boolean isAvailableCustomTile(String spec) {
        return true;
    }

    /** The real defaults only: the editor's Reset button adds all of these. */
    public List<Object> getDefaultTileList() {
        ArrayList<Object> out = new ArrayList<Object>();
        try {
            View root = HiosEntry.rootView();
            if (root == null) return out;
            Context ctx = root.getContext();
            Resources res = ctx.getResources();
            int id = res.getIdentifier("quick_settings_tiles_default", "string", HiosEntry.SUI);
            if (id != 0) {
                for (String s : res.getString(id).split(",")) {
                    s = s.trim();
                    if (!s.isEmpty()) out.add(s);
                }
            }
        } catch (Throwable t) {
            HiosEntry.log("getDefaultTileList: " + t);
        }
        return out;
    }

    /**
     * Returns a TileSpec for the string, or null when it is not a usable spec.
     * HiOS SystemUI is shrunk: TileSpec.create and its Companion are gone (the
     * function was moved into an unrelated class), so the spec is built with
     * the public constructors, which stay put.
     */
    private Object toSpec(String spec) throws Exception {
        if (spec == null || spec.trim().isEmpty()) return null;
        spec = spec.trim();
        ClassLoader cl = loader;
        if (spec.startsWith("custom(") && spec.endsWith(")")) {
            ComponentName cn = ComponentName.unflattenFromString(spec.substring(7, spec.length() - 1));
            if (cn == null) return null;
            Class<?> c = Class.forName(TILE_SPEC + "$CustomTileSpec", false, cl);
            for (Constructor<?> k : c.getDeclaredConstructors()) {
                Class<?>[] p = k.getParameterTypes();
                if (p.length != 2) continue;
                Object[] args = new Object[2];
                boolean ok = true;
                for (int i = 0; i < 2; i++) {
                    if (p[i] == ComponentName.class) args[i] = cn;
                    else if (p[i] == String.class) args[i] = spec;
                    else ok = false;
                }
                if (!ok) continue;
                k.setAccessible(true);
                return k.newInstance(args);
            }
            throw new NoSuchMethodException("CustomTileSpec(ComponentName, String)");
        }
        Class<?> c = Class.forName(TILE_SPEC + "$PlatformTileSpec", false, cl);
        for (Constructor<?> k : c.getDeclaredConstructors()) {
            Class<?>[] p = k.getParameterTypes();
            if (p.length == 1 && p[0] == String.class) {
                k.setAccessible(true);
                return k.newInstance(spec);
            }
        }
        throw new NoSuchMethodException("PlatformTileSpec(String)");
    }

    public static final class Lookup {
        private final HiosHost owner;

        Lookup(HiosHost owner) {
            this.owner = owner;
        }

        public Object getTileBySpecString(String spec) {
            try {
                int kind = kindOf(spec);
                for (Object tile : owner.getTiles()) {
                    Object s = HiosEntry.call(tile, "getTileSpec");
                    if (spec.equals(s)) return tile;
                    if (kind != 0 && s instanceof String && kindOf((String) s) == kind) return tile;
                }
            } catch (Throwable t) {
                HiosEntry.log("getTileBySpecString " + spec + ": " + t);
            }
            return owner.createTile(spec);
        }
    }
}
