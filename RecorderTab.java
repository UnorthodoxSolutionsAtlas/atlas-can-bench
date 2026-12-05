package atlas.canbench;

import atlas.canbench.Devices.Channel;
import atlas.canbench.Devices.Device;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.*;
import java.awt.geom.Path2D;
import java.io.BufferedWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/** Live graphs of the ticked channels and CSV recording. */
final class RecorderTab extends JPanel {
    final CanBench win; final Manager mgr;
    final ListModel listModel = new ListModel();
    final JTable list = new JTable(listModel);
    final JComboBox<String> window = new JComboBox<>(new String[] {"10 s", "30 s", "60 s", "120 s", "300 s"});
    final JCheckBox separate = new JCheckBox("Separate graphs");
    final JToggleButton pause = new JToggleButton("Pause");
    final JComboBox<String> rate = new JComboBox<>(new String[] {"1 Hz", "2 Hz", "5 Hz", "10 Hz", "20 Hz", "50 Hz"});
    final JToggleButton record = new JToggleButton("● Record");
    final JLabel recLbl = new JLabel();
    final PlotPanel plot = new PlotPanel();
    final Timer logTimer;
    BufferedWriter out; File outFile; long rows; double recT0; List<Channel> recChs;

    static final Color[] COLS = {new Color(0x1F77B4), new Color(0xD62728), new Color(0x2CA02C), new Color(0xFF7F0E), new Color(0x9467BD),
            new Color(0x8C564B), new Color(0xE377C2), new Color(0x17BECF), new Color(0x7F7F7F), new Color(0xBCBD22)};

