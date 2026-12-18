#!/usr/bin/env bash
# Builds ColorCC-HiOS.apk from ColorCC.apk: adds the HiOS entry as an extra dex
# and points xposed_init at it. The original Hook is left untouched.
set -euo pipefail

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[ -n "$SDK" ] || { echo "ANDROID_HOME not set"; exit 1; }
BT="$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)"
ANDROID_JAR="$(ls -d "$SDK"/platforms/android-*/android.jar | sort -V | tail -1)"
echo "build-tools: $BT"
echo "android.jar: $ANDROID_JAR"

rm -rf build && mkdir -p build/stubsrc build/stubs build/classes build/dex build/apk

# 1. compile-only Xposed API stubs (never packaged)
S=build/stubsrc/de/robv/android/xposed
mkdir -p "$S/callbacks"
cat > "$S/IXposedHookLoadPackage.java" <<'JAVA'
package de.robv.android.xposed;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
public interface IXposedHookLoadPackage {
    void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable;
}
JAVA
cat > "$S/callbacks/XC_LoadPackage.java" <<'JAVA'
package de.robv.android.xposed.callbacks;
public abstract class XC_LoadPackage {
    public static final class LoadPackageParam {
        public String packageName;
        public String processName;
        public ClassLoader classLoader;
    }
}
JAVA
cat > "$S/XC_MethodHook.java" <<'JAVA'
package de.robv.android.xposed;
public abstract class XC_MethodHook {
    public XC_MethodHook() {}
    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {}
    protected void afterHookedMethod(MethodHookParam param) throws Throwable {}
    public static final class MethodHookParam {
        public java.lang.reflect.Member method;
        public Object thisObject;
        public Object[] args;
        public Object getResult() { return null; }
        public void setResult(Object result) {}
    }
    public abstract static class Unhook {}
}
JAVA
cat > "$S/XposedBridge.java" <<'JAVA'
package de.robv.android.xposed;
import java.util.Set;
public final class XposedBridge {
    public static void log(String text) {}
    public static void log(Throwable t) {}
    public static Set<XC_MethodHook.Unhook> hookAllMethods(Class<?> c, String n, XC_MethodHook cb) { return null; }
    public static Set<XC_MethodHook.Unhook> hookAllConstructors(Class<?> c, XC_MethodHook cb) { return null; }
}
JAVA
javac --release 8 -d build/stubs $(find build/stubsrc -name '*.java')

# 2. our classes, against the stubs and android.jar
javac --release 8 -Xlint:-options -cp "build/stubs:$ANDROID_JAR" -d build/classes HiosEntry.java

# 3. dex only our classes (stubs are not included)
"$BT/d8" --lib "$ANDROID_JAR" --min-api 33 --output build/dex $(find build/classes -name '*.class')

# 4. repack ColorCC.apk with the extra dex and a new xposed_init
( cd build/apk && unzip -q ../../ColorCC.apk && rm -rf META-INF )
EXISTING=$(ls build/apk/classes*.dex | wc -l)
cp build/dex/classes.dex "build/apk/classes$((EXISTING + 1)).dex"
printf 'dev.colorcc.HiosEntry\n' > build/apk/assets/xposed_init

# resources.arsc must be stored uncompressed (targetSdk 30+)
( cd build/apk && zip -q -0 ../unsigned.apk resources.arsc && zip -q -r ../unsigned.apk . -x resources.arsc )

# 5. align and sign
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk
if [ ! -f signing.jks ]; then
  keytool -genkeypair -keystore signing.jks -storepass colorcc -keypass colorcc \
    -alias colorcc -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=ColorCC HiOS"
fi
"$BT/apksigner" sign --ks signing.jks --ks-pass pass:colorcc --key-pass pass:colorcc \
  --out build/ColorCC-HiOS.apk build/aligned.apk
"$BT/apksigner" verify build/ColorCC-HiOS.apk
echo "built: build/ColorCC-HiOS.apk"
