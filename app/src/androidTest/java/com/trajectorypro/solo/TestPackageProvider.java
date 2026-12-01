package com.trajectorypro.solo;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Serves the sample packages of the test APK's {@code packages/} resources over
 * {@code content://com.trajectorypro.solo.test.packages/<name>}, answering DISPLAY_NAME/SIZE
 * queries and opening a stream, like a document provider would.
 *
 * Java on purpose: the provider runs in the test APK's own process, whose dex has no Kotlin runtime.
 */
public class TestPackageProvider extends ContentProvider {
    private File materialize(Uri uri) throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        File out = new File(getContext().getCacheDir(), "served-" + Math.abs(name.hashCode()));
        try (InputStream in = TestPackageProvider.class.getClassLoader().getResourceAsStream("packages/" + name)) {
            if (in == null) throw new FileNotFoundException(name);
            try (OutputStream os = new FileOutputStream(out)) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; ) os.write(buf, 0, n);
            }
        } catch (IOException e) {
            throw new FileNotFoundException(e.toString());
        }
        return out;
    }

    @Override public boolean onCreate() { return true; }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        String[] cols = projection != null ? projection : new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor c = new MatrixCursor(cols);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            row[i] = OpenableColumns.DISPLAY_NAME.equals(cols[i]) ? uri.getLastPathSegment() : (Object) Long.valueOf(0L);
        }
        c.addRow(row);
        return c;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(materialize(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) { return "application/octet-stream"; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] args) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return 0; }
}
