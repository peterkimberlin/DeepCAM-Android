package com.sfsa3857.viewer;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.method.ScrollingMovementMethod;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DeepCAM TM / WiFi Look UDP MJPEG viewer.
 *
 * Protocol (discovered via packet capture):
 *   Camera IP : 192.168.10.123
 *   Video     : UDP 8030  (camera → phone, JPEG frames)
 *   Control   : UDP 50000 (phone → camera, start/heartbeat)
 */
public class MainActivity extends Activity {
    private static final int REQ_PERM = 10;

    // Camera defaults
    private static final String DEFAULT_CAM_IP = "192.168.10.123";
    private static final int VIDEO_PORT = 8030;
    private static final int CONTROL_PORT = 50000;

    private final ExecutorService io = Executors.newFixedThreadPool(4);

    private ImageView imageView;
    private TextView logView;
    private TextView fpsView;
    private EditText ipEdit;

    private volatile boolean running = false;
    private volatile Network wifiNetwork = null;
    private volatile DatagramSocket videoSocket = null;
    private volatile DatagramSocket controlSocket = null;

    // Stats
    private final AtomicInteger frameCount = new AtomicInteger(0);
    private volatile long firstFrameTime = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        requestNeededPermissions();
        bindToWifiNetwork();
    }

    // ── UI ───────────────────────────────────────────────────────────────

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 24, 24, 24);
        root.setBackgroundColor(0xFF1A1A1A);

        // Title
        TextView title = new TextView(this);
        title.setText("DeepCAM TM Viewer");
        title.setTextSize(18);
        title.setTextColor(0xFFFFFFFF);
        title.setGravity(Gravity.CENTER_HORIZONTAL);
        root.addView(title, lp(-1, -2));

        // FPS counter
        fpsView = new TextView(this);
        fpsView.setText("Frames: 0 | FPS: --");
        fpsView.setTextSize(13);
        fpsView.setTextColor(0xFF00FF88);
        fpsView.setGravity(Gravity.CENTER_HORIZONTAL);
        root.addView(fpsView, lp(-1, -2));

        // Wi-Fi settings
        Button wifiBtn = styledBtn("📶 Open Wi-Fi Settings");
        wifiBtn.setOnClickListener(v -> openWifiSettings());
        root.addView(wifiBtn, lp(-1, -2));

        // IP field
        ipEdit = new EditText(this);
        ipEdit.setHint("Camera IP");
        ipEdit.setSingleLine(true);
        ipEdit.setText(DEFAULT_CAM_IP);
        ipEdit.setTextColor(0xFFFFFFFF);
        ipEdit.setHintTextColor(0xFF888888);
        ipEdit.setBackgroundColor(0xFF333333);
        ipEdit.setPadding(16, 12, 16, 12);
        root.addView(ipEdit, lp(-1, -2));

        // Main buttons
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);

        Button startBtn = styledBtn("▶ Start\nStream");
        startBtn.setOnClickListener(v -> startUdpStream());
        row1.addView(startBtn, new LinearLayout.LayoutParams(0, -2, 1));

        Button stopBtn = styledBtn("⏹ Stop");
        stopBtn.setOnClickListener(v -> stopAll());
        row1.addView(stopBtn, new LinearLayout.LayoutParams(0, -2, 1));

        Button rawBtn = styledBtn("🔍 Raw\nDump");
        rawBtn.setOnClickListener(v -> rawUdpDump());
        row1.addView(rawBtn, new LinearLayout.LayoutParams(0, -2, 1));

        root.addView(row1, lp(-1, -2));

        // Image view
        imageView = new ImageView(this);
        imageView.setAdjustViewBounds(true);
        imageView.setBackgroundColor(0xFF000000);
        imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(imageView, new LinearLayout.LayoutParams(-1, 0, 1));

        // Log
        logView = new TextView(this);
        logView.setTextSize(10);
        logView.setTextColor(0xFFCCCCCC);
        logView.setMovementMethod(new ScrollingMovementMethod());

        ScrollView scroller = new ScrollView(this);
        scroller.addView(logView);
        root.addView(scroller, new LinearLayout.LayoutParams(-1, 280));

        setContentView(root);
    }

    private Button styledBtn(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(12);
        b.setTextColor(0xFFFFFFFF);
        b.setBackgroundColor(0xFF444444);
        return b;
    }

    private LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    // ── Permissions & Wi-Fi ─────────────────────────────────────────────

    private void requestNeededPermissions() {
        List<String> perms = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED)
            perms.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        if (!perms.isEmpty())
            requestPermissions(perms.toArray(new String[0]), REQ_PERM);
    }

    private void openWifiSettings() {
        try { startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)); }
        catch (Exception e) { startActivity(new Intent(Settings.ACTION_SETTINGS)); }
    }

    private void bindToWifiNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);

            // Request WiFi WITHOUT requiring internet - prevents Android from
            // dropping the camera WiFi connection due to "no internet"
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();

            cm.requestNetwork(req, new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    wifiNetwork = network;
                    try {
                        cm.bindProcessToNetwork(network);
                    } catch (Exception ignored) {}
                    log("✓ Bound to Wi-Fi (locked)");
                }
                @Override public void onLost(Network network) {
                    if (network.equals(wifiNetwork)) {
                        wifiNetwork = null;
                        log("✗ Wi-Fi lost");
                        // Try to re-bind
                        try { cm.bindProcessToNetwork(null); } catch (Exception ignored) {}
                    }
                }
            });
        } catch (Exception e) {
            // Fallback: use registerNetworkCallback if requestNetwork fails
            log("⚠ requestNetwork failed, using fallback: " + e.getMessage());
            try {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                NetworkRequest req = new NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build();
                cm.registerNetworkCallback(req, new ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(Network network) {
                        wifiNetwork = network;
                        try { cm.bindProcessToNetwork(network); } catch (Exception ignored) {}
                        log("✓ Bound to Wi-Fi (fallback)");
                    }
                    @Override public void onLost(Network network) {
                        if (network.equals(wifiNetwork)) { wifiNetwork = null; log("✗ Wi-Fi lost"); }
                    }
                });
            } catch (Exception e2) {
                log("⚠ Wi-Fi binding failed completely");
            }
        }
    }

    /** Bind a socket to the Wi-Fi network so Android doesn't route it via mobile data. */
    private void bindSocketToWifi(DatagramSocket sock) {
        Network net = wifiNetwork;
        if (net != null) {
            try {
                net.bindSocket(sock);
                log("✓ Socket bound to Wi-Fi network");
            } catch (Exception e) {
                log("⚠ Could not bind socket to Wi-Fi: " + e.getMessage());
            }
        } else {
            log("⚠ No Wi-Fi network available, using default route");
        }
    }

    // ── Stop ────────────────────────────────────────────────────────────

    private void stopAll() {
        running = false;
        DatagramSocket vs = videoSocket;
        DatagramSocket cs = controlSocket;
        videoSocket = null;
        controlSocket = null;
        closeSocket(vs);
        closeSocket(cs);
        log("⏹ Stopped.");
    }

    private void closeSocket(DatagramSocket s) {
        try { if (s != null && !s.isClosed()) s.close(); } catch (Exception ignored) {}
    }

    // ── UDP Stream ──────────────────────────────────────────────────────

    private void startUdpStream() {
        stopAll();
        running = true;
        frameCount.set(0);
        firstFrameTime = 0;

        final String camIp = ipEdit.getText().toString().trim();
        log("── Starting UDP stream ──");
        log("Camera: " + camIp);
        log("Control/Video: UDP " + CONTROL_PORT + " | Fallback: UDP " + VIDEO_PORT);

        // Thread 1: Send commands + receive video on control port (primary)
        io.execute(() -> controlVideoLoop(camIp));

        // Thread 2: Also listen on port 8030 as fallback
        io.execute(() -> receiveVideoLoop());
    }

    /**
     * CORRECT protocol from PCAP analysis of original WiFi Look app:
     *   - SETCMD (config/query) to port 50000 for init + keep-alive
     *   - 99 99 01 heartbeat to port 8030 every ~1 second
     *   - 99 99 02 10 to port 50000 for video start
     *   - SETCMD config every 200ms = keep-alive (prevents camera shutdown)
     *   - Camera responds with RETCMD + video stream from port 8030
     */
    private int cmdId = 0x04D3; // Incrementing command ID

    private byte[] makeSetcmdConfig(int id) {
        byte[] pkt = new byte[18];
        System.arraycopy("SETCMD".getBytes(), 0, pkt, 0, 6);
        pkt[6] = (byte)(id & 0xFF);
        pkt[7] = (byte)((id >> 8) & 0xFF);
        pkt[10] = (byte)0x90;
        pkt[12] = 0x04;
        return pkt;
    }

    private byte[] makeSetcmdQuery(int id) {
        byte[] pkt = new byte[14];
        System.arraycopy("SETCMD".getBytes(), 0, pkt, 0, 6);
        pkt[6] = (byte)(id & 0xFF);
        pkt[7] = (byte)((id >> 8) & 0xFF);
        pkt[10] = 0x09;
        return pkt;
    }

    private byte[] makeHeartbeat() {
        byte[] pkt = new byte[24];
        pkt[0] = (byte)0x99;
        pkt[1] = (byte)0x99;
        pkt[2] = 0x01;
        return pkt;
    }

    private byte[] makeVideoStart(int id) {
        byte[] pkt = new byte[24];
        pkt[0] = (byte)0x99;
        pkt[1] = (byte)0x99;
        pkt[2] = 0x02;
        pkt[3] = 0x10;
        pkt[4] = (byte)(id & 0xFF);
        pkt[5] = (byte)((id >> 8) & 0xFF);
        return pkt;
    }

    private void controlVideoLoop(String camIp) {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket();
            bindSocketToWifi(sock);
            controlSocket = sock;
            InetAddress camAddr = InetAddress.getByName(camIp);
            log("Control socket opened on port " + sock.getLocalPort());

            // Phase 1: Init sequence (SETCMD + heartbeat interleaved)
            cmdId = 0x04D3;
            byte[] hb = makeHeartbeat();

            byte[][] initSeq = {
                makeSetcmdConfig(cmdId),      // to :50000
                makeSetcmdQuery(cmdId + 1),   // to :50000
                makeSetcmdQuery(cmdId + 1),   // repeated
                makeSetcmdQuery(cmdId + 1),   // repeated
                makeSetcmdConfig(cmdId + 2),
                makeSetcmdQuery(cmdId + 3),
                makeSetcmdQuery(cmdId + 3),
                makeSetcmdQuery(cmdId + 3),
                makeSetcmdConfig(cmdId + 4),
                makeSetcmdQuery(cmdId + 5),
                makeSetcmdConfig(cmdId + 6),
            };

            for (byte[] cmd : initSeq) {
                if (!running || sock.isClosed()) break;
                sock.send(new DatagramPacket(cmd, cmd.length, camAddr, CONTROL_PORT));
                sock.send(new DatagramPacket(hb, hb.length, camAddr, VIDEO_PORT));
                sleep(50);
            }
            cmdId += 7;
            log("Init sequence sent");

            // Phase 2: Video start
            byte[] vs1 = makeVideoStart(cmdId); cmdId++;
            sock.send(new DatagramPacket(vs1, vs1.length, camAddr, CONTROL_PORT));
            byte[] q = makeSetcmdQuery(cmdId); cmdId++;
            sock.send(new DatagramPacket(q, q.length, camAddr, CONTROL_PORT));
            byte[] vs2 = makeVideoStart(cmdId); cmdId++;
            sock.send(new DatagramPacket(vs2, vs2.length, camAddr, CONTROL_PORT));
            log("Video start sent");

            // Phase 3: Receive video + send SETCMD keep-alive every 200ms
            sock.setSoTimeout(150); // Short timeout for fast polling
            byte[] buf = new byte[65535];
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            ByteArrayOutputStream frameBuffer = new ByteArrayOutputStream(128 * 1024);
            int pktCount = 0;
            int timeoutCount = 0;
            boolean firstFrame = true;
            long lastSetcmd = System.currentTimeMillis();
            long lastHeartbeat = System.currentTimeMillis();

            while (running && !sock.isClosed()) {
                long now = System.currentTimeMillis();

                // SETCMD keep-alive every 200ms (THIS keeps camera streaming)
                if (now - lastSetcmd > 200) {
                    byte[] ka = makeSetcmdConfig(cmdId++);
                    sock.send(new DatagramPacket(ka, ka.length, camAddr, CONTROL_PORT));
                    lastSetcmd = now;
                }

                // Heartbeat every 1 second
                if (now - lastHeartbeat > 1000) {
                    sock.send(new DatagramPacket(hb, hb.length, camAddr, VIDEO_PORT));
                    lastHeartbeat = now;
                }

                try {
                    sock.receive(pkt);
                    pktCount++;
                    timeoutCount = 0;
                    int len = pkt.getLength();
                    int offset = pkt.getOffset();

                    if (len < 24) continue;
                    int magic = buf[offset] & 0xFF;
                    int pktType = buf[offset + 1] & 0xFF;

                    if (magic == 0x66) {
                        if (pktType == 0x01) {
                            if (frameBuffer.size() > 100) {
                                byte[] jpg = frameBuffer.toByteArray();
                                if (jpg[0] == (byte)0xFF && jpg[1] == (byte)0xD8) {
                                    showFrame(jpg);
                                }
                            }
                            frameBuffer.reset();

                            if (firstFrame) {
                                int w = (buf[offset+8]&0xFF) | ((buf[offset+9]&0xFF)<<8);
                                int h = (buf[offset+10]&0xFF) | ((buf[offset+11]&0xFF)<<8);
                                log("★ Video: " + w + "x" + h);
                                firstFrame = false;
                            }
                            frameBuffer.write(buf, offset + 24, len - 24);
                        } else if (pktType == 0x03) {
                            frameBuffer.write(buf, offset + 24, len - 24);
                        }
                    }

                    if (pktCount % 1000 == 0) {
                        log("Packets: " + pktCount + " | Frames: " + frameCount.get());
                    }

                } catch (java.net.SocketTimeoutException e) {
                    timeoutCount++;
                    if (timeoutCount > 50) { // 50 * 150ms = 7.5s
                        log("Camera stopped responding.");
                        break;
                    }
                }
            }

        } catch (Exception e) {
            if (running) log("Control/Video error: " + e.getMessage());
        } finally {
            closeSocket(sock);
        }
    }

    /**
     * Receives UDP video packets on port 8030 and reassembles JPEG frames.
     * Handles both single-packet and multi-packet JPEG frames.
     */
    private void receiveVideoLoop() {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket(null);
            sock.setReuseAddress(true);
            sock.bind(new InetSocketAddress(VIDEO_PORT));
            bindSocketToWifi(sock);
            sock.setSoTimeout(5000);
            videoSocket = sock;
            log("✓ Listening on UDP :" + VIDEO_PORT);

            byte[] buf = new byte[65535];
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);

            ByteArrayOutputStream frameBuffer = new ByteArrayOutputStream(256 * 1024);
            boolean inFrame = false;
            int pktCount = 0;

            while (running && !sock.isClosed()) {
                try {
                    sock.receive(pkt);
                    pktCount++;
                    byte[] data = pkt.getData();
                    int offset = pkt.getOffset();
                    int len = pkt.getLength();

                    // Log first 10 packets with more hex for debugging
                    if (pktCount <= 10) {
                        log("PKT #" + pktCount + " from " + pkt.getAddress().getHostAddress()
                                + ":" + pkt.getPort() + " len=" + len
                                + " head=" + hex(data, offset, Math.min(len, 32)));
                    }

                    // Strategy 0: Handle 55 AA protocol framing
                    // Camera may wrap JPEG in: [55 AA] [header bytes] [FF D8 ... FF D9]
                    int dataOffset = offset;
                    int dataLen = len;
                    if (len > 2 && (data[offset] & 0xFF) == 0x55 && (data[offset + 1] & 0xFF) == 0xAA) {
                        // Skip 55 AA header - try to find FF D8 after it
                        for (int i = offset + 2; i < offset + Math.min(len, 20) - 1; i++) {
                            if ((data[i] & 0xFF) == 0xFF && (data[i + 1] & 0xFF) == 0xD8) {
                                dataOffset = i;
                                dataLen = len - (i - offset);
                                if (pktCount <= 10) log("  → 55 AA header stripped, JPEG at offset " + (i - offset));
                                break;
                            }
                        }
                    }
                    // Also check AA 55 reversed
                    if (dataOffset == offset && len > 2
                            && (data[offset] & 0xFF) == 0xAA && (data[offset + 1] & 0xFF) == 0x55) {
                        for (int i = offset + 2; i < offset + Math.min(len, 20) - 1; i++) {
                            if ((data[i] & 0xFF) == 0xFF && (data[i + 1] & 0xFF) == 0xD8) {
                                dataOffset = i;
                                dataLen = len - (i - offset);
                                if (pktCount <= 10) log("  → AA 55 header stripped, JPEG at offset " + (i - offset));
                                break;
                            }
                        }
                    }

                    // Strategy 1: Check if packet (after header strip) is a complete JPEG
                    if (dataLen > 4 && (data[dataOffset] & 0xFF) == 0xFF && (data[dataOffset + 1] & 0xFF) == 0xD8) {
                        // Starts with JPEG SOI - check for EOI at end
                        if ((data[dataOffset + dataLen - 2] & 0xFF) == 0xFF && (data[dataOffset + dataLen - 1] & 0xFF) == 0xD9) {
                            // Complete JPEG in one packet!
                            byte[] jpg = new byte[dataLen];
                            System.arraycopy(data, dataOffset, jpg, 0, dataLen);
                            showFrame(jpg);
                            inFrame = false;
                            frameBuffer.reset();
                            continue;
                        }

                        // JPEG start but no end yet - begin accumulating
                        inFrame = true;
                        frameBuffer.reset();
                        frameBuffer.write(data, dataOffset, dataLen);
                        continue;
                    }

                    // Strategy 2: Multi-packet JPEG assembly
                    if (inFrame) {
                        frameBuffer.write(data, offset, len);

                        // Check if this packet contains JPEG EOI
                        for (int i = offset; i < offset + len - 1; i++) {
                            if ((data[i] & 0xFF) == 0xFF && (data[i + 1] & 0xFF) == 0xD9) {
                                // Found end of JPEG
                                byte[] jpg = frameBuffer.toByteArray();
                                showFrame(jpg);
                                inFrame = false;
                                frameBuffer.reset();
                                break;
                            }
                        }

                        // Safety: if buffer too large, reset
                        if (frameBuffer.size() > 2 * 1024 * 1024) {
                            inFrame = false;
                            frameBuffer.reset();
                        }
                        continue;
                    }

                    // Strategy 3: Scan packet for JPEG start marker anywhere
                    for (int i = offset; i < offset + len - 1; i++) {
                        if ((data[i] & 0xFF) == 0xFF && (data[i + 1] & 0xFF) == 0xD8) {
                            inFrame = true;
                            frameBuffer.reset();
                            frameBuffer.write(data, i, len - (i - offset));

                            // Check if also contains end
                            for (int j = i + 2; j < offset + len - 1; j++) {
                                if ((data[j] & 0xFF) == 0xFF && (data[j + 1] & 0xFF) == 0xD9) {
                                    byte[] jpg = frameBuffer.toByteArray();
                                    int endPos = (j - i) + 2;
                                    if (endPos <= jpg.length) {
                                        byte[] trimmed = new byte[endPos];
                                        System.arraycopy(jpg, 0, trimmed, 0, endPos);
                                        showFrame(trimmed);
                                    }
                                    inFrame = false;
                                    frameBuffer.reset();
                                    break;
                                }
                            }
                            break;
                        }
                    }

                    // Log periodic stats
                    if (pktCount % 500 == 0) {
                        log("Packets: " + pktCount + " | Frames: " + frameCount.get());
                    }

                } catch (java.net.SocketTimeoutException e) {
                    log("⏳ No data on UDP:" + VIDEO_PORT + " (5s timeout)");
                }
            }
        } catch (Exception e) {
            if (running) log("Video error: " + e.getMessage());
        } finally {
            closeSocket(sock);
        }
    }

    /**
     * Decode and display a JPEG frame.
     */
    private void showFrame(byte[] jpg) {
        Bitmap bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
        if (bmp != null) {
            int fc = frameCount.incrementAndGet();
            if (firstFrameTime == 0) firstFrameTime = System.currentTimeMillis();

            runOnUiThread(() -> {
                imageView.setImageBitmap(bmp);
                long elapsed = System.currentTimeMillis() - firstFrameTime;
                float fps = elapsed > 0 ? (fc * 1000f / elapsed) : 0;
                fpsView.setText(String.format("Frames: %d | FPS: %.1f | %dx%d | %dKB",
                        fc, fps, bmp.getWidth(), bmp.getHeight(), jpg.length / 1024));
            });

            if (fc <= 3) {
                log("★ Frame #" + fc + " " + jpg.length + "B " + bmp.getWidth() + "x" + bmp.getHeight());
            }
        }
    }

    // ── Raw UDP Dump (debug) ────────────────────────────────────────────

    private void rawUdpDump() {
        stopAll();
        running = true;
        final String camIp = ipEdit.getText().toString().trim();
        log("── Raw UDP dump on port " + VIDEO_PORT + " ──");
        log("Showing first 20 packets with hex data...");

        io.execute(() -> {
            DatagramSocket ds = null;
            try {
                ds = new DatagramSocket(null);
                ds.setReuseAddress(true);
                ds.bind(new InetSocketAddress(VIDEO_PORT));
                bindSocketToWifi(ds);
                ds.setSoTimeout(8000);
                videoSocket = ds;

                // Send 55 AA start command to trigger camera
                try {
                    InetAddress addr = InetAddress.getByName(camIp);
                    byte[] trigger = {0x55, (byte)0xAA, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
                    ds.send(new DatagramPacket(trigger, trigger.length, addr, CONTROL_PORT));
                    ds.send(new DatagramPacket(trigger, trigger.length, addr, VIDEO_PORT));
                    log("Sent 55 AA trigger to " + camIp);
                } catch (Exception e) {
                    log("Trigger error: " + e.getMessage());
                }

                byte[] buf = new byte[65535];
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);

                for (int i = 0; i < 20 && running && !ds.isClosed(); i++) {
                    try {
                        ds.receive(pkt);
                        int len = pkt.getLength();
                        int off = pkt.getOffset();
                        log(String.format("PKT[%d] from %s:%d len=%d",
                                i, pkt.getAddress().getHostAddress(), pkt.getPort(), len));
                        // Show first 64 bytes hex
                        log("  " + hex(buf, off, Math.min(len, 64)));
                        // Check for JPEG markers
                        if (len > 2 && (buf[off] & 0xFF) == 0xFF && (buf[off+1] & 0xFF) == 0xD8) {
                            log("  ↑ JPEG SOI (Start Of Image) detected!");
                        }
                    } catch (java.net.SocketTimeoutException e) {
                        log("  (timeout - no packet received for 8s)");
                    }
                }

                log("── Raw dump complete ──");
            } catch (Exception e) {
                log("Dump error: " + e.getMessage());
            } finally {
                closeSocket(ds);
            }
        });
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private String hex(byte[] data, int offset, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = offset; i < offset + len && i < data.length; i++) {
            sb.append(String.format("%02X ", data[i] & 0xFF));
        }
        return sb.toString().trim();
    }

    private void log(String msg) {
        runOnUiThread(() -> {
            logView.append(msg + "\n");
            final int scrollAmt = logView.getLayout() == null ? 0 :
                    logView.getLayout().getLineTop(logView.getLineCount()) - logView.getHeight();
            if (scrollAmt > 0) logView.scrollTo(0, scrollAmt);
        });
    }

    private void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    @Override
    protected void onDestroy() {
        running = false;
        closeSocket(videoSocket);
        closeSocket(controlSocket);
        io.shutdownNow();
        super.onDestroy();
    }
}
