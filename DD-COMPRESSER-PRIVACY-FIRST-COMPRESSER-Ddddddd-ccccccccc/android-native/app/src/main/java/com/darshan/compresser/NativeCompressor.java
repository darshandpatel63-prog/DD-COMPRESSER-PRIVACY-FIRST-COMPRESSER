package com.darshan.compresser;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

public final class NativeCompressor {
    private NativeCompressor() {}

    public interface Progress { void update(int pct, String message); }

    public static MainActivity.NativeResult compress(
            Context context, Uri uri, String name, String mime, long originalBytes, long targetBytes, String outputFormat, Progress progress) throws Exception {

        String m = mime == null ? "" : mime.toLowerCase();
        if (m.startsWith("image/")) {
            ImageCompression.Result r = ImageCompression.compress(context, uri, name, originalBytes, targetBytes, outputFormat);
            if (r.original) return keepOriginal(context, uri, name, mime, originalBytes, r.message);
            progress.update(98, "Finishing image…");
            String outMime = r.ext.equals("jpg") ? "image/jpeg" : r.ext.equals("png") ? "image/png" : "image/webp";
            String detail = r.ext.equals("png")
                    ? "Lossless PNG • " + Math.round(r.scale * 100) + "% dimensions"
                    : "Quality " + r.quality + "% • " + Math.round(r.scale * 100) + "% dimensions";
            return new MainActivity.NativeResult(r.file, FileUtils.baseName(name) + "-compressed." + r.ext, outMime, detail, false);
        }

        if (m.startsWith("video/") || looksVideo(name)) {
            return compressMedia(context, uri, name, true, originalBytes, targetBytes, progress);
        }

        if (m.startsWith("audio/") || looksAudio(name)) {
            return compressMedia(context, uri, name, false, originalBytes, targetBytes, progress);
        }

        if ("application/pdf".equals(m) || name.toLowerCase().endsWith(".pdf")) {
            progress.update(5, "Opening PDF…");
            PdfCompression.ImageResult r = PdfCompression.compress(context, uri, originalBytes, targetBytes);
            if (r.file == null) return keepOriginal(context, uri, name, "application/pdf", originalBytes, r.detail);
            progress.update(98, "Finishing PDF…");
            return new MainActivity.NativeResult(r.file, FileUtils.baseName(name) + "-compressed.pdf", "application/pdf", r.detail, false);
        }

        progress.update(25, "Compressing losslessly…");
        File gz = FileUtils.gzip(context, uri, name);
        if (originalBytes > 0 && gz.length() >= originalBytes) {
            gz.delete();
            return keepOriginal(context, uri, name, mime, originalBytes, "Gzip was not smaller; original kept unchanged.");
        }
        progress.update(98, "Finishing…");
        return new MainActivity.NativeResult(gz, name + ".gz", "application/gzip", "Lossless gzip", false);
    }

    private static MainActivity.NativeResult compressMedia(Context context, Uri uri, String name, boolean video,
                                                            long originalBytes, long targetBytes, Progress progress) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<MainActivity.NativeResult> result = new AtomicReference<>();
        final AtomicReference<Exception> error = new AtomicReference<>();
        Handler main = new Handler(Looper.getMainLooper());

        main.post(() -> MediaCompression.compress(context, uri, name, video, originalBytes, targetBytes, new MediaCompression.Callback() {
            @Override public void progress(int pct, String label) { progress.update(pct, label); }

            @Override public void done(File output, long original, long outSize, String ext, String detail) {
                try {
                    if (output == null) {
                        result.set(keepOriginal(context, uri, name, mimeFor(video), original, detail));
                    } else {
                        result.set(new MainActivity.NativeResult(output, FileUtils.baseName(name) + "-compressed." + ext, mimeFor(video), detail, false));
                    }
                } catch (Exception e) { error.set(e); }
                latch.countDown();
            }

            @Override public void failed(Exception e) { error.set(e); latch.countDown(); }
        }));

        latch.await();
        if (error.get() != null) throw error.get();
        if (result.get() == null) throw new Exception("Native media compressor returned no result.");
        return result.get();
    }

    /**
     * The original is already the best result: point at it instead of copying it into the cache
     * (a 1 GB video would otherwise cost another 1 GB of cache for nothing).
     */
    private static MainActivity.NativeResult keepOriginal(Context context, Uri uri, String name, String mime,
                                                          long originalBytes, String detail) {
        long size = originalBytes > 0 ? originalBytes : FileUtils.size(context, uri);
        return new MainActivity.NativeResult(null, uri, Math.max(0, size), name, mime, detail, true);
    }

    private static String mimeFor(boolean video) { return video ? "video/mp4" : "audio/mp4"; }
    private static boolean looksVideo(String n) { String s=n.toLowerCase(); return s.endsWith(".mp4")||s.endsWith(".m4v")||s.endsWith(".mov")||s.endsWith(".mkv")||s.endsWith(".webm")||s.endsWith(".avi")||s.endsWith(".3gp"); }
    private static boolean looksAudio(String n) { String s=n.toLowerCase(); return s.endsWith(".mp3")||s.endsWith(".m4a")||s.endsWith(".aac")||s.endsWith(".wav")||s.endsWith(".ogg")||s.endsWith(".flac")||s.endsWith(".opus"); }
    private static String ext(String n) { int i=n.lastIndexOf('.'); return i>0 ? n.substring(i) : ".bin"; }
}
