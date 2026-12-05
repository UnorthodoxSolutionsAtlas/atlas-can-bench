package atlas.canbench;

import atlas.canbench.Devices.Channel;
import atlas.canbench.Devices.Device;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.border.LineBorder;
import javax.swing.border.TitledBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Every channel of the nodes in use as a live tile. Click = graph it, double-click = name / unit / scaling. */
final class MeterTab extends JPanel {
    final CanBench win; final Manager mgr;
    final JTextField filter = new JTextField();
    final JCheckBox diag = new JCheckBox("Show diagnostics (cold junctions)");
    final JSpinner cols;
    final JPanel body = new JPanel();
    final List<Tile> tiles = new ArrayList<>();
    static final Font VAL_FONT = new Font(Font.MONOSPACED, Font.BOLD, 20);

    static final class Tile extends JPanel {
        final Channel ch; final JLabel name = new JLabel(), val = new JLabel("", SwingConstants.RIGHT), unit = new JLabel();
        String sn, sv, su; Color sc; boolean sp;
        Tile(Channel ch) {
            super(new BorderLayout()); this.ch = ch;
            setBorder(BorderFactory.createCompoundBorder(new LineBorder(new Color(0xD0D0D0), 1, true), new EmptyBorder(4, 8, 4, 8)));
            setBackground(new Color(0xFAFAFA));
            name.setFont(name.getFont().deriveFont(11f)); name.setForeground(new Color(0x555555));
            val.setFont(VAL_FONT); unit.setForeground(new Color(0x666666)); unit.setBorder(new EmptyBorder(6, 4, 0, 0));
            JPanel row = new JPanel(new BorderLayout()); row.setOpaque(false); row.add(val); row.add(unit, BorderLayout.EAST);
            add(name, BorderLayout.NORTH); add(row, BorderLayout.CENTER);
            setToolTipText("Click: add to / remove from the Recorder graph.  Double-click: name, unit and scaling");
            setPreferredSize(new Dimension(160, 58));
        }
        void show(String n, String v, String u, Color c, boolean plotted) {
            if (!n.equals(sn)) { sn = n; name.setText(n); }
            if (!v.equals(sv)) { sv = v; val.setText(v); }
            if (!u.equals(su)) { su = u; unit.setText(u); }
            if (!c.equals(sc)) { sc = c; val.setForeground(c); }
            if (plotted != sp) {
                sp = plotted;
                setBackground(plotted ? new Color(0xEAF2FB) : new Color(0xFAFAFA));
                setBorder(BorderFactory.createCompoundBorder(new LineBorder(plotted ? new Color(0x5DADE2) : new Color(0xD0D0D0), 1, true), new EmptyBorder(4, 8, 4, 8)));
            }
        }
    }

