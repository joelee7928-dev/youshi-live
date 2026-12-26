package com.youshi.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * App 自更新专用文件提供者：只读暴露应用缓存 update/ 目录下的 APK
 * 给系统安装器（content://com.youshi.app.fileprovider/update/<文件名>）。
 * 自研实现避免为 FileProvider 引入 androidx 依赖；路径严格限定在
 * cache/update 内，拒绝目录穿越。
 */
public final class UpdateFileProvider extends ContentProvider {

    @Override
    public boolean onCreate() {
        return true;
    }

    private File resolve(Uri uri) throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        if (name == null || name.isEmpty() || name.contains("/")
                || name.contains("\\") || name.contains("..")
                || !name.toLowerCase(java.util.Locale.ROOT).endsWith(".apk")) {
            throw new FileNotFoundException("bad uri: " + uri);
        }
        File dir = new File(getContext().getCacheDir(), "update");
        File f = new File(dir, name);
        try {
            String dirPath = dir.getCanonicalPath();
            String filePath = f.getCanonicalPath();
            if (!filePath.startsWith(dirPath + File.separator)) {
                throw new FileNotFoundException("bad uri: " + uri);
            }
        } catch (java.io.IOException e) {
            throw new FileNotFoundException("bad uri: " + uri);
        }
        if (!f.isFile()) throw new FileNotFoundException("not found: " + uri);
        return f;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {
        if (mode != null && !mode.startsWith("r")) {
            throw new FileNotFoundException("read only");
        }
        return ParcelFileDescriptor.open(resolve(uri),
                ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        try {
            File f = resolve(uri);
            MatrixCursor c = new MatrixCursor(new String[]{
                    OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
            c.addRow(new Object[]{f.getName(), f.length()});
            return c;
        } catch (FileNotFoundException e) {
            return null;
        }
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
                      String[] selectionArgs) {
        throw new UnsupportedOperationException("read only");
    }
}
