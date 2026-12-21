package dev.lemoyne.comfort;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-Java UID-1000 vehicle telemetry, command, and settings bridge for standalone NEMESIS
 * installations where HMG-API ({@code /system/bin/hmgapid}) is absent.
 *
 * Uses the exact same Mobis / HKMC Binder services and encoding contracts as HMG-API's vehicle
 * hub ({@code BCM}, {@code USM}, {@code VR}, {@code HEV}, {@code SYSTEM}, {@code HSCAN},
 * {@code FACTORY}) while compiling cleanly on both Android API 19 and host JDK 8 unit tests.
 */
public final class StandaloneVehicleBridge {

    public static final String STANDALONE_PKG_DIR = "/data/nemesis/apps/comfort.gen5w";
    private static final String DEFAULT_SETTINGS_PATH = STANDALONE_PKG_DIR + "/state/settings.json";
    private static final String FALLBACK_SETTINGS_PATH = "/data/local/tmp/comfort-standalone-settings.json";
    private static final Set<String> VALID_SEATS = new HashSet<String>(
            Arrays.asList("driver", "passenger", "rear_left", "rear_right"));

    public interface Backend {
        int readEvReady();
        int readGearPark();
        int readChargingStatus();
        int readSeatState(String seat);
        int readSeatOption(String seat);
        void setSeatStep(String seat, int step) throws Exception;
        void setWheelHeat(int on) throws Exception;
        void hideConsentScreen() throws Exception;
    }

    private final Backend backend;
    private final File primarySettingsFile;
    private final File fallbackSettingsFile;
    private final boolean asyncConfirm;
    private final AtomicInteger noticeGen = new AtomicInteger();
    private volatile boolean noticeDone;

    public StandaloneVehicleBridge() {
        this(new ReflectionGen5wBackend(),
                new File(DEFAULT_SETTINGS_PATH),
                new File(FALLBACK_SETTINGS_PATH),
                true);
    }

    public StandaloneVehicleBridge(
            Backend backend,
            File primarySettingsFile,
            File fallbackSettingsFile,
            boolean asyncConfirm) {
        this.backend = backend == null ? new ReflectionGen5wBackend() : backend;
        this.primarySettingsFile = primarySettingsFile;
        this.fallbackSettingsFile = fallbackSettingsFile;
        this.asyncConfirm = asyncConfirm;
    }

    /**
     * Returns true when HMG-API is installed and manages {@code hmgapi-comfort}.
     */
    public static boolean isHmgApiComfortActive() {
        return new File("/system/bin/hmgapid").canExecute()
                && new File("/data/hmgapi/uninstall.sh").isFile()
                && new File("/data/hmgapi/mods/hmgapi-comfort").isDirectory();
    }

    public void onWake() {
        noticeGen.incrementAndGet();
        noticeDone = false;
    }

