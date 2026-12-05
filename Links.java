package atlas.canbench;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

/** CAN adapters: PEAK PCAN-USB (PCAN-Basic library), the RP2040 USB-CAN bridge (slcan on a serial port), simulator. */
public final class Links {
    private Links() {}

    public record Frame(double t, int id, byte[] data, boolean ext, boolean err) {}

    public interface Link {
        void send(int id, byte[] data) throws Exception;
        void close();
        String name();
        long txCount();
    }

    static final String OS = System.getProperty("os.name").toLowerCase(Locale.ROOT);
    static final boolean WIN = OS.contains("win"), MAC = OS.contains("mac");

    // ============================================================================================ PEAK PCAN-Basic
    /** PCAN-USB through PEAK's PCAN-Basic library (PCANBasic.dll / libpcanbasic.so / libPCBUSB.dylib), called with FFM. */
    public static final class PcanLink implements Link {
        static final int QRCVEMPTY = 0x20;
        final Queue<Frame> q; final short ch; final String name; volatile boolean running = true; long tx;
        final MethodHandle initH, readH, writeH, uninitH, errTextH;
        final Arena arena = Arena.ofShared();
        final Thread th;

        public static String libName() { return WIN ? "PCANBasic.dll" : MAC ? "libPCBUSB.dylib" : "libpcanbasic.so"; }

        public PcanLink(int busIndex, int kbit, Queue<Frame> q) throws Throwable {
            this.q = q; this.ch = (short) (0x50 + busIndex);           // PCAN_USBBUS1 = 0x51
            Linker lk = Linker.nativeLinker();
            SymbolLookup lib;
            try {
                lib = SymbolLookup.libraryLookup(libName(), Arena.global());
            } catch (IllegalArgumentException e) {
                if (MAC && new File("/usr/local/lib/libPCBUSB.dylib").exists()) lib = SymbolLookup.libraryLookup(java.nio.file.Path.of("/usr/local/lib/libPCBUSB.dylib"), Arena.global());
                else throw new Exception("PEAK library " + libName() + " not found - install the PEAK driver"
                        + (MAC ? " (PCBUSB from mac-can.com)" : WIN ? " (PCAN-Basic from peak-system.com)" : " (PCAN-Basic for Linux)"));
            }
            initH = lk.downcallHandle(lib.find("CAN_Initialize").orElseThrow(),
                    FunctionDescriptor.of(JAVA_INT, JAVA_SHORT, JAVA_SHORT, JAVA_BYTE, JAVA_INT, JAVA_SHORT));
            readH = lk.downcallHandle(lib.find("CAN_Read").orElseThrow(), FunctionDescriptor.of(JAVA_INT, JAVA_SHORT, ADDRESS, ADDRESS));
            writeH = lk.downcallHandle(lib.find("CAN_Write").orElseThrow(), FunctionDescriptor.of(JAVA_INT, JAVA_SHORT, ADDRESS));
            uninitH = lk.downcallHandle(lib.find("CAN_Uninitialize").orElseThrow(), FunctionDescriptor.of(JAVA_INT, JAVA_SHORT));
            errTextH = lk.downcallHandle(lib.find("CAN_GetErrorText").orElseThrow(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_SHORT, ADDRESS));
            short btr = switch (kbit) { case 1000 -> 0x0014; case 250 -> 0x011C; case 125 -> 0x031C; default -> 0x001C; };
            int st = (int) initH.invokeExact(ch, btr, (byte) 0, 0, (short) 0);
            if (st != 0) throw new Exception("CAN_Initialize: " + errText(st) + String.format(" (0x%X)", st));
            name = String.format("PEAK PCAN_USBBUS%d @ %d kbit/s", busIndex, kbit);
            th = new Thread(this::rx, "pcan-rx"); th.setDaemon(true); th.start();
        }

        String errText(int st) {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment buf = a.allocate(256);
                int r = (int) errTextH.invokeExact(st, (short) 0x09, buf);
                return r == 0 ? buf.getString(0) : "error";
            } catch (Throwable t) { return "error"; }
        }

