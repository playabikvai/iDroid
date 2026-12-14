// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * The client end of ikernel's panel link (kernel/hostlink.h): frames, the panel's power
 * state and the motion sensors iOS wants come in, touches, button changes and the sensors'
 * samples (MotionSensors) go out. Reconnects for as long as it runs.
 */
final class PanelLink {
    /** The port a system serves the link on unless another program has it (Kernel.panelPort). */
    static final int PORT = 27142;
    private static final int FRAME = 0x42464449;  // 'IDFB'
    static final int POWER = 0x57504449;  // 'IDPW': also the first thing a server sends
    private static final int TOUCH = 0x43544449;  // 'IDTC'
    private static final int TRACKPAD = 0x50544449;  // 'IDTP'
    private static final int POINTER = 0x54504449;  // 'IDPT'
    private static final int KEY = 0x594B4449;    // 'IDKY'
    private static final int WHEEL = 0x52434449;  // 'IDCR'
    private static final int TIME = 0x4D544449;   // 'IDTM'
    private static final int NO_PICTURES = 0x504E4449;  // 'IDNP'
    private static final int SENSOR_RATE = 0x52534449;  // 'IDSR'
    private static final int SENSOR = 0x4E534449;       // 'IDSN'
    private static final int DEVICE_MOTION = 0x4D444449;  // 'IDDM'

    static final int DOWN = 0, MOVE = 1, UP = 2, CANCEL = 3;
    static final int POINTER_ABSOLUTE = 1;
    /** HID usage pages. */
    static final int PAGE_KEYBOARD = 0x07, PAGE_CONSUMER = 0x0C;
    /** HID consumer page usages of the phone's buttons. */
    static final int USAGE_POWER = 0x30, USAGE_VOLUME_UP = 0xE9, USAGE_VOLUME_DOWN = 0xEA;
    /** A watch's Digital Crown, pressed (a phone's Home button). */
    static final int USAGE_HOME = 0x40;
    // Media keys of the consumer page (HID Usage Tables, 15).
    static final int USAGE_PLAY = 0xB0, USAGE_PAUSE = 0xB1, USAGE_NEXT = 0xB5, USAGE_PREVIOUS = 0xB6,
            USAGE_PLAY_PAUSE = 0xCD, USAGE_MUTE = 0xE2;

    interface Listener {
        /** A frame: width * height RGBA pixels in `pixels` (valid until the call returns). */
        void onFrame(int width, int height, ByteBuffer pixels);
        void onPower(boolean on);
        /** How often iOS draws at most, a second: what this screen should refresh at. */
        void onRefreshRate(int hz);
        void onConnection(PanelLink source, boolean connected);
    }

    private final Listener listener;
    private final android.content.Context context;
    private MotionSensors sensors;
    private final LinkedBlockingQueue<ByteBuffer> outgoing = new LinkedBlockingQueue<>();
    // A timestamp and its event travel in one write. Only the writer returns a
    // packet to the cache, after the socket has finished reading its bytes.
    private final ArrayBlockingQueue<ByteBuffer> spare = new ArrayBlockingQueue<>(16);
    private static final ByteBuffer STOP = ByteBuffer.allocate(0);
    private volatile boolean running = true;
    private boolean started;
    private int port = PORT;
    private volatile Socket socket;
    private long touchTime;  // the time the server has for the touches and samples that follow
    private boolean firstTouch;
    private volatile boolean ringer = true;  // the ring/silent switch: at ring (ringer())
    private volatile boolean ringerSet;      // true once ringer() has recorded the phone's mode
    private Thread reader, writer;

    PanelLink(Listener listener, android.content.Context context) {
        this.listener = listener;
        this.context = context;
    }

    synchronized void start(int port) {
        if (!running || started || port <= 0) return;
        this.port = port;
        started = true;
        sensors = new MotionSensors(context, this);
        reader = new Thread(this::readLoop, "panel-link-in");
        writer = new Thread(this::writeLoop, "panel-link-out");
        reader.start();
        writer.start();
    }