    /**
     * Collects all 16 {@link ComfortEngine#READ_KEYS} using HMG-API-identical string encodings.
     */
    public Map<String, String> readVehicleMap(OccupantSignalProbe.CabinState cabin) {
        Map<String, String> out = new LinkedHashMap<String, String>();

        int evReady = safeReadEvReady();
        out.put("hv.ready", evReady >= 0 ? String.valueOf(evReady) : "-");

        int gearP = safeReadGearPark();
        out.put("gear.park", gearP == 1 ? "1" : (gearP == 0 ? "0" : "-"));

        int chg = safeReadCharging();
        out.put("charging", (chg >= 0 && chg < 0xff) ? String.valueOf(chg) : "-");

        out.put("outside_temp_f", cabin != null && nonEmpty(cabin.outsideTempF) ? cabin.outsideTempF : "-");
        out.put("outside_temp", cabin != null && nonEmpty(cabin.outsideTempC) ? cabin.outsideTempC : "-");
        out.put("wheel_heat", cabin != null && nonEmpty(cabin.wheelHeat) ? cabin.wheelHeat : "-");

        String[] seats = { "driver", "passenger", "rear_left", "rear_right" };
        for (int i = 0; i < seats.length; i++) {
            String seat = seats[i];
            boolean front = !seat.startsWith("rear");
            int st = safeReadSeatState(seat);
            out.put("seat_state." + seat, st >= 0 ? String.valueOf(st) : "-");
            if (st <= 0 || st == 0x0f) {
                out.put("seat_heat." + seat, "-");
                if (front) {
                    out.put("seat_vent." + seat, "-");
                }
            } else {
                boolean twoStep = safeReadSeatOption(seat) == 1;
                String heatVal;
                if (st >= 6 && st <= 8) {
                    heatVal = String.valueOf(twoStep ? (st == 6 ? 1 : 2) : (st - 5));
                } else {
                    heatVal = "0";
                }
                out.put("seat_heat." + seat, heatVal);
                if (front) {
                    out.put("seat_vent." + seat, (st >= 3 && st <= 5) ? String.valueOf(st - 2) : "0");
                }
            }
        }
        return out;
    }

    public static String encodeVehicleMap(Map<String, String> map) {
        if (map == null || map.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(256);
        for (Map.Entry<String, String> e : map.entrySet()) {
            String k = e.getKey();
            String v = e.getValue() == null ? "-" : e.getValue();
            if (k == null || k.indexOf('=') >= 0 || k.indexOf('\n') >= 0 || v.indexOf('\n') >= 0) {
                continue;
            }
            sb.append(k).append('=').append(v).append('\n');
        }
        return sb.toString();
    }

    public static Map<String, String> decodeVehicleMap(String wire) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if (wire == null || wire.isEmpty()) return out;
        String[] lines = wire.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int eq = line.indexOf('=');
            if (eq > 0) {
                out.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        }
        return out;
    }

    /**
     * Executes a vehicle command ({@code seat_heat}, {@code seat_vent}, {@code wheel_heat},
     * {@code startup_notice}), returning {@code "OK:<msg>"} or {@code "ERR:<reason>"}.
     */
    public synchronized String executeCommand(String cmd, String arg0, String arg1) {
        String c = cmd == null ? "" : cmd.trim();
        String a0 = arg0 == null ? "" : arg0.trim();
        String a1 = arg1 == null ? "" : arg1.trim();

        if ("seat_heat".equals(c) || "seat_vent".equals(c)) {
            boolean heat = "seat_heat".equals(c);
            if (!VALID_SEATS.contains(a0)) {
                return "ERR:refused: " + c + " driver|passenger|rear_left|rear_right off|low|medium|high";
            }
            if (!heat && a0.startsWith("rear")) {
                return "ERR:refused: the rear seats have no ventilation";
            }
            int level = "off".equals(a1) ? 0
                    : ("low".equals(a1) ? 1
                    : ("medium".equals(a1) ? 2
                    : ("high".equals(a1) ? 3 : -1)));
            if (level < 0) {
                return "ERR:refused: off, low, medium or high";
            }
            boolean twoStep = safeReadSeatOption(a0) == 1;
            if (twoStep && level == 2) {
                return "ERR:refused: this seat has two levels (low, high)";
            }
            int step = level == 0 ? 2 : ((heat ? 6 : 3) + level - 1);
            try {
                backend.setSeatStep(a0, step);
                return "OK:ok " + a0 + " seat " + (heat ? "heat " : "ventilation ") + a1;
            } catch (Throwable t) {
                return "ERR:vehicle seat service unavailable: " + t.getMessage();
            }
        }

        if ("wheel_heat".equals(c)) {
            if (!"on".equals(a0) && !"off".equals(a0)) {
                return "ERR:refused: wheel_heat on|off";
            }
            try {
                backend.setWheelHeat("on".equals(a0) ? 1 : 0);
                return "OK:ok wheel heat " + a0;
            } catch (Throwable t) {
                return "ERR:vehicle wheel service unavailable: " + t.getMessage();
            }
        }

        if ("startup_notice".equals(c)) {
            if (!"dismiss".equals(a0)) {
                return "ERR:refused: startup_notice dismiss";
            }
            if (noticeDone) {
                return "ERR:refused: once per start";
            }
            try {
                backend.hideConsentScreen();
                noticeDone = true;
                final int gen = noticeGen.incrementAndGet();
                if (asyncConfirm) {
                    Thread confirm = new Thread("comfort-notice-confirm") {
                        @Override
                        public void run() {
                            long[] gaps = { 150L, 250L, 400L, 700L, 1100L, 1500L };
                            for (int i = 0; i < gaps.length; i++) {
                                try {
                                    Thread.sleep(gaps[i]);
                                } catch (InterruptedException e) {
                                    return;
                                }
                                if (noticeGen.get() != gen) return;
                                try {
                                    backend.hideConsentScreen();
                                } catch (Throwable ignored) {}
                            }
                        }
                    };
                    confirm.setDaemon(true);
                    confirm.start();
                }
                return "OK:ok startup notice dismissed";
            } catch (Throwable t) {
                return "ERR:vehicle factory service unavailable: " + t.getMessage();
            }
        }

        return "ERR:refused: unknown command " + c;
    }

