package atlas.canbench;

import atlas.canbench.Devices.Channel;
import atlas.canbench.Devices.Device;
import atlas.canbench.Links.Frame;
import atlas.canbench.Links.Link;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeSet;

/** Keeps the list of nodes, routes received frames to them, finds new nodes, and holds the settings. */
public final class Manager {
    static final long T0 = System.nanoTime();
    public static double now() { return (System.nanoTime() - T0) / 1e9; }

    public final List<Device> devices = new ArrayList<>();
    public final Config cfg;
    public volatile Link link;
    public final Map<Long, IdRec> ids = new HashMap<>();
    public long errFrames, rxTotal;
    public String lastError = "";
    private final Map<String, double[]> cand = new HashMap<>();
    private final List<Runnable> listeners = new ArrayList<>();

    public static final class IdRec { public long count; public byte[] data; public double last; public String owner; public long rc; public double rate; public boolean ext; public int id; }

    public Manager(Config cfg) {
        this.cfg = cfg;
        parseDevices();
    }

    /** After a config file was opened: rebuild the node list from the settings and tell the tabs. */
    public void reloadFromConfig() {
        devices.clear(); cand.clear(); parseDevices();
        for (Runnable r : listeners) r.run();
    }

    private void parseDevices() {
        for (String s : cfg.get("devices", "").split(";")) {
            String[] f = s.split(":", -1);
            if (f.length < 4) continue;
            try {
                Device d = Devices.create(f[0], Integer.parseInt(f[1]), f[2].isEmpty() ? null : HexFormat.of().parseHex(f[2]));
                if (d != null) { d.use = !"0".equals(f[3]); devices.add(d); }
            } catch (RuntimeException ignored) {}
        }
    }

    public void onDevicesChanged(Runnable r) { listeners.add(r); }
    void changed() { saveDevices(); for (Runnable r : listeners) r.run(); }

    public void saveDevices() {
        StringBuilder s = new StringBuilder();
        for (Device d : devices) {
            if (s.length() > 0) s.append(';');
            s.append(d.type()).append(':').append(d.node).append(':').append(d.uid == null ? "" : HexFormat.of().formatHex(d.uid)).append(':').append(d.use ? 1 : 0);
        }
        cfg.set("devices", s.toString());
    }

    // ------------------------------------------------------------------ channel settings
    public String chName(Channel c) { String n = cfg.get("ch." + c.key() + ".name", ""); return n.isEmpty() ? c.key() : n; }
    public boolean chRenamed(Channel c) { return !cfg.get("ch." + c.key() + ".name", "").isEmpty(); }
    public String chUnit(Channel c) { String u = cfg.get("ch." + c.key() + ".unit", ""); return u.isEmpty() ? c.unit : u; }
    public double chGain(Channel c) { return cfg.getD("ch." + c.key() + ".gain", 1.0); }
    public double chOffset(Channel c) { return cfg.getD("ch." + c.key() + ".offset", 0.0); }
    public int chDecimals(Channel c) { return (int) cfg.getD("ch." + c.key() + ".decimals", c.decimals); }
    public Double chValue(Channel c) { return c.raw == null ? null : c.raw * chGain(c) + chOffset(c); }

    public String chText(Channel c) {
        if (c.fault != null && c.raw == null) return c.fault;
        if (c.digital) return c.raw == null ? "--" : (c.raw != 0 ? "ON" : "off");
        Double v = chValue(c);
        return v == null ? "--" : String.format("%." + chDecimals(c) + "f", v);
    }

    // ------------------------------------------------------------------ devices
    public Device find(String type, int node) {
        for (Device d : devices) if (d.type().equals(type) && d.node == node) return d;
        return null;
    }

    public Device addDevice(String type, int node, byte[] uid) {
        Device dev = find(type, node);
        if (dev == null && uid != null)
            for (Device d : devices) if (d.type().equals(type) && Arrays.equals(d.uid, uid)) { d.node = node; dev = d; break; }
        if (dev == null) {
            dev = Devices.create(type, node, uid);
            devices.add(dev);
            devices.sort((a, b) -> a.node != b.node ? a.node - b.node : a.type().compareTo(b.type()));
        }
        if (uid != null) dev.uid = uid;
        changed();
        return dev;
    }

