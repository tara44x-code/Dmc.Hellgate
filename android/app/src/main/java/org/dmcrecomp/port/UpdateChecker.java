package org.dmcrecomp.port;

import android.content.Context;
import android.content.pm.PackageInfo;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Reads version.json from the "latest" GitHub release (written by the build workflow) and
 * compares it with the installed versionCode. Network work only; call it off the UI thread.
 */
public final class UpdateChecker {

    public static final String RELEASE_BASE =
            "https://github.com/tara44x-code/Dmc.Hellgate/releases/download/latest/";
    public static final String APK_URL = RELEASE_BASE + "Dmc.Hellgate.apk";
    private static final String VERSION_URL = RELEASE_BASE + "version.json";

    public static final class Result {
        public final boolean ok;          /* false: network error, private repo, ... */
        public final boolean newer;
        public final String latestName;
        public final String apkUrl;

        Result(boolean ok, boolean newer, String latestName, String apkUrl) {
            this.ok = ok;
            this.newer = newer;
            this.latestName = latestName;
            this.apkUrl = apkUrl;
        }
    }

    private UpdateChecker() { }

    public static long installedCode(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.getLongVersionCode();
        } catch (Exception e) {
            return 0L;
        }
    }

    public static String installedName(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    public static Result check(Context ctx) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(VERSION_URL).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("Accept", "application/json");
            if (c.getResponseCode() != 200) return new Result(false, false, null, APK_URL);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] b = new byte[4096];
                int n;
                while ((n = in.read(b)) > 0 && bos.size() < 65536) bos.write(b, 0, n);
            }
            JSONObject j = new JSONObject(bos.toString("UTF-8"));
            long code = j.getLong("versionCode");
            String name = j.optString("versionName", String.valueOf(code));
            String url = j.optString("apk", APK_URL);
            return new Result(true, code > installedCode(ctx), name, url);
        } catch (Exception e) {
            return new Result(false, false, null, APK_URL);
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
