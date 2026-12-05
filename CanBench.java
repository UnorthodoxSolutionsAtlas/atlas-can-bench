package atlas.canbench;

import atlas.canbench.Devices.Channel;
import atlas.canbench.Devices.Device;
import atlas.canbench.Links.Frame;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

/**
 * ATLAS CAN Bench - bench tool for the ATLAS CAN I/O nodes.
 *
 *   Hardware Manager  nodes found by their ID, which ones to use, node IDs, output ranges, ADC rate, TC types, relays,
 *                     and driving the outputs from this PC
 *   Multimeter        every channel of the nodes in use, live, with your own names, units and scaling
 *   Recorder          live graphs of the channels you tick, plus CSV logging
 *   Bus Monitor       every CAN ID on the bus with its data and rate; send frames by hand
 *
 * Adapters: PEAK PCAN-USB (PEAK's PCAN-Basic library, called directly - no extra jars), the RP2040 USB-CAN bridge
 * (can_bridge.py, slcan on a serial port), or the built-in simulator.  Needs Java 22 or newer (Atlas uses 25).
 * Run:  java --enable-native-access=ALL-UNNAMED -jar AtlasCanBench.jar      (add --sim to start in the simulator)
 */
public final class CanBench extends JFrame {
    public static final String APP = "ATLAS CAN Bench", VERSION = "1.1";
    public static final Color RED = new Color(0xC0392B), GREEN = new Color(0x1E8449), GREY = new Color(0x909090), AMBER = new Color(0xB8860B);

    final Manager.Config cfg;
    final Manager mgr;
    final Queue<Frame> q = Links.newQueue();
    final JComboBox<String> iface = new JComboBox<>(new String[] {"PEAK PCAN-USB", "USB-CAN bridge (ATLAS board / Pico)", "Simulator"});
    final JComboBox<String> chan = new JComboBox<>();
    final JButton rescan = new JButton("⟳");
    final JComboBox<String> bitrate = new JComboBox<>(new String[] {"125 kbit/s", "250 kbit/s", "500 kbit/s", "1000 kbit/s"});
    final JToggleButton connect = new JToggleButton("Connect");
    final JLabel status = new JLabel(" not connected");
    final JTabbedPane tabs = new JTabbedPane();
    final HardwareTab hw; final MeterTab meter; final RecorderTab rec; final MonitorTab mon;
    final List<String[]> ports = new ArrayList<>();
    long rxLast; double tLast = Manager.now();