    public void removeDevice(Device d) { devices.remove(d); changed(); }

    public List<Device> conflicts(Device dev) {
        List<Device> r = new ArrayList<>();
        for (Device d : devices) if (d != dev && d.node == dev.node) r.add(d);
        return r;
    }

    public List<Channel> usedChannels() {
        List<Channel> r = new ArrayList<>();
        for (Device d : devices) if (d.use) r.addAll(d.channels.values());
        return r;
    }

    public Channel channel(String key) {
        for (Device d : devices) if (d.use) for (Channel c : d.channels.values()) if (c.key().equals(key)) return c;
        return null;
    }

    // ------------------------------------------------------------------ bus
    public void send(int id, byte[] data) {
        Link l = link;
        if (l == null) return;
        try { l.send(id, data); } catch (Exception e) { errFrames++; lastError = String.valueOf(e.getMessage()); }
    }

    public void whois() { send(Devices.WHOIS_ID, new byte[] {1}); }

    public void setId(Device dev, int nw) {
        if (dev.uid == null || nw == dev.node) return;
        byte[] b = new byte[8]; b[0] = 2; System.arraycopy(dev.uid, 0, b, 1, 6); b[7] = (byte) nw;
        send(Devices.WHOIS_ID, b);
        devices.removeIf(d -> d != dev && d.type().equals(dev.type()) && d.node == nw);
        dev.node = nw; dev.lastSeen = 0;
        devices.sort((x, y) -> x.node != y.node ? x.node - y.node : x.type().compareTo(y.type()));
        changed();
    }

    public void process(List<Frame> frames) {
        boolean layout = false;
        for (Frame f : frames) {
            rxTotal++;
            if (f.err() || f.id() < 0) {
                errFrames++;
                if (f.data() != null && f.data().length > 0) lastError = new String(f.data());
                continue;
            }
            String owner = dispatch(f.t(), f.id(), f.data(), f.ext());
            long k = ((long) f.id() << 1) | (f.ext() ? 1 : 0);
            IdRec r = ids.get(k);
            if (r == null) { r = new IdRec(); r.id = f.id(); r.ext = f.ext(); ids.put(k, r); }
            r.count++; r.rc++; r.data = f.data(); r.last = f.t(); r.owner = owner;
        }
        for (Device d : devices) if (d.layoutChanged) { d.layoutChanged = false; layout = true; }
        if (layout) changed();
    }

    String dispatch(double t, int cid, byte[] d, boolean ext) {
        if (ext) return "";
        if (cid == Devices.REPLY_ID && d.length == 8) {
            String type = Devices.typeForFormat(d[1] & 0xFF);
            int node = d[0] & 0xFF;
            if (type != null && node >= 1 && node <= 7) {
                byte[] uid = Arrays.copyOfRange(d, 2, 8);
                Device dev = find(type, node);
                if (dev == null) dev = addDevice(type, node, uid);
                dev.uid = uid; dev.lastSeen = t;
                Device fdev = dev;
                if (devices.removeIf(x -> x != fdev && Arrays.equals(x.uid, uid))) changed(); else saveDevices();
            }
            return "who's-there reply";
        }
        if (cid == Devices.WHOIS_ID) return "config";
        int node = cid >> 8, off = cid & 0xFF;
        for (Device dev : devices)
            if (dev.node == node && dev.handle(off, d, t)) { dev.lastSeen = t; dev.frames++; return dev.key(); }
        if (node < 1 || node > 7) return "";
        // a board announcing itself (IDENTITY at BASE+8)
        if (off == 0x08 && d.length == 8 && d[0] == 1) {
            Device dev = addDevice(Devices.typeFromIdentity(d), node, null);
            dev.handle(off, d, t); dev.lastSeen = t;
            return dev.key();
        }
        // a new node found from its status frame (3 frames with a changing counter)
        String type = null;
        if (off == 0x01 && d.length == 8 && ((d[6] & 0xFF) == 1 || (d[6] & 0xFF) == 2 || (d[6] & 0xFF) == 4)) type = Devices.typeForFormat(d[6] & 0xFF);
        else if (off == 0x01 && d.length == 6) type = "DO";
        else if (off == 0x10 && d.length == 8 && ((d[5] & 0xFF) == 5 || (d[5] & 0xFF) == 6) && (d[4] & 0xFF) == node) type = Devices.typeForFormat(d[5] & 0xFF);
        if (type != null) {
            String k = type + node; double[] c = cand.get(k); int cnt = d[d.length - 1] & 0xFF;
            if (c == null || t - c[1] > 1.0) c = new double[] {0, t, cnt};
            if (cnt != (int) c[2] || c[0] == 0) c[0]++;
            c[1] = t; c[2] = cnt; cand.put(k, c);
            if (c[0] >= 3) {
                cand.remove(k);
                Device dev = addDevice(type, node, null);
                dev.handle(off, d, t); dev.lastSeen = t;
                return dev.key();
            }
        }
        return "";
    }