    /** Rows: device headers and channels (with a tick box). */
    final class ListModel extends AbstractTableModel {
        final List<Object> rows = new ArrayList<>();      // Device or Channel
        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return 3; }
        @Override public String getColumnName(int c) { return new String[] {"", "Channel", "Value"}[c]; }
        @Override public Class<?> getColumnClass(int c) { return c == 0 ? Boolean.class : String.class; }
        @Override public boolean isCellEditable(int r, int c) { return c == 0 && rows.get(r) instanceof Channel; }
        @Override public Object getValueAt(int r, int c) {
            Object o = rows.get(r);
            if (o instanceof Device d) return c == 0 ? null : c == 1 ? d.type() + " node " + d.node : "";
            Channel ch = (Channel) o;
            return switch (c) {
                case 0 -> mgr.cfg.list("plot").contains(ch.key());
                case 1 -> mgr.chName(ch);
                default -> mgr.chText(ch) + (ch.raw != null && !mgr.chUnit(ch).isEmpty() ? " " + mgr.chUnit(ch) : "");
            };
        }
        @Override public void setValueAt(Object v, int r, int c) {
            if (!(rows.get(r) instanceof Channel ch)) return;
            List<String> p = mgr.cfg.list("plot");
            p.remove(ch.key()); if ((Boolean) v) p.add(ch.key());
            mgr.cfg.setList("plot", p); win.meter.refresh(); plot.repaint();
        }
    }

    RecorderTab(CanBench win) {
        super(new BorderLayout());
        this.win = win; this.mgr = win.mgr;
        list.setRowHeight(20); list.setShowGrid(false); list.setFillsViewportHeight(true);
        list.getColumnModel().getColumn(0).setMaxWidth(28);
        list.getColumnModel().getColumn(1).setPreferredWidth(140);
        DefaultTableCellRenderer hdr = new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean s, boolean f, int r, int c) {
                Component comp = super.getTableCellRendererComponent(t, v, s, f, r, c);
                boolean dev = listModel.rows.get(r) instanceof Device;
                comp.setFont(comp.getFont().deriveFont(dev ? Font.BOLD : Font.PLAIN));
                return comp;
            }
        };
        list.getColumnModel().getColumn(1).setCellRenderer(hdr); list.getColumnModel().getColumn(2).setCellRenderer(hdr);
        list.getColumnModel().getColumn(0).setCellRenderer(new DefaultTableCellRenderer() {
            final JCheckBox cb = new JCheckBox();
            @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean s, boolean f, int r, int c) {
                if (v == null) return super.getTableCellRendererComponent(t, "", s, f, r, c);
                cb.setSelected((Boolean) v); cb.setHorizontalAlignment(SwingConstants.CENTER); cb.setOpaque(false); return cb;
            }
        });
        JPanel left = new JPanel(new BorderLayout(0, 4)); left.setBorder(new EmptyBorder(6, 6, 6, 0));
        left.add(new JLabel("Tick the channels to graph (and record):"), BorderLayout.NORTH);
        left.add(new JScrollPane(list));
        JButton clear = new JButton("Clear all"); clear.addActionListener(e -> { mgr.cfg.set("plot", ""); listModel.fireTableDataChanged(); win.meter.refresh(); });
        left.add(clear, BorderLayout.SOUTH);

        JPanel right = new JPanel(new BorderLayout()); right.setBorder(new EmptyBorder(6, 6, 6, 6));
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        bar.add(new JLabel("Window")); bar.add(window); bar.add(separate); bar.add(pause);
        bar.add(Box.createHorizontalStrut(30)); bar.add(new JLabel("Log rate")); bar.add(rate); bar.add(record); bar.add(recLbl);
        right.add(bar, BorderLayout.NORTH); right.add(plot);
        window.setSelectedItem((int) mgr.cfg.getD("window", 30) + " s");
        rate.setSelectedItem((int) mgr.cfg.getD("log_hz", 10) + " Hz");
        separate.setSelected(mgr.cfg.getD("separate", 0) != 0);
        window.addActionListener(e -> mgr.cfg.set("window", span()));
        separate.addActionListener(e -> { mgr.cfg.set("separate", separate.isSelected() ? 1 : 0); plot.repaint(); });
        pause.addActionListener(e -> pause.setText(pause.isSelected() ? "Resume" : "Pause"));
        record.addActionListener(e -> { if (record.isSelected()) startRecord(); else stopRecord(); });
        logTimer = new Timer(100, e -> logRow());

        JSplitPane sp = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right); sp.setDividerLocation(300);
        add(sp);
        rebuildList();
    }

    int span() { return Integer.parseInt(((String) window.getSelectedItem()).split(" ")[0]); }

    void rebuildList() {
        listModel.rows.clear();
        for (Device d : mgr.devices) {
            if (!d.use) continue;
            listModel.rows.add(d); listModel.rows.addAll(d.channels.values());
        }
        listModel.fireTableDataChanged(); plot.repaint();
    }

    List<Channel> plotted() {
        List<Channel> r = new ArrayList<>();
        for (String k : mgr.cfg.list("plot")) { Channel c = mgr.channel(k); if (c != null) r.add(c); }
        return r;
    }

    void refresh() {
        if (list.getRowCount() > 0 && !list.isEditing()) listModel.fireTableRowsUpdated(0, list.getRowCount() - 1);
        if (out != null) recLbl.setText(String.format("  %s  %d rows  %.0f s", outFile.getName(), rows, Manager.now() - recT0));
        if (!pause.isSelected()) plot.repaint();
    }

    // ------------------------------------------------------------------ CSV
    void startRecord() {
        recChs = plotted();
        if (recChs.isEmpty()) { JOptionPane.showMessageDialog(this, "Tick the channels to record first.", CanBench.APP, JOptionPane.INFORMATION_MESSAGE); record.setSelected(false); return; }
        JFileChooser fc = new JFileChooser(mgr.cfg.get("rec_dir", System.getProperty("user.home")));
        fc.setSelectedFile(new File(fc.getCurrentDirectory(), "canbench_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) + ".csv"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) { record.setSelected(false); return; }
        startRecord(fc.getSelectedFile());
    }

    void startRecord(File f) {
        recChs = plotted();
        try {
            outFile = f; out = Files.newBufferedWriter(f.toPath(), StandardCharsets.UTF_8);
            StringBuilder h = new StringBuilder("time,elapsed_s");
            for (Channel c : recChs) h.append(",\"").append(mgr.chName(c)).append(" [").append(mgr.chUnit(c)).append("]\"");
            out.write(h.append("\n").toString());
        } catch (Exception e) {
            JOptionPane.showMessageDialog(this, "Could not create the file:\n" + e.getMessage(), CanBench.APP, JOptionPane.ERROR_MESSAGE);
            record.setSelected(false); out = null; return;
        }
        mgr.cfg.set("rec_dir", f.getParent());
        int hz = Integer.parseInt(((String) rate.getSelectedItem()).split(" ")[0]); mgr.cfg.set("log_hz", hz);
        rows = 0; recT0 = Manager.now();
        logTimer.setDelay(1000 / hz); logTimer.setInitialDelay(0); logTimer.start();
        rate.setEnabled(false); record.setSelected(true); record.setText("■ Stop"); record.setForeground(CanBench.RED);
    }

    void logRow() {
        if (out == null) return;
        double now = Manager.now();
        StringBuilder s = new StringBuilder(LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME).substring(0, 23));
        s.append(',').append(String.format("%.3f", now - recT0));
        for (Channel c : recChs) {
            Double v = mgr.chValue(c);
            s.append(',');
            if (v == null || now - c.t > Devices.STALE_S) continue;
            if (c.digital) s.append(c.raw.intValue());
            else s.append(String.format("%." + (mgr.chDecimals(c) + 2) + "f", v));
        }
        try { out.write(s.append('\n').toString()); if (++rows % 50 == 0) out.flush(); } catch (Exception e) { stopRecord(); }
    }

    void stopRecord() {
        logTimer.stop(); rate.setEnabled(true);
        if (out != null) {
            try { out.close(); } catch (Exception ignored) {}
            recLbl.setText(String.format("  saved %s (%d rows)", outFile.getName(), rows));
        }
        out = null; record.setSelected(false); record.setText("● Record"); record.setForeground(null);
    }

    // ================================================================================================ plot
    final class PlotPanel extends JComponent {
        PlotPanel() { setBackground(Color.WHITE); setOpaque(true); }

        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(Color.WHITE); g.fillRect(0, 0, getWidth(), getHeight());
            List<Channel> chs = plotted();
            double now = Manager.now(), span = span();
            if (chs.isEmpty()) {
                g.setColor(Color.GRAY);
                g.drawString("Tick channels on the left (or click tiles in the Multimeter)", 40, 40);
                g.dispose(); return;
            }
            List<double[][]> data = new ArrayList<>();
            for (Channel c : chs) {
                double[][] tv = c.ring == null ? new double[][] {new double[0], new double[0]} : c.ring.since(now - span);
                double gn = mgr.chGain(c), of = mgr.chOffset(c);
                for (int i = 0; i < tv[0].length; i++) { tv[0][i] -= now; tv[1][i] = tv[1][i] * gn + of; }
                data.add(tv);
            }
            int W = getWidth(), H = getHeight(), L = 70, R = 14, T = 10, B = 34;
            if (separate.isSelected()) {
                int n = chs.size(), ph = (H - T - B) / n;
                for (int i = 0; i < n; i++)
                    drawPlot(g, L, T + i * ph, W - L - R, ph - 8, span, java.util.Collections.singletonList(data.get(i)), List.of(chs.get(i)), i, i == n - 1, mgr.chName(chs.get(i)));
            } else drawPlot(g, L, T, W - L - R, H - T - B, span, data, chs, 0, true, null);
            g.dispose();
        }

        void drawPlot(Graphics2D g, int x0, int y0, int w, int h, double span, List<double[][]> data, List<Channel> chs, int colorBase, boolean xLabels, String ylabel) {
            if (h < 20 || w < 50) return;
            double lo = Double.POSITIVE_INFINITY, hi = Double.NEGATIVE_INFINITY;
            for (double[][] tv : data) for (double v : tv[1]) if (!Double.isNaN(v)) { lo = Math.min(lo, v); hi = Math.max(hi, v); }
            if (lo == Double.POSITIVE_INFINITY) { lo = 0; hi = 1; }
            if (hi - lo < 1e-9) { double m = Math.max(Math.abs(lo) * 0.05, 0.5); lo -= m; hi += m; }
            double pad = (hi - lo) * 0.06; lo -= pad; hi += pad;
            final double flo = lo, fhi = hi;
            g.setColor(new Color(0xFCFCFC)); g.fillRect(x0, y0, w, h);
            g.setFont(getFont().deriveFont(11f)); FontMetrics fm = g.getFontMetrics();
            // grid + y ticks
            double step = niceStep((hi - lo) / Math.max(2, h / 45.0));
            for (double v = Math.ceil(lo / step) * step; v <= hi; v += step) {
                int y = (int) (y0 + h - (v - lo) / (hi - lo) * h);
                g.setColor(new Color(0xE6E6E6)); g.drawLine(x0, y, x0 + w, y);
                g.setColor(Color.DARK_GRAY); String s = fmt(v, step); g.drawString(s, x0 - 6 - fm.stringWidth(s), y + 4);
            }
            double xs = niceStep(span / Math.max(2, w / 90.0));
            for (double t = -Math.floor(span / xs) * xs; t <= 0.0001; t += xs) {
                int x = (int) (x0 + (t + span) / span * w);
                g.setColor(new Color(0xE6E6E6)); g.drawLine(x, y0, x, y0 + h);
                if (xLabels) { g.setColor(Color.DARK_GRAY); String s = fmt(t, xs); g.drawString(s, x - fm.stringWidth(s) / 2, y0 + h + 14); }
            }
            if (xLabels) { g.setColor(Color.DARK_GRAY); g.drawString("time (s)", x0 + w / 2 - 20, y0 + h + 28); }
            g.setColor(new Color(0xB0B0B0)); g.drawRect(x0, y0, w, h);
            if (ylabel != null) {
                Graphics2D g2 = (Graphics2D) g.create(); g2.translate(14, y0 + h / 2); g2.rotate(-Math.PI / 2);
                g2.setColor(Color.DARK_GRAY); g2.drawString(ylabel, -fm.stringWidth(ylabel) / 2, 0); g2.dispose();
            }
            // curves (min/max per pixel column when there are more points than pixels)
            Shape clip = g.getClip(); g.clipRect(x0, y0, w + 1, h + 1);
            for (int i = 0; i < data.size(); i++) {
                double[] t = data.get(i)[0], v = data.get(i)[1];
                g.setColor(COLS[(colorBase + i) % COLS.length]); g.setStroke(new BasicStroke(2f));
                Path2D.Double p = new Path2D.Double(); boolean pen = false;
                int lastPx = Integer.MIN_VALUE; double mn = 0, mx = 0;
                for (int k = 0; k < t.length; k++) {
                    if (Double.isNaN(v[k])) { pen = false; continue; }
                    double x = x0 + (t[k] + span) / span * w, y = y0 + h - (v[k] - flo) / (fhi - flo) * h;
                    int px = (int) x;
                    if (t.length > 2 * w && pen && px == lastPx) { mn = Math.min(mn, y); mx = Math.max(mx, y); continue; }
                    if (t.length > 2 * w && pen && mn != mx) { p.lineTo(lastPx, mn); p.lineTo(lastPx, mx); }
                    if (!pen) { p.moveTo(x, y); pen = true; } else p.lineTo(x, y);
                    lastPx = px; mn = mx = y;
                }
                g.draw(p);
            }
            g.setClip(clip);
            // legend
            if (ylabel == null) {
                int ly = y0 + 8;
                for (int i = 0; i < chs.size(); i++) {
                    Channel c = chs.get(i);
                    String s = mgr.chName(c) + " [" + (mgr.chUnit(c).isEmpty() ? "0/1" : mgr.chUnit(c)) + "]";
                    g.setColor(new Color(255, 255, 255, 220)); g.fillRect(x0 + 8, ly, fm.stringWidth(s) + 34, 16);
                    g.setColor(COLS[i % COLS.length]); g.fillRect(x0 + 12, ly + 7, 20, 3);
                    g.setColor(Color.DARK_GRAY); g.drawString(s, x0 + 38, ly + 12);
                    ly += 17;
                }
            }
        }

        double niceStep(double raw) {
            double e = Math.pow(10, Math.floor(Math.log10(raw))), f = raw / e;
            return (f < 1.5 ? 1 : f < 3 ? 2 : f < 7 ? 5 : 10) * e;
        }

        String fmt(double v, double step) {
            int dec = Math.max(0, (int) Math.ceil(-Math.log10(step) + 0.0001));
            if (Math.abs(v) < step / 1e6) v = 0;
            return String.format("%." + dec + "f", v);
        }
    }
}
