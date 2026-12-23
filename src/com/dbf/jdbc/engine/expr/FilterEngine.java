package com.dbf.jdbc.engine.expr;

import java.sql.SQLException;
import java.util.List;

import com.dbf.jdbc.sql.ast.ExpressionNode;
import com.dbf.jdbc.storage.DbfField;

/**
 * Tests a WHERE condition against full (unprojected) table rows. Evaluation is done by
 * {@link RowExpressionEvaluator}, so a condition means the same in a plain scan, a join, an
 * aggregate and a DML statement.
 */
public class FilterEngine {
    private final ExpressionNode condition;
    private final RowExpressionEvaluator evaluator;

    public FilterEngine(ExpressionNode condition, List<DbfField> fields) {
        this.condition = condition;
        String[] names = new String[fields == null ? 0 : fields.size()];
        for (int i = 0; i < names.length; i++) {
            names[i] = fields.get(i).getName();
        }
        this.evaluator = new RowExpressionEvaluator(names);
    }

    /**
     * @param fullRow the complete record (all DBF fields, in file order)
     * @param recno   the 1-based record number, or -1 if not applicable
     */
    public boolean matches(Object[] fullRow, int recno) throws SQLException {
        return evaluator.matches(condition, fullRow, recno);
    }
}