        void rx() {
            MemorySegment msg = arena.allocate(16), ts = arena.allocate(8);
            while (running) {
                try {
                    int st = (int) readH.invokeExact(ch, msg, ts);
                    if (st == QRCVEMPTY) { Thread.sleep(1); continue; }
                    double t = Manager.now();
                    if (st != 0 && (st & 0x20) == 0) { q.add(new Frame(t, -1, errText(st).getBytes(), false, true)); Thread.sleep(50); continue; }
                    int id = msg.get(JAVA_INT, 0); int type = msg.get(JAVA_BYTE, 4) & 0xFF; int len = Math.min(msg.get(JAVA_BYTE, 5) & 0xFF, 8);
                    if ((type & 0xC0) != 0) { q.add(new Frame(t, -1, new byte[0], false, true)); continue; }   // status / error frame
                    byte[] d = new byte[len];
                    MemorySegment.copy(msg, JAVA_BYTE, 6, d, 0, len);
                    q.add(new Frame(t, id, d, (type & 0x02) != 0, false));
                } catch (Throwable e) {
                    if (!running) return;
                    q.add(new Frame(Manager.now(), -1, String.valueOf(e).getBytes(), false, true));
                    try { Thread.sleep(200); } catch (InterruptedException ie) { return; }
                }
            }
        }

