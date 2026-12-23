package dev.lemoyne.comfort;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Privileged DATC test bridge. It is deliberately manual-only: READ observes the climate
 * state, while STEP_UP / STEP_DOWN issue exactly one DATC setpoint step and wait for feedback.
 */
public final class DatcClimateDaemon {
    private static final String TAG = "HmgComfort";
    private static final String SERVICE = "com.hkmc.micom.datc";
    private static final String IFACE = "com.hkmc.datc.IDATCService";
    private static final String LISTENER_IFACE = "com.hkmc.datc.IDATCListener";
    private static final int REGISTER = 1;
    private static final int SET_FRONT_CLIMATE = 65;
    private static final int ON_TEMPERATURE = 1;
    private static final int ON_DATC_STATUS = 3;
    private static final int DRIVER_TEMP_FLAG = 50;
    private static final int STEP_UP = 1;
    private static final int STEP_DOWN = 2;
    private static final int PORT = 38654;
    private static final Object LOCK = new Object();

    private static IBinder datc;
    private static float driverC = Float.NaN;
    private static float passengerC = Float.NaN;
    private static boolean climateOn;
    private static boolean sync;
    private static boolean driverOnly;
    private static long updateSeq;
    private static long lastUpdateMs;

    private static final Binder token = new Binder();
    private static final Binder listener = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws android.os.RemoteException {
            if (code == INTERFACE_TRANSACTION) return super.onTransact(code, data, reply, flags);
            data.enforceInterface(LISTENER_IFACE);
            if (code == ON_DATC_STATUS) {
                if (data.readInt() != 0) readStatus(data);
            } else if (code == ON_TEMPERATURE) {
                // DATC order: driver C, state, driver F, state, passenger C, state, passenger F, state.
                float dr = data.readFloat();
                data.readInt();
                data.readFloat();
                data.readInt();
                float ps = data.readFloat();
                synchronized (LOCK) {
                    if (validTemp(dr)) driverC = dr;
                    if (validTemp(ps)) passengerC = ps;
                    updateSeq++;
                    lastUpdateMs = SystemClock.elapsedRealtime();
                    LOCK.notifyAll();
                }
            }
            if ((flags & FLAG_ONEWAY) == 0 && reply != null) reply.writeNoException();
            return true;
        }
    };

    private DatcClimateDaemon() {}

    public static void main(String[] args) {
        log("DATC manual test bridge starting");
        ServerSocket server = null;
        while (server == null) {
            try {
                server = new ServerSocket();
                server.setReuseAddress(true);
                server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 4);
                log("DATC test socket listening on 127.0.0.1:" + PORT);
            } catch (Throwable t) {
                log("DATC socket bind failed: " + t);
                if (server != null) try { server.close(); } catch (Throwable ignored) {}
                server = null;
                sleep(3000);
            }
        }
        while (true) {
            Socket client = null;
            try {
                client = server.accept();
                client.setSoTimeout(4500);
                BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), "UTF-8"));
                BufferedWriter out = new BufferedWriter(new OutputStreamWriter(client.getOutputStream(), "UTF-8"));
                String request = in.readLine();
                String response = handle(request == null ? "" : request.trim());
                out.write(response);
                out.newLine();
                out.flush();
            } catch (Throwable t) {
                log("DATC request failed: " + t);
            } finally {
                if (client != null) try { client.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static String handle(String request) {
        try {
            ensureBound();
            if ("READ".equals(request)) {
                refreshFromDumpIfNeeded();
                return snapshotText("READ");
            }
            if ("STEP_UP".equals(request)) return step(STEP_UP);
            if ("STEP_DOWN".equals(request)) return step(STEP_DOWN);
            return "ERROR:unknown operation";
        } catch (Throwable t) {
            log("DATC " + request + " refused: " + t);
            return "ERROR:" + clean(t.toString());
        }
    }

    private static void ensureBound() throws Exception {
        synchronized (LOCK) {
            if (datc != null && datc.isBinderAlive()) return;
        }
        Class<?> sm = Class.forName("android.os.ServiceManager");
        Method getService = sm.getMethod("getService", String.class);
        IBinder binder = (IBinder) getService.invoke(null, SERVICE);
        if (binder == null || !binder.isBinderAlive() || !IFACE.equals(binder.getInterfaceDescriptor())) {
            throw new IOException("DATC service unavailable");
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IFACE);
            data.writeStrongBinder(listener);
            data.writeStrongBinder(token);
            if (!binder.transact(REGISTER, data, reply, 0)) throw new IOException("DATC listener registration refused");
            reply.readException();
        } finally {
            data.recycle();
            reply.recycle();
        }
        synchronized (LOCK) { datc = binder; }
        log("DATC listener registered");
    }

    private static void readStatus(Parcel data) {
        try {
            Class<?> type = Class.forName("com.hkmc.datc.DatcStatus");
            Object status = ((Parcelable.Creator<?>) type.getField("CREATOR").get(null)).createFromParcel(data);
            int op = number(type, status, "getOperationStatus");
            int sy = number(type, status, "getSyncDisp");
            int only = number(type, status, "getDriverOnly");
            float dr = decimal(type, status, "getDrTempC");
            float ps = decimal(type, status, "getPsTempC");
            synchronized (LOCK) {
                climateOn = op == 1;
                sync = sy == 1;
                driverOnly = only == 1;
                if (validTemp(dr)) driverC = dr;
                if (validTemp(ps)) passengerC = ps;
                updateSeq++;
                lastUpdateMs = SystemClock.elapsedRealtime();
                LOCK.notifyAll();
            }
        } catch (Throwable t) {
            log("DATC status parcel could not be decoded: " + t);
        }
    }

    private static int number(Class<?> type, Object value, String name) throws Exception {
        return ((Number) type.getMethod(name).invoke(value)).intValue();
    }

    private static float decimal(Class<?> type, Object value, String name) throws Exception {
        return ((Number) type.getMethod(name).invoke(value)).floatValue();
    }

    private static String step(int direction) throws Exception {
        refreshFromDumpIfNeeded();
        final float before;
        final long beforeSeq;
        synchronized (LOCK) {
            if (!validTemp(driverC)) throw new IOException("No valid driver setpoint feedback yet; use Read and retry");
            if (!climateOn) throw new IOException("HVAC reports off; no setpoint command sent");
            before = driverC;
            beforeSeq = updateSeq;
        }

        IBinder binder;
        synchronized (LOCK) { binder = datc; }
        if (binder == null || !binder.isBinderAlive()) throw new IOException("DATC binder disconnected");
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IFACE);
            data.writeInt(DRIVER_TEMP_FLAG);
            data.writeInt(direction);
            if (!binder.transact(SET_FRONT_CLIMATE, data, reply, 0)) throw new IOException("DATC setpoint request refused");
            reply.readException();
        } finally {
            data.recycle();
            reply.recycle();
        }

        long deadline = SystemClock.elapsedRealtime() + 1600L;
        synchronized (LOCK) {
            while ((updateSeq <= beforeSeq || !validTemp(driverC) || Math.abs(driverC - before) < 0.05f)
                    && SystemClock.elapsedRealtime() < deadline) {
                LOCK.wait(Math.max(1L, deadline - SystemClock.elapsedRealtime()));
            }
            if (updateSeq <= beforeSeq || !validTemp(driverC) || Math.abs(driverC - before) < 0.05f) {
                return "NO_CHANGE:sent one step; no changed temperature feedback received. Before "
                        + format(before) + "°C; current " + (validTemp(driverC) ? format(driverC) + "°C" : "unknown");
            }
            return "OK:driver setpoint " + format(before) + "°C → " + format(driverC) + "°C"
                    + " (one step confirmed; " + (sync ? "Sync on" : (driverOnly ? "Driver Only on" : "Sync off")) + ")";
        }
    }

    private static void refreshFromDumpIfNeeded() {
        synchronized (LOCK) {
            if (validTemp(driverC) && SystemClock.elapsedRealtime() - lastUpdateMs < 5000L) return;
        }
        try {
            Process p = new ProcessBuilder("dumpsys", SERVICE).redirectErrorStream(true).start();
            StringBuilder text = new StringBuilder();
            BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
            String line;
            while ((line = reader.readLine()) != null && text.length() < 65536) text.append(line).append('\n');
            int code = p.waitFor();
            if (code != 0) return;
            Integer op = integer(text.toString(), "mOpStatus");
            Integer sy = integer(text.toString(), "mSyncDisp");
            Integer only = integer(text.toString(), "mDriverOnly");
            Float dr = decimal(text.toString(), "mDrTempC");
            Float ps = decimal(text.toString(), "mPsTempC");
            if (op != null && sy != null && only != null && dr != null && ps != null) {
                synchronized (LOCK) {
                    climateOn = op == 1;
                    sync = sy == 1;
                    driverOnly = only == 1;
                    driverC = dr;
                    passengerC = ps;
                    lastUpdateMs = SystemClock.elapsedRealtime();
                    updateSeq++;
                    LOCK.notifyAll();
                }
            }
        } catch (Throwable t) {
            log("DATC dumpsys read failed: " + t);
        }
    }

    private static Integer integer(String text, String field) {
        Matcher m = Pattern.compile("(?m)^\\s*" + field + ":\\s*(-?\\d+)\\s*$").matcher(text);
        return m.find() ? Integer.valueOf(m.group(1)) : null;
    }

    private static Float decimal(String text, String field) {
        Matcher m = Pattern.compile("(?m)^\\s*" + field + ":\\s*(-?\\d+(?:\\.\\d+)?)\\s*$").matcher(text);
        return m.find() ? Float.valueOf(m.group(1)) : null;
    }

    private static String snapshotText(String prefix) {
        synchronized (LOCK) {
            if (!validTemp(driverC)) return "ERROR:DATC connected but no valid driver temperature feedback";
            return prefix + ":driver=" + format(driverC) + "C;passenger="
                    + (validTemp(passengerC) ? format(passengerC) + "C" : "unknown")
                    + ";hvac=" + (climateOn ? "on" : "off")
                    + ";sync=" + (sync ? "on" : "off")
                    + ";driverOnly=" + (driverOnly ? "on" : "off");
        }
    }

    private static boolean validTemp(float value) {
        return !Float.isNaN(value) && !Float.isInfinite(value) && value >= 10f && value <= 35f;
    }

    private static String format(float value) {
        return String.format(java.util.Locale.US, "%.1f", Float.valueOf(value));
    }

    private static String clean(String text) {
        return text == null ? "unknown error" : text.replace('\n', ' ').replace('\r', ' ');
    }

    private static void log(String message) {
        android.util.Log.i(TAG, "[hmgapi-comfort] " + message);
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }
}
