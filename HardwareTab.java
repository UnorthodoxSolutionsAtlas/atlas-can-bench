package atlas.canbench;

import atlas.canbench.Devices.AIONode;
import atlas.canbench.Devices.AONode;
import atlas.canbench.Devices.Device;
import atlas.canbench.Devices.IONode;
import atlas.canbench.Devices.Msg;
import atlas.canbench.Devices.Range;
import atlas.canbench.Devices.RelayLike;
import atlas.canbench.Devices.TCNode;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.border.TitledBorder;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** Node list (by ID) with a detail panel: status / errors and the node's settings. */
final class HardwareTab extends JPanel {
    final CanBench win; final Manager mgr;
    final Model model = new Model();
    final JTable table = new JTable(model);
    final JPanel detailHolder = new JPanel(new BorderLayout());
    Device sel;
    JLabel msgLbl;
    final List<JToggleButton> relayB = new ArrayList<>();
    final Map<String, Long> lastFrames = new HashMap<>();
    final Map<String, Double> fps = new HashMap<>();

    static final String[] COLS = {"Use", "Node", "Base", "Type", "ID from", "UID", "State", "Frames/s", "TEC"};

    final class Model extends AbstractTableModel {
        @Override public int getRowCount() { return mgr.devices.size(); }
        @Override public int getColumnCount() { return COLS.length; }
        @Override public String getColumnName(int c) { return COLS[c]; }
        @Override public Class<?> getColumnClass(int c) { return c == 0 ? Boolean.class : String.class; }
        @Override public boolean isCellEditable(int r, int c) { return c == 0; }
        @Override public void setValueAt(Object v, int r, int c) {
            if (c == 0 && r < mgr.devices.size()) { mgr.devices.get(r).use = (Boolean) v; mgr.saveDevices(); win.meter.rebuild(); win.rec.rebuildList(); }
        }
        @Override public Object getValueAt(int r, int c) {
            if (r >= mgr.devices.size()) return "";
            Device d = mgr.devices.get(r); double now = Manager.now();
            return switch (c) {
                case 0 -> d.use;
                case 1 -> String.valueOf(d.node);
                case 2 -> String.format("0x%03X", d.base());
                case 3 -> d.title();
                case 4 -> d.idFrom();
                case 5 -> d.uid == null ? "" : HexFormat.ofDelimiter("-").withUpperCase().formatHex(d.uid);
                case 6 -> state(d, now);
                case 7 -> String.format("%.0f", fps.getOrDefault(d.key(), 0.0));
                default -> String.valueOf(d.tec);
            };
        }
    }

    String state(Device d, double now) {
        List<Device> conf = mgr.conflicts(d);
        if (!conf.isEmpty()) return "ID CONFLICT with " + conf.get(0).key();
        if (!d.online(now)) return "offline";
        for (Msg m : d.messages()) if (m.level() == 2) return "online - errors";
        return "online";
    }

