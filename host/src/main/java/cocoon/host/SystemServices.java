package cocoon.host;

import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.ComponentName;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ProviderInfo;
import android.provider.DocumentsContract;
import cocoon.host.storage.WinDocumentsProvider;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadows.ShadowPackageManager;

/** System apps' components that Cocoon talks to, registered in the runtime's package manager. */
final class SystemServices {
    private SystemServices() {}

    /** com.android.externalstorage: the external-storage documents provider (Windows-backed). */
    /**
     * "All files access" (MANAGE_EXTERNAL_STORAGE): the app runs with the Windows user's file
     * permissions, so the device reports what it reports after the user grants that access.
     * Also registers the app's uid, which the framework looks up to answer this.
     */
    static void grantAllFilesAccess() {
        Application app = RuntimeEnvironment.getApplication();
        String pkg = app.getPackageName();
        int uid = app.getApplicationInfo().uid;
        shadowOf(app.getPackageManager()).setPackagesForUid(uid, pkg);
        android.app.AppOpsManager ops = app.getSystemService(android.app.AppOpsManager.class);
        shadowOf(ops).setMode("android:manage_external_storage", uid, pkg, android.app.AppOpsManager.MODE_ALLOWED);
        shadowOf(app).grantPermissions("android.permission.MANAGE_EXTERNAL_STORAGE");
    }

    static void installDocumentsProvider() {
        Application app = RuntimeEnvironment.getApplication();
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = "com.android.externalstorage";
        ai.enabled = true;
        ai.flags = ApplicationInfo.FLAG_SYSTEM;
        ProviderInfo pi = new ProviderInfo();
        pi.authority = WinDocumentsProvider.AUTHORITY;
        pi.packageName = ai.packageName;
        pi.name = WinDocumentsProvider.class.getName();
        pi.applicationInfo = ai;
        pi.exported = true;
        pi.enabled = true;
        pi.grantUriPermissions = true;
        pi.readPermission = android.Manifest.permission.MANAGE_DOCUMENTS;
        pi.writePermission = android.Manifest.permission.MANAGE_DOCUMENTS;
        Robolectric.buildContentProvider(WinDocumentsProvider.class).create(pi);

        // DocumentsContract.isDocumentUri() asks the package manager which providers
        // implement android.content.action.DOCUMENTS_PROVIDER.
        PackageInfo pkg = new PackageInfo();
        pkg.packageName = ai.packageName;
        pkg.applicationInfo = ai;
        ShadowPackageManager spm = shadowOf(app.getPackageManager());
        spm.installPackage(pkg);
        spm.addOrUpdateProvider(pi);   // adds it to the package and creates its filter list
        spm.addIntentFilterForProvider(new ComponentName(pi.packageName, pi.name), new IntentFilter(DocumentsContract.PROVIDER_INTERFACE));
        System.out.println("[storage] documents provider " + pi.authority + " installed");
    }
}