    MeterTab(CanBench win) {
        super(new BorderLayout(0, 6));
        this.win = win; this.mgr = win.mgr;
        setBorder(new EmptyBorder(6, 6, 6, 6));
        cols = new JSpinner(new SpinnerNumberModel((int) mgr.cfg.getD("meter_cols", 6), 1, 12, 1));
        JPanel bar = new JPanel(new BorderLayout(6, 0));
        filter.putClientProperty("JTextField.placeholderText", "Filter");
        filter.setToolTipText("Filter channels by name or node, e.g. TC3 or Exhaust");
        bar.add(new JLabel("Filter "), BorderLayout.WEST); bar.add(filter);
        JPanel r = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0)); r.add(diag); r.add(new JLabel("Columns")); r.add(cols);
        bar.add(r, BorderLayout.EAST);
        add(bar, BorderLayout.NORTH);
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        JPanel holder = new JPanel(new BorderLayout()); holder.add(body, BorderLayout.NORTH);
        JScrollPane sc = new JScrollPane(holder); sc.getVerticalScrollBar().setUnitIncrement(20);
        add(sc);
        filter.getDocument().addDocumentListener(new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { rebuild(); }
            public void removeUpdate(DocumentEvent e) { rebuild(); }
            public void changedUpdate(DocumentEvent e) { rebuild(); }
        });
        diag.addActionListener(e -> rebuild());
        cols.addChangeListener(e -> { mgr.cfg.set("meter_cols", (Integer) cols.getValue()); rebuild(); });
        rebuild();
    }

    void rebuild() {
        body.removeAll(); tiles.clear();
        String flt = filter.getText().trim().toLowerCase();
        int nc = (Integer) cols.getValue(), n = 0;
        for (Device d : mgr.devices) {
            if (!d.use) continue;
            List<Channel> chs = new ArrayList<>();
            for (Channel c : d.channels.values()) {
                if (c.kind.equals("diag") && !diag.isSelected()) continue;
                if (!flt.isEmpty() && !mgr.chName(c).toLowerCase().contains(flt) && !c.key().toLowerCase().contains(flt)) continue;
                chs.add(c);
            }
            if (chs.isEmpty()) continue;
            JPanel box = new JPanel(new GridLayout(0, nc, 4, 4));
            box.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createTitledBorder(BorderFactory.createEtchedBorder(),
                    String.format("%s   node %d   (%s)", d.title(), d.node, d.key()), TitledBorder.LEFT, TitledBorder.TOP), new EmptyBorder(2, 4, 4, 4)));
            for (Channel c : chs) {
                Tile t = new Tile(c);
                t.addMouseListener(new MouseAdapter() {
                    @Override public void mouseClicked(MouseEvent e) {
                        if (e.getClickCount() == 2) {
                            win.togglePlot(c);                       // undo the first click of the double-click
                            if (ChannelDialog.edit(MeterTab.this, mgr, c)) { rebuild(); win.rec.rebuildList(); }
                        }
                        else if (e.getClickCount() == 1) win.togglePlot(c);
                    }
                });
                box.add(t); tiles.add(t); n++;
            }
            for (int k = chs.size(); k % nc != 0; k++) { JPanel p = new JPanel(); p.setOpaque(false); box.add(p); }   // keep tiles one size
            body.add(box); body.add(Box.createVerticalStrut(6));
        }
        if (n == 0) body.add(new JLabel("<html><div style='padding:30px'>No channels. Connect to the bus and tick <b>Use</b> on a node in the Hardware Manager.</div></html>"));
        body.revalidate(); body.repaint();
        refresh();
    }

    void refresh() {
        double now = Manager.now();
        Set<String> plotted = new HashSet<>(mgr.cfg.list("plot"));
        for (Tile t : tiles) {
            Channel c = t.ch;
            String name = mgr.chName(c) + (mgr.chRenamed(c) ? "  (" + c.key() + ")" : "");
            String txt = mgr.chText(c);
            boolean stale = c.t == 0 || now - c.t > Devices.STALE_S;
            Color col;
            if (c.raw == null && c.fault != null) col = CanBench.RED;
            else if (stale) col = new Color(0x9E9E9E);
            else if (c.digital) col = c.raw != 0 ? CanBench.GREEN : new Color(0x7F8C8D);
            else col = c.kind.equals("out") ? new Color(0x1A5276) : new Color(0x111111);
            t.show(name, txt, c.raw != null ? mgr.chUnit(c) : "", col, plotted.contains(c.key()));
        }
    }
}

/** Name, unit and scaling for one channel. */
final class ChannelDialog {
    static boolean edit(Component parent, Manager mgr, Channel c) {
        String k = "ch." + c.key() + ".";
        JTextField name = new JTextField(mgr.cfg.get(k + "name", ""), 20), unit = new JTextField(mgr.cfg.get(k + "unit", ""), 8);
        JSpinner gain = new JSpinner(new SpinnerNumberModel(mgr.chGain(c), -1e9, 1e9, 0.1));
        JSpinner off = new JSpinner(new SpinnerNumberModel(mgr.chOffset(c), -1e9, 1e9, 0.1));
        gain.setEditor(new JSpinner.NumberEditor(gain, "0.######")); off.setEditor(new JSpinner.NumberEditor(off, "0.######"));
        JSpinner dec = new JSpinner(new SpinnerNumberModel(mgr.chDecimals(c), 0, 8, 1));
        JPanel p = new JPanel(new GridLayout(0, 2, 6, 6));
        p.add(new JLabel("Name (blank = " + c.key() + ")")); p.add(name);
        p.add(new JLabel("Unit (blank = " + c.unit + ")")); p.add(unit);
        p.add(new JLabel("Gain")); p.add(gain);
        p.add(new JLabel("Offset")); p.add(off);
        p.add(new JLabel("Decimals")); p.add(dec);
        JPanel all = new JPanel(new BorderLayout(0, 8));
        all.add(new JLabel("Shown value = board value (" + (c.unit.isEmpty() ? "0 / 1" : c.unit) + ") x gain + offset"), BorderLayout.NORTH);
        all.add(p);
        Object[] opts = {"OK", "Reset", "Cancel"};
        int r = JOptionPane.showOptionDialog(parent, all, "Channel " + c.key(), JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null, opts, opts[0]);
        if (r == 1) { for (String s : new String[] {"name", "unit", "gain", "offset", "decimals"}) mgr.cfg.set(k + s, ""); return true; }
        if (r != 0) return false;
        mgr.cfg.set(k + "name", name.getText().trim()); mgr.cfg.set(k + "unit", unit.getText().trim());
        double g = ((Number) gain.getValue()).doubleValue(), o = ((Number) off.getValue()).doubleValue();
        mgr.cfg.set(k + "gain", g == 1.0 ? "" : String.valueOf(g)); mgr.cfg.set(k + "offset", o == 0.0 ? "" : String.valueOf(o));
        mgr.cfg.set(k + "decimals", String.valueOf((Integer) dec.getValue()));
        return true;
    }
}
