package com.bala.gpscamera;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Open app -> camera opens -> take photo -> latitude/longitude, address, date and time
 * are stamped on it -> saved in Gallery (Pictures/GPS Camera) -> share screen opens (WhatsApp).
 * After sharing, the camera opens again. Press Back in the camera to close the app.
 */
public class MainActivity extends Activity {

    private static final int REQ_PERMS = 1, REQ_CAMERA = 2, REQ_SHARE = 3;
    private static final long FRESH_MS = 2 * 60 * 1000L;      // a fix younger than this is "current"
    private static final long WAIT_GOOD_MS = 4000;            // after this, accept any current fix
    private static final long WAIT_MAX_MS = 20000;            // give up waiting after this
    private static final int MAX_SIDE = 2048;                 // output photo size (long side, px)

    private static final String FINE = Manifest.permission.ACCESS_FINE_LOCATION;
    private static final String COARSE = Manifest.permission.ACCESS_COARSE_LOCATION;
    private static final String WRITE = Manifest.permission.WRITE_EXTERNAL_STORAGE;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    private LocationManager lm;
    private volatile Location best;
    private boolean listening, started, restored, askedSettings;
    private String photoPath;
    private TextView status;

    // All four methods implemented on purpose: on Android 10 and below they are not default methods.
    private final LocationListener listener = new LocationListener() {
        @Override public void onLocationChanged(Location l) { offer(l); }
        @Override public void onStatusChanged(String p, int s, Bundle b) { }
        @Override public void onProviderEnabled(String p) { }
        @Override public void onProviderDisabled(String p) { }
    };

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        status = new TextView(this);
        status.setBackgroundColor(Color.BLACK);
        status.setTextColor(Color.WHITE);
        status.setTextSize(20);
        status.setGravity(Gravity.CENTER);
        status.setPadding(48, 48, 48, 48);
        setContentView(status);

        lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (saved != null) {            // the phone closed our app while the camera was open
            photoPath = saved.getString("photo");
            restored = true;
        }
        if (hasPerms()) start(); else askPerms();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("photo", photoPath);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Coming back from Settings (location turned on / permission given)
        if (!started && hasPerms() && locationOn()) start();
    }

    @Override
    protected void onDestroy() {
        stopLocation();
        bg.shutdown();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- permissions

    private boolean granted(String p) {
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasPerms() {
        boolean loc = granted(FINE) || granted(COARSE);
        boolean storage = Build.VERSION.SDK_INT >= 29 || granted(WRITE);
        return loc && storage;
    }

    private void askPerms() {
        status.setText("Allow location so it can be printed on the photo.");
        List<String> p = new ArrayList<>();
        p.add(FINE);
        p.add(COARSE);
        if (Build.VERSION.SDK_INT < 29) p.add(WRITE);
        requestPermissions(p.toArray(new String[0]), REQ_PERMS);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        if (req != REQ_PERMS) return;
        if (hasPerms()) { start(); return; }
        status.setText("Location permission is needed.\n\nTap here to allow.");
        status.setOnClickListener(v -> {
            status.setOnClickListener(null);
            if (shouldShowRequestPermissionRationale(FINE)) {
                askPerms();
            } else {        // "Don't ask again" -> open this app's settings page
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null));
                try { startActivity(i); } catch (Exception ignored) { }
            }
        });
    }

    // ---------------------------------------------------------------- start

    private boolean locationOn() {
        if (Build.VERSION.SDK_INT >= 28) return lm.isLocationEnabled();
        return lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
    }

    private void openLocationSettings() {
        try { startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)); }
        catch (Exception ignored) { }
    }

    private void start() {
        if (!locationOn()) {
            status.setText("Please turn on Location (GPS).\n\nTap here to open settings.");
            status.setOnClickListener(v -> openLocationSettings());
            if (!askedSettings) {
                askedSettings = true;
                Toast.makeText(this, "Turn on Location", Toast.LENGTH_SHORT).show();
                openLocationSettings();
            }
            return;
        }
        status.setOnClickListener(null);
        started = true;
        startLocation();                 // starts finding GPS while he is framing the photo
        if (restored) {
            restored = false;            // the photo result is on its way in onActivityResult
            status.setText("Please wait…");
        } else {
            openCamera();
        }
    }

    // ---------------------------------------------------------------- location

    private void startLocation() {
        if (listening) return;
        for (String p : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
            try {
                if (!lm.isProviderEnabled(p)) continue;
                offer(lm.getLastKnownLocation(p));
                lm.requestLocationUpdates(p, 1000, 0, listener, Looper.getMainLooper());
                listening = true;
            } catch (SecurityException | IllegalArgumentException ignored) { }
        }
    }

    private void stopLocation() {
        try { lm.removeUpdates(listener); } catch (Exception ignored) { }
        listening = false;
    }

    private static long age(Location l) {
        return (SystemClock.elapsedRealtimeNanos() - l.getElapsedRealtimeNanos()) / 1_000_000L;
    }

    private void offer(Location l) {
        if (l == null) return;
        Location b = best;
        if (b == null) { best = l; return; }
        long newer = age(b) - age(l);   // > 0 when l is newer
        if (newer > 10_000
                || (newer >= 0 && l.getAccuracy() <= b.getAccuracy() + 20)
                || (newer > -5_000 && l.getAccuracy() < b.getAccuracy())) {
            best = l;
        }
    }

    // ---------------------------------------------------------------- camera

    private void openCamera() {
        status.setText("Opening camera…");
        status.setOnClickListener(null);
        try {
            File dir = new File(getCacheDir(), "shots");
            if (!dir.exists()) dir.mkdirs();
            File[] old = dir.listFiles();
            if (old != null) for (File f : old) f.delete();

            File f = new File(dir, "shot_" + System.currentTimeMillis() + ".jpg");
            photoPath = f.getAbsolutePath();
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", f);

            Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            i.putExtra(MediaStore.EXTRA_OUTPUT, uri);
            i.setClipData(ClipData.newRawUri("photo", uri));
            i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(i, REQ_CAMERA);
        } catch (ActivityNotFoundException e) {
            status.setText("No camera app found on this phone.");
        } catch (Exception e) {
            status.setText("Could not open camera: " + e.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_CAMERA) {
            File f = photoPath == null ? null : new File(photoPath);
            if (res == RESULT_OK && f != null && f.length() > 0) {
                if (!started) {          // safety: make sure GPS is running
                    started = true;
                    startLocation();
                }
                waitForLocation();
            } else {
                finish();                // Back pressed in camera -> close app
            }
        } else if (req == REQ_SHARE) {
            openCamera();                // ready for the next photo
        }
    }

    // ---------------------------------------------------------------- wait for a good fix

    private void waitForLocation() {
        status.setText("Getting location…");
        status.setOnClickListener(null);
        final long t0 = SystemClock.elapsedRealtime();
        ui.post(new Runnable() {
            @Override public void run() {
                long el = SystemClock.elapsedRealtime() - t0;
                Location l = best;
                boolean fresh = l != null && age(l) < FRESH_MS;
                if (fresh && (l.getAccuracy() <= 30 || el >= WAIT_GOOD_MS)) { process(l); return; }
                if (el >= WAIT_MAX_MS) {
                    if (l != null && age(l) < 10 * 60 * 1000L) { process(l); return; }
                    status.setText("Could not get location.\n\nGo to an open place and tap here to try again.");
                    status.setOnClickListener(v -> waitForLocation());
                    return;
                }
                status.setText("Getting location… " + (el / 1000) + "s");
                ui.postDelayed(this, 500);
            }
        });
    }

    // ---------------------------------------------------------------- stamp + save

    private void process(final Location loc) {
        status.setText("Adding location to photo…");
        final long when = System.currentTimeMillis();
        final String path = photoPath;
        bg.execute(() -> {
            try {
                String address = lookupAddress(loc);
                Bitmap bmp = loadBitmap(path, MAX_SIDE);
                stamp(bmp, loc, address, when);
                Uri out = save(bmp, loc, when);
                bmp.recycle();
                new File(path).delete();
                ui.post(() -> share(out));
            } catch (Throwable e) {
                final String msg = e.getMessage();
                ui.post(() -> {
                    status.setText("Something went wrong: " + msg + "\n\nTap here to take the photo again.");
                    status.setOnClickListener(v -> openCamera());
                });
            }
        });
    }

    @SuppressWarnings("deprecation")
    private String lookupAddress(final Location l) {
        if (!Geocoder.isPresent()) return null;
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try {
            Future<String> f = ex.submit(() -> {
                List<Address> list = new Geocoder(this, new Locale("en", "IN"))
                        .getFromLocation(l.getLatitude(), l.getLongitude(), 1);
                if (list == null || list.isEmpty()) return null;
                return list.get(0).getAddressLine(0);
            });
            return f.get(5, TimeUnit.SECONDS);      // no internet -> skip address, keep lat/long
        } catch (Exception e) {
            return null;
        } finally {
            ex.shutdownNow();
        }
    }

    private static int exifRotation(String path) {
        try {
            int o = new ExifInterface(path).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            if (o == ExifInterface.ORIENTATION_ROTATE_90) return 90;
            if (o == ExifInterface.ORIENTATION_ROTATE_180) return 180;
            if (o == ExifInterface.ORIENTATION_ROTATE_270) return 270;
        } catch (Exception ignored) { }
        return 0;
    }

    private static Bitmap loadBitmap(String path, int maxSide) throws IOException {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, o);
        int side = Math.max(o.outWidth, o.outHeight);
        if (side <= 0) throw new IOException("photo not found");
        int sample = 1;
        while (side / (sample * 2) >= maxSide) sample *= 2;

        o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        Bitmap b = BitmapFactory.decodeFile(path, o);
        if (b == null) throw new IOException("could not read photo");

        float scale = Math.min(1f, maxSide / (float) Math.max(b.getWidth(), b.getHeight()));
        int deg = exifRotation(path);
        if (scale < 1f || deg != 0) {
            Matrix m = new Matrix();
            m.postScale(scale, scale);
            m.postRotate(deg);
            Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
            if (r != b) b.recycle();
            b = r;
        }
        if (!b.isMutable()) {
            Bitmap c = b.copy(Bitmap.Config.ARGB_8888, true);
            b.recycle();
            b = c;
        }
        return b;
    }

    private static List<String> wrap(String text, Paint p, float maxW, int maxLines) {
        List<String> out = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String word : text.trim().split("\\s+")) {
            String t = line.length() == 0 ? word : line + " " + word;
            if (line.length() == 0 || p.measureText(t) <= maxW) {
                line.setLength(0);
                line.append(t);
            } else {
                out.add(line.toString());
                line.setLength(0);
                line.append(word);
            }
        }
        if (line.length() > 0) out.add(line.toString());
        if (out.size() > maxLines) {
            out = new ArrayList<>(out.subList(0, maxLines));
            out.set(maxLines - 1, out.get(maxLines - 1) + "…");
        }
        return out;
    }

    private static void stamp(Bitmap b, Location l, String address, long when) {
        Canvas c = new Canvas(b);
        int w = b.getWidth(), h = b.getHeight();
        float ts = Math.max(22f, Math.min(w, h) * 0.034f);
        float pad = ts * 0.7f, maxW = w - pad * 2;

        Paint bold = new Paint(Paint.ANTI_ALIAS_FLAG);
        bold.setColor(Color.WHITE);
        bold.setTextSize(ts * 1.1f);
        bold.setTypeface(Typeface.DEFAULT_BOLD);

        Paint normal = new Paint(Paint.ANTI_ALIAS_FLAG);
        normal.setColor(Color.WHITE);
        normal.setTextSize(ts);

        List<String> lines = new ArrayList<>();
        List<Paint> paints = new ArrayList<>();

        String latLong = String.format(Locale.US, "Lat %.6f°   Long %.6f°", l.getLatitude(), l.getLongitude());
        for (String s : wrap(latLong, bold, maxW, 2)) { lines.add(s); paints.add(bold); }
        if (address != null && !address.trim().isEmpty()) {
            for (String s : wrap(address, normal, maxW, 3)) { lines.add(s); paints.add(normal); }
        }
        String dt = new SimpleDateFormat("dd/MM/yyyy   hh:mm:ss a", Locale.ENGLISH).format(new Date(when));
        lines.add(dt);
        paints.add(normal);

        float boxH = pad * 2;
        for (Paint p : paints) boxH += p.getTextSize() * 1.3f;

        Paint bgPaint = new Paint();
        bgPaint.setColor(0x99000000);
        c.drawRect(0, h - boxH, w, h, bgPaint);

        float top = h - boxH + pad;
        for (int i = 0; i < lines.size(); i++) {
            Paint p = paints.get(i);
            c.drawText(lines.get(i), pad, top + p.getTextSize(), p);
            top += p.getTextSize() * 1.3f;
        }
    }

    private static String dms(double v) {
        v = Math.abs(v);
        int d = (int) v;
        v = (v - d) * 60;
        int m = (int) v;
        double s = (v - m) * 60;
        return d + "/1," + m + "/1," + Math.round(s * 10000) + "/10000";
    }

    private static void writeExif(File f, Location l, long when) {
        try {
            ExifInterface e = new ExifInterface(f.getAbsolutePath());
            e.setAttribute(ExifInterface.TAG_GPS_LATITUDE, dms(l.getLatitude()));
            e.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, l.getLatitude() >= 0 ? "N" : "S");
            e.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, dms(l.getLongitude()));
            e.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, l.getLongitude() >= 0 ? "E" : "W");
            String dt = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(new Date(when));
            e.setAttribute(ExifInterface.TAG_DATETIME, dt);
            e.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, dt);
            e.saveAttributes();
        } catch (Exception ignored) { }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    @SuppressWarnings("deprecation")
    private Uri save(Bitmap b, Location l, long when) throws IOException {
        String name = "GPS_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(when)) + ".jpg";
        File tmp = new File(getCacheDir(), "out.jpg");
        try (FileOutputStream fo = new FileOutputStream(tmp)) {
            b.compress(Bitmap.CompressFormat.JPEG, 90, fo);
        }
        writeExif(tmp, l, when);   // GPS also inside the file, for portals that read geotags

        ContentResolver cr = getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
        v.put(MediaStore.Images.ImageColumns.DATE_TAKEN, when);
        Uri uri;

        if (Build.VERSION.SDK_INT >= 29) {
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/GPS Camera");
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("could not save photo");
            try (OutputStream os = cr.openOutputStream(uri); InputStream is = new FileInputStream(tmp)) {
                if (os == null) throw new IOException("could not save photo");
                copy(is, os);
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, done, null, null);
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "GPS Camera");
            if (!dir.exists()) dir.mkdirs();
            File dest = new File(dir, name);
            try (InputStream is = new FileInputStream(tmp); OutputStream os = new FileOutputStream(dest)) {
                copy(is, os);
            }
            v.put(MediaStore.MediaColumns.DATA, dest.getAbsolutePath());
            uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", dest);
        }
        tmp.delete();
        return uri;
    }

    // ---------------------------------------------------------------- send

    private void share(Uri uri) {
        status.setText("Saved in Gallery › GPS Camera");
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("image/jpeg");
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.setClipData(ClipData.newRawUri("photo", uri));
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(Intent.createChooser(send, "Send photo"), REQ_SHARE);
        } catch (Exception e) {
            Toast.makeText(this, "Saved in Gallery", Toast.LENGTH_LONG).show();
            openCamera();
        }
    }
}
