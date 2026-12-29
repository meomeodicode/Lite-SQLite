package lite.sqlite.cli;
import java.util.List;

import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class TableDto {
    
    private List<String> columnNames;
    private List<List<String>> rowValues;
    private String errorMessage;
    private int updateCount = -1; 
    /** Where each row of {@link #rowValues} is stored, in the same order; null when the rows are not table rows. */
    private List<RowAddress> rowAddresses;

    public TableDto(List<String> columnNames, List<List<String>> rowValues) {
        this.columnNames = columnNames;
        this.rowValues = rowValues;
        this.errorMessage = null;
    }

    public TableDto(String message) {
        this.errorMessage = message;
    }

    public TableDto(String columnName, String message) {
        this.columnNames = List.of(columnName);
        this.rowValues = List.of(List.of(message));
        this.errorMessage = null;
    }
    
    public static TableDto forError(String errorMessage) {
        return new TableDto("ERROR: " + errorMessage);
    }
    
    public static TableDto forUpdateResult(int affectedRows) {
        return new TableDto(List.of("result"), List.of(List.of(affectedRows + " row(s) affected")));
    } 

    public static TableDto forIndexResult(String columnName) {
        return new TableDto(columnName, "indexed");
    }
    
    public List<List<String>> getRows() {
        return rowValues;
    } 
}
