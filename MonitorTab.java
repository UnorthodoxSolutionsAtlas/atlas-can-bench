package atlas.canbench;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Every ID on the bus with its owner, data and rate; send any frame by hand. */
final class MonitorTab extends JPanel {
    final CanBench win; final Manager mgr;
    final JCheckBox unknownOnly = new JCheckBox("Unknown IDs only");
    final JTextField txId = new JTextField("7F0", 5), txData = new JTextField("01", 18);
    final List<Manager.IdRec> rows = new ArrayList<>();
    static final String[] COLS = {"ID", "Owner", "DLC", "Data", "Count", "Rate (Hz)"};

    final AbstractTableModel model = new AbstractTableModel() {
        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return COLS.length; }
        @Override public String getColumnName(int c) { return COLS[c]; }
        @Override public Object getValueAt(int r, int c) {
            Manager.IdRec x = rows.get(r);
            return switch (c) {
                case 0 -> x.ext ? String.format("%08X", x.id) : String.format("%03X", x.id);
                case 1 -> x.owner == null || x.owner.isEmpty() ? "unknown" : x.owner;
                case 2 -> String.valueOf(x.data.length);
                case 3 -> Devices.hex(x.data, " ");
                case 4 -> String.valueOf(x.count);
                default -> String.format("%.1f", x.rate);
            };
        }
    };
    final JTable table = new JTable(model);

    MonitorTab(CanBench win) {
        super(new BorderLayout(0, 6));
        this.win = win; this.mgr = win.mgr;
        setBorder(new EmptyBorder(6, 6, 6, 6));
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        bar.add(unknownOnly);
        JButton clear = new JButton("Clear"); clear.addActionListener(e -> { mgr.ids.clear(); refresh(); }); bar.add(clear);
        bar.add(Box.createHorizontalStrut(30));
        bar.add(new JLabel("Send frame   ID (hex)")); bar.add(txId); bar.add(new JLabel("Data (hex)")); bar.add(txData);
        JButton send = new JButton("Send"); send.addActionListener(e -> send()); bar.add(send);
        add(bar, BorderLayout.NORTH);
        table.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13)); table.setRowHeight(20);
        int[] w = {90, 200, 50, 260, 90, 90};
        for (int i = 0; i < w.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(w[i]);
        table.getColumnModel().getColumn(1).setCellRenderer(new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean s, boolean f, int r, int c) {
                Component comp = super.getTableCellRendererComponent(t, v, s, f, r, c);
                if (!s) comp.setForeground("unknown".equals(v) ? new Color(0xB03A2E) : Color.BLACK);
                return comp;
            }
        });
        table.setToolTipText("Right-click an unknown ID to add it as a node");
        table.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) { popup(e); }
            @Override public void mouseReleased(MouseEvent e) { popup(e); }
        });
        add(new JScrollPane(table));
    }

    void popup(MouseEvent e) {
        if (!e.isPopupTrigger()) return;
        int r = table.rowAtPoint(e.getPoint());
        if (r < 0 || r >= rows.size()) return;
        int node = rows.get(r).id >> 8;
        if (rows.get(r).ext || node < 1 || node > 7) return;
        JPopupMenu m = new JPopupMenu();
        JMenuItem a = new JMenuItem(String.format("Add node %d (0x%03X) as...", node, node << 8));
        a.addActionListener(ev -> win.hw.addManual(node));
        m.add(a); m.show(table, e.getX(), e.getY());
    }

    void send() {
        try {
            int id = Integer.parseInt(txId.getText().trim(), 16);
            String h = txData.getText().replaceAll("[\\s,]", "");
            if (id > 0x7FF || h.length() % 2 != 0 || h.length() > 16) throw new NumberFormatException();
            byte[] d = new byte[h.length() / 2];
            for (int i = 0; i < d.length; i++) d[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
            if (mgr.link == null) { JOptionPane.showMessageDialog(this, "Connect to the bus first.", CanBench.APP, JOptionPane.INFORMATION_MESSAGE); return; }
            mgr.send(id, d);
        } catch (NumberFormatException ex) {
            JOptionPane.showMessageDialog(this, "ID must be 000-7FF hex and data up to 8 bytes hex, e.g. 01 02 0A", CanBench.APP, JOptionPane.WARNING_MESSAGE);
        }
    }

    void refresh() {
        rows.clear();
        for (Manager.IdRec r : mgr.ids.values()) if (!unknownOnly.isSelected() || r.owner == null || r.owner.isEmpty()) rows.add(r);
        rows.sort(Comparator.comparingInt((Manager.IdRec r) -> r.ext ? 1 : 0).thenComparingInt(r -> r.id));
        model.fireTableDataChanged();
    }
}
