package android.content.res;
import android.graphics.drawable.Drawable;
import android.util.DisplayMetrics;
public class XResources {
    public void setReplacement(String packageName, String type, String name, Object value) {}
    public int getIdentifier(String name, String defType, String defPackage) { return 0; }
    public DisplayMetrics getDisplayMetrics() { return null; }
    public float getDimension(int id) { return 0; }
    public abstract static class DrawableLoader {
        public DrawableLoader() {}
        public abstract Drawable newDrawable(XResources res, int id);
    }
    public static class DimensionReplacement {
        public DimensionReplacement(float value, int unit) {}
    }
}