        @Override public synchronized void send(int id, byte[] data) throws Exception {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment m = a.allocate(16);
                m.set(JAVA_INT, 0, id); m.set(JAVA_BYTE, 4, (byte) 0); m.set(JAVA_BYTE, 5, (byte) data.length);
                MemorySegment.copy(data, 0, m, JAVA_BYTE, 6, data.length);
                int st = (int) writeH.invokeExact(ch, m);
                if (st != 0) throw new Exception("CAN_Write: " + errText(st));
                tx++;
            } catch (Exception e) { throw e; } catch (Throwable t) { throw new Exception(t); }
        }

        @Override public void close() {
            running = false;
            try { th.join(300); } catch (InterruptedException ignored) {}
            try { int r = (int) uninitH.invokeExact(ch); } catch (Throwable ignored) {}
        }
        @Override public String name() { return name; }
        @Override public long txCount() { return tx; }
    }

    // ============================================================================================ serial port (FFM, no libraries)
    /** Minimal raw serial port: Win32 CreateFile/ReadFile/WriteFile, or POSIX open/termios/read/write. DTR on. */
    public static final class SerialPort implements AutoCloseable {
        final Linker lk = Linker.nativeLinker();
        final Arena arena = Arena.ofShared();
        MemorySegment handle; int fd = -1;
        MethodHandle readH, writeH, closeH;
        final MemorySegment rbuf = arena.allocate(4096), nbytes = arena.allocate(8);

        public SerialPort(String port) throws Exception {
            try {
                if (WIN) openWin(port); else openPosix(port);
            } catch (Exception e) { throw e; } catch (Throwable t) { throw new Exception(t); }
        }

        private void openWin(String port) throws Throwable {
            SymbolLookup k32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
            MethodHandle create = lk.downcallHandle(k32.find("CreateFileW").orElseThrow(),
                    FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS));
            MethodHandle getState = lk.downcallHandle(k32.find("GetCommState").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
            MethodHandle setState = lk.downcallHandle(k32.find("SetCommState").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
            MethodHandle setTo = lk.downcallHandle(k32.find("SetCommTimeouts").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
            MethodHandle esc = lk.downcallHandle(k32.find("EscapeCommFunction").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
            readH = lk.downcallHandle(k32.find("ReadFile").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS));
            writeH = lk.downcallHandle(k32.find("WriteFile").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS));
            closeH = lk.downcallHandle(k32.find("CloseHandle").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS));
            MemorySegment path = arena.allocateFrom("\\\\.\\" + port, StandardCharsets.UTF_16LE);
            handle = (MemorySegment) create.invokeExact(path, 0xC0000000, 0, MemorySegment.NULL, 3, 0, MemorySegment.NULL);
            if (handle.address() == -1L || handle.address() == 0L) throw new Exception("could not open " + port + " (in use by Thonny or another program?)");
            MemorySegment dcb = arena.allocate(28);
            dcb.set(JAVA_INT, 0, 28);
            int ok = (int) getState.invokeExact(handle, dcb);
            dcb.set(JAVA_INT, 4, 115200);
            int bits = dcb.get(JAVA_INT, 8);
            bits |= 1;                                   // fBinary
            bits &= ~(0x0C | 0x300 | 0x40 | 0x3000 | 0x30);   // no CTS/DSR/XON flow, no DSR sensitivity
            bits |= 0x10 | 0x1000;                       // DTR_CONTROL_ENABLE, RTS_CONTROL_ENABLE
            dcb.set(JAVA_INT, 8, bits);
            dcb.set(JAVA_BYTE, 18, (byte) 8); dcb.set(JAVA_BYTE, 19, (byte) 0); dcb.set(JAVA_BYTE, 20, (byte) 0);
            ok = (int) setState.invokeExact(handle, dcb);
            MemorySegment to = arena.allocate(20);
            to.set(JAVA_INT, 0, -1); to.set(JAVA_INT, 4, -1); to.set(JAVA_INT, 8, 5);    // return on first byte or after 5 ms
            to.set(JAVA_INT, 12, 0); to.set(JAVA_INT, 16, 1000);
            ok = (int) setTo.invokeExact(handle, to);
            ok = (int) esc.invokeExact(handle, 5);       // SETDTR
        }

        private void openPosix(String port) throws Throwable {
            SymbolLookup libc = lk.defaultLookup();
            MethodHandle open = lk.downcallHandle(libc.find("open").orElseThrow(),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT), Linker.Option.firstVariadicArg(2));
            MethodHandle tcget = lk.downcallHandle(libc.find("tcgetattr").orElseThrow(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS));
            MethodHandle tcset = lk.downcallHandle(libc.find("tcsetattr").orElseThrow(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
            MethodHandle mkraw = lk.downcallHandle(libc.find("cfmakeraw").orElseThrow(), FunctionDescriptor.ofVoid(ADDRESS));
            readH = lk.downcallHandle(libc.find("read").orElseThrow(), FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG));
            writeH = lk.downcallHandle(libc.find("write").orElseThrow(), FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG));
            closeH = lk.downcallHandle(libc.find("close").orElseThrow(), FunctionDescriptor.of(JAVA_INT, JAVA_INT));
            int oNoctty = MAC ? 0x20000 : 0x100;
            fd = (int) open.invokeExact(arena.allocateFrom(port), 2 | oNoctty, 0);
            if (fd < 0) throw new Exception("could not open " + port + " (in use, or no permission - on Linux add yourself to the dialout group)");
            MemorySegment tio = arena.allocate(256);
            int r = (int) tcget.invokeExact(fd, tio);
            mkraw.invokeExact(tio);
            int cc = MAC ? 32 : 17, vmin = MAC ? 16 : 6, vtime = MAC ? 17 : 5;
            tio.set(JAVA_BYTE, cc + vmin, (byte) 0); tio.set(JAVA_BYTE, cc + vtime, (byte) 0);   // non-blocking; the I/O thread paces itself
            r = (int) tcset.invokeExact(fd, 0, tio);
        }

        /** Reads up to 4096 bytes; returns an empty array on timeout. */
        public byte[] read() throws Exception {
            try {
                long n;
                if (WIN) {
                    int ok = (int) readH.invokeExact(handle, rbuf, 4096, nbytes, MemorySegment.NULL);
                    if (ok == 0) throw new Exception("serial read failed (unplugged?)");
                    n = nbytes.get(JAVA_INT, 0);
                } else {
                    n = (long) readH.invokeExact(fd, rbuf, 4096L);
                    if (n < 0) throw new Exception("serial read failed (unplugged?)");
                }
                return rbuf.asSlice(0, n).toArray(JAVA_BYTE);
            } catch (Exception e) { throw e; } catch (Throwable t) { throw new Exception(t); }
        }

        public synchronized void write(byte[] b) throws Exception {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment s = a.allocate(Math.max(1, b.length));
                MemorySegment.copy(b, 0, s, JAVA_BYTE, 0, b.length);
                if (WIN) {
                    MemorySegment w = a.allocate(8);
                    int ok = (int) writeH.invokeExact(handle, s, b.length, w, MemorySegment.NULL);
                    if (ok == 0) throw new Exception("serial write failed");
                } else {
                    long n = (long) writeH.invokeExact(fd, s, (long) b.length);
                    if (n < 0) throw new Exception("serial write failed");
                }
            } catch (Exception e) { throw e; } catch (Throwable t) { throw new Exception(t); }
        }

        @Override public void close() {
            try {
                if (WIN && handle != null) { int r = (int) closeH.invokeExact(handle); handle = null; }
                else if (fd >= 0) { int r = (int) closeH.invokeExact(fd); fd = -1; }
            } catch (Throwable ignored) {}
        }

        /** Serial ports with a description; Raspberry Pi RP2040 boards first. */
        public static List<String[]> list() {
            List<String[]> out = new ArrayList<>(), rp = new ArrayList<>();
            try {
                if (WIN) {
                    Process p = new ProcessBuilder("reg", "query", "HKLM\\HARDWARE\\DEVICEMAP\\SERIALCOMM").redirectErrorStream(true).start();
                    String txt = new String(p.getInputStream().readAllBytes());
                    for (String line : txt.split("\\R")) {
                        String[] f = line.trim().split("\\s+");
                        if (f.length >= 3 && f[f.length - 1].toUpperCase(Locale.ROOT).startsWith("COM")) {
                            String[] e = {f[f.length - 1], f[0].replace("\\Device\\", "")};
                            (f[0].toLowerCase(Locale.ROOT).contains("usbser") ? rp : out).add(e);
                        }
                    }
                } else {
                    File[] devs = new File("/dev").listFiles();
                    if (devs != null) for (File f : devs) {
                        String n = f.getName();
                        if (MAC ? n.startsWith("cu.usbmodem") || n.startsWith("cu.usbserial") : n.startsWith("ttyACM") || n.startsWith("ttyUSB"))
                            (n.contains("ACM") || n.contains("usbmodem") ? rp : out).add(new String[] {f.getPath(), n.contains("ACM") || n.contains("usbmodem") ? "USB CDC (RP2040?)" : "USB serial"});
                    }
                }
            } catch (Exception ignored) {}
            rp.sort((a, b) -> a[0].compareTo(b[0])); out.sort((a, b) -> a[0].compareTo(b[0]));
            rp.addAll(out);
            return rp;
        }
    }

    // ============================================================================================ slcan (USB-CAN bridge)
    /** The RP2040 USB-CAN bridge (can_bridge.py) or any slcan adapter on a serial port. */
    public static final class SlcanLink implements Link {
        final SerialPort sp; final Queue<Frame> q; final String name; volatile boolean running = true; long tx; final Thread th;
        // Windows serialises reads and writes on one (non-overlapped) port handle: a write from another thread waits for
        // the pending read and can keep losing that race. So ONE thread does all port I/O; send() only queues the text.
        final java.util.concurrent.ConcurrentLinkedQueue<byte[]> txq = new java.util.concurrent.ConcurrentLinkedQueue<>();

        public SlcanLink(String port, int kbit, Queue<Frame> q) throws Exception {
            this.q = q; sp = new SerialPort(port);
            String s = switch (kbit) { case 125 -> "S4"; case 250 -> "S5"; case 1000 -> "S8"; default -> "S6"; };
            txq.add("\r\r\rC\r".getBytes());
            txq.add((s + "\rO\r").getBytes());
            name = String.format("USB-CAN bridge %s @ %d kbit/s", port, kbit);
            th = new Thread(this::rx, "slcan-rx"); th.setDaemon(true); th.start();
        }

        void rx() {
            StringBuilder line = new StringBuilder();
            while (running) {
                byte[] b;
                try {
                    byte[] w;
                    while ((w = txq.poll()) != null) sp.write(w);
                    b = sp.read();
                    if (b.length == 0 && !Links.WIN) Thread.sleep(2);    // POSIX read is non-blocking
                }
                catch (Exception e) {
                    if (!running) return;
                    q.add(new Frame(Manager.now(), -1, String.valueOf(e.getMessage()).getBytes(), false, true));
                    try { Thread.sleep(500); } catch (InterruptedException ie) { return; }
                    continue;
                }
                for (byte x : b) {
                    if (x == '\r' || x == '\n') { parse(line.toString()); line.setLength(0); }
                    else if (x == 7) line.setLength(0);               // BEL = error reply
                    else if (line.length() < 64) line.append((char) x);
                }
            }
        }

        void parse(String s) {
            if (s.isEmpty()) return;
            char c = s.charAt(0);
            if ("tTrR".indexOf(c) < 0) return;                          // z / Z acks, version replies, etc.
            try {
                boolean ext = c == 'T' || c == 'R', rtr = c == 'r' || c == 'R';
                int n = ext ? 8 : 3;
                int id = (int) Long.parseLong(s.substring(1, 1 + n), 16);
                int dlc = Math.min(Character.digit(s.charAt(1 + n), 16), 8);
                byte[] d = new byte[rtr ? 0 : dlc];
                for (int k = 0; k < d.length; k++) d[k] = (byte) Integer.parseInt(s.substring(2 + n + 2 * k, 4 + n + 2 * k), 16);
                q.add(new Frame(Manager.now(), id, d, ext, false));
            } catch (RuntimeException ignored) {}
        }

        @Override public void send(int id, byte[] data) throws Exception {
            StringBuilder s = new StringBuilder(String.format("t%03X%d", id & 0x7FF, data.length));
            for (byte x : data) s.append(String.format("%02X", x & 0xFF));
            s.append('\r');
            txq.add(s.toString().getBytes());
            tx++;
        }

        @Override public void close() {
            txq.add("C\r".getBytes());
            try { Thread.sleep(50); } catch (InterruptedException ignored) {}
            running = false;
            try { th.join(300); } catch (InterruptedException ignored) {}
            sp.close();
        }
        @Override public String name() { return name; }
        @Override public long txCount() { return tx; }
    }

    // ============================================================================================ simulator
    /** Virtual bus with fake nodes: AIO 1, DAC 2, TC 3, relays 4, ADC 6, I/O 7, plus an unknown sender at 0x555. */
    public static final class SimLink implements Link {
        final Queue<Frame> q; volatile boolean running = true; long tx; final Thread th; final List<SimNode> nodes = new ArrayList<>();

        public SimLink(Queue<Frame> q) {
            this.q = q;
            nodes.add(new SimAO(1, 6, 4, new byte[] {(byte) 0xE6, 0x61, 0x1C, 0x2A, 0x07, 0x31}));
            nodes.add(new SimAO(2, 5, 8, new byte[] {(byte) 0xE6, 0x61, 0x1C, 0x2A, 0x09, 0x52}));
            nodes.add(new SimTC(3)); nodes.add(new SimRelay(4)); nodes.add(new SimADC(6)); nodes.add(new SimIO(7)); nodes.add(new SimUnknown());
            th = new Thread(this::run, "sim"); th.setDaemon(true); th.start();
        }

        void emit(int id, byte[] d) { q.add(new Frame(Manager.now(), id, d, false, false)); }

        void run() {
            while (running) {
                double now = Manager.now();
                synchronized (this) { for (SimNode n : nodes) n.tick(now, this::emit); }
                try { Thread.sleep(5); } catch (InterruptedException e) { return; }
            }
        }

        @Override public synchronized void send(int id, byte[] data) { tx++; for (SimNode n : nodes) n.rx(Manager.now(), id, data, this::emit); }
        @Override public void close() { running = false; try { th.join(300); } catch (InterruptedException ignored) {} }
        @Override public String name() { return "Simulator (AIO 1, DAC 2, TC 3, relays 4, ADC 6, I/O 7)"; }
        @Override public long txCount() { return tx; }
    }

    interface Emit { void emit(int id, byte[] d); }

    abstract static class SimNode {
        final java.util.Map<String, Double> next = new java.util.HashMap<>(); int counter; final java.util.Random rnd = new java.util.Random();
        boolean due(String k, double now, double period) {
            if (now >= next.getOrDefault(k, 0.0)) { next.put(k, now + period); return true; }
            return false;
        }
        abstract void tick(double now, Emit e);
        void rx(double now, int id, byte[] d, Emit e) {}
        static byte[] i32s(int a, int b) { return new byte[] {(byte) a, (byte) (a >> 8), (byte) (a >> 16), (byte) (a >> 24), (byte) b, (byte) (b >> 8), (byte) (b >> 16), (byte) (b >> 24)}; }
        static byte[] i16s(int... v) { byte[] r = new byte[2 * v.length]; for (int i = 0; i < v.length; i++) { r[2 * i] = (byte) v[i]; r[2 * i + 1] = (byte) (v[i] >> 8); } return r; }
    }

    static final class SimAO extends SimNode {
        int node; final int fmt, nao; final byte[] uid; int[] ranges; int timeout = 500, rate = 2; int[] sp; double lastSp = -1e9;
        SimAO(int node, int fmt, int nao, byte[] uid) {
            this.node = node; this.fmt = fmt; this.nao = nao; this.uid = uid;
            ranges = java.util.Arrays.copyOf(new int[] {1, 2, 5, 6, 1, 1, 3, 4}, nao); sp = new int[nao];
        }
        @Override void tick(double now, Emit e) {
            int b = node << 8;
            boolean to = timeout != 0 && now - lastSp > timeout / 1000.0;
            int[] out = new int[8];
            for (int k = 0; k < nao; k++) out[k] = (to || ranges[k] == 0) ? (ranges[k] == 6 ? 4000 : 0) : sp[k];
            if (fmt == 6 && due("ai", now, 0.02)) {
                for (int f = 0; f < 8; f++) {
                    int[] v = new int[2];
                    for (int j = 0; j < 2; j++) {
                        int k = 2 * f + j; double x;
                        if (k == 0) x = 5 + 4 * Math.sin(2 * Math.PI * 0.2 * now);
                        else if (k == 1) x = (now * 0.5) % 10;
                        else if (k == 2) x = 2.5 + 0.02 * rnd.nextGaussian();
                        else x = 0.5 * k + 0.0005 * rnd.nextGaussian();
                        v[j] = (int) (x * 1e6);
                    }
                    e.emit(b + 0x20 + f, i32s(v[0], v[1]));
                }
            }
            if (due("st", now, 0.1)) {
                counter = (counter + 1) & 0xFF;
                int found = fmt == 6 ? 0xFF : (1 << nao) - 1;
                e.emit(b + 0x10, new byte[] {(byte) (to ? 1 : 0), (byte) found, 0, 0, (byte) node, (byte) fmt, (byte) (fmt == 6 ? 45 : 0), (byte) counter});
                e.emit(b + 0x11, i16s(out[0], out[1], out[2], out[3]));
                if (fmt == 5) e.emit(b + 0x12, i16s(out[4], out[5], out[6], out[7]));
            }
            if (due("cfg", now, 1.0)) {
                if (fmt == 6) e.emit(b + 0x13, new byte[] {(byte) ranges[0], (byte) ranges[1], (byte) ranges[2], (byte) ranges[3], (byte) rate, (byte) timeout, (byte) (timeout >> 8), 0});
                else { byte[] r = new byte[8]; for (int k = 0; k < 8; k++) r[k] = (byte) ranges[k]; e.emit(b + 0x13, r); }
            }
        }
        @Override void rx(double now, int id, byte[] d, Emit e) {
            int b = node << 8;
            if (id == 0x7F0 && d.length >= 1 && d[0] == 1) {
                byte[] r = new byte[8]; r[0] = (byte) node; r[1] = (byte) fmt; System.arraycopy(uid, 0, r, 2, 6); e.emit(0x7F1, r);
            } else if (id == 0x7F0 && d.length == 8 && d[0] == 2 && java.util.Arrays.equals(java.util.Arrays.copyOfRange(d, 1, 7), uid) && d[7] >= 1 && d[7] <= 7) {
                node = d[7];
            } else if ((id == b || id == b + 1) && d.length == 8 && (id - b) * 4 < nao) {
                for (int j = 0; j < 4; j++) sp[4 * (id - b) + j] = (short) ((d[2 * j] & 0xFF) | (d[2 * j + 1] << 8));
                lastSp = now;
            } else if (id == b + 2) { for (int k = 0; k < Math.min(nao, d.length); k++) ranges[k] = d[k] & 0xFF; }
            else if (id == b + 3 && d.length == 2) timeout = (d[0] & 0xFF) | (d[1] & 0xFF) << 8;
            else if (id == b + 4 && d.length == 1 && fmt == 6) rate = d[0];
        }
    }

    static final class SimTC extends SimNode {
        final int node; int[] types = new int[16];
        SimTC(int node) { this.node = node; }
        @Override void tick(double now, Emit e) {
            int b = node << 8;
            if (due("t", now, 0.1)) {
                for (int f = 0; f < 8; f++) {
                    int[] v = new int[2];
                    for (int j = 0; j < 2; j++) {
                        int k = 2 * f + j;
                        if (k == 15 || types[k] == 15) v[j] = Integer.MIN_VALUE;
                        else if (k == 0) v[j] = (int) ((22 + 0.05 * rnd.nextGaussian()) * 1000);
                        else if (k == 1) v[j] = (int) ((350 + 50 * Math.sin(2 * Math.PI * 0.05 * now)) * 1000);
                        else v[j] = (int) ((20 + k * 3 + 0.1 * rnd.nextGaussian()) * 1000);
                    }
                    e.emit(b + 0x10 + f, i32s(v[0], v[1]));
                }
                counter = (counter + 1) & 0xFF;
                e.emit(b + 1, new byte[] {0x20, (byte) 0xFF, (byte) 0xFF, 0, (byte) 0x80, 0, 4, (byte) counter});
            }
            if (due("cj", now, 0.5)) for (int f = 0; f < 4; f++) e.emit(b + 0x18 + f, i16s(2510, 2520, 2530, 2540));
            if (due("ty", now, 1.0)) {
                byte[] r = new byte[8];
                for (int k = 0; k < 16; k++) r[k / 2] |= (byte) (types[k] << (4 * (k % 2)));
                e.emit(b + 2, r);
            }
        }
        @Override void rx(double now, int id, byte[] d, Emit e) {
            if (id == node << 8 && d.length == 8) for (int k = 0; k < 16; k++) types[k] = ((d[k / 2] & 0xFF) >> (4 * (k % 2))) & 0xF;
        }
    }

    static final class SimADC extends SimNode {
        final int node;
        SimADC(int node) { this.node = node; }
        @Override void tick(double now, Emit e) {
            int b = node << 8;
            if (due("d", now, 0.04)) {
                for (int f = 0; f < 16; f++) {
                    int[] v = new int[2];
                    for (int j = 0; j < 2; j++) {
                        int k = 2 * f + j;
                        v[j] = k >= 28 ? Integer.MIN_VALUE : (int) ((1 + 0.25 * k + 0.5 * Math.sin(2 * Math.PI * 0.1 * now + k)) * 1e6);
                    }
                    e.emit(b + 0x10 + f, i32s(v[0], v[1]));
                }
            }
            if (due("st", now, 0.1)) { counter = (counter + 1) & 0xFF; e.emit(b + 1, new byte[] {0x10, 2, 0x7F, 0, 25, 0, 2, (byte) counter}); }
        }
    }

    static final class SimRelay extends SimNode {
        final int node; int state, ic; boolean tripped = true; double last = -1e9;
        SimRelay(int node) { this.node = node; }
        void status(Emit e) { e.emit((node << 8) + 1, new byte[] {(byte) state, (byte) (state >> 8), (byte) (tripped ? 1 : 0), 0, 0, (byte) counter}); counter = (counter + 1) & 0xFF; }
        @Override void tick(double now, Emit e) {
            if (!tripped && now - last > 0.5) { state = 0; tripped = true; status(e); }
            if (due("st", now, 0.1)) status(e);
            if (due("id", now, 1.0)) { e.emit((node << 8) + 8, new byte[] {1, 1, 16, 0, 0, 0, 0, (byte) ic}); ic = (ic + 1) & 0xFF; }
        }
        @Override void rx(double now, int id, byte[] d, Emit e) {
            if (id == node << 8 && d.length >= 4) {
                int mask = (d[0] & 0xFF) | (d[1] & 0xFF) << 8, val = (d[2] & 0xFF) | (d[3] & 0xFF) << 8;
                state = (state & ~mask) | (val & mask); last = now; tripped = false; status(e);
            }
        }
    }

    /** I/O node Rev A: same frames as its main.py (format 1). */
    static final class SimIO extends SimNode {
        final int node; int state, ma = 0x0003, tripped, di, diChanges, dc; boolean relayFs = true, aoFs = true; double lastRelay = -1e9, lastAo = -1e9;
        final byte[] uid = {(byte) 0xE6, 0x61, 0x1C, 0x2A, 0x0B, 0x77};
        SimIO(int node) { this.node = node; }
        void status(Emit e) {
            int b = node << 8;
            int flags = (relayFs ? 1 : 0) | (aoFs ? 0x40 : 0);
            e.emit(b + 1, new byte[] {(byte) flags, (byte) state, (byte) (state >> 8), (byte) 0xFF, 0, 100, 1, (byte) counter});
            e.emit(b + 5, new byte[] {(byte) ma, (byte) (ma >> 8), (byte) tripped, (byte) (tripped >> 8)});
            counter = (counter + 1) & 0xFF;
        }
        @Override void tick(double now, Emit e) {
            int b = node << 8;
            if (!relayFs && now - lastRelay > 0.5) { relayFs = true; state = 0; status(e); }
            if (!aoFs && now - lastAo > 0.5) { aoFs = true; status(e); }
            if (due("st", now, 0.1)) status(e);
            int ndi = (int) (now / 2) % 2 == 0 ? 0x0005 : 0x0102;        // a few inputs toggling every 2 s
            if (ndi != di) { di = ndi; diChanges++; next.put("di", 0.0); }
            if (due("di", now, 0.05)) { e.emit(b + 4, new byte[] {(byte) di, (byte) (di >> 8), (byte) diChanges, (byte) (diChanges >> 8), (byte) dc}); dc = (dc + 1) & 0xFF; }
            if (due("ai", now, 0.05)) {
                for (int f = 0; f < 8; f++) {
                    int[] v = new int[2];
                    for (int j = 0; j < 2; j++) {
                        int k = 2 * f + j; double x;
                        if ((ma >> k & 1) != 0) x = 12 + 6 * Math.sin(2 * Math.PI * 0.1 * now + k);      // mA
                        else if (k == 2) x = 5 + 4.5 * Math.sin(2 * Math.PI * 0.2 * now);
                        else x = 0.6 * k + 0.002 * rnd.nextGaussian();
                        v[j] = (int) (x * 1e6);
                    }
                    e.emit(b + 0x10 + f, i32s(v[0], v[1]));
                }
            }
        }
        @Override void rx(double now, int id, byte[] d, Emit e) {
            int b = node << 8;
            if (id == 0x7F0 && d.length >= 1 && d[0] == 1) {
                byte[] r = new byte[8]; r[0] = (byte) node; r[1] = 1; System.arraycopy(uid, 0, r, 2, 6); e.emit(0x7F1, r);
            } else if (id == b && d.length >= 4) {
                int mask = (d[0] & 0xFF) | (d[1] & 0xFF) << 8, val = (d[2] & 0xFF) | (d[3] & 0xFF) << 8;
                state = (state & ~mask) | (val & mask); lastRelay = now; relayFs = false; status(e);
            } else if (id == b + 2 && d.length >= 2) {
                lastAo = now; if (aoFs) { aoFs = false; status(e); }
            } else if (id == b + 3 && d.length >= 2) {
                ma = (d[0] & 0xFF) | (d[1] & 0xFF) << 8;
                if (d.length >= 3 && (d[2] & 1) != 0) tripped = 0;
                status(e);
            }
        }
    }

    static final class SimUnknown extends SimNode {
        @Override void tick(double now, Emit e) {
            if (due("x", now, 0.5)) { counter = (counter + 1) & 0xFF; e.emit(0x555, new byte[] {0x0F, 0, 0, 0, 0, 0, 0, (byte) counter}); }
        }
    }

    public static Queue<Frame> newQueue() { return new ConcurrentLinkedQueue<>(); }
}
