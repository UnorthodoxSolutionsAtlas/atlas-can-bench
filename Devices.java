package atlas.canbench;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Channel data and the board decoders. All IDs: 11-bit, BASE = node x 0x100, little-endian payloads. */
public final class Devices {
    private Devices() {}

    public static final int NO_DATA32 = Integer.MIN_VALUE;
    public static final int NO_DATA16 = Short.MIN_VALUE;
    public static final double ONLINE_S = 1.5;
    public static final double STALE_S = 2.0;
    public static final int RING_N = 20000;
    public static final int WHOIS_ID = 0x7F0, REPLY_ID = 0x7F1;

    static int i32(byte[] d, int o) { return ByteBuffer.wrap(d, o, 4).order(ByteOrder.LITTLE_ENDIAN).getInt(); }
    static int i16(byte[] d, int o) { return ByteBuffer.wrap(d, o, 2).order(ByteOrder.LITTLE_ENDIAN).getShort(); }
    static int u16(byte[] d, int o) { return (d[o] & 0xFF) | (d[o + 1] & 0xFF) << 8; }
    static int u8(byte[] d, int o) { return d[o] & 0xFF; }

    public static String hex(byte[] b, String sep) {
        if (b == null) return "";
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < b.length; i++) { if (i > 0) s.append(sep); s.append(String.format("%02X", b[i] & 0xFF)); }
        return s.toString();
    }

    // ============================================================================================ history
    /** Fixed-size history of (time, value) for one channel. NaN = no data. */
    public static final class Ring {
        final double[] t = new double[RING_N], v = new double[RING_N];
        int i; boolean full;

        synchronized void add(double tt, double vv) {
            t[i] = tt; v[i] = vv;
            if (++i == RING_N) { i = 0; full = true; }
        }

        /** Copies the points newer than t0 into out[0] (times) and out[1] (values). */
        public synchronized double[][] since(double t0) {
            int n = full ? RING_N : i;
            double[] tt = new double[n], vv = new double[n];
            if (full) {
                System.arraycopy(t, i, tt, 0, RING_N - i); System.arraycopy(t, 0, tt, RING_N - i, i);
                System.arraycopy(v, i, vv, 0, RING_N - i); System.arraycopy(v, 0, vv, RING_N - i, i);
            } else {
                System.arraycopy(t, 0, tt, 0, n); System.arraycopy(v, 0, vv, 0, n);
            }
            int k = Arrays.binarySearch(tt, t0);
            if (k < 0) k = -k - 1;
            return new double[][] {Arrays.copyOfRange(tt, k, n), Arrays.copyOfRange(vv, k, n)};
        }
    }

    /** One measured or output value. raw = value in the board's unit; shown = raw x gain + offset. */
    public static final class Channel {
        public final Device dev; public final String cid; public String unit; public final String kind; public final int decimals;
        public Double raw; public double t; public String fault; public Ring ring; public boolean digital;

        Channel(Device dev, String cid, String unit, String kind, int decimals) {
            this.dev = dev; this.cid = cid; this.unit = unit; this.kind = kind; this.decimals = decimals;
        }

        public String key() { return dev.key() + "." + cid; }

        void set(Double v, double tt, String why) {
            raw = v; t = tt; fault = why;
            if (ring == null) ring = new Ring();
            ring.add(tt, v == null ? Double.NaN : v);
        }
        void set(double v, double tt) { set(v, tt, null); }
    }

    public record Msg(String text, int level) {}     // level 0 info, 1 warning, 2 error

    // ============================================================================================ base device
    public abstract static class Device {
        public int node; public byte[] uid; public boolean use = true;
        public double lastSeen; public long frames;
        public int flags, tec, counter = -1;
        public final Map<String, Channel> channels = new LinkedHashMap<>();
        public boolean layoutChanged;

        Device(int node, byte[] uid) { this.node = node; this.uid = uid; build(); }

        public abstract String type();
        public abstract String title();
        public String idFrom() { return "DIP switch"; }
        public boolean hasUid() { return false; }
        public String key() { return type() + node; }
        public int base() { return node << 8; }
        public boolean online(double now) { return now - lastSeen < ONLINE_S; }

        void add(String cid, String unit, String kind, int dec) { channels.put(cid, new Channel(this, cid, unit, kind, dec)); }
        Channel ch(String cid) { return channels.get(cid); }

        abstract void build();
        abstract boolean handle(int off, byte[] d, double t);
        public List<Msg> messages() { return new ArrayList<>(); }
        void periodic(double now, Sender send) {}

        List<Msg> canFlagMsgs(int fl, int tecv) {
            List<Msg> m = new ArrayList<>();
            if ((fl & 0x02) != 0) m.add(new Msg("CAN error-passive (TEC " + tecv + "): frames not acknowledged - check wiring / termination", 2));
            if ((fl & 0x04) != 0) m.add(new Msg("CAN bus-off (TEC " + tecv + ")", 2));
            return m;
        }
    }

    public interface Sender { void send(int id, byte[] data); }

    // ============================================================================================ ranges
    public record Range(String name, String unit, double lo, double hi) {}
    public static final Map<Integer, Range> RANGES = new LinkedHashMap<>();
    static {
        RANGES.put(0, new Range("off", "V", 0, 0));
        RANGES.put(1, new Range("0-10 V", "V", 0, 10));
        RANGES.put(2, new Range("±10 V", "V", -10, 10));
        RANGES.put(3, new Range("0-12 V", "V", 0, 12));
        RANGES.put(4, new Range("±12 V", "V", -12, 12));
        RANGES.put(5, new Range("0-20 mA", "mA", 0, 20));
        RANGES.put(6, new Range("4-20 mA", "mA", 4, 20));
        RANGES.put(7, new Range("0-24 mA", "mA", 0, 24));
    }
    public static final String[] ADC_RATES = {"20 SPS (lowest noise)", "90 SPS", "330 SPS", "1000 SPS (fastest)"};
    public static final String[] TC_TYPES = {"K", "J", "T", "N", "S", "E", "B", "R"};

    // ============================================================================================ analog outputs (AIO + DAC)
    public abstract static class AONode extends Device {
        public Integer[] ranges; public Integer timeout;
        public boolean drive; public double[] setpoints; double lastSp;

        AONode(int node, byte[] uid) { super(node, uid); }
        abstract int nao();
        @Override public boolean hasUid() { return true; }
        @Override public String idFrom() { return "flash (set over CAN)"; }

        void buildAO() {
            ranges = new Integer[nao()]; setpoints = new double[nao()];
            for (int k = 0; k < nao(); k++) add("AO" + (k + 1), "V", "out", 3);
        }

        String rangeUnit(int k) { return ranges[k] == null ? "V" : RANGES.getOrDefault(ranges[k], RANGES.get(1)).unit(); }

        void readback(int first, byte[] d, double t) {
            for (int j = 0; j < 4; j++) {
                int k = first + j;
                if (k >= nao()) break;
                Channel c = ch("AO" + (k + 1)); c.unit = rangeUnit(k);
                c.set(i16(d, 2 * j) / 1000.0, t);
            }
        }

        public abstract void sendRanges(Sender s, int[] r);
        public void sendTimeout(Sender s, int ms) { s.send(base() + 3, new byte[] {(byte) ms, (byte) (ms >> 8)}); }

        @Override void periodic(double now, Sender send) {
            if (!drive || now - lastSp < 0.05) return;
            lastSp = now;
            int[] raw = new int[nao()];
            for (int k = 0; k < nao(); k++) {
                Range r = RANGES.getOrDefault(ranges[k] == null ? 0 : ranges[k], RANGES.get(0));
                double v = Math.max(r.lo(), Math.min(r.hi(), setpoints[k]));
                raw[k] = (int) Math.round(v * 1000);         // mV or uA
            }
            for (int f = 0; f < nao() / 4; f++) {
                byte[] b = new byte[8];
                for (int j = 0; j < 4; j++) { b[2 * j] = (byte) raw[4 * f + j]; b[2 * j + 1] = (byte) (raw[4 * f + j] >> 8); }
                send.send(base() + f, b);
            }
        }
    }

    public static final class AIONode extends AONode {
        public Integer rate; public int scans, faults, found;
        AIONode(int node, byte[] uid) { super(node, uid); }
        @Override public String type() { return "AIO"; }
        @Override public String title() { return "Analog I/O node (16 AI + 4 AO)"; }
        @Override int nao() { return 4; }
        @Override void build() { for (int k = 0; k < 16; k++) add("AI" + (k + 1), "V", "in", 4); buildAO(); }

        @Override boolean handle(int off, byte[] d, double t) {
            if (off == 0x10 && d.length == 8 && u8(d, 5) == 6) {
                flags = u8(d, 0); found = u8(d, 1); faults = u8(d, 2); tec = u8(d, 3); scans = u8(d, 6); counter = u8(d, 7);
                return true;
            }
            if (off == 0x11 && d.length == 8) { readback(0, d, t); return true; }
            if (off == 0x13 && d.length >= 7) {
                for (int k = 0; k < 4; k++) ranges[k] = u8(d, k);
                rate = u8(d, 4); timeout = u16(d, 5); return true;
            }
            if (off >= 0x20 && off <= 0x27 && d.length == 8) {
                int k = 2 * (off - 0x20);
                for (int j = 0; j < 2; j++) {
                    int v = i32(d, 4 * j), n = k + j;
                    Channel c = ch("AI" + (n + 1));
                    if (v == NO_DATA32) c.set(null, t, ((found >> (4 + n / 4)) & 1) == 0 ? "ADC missing" : "read failed");
                    else c.set(v / 1e6, t);
                }
                return true;
            }
            return false;
        }

        @Override public List<Msg> messages() {
            List<Msg> m = new ArrayList<>();
            if ((flags & 1) != 0) m.add(new Msg("Setpoint timeout - outputs at safe values (no SETPOINT frame)", 1));
            m.addAll(canFlagMsgs(flags, tec));
            if ((flags & 8) != 0) m.add(new Msg("DAC I2C write failed", 2));
            for (int k = 0; k < 4; k++) if ((faults >> k & 1) != 0) m.add(new Msg("DAC FAULT on AO" + (k + 1) + " (open current loop / overloaded output)", 2));
            for (int c = 0; c < 4; c++) if ((faults >> (4 + c) & 1) != 0) m.add(new Msg("ADC read failed on AI" + (4 * c + 1) + "-AI" + (4 * c + 4), 2));
            for (int k = 0; k < 4; k++) if ((found >> k & 1) == 0) m.add(new Msg("AO" + (k + 1) + " DAC not found", 2));
            for (int c = 0; c < 4; c++) if ((found >> (4 + c) & 1) == 0) m.add(new Msg("ADC for AI" + (4 * c + 1) + "-AI" + (4 * c + 4) + " not found", 2));
            m.add(new Msg(scans + " full scans/s", 0));
            return m;
        }

        @Override public void sendRanges(Sender s, int[] r) { byte[] b = new byte[4]; for (int k = 0; k < 4; k++) b[k] = (byte) r[k]; s.send(base() + 2, b); }
        public void sendRate(Sender s, int code) { s.send(base() + 4, new byte[] {(byte) code}); }
    }

    public static final class DACNode extends AONode {
        public int faults, found;
        DACNode(int node, byte[] uid) { super(node, uid); }
        @Override public String type() { return "DAC"; }
        @Override public String title() { return "Analog output node (8 AO)"; }
        @Override int nao() { return 8; }
        @Override void build() { buildAO(); }

        @Override boolean handle(int off, byte[] d, double t) {
            if (off == 0x10 && d.length == 8 && u8(d, 5) == 5) {
                flags = u8(d, 0); found = u8(d, 1); faults = u8(d, 2); tec = u8(d, 3); counter = u8(d, 7); return true;
            }
            if ((off == 0x11 || off == 0x12) && d.length == 8) { readback(4 * (off - 0x11), d, t); return true; }
            if (off == 0x13 && d.length == 8) { for (int k = 0; k < 8; k++) ranges[k] = u8(d, k); return true; }
            return false;
        }

        @Override public List<Msg> messages() {
            List<Msg> m = new ArrayList<>();
            if ((flags & 1) != 0) m.add(new Msg("Setpoint timeout - outputs at safe values (no SETPOINT frame)", 1));
            m.addAll(canFlagMsgs(flags, tec));
            if ((flags & 8) != 0) m.add(new Msg("DAC I2C write failed", 2));
            for (int k = 0; k < 8; k++) {
                if ((faults >> k & 1) != 0) m.add(new Msg("DAC FAULT on AO" + (k + 1) + " (open current loop / overloaded output)", 2));
                if ((found >> k & 1) == 0) m.add(new Msg("AO" + (k + 1) + " DAC not found", 2));
            }
            return m;
        }

        @Override public void sendRanges(Sender s, int[] r) { byte[] b = new byte[8]; for (int k = 0; k < 8; k++) b[k] = (byte) r[k]; s.send(base() + 2, b); }
    }

    // ============================================================================================ thermocouples
    public static final class TCNode extends Device {
        public Integer[] types; public int found, faults;
        TCNode(int node, byte[] uid) { super(node, uid); }
        @Override public String type() { return "TC"; }
        @Override public String title() { return "Thermocouple node (16 TC)"; }
        @Override void build() {
            types = new Integer[16];
            for (int k = 0; k < 16; k++) add("TC" + (k + 1), "°C", "in", 2);
            for (int k = 0; k < 16; k++) add("CJ" + (k + 1), "°C", "diag", 2);
        }

        @Override boolean handle(int off, byte[] d, double t) {
            if (off == 0x01 && d.length == 8 && u8(d, 6) == 4) {
                flags = u8(d, 0); found = u16(d, 1); faults = u16(d, 3); tec = u8(d, 5); counter = u8(d, 7); return true;
            }
            if (off == 0x02 && d.length == 8) { for (int k = 0; k < 16; k++) types[k] = (u8(d, k / 2) >> (4 * (k % 2))) & 0xF; return true; }
            if (off >= 0x10 && off <= 0x17 && d.length == 8) {
                int k = 2 * (off - 0x10);
                for (int j = 0; j < 2; j++) {
                    int v = i32(d, 4 * j), n = k + j;
                    Channel c = ch("TC" + (n + 1));
                    if (v == NO_DATA32) c.set(null, t, types[n] != null && types[n] == 15 ? "OFF" : ((faults >> n & 1) != 0 ? "OPEN" : "no data"));
                    else c.set(v / 1000.0, t);
                }
                return true;
            }
            if (off >= 0x18 && off <= 0x1B && d.length == 8) {
                int k = 4 * (off - 0x18);
                for (int j = 0; j < 4; j++) {
                    int v = i16(d, 2 * j);
                    ch("CJ" + (k + j + 1)).set(v == NO_DATA16 ? null : v / 100.0, t, null);
                }
                return true;
            }
            return false;
        }

        @Override public List<Msg> messages() {
            List<Msg> m = canFlagMsgs(flags, tec);
            if ((flags & 0x10) != 0) m.add(new Msg("I2C read fault", 2));
            for (int k = 0; k < 16; k++) {
                if ((found >> k & 1) == 0) m.add(new Msg("TC" + (k + 1) + " chip not found", 2));
                else if ((faults >> k & 1) != 0 && (types[k] == null || types[k] != 15)) m.add(new Msg("TC" + (k + 1) + " open / out of range", 1));
            }
            return m;
        }

        public void sendTypes(Sender s, int[] ty) {
            byte[] b = new byte[8];
            for (int k = 0; k < 16; k++) b[k / 2] |= (byte) ((ty[k] & 0xF) << (4 * (k % 2)));
            s.send(base(), b);
        }
    }

    // ============================================================================================ 32-input ADC Rev B
    public static final class ADCNode extends Device {
        public Integer rate; public int found, failed, scans;
        ADCNode(int node, byte[] uid) { super(node, uid); }
        @Override public String type() { return "ADC"; }
        @Override public String title() { return "Analog input node Rev B (32 AI)"; }
        @Override void build() { for (int k = 0; k < 32; k++) add("AI" + (k + 1), "V", "in", 4); }

        @Override boolean handle(int off, byte[] d, double t) {
            if (off == 0x01 && d.length == 8 && u8(d, 6) == 2) {
                flags = u8(d, 0); rate = u8(d, 1); found = u8(d, 2); failed = u8(d, 3); scans = u8(d, 4); tec = u8(d, 5); counter = u8(d, 7);
                return true;
            }
            if (off >= 0x10 && off <= 0x1F && d.length == 8) {
                int k = 2 * (off - 0x10);
                for (int j = 0; j < 2; j++) {
                    int v = i32(d, 4 * j), n = k + j;
                    Channel c = ch("AI" + (n + 1));
                    if (v == NO_DATA32) c.set(null, t, ((found >> (n / 4)) & 1) == 0 ? "ADC missing" : "read failed");
                    else c.set(v / 1e6, t);
                }
                return true;
            }
            return false;
        }

        @Override public List<Msg> messages() {
            List<Msg> m = canFlagMsgs(flags, tec);
            if ((flags & 0x10) != 0) m.add(new Msg("ADC I2C fault since last status", 2));
            for (int c = 0; c < 8; c++) {
                if ((found >> c & 1) == 0) m.add(new Msg("ADC for AI" + (4 * c + 1) + "-AI" + (4 * c + 4) + " not found", 2));
                else if ((failed >> c & 1) != 0) m.add(new Msg("Read failed on AI" + (4 * c + 1) + "-AI" + (4 * c + 4), 2));
            }
            if (rate != null && rate < 4) m.add(new Msg("Data rate " + ADC_RATES[rate] + " (set in the firmware)", 0));
            m.add(new Msg(scans + " full scans/s", 0));
            return m;
        }
    }

    // ============================================================================================ identity frame (BASE+8)
    /** IDENTITY at BASE+8 (DLC 8, 1 Hz): [format 1, fw, DO, DI, AI, AO, model, counter]. */
    static final class Identity {
        Integer fw, model; int[] counts; Integer last; double dupT = -1e9;

        void handle(byte[] d, double t) {
            fw = u8(d, 1); counts = new int[] {u8(d, 2), u8(d, 3), u8(d, 4), u8(d, 5)}; model = u8(d, 6);
            int c = u8(d, 7);
            if (last != null) { int step = (c - last) & 0xFF; if (step == 0 || step > 128) dupT = t; }   // two senders
            last = c;
        }

        List<Msg> msgs(int node, double now) {
            List<Msg> m = new ArrayList<>();
            if (now - dupT < 5.0) m.add(new Msg("Two boards are answering on node " + node + " (identity counter ran backwards) - check the DIP switches", 2));
            if (fw != null) m.add(new Msg(String.format("Firmware v%d, model %d, reports DO %d / DI %d / AI %d / AO %d",
                    fw, model, counts[0], counts[1], counts[2], counts[3]), 0));
            return m;
        }
    }

    /** Picks the board type from an identity frame: model 0 with only DO channels = relay node. */
    static String typeFromIdentity(byte[] d) {
        int dout = u8(d, 2), di = u8(d, 3), ai = u8(d, 4), ao = u8(d, 5), model = u8(d, 6);
        return (model == 0 && dout > 0 && di == 0 && ai == 0 && ao == 0) ? "DO" : "BOARD";
    }

    // ============================================================================================ relays
    /** Anything with 16 relay outputs driven by [mask lo, hi, state lo, hi] on BASE+0 (relay node, I/O node). */
    public interface RelayLike {
        int nout(); int relayState(); boolean relayDrive(); void relayDrive(boolean on); int relayCmd(); void relayCmd(int v);
    }

    /** Digital output node: command BASE+0 [mask lo, hi, state lo, hi], status BASE+1 (DLC 6), identity BASE+8. */
    public static final class RelayNode extends Device implements RelayLike {
        public final Identity ident = new Identity();
        public int nout = 16, state, rec; public boolean tripped = true, drive; public int cmd; double lastTx;
        RelayNode(int node, byte[] uid) { super(node, uid); }
        @Override public int nout() { return nout; }
        @Override public int relayState() { return state; }
        @Override public boolean relayDrive() { return drive; }
        @Override public void relayDrive(boolean on) { drive = on; }
        @Override public int relayCmd() { return cmd; }
        @Override public void relayCmd(int v) { cmd = v; }
        @Override public String type() { return "DO"; }
        @Override public String title() { return "Digital output node (relays)"; }
        @Override void build() {
            for (int k = 0; k < 16; k++) { add("DO" + (k + 1), "", "out", 0); ch("DO" + (k + 1)).digital = true; }
        }

        @Override boolean handle(int off, byte[] d, double t) {
            if (off == 0x01 && d.length == 6) {
                state = u16(d, 0); flags = u8(d, 2); tec = u8(d, 3); rec = u8(d, 4); counter = u8(d, 5);
                tripped = (flags & 1) != 0;
                for (int k = 0; k < nout; k++) ch("DO" + (k + 1)).set((double) (state >> k & 1), t);
                return true;
            }
            if (off == 0x08 && d.length == 8 && u8(d, 0) == 1) {
                ident.handle(d, t);
                int n = u8(d, 2);
                if (n > 0 && n <= 16 && n != nout) {
                    nout = n;
                    for (int k = n; k < 16; k++) channels.remove("DO" + (k + 1));
                    layoutChanged = true;
                }
                return true;
            }
            return false;
        }

        @Override public List<Msg> messages() {
            double now = Manager.now();
            List<Msg> m = ident.msgs(node, now);
            if ((flags & 1) != 0) m.add(new Msg("Failsafe: no command for 500 ms (or never commanded) - all relays off", 1));
            m.addAll(canFlagMsgs(flags, tec));
            if ((flags & 8) != 0) m.add(new Msg("Receive overflow since last status (commands may have been missed)", 1));
            StringBuilder on = new StringBuilder();
            for (int k = 0; k < nout; k++) if ((state >> k & 1) != 0) on.append(on.length() > 0 ? ", " : "").append("DO").append(k + 1);
            m.add(new Msg("Relays on: " + (on.length() > 0 ? on : "none"), 0));
            return m;
        }

        @Override void periodic(double now, Sender send) {
            if (drive && now - lastTx >= 0.1) {
                lastTx = now;
                send.send(base(), new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) cmd, (byte) (cmd >> 8)});
            }
        }
    }

    /** A board that announces itself on BASE+8 but whose frame layout this program doesn't know yet. */
    public static final class BoardNode extends Device {
        public final Identity ident = new Identity();
        BoardNode(int node, byte[] uid) { super(node, uid); }
        @Override public String type() { return "BOARD"; }
        @Override public String title() {
            if (ident.counts == null) return "Board (layout not known yet)";
            return String.format("Board DO%d DI%d AI%d AO%d, model %d (layout not known)",
                    ident.counts[0], ident.counts[1], ident.counts[2], ident.counts[3], ident.model);
        }
        @Override void build() {}
        @Override boolean handle(int off, byte[] d, double t) {
            if (off == 0x08 && d.length == 8 && u8(d, 0) == 1) { ident.handle(d, t); return true; }
            return false;
        }
        @Override public List<Msg> messages() {
            List<Msg> m = ident.msgs(node, Manager.now());
            m.add(new Msg("This program doesn't know this board's frames yet; its other IDs show in the Bus Monitor", 1));
            return m;
        }
    }

    // ============================================================================================ I/O node
    /** CAN I/O node Rev A: 16 AI (V or 4-20 mA per channel), 16 DI, 16 relay outputs, 4 AO.
     *  Atlas -> node: BASE+0 relays [mask, state] (same as the relay node), BASE+2 AO1-AO4 int16 mV / uA,
     *                 BASE+3 AI config [mA mask lo, hi, bit0 = clear trips] (saved in the node's flash).
     *  node -> Atlas: BASE+1 status (DLC 8, format 1), BASE+4 DI (DLC 5), BASE+5 AI modes (DLC 4),
     *                 BASE+0x10..0x17 AI data 2x int32 (V x 1e6 or mA x 1e6). Both outputs fail safe after 500 ms. */
    public static final class IONode extends Device implements RelayLike {
        public int state, found, scans, maMask, tripped, di, diChanges;
        public boolean drive, aoDrive; public int cmd; double lastTx, lastAo;
        public final double[] aoSet = new double[4];
        public final boolean[] aoMilliamps = {false, false, true, true};   // the firmware's default AO modes
        IONode(int node, byte[] uid) { super(node, uid); }
        @Override public String type() { return "IO"; }
        @Override public String title() { return "I/O node (16 AI, 16 DI, 16 DO, 4 AO)"; }
        @Override public int nout() { return 16; }
        @Override public int relayState() { return state; }
        @Override public boolean relayDrive() { return drive; }
        @Override public void relayDrive(boolean on) { drive = on; }
        @Override public int relayCmd() { return cmd; }
        @Override public void relayCmd(int v) { cmd = v; }

        @Override void build() {
            for (int k = 0; k < 16; k++) add("AI" + (k + 1), "V", "in", 4);
            for (int k = 0; k < 16; k++) { add("DI" + (k + 1), "", "in", 0); ch("DI" + (k + 1)).digital = true; }
            for (int k = 0; k < 16; k++) { add("DO" + (k + 1), "", "out", 0); ch("DO" + (k + 1)).digital = true; }
            for (int k = 0; k < 4; k++) add("AO" + (k + 1), k < 2 ? "V" : "mA", "out", 3);   // runs before the fields are set: firmware defaults
        }

        @Override boolean handle(int off, byte[] d, double t) {
            if (off == 0x01 && d.length == 8 && u8(d, 6) == 1) {
                flags = u8(d, 0); state = u16(d, 1); found = u8(d, 3); tec = u8(d, 4); scans = u8(d, 5); counter = u8(d, 7);
                for (int k = 0; k < 16; k++) ch("DO" + (k + 1)).set((double) (state >> k & 1), t);
                boolean aoSafe = (flags & 0x40) != 0;
                for (int k = 0; k < 4; k++) {
                    Channel c = ch("AO" + (k + 1)); c.unit = aoMilliamps[k] ? "mA" : "V";
                    if ((found >> k & 1) == 0) c.set(null, t, "not found");
                    else if (aoSafe) c.set(null, t, "SAFE");
                    else if (aoDrive) c.set(aoSet[k], t);        // driven by another program: value not reported
                }
                return true;
            }
            if (off == 0x04 && d.length == 5) {
                di = u16(d, 0); diChanges = u16(d, 2);
                for (int k = 0; k < 16; k++) ch("DI" + (k + 1)).set((double) (di >> k & 1), t);
                return true;
            }
            if (off == 0x05 && d.length == 4) { maMask = u16(d, 0); tripped = u16(d, 2); return true; }
            if (off >= 0x10 && off <= 0x17 && d.length == 8) {
                int k = 2 * (off - 0x10);
                for (int j = 0; j < 2; j++) {
                    int v = i32(d, 4 * j), n = k + j;
                    Channel c = ch("AI" + (n + 1));
                    c.unit = (maMask >> n & 1) != 0 ? "mA" : "V";
                    if (v == NO_DATA32) c.set(null, t, ((found >> (4 + n / 4)) & 1) == 0 ? "ADC missing" : "read failed");
                    else if ((tripped >> n & 1) != 0) c.set(v / 1e6, t, "TRIPPED");
                    else c.set(v / 1e6, t);
                }
                return true;
            }
            return false;
        }

        @Override public List<Msg> messages() {
            List<Msg> m = new ArrayList<>();
            if ((flags & 0x01) != 0) m.add(new Msg("Relay failsafe: no relay command for 500 ms (or never commanded) - all relays off", 1));
            if ((flags & 0x40) != 0) m.add(new Msg("AO failsafe: no setpoint for 500 ms (or never sent) - outputs at their safe values", 1));
            m.addAll(canFlagMsgs(flags, tec));
            if ((flags & 0x08) != 0) m.add(new Msg("Receive overflow since last status (commands may have been missed)", 1));
            if ((flags & 0x10) != 0) m.add(new Msg("DAC I2C write failed", 2));
            if ((flags & 0x20) != 0) m.add(new Msg("ADC I2C read failed", 2));
            if ((flags & 0x80) != 0) m.add(new Msg("V/mA expander not found - every AI stays in voltage mode", 2));
            for (int k = 0; k < 4; k++) if ((found >> k & 1) == 0) m.add(new Msg("AO" + (k + 1) + " DAC module not found", 2));
            for (int c = 0; c < 4; c++) if ((found >> (4 + c) & 1) == 0) m.add(new Msg("ADC for AI" + (4 * c + 1) + "-AI" + (4 * c + 4) + " not found", 2));
            if (tripped != 0) m.add(new Msg("Over 25 mA, switched back to voltage: " + list("AI", tripped) + " - fix the wiring, then Clear trips", 2));
            m.add(new Msg("Current (mA) mode: " + list("AI", maMask), 0));
            m.add(new Msg("Relays on: " + list("DO", state) + "   Inputs on: " + list("DI", di), 0));
            m.add(new Msg(scans + " full AI scans/s", 0));
            return m;
        }

        static String list(String p, int mask) {
            StringBuilder s = new StringBuilder();
            for (int k = 0; k < 16; k++) if ((mask >> k & 1) != 0) s.append(s.length() > 0 ? ", " : "").append(p).append(k + 1);
            return s.length() > 0 ? s.toString() : "none";
        }

        /** AI1-AI16 current-mode mask (bit set = 4-20 mA); clear = also clear tripped channels. */
        public void sendAiConfig(Sender s, int mask, boolean clear) {
            s.send(base() + 3, new byte[] {(byte) mask, (byte) (mask >> 8), (byte) (clear ? 1 : 0)});
        }

        @Override void periodic(double now, Sender send) {
            if (drive && now - lastTx >= 0.1) {
                lastTx = now;
                send.send(base(), new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) cmd, (byte) (cmd >> 8)});
            }
            if (aoDrive && now - lastAo >= 0.1) {
                lastAo = now;
                byte[] b = new byte[8];
                for (int k = 0; k < 4; k++) {
                    int v = (int) Math.round(Math.max(-32.767, Math.min(32.767, aoSet[k])) * 1000);   // mV or uA
                    b[2 * k] = (byte) v; b[2 * k + 1] = (byte) (v >> 8);
                }
                send.send(base() + 2, b);
            }
        }
    }

    // ============================================================================================ registry
    public static final String[] TYPES = {"IO", "AIO", "DAC", "TC", "ADC", "DO", "BOARD"};

    public static Device create(String type, int node, byte[] uid) {
        return switch (type) {
            case "AIO" -> new AIONode(node, uid);
            case "DAC" -> new DACNode(node, uid);
            case "TC" -> new TCNode(node, uid);
            case "ADC" -> new ADCNode(node, uid);
            case "DO" -> new RelayNode(node, uid);
            case "IO" -> new IONode(node, uid);
            case "BOARD" -> new BoardNode(node, uid);
            default -> null;
        };
    }

    /** Board type for a data-format byte (status / who's-there reply), or null. */
    static String typeForFormat(int fmt) {
        return switch (fmt) { case 6 -> "AIO"; case 5 -> "DAC"; case 4 -> "TC"; case 2 -> "ADC"; case 1 -> "IO"; default -> null; };
    }

    public static String titleOf(String type) { Device d = create(type, 1, null); return d == null ? type : d.title(); }
}
