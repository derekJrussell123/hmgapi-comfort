package dev.lemoyne.comfort;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.BufferedWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;

/** Loopback client for the privileged DATC test daemon. */
final class DatcClimateClient {
    private static final int PORT = 38654;
    private DatcClimateClient() {}

    static String execute(String operation) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 2500);
            socket.setSoTimeout(3500);
            BufferedWriter out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), "UTF-8"));
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), "UTF-8"));
            out.write(operation);
            out.newLine();
            out.flush();
            String result = in.readLine();
            return result == null ? "DATC: no response" : result;
        } catch (Throwable t) {
            return "DATC unavailable: " + t.toString();
        } finally {
            try { socket.close(); } catch (Throwable ignored) {}
        }
    }
}
