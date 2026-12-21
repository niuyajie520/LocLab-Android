package de.robv.android.xposed.callbacks;

public abstract class XC_LoadPackage {
    public abstract static class LoadPackageParam {
        public String packageName;
        public String processName;
        public ClassLoader classLoader;
    }
}
