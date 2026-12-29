package de.robv.android.xposed;
public final class XposedHelpers {
    public static Class<?> findClass(String name, ClassLoader cl) { return null; }
    public static Class<?> findClassIfExists(String name, ClassLoader cl) { return null; }
    public static Object getObjectField(Object obj, String name) { return null; }
    public static void setObjectField(Object obj, String name, Object value) {}
    public static int getIntField(Object obj, String name) { return 0; }
    public static void setIntField(Object obj, String name, int value) {}
    public static void setBooleanField(Object obj, String name, boolean value) {}
    public static Object getAdditionalInstanceField(Object obj, String name) { return null; }
    public static Object setAdditionalInstanceField(Object obj, String name, Object value) { return null; }
    public static Object callMethod(Object obj, String name, Object... args) { return null; }
    public static Object callStaticMethod(Class<?> clazz, String name, Object... args) { return null; }
}
