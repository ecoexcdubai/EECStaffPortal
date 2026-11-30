package ae.eec.portal;

import android.content.Context;

/** the app's version name, read from the installed package (no generated BuildConfig needed) */
final class BuildConfigVersion {
    private BuildConfigVersion() { }
    static String name(Context c) {
        try { return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName; }
        catch (Exception e) { return "1.0"; }
    }
}