    CanBench(Manager.Config cfg, boolean sim) {
        super(APP + " " + VERSION);
        this.cfg = cfg; this.mgr = new Manager(cfg);
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        addWindowListener(new WindowAdapter() { @Override public void windowClosing(WindowEvent e) { quit(); } });

        // plain panel, not a JToolBar: toolbar buttons draw flat (no border) and don't look clickable
        JPanel tb = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2)); tb.setBorder(new EmptyBorder(4, 4, 4, 4));
        tb.add(new JLabel("Adapter")); tb.add(iface);
        chan.setPrototypeDisplayValue("PCAN_USBBUS1  USB CDC (RP2040?)  "); tb.add(chan);
        rescan.setToolTipText("Look for serial ports again"); tb.add(rescan);
        bitrate.setSelectedIndex(2); tb.add(bitrate);
        JSeparator sep = new JSeparator(SwingConstants.VERTICAL); sep.setPreferredSize(new Dimension(2, 24)); tb.add(sep);
        connect.setFont(connect.getFont().deriveFont(Font.BOLD)); connect.setPreferredSize(new Dimension(110, connect.getPreferredSize().height));
        connect.setToolTipText("Open / close the CAN adapter");
        tb.add(connect);
        JButton find = new JButton("Find nodes"); find.addActionListener(e -> findNodes());
        find.setToolTipText("Ask every node on the bus to answer"); tb.add(find);
        JSeparator sep2 = new JSeparator(SwingConstants.VERTICAL); sep2.setPreferredSize(new Dimension(2, 24)); tb.add(sep2);
        JButton save = new JButton("Save config"); save.setToolTipText("Save the nodes, channel names / scaling and graphs now");
        save.addActionListener(e -> saveConfig()); tb.add(save);
        JButton more = new JButton("Config \u25BE"); more.setToolTipText("Save the configuration to a file, or open one");
        JPopupMenu cm = new JPopupMenu();
        JMenuItem saveAs = new JMenuItem("Save config as file..."); saveAs.addActionListener(e -> saveConfigAs()); cm.add(saveAs);
        JMenuItem open = new JMenuItem("Open config file..."); open.addActionListener(e -> openConfig()); cm.add(open);
        more.addActionListener(e -> cm.show(more, 0, more.getHeight())); tb.add(more);
        add(tb, BorderLayout.NORTH);

        hw = new HardwareTab(this); meter = new MeterTab(this); rec = new RecorderTab(this); mon = new MonitorTab(this);
        tabs.addTab("Hardware Manager", hw); tabs.addTab("Multimeter", meter); tabs.addTab("Recorder", rec); tabs.addTab("Bus Monitor", mon);
        add(tabs, BorderLayout.CENTER);
        status.setBorder(new EmptyBorder(3, 6, 3, 6)); add(status, BorderLayout.SOUTH);

        iface.addActionListener(e -> fillChannels());
        rescan.addActionListener(e -> fillChannels());
        iface.setSelectedIndex(sim ? 2 : Math.min(2, (int) cfg.getD("iface", 0)));
        fillChannels();
        connect.addActionListener(e -> connectBus(connect.isSelected()));
        mgr.onDevicesChanged(this::channelsChanged);

        new Timer(20, e -> pump()).start();
        new Timer(100, e -> { Component c = tabs.getSelectedComponent(); if (c == meter) meter.refresh(); else if (c == rec) rec.refresh(); }).start();
        new Timer(500, e -> slow()).start();

        setSize((int) cfg.getD("win.w", 1300), (int) cfg.getD("win.h", 820));
        if (cfg.get("win.x", null) != null) setLocation((int) cfg.getD("win.x", 0), (int) cfg.getD("win.y", 0)); else setLocationRelativeTo(null);
    }

    void fillChannels() {
        int i = iface.getSelectedIndex();
        chan.removeAllItems(); ports.clear();
        if (i == 0) {
            for (int k = 1; k <= 8; k++) chan.addItem("PCAN_USBBUS" + k);
            chan.setSelectedIndex(Math.max(0, Math.min(7, (int) cfg.getD("pcan_bus", 1) - 1)));
        } else if (i == 1) {
            ports.addAll(Links.SerialPort.list());
            for (String[] p : ports) chan.addItem(p[0] + "  " + p[1]);
            if (ports.isEmpty()) chan.addItem("no serial ports found");
            String last = cfg.get("bridge_port", "");
            for (int k = 0; k < ports.size(); k++) if (ports.get(k)[0].equals(last)) chan.setSelectedIndex(k);
        }
        chan.setEnabled(i < 2); bitrate.setEnabled(i < 2); rescan.setVisible(i == 1);
    }

    void connectBus(boolean on) {
        if (on) {
            int i = iface.getSelectedIndex();
            int kbit = Integer.parseInt(((String) bitrate.getSelectedItem()).split(" ")[0]);
            try {
                if (i == 2) mgr.link = new Links.SimLink(q);
                else if (i == 1) {
                    int k = chan.getSelectedIndex();
                    if (k < 0 || k >= ports.size()) throw new Exception("No serial port selected - plug in the bridge board and press ⟳");
                    mgr.link = new Links.SlcanLink(ports.get(k)[0], kbit, q); cfg.set("bridge_port", ports.get(k)[0]);
                } else {
                    mgr.link = new Links.PcanLink(chan.getSelectedIndex() + 1, kbit, q); cfg.set("pcan_bus", chan.getSelectedIndex() + 1);
                }
                cfg.set("iface", i);
            } catch (Throwable e) {
                mgr.link = null; connect.setSelected(false);
                String hint = i == 0 ? "Check the PCAN-USB is plugged in, the PEAK driver is installed, and PCAN-View is closed."
                        : "Check the bridge board is plugged in and running can_bridge.py as main.py, and that Thonny\n(or anything else) does not have its port open.";
                JOptionPane.showMessageDialog(this, "Could not open the CAN adapter:\n\n" + e.getMessage() + "\n\n" + hint, APP, JOptionPane.ERROR_MESSAGE);
                return;
            }
            connect.setText("Disconnect");
            iface.setEnabled(false); chan.setEnabled(false); bitrate.setEnabled(false); rescan.setEnabled(false);
            Timer t = new Timer(300, e -> mgr.whois()); t.setRepeats(false); t.start();
        } else {
            if (mgr.link != null) mgr.link.close();
            mgr.link = null; connect.setText("Connect"); iface.setEnabled(true); rescan.setEnabled(true);
            fillChannels();
        }
    }

    void findNodes() {
        if (mgr.link == null) { JOptionPane.showMessageDialog(this, "Connect to the bus first.", APP, JOptionPane.INFORMATION_MESSAGE); return; }
        mgr.whois(); status.setText(" Looking for nodes...");
        Timer t = new Timer(1500, e -> {
            double now = Manager.now();
            StringBuilder s = new StringBuilder();
            int n = 0;
            for (Device d : mgr.devices) if (d.online(now)) { s.append("\n  ").append(d.title()).append(" (node ").append(d.node).append(")"); n++; }
            String msg = n > 0 ? "Found " + n + " node(s):" + s : "No known nodes are talking on the bus.";
            var unk = mgr.unknownNodes(now);
            if (!unk.isEmpty())
                msg += "\n\nFrames from node number(s) " + unk + " that don't match a known board yet (see the Bus Monitor).\n"
                        + "Right-click one there and choose 'Add node ... as' if you know what it is.";
            tabs.setSelectedComponent(hw);
            JOptionPane.showMessageDialog(this, msg, APP, JOptionPane.INFORMATION_MESSAGE);
        });
        t.setRepeats(false); t.start();
    }

    void pump() {
        List<Frame> fr = new ArrayList<>();
        Frame f;
        while (fr.size() < 20000 && (f = q.poll()) != null) fr.add(f);
        if (!fr.isEmpty()) mgr.process(fr);
        mgr.periodic(Manager.now());
    }

    void slow() {
        double now = Manager.now(), dt = now - tLast; tLast = now;
        mgr.tickRates(dt);
        double fps = (mgr.rxTotal - rxLast) / dt; rxLast = mgr.rxTotal;
        if (now < flashUntil) { /* keep the save / open message up for a moment */ }
        else if (mgr.link != null) {
            long on = mgr.devices.stream().filter(d -> d.online(now)).count();
            status.setText(String.format(" %s   |   %.0f frames/s   |   %d node(s) online   |   errors %d%s   |   sent %d",
                    mgr.link.name(), fps, on, mgr.errFrames, mgr.lastError.isEmpty() ? "" : " (" + mgr.lastError + ")", mgr.link.txCount()));
        } else status.setText(" not connected");
        Component c = tabs.getSelectedComponent();
        if (c == hw) hw.refresh();
        if (c == mon) mon.refresh();
    }

    // ------------------------------------------------------------------ configuration
    void saveConfig() {
        mgr.saveDevices(); cfg.set("win.w", getWidth()); cfg.set("win.h", getHeight()); cfg.set("win.x", getX()); cfg.set("win.y", getY());
        cfg.save(); flash(" Configuration saved (" + cfg.path + ")");
    }

    JFileChooser cfgChooser() {
        JFileChooser fc = new JFileChooser(cfg.get("cfg_dir", System.getProperty("user.home")));
        fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("CAN Bench configuration (*.properties)", "properties"));
        return fc;
    }

    void saveConfigAs() {
        JFileChooser fc = cfgChooser();
        fc.setSelectedFile(new java.io.File(fc.getCurrentDirectory(), "canbench_config.properties"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        java.io.File f = fc.getSelectedFile();
        if (!f.getName().contains(".")) f = new java.io.File(f.getPath() + ".properties");
        if (f.exists() && JOptionPane.showConfirmDialog(this, f.getName() + " already exists. Replace it?", APP, JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
        try {
            mgr.saveDevices(); cfg.set("cfg_dir", f.getParent()); cfg.saveTo(f.toPath()); cfg.save();
            flash(" Configuration saved to " + f.getName());
        } catch (Exception ex) { JOptionPane.showMessageDialog(this, "Could not save the configuration:\n" + ex.getMessage(), APP, JOptionPane.ERROR_MESSAGE); }
    }

    void openConfig() {
        if (rec.out != null) { JOptionPane.showMessageDialog(this, "Stop the recording first.", APP, JOptionPane.INFORMATION_MESSAGE); return; }
        JFileChooser fc = cfgChooser();
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        java.io.File f = fc.getSelectedFile();
        try {
            cfg.loadFrom(f.toPath()); cfg.set("cfg_dir", f.getParent());
            mgr.reloadFromConfig(); cfg.save();
            flash(" Configuration loaded from " + f.getName() + " - press Find nodes to check every node is there");
        } catch (Exception ex) { JOptionPane.showMessageDialog(this, "Could not open the configuration:\n" + ex.getMessage(), APP, JOptionPane.ERROR_MESSAGE); }
    }

    /** Show a message in the status bar for a few seconds. */
    double flashUntil;
    void flash(String msg) { status.setText(msg); flashUntil = Manager.now() + 4; }

    void channelsChanged() { hw.rebuild(); meter.rebuild(); rec.rebuildList(); }

    void togglePlot(Channel c) {
        List<String> p = cfg.list("plot");
        if (!p.remove(c.key())) p.add(c.key());
        cfg.setList("plot", p);
        rec.rebuildList(); meter.refresh();
    }

    void quit() {
        rec.stopRecord();
        if (mgr.link != null) mgr.link.close();
        cfg.set("win.w", getWidth()); cfg.set("win.h", getHeight()); cfg.set("win.x", getX()); cfg.set("win.y", getY());
        mgr.saveDevices(); cfg.save();
        dispose(); System.exit(0);
    }

    public static void main(String[] args) {
        boolean sim = false; String cfgPath = System.getProperty("user.home") + "/.atlas_can_bench.properties";
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--sim")) sim = true;
            if (args[i].equals("--config") && i + 1 < args.length) cfgPath = args[++i];
        }
        System.setProperty("awt.useSystemAAFontSettings", "on");
        try {
            for (UIManager.LookAndFeelInfo li : UIManager.getInstalledLookAndFeels()) if ("Nimbus".equals(li.getName())) UIManager.setLookAndFeel(li.getClassName());
        } catch (Exception ignored) {}
        final boolean s = sim; final String cp = cfgPath;
        SwingUtilities.invokeLater(() -> {
            CanBench w = new CanBench(new Manager.Config(Path.of(cp)), s);
            w.setVisible(true);
            if (s) { w.connect.setSelected(true); w.connectBus(true); }
        });
    }
}