    HardwareTab(CanBench win) {
        super(new BorderLayout());
        this.win = win; this.mgr = win.mgr;
        JPanel left = new JPanel(new BorderLayout(0, 6)); left.setBorder(new EmptyBorder(6, 6, 6, 6));
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        JButton b = new JButton("Find nodes"); b.addActionListener(e -> win.findNodes()); bar.add(b);
        b = new JButton("Add by ID..."); b.addActionListener(e -> addManual(1)); bar.add(b);
        b = new JButton("Remove"); b.addActionListener(e -> { if (sel != null) { mgr.removeDevice(sel); sel = null; } }); bar.add(b);
        left.add(bar, BorderLayout.NORTH);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION); table.setRowHeight(24); table.setFillsViewportHeight(true);
        int[] w = {40, 45, 60, 240, 130, 130, 160, 70, 40};
        for (int i = 0; i < w.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(w[i]);
        table.getColumnModel().getColumn(6).setCellRenderer(new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean s, boolean f, int r, int c) {
                Component comp = super.getTableCellRendererComponent(t, v, s, f, r, c);
                String txt = String.valueOf(v);
                if (!s) comp.setForeground(txt.startsWith("online - ") || txt.startsWith("ID") ? CanBench.RED : txt.equals("online") ? CanBench.GREEN : CanBench.GREY);
                return comp;
            }
        });
        table.getSelectionModel().addListSelectionListener(e -> {
            if (e.getValueIsAdjusting()) return;
            int r = table.getSelectedRow();
            if (r >= 0 && r < mgr.devices.size() && mgr.devices.get(r) != sel) { sel = mgr.devices.get(r); buildDetail(sel); }
        });
        left.add(new JScrollPane(table), BorderLayout.CENTER);
        JLabel note = new JLabel("<html>Tick <b>Use</b> to put a node's channels in the Multimeter and Recorder. Nodes are added "
                + "automatically when they appear on the bus; nodes seen before are remembered.</html>");
        left.add(note, BorderLayout.SOUTH);
        JScrollPane ds = new JScrollPane(detailHolder); ds.setBorder(BorderFactory.createEmptyBorder()); ds.getVerticalScrollBar().setUnitIncrement(16);
        detailHolder.add(new JLabel("  Select a node"), BorderLayout.NORTH);
        JSplitPane sp = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, ds); sp.setResizeWeight(0.6); sp.setDividerLocation(780);
        add(sp);
    }

    void rebuild() {
        model.fireTableDataChanged();
        if (sel != null && mgr.devices.contains(sel)) { int r = mgr.devices.indexOf(sel); table.getSelectionModel().setSelectionInterval(r, r); }
        else { sel = null; detailHolder.removeAll(); detailHolder.add(new JLabel("  Select a node"), BorderLayout.NORTH); detailHolder.revalidate(); detailHolder.repaint(); }
    }

    void refresh() {
        for (Device d : mgr.devices) {
            long last = lastFrames.getOrDefault(d.key(), d.frames);
            fps.put(d.key(), (d.frames - last) / 0.5); lastFrames.put(d.key(), d.frames);
        }
        int r = table.getSelectedRow();
        model.fireTableRowsUpdated(0, Math.max(0, mgr.devices.size() - 1));
        if (r >= 0 && r < table.getRowCount()) table.getSelectionModel().setSelectionInterval(r, r);
        if (sel != null) updateMessages();
    }

    void addManual(int node) {
        JComboBox<String> ty = new JComboBox<>();
        List<String> types = new ArrayList<>();
        for (String t : Devices.TYPES) if (!t.equals("BOARD")) { ty.addItem(Devices.titleOf(t)); types.add(t); }
        JSpinner nd = new JSpinner(new SpinnerNumberModel(Math.max(1, Math.min(7, node)), 1, 7, 1));
        JPanel p = new JPanel(new GridLayout(0, 2, 6, 6));
        p.add(new JLabel("Board")); p.add(ty); p.add(new JLabel("Node ID (DIP / stored ID)")); p.add(nd);
        if (JOptionPane.showConfirmDialog(this, p, "Add node by ID", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION)
            mgr.addDevice(types.get(ty.getSelectedIndex()), (Integer) nd.getValue(), null);
    }

    // ------------------------------------------------------------------ detail panel
    static JPanel group(String title) {
        JPanel p = new JPanel(new GridBagLayout());
        p.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createTitledBorder(BorderFactory.createEtchedBorder(), title, TitledBorder.LEFT, TitledBorder.TOP),
                new EmptyBorder(4, 6, 6, 6)));
        p.setAlignmentX(LEFT_ALIGNMENT);
        return p;
    }

    static GridBagConstraints at(int x, int y) { return at(x, y, 1); }
    static GridBagConstraints at(int x, int y, int w) {
        GridBagConstraints g = new GridBagConstraints();
        g.gridx = x; g.gridy = y; g.gridwidth = w; g.insets = new Insets(2, 3, 2, 3); g.anchor = GridBagConstraints.WEST; g.fill = GridBagConstraints.HORIZONTAL; g.weightx = 1;
        return g;
    }

    void buildDetail(Device d) {
        JPanel v = new JPanel(); v.setLayout(new BoxLayout(v, BoxLayout.Y_AXIS)); v.setBorder(new EmptyBorder(8, 8, 8, 8));
        JLabel title = new JLabel(String.format("<html><h3 style='margin:0'>%s - node %d (0x%03X)</h3></html>", d.title(), d.node, d.base()));
        title.setAlignmentX(LEFT_ALIGNMENT); v.add(title); v.add(Box.createVerticalStrut(6));
        JPanel st = group("Status"); msgLbl = new JLabel(); st.add(msgLbl, at(0, 0)); v.add(st);
        relayB.clear();
        if (d instanceof AONode ao) v.add(aoControls(ao));
        if (d instanceof AIONode aio) v.add(aioControls(aio));
        if (d instanceof TCNode tc) v.add(tcControls(tc));
        if (d instanceof IONode io) { v.add(ioInputControls(io)); v.add(ioOutputControls(io)); }
        if (d instanceof RelayLike rn) v.add(relayControls(rn));
        if (d.hasUid()) {
            JPanel g = group("Node ID");
            JSpinner sp = new JSpinner(new SpinnerNumberModel(d.node, 1, 7, 1));
            JButton b = new JButton("Set this board's ID"); b.addActionListener(e -> setId(d, (Integer) sp.getValue()));
            JButton b2 = new JButton("Set ID of boards with BOOT held");
            b2.addActionListener(e -> mgr.send(Devices.WHOIS_ID, new byte[] {3, (byte) (int) (Integer) sp.getValue()}));
            g.add(new JLabel("New ID"), at(0, 0)); g.add(sp, at(1, 0)); g.add(b, at(2, 0)); g.add(b2, at(3, 0));
            if (d.uid == null) g.add(new JLabel("Press 'Find nodes' to read this board's unique ID first."), at(0, 1, 4));
            v.add(g);
        } else {
            JLabel l = new JLabel("This board's ID comes from its DIP switch (SW1 = MSB, ON = 1)."); l.setAlignmentX(LEFT_ALIGNMENT); v.add(l);
        }
        detailHolder.removeAll(); detailHolder.add(v, BorderLayout.NORTH); detailHolder.revalidate(); detailHolder.repaint();
        updateMessages();
    }

    void setId(Device d, int nw) {
        if (nw == d.node) return;
        if (JOptionPane.showConfirmDialog(this, String.format("Change %s from node %d to node %d?\n\nThe board restarts on the new ID (BASE 0x%03X).\n"
                + "Atlas must be told the new ID too.", d.key(), d.node, nw, nw << 8), CanBench.APP, JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
        mgr.setId(d, nw); sel = d; buildDetail(d);
    }

    void updateMessages() {
        Device d = sel; if (d == null || msgLbl == null) return;
        double now = Manager.now();
        StringBuilder s = new StringBuilder("<html>");
        s.append(String.format("<span style='color:%s'>&#9679;</span> %s, last frame %s", d.online(now) ? "#27ae60" : "#9e9e9e",
                d.online(now) ? "online" : "offline", d.lastSeen > 0 ? String.format("%.1f s ago", now - d.lastSeen) : "never"));
        for (Device c : mgr.conflicts(d)) s.append("<br><span style='color:#c0392b'>ID conflict: ").append(c.key()).append(" also uses node ").append(d.node).append(" - change one of them</span>");
        if (d.online(now)) {
            boolean bad = false;
            for (Msg m : d.messages()) {
                s.append("<br><span style='color:").append(m.level() == 2 ? "#c0392b" : m.level() == 1 ? "#b8860b" : "#4a4a4a").append("'>").append(m.text()).append("</span>");
                if (m.level() > 0) bad = true;
            }
            if (!bad) s.append("<br><span style='color:#1e8449'>No errors</span>");
        }
        msgLbl.setText(s.append("</html>").toString());
        if (d instanceof RelayLike rn) {
            for (int k = 0; k < relayB.size(); k++) {
                boolean actual = (rn.relayState() >> k & 1) != 0;
                JToggleButton b = relayB.get(k);
                if (!rn.relayDrive()) b.setSelected(actual);
                b.setBackground(actual ? new Color(0x27AE60) : null);
                b.setForeground(actual ? Color.WHITE : Color.DARK_GRAY);
            }
        }
    }

    JPanel aoControls(AONode d) {
        JPanel g = group("Analog outputs");
        g.add(new JLabel("<html><b>Output</b></html>"), at(0, 0)); g.add(new JLabel("<html><b>Range</b></html>"), at(1, 0)); g.add(new JLabel("<html><b>Setpoint</b></html>"), at(2, 0));
        List<JComboBox<String>> rng = new ArrayList<>();
        int n = d.setpoints.length;
        for (int k = 0; k < n; k++) {
            final int kk = k;
            g.add(new JLabel("AO" + (k + 1)), at(0, k + 1));
            JComboBox<String> cb = new JComboBox<>();
            for (Range r : Devices.RANGES.values()) cb.addItem(r.name());
            if (d.ranges[k] != null && d.ranges[k] < 8) cb.setSelectedIndex(d.ranges[k]); else cb.setSelectedIndex(1);
            g.add(cb, at(1, k + 1)); rng.add(cb);
            JSpinner sp = new JSpinner(new SpinnerNumberModel(0.0, -12.0, 24.0, 0.1));
            sp.setEditor(new JSpinner.NumberEditor(sp, "0.000"));
            JLabel unit = new JLabel();
            Runnable lim = () -> {
                Range r = Devices.RANGES.get(cb.getSelectedIndex());
                SpinnerNumberModel m = (SpinnerNumberModel) sp.getModel();
                m.setMinimum(r.lo()); m.setMaximum(r.hi());
                double v = Math.max(r.lo(), Math.min(r.hi(), d.setpoints[kk])); m.setValue(v); d.setpoints[kk] = v;
                unit.setText(r.unit()); sp.setEnabled(cb.getSelectedIndex() != 0);
            };
            lim.run();
            cb.addActionListener(e -> lim.run());
            sp.addChangeListener(e -> d.setpoints[kk] = ((Number) sp.getValue()).doubleValue());
            JPanel spp = new JPanel(new BorderLayout(4, 0)); spp.add(sp); spp.add(unit, BorderLayout.EAST);
            g.add(spp, at(2, k + 1));
        }
        int r = n + 1;
        JButton b = new JButton("Send ranges");
        b.addActionListener(e -> { int[] rr = new int[n]; for (int k = 0; k < n; k++) rr[k] = rng.get(k).getSelectedIndex(); d.sendRanges(mgr::send, rr); });
        g.add(b, at(1, r));
        b = new JButton("Read from board");
        b.addActionListener(e -> { for (int k = 0; k < n; k++) if (d.ranges[k] != null && d.ranges[k] < 8) rng.get(k).setSelectedIndex(d.ranges[k]); });
        g.add(b, at(2, r));
        JCheckBox drive = new JCheckBox("Drive outputs from this PC (sends setpoints every 50 ms)", d.drive);
        drive.setToolTipText("Leave off when Atlas is driving this node - two senders would fight.");
        drive.addActionListener(e -> d.drive = drive.isSelected());
        g.add(drive, at(0, r + 1, 3));
        g.add(new JLabel("Setpoint timeout (ms, 0 = never)"), at(0, r + 2, 2));
        JSpinner to = new JSpinner(new SpinnerNumberModel(d.timeout != null ? (int) d.timeout : 500, 0, 60000, 50));
        g.add(to, at(2, r + 2));
        b = new JButton("Send timeout"); b.addActionListener(e -> d.sendTimeout(mgr::send, (Integer) to.getValue())); g.add(b, at(2, r + 3));
        return g;
    }

    JPanel aioControls(AIONode d) {
        JPanel g = group("Analog inputs");
        JComboBox<String> cb = new JComboBox<>(Devices.ADC_RATES);
        cb.setSelectedIndex(d.rate != null && d.rate < 4 ? d.rate : 2);
        JButton b = new JButton("Send rate"); b.addActionListener(e -> d.sendRate(mgr::send, cb.getSelectedIndex()));
        g.add(new JLabel("ADC data rate"), at(0, 0)); g.add(cb, at(1, 0)); g.add(b, at(2, 0));
        return g;
    }

    JPanel tcControls(TCNode d) {
        JPanel g = group("Thermocouple types");
        List<JComboBox<String>> cbs = new ArrayList<>();
        for (int k = 0; k < 16; k++) {
            JComboBox<String> cb = new JComboBox<>();
            for (String t : Devices.TC_TYPES) cb.addItem(t);
            cb.addItem("off");
            Integer ty = d.types[k];
            if (ty != null) cb.setSelectedIndex(ty == 15 ? 8 : Math.min(ty, 7));
            g.add(new JLabel("TC" + (k + 1)), at(2 * (k / 8), k % 8)); g.add(cb, at(2 * (k / 8) + 1, k % 8)); cbs.add(cb);
        }
        JButton b = new JButton("Read from board");
        b.addActionListener(e -> { for (int k = 0; k < 16; k++) if (d.types[k] != null) cbs.get(k).setSelectedIndex(d.types[k] == 15 ? 8 : Math.min(d.types[k], 7)); });
        g.add(b, at(1, 8));
        b = new JButton("Send types");
        b.addActionListener(e -> { int[] t = new int[16]; for (int k = 0; k < 16; k++) { int i = cbs.get(k).getSelectedIndex(); t[k] = i == 8 ? 15 : i; } d.sendTypes(mgr::send, t); });
        g.add(b, at(3, 8));
        return g;
    }

    JPanel relayControls(RelayLike d) {
        JPanel g = group("Relay outputs");
        JPanel grid = new JPanel(new GridLayout(0, 8, 4, 4));
        for (int k = 0; k < d.nout(); k++) {
            final int kk = k;
            JToggleButton b = new JToggleButton("DO" + (k + 1)); b.setMargin(new Insets(4, 2, 4, 2)); b.setFocusPainted(false);
            b.addActionListener(e -> {
                if (d.relayDrive()) d.relayCmd(b.isSelected() ? d.relayCmd() | (1 << kk) : d.relayCmd() & ~(1 << kk)); else b.setSelected(!b.isSelected());
            });
            grid.add(b); relayB.add(b);
        }
        g.add(grid, at(0, 0, 2));
        JCheckBox drive = new JCheckBox("Drive relays from this PC (sends the full state every 100 ms)", d.relayDrive());
        drive.setToolTipText("<html>Leave off when Atlas is driving this node - two senders would fight.<br>"
                + "When you untick it the board's failsafe turns every relay off 0.5 s later.</html>");
        drive.addActionListener(e -> {
            if (drive.isSelected() && !d.relayDrive()) d.relayCmd(d.relayState());      // start from what the board has on now: no bump
            d.relayDrive(drive.isSelected());
            for (int k = 0; k < relayB.size(); k++) {
                relayB.get(k).setEnabled(d.relayDrive());
                relayB.get(k).setSelected(((d.relayDrive() ? d.relayCmd() : d.relayState()) >> k & 1) != 0);
            }
        });
        for (JToggleButton b : relayB) b.setEnabled(d.relayDrive());
        g.add(drive, at(0, 1));
        JButton off = new JButton("All off");
        off.addActionListener(e -> { if (d.relayDrive()) { d.relayCmd(0); for (JToggleButton b : relayB) b.setSelected(false); } });
        GridBagConstraints c = at(1, 1); c.fill = GridBagConstraints.NONE; c.anchor = GridBagConstraints.EAST; g.add(off, c);
        return g;
    }

    /** I/O node: voltage / 4-20 mA per analog input (saved in the node), and clearing tripped channels. */
    JPanel ioInputControls(IONode d) {
        JPanel g = group("Analog inputs: voltage or 4-20 mA");
        JPanel grid = new JPanel(new GridLayout(0, 8, 4, 4));
        List<JCheckBox> boxes = new ArrayList<>();
        for (int k = 0; k < 16; k++) {
            JCheckBox cb = new JCheckBox("AI" + (k + 1), (d.maMask >> k & 1) != 0);
            cb.setToolTipText("Ticked = 4-20 mA (249 ohm shunt switched in), unticked = 0-10 V");
            grid.add(cb); boxes.add(cb);
        }
        g.add(new JLabel("Tick the channels that read 4-20 mA:"), at(0, 0, 3));
        g.add(grid, at(0, 1, 3));
        JButton send = new JButton("Send modes");
        send.addActionListener(e -> { int m = 0; for (int k = 0; k < 16; k++) if (boxes.get(k).isSelected()) m |= 1 << k; d.sendAiConfig(mgr::send, m, false); });
        JButton read = new JButton("Read from board");
        read.addActionListener(e -> { for (int k = 0; k < 16; k++) boxes.get(k).setSelected((d.maMask >> k & 1) != 0); });
        JButton clear = new JButton("Clear trips");
        clear.setToolTipText("A 4-20 mA channel that read over 25 mA was switched back to voltage. Fix the wiring first.");
        clear.addActionListener(e -> {
            int m = 0; for (int k = 0; k < 16; k++) if (boxes.get(k).isSelected()) m |= 1 << k;
            d.sendAiConfig(mgr::send, m, true);
        });
        g.add(read, at(0, 2)); g.add(send, at(1, 2)); g.add(clear, at(2, 2));
        g.add(new JLabel("<html>The node saves the modes in its flash memory and starts with them after a restart.</html>"), at(0, 3, 3));
        return g;
    }

    /** I/O node: AO1-AO4 setpoints. The output ranges themselves are set in the node's main.py. */
    JPanel ioOutputControls(IONode d) {
        JPanel g = group("Analog outputs (DAC box)");
        g.add(new JLabel("<html><b>Output</b></html>"), at(0, 0)); g.add(new JLabel("<html><b>Unit</b></html>"), at(1, 0)); g.add(new JLabel("<html><b>Setpoint</b></html>"), at(2, 0));
        for (int k = 0; k < 4; k++) {
            final int kk = k;
            g.add(new JLabel("AO" + (k + 1)), at(0, k + 1));
            JComboBox<String> unit = new JComboBox<>(new String[] {"V", "mA"});
            unit.setSelectedIndex(d.aoMilliamps[k] ? 1 : 0);
            unit.setToolTipText("Match the mode set for this output in the node's main.py (AO_CHANNELS)");
            JSpinner sp = new JSpinner(new SpinnerNumberModel(d.aoSet[k], -12.0, 24.0, 0.1));
            sp.setEditor(new JSpinner.NumberEditor(sp, "0.000"));
            unit.addActionListener(e -> { d.aoMilliamps[kk] = unit.getSelectedIndex() == 1; d.ch("AO" + (kk + 1)).unit = d.aoMilliamps[kk] ? "mA" : "V"; });
            sp.addChangeListener(e -> d.aoSet[kk] = ((Number) sp.getValue()).doubleValue());
            g.add(unit, at(1, k + 1)); g.add(sp, at(2, k + 1));
        }
        JCheckBox drive = new JCheckBox("Drive outputs from this PC (sends setpoints every 100 ms)", d.aoDrive);
        drive.setToolTipText("<html>Leave off when Atlas is driving this node - two senders would fight.<br>"
                + "When you untick it every output goes to its safe value 0.5 s later.</html>");
        drive.addActionListener(e -> d.aoDrive = drive.isSelected());
        g.add(drive, at(0, 5, 3));
        g.add(new JLabel("<html>Output ranges (0-10 V, +-10 V, 4-20 mA ...) and safe values are set in the node's main.py.</html>"), at(0, 6, 3));
        return g;
    }
}