    void stop() {
        Socket s;
        Thread r, w;
        MotionSensors ms;
        synchronized (this) {
            running = false;
            s = socket;
            r = reader;
            w = writer;
            ms = sensors;
        }
        if (s != null && w != null && w.isAlive() && w != Thread.currentThread()) {
            outgoing.offer(STOP);
            try { w.join(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (r != null) r.interrupt();
        if (w != null) w.interrupt();
        if (ms != null) ms.quit();
    }

    /**
     * A touch change that happened at `nanos` of the monotonic clock (a MotionEvent's time);
     * 0: now, as the server gets it.
     */
    synchronized void touch(long nanos, int finger, int phase, float x, float y, boolean trackpad) {
        // iOS can miss the first orientation during startup. Without a fresh sample,
        // AssistiveTouch can wait for the phone to turn before opening its menu.
        if (!trackpad && firstTouch && phase == DOWN) {
            firstTouch = false;
            sensors.refreshOrientation();
        }
        send(timed(nanos, trackpad ? TRACKPAD : TOUCH).putInt(finger).putInt(phase).putFloat(x).putFloat(y));
    }

    /** Pointer movement (relative pixels, or normalized 0..1 with POINTER_ABSOLUTE) and button mask. */
    synchronized void pointer(long nanos, int buttons, int flags, float x, float y) {
        send(timed(nanos, POINTER).putInt(buttons).putInt(flags).putFloat(x).putFloat(y));
    }

    /** A motion sensor's sample (MotionSensors), taken at `nanos` of the monotonic clock. */
    synchronized void sensor(long nanos, int sensor, float x, float y, float z) {
        // Drop frequent samples when the writer falls behind touches. Keep orientation
        // events since the next one may not arrive until the phone turns.
        if (sensor != MotionSensors.ORIENTATION && outgoing.size() > 8) return;
        send(timed(nanos, SENSOR).putInt(sensor).putFloat(x).putFloat(y).putFloat(z));
    }

    /** Device motion: attitude x, y, z, w, rotation rate, user acceleration (hostlink.h). */
    synchronized void deviceMotion(long nanos, float[] m) {
        if (outgoing.size() > 8) return;
        ByteBuffer b = timed(nanos, DEVICE_MOTION);
        for (float v : m) b.putFloat(v);
        send(b.putInt(0));
    }

    private ByteBuffer timed(long nanos, int magic) {
        ByteBuffer b = acquire();
        if (nanos != touchTime) {
            touchTime = nanos;
            b.putInt(TIME).putLong(nanos).putLong(0);
        }
        return b.putInt(magic);
    }

    void key(int usage, boolean down) {
        hidKey(PAGE_CONSUMER, usage, down);
    }

    /** Sends a HID key press/release on any usage page (0x07 keyboard, 0x0C consumer). */
    void hidKey(int page, int usage, boolean down) {
        send(packet(KEY).putInt(page).putInt(usage).putInt(down ? 1 : 0).putInt(0));
    }

    /** The ring/silent switch's position: at ring, or at silent. Each new server is told it. */
    void ringer(boolean ring) {
        if (ringerSet && ringer == ring) return;
        ringer = ring;
        ringerSet = true;
        sendRinger();
    }

    private void sendRinger() {  // the telephony page's Ringer key, down at ring
        send(packet(KEY).putInt(0x0B).putInt(0x2E).putInt(ringer ? 1 : 0).putInt(0));
    }

    /** A wheel's turn (a watch's Digital Crown), in a scroll event's units. */
    void wheel(float turn) {
        wheel(turn, 0f);
    }

    void wheel(float dy, float dx) {
        send(packet(WHEEL).putFloat(dy).putFloat(dx).putInt(0).putInt(0));
    }

    private static final int MAX_PACKET = 20 + 48;

    private ByteBuffer acquire() {
        ByteBuffer b = spare.poll();
        if (b == null) return ByteBuffer.allocate(MAX_PACKET).order(ByteOrder.LITTLE_ENDIAN);
        b.clear();
        return b;
    }

    private ByteBuffer packet(int magic) {
        return acquire().putInt(magic);
    }

    private void send(ByteBuffer packet) {
        if (socket != null) outgoing.offer(packet);
        else spare.offer(packet);
    }

    private void readLoop() {
        ByteBuffer pixels = null;
        byte[] header = new byte[16];
        while (running) {
            boolean notified = false;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 1000);
                s.setTcpNoDelay(true);
                synchronized (this) {  // a new server has no time for the touches yet
                    if (!running) break;
                    outgoing.clear();
                    touchTime = 0;
                    firstTouch = true;
                    socket = s;
                }
                // The pictures the GPU's host shows come as its buffers (DisplayLink), not here.
                if (DisplayLink.LOADED) send(packet(NO_PICTURES).putInt(1).putInt(0).putInt(0).putInt(0));
                sendRinger();
                listener.onConnection(this, true);
                notified = true;
                DataInputStream in = new DataInputStream(s.getInputStream());
                while (running) {
                    in.readFully(header);
                    ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                    int magic = h.getInt(), a = h.getInt(), b = h.getInt();
                    if (magic == POWER) {
                        if (b > 0) listener.onRefreshRate(b);
                        listener.onPower(a != 0);
                    } else if (magic == SENSOR_RATE) {
                        sensors.rate(a, b);
                    } else if (magic == FRAME && a > 0 && b > 0 && a <= 8192 && b <= 8192) {
                        int size = a * b * 4;
                        if (pixels == null || pixels.capacity() != size) pixels = ByteBuffer.allocate(size);
                        in.readFully(pixels.array(), 0, size);
                        pixels.rewind();
                        listener.onFrame(a, b, pixels);
                    } else {
                        throw new IOException("unexpected message " + Integer.toHexString(magic));
                    }
                }
            } catch (IOException e) {
                // Not running yet, or gone: try again.
            } finally {
                sensors.off();
                synchronized (this) {
                    socket = null;
                }
                if (notified) listener.onConnection(this, false);
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void writeLoop() {
        // Combine only packets already waiting. Never wait for a batch or reorder timestamps.
        byte[] batch = new byte[8 * MAX_PACKET];
        while (true) {
            try {
                ByteBuffer packet = outgoing.take();
                if (packet == STOP) return;
                try {
                    Socket s = socket;
                    if (s == null) continue;
                    if (outgoing.isEmpty()) {
                        s.getOutputStream().write(packet.array(), 0, packet.position());
                        continue;
                    }
                    int used = packet.position();
                    System.arraycopy(packet.array(), 0, batch, 0, used);
                    synchronized (this) {  // never drain a new connection into the old socket
                        if (s != socket) continue;
                        while (used <= batch.length - MAX_PACKET) {
                            ByteBuffer next = outgoing.poll();
                            if (next == null) break;
                            if (next == STOP) { outgoing.offer(STOP); break; }
                            System.arraycopy(next.array(), 0, batch, used, next.position());
                            used += next.position();
                            spare.offer(next);
                        }
                    }
                    s.getOutputStream().write(batch, 0, used);
                } finally {
                    spare.offer(packet);
                }
            } catch (InterruptedException e) {
                return;
            } catch (IOException e) {
                if (!running) return;
                // The reader notices the broken connection and reconnects.
            }
        }
    }
}
