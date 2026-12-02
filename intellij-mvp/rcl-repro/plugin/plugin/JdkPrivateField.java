package plugin;

import javax.swing.table.TableModel;
import javax.swing.table.TableRowSorter;
import javax.swing.table.TableStringConverter;

import lib.Task;

/**
 * Calls a setter of a JDK class that the image has no code for, then compiled code of the image reads
 * the private field that it wrote and that nothing in the image writes.
 */
public class JdkPrivateField implements Task {
    static final class Upper extends TableStringConverter {
        @Override
        public String toString(TableModel model, int row, int column) {
            return String.valueOf(model.getValueAt(row, column)).toUpperCase();
        }
    }

    @Override
    public String run() {
        TableRowSorter<TableModel> sorter = new TableRowSorter<>();
        sorter.setStringConverter(new Upper());
        TableStringConverter converter = lib.Desktop.stringConverter(sorter);
        return "field " + (converter == null ? "null" : converter.getClass().getSimpleName());
    }
}
