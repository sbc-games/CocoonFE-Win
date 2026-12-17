package cocoon.host.shadows;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.provider.DocumentsProvider;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

/**
 * On a device, ContentResolver turns every query into the Bundle form before it reaches a
 * provider, and DocumentsProvider only implements that form (its other query methods throw
 * "Pre-Android-O query format not supported"). Robolectric's resolver calls the provider's
 * selection/sortOrder methods directly; this does the device's conversion.
 */
@Implements(DocumentsProvider.class)
public class HostDocumentsProvider {
    @RealObject private DocumentsProvider real;

    /** ContentResolver.createSqlQueryBundle (hidden API) */
    private static android.os.Bundle args(String selection, String[] selectionArgs, String sortOrder) {
        android.os.Bundle b = new android.os.Bundle();
        if (selection != null) b.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection);
        if (selectionArgs != null) b.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs);
        if (sortOrder != null) b.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, sortOrder);
        return b;
    }

    @Implementation
    protected Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return real.query(uri, projection, args(selection, selectionArgs, sortOrder), null);
    }

    @Implementation
    protected Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder,
            CancellationSignal signal) {
        return real.query(uri, projection, args(selection, selectionArgs, sortOrder), signal);
    }
}
