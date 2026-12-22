package io.github.endou999.waze.extension.duplex;

import android.content.Context;
import android.location.Location;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Detects any active Waze route passing through configured banned toll tunnels (default: Duplex
 * A86 Sud & Nord) and silently injects a bypass waypoint computed via BRouter while keeping
 * avoidTolls = false so all other toll highways (A10, A11, A13, A14, A6...) remain enabled.
 */
public final class DuplexAvoidance {
    private static final String TAG = "WazeAvoidDuplex";
    private static final String PROTO_GEOMETRY = "com.waze.jni.protos.navigate.PolylineGeometry";
    private static final String PROTO_NAV_ROUTE = "com.waze.jni.protos.navigate.NavigationRoute";
    private static final String PROTO_TOLL_INFO = "com.waze.jni.protos.navigate.TollPriceInformation";
    private static final String PROTO_WAYPOINT_POS = "com.waze.jni.protos.navigate.WaypointPosition";

    private static final double METERS_PER_DEG_LAT = 111320.0;
    private static final double LOCAL_SLICE_METERS = 4000.0;
    private static final long INJECT_COOLDOWN_MS = 30_000L;
    private static final int MAX_INJECTS_PER_DEST = 2;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "waze-avoid-duplex");
        t.setDaemon(true);
        return t;
    });

    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean(false);
    private static final AtomicInteger ROUTE_GENERATION = new AtomicInteger(0);

    private static volatile Context appContext;
    private static volatile List<Zone> zones = parseZones(DuplexConfig.zonesConfig());

    private static volatile Object driveToManager;
    private static volatile Method navMethod;
    private static volatile Method destMethod;

    private static volatile Method mGeoParse;
    private static volatile Method mGeoGetList;
    private static volatile Method mPosGetLat;
    private static volatile Method mPosGetLon;

    private static volatile Method mRouteParse;
    private static volatile Method mRouteGetVia;

    private static volatile Method mTollParse;
    private static volatile Method mTollRoadName;

    private static volatile Method mWpParse;
    private static volatile Method mWpHasPos;

    private static volatile boolean hasActiveStop = false;
    private static volatile String lastTollName = "";
    private static volatile String lastRouteVia = "";

    private static final Object STATE_LOCK = new Object();
    private static long lastInjectMs = 0L;
    private static String lastDestKey = "";
    private static int destInjectCount = 0;

    private DuplexAvoidance() {
    }

    private static final class Zone {
        final String name;
        final double lat;
        final double lon;
        final double detectRadiusM;
        final double nogoRadiusM;

        Zone(String name, double lat, double lon, double detectRadiusM, double nogoRadiusM) {
            this.name = name;
            this.lat = lat;
            this.lon = lon;
            this.detectRadiusM = detectRadiusM;
            this.nogoRadiusM = nogoRadiusM;
        }
    }

    private static final class Hit {
        final String label;
        final int startIdx;
        final int endIdx;

        Hit(String label, int startIdx, int endIdx) {
            this.label = label;
            this.startIdx = startIdx;
            this.endIdx = endIdx;
        }
    }

    private static final class RouteSummary {
        final String via;
        final long seconds;
        final double toll;
        final boolean hasToll;
        final boolean isDuplex;

        RouteSummary(String via, long seconds, double toll, boolean hasToll, boolean isDuplex) {
            this.via = via;
            this.seconds = seconds;
            this.toll = toll;
            this.hasToll = hasToll;
            this.isDuplex = isDuplex;
        }
    }

    /** Hook: WazeMobileApplication.onCreate(Context) */
    public static void init(Context ctx) {
        try {
            if (ctx != null) {
                appContext = ctx.getApplicationContext();
            }
            zones = parseZones(DuplexConfig.zonesConfig());
            Log.i(TAG, "Initialized v1.2.0 with " + zones.size() + " banned zone(s), enabled=" + DuplexConfig.enabled());
        } catch (Throwable t) {
            Log.w(TAG, "init failed", t);
        }
    }

    /** Hook: DriveToNativeManager.<init> (called right before return-void). */
    public static void registerDriveManager(Object mgr) {
        try {
            if (mgr == null) return;
            driveToManager = mgr;
            Method foundNav = null;
            Method foundDest = null;
            for (Method m : mgr.getClass().getMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if ("p".equals(m.getName()) && pt.length == 15
                        && pt[0] == int.class && pt[1] == int.class
                        && pt[12] == boolean.class && pt[13] == boolean.class && pt[14] == boolean.class) {
                    foundNav = m;
                } else if ("a".equals(m.getName()) && pt.length == 0
                        && m.getReturnType().getName().endsWith("AddressItem")) {
                    foundDest = m;
                }
            }
            navMethod = foundNav;
            destMethod = foundDest;
            Log.i(TAG, "DriveToNativeManager registered (nav=" + (foundNav != null) + ", dest=" + (foundDest != null) + ")");
        } catch (Throwable t) {
            Log.w(TAG, "registerDriveManager failed", t);
        }
    }

    /** Hook: routing.ax.p() — adds a visual indicator on TripOverview cards passing via Duplex. */
    public static String decorateRouteDescription(String desc) {
        try {
            if (!DuplexConfig.enabled() || desc == null) return desc;
            if (desc.toLowerCase(Locale.ROOT).contains("duplex") && !desc.contains("Contournement")) {
                return desc + " · ⚡ Contournement auto au départ";
            }
            return desc;
        } catch (Throwable t) {
            return desc;
        }
    }

    /**
     * Hook: RoutingResponse.<init> right before return-void (runs AFTER Forsigh's comparator at index 0).
     * If route #1 uses the Duplex A86, promotes the best qualifying non-Duplex alternative (preferring
     * toll-preserving routes like A13; N12, never promoting slow free detours or pricier tolls like A14).
     */
    @SuppressWarnings("unchecked")
    public static void onRoutingResponseBuilt(Object ef) {
        try {
            if (!DuplexConfig.enabled() || ef == null) return;
            Field listField = findRoutesListField(ef.getClass());
            if (listField == null) return;
            listField.setAccessible(true);
            Object rawList = listField.get(ef);
            if (!(rawList instanceof List)) return;
            List<?> routes = (List<?>) rawList;
            int count = routes.size();
            if (count < 2) return;

            List<Zone> currentZones = zones;
            List<RouteSummary> summaries = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                summaries.add(summarizeRoute(routes.get(i), currentZones));
            }

            RouteSummary first = summaries.get(0);
            if (!first.isDuplex) return;

            int bestIdx = -1;
            RouteSummary best = null;
            for (int i = 1; i < count; i++) {
                RouteSummary cand = summaries.get(i);
                if (cand.isDuplex) continue;

                if (first.seconds > 0 && cand.seconds > 0) {
                    if (cand.hasToll) {
                        if (cand.seconds > first.seconds + 600L) continue;
                        if (cand.toll > 0.0 && first.toll > 0.0 && cand.toll > first.toll + 1.0) continue;
                    } else if (first.hasToll) {
                        if (cand.seconds > first.seconds + 180L) continue;
                    }
                }

                if (best == null || isBetterCandidate(cand, best)) {
                    best = cand;
                    bestIdx = i;
                }
            }

            if (bestIdx == -1) {
                Log.i(TAG, "No qualifying non-Duplex alternative to promote; keeping order for start bypass");
                return;
            }

            List<Object> reordered = new ArrayList<>(count);
            reordered.add(routes.get(bestIdx));
            for (int i = 0; i < count; i++) {
                if (i != bestIdx && !summaries.get(i).isDuplex) {
                    reordered.add(routes.get(i));
                }
            }
            for (int i = 0; i < count; i++) {
                if (i != bestIdx && summaries.get(i).isDuplex) {
                    reordered.add(routes.get(i));
                }
            }

            listField.set(ef, reordered);
            Log.i(TAG, String.format(Locale.ROOT,
                    "Promoted non-Duplex route '%s' (%ds, toll=%.2f) to #1",
                    best.via, best.seconds, best.toll));
        } catch (Throwable t) {
            Log.w(TAG, "onRoutingResponseBuilt failed", t);
        }
    }

    private static boolean isBetterCandidate(RouteSummary cand, RouteSummary best) {
        if (cand.hasToll != best.hasToll) {
            if (cand.hasToll) {
                return !(best.seconds > 0 && cand.seconds > 0 && best.seconds + 180L < cand.seconds);
            } else {
                return cand.seconds > 0 && best.seconds > 0 && cand.seconds + 180L < best.seconds;
            }
        }
        if (cand.seconds > 0 && best.seconds > 0) {
            return cand.seconds < best.seconds;
        }
        return false;
    }

    private static Field findRoutesListField(Class<?> cls) {
        try {
            Field b = cls.getDeclaredField("b");
            if (List.class.isAssignableFrom(b.getType())) return b;
        } catch (NoSuchFieldException ignored) {
        }
        for (Field f : cls.getDeclaredFields()) {
            if (List.class.isAssignableFrom(f.getType())) return f;
        }
        return null;
    }

    private static RouteSummary summarizeRoute(Object rx, List<Zone> currentZones) {
        String via = "";
        long seconds = 0L;
        double toll = -1.0;
        boolean hasToll = false;
        boolean isDuplex = false;

        try {
            Object rxVia = invokeNoArg(rx, "p");
            if (rxVia != null) via = String.valueOf(rxVia).trim();

            Object ss = invokeNoArg(rx, "B");
            if (ss != null) {
                if (via.isEmpty()) {
                    Object desc = invokeNoArg(ss, "getAltDescription");
                    if (desc != null) via = String.valueOf(desc).trim();
                } else {
                    Object desc = invokeNoArg(ss, "getAltDescription");
                    if (desc != null && String.valueOf(desc).toLowerCase(Locale.ROOT).contains("duplex")) {
                        isDuplex = true;
                    }
                }

                long ssSec = asLong(invokeNoArg(ss, "getTotalSeconds"), 0L);
                if (ssSec > 0L) seconds = ssSec;

                if (Boolean.TRUE.equals(invokeNoArg(ss, "hasTollPriceInfo"))) {
                    Object info = invokeNoArg(ss, "getTollPriceInfo");
                    if (info != null && Boolean.TRUE.equals(invokeNoArg(info, "hasTollPrice"))) {
                        Object p = invokeNoArg(info, "getTollPrice");
                        if (p instanceof Number) toll = ((Number) p).doubleValue();
                    }
                }
                if (toll < 0.0 && Boolean.TRUE.equals(invokeNoArg(ss, "hasTollPrice"))) {
                    Object p = invokeNoArg(ss, "getTollPrice");
                    if (p instanceof Number) toll = ((Number) p).doubleValue();
                }
                if (toll > 0.0) hasToll = true;

                Object attrs = invokeNoArg(ss, "getRouteAttrList");
                if (attrs instanceof List) {
                    for (Object attr : (List<?>) attrs) {
                        if (attr != null && String.valueOf(attr).toUpperCase(Locale.ROOT).contains("TOLL")) {
                            hasToll = true;
                            break;
                        }
                    }
                }

                if (!isDuplex && currentZones != null && !currentZones.isEmpty()) {
                    Object pts = invokeNoArg(ss, "getRoutePointList");
                    if (pts instanceof List && ((List<?>) pts).size() >= 2) {
                        isDuplex = routePointsHitZones((List<?>) pts, currentZones);
                    }
                }
            }

            if (seconds <= 0L) {
                seconds = durationSeconds(asLong(invokeNoArg(rx, "b"), 0L));
            }
            if (!isDuplex && via.toLowerCase(Locale.ROOT).contains("duplex")) {
                isDuplex = true;
            }
            if (!isDuplex && currentZones != null && !currentZones.isEmpty()) {
                Object rxPts = invokeNoArg(rx, "u");
                if (rxPts instanceof List && ((List<?>) rxPts).size() >= 2) {
                    isDuplex = routePointsHitZones((List<?>) rxPts, currentZones);
                }
            }
        } catch (Throwable ignored) {
        }
        return new RouteSummary(via, seconds, toll, hasToll, isDuplex);
    }

    private static boolean routePointsHitZones(List<?> pts, List<Zone> currentZones) {
        int n = pts.size();
        Object sample = pts.get(0);
        if (sample == null) return false;
        Method gLat = findFirstMethod(sample.getClass(), "getLatitude", "getY", "getLat");
        Method gLon = findFirstMethod(sample.getClass(), "getLongitude", "getX", "getLon");
        if (gLat == null || gLon == null) return false;
        try {
            double[] lat = new double[n];
            double[] lon = new double[n];
            for (int i = 0; i < n; i++) {
                Object p = pts.get(i);
                if (p == null) return false;
                double la = ((Number) gLat.invoke(p)).doubleValue();
                double lo = ((Number) gLon.invoke(p)).doubleValue();
                if (Math.abs(la) > 90.0 || Math.abs(lo) > 180.0) {
                    la /= 1e6;
                    lo /= 1e6;
                }
                if (!validCoords(la, lo)) return false;
                lat[i] = la;
                lon[i] = lo;
            }
            return detectHit(lat, lon, currentZones) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Method findFirstMethod(Class<?> cls, String... names) {
        for (String name : names) {
            try {
                return cls.getMethod(name);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static Object invokeNoArg(Object target, String name) {
        if (target == null) return null;
        try {
            return target.getClass().getMethod(name).invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long asLong(Object val, long fallback) {
        return val instanceof Number ? ((Number) val).longValue() : fallback;
    }

    private static long durationSeconds(long raw) {
        if (raw <= 0L) return 0L;
        long v = raw >> 1;
        return (raw & 1L) == 0L ? v / 1_000_000_000L : v / 1_000L;
    }

    /** Hook: ActiveNavigationRouteNativeManagerBase.onRoutingDestinationClearJNI / onRoutingIdClearedJNI */
    public static void onRouteCleared() {
        try {
            ROUTE_GENERATION.incrementAndGet();
            hasActiveStop = false;
            lastTollName = "";
            lastRouteVia = "";
            synchronized (STATE_LOCK) {
                lastDestKey = "";
                destInjectCount = 0;
            }
        } catch (Throwable t) {
            Log.w(TAG, "onRouteCleared failed", t);
        }
    }

    /** Hook: NavigationSessionEtaNativeManagerBase.onWaypointPositionChangedJNI([B) */
    public static void onWaypointPosition(byte[] bytes) {
        try {
            if (bytes == null || bytes.length == 0) {
                hasActiveStop = false;
                return;
            }
            Method parse = mWpParse;
            Method hasPos = mWpHasPos;
            if (parse == null || hasPos == null) {
                Class<?> cls = Class.forName(PROTO_WAYPOINT_POS);
                parse = cls.getMethod("parseFrom", byte[].class);
                hasPos = cls.getMethod("hasPosition");
                mWpParse = parse;
                mWpHasPos = hasPos;
            }
            Object wpMsg = parse.invoke(null, (Object) bytes);
            boolean active = wpMsg != null && Boolean.TRUE.equals(hasPos.invoke(wpMsg));
            hasActiveStop = active;
        } catch (Throwable t) {
            Log.w(TAG, "onWaypointPosition failed", t);
        }
    }

    /** Hook: ActiveNavigationRouteNativeManagerBase.onNavigationRouteChangedJNI([B) */
    public static void onNavigationRoute(byte[] bytes) {
        try {
            if (bytes == null || bytes.length == 0) return;
            Method parse = mRouteParse;
            Method getVia = mRouteGetVia;
            if (parse == null || getVia == null) {
                Class<?> cls = Class.forName(PROTO_NAV_ROUTE);
                parse = cls.getMethod("parseFrom", byte[].class);
                getVia = cls.getMethod("getVia");
                mRouteParse = parse;
                mRouteGetVia = getVia;
            }
            Object routeMsg = parse.invoke(null, (Object) bytes);
            if (routeMsg != null) {
                Object via = getVia.invoke(routeMsg);
                lastRouteVia = via == null ? "" : String.valueOf(via).trim();
            }
        } catch (Throwable t) {
            Log.w(TAG, "onNavigationRoute failed", t);
        }
    }

    /** Hook: ActiveNavigationRouteNativeManagerBase.onTollInfoUpdateJNI(String, [B) */
    public static void onTollInfo(byte[] bytes) {
        try {
            if (bytes == null || bytes.length == 0) return;
            Method parse = mTollParse;
            Method road = mTollRoadName;
            if (parse == null || road == null) {
                Class<?> cls = Class.forName(PROTO_TOLL_INFO);
                parse = cls.getMethod("parseFrom", byte[].class);
                road = cls.getMethod("getTollRoadName");
                mTollParse = parse;
                mTollRoadName = road;
            }
            Object info = parse.invoke(null, (Object) bytes);
            if (info != null) {
                Object name = road.invoke(info);
                lastTollName = name == null ? "" : String.valueOf(name).trim();
            }
        } catch (Throwable t) {
            Log.w(TAG, "onTollInfo failed", t);
        }
    }

    /** Hook: ActiveNavigationRouteNativeManagerBase.onRouteGeometryUpdatedJNI([B) */
    public static void onRouteGeometry(byte[] bytes) {
        try {
            if (!DuplexConfig.enabled() || bytes == null || bytes.length == 0) return;
            List<Zone> currentZones = zones;
            if (currentZones == null || currentZones.isEmpty()) return;

            Method parse = mGeoParse;
            Method getList = mGeoGetList;
            if (parse == null || getList == null) {
                Class<?> cls = Class.forName(PROTO_GEOMETRY);
                parse = cls.getMethod("parseFrom", byte[].class);
                getList = cls.getMethod("getPositionList");
                mGeoParse = parse;
                mGeoGetList = getList;
            }
            Object message = parse.invoke(null, (Object) bytes);
            List<?> positions = (List<?>) getList.invoke(message);
            int n = positions == null ? 0 : positions.size();
            if (n < 2) return;

            Method getLat = mPosGetLat;
            Method getLon = mPosGetLon;
            if (getLat == null || getLon == null) {
                Class<?> posCls = positions.get(0).getClass();
                getLat = posCls.getMethod("getLatitude");
                getLon = posCls.getMethod("getLongitude");
                mPosGetLat = getLat;
                mPosGetLon = getLon;
            }

            double[] lat = new double[n];
            double[] lon = new double[n];
            for (int i = 0; i < n; i++) {
                Object p = positions.get(i);
                double la = ((Number) getLat.invoke(p)).doubleValue() / 1e6;
                double lo = ((Number) getLon.invoke(p)).doubleValue() / 1e6;
                if (!validCoords(la, lo)) return;
                lat[i] = la;
                lon[i] = lo;
            }

            Hit hit = detectHit(lat, lon, currentZones);
            if (hit == null) {
                String meta = (lastTollName + " " + lastRouteVia).toLowerCase(Locale.ROOT);
                if (meta.contains("duplex")) {
                    hit = new Hit("Duplex A86", 0, n - 1);
                } else {
                    return;
                }
            }

            if (hasActiveStop) {
                Log.i(TAG, "Hit " + hit.label + " skipped: stop already active");
                return;
            }

            long now = System.currentTimeMillis();
            String destKey = currentDestinationKey();
            synchronized (STATE_LOCK) {
                if (now - lastInjectMs < INJECT_COOLDOWN_MS) {
                    Log.i(TAG, "Hit " + hit.label + " skipped: cooldown");
                    return;
                }
                if (!destKey.isEmpty() && destKey.equals(lastDestKey) && destInjectCount >= MAX_INJECTS_PER_DEST) {
                    Log.i(TAG, "Hit " + hit.label + " skipped: max retries reached for " + destKey);
                    return;
                }
            }

            if (!IN_FLIGHT.compareAndSet(false, true)) return;
            final int genSnapshot = ROUTE_GENERATION.get();
            final double[] slice = computeSlice(lat, lon, hit.startIdx, hit.endIdx);
            final String zoneLabel = hit.label;
            final List<Zone> zonesSnapshot = currentZones;
            final String destKeySnapshot = destKey;

            WORKER.execute(() -> {
                boolean handedToMain = false;
                try {
                    handedToMain = handleBypassWorker(genSnapshot, slice[0], slice[1], slice[2], slice[3],
                            zoneLabel, zonesSnapshot, destKeySnapshot);
                } catch (Throwable t) {
                    Log.w(TAG, "bypass worker failed", t);
                } finally {
                    if (!handedToMain) {
                        IN_FLIGHT.set(false);
                    }
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "onRouteGeometry failed", t);
        }
    }

    private static boolean handleBypassWorker(int genSnapshot, double entryLat, double entryLon,
                                              double exitLat, double exitLon, String zoneLabel,
                                              List<Zone> zonesSnapshot, String destKey) {
        double[] wp = fetchBRouterBypassWaypoint(entryLat, entryLon, exitLat, exitLon, zonesSnapshot);
        String source = "BRouter";
        if (wp == null || isTooCloseToAnyZone(wp[0], wp[1], zonesSnapshot, 600.0)) {
            double midLon = (entryLon + exitLon) * 0.5;
            if (midLon < 2.185) {
                wp = new double[]{48.8218, 2.1268}; // D186 Rue de Versailles, Le Chesnay-Rocquencourt (Ouest / A13)
                source = "D186";
            } else {
                wp = new double[]{48.8239, 2.2165}; // D910 / N118 Avenue Leon Journault, Sevres (Est)
                source = "N118";
            }
            Log.i(TAG, "Using offline fallback bypass waypoint (" + source + ") for " + zoneLabel);
        }

        final double targetLat = wp[0];
        final double targetLon = wp[1];
        final String wpSource = source;

        boolean posted = MAIN_HANDLER.post(() -> {
            try {
                injectOnMainThread(genSnapshot, targetLat, targetLon, zoneLabel, wpSource, destKey);
            } finally {
                IN_FLIGHT.set(false);
            }
        });
        return posted;
    }

    private static void injectOnMainThread(int genSnapshot, double targetLat, double targetLon,
                                           String zoneLabel, String source, String destKey) {
        if (ROUTE_GENERATION.get() != genSnapshot) {
            Log.i(TAG, "Route changed during bypass lookup, aborting injection");
            return;
        }
        if (hasActiveStop) {
            Log.i(TAG, "Active stop appeared during bypass lookup, aborting injection");
            return;
        }

        Object mgr = driveToManager;
        Method m = navMethod;
        if (mgr == null || m == null) {
            Log.w(TAG, "DriveToNativeManager not ready, cannot inject waypoint");
            if (DuplexConfig.showToast()) {
                showToastNow("AvoidDuplex: DriveManager non prêt");
            }
            return;
        }

        int lonE6 = (int) Math.round(targetLon * 1e6);
        int latE6 = (int) Math.round(targetLat * 1e6);
        String title = "Contournement " + zoneLabel;
        try {
            // z=true (skip confirmation popup), z2=true (asWaypoint: keeps destination & avoidTolls=false), z3=false (no recents)
            m.invoke(mgr, lonE6, latE6, title, "", "", "", "", "", "", "", "", "", true, true, false);
            synchronized (STATE_LOCK) {
                lastInjectMs = System.currentTimeMillis();
                if (!destKey.isEmpty() && destKey.equals(lastDestKey)) {
                    destInjectCount++;
                } else {
                    lastDestKey = destKey;
                    destInjectCount = 1;
                }
            }
            Log.i(TAG, String.format(Locale.ROOT, "Injected silent waypoint '%s' (%s: %.5f, %.5f) toll='%s' via='%s'",
                    title, source, targetLat, targetLon, lastTollName, lastRouteVia));
            if (DuplexConfig.showToast()) {
                showToastNow("Contournement " + zoneLabel + " activé (" + source + ")");
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to invoke DriveToNativeManager.p", t);
        }
    }

    private static double[] fetchBRouterBypassWaypoint(double entryLat, double entryLon,
                                                       double exitLat, double exitLon,
                                                       List<Zone> zonesSnapshot) {
        HttpURLConnection conn = null;
        try {
            StringBuilder nogos = new StringBuilder();
            for (int i = 0; i < zonesSnapshot.size(); i++) {
                Zone z = zonesSnapshot.get(i);
                if (i > 0) nogos.append('|');
                nogos.append(String.format(Locale.ROOT, "%.6f,%.6f,%.0f", z.lon, z.lat, z.nogoRadiusM));
            }
            String lonlats = String.format(Locale.ROOT, "%.6f,%.6f|%.6f,%.6f",
                    entryLon, entryLat, exitLon, exitLat);
            String urlStr = "https://brouter.de/brouter?lonlats="
                    + URLEncoder.encode(lonlats, "UTF-8")
                    + "&profile=car-fast&alternativeidx=0&format=geojson&nogos="
                    + URLEncoder.encode(nogos.toString(), "UTF-8");

            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(3500);
            conn.setRequestProperty("User-Agent", "WazeAvoidDuplex/1.1");
            int code = conn.getResponseCode();
            if (code != 200) {
                Log.w(TAG, "BRouter HTTP " + code);
                return null;
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line);
                }
            }
            JSONObject root = new JSONObject(sb.toString());
            JSONArray features = root.optJSONArray("features");
            if (features == null || features.length() == 0) return null;
            JSONObject geom = features.getJSONObject(0).getJSONObject("geometry");
            JSONArray coords = geom.getJSONArray("coordinates");
            int m = coords.length();
            if (m < 3) return null;

            double[] rLat = new double[m];
            double[] rLon = new double[m];
            double[] cum = new double[m];
            float[] distBuf = new float[1];
            for (int i = 0; i < m; i++) {
                JSONArray c = coords.getJSONArray(i);
                rLon[i] = c.getDouble(0);
                rLat[i] = c.getDouble(1);
                if (i > 0) {
                    Location.distanceBetween(rLat[i - 1], rLon[i - 1], rLat[i], rLon[i], distBuf);
                    cum[i] = cum[i - 1] + distBuf[0];
                }
            }
            double total = cum[m - 1];
            if (total < 100.0) return null;

            double bestLat = Double.NaN;
            double bestLon = Double.NaN;
            double bestClearance = -1.0;
            for (int i = 0; i < m; i++) {
                double frac = cum[i] / total;
                if (frac < 0.35 || frac > 0.65) continue;
                double clearance = minDistanceToZones(rLat[i], rLon[i], zonesSnapshot);
                if (clearance > bestClearance) {
                    bestClearance = clearance;
                    bestLat = rLat[i];
                    bestLon = rLon[i];
                }
            }
            if (!validCoords(bestLat, bestLon)) {
                int mid = m / 2;
                return new double[]{rLat[mid], rLon[mid]};
            }
            return new double[]{bestLat, bestLon};
        } catch (Throwable t) {
            Log.w(TAG, "BRouter request failed: " + t.getMessage());
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static Hit detectHit(double[] lat, double[] lon, List<Zone> currentZones) {
        int startIdx = -1;
        int endIdx = -1;
        Zone firstZone = null;
        for (int i = 0; i < lat.length - 1; i++) {
            for (Zone z : currentZones) {
                double d = pointToSegmentMeters(z.lat, z.lon, lat[i], lon[i], lat[i + 1], lon[i + 1]);
                if (d <= z.detectRadiusM) {
                    if (startIdx == -1) {
                        startIdx = i;
                        firstZone = z;
                    }
                    endIdx = i + 1;
                    break;
                }
            }
        }
        return firstZone == null ? null : new Hit(firstZone.name, startIdx, endIdx);
    }

    private static double[] computeSlice(double[] lat, double[] lon, int startIdx, int endIdx) {
        float[] buf = new float[1];
        int entry = startIdx;
        double back = 0.0;
        while (entry > 0 && back < LOCAL_SLICE_METERS) {
            Location.distanceBetween(lat[entry - 1], lon[entry - 1], lat[entry], lon[entry], buf);
            back += buf[0];
            entry--;
        }
        int exit = endIdx;
        double fwd = 0.0;
        while (exit < lat.length - 1 && fwd < LOCAL_SLICE_METERS) {
            Location.distanceBetween(lat[exit], lon[exit], lat[exit + 1], lon[exit + 1], buf);
            fwd += buf[0];
            exit++;
        }
        Location.distanceBetween(lat[entry], lon[entry], lat[exit], lon[exit], buf);
        if (buf[0] < 1000.0) {
            entry = 0;
            exit = lat.length - 1;
        }
        return new double[]{lat[entry], lon[entry], lat[exit], lon[exit]};
    }

    private static double pointToSegmentMeters(double pLat, double pLon,
                                               double aLat, double aLon,
                                               double bLat, double bLon) {
        double cosLat = Math.cos(Math.toRadians(pLat));
        double metersPerLon = METERS_PER_DEG_LAT * cosLat;
        double ax = (aLon - pLon) * metersPerLon;
        double ay = (aLat - pLat) * METERS_PER_DEG_LAT;
        double bx = (bLon - pLon) * metersPerLon;
        double by = (bLat - pLat) * METERS_PER_DEG_LAT;
        double abx = bx - ax;
        double aby = by - ay;
        double lenSq = abx * abx + aby * aby;
        if (lenSq < 1e-6) {
            return Math.hypot(ax, ay);
        }
        double t = -(ax * abx + ay * aby) / lenSq;
        if (t < 0.0) t = 0.0;
        else if (t > 1.0) t = 1.0;
        double cx = ax + t * abx;
        double cy = ay + t * aby;
        return Math.hypot(cx, cy);
    }

    private static double minDistanceToZones(double lat, double lon, List<Zone> list) {
        float[] buf = new float[1];
        double min = Double.MAX_VALUE;
        for (Zone z : list) {
            Location.distanceBetween(lat, lon, z.lat, z.lon, buf);
            if (buf[0] < min) min = buf[0];
        }
        return min;
    }

    private static boolean isTooCloseToAnyZone(double lat, double lon, List<Zone> list, double minMeters) {
        return minDistanceToZones(lat, lon, list) < minMeters;
    }

    private static String currentDestinationKey() {
        Object mgr = driveToManager;
        Method dm = destMethod;
        if (mgr == null || dm == null) return "";
        try {
            Object item = dm.invoke(mgr);
            if (item == null) return "";
            Method getLat = item.getClass().getMethod("getLatitudeInt");
            Method getLon = item.getClass().getMethod("getLongitudeInt");
            double lat = ((Number) getLat.invoke(item)).doubleValue() / 1e6;
            double lon = ((Number) getLon.invoke(item)).doubleValue() / 1e6;
            if (!validCoords(lat, lon)) return "";
            return String.format(Locale.ROOT, "%.3f,%.3f", lat, lon);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void showToastNow(String msg) {
        Context ctx = appContext;
        if (ctx == null) return;
        try {
            Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show();
        } catch (Throwable ignored) {
        }
    }

    private static boolean validCoords(double lat, double lon) {
        return !Double.isNaN(lat) && !Double.isNaN(lon)
                && !Double.isInfinite(lat) && !Double.isInfinite(lon)
                && Math.abs(lat) <= 90.0 && Math.abs(lon) <= 180.0
                && (lat != 0.0 || lon != 0.0);
    }

    private static List<Zone> parseZones(String spec) {
        List<Zone> result = new ArrayList<>();
        if (spec == null || spec.trim().isEmpty()) return result;
        for (String entry : spec.split(";")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) continue;
            int colon = trimmed.indexOf(':');
            if (colon <= 0) continue;
            String name = trimmed.substring(0, colon).trim();
            String[] nums = trimmed.substring(colon + 1).split(",");
            if (nums.length < 4) continue;
            try {
                double lat = Double.parseDouble(nums[0].trim());
                double lon = Double.parseDouble(nums[1].trim());
                double detectR = Double.parseDouble(nums[2].trim());
                double nogoR = Double.parseDouble(nums[3].trim());
                if (validCoords(lat, lon) && detectR > 0 && nogoR > 0) {
                    result.add(new Zone(name, lat, lon, detectR, nogoR));
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return result;
    }
}
