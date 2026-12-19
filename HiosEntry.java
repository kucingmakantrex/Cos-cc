package dev.colorcc;

import android.content.Context;
import android.content.res.Resources;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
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
    /** Slider ceiling for "edge shine" (tune index 1): 10.0 shows as 1000, stock is 2.0 / 200. */
    private static final float EDGE_SHINE_MAX = 10.0f;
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
        widenEdgeShine();
        log("placing panel in " + vg.getClass().getName() + " (" + vg.getChildCount() + " children)");
        Method place = Class.forName("dev.colorcc.Hook").getDeclaredMethod("place", ViewGroup.class);
        place.setAccessible(true);
        place.invoke(null, vg);
    }

    /**
     * Raises the edge shine slider ceiling. The slider and the value clamp both read
     * Glass.TUNE_RANGE, and the array contents stay writable even though it is final.
     */
    private static void widenEdgeShine() {
        try {
            Field f = Class.forName("dev.colorcc.Glass").getDeclaredField("TUNE_RANGE");
            f.setAccessible(true);
            float[][] range = (float[][]) f.get(null);
            if (range[1][1] < EDGE_SHINE_MAX) {
                range[1][1] = EDGE_SHINE_MAX;
                log("edge shine ceiling raised to " + Math.round(EDGE_SHINE_MAX * 100f));
            }
        } catch (Throwable t) {
            log("edge shine ceiling not raised: " + t);
        }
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
 */
final class HiosHost {
    private static final String TILE_SPEC = "com.android.systemui.qs.pipeline.shared.TileSpec";

    /** Panel reads this field by name, then calls getTileBySpecString on it. */
    public final Lookup interactor = new Lookup(this);

    private volatile Object real;
    private volatile ClassLoader loader;
    private int lastCount = -1;

    void bind(Object realInteractor, ClassLoader cl) {
        real = realInteractor;
        loader = cl;
    }

    public Collection<Object> getTiles() {
        ArrayList<Object> out = new ArrayList<Object>();
        Object r = real;
        if (r == null) return out;
        try {
            Object v = HiosEntry.call(r, "getCurrentQSTiles");
            if (v instanceof Collection) out.addAll((Collection<?>) v);
        } catch (Throwable t) {
            HiosEntry.log("getTiles: " + t);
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
            Object ts = toSpec(spec);
            if (ts == null) return null;
            return HiosEntry.call(r, "createTileSync", ts);
        } catch (Throwable t) {
            HiosEntry.log("createTile " + spec + ": " + t);
            return null;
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

    /** Returns a TileSpec for the string, or null when SystemUI calls it invalid. */
    private Object toSpec(String spec) throws Exception {
        Class<?> c = Class.forName(TILE_SPEC, false, loader);
        Object result = null;
        try {
            Method m = c.getMethod("create", String.class);
            if (Modifier.isStatic(m.getModifiers())) result = m.invoke(null, spec);
        } catch (NoSuchMethodException ignored) {
        }
        if (result == null) {
            Object companion = c.getField("Companion").get(null);
            Method m = companion.getClass().getMethod("create", String.class);
            result = m.invoke(companion, spec);
        }
        if (result != null && "Invalid".equals(result.getClass().getSimpleName())) return null;
        return result;
    }

    public static final class Lookup {
        private final HiosHost owner;

        Lookup(HiosHost owner) {
            this.owner = owner;
        }

        public Object getTileBySpecString(String spec) {
            try {
                for (Object tile : owner.getTiles()) {
                    Object s = HiosEntry.call(tile, "getTileSpec");
                    if (spec.equals(s)) return tile;
                }
            } catch (Throwable t) {
                HiosEntry.log("getTileBySpecString " + spec + ": " + t);
            }
            return owner.createTile(spec);
        }
    }
}