    public synchronized String loadSettingsJson() {
        String s = readFileUtf8(primarySettingsFile);
        if (!s.isEmpty()) return s;
        s = readFileUtf8(fallbackSettingsFile);
        return s.isEmpty() ? "{}" : s;
    }

    public synchronized boolean saveSettingsJson(String json) {
        String payload = (json == null || json.trim().isEmpty()) ? "{}" : json.trim();
        if (writeAtomicUtf8(primarySettingsFile, payload)) {
            writeAtomicUtf8(fallbackSettingsFile, payload);
            return true;
        }
        return writeAtomicUtf8(fallbackSettingsFile, payload);
    }

    public long settingsLastModified() {
        if (primarySettingsFile != null && primarySettingsFile.isFile()) {
            return primarySettingsFile.lastModified();
        }
        if (fallbackSettingsFile != null && fallbackSettingsFile.isFile()) {
            return fallbackSettingsFile.lastModified();
        }
        return 0L;
    }

    private int safeReadEvReady() {
        try { return backend.readEvReady(); } catch (Throwable ignored) { return -1; }
    }

    private int safeReadGearPark() {
        try { return backend.readGearPark(); } catch (Throwable ignored) { return -1; }
    }

    private int safeReadCharging() {
        try { return backend.readChargingStatus(); } catch (Throwable ignored) { return -1; }
    }

    private int safeReadSeatState(String seat) {
        try { return backend.readSeatState(seat); } catch (Throwable ignored) { return -1; }
    }

    private int safeReadSeatOption(String seat) {
        try { return backend.readSeatOption(seat); } catch (Throwable ignored) { return -1; }
    }

    private static boolean nonEmpty(String s) {
        return s != null && !s.isEmpty();
    }

