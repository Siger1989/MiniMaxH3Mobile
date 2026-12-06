package com.siger.minimaxh3;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

public final class GallerySaver {

    private GallerySaver() {
    }

    public static Uri saveVideoToGallery(Context context, File sourceMp4, String displayName) throws Exception {
        if (sourceMp4 == null || !sourceMp4.exists()) {
            throw new Exception("本地视频文件尚未下载完成");
        }

        String safeName = (displayName == null || displayName.trim().isEmpty())
                ? "MiniMaxH3_" + System.currentTimeMillis() + ".mp4"
                : displayName.trim();
        if (!safeName.endsWith(".mp4")) {
            safeName = safeName + ".mp4";
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = context.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Video.Media.DISPLAY_NAME, safeName);
            values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/MiniMaxH3");
            values.put(MediaStore.Video.Media.IS_PENDING, 1);

            Uri itemUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
            if (itemUri == null) {
                throw new Exception("无法创建相册视频条目");
            }
            try {
                try (InputStream in = new FileInputStream(sourceMp4);
                     OutputStream out = resolver.openOutputStream(itemUri)) {
                    if (out == null) {
                        throw new Exception("无法写入相册输出流");
                    }
                    byte[] buf = new byte[16384];
                    int len;
                    while ((len = in.read(buf)) != -1) {
                        out.write(buf, 0, len);
                    }
                    out.flush();
                }
                values.clear();
                values.put(MediaStore.Video.Media.IS_PENDING, 0);
                resolver.update(itemUri, values, null, null);
                return itemUri;
            } catch (Exception e) {
                resolver.delete(itemUri, null, null);
                throw e;
            }
        } else {
            File moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES);
            File targetDir = new File(moviesDir, "MiniMaxH3");
            if (!targetDir.exists() && !targetDir.mkdirs()) {
                throw new Exception("无法创建 Movies/MiniMaxH3 目录");
            }
            File outFile = new File(targetDir, safeName);
            try (InputStream in = new FileInputStream(sourceMp4);
                 OutputStream out = new FileOutputStream(outFile)) {
                byte[] buf = new byte[16384];
                int len;
                while ((len = in.read(buf)) != -1) {
                    out.write(buf, 0, len);
                }
                out.flush();
            }
            MediaScannerConnection.scanFile(context, new String[]{outFile.getAbsolutePath()}, new String[]{"video/mp4"}, null);
            return Uri.fromFile(outFile);
        }
    }
}
