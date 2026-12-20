package com.darshan.compresser;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.media.ExifInterface;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Locale;

/**
 * Small, memory-safe previews for the file cards. Nothing is written to disk:
 * thumbnails live only in memory, so they never add to the app cache.
 */
public final class Thumbnails {
    private Thumbnails() {}

    public static String kind(String mime, String name) {
        String m = mime == null ? "" : mime.toLowerCase(Locale.US);
        String n = name == null ? "" : name.toLowerCase(Locale.US);
        if (m.startsWith("image/")) return "image";
        if (m.startsWith("video/") || n.endsWith(".mp4") || n.endsWith(".m4v") || n.endsWith(".mov")
                || n.endsWith(".mkv") || n.endsWith(".webm") || n.endsWith(".avi") || n.endsWith(".3gp")) return "video";
        if (m.startsWith("audio/") || n.endsWith(".mp3") || n.endsWith(".m4a") || n.endsWith(".aac")
                || n.endsWith(".wav") || n.endsWith(".ogg") || n.endsWith(".flac") || n.endsWith(".opus")) return "audio";
        if ("application/pdf".equals(m) || n.endsWith(".pdf")) return "pdf";
        return "other";
    }

    /** Short label shown while a preview loads, or permanently for types with no visual preview. */
    public static String badge(String mime, String name) {
        switch (kind(mime, name)) {
            case "image": return "IMG";
            case "video": return "VIDEO";
            case "audio": return "AUDIO";
            case "pdf": return "PDF";
            default:
                int dot = name == null ? -1 : name.lastIndexOf('.');
                if (dot >= 0 && dot < name.length() - 1) {
                    String ext = name.substring(dot + 1).toUpperCase(Locale.US);
                    return ext.length() > 4 ? ext.substring(0, 4) : ext;
                }
                return "FILE";
        }
    }

    /** Returns a square preview or null. Call from a background thread. */
    public static Bitmap load(Context ctx, Uri uri, File file, String mime, String name, int px) {
        try {
            switch (kind(mime, name)) {
                case "image": return image(ctx, uri, file, px);
                case "video": return video(ctx, uri, file, px);
                case "audio": return audio(ctx, uri, file, px);
                case "pdf": return pdf(ctx, uri, file, px);
                default: return null;
            }
        } catch (Throwable t) {
            return null; // includes OutOfMemoryError: the card simply keeps its type badge
        }
    }

    private static InputStream open(Context ctx, Uri uri, File file) throws Exception {
        return file != null ? new FileInputStream(file) : ctx.getContentResolver().openInputStream(uri);
    }

    private static Bitmap image(Context ctx, Uri uri, File file, int px) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = open(ctx, uri, file)) {
            if (in == null) return null;
            BitmapFactory.decodeStream(in, null, bounds);
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

        int sample = 1;
        while (Math.min(bounds.outWidth, bounds.outHeight) / (sample * 2) >= px) sample *= 2;

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        Bitmap bmp;
        try (InputStream in = open(ctx, uri, file)) {
            if (in == null) return null;
            bmp = BitmapFactory.decodeStream(in, null, opts);
        }
        if (bmp == null) return null;

        int rotation = 0;
        try (InputStream in = open(ctx, uri, file)) {
            if (in != null) {
                int o = new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                if (o == ExifInterface.ORIENTATION_ROTATE_90) rotation = 90;
                else if (o == ExifInterface.ORIENTATION_ROTATE_180) rotation = 180;
                else if (o == ExifInterface.ORIENTATION_ROTATE_270) rotation = 270;
            }
        } catch (Exception ignored) {}
        if (rotation != 0) {
            Matrix m = new Matrix();
            m.postRotate(rotation);
            Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            if (rotated != bmp) bmp.recycle();
            bmp = rotated;
        }
        return square(bmp, px, false);
    }

    private static Bitmap video(Context ctx, Uri uri, File file, int px) throws Exception {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            if (file != null) r.setDataSource(file.getAbsolutePath()); else r.setDataSource(ctx, uri);
            Bitmap frame = r.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame == null) frame = r.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame == null) frame = r.getFrameAtTime();
            return frame == null ? null : square(frame, px, false);
        } finally {
            try { r.release(); } catch (Exception ignored) {}
        }
    }

    private static Bitmap audio(Context ctx, Uri uri, File file, int px) throws Exception {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            if (file != null) r.setDataSource(file.getAbsolutePath()); else r.setDataSource(ctx, uri);
            byte[] art = r.getEmbeddedPicture();
            if (art == null) return null;
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(art, 0, art.length, bounds);
            int sample = 1;
            while (Math.min(bounds.outWidth, bounds.outHeight) / (sample * 2) >= px) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeByteArray(art, 0, art.length, opts);
            return bmp == null ? null : square(bmp, px, false);
        } finally {
            try { r.release(); } catch (Exception ignored) {}
        }
    }

    private static Bitmap pdf(Context ctx, Uri uri, File file, int px) throws Exception {
        ParcelFileDescriptor pfd = file != null
                ? ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                : ctx.getContentResolver().openFileDescriptor(uri, "r");
        if (pfd == null) return null;
        try (PdfRenderer renderer = new PdfRenderer(pfd)) {
            if (renderer.getPageCount() < 1) return null;
            try (PdfRenderer.Page page = renderer.openPage(0)) {
                int w = px;
                int h = Math.max(1, Math.round(page.getHeight() * (w / (float) page.getWidth())));
                Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                bmp.eraseColor(Color.WHITE);
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                return square(bmp, px, true);
            }
        } catch (SecurityException passwordProtected) {
            return null;
        } finally {
            try { pfd.close(); } catch (Exception ignored) {}
        }
    }

    /** Centre-crop (or top-crop for documents) to a square of px × px and recycle the source. */
    private static Bitmap square(Bitmap src, int px, boolean topAligned) {
        int w = src.getWidth(), h = src.getHeight();
        int side = Math.min(w, h);
        int x = (w - side) / 2;
        int y = topAligned ? 0 : (h - side) / 2;
        Bitmap cropped = Bitmap.createBitmap(src, x, y, side, side);
        Bitmap out = side == px ? cropped : Bitmap.createScaledBitmap(cropped, px, px, true);
        if (cropped != out && cropped != src) cropped.recycle();
        if (out != src) src.recycle();
        return out;
    }
}