    static String readFileUtf8(File f) {
        if (f == null || !f.isFile()) return "";
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(512);
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), "UTF-8").trim();
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (in != null) {
                try { in.close(); } catch (IOException ignored) {}
            }
        }
    }

    static boolean writeAtomicUtf8(File target, String content) {
        if (target == null) return false;
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            return false;
        }
        File tmp = new File(parent, target.getName() + ".tmp");
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(tmp);
            out.write((content + "\n").getBytes("UTF-8"));
            out.getFD().sync();
            out.close();
            out = null;
            tmp.setReadable(true, false);
            tmp.setWritable(true, true);
            if (!tmp.renameTo(target)) {
                FileOutputStream direct = new FileOutputStream(target);
                try {
                    direct.write((content + "\n").getBytes("UTF-8"));
                    direct.getFD().sync();
                } finally {
                    direct.close();
                }
                tmp.delete();
            }
            return true;
        } catch (Throwable ignored) {
            tmp.delete();
            return false;
        } finally {
            if (out != null) {
                try { out.close(); } catch (IOException ignored) {}
            }
        }
    }

    // ---- Reflection-Backed Gen5W OEM Vehicle Services (UID 1000) ----

    static final class ReflectionGen5wBackend implements Backend {
        private static final String HCAN_JAR = "/system/framework/com.hkmc.ext.hcan.jar";

        private boolean resolved;
        private long lastResolveMs;

        private Object hevProxy;
        private Method mGetHevStatus;
        private int flagEvReady = -1;

        private Object sysProxy;
        private Method mGetGearP;

        private Object hscanProxy;
        private Method mGetCharging;

        private Object bcmProxy;
        private Method mDrvState;
        private Method mAstState;
        private Method mRlState;
        private Method mRrState;
        private Method mDrvOpt;
        private Method mAstOpt;
        private Method mRlOpt;
        private Method mRrOpt;

        private Object usmProxy;
        private Method mSetDrvStep;
        private Method mSetAstStep;
        private Method mSetRlStep;
        private Method mSetRrStep;

        private Object vrProxy;
        private Method mSetWheelHeat;

        private Object factoryProxy;
        private Method mHideConsent;

        private synchronized void ensureBound() {
            long now = System.currentTimeMillis();
            if (resolved && bcmProxy != null && usmProxy != null && sysProxy != null) {
                return;
            }
            if (resolved && now - lastResolveMs < 3000L) {
                return;
            }
            resolved = true;
            lastResolveMs = now;

            try {
                Class<?> smClass = Class.forName("android.os.ServiceManager");
                Method getService = smClass.getMethod("getService", String.class);
                Class<?> ibinderClass = Class.forName("android.os.IBinder");
                Class<?> carSvc = null;
                try {
                    carSvc = Class.forName("com.hkmc.Service");
                } catch (Throwable ignored) {}

                // 1. HEV (EV_RDY)
                if (hevProxy == null) {
                    hevProxy = bindProxy(getService, ibinderClass, carSvc,
                            "HEV_SERVICE", "com.hkmc.micom.hev", "com.hkmc.hev.IHEVService", null);
                    if (hevProxy != null) {
                        Class<?> hevIface = Class.forName("com.hkmc.hev.IHEVService");
                        mGetHevStatus = findMethod(hevIface, "getHEVStatus", int.class);
                        try {
                            Class<?> flagCls = Class.forName("com.hkmc.hev.HEVManager$HEVFlag");
                            Field f = flagCls.getField("EV_RDY");
                            flagEvReady = f.getInt(null);
                        } catch (Throwable ignored) {}
                    }
                }

                // 2. SYSTEM (getGearPStatus)
                if (sysProxy == null) {
                    sysProxy = bindProxy(getService, ibinderClass, carSvc,
                            "SYSTEM_SERVICE", "com.hkmc.micom.system", "com.hkmc.micom.ISystemService", null);
                    if (sysProxy != null) {
                        mGetGearP = findMethod(Class.forName("com.hkmc.micom.ISystemService"), "getGearPStatus");
                    }
                }

                // 3. HSCAN (getChargingStatus)
                if (hscanProxy == null) {
                    try {
                        ClassLoader loader = ReflectionGen5wBackend.class.getClassLoader();
                        File jar = new File(HCAN_JAR);
                        if (jar.isFile()) {
                            Class<?> pcl = Class.forName("dalvik.system.PathClassLoader");
                            loader = (ClassLoader) pcl.getConstructor(String.class, ClassLoader.class)
                                    .newInstance(HCAN_JAR, loader);
                        }
                        Class<?> adapter = Class.forName(
                                "com.hkmc.telematics.hscan.tm_interface.TM_HSCANAdapter", true, loader);
                        hscanProxy = bindProxy(getService, ibinderClass, adapter,
                                "TM_HSCAN_SERVICE", "tm_hscan_service",
                                "com.hkmc.telematics.hscan.tm_interface.ITM_HSCANService", loader);
                        if (hscanProxy != null) {
                            Class<?> hsIface = Class.forName(
                                    "com.hkmc.telematics.hscan.tm_interface.ITM_HSCANService", true, loader);
                            mGetCharging = findMethod(hsIface, "getChargingStatus");
                        }
                    } catch (Throwable ignored) {}
                }

                // 4. BCM (seat heat/vent states & options)
                if (bcmProxy == null) {
                    bcmProxy = bindProxy(getService, ibinderClass, carSvc,
                            "BCM_SERVICE", "com.hkmc.micom.bcm", "com.hkmc.bcm.IBCMService", null);
                    if (bcmProxy != null) {
                        Class<?> bcmIface = Class.forName("com.hkmc.bcm.IBCMService");
                        mDrvState = findMethod(bcmIface, "getDrvSeatHeatState");
                        mAstState = findMethod(bcmIface, "getAstSeatHeatState");
                        mRlState = findMethod(bcmIface, "getRLSeatHeatState");
                        mRrState = findMethod(bcmIface, "getRRSeatHeatState");
                        mDrvOpt = findMethod(bcmIface, "getDrvSeatHeatOption");
                        mAstOpt = findMethod(bcmIface, "getAstSeatHeatOption");
                        mRlOpt = findMethod(bcmIface, "getRLSeatHeatOption");
                        mRrOpt = findMethod(bcmIface, "getRRSeatHeatOption");
                    }
                }

                // 5. USM (seat heat/vent step writers)
                if (usmProxy == null) {
                    usmProxy = bindProxy(getService, ibinderClass, carSvc,
                            "USM_SERVICE", "com.hkmc.micom.usm", "com.hkmc.usm.IUSMService", null);
                    if (usmProxy != null) {
                        Class<?> usmIface = Class.forName("com.hkmc.usm.IUSMService");
                        mSetDrvStep = findMethod(usmIface, "setFrontSeatHeatDrvStep", int.class);
                        mSetAstStep = findMethod(usmIface, "setFrontSeatHeatAstStep", int.class);
                        mSetRlStep = findMethod(usmIface, "setRearSeatHeatLeftStep", int.class);
                        mSetRrStep = findMethod(usmIface, "setRearSeatHeatRightStep", int.class);
                    }
                }

                // 6. VR (steering wheel heat writer)
                if (vrProxy == null) {
                    vrProxy = bindProxy(getService, ibinderClass, carSvc,
                            "VR_SERVICE", "com.hkmc.micom.vr", "com.hkmc.vr.IVRService", null);
                    if (vrProxy != null) {
                        mSetWheelHeat = findMethod(
                                Class.forName("com.hkmc.vr.IVRService"),
                                "set_StrgWhlHeated_Cmd_AVN",
                                int.class);
                    }
                }

                // 7. FACTORY (hideConsentScreen startup notice dismisser)
                if (factoryProxy == null) {
                    factoryProxy = bindProxy(getService, ibinderClass, carSvc,
                            "FACTORY_SERVICE", "com.hkmc.micom.factory",
                            "com.hkmc.factory.IMicomFactoryService", null);
                    if (factoryProxy != null) {
                        mHideConsent = findMethod(
                                Class.forName("com.hkmc.factory.IMicomFactoryService"),
                                "hideConsentScreen");
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        @Override
        public int readEvReady() {
            ensureBound();
            if (hevProxy == null || mGetHevStatus == null || flagEvReady < 0) return -1;
            try {
                Object v = mGetHevStatus.invoke(hevProxy, Integer.valueOf(flagEvReady));
                int raw = v instanceof Number ? ((Number) v).intValue() : -1;
                return (raw == 0xffff || raw < 0) ? -1 : raw;
            } catch (Throwable t) {
                hevProxy = null;
                return -1;
            }
        }

        @Override
        public int readGearPark() {
            ensureBound();
            return invokeNoArgInt(sysProxy, mGetGearP, true);
        }

        @Override
        public int readChargingStatus() {
            ensureBound();
            return invokeNoArgInt(hscanProxy, mGetCharging, false);
        }

        @Override
        public int readSeatState(String seat) {
            ensureBound();
            Method m = "driver".equals(seat) ? mDrvState
                    : ("passenger".equals(seat) ? mAstState
                    : ("rear_left".equals(seat) ? mRlState : mRrState));
            return invokeNoArgInt(bcmProxy, m, false);
        }

        @Override
        public int readSeatOption(String seat) {
            ensureBound();
            Method m = "driver".equals(seat) ? mDrvOpt
                    : ("passenger".equals(seat) ? mAstOpt
                    : ("rear_left".equals(seat) ? mRlOpt : mRrOpt));
            return invokeNoArgInt(bcmProxy, m, false);
        }

        @Override
        public void setSeatStep(String seat, int step) throws Exception {
            ensureBound();
            Method m = "driver".equals(seat) ? mSetDrvStep
                    : ("passenger".equals(seat) ? mSetAstStep
                    : ("rear_left".equals(seat) ? mSetRlStep : mSetRrStep));
            if (usmProxy == null || m == null) {
                throw new IllegalStateException("USM seat service unavailable");
            }
            try {
                m.invoke(usmProxy, Integer.valueOf(step));
            } catch (Exception e) {
                usmProxy = null;
                throw e;
            }
        }

        @Override
        public void setWheelHeat(int on) throws Exception {
            ensureBound();
            if (vrProxy == null || mSetWheelHeat == null) {
                throw new IllegalStateException("VR wheel service unavailable");
            }
            try {
                mSetWheelHeat.invoke(vrProxy, Integer.valueOf(on));
            } catch (Exception e) {
                vrProxy = null;
                throw e;
            }
        }

        @Override
        public void hideConsentScreen() throws Exception {
            ensureBound();
            if (factoryProxy == null || mHideConsent == null) {
                throw new IllegalStateException("Factory consent service unavailable");
            }
            try {
                mHideConsent.invoke(factoryProxy);
            } catch (Exception e) {
                factoryProxy = null;
                throw e;
            }
        }

        private synchronized int invokeNoArgInt(Object proxy, Method m, boolean clearSysOnErr) {
            if (proxy == null || m == null) return -1;
            try {
                Object v = m.invoke(proxy);
                if (v instanceof Number) return ((Number) v).intValue();
                if (v instanceof Boolean) return ((Boolean) v).booleanValue() ? 1 : 0;
            } catch (Throwable ignored) {
                if (clearSysOnErr) sysProxy = null;
            }
            return -1;
        }

        private static Object bindProxy(
                Method getService,
                Class<?> ibinderClass,
                Class<?> nameHolder,
                String fieldName,
                String fallbackSvcName,
                String ifaceName,
                ClassLoader loader) {
            String svcName = fallbackSvcName;
            if (nameHolder != null) {
                try {
                    Object v = nameHolder.getField(fieldName).get(null);
                    if (v instanceof String && !((String) v).isEmpty()) {
                        svcName = ((String) v).trim();
                    }
                } catch (Throwable ignored) {}
            }
            if (svcName == null || svcName.isEmpty()) return null;
            try {
                Object binder = getService.invoke(null, svcName);
                if (binder == null) return null;
                Class<?> stub = loader == null
                        ? Class.forName(ifaceName + "$Stub")
                        : Class.forName(ifaceName + "$Stub", true, loader);
                return stub.getMethod("asInterface", ibinderClass).invoke(null, binder);
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
            try {
                return cls.getMethod(name, params);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }
}
