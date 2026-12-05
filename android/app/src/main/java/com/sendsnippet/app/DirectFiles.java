package com.sendsnippet.app;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

final class DirectFiles implements AutoCloseable {
    private final Context context;
    private final File legacy;
    private final Uri uri;
    final OutputStream output;
    private boolean saved;

    DirectFiles(Context context, String name) throws IOException {
        this.context = context;
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, name);
            values.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream");
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            uri = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            legacy = null;
            if (uri == null) throw new IOException("Could not create a file in Downloads.");
            OutputStream stream;
            try {
                stream = context.getContentResolver().openOutputStream(uri);
                if (stream == null) throw new IOException("Could not write to Downloads.");
            } catch (Exception failure) {
                context.getContentResolver().delete(uri, null, null);
                throw failure;
            }
            output = new java.io.BufferedOutputStream(stream, 256 * 1024);
        } else {
            File directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!directory.exists() && !directory.mkdirs()) throw new IOException("Could not open Downloads.");
            File file = new File(directory, name);
            for (int i = 1; !file.createNewFile(); i++) file = new File(directory, i + "-" + name);
            legacy = file;
            uri = FileProvider.getUriForFile(context, context.getPackageName() + ".files", file);
            output = new java.io.BufferedOutputStream(new FileOutputStream(file), 256 * 1024);
        }
    }

    String finish() throws IOException {
        output.close();
        if (legacy == null) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.IS_PENDING, 0);
            if (context.getContentResolver().update(uri, values, null, null) != 1) {
                throw new IOException("Could not finish saving the file.");
            }
        }
        saved = true;
        return uri.toString();
    }

    @Override public void close() throws IOException {
        if (saved) return;
        try { output.close(); }
        finally {
            if (legacy == null) context.getContentResolver().delete(uri, null, null);
            else legacy.delete();
        }
    }
}
