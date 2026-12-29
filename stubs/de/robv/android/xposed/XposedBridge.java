package de.robv.android.xposed;
import java.lang.reflect.Member;
import java.util.Set;
public final class XposedBridge {
    public static void log(String s) {}
    public static void log(Throwable t) {}
    public static Set<Member> hookAllConstructors(Class<?> c, XC_MethodHook h) { return null; }
    public static Set<Member> hookAllMethods(Class<?> c, String name, XC_MethodHook h) { return null; }
}