    public void tickRates(double dt) { for (IdRec r : ids.values()) { r.rate = r.rc / dt; r.rc = 0; } }

    public void periodic(double now) {
        if (link == null) return;
        for (Device d : devices) if (d.use) d.periodic(now, this::send);
    }

    /** Node numbers with recent frames that nobody claimed. */
    public TreeSet<Integer> unknownNodes(double now) {
        TreeSet<Integer> s = new TreeSet<>();
        for (IdRec r : ids.values())
            if (!r.ext && (r.owner == null || r.owner.isEmpty()) && now - r.last < 3 && r.id != Devices.WHOIS_ID && r.id != Devices.REPLY_ID) s.add(r.id >> 8);
        return s;
    }

    // ============================================================================================ settings file
    public static final class Config {
        final Properties p = new Properties(); final Path path;

        public Config(Path path) {
            this.path = path;
            if (path != null && Files.exists(path)) try (InputStream in = Files.newInputStream(path)) { p.load(in); } catch (IOException ignored) {}
        }

        public String get(String k, String def) { return p.getProperty(k, def); }
        public double getD(String k, double def) { try { return Double.parseDouble(p.getProperty(k, "" + def)); } catch (NumberFormatException e) { return def; } }
        public void set(String k, String v) { if (v == null || v.isEmpty()) p.remove(k); else p.setProperty(k, v); }
        public void set(String k, double v) { p.setProperty(k, String.valueOf(v)); }

        public List<String> list(String k) {
            List<String> r = new ArrayList<>();
            for (String s : get(k, "").split(",")) if (!s.isBlank()) r.add(s.trim());
            return r;
        }
        public void setList(String k, List<String> v) { set(k, String.join(",", v)); }

        public void save() {
            if (path == null) return;
            try (OutputStream out = Files.newOutputStream(path)) { p.store(out, "ATLAS CAN Bench settings"); } catch (IOException e) { System.err.println("could not save settings: " + e); }
        }

        /** Write every setting (nodes, channel names / units / scaling, graphs, adapter) to a file of your choice. */
        public void saveTo(Path f) throws IOException {
            try (OutputStream out = Files.newOutputStream(f)) { p.store(out, "ATLAS CAN Bench configuration"); }
        }

        /** Replace the settings with a saved file. The window size and position stay as they are. */
        public void loadFrom(Path f) throws IOException {
            Properties n = new Properties();
            try (InputStream in = Files.newInputStream(f)) { n.load(in); }
            if (!n.containsKey("devices") && n.stringPropertyNames().stream().noneMatch(k -> k.startsWith("ch.")))
                throw new IOException("this is not a CAN Bench configuration file");
            Properties keep = new Properties();
            for (String k : p.stringPropertyNames()) if (k.startsWith("win.")) keep.setProperty(k, p.getProperty(k));
            p.clear(); p.putAll(n);
            for (String k : n.stringPropertyNames()) if (k.startsWith("win.")) p.remove(k);
            p.putAll(keep);
        }
    }
}
