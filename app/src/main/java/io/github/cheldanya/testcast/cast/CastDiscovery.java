package io.github.cheldanya.testcast.cast;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;

import java.lang.reflect.Method;
import java.net.NetworkInterface;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** DNS-SD advertisement for the Cast V2 TLS endpoint. */
public final class CastDiscovery {
    private static final String TAG = "TestCast/Discovery";
    private static final String SERVICE_TYPE = "_googlecast._tcp.";
    /*
     * These are DNS-SD subtype labels, not TXT keys and not Cast app IDs in
     * the TXT record. The original receiver advertises them as PTR subtypes.
     */
    private static final String[] CAST_SUBTYPES = {
            "%9E5E7C8F47989526C9BCD95D24084F6F0B27C5ED",
            "0F5096E8",
            "674A0243",
            "233637DE"
    };

    private final NsdManager manager;
    private String serviceName;
    private final String deviceId;
    private final CastSubtypeAdvertiser subtypeAdvertiser;
    private NsdManager.RegistrationListener registration;
    private volatile boolean registered;
    private volatile String lastError = "";

    public CastDiscovery(Context context, String serviceName, String deviceId) {
        manager = (NsdManager) context.getApplicationContext()
                .getSystemService(Context.NSD_SERVICE);
        this.serviceName = cleanName(serviceName);
        this.deviceId = normalizeId(deviceId);
        this.subtypeAdvertiser = new CastSubtypeAdvertiser(this.serviceName, this.deviceId);
    }

    public synchronized void start() {
        if (registration != null) return;
        if (manager == null) {
            lastError = "Android NSD manager unavailable";
            Log.e(TAG, lastError);
            return;
        }
        subtypeAdvertiser.start();

        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(serviceName);
        info.setServiceType(SERVICE_TYPE);
        info.setPort(CastServer.PORT);

        // Match the complete Cast TXT identity instead of the previous
        // shortened UUID and generic capability value.
        add(info, "id", deviceId);
        add(info, "cd", deviceId);
        add(info, "ve", "05");
        add(info, "ca", "4101");
        add(info, "st", "0");
        add(info, "fn", serviceName);
        add(info, "md", "TestCast");
        add(info, "rmodel", "TestCast");
        add(info, "nf", "1");
        add(info, "rm", "");
        add(info, "rs", "");
        add(info, "ic", "/setup/icon.png");
        String hardwareAddress = hardwareAddress();
        if (!hardwareAddress.isEmpty()) add(info, "bs", hardwareAddress);

        registerSubtypes(info);

        registration = new NsdManager.RegistrationListener() {
            @Override public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                lastError = "NSD registration error " + errorCode;
                Log.e(TAG, lastError);
                registered = false;
                registration = null;
                subtypeAdvertiser.stop();
            }
            @Override public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                Log.e(TAG, "mDNS unregistration failed: " + errorCode);
            }
            @Override public void onServiceRegistered(NsdServiceInfo serviceInfo) {
                registered = true;
                serviceName = cleanName(serviceInfo.getServiceName());
                subtypeAdvertiser.setServiceName(serviceName);
                lastError = "";
                Log.i(TAG, "Cast DNS-SD active: " + serviceInfo.getServiceName()
                        + " " + SERVICE_TYPE + " TCP/" + serviceInfo.getPort()
                        + " subtypes=" + readSubtypes(serviceInfo)
                        + " TXT=" + serviceInfo.getAttributes());
            }
            @Override public void onServiceUnregistered(NsdServiceInfo serviceInfo) {
                registered = false;
                Log.i(TAG, "Cast discovery stopped");
            }
        };
        try {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration);
        } catch (RuntimeException error) {
            registration = null;
            subtypeAdvertiser.stop();
            Log.e(TAG, "Could not register Cast DNS-SD service", error);
        }
    }

    public synchronized void stop() {
        subtypeAdvertiser.stop();
        NsdManager.RegistrationListener current = registration;
        registration = null;
        if (manager == null || current == null) {
            registered = false;
            return;
        }
        try {
            manager.unregisterService(current);
        } catch (RuntimeException error) {
            Log.w(TAG, "Could not unregister Cast DNS-SD service", error);
        }
        registered = false;
    }

    public synchronized boolean isRegistered() {
        return registered;
    }

    public String getLastError() {
        return lastError;
    }

    private static void registerSubtypes(NsdServiceInfo info) {
        Set<String> subtypes = new LinkedHashSet<>();
        for (String subtype : CAST_SUBTYPES) subtypes.add("_" + subtype);
        try {
            // setSubtypes is API 35 / T-extension 12. Reflection keeps the
            // APK installable on Android 14 builds without that extension.
            Method method = NsdServiceInfo.class.getMethod("setSubtypes", Set.class);
            method.invoke(info, subtypes);
            Log.i(TAG, "Cast DNS-SD subtypes configured: " + subtypes);
        } catch (NoSuchMethodException unavailable) {
            Log.w(TAG, "This Android NSD implementation has no subtype registration API; "
                    + "the custom mDNS responder will publish subtype PTR records");
        } catch (Exception error) {
            Log.w(TAG, "Could not configure Cast DNS-SD subtypes", error);
        }
    }

    private static String readSubtypes(NsdServiceInfo info) {
        try {
            Method method = NsdServiceInfo.class.getMethod("getSubtypes");
            return String.valueOf(method.invoke(info));
        } catch (Exception ignored) {
            return "unavailable";
        }
    }

    private String normalizeId(String value) {
        String id = value == null ? "" : value.replace("-", "").toUpperCase(Locale.US);
        return id.isEmpty() ? "00000000000000000000000000000000" : id;
    }

    private static String hardwareAddress() {
        try {
            NetworkInterface wlan = NetworkInterface.getByName("wlan0");
            if (wlan == null) return "";
            byte[] address = wlan.getHardwareAddress();
            if (address == null || address.length == 0) return "";
            StringBuilder result = new StringBuilder(address.length * 2);
            for (byte value : address) result.append(String.format(Locale.US, "%02X", value & 0xff));
            return result.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static void add(NsdServiceInfo info, String key, String value) {
        try {
            info.setAttribute(key, value);
        } catch (IllegalArgumentException error) {
            Log.w(TAG, "Skipping invalid DNS-SD TXT attribute: " + key, error);
        }
    }

    private static String cleanName(String name) {
        String result = name == null ? "TestCast" : name.trim();
        result = result.replaceAll("[^A-Za-z0-9 _.-]", "");
        if (result.isEmpty()) result = "TestCast";
        return result.length() > 50 ? result.substring(0, 50) : result;
    }
}
