package com.wlist.mobile;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * What the assistant is allowed to know about the outside world: the current date, and coarse
 * weather at the phone's own location. One line of context, refreshed quietly in the background.
 */
public final class AssistantContext {
    private static final long WEATHER_FRESH_MS = 45 * 60_000;
    private static final long PLACE_FRESH_MS = 6 * 3600_000;
    private static final int NET_TIMEOUT_MS = 8_000;
    private static final String USER_AGENT = "WListMobile/1.11";

    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean refreshing = new AtomicBoolean(false);
    private static String placeLine = "";
    private static String weatherLine = "";
    private static double latitude = Double.NaN;
    private static double longitude = Double.NaN;
    private static long weatherAt;
    private static long placeAt;
    /** What went wrong on the last refresh; empty once weather has been fetched. */
    private static volatile String lastProblem = "";

    private AssistantContext() { }

    public static String lastProblem() { return weatherReady() ? "" : lastProblem; }

    public static boolean hasLocationPermission(Context context) {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** The date always; the place and weather only while a recent fetch succeeded. */
    public static String line() {
        boolean withWeather = weatherFresh();
        return AssistantContextText.contextLine(
                AssistantContextText.dateLine(System.currentTimeMillis()),
                withWeather ? placeLine : "",
                withWeather ? weatherLine : "");
    }

    /** True once weather for the current place has actually been fetched. */
    public static boolean weatherReady() {
        return weatherFresh() && !weatherLine.isEmpty();
    }

    /** Refreshes place and weather off the main thread. Cheap to call often; TTL guarded. */
    public static void refreshAsync(Context context, boolean force) {
        if (!hasLocationPermission(context)) return;
        if (!force && weatherFresh()) return;
        if (!refreshing.compareAndSet(false, true)) return;
        Context app = context.getApplicationContext();
        IO.execute(() -> {
            try {
                lastProblem = "";
                doRefresh(app);
            } catch (Throwable problem) {
                lastProblem = "获取失败：" + (problem.getMessage() == null
                        ? problem.getClass().getSimpleName() : problem.getMessage());
            } finally {
                refreshing.set(false);
            }
        });
    }

    private static void registerUpdates(LocationManager manager, String provider,
                                        LocationListener listener, CountDownLatch done) {
        try {
            manager.requestLocationUpdates(provider, 0, 0, listener, Looper.getMainLooper());
        } catch (SecurityException denied) {
            done.countDown();
        } catch (Exception error) {
            done.countDown();
        }
    }

    private static boolean weatherFresh() {
        return !weatherLine.isEmpty() && System.currentTimeMillis() - weatherAt < WEATHER_FRESH_MS;
    }

    private static void doRefresh(Context context) throws Exception {
        long now = System.currentTimeMillis();
        if (now - placeAt > PLACE_FRESH_MS || Double.isNaN(latitude)) {
            Location location = currentLocation(context);
            if (location == null) {
                lastProblem = "没有拿到定位（位置服务可能已关闭）";
                return;
            }
            latitude = location.getLatitude();
            longitude = location.getLongitude();
            placeLine = reverseGeocode(latitude, longitude);
            placeAt = System.currentTimeMillis();
            weatherAt = 0; // a new place makes the old weather wrong
        }
        if (!weatherFresh()) fetchWeather();
        if (!weatherFresh()) lastProblem = "天气服务没有返回数据";
    }

    /** The most recent fix, or a fresh one if that is missing or two hours old. */
    @Nullable
    private static Location currentLocation(Context context) {
        LocationManager manager = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        if (manager == null) return null;
        Location best = null;
        for (String provider : new String[]{LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER,
                LocationManager.GPS_PROVIDER, "fused"}) {
            try {
                Location candidate = manager.getLastKnownLocation(provider);
                if (candidate != null && (best == null || candidate.getTime() > best.getTime())) best = candidate;
            } catch (SecurityException | IllegalArgumentException ignored) {
                // Provider missing or disabled on this device.
            }
        }
        if (best != null && System.currentTimeMillis() - best.getTime() < 2 * 3600_000) return best;
        return awaitFix(context, manager, LocationManager.NETWORK_PROVIDER, best);
    }

    /** Blocks the calling worker thread (never the main thread) for one fresh fix. */
    @Nullable
    private static Location awaitFix(Context context, LocationManager manager, String provider, Location fallback) {
        if (!hasLocationPermission(context)) return fallback;
        for (String candidate : new String[]{provider, "fused", LocationManager.GPS_PROVIDER}) {
            try {
                if (!manager.isProviderEnabled(candidate)) continue;
            } catch (SecurityException | IllegalArgumentException ignored) {
                continue;
            }
            final Location[] received = new Location[1];
            CountDownLatch done = new CountDownLatch(1);
            LocationListener listener = new LocationListener() {
                @Override public void onLocationChanged(Location location) {
                    received[0] = location;
                    done.countDown();
                }
                @Override public void onStatusChanged(String value, int status, Bundle extras) { }
                @Override public void onProviderEnabled(String value) { }
                @Override public void onProviderDisabled(String value) { }
            };
            Handler main = new Handler(Looper.getMainLooper());
            main.post(() -> registerUpdates(manager, candidate, listener, done));
            boolean got = false;
            try {
                got = done.await(8, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            main.post(() -> {
                try { manager.removeUpdates(listener); } catch (Exception ignored) { }
            });
            if (got && received[0] != null) return received[0];
        }
        return fallback;
    }

    private static void fetchWeather() throws Exception {
        if (Double.isNaN(latitude)) return;
        String address = "https://api.open-meteo.com/v1/forecast?latitude=" + latitude + "&longitude=" + longitude
                + "&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m"
                + "&daily=temperature_2m_max,temperature_2m_min&timezone=auto&forecast_days=1";
        JSONObject data = getJson(address, null);
        JSONObject current = data.optJSONObject("current");
        if (current == null) return;
        Double dayMin = arrayDouble(data.optJSONObject("daily"), "temperature_2m_min");
        Double dayMax = arrayDouble(data.optJSONObject("daily"), "temperature_2m_max");
        weatherLine = AssistantContextText.weatherLine(current.optDouble("temperature_2m", 0),
                current.has("relative_humidity_2m") ? current.optInt("relative_humidity_2m") : null,
                current.optInt("weather_code", Integer.MIN_VALUE),
                current.has("wind_speed_10m") ? current.optDouble("wind_speed_10m") : null,
                dayMin, dayMax);
        weatherAt = System.currentTimeMillis();
    }

    /** The city for the weather line; coordinates when no service answers. */
    private static String reverseGeocode(double lat, double lon) {
        try {
            JSONObject data = getJson("https://api.bigdatacloud.net/data/reverse-geocode-client?latitude="
                    + lat + "&longitude=" + lon + "&localityLanguage=zh", null);
            String place = AssistantContextText.placeLine(data.optString("principalSubdivision"),
                    data.optString("city"), data.optString("locality"), lat, lon);
            if (!place.isEmpty()) return place;
        } catch (Exception ignored) { }
        try {
            JSONObject data = getJson("https://nominatim.openstreetmap.org/reverse?lat=" + lat + "&lon=" + lon
                    + "&format=json&accept-language=zh", USER_AGENT);
            JSONObject address = data.optJSONObject("address");
            if (address != null) {
                String place = AssistantContextText.placeLine(address.optString("state"),
                        address.optString("city"), address.optString("suburb"), lat, lon);
                if (!place.isEmpty()) return place;
            }
        } catch (Exception ignored) { }
        return AssistantContextText.placeLine(null, null, null, lat, lon);
    }

    @Nullable
    private static Double arrayDouble(JSONObject parent, String name) {
        if (parent == null) return null;
        JSONArray values = parent.optJSONArray(name);
        return values == null || values.length() == 0 ? null : values.optDouble(0);
    }

    private static JSONObject getJson(String address, String userAgent) throws Exception {
        for (int hop = 0; hop < 3; hop++) {
            HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
            try {
                connection.setRequestMethod("GET");
                connection.setConnectTimeout(NET_TIMEOUT_MS);
                connection.setReadTimeout(NET_TIMEOUT_MS);
                connection.setUseCaches(false);
                // Java follows 301/302 on its own but not 307/308; BigDataCloud answers with one.
                connection.setInstanceFollowRedirects(false);
                connection.setRequestProperty("Accept", "application/json");
                connection.setRequestProperty("User-Agent", userAgent == null ? USER_AGENT : userAgent);
                int code = connection.getResponseCode();
                String redirect = connection.getHeaderField("Location");
                if (code >= 300 && code < 400 && redirect != null && !redirect.isEmpty()) {
                    address = new URL(new URL(address), redirect).toString();
                    continue;
                }
                InputStream stream = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
                String text = readAll(stream);
                if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
                return new JSONObject(text);
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("位置服务重定向过多");
    }

    private static String readAll(InputStream stream) throws IOException {
        if (stream == null) return "";
        try (InputStream input = stream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int size;
            while ((size = input.read(buffer)) != -1) out.write(buffer, 0, size);
            return out.toString("UTF-8");
        }
    }
}
