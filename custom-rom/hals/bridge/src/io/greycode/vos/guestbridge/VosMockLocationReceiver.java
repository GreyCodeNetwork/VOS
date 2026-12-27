package io.greycode.vos.guestbridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.location.Criteria;
import android.location.Location;
import android.location.LocationManager;
import android.location.LocationProvider;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import java.util.HashSet;
import java.util.Set;

/**
 * Fallback mock-location receiver for guests without an AIDL IGnss HAL (e.g. Android 10 / API 29,
 * where `cmd location providers add-test-provider` does not exist).
 * Driven by ModernEngine via `am broadcast` once `android:mock_location` appop is allowed.
 */
public final class VosMockLocationReceiver extends BroadcastReceiver {
    private static final String TAG = "VosMockLoc";
    public static final String ACTION_SET = "io.greycode.vos.guestbridge.SET_MOCK_LOCATION";
    public static final String ACTION_CLEAR = "io.greycode.vos.guestbridge.CLEAR_MOCK_LOCATION";
    private static final String[] PROVIDERS = {
        LocationManager.GPS_PROVIDER,
        LocationManager.NETWORK_PROVIDER,
    };
    private static final Set<String> ADDED_PROVIDERS = new HashSet<>();

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        LocationManager lm = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        String action = intent.getAction();
        if (ACTION_CLEAR.equals(action)) {
            for (String p : PROVIDERS) {
                ADDED_PROVIDERS.remove(p);
                try {
                    lm.removeTestProvider(p);
                } catch (Throwable ignored) {}
            }
            return;
        }
        if (!ACTION_SET.equals(action)) return;
        if (!intent.hasExtra("lat") || !intent.hasExtra("lng")) return;
        double lat = parseDoubleExtra(intent, "lat");
        double lng = parseDoubleExtra(intent, "lng");
        if (Double.isNaN(lat) || Double.isNaN(lng)) return;
        float acc = intent.getFloatExtra("acc", 5.0f);
        long nowMs = System.currentTimeMillis();
        long nowNs = SystemClock.elapsedRealtimeNanos();
        for (String p : PROVIDERS) {
            try {
                if (!ADDED_PROVIDERS.contains(p)) {
                    ensureProvider(lm, p);
                }
                Location loc = buildLocation(p, lat, lng, acc, nowMs, nowNs);
                try {
                    lm.setTestProviderStatus(p, LocationProvider.AVAILABLE, null, nowMs);
                    lm.setTestProviderLocation(p, loc);
                } catch (IllegalArgumentException e) {
                    // System server may have restarted or removed the test provider; re-register once.
                    ensureProvider(lm, p);
                    lm.setTestProviderStatus(p, LocationProvider.AVAILABLE, null, nowMs);
                    lm.setTestProviderLocation(p, loc);
                }
            } catch (Throwable t) {
                Log.w(TAG, "mock location failed for " + p + ": " + t.getMessage());
            }
        }
    }

    private static Location buildLocation(String p, double lat, double lng, float acc, long nowMs, long nowNs) {
        Location loc = new Location(p);
        loc.setLatitude(lat);
        loc.setLongitude(lng);
        loc.setAccuracy(acc);
        loc.setAltitude(0.0);
        loc.setTime(nowMs);
        loc.setElapsedRealtimeNanos(nowNs);
        return loc;
    }

    private static double parseDoubleExtra(Intent intent, String key) {
        String s = intent.getStringExtra(key);
        if (s != null) {
            try {
                return Double.parseDouble(s);
            } catch (NumberFormatException ignored) {}
        }
        return intent.getDoubleExtra(key, Double.NaN);
    }

    private static void ensureProvider(LocationManager lm, String provider) {
        try {
            lm.removeTestProvider(provider);
        } catch (Throwable ignored) {}
        boolean network = LocationManager.NETWORK_PROVIDER.equals(provider);
        int power = network ? Criteria.POWER_LOW : Criteria.POWER_HIGH;
        int accuracy = network ? Criteria.ACCURACY_COARSE : Criteria.ACCURACY_FINE;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return;
        }
        lm.addTestProvider(
            provider,
            network, // requiresNetwork
            !network, // requiresSatellite
            false, // requiresCell
            false, // hasMonetaryCost
            false, // supportsAltitude
            false, // supportsSpeed
            false, // supportsBearing
            power,
            accuracy
        );
        lm.setTestProviderEnabled(provider, true);
        ADDED_PROVIDERS.add(provider);
    }
}
