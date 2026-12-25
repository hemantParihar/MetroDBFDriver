package com.dbf.jdbc.engine.expr;

import java.sql.Types;
import java.util.List;
import java.util.Locale;

import com.dbf.jdbc.engine.function.FunctionLibrary;
import com.dbf.jdbc.sql.ast.ExpressionNode;
import com.dbf.jdbc.sql.parser.TokenType;
import com.dbf.jdbc.storage.DbfField;
import com.dbf.jdbc.storage.DbfType;

/**
 * Works out the column type of a SELECT item before any row is read, for the result set's
 * metadata. The only place that does so: plain, joined and grouped queries must agree.
 *
 * <p>Types are DBF codes: C text, N number, D date, T timestamp, L logical. When an
 * expression can give different types ({@code IIF(x, 5, 'none')}) it is text, and NULL takes
 * the type of the other values, both as in Jet.
 */
public final class ExpressionTypes {

    /** Type of the literal NULL: fits any other type. */
    private static final char UNKNOWN = '?';

    private ExpressionTypes() {
    }

    /**
     * The output column for {@code expr}. A plain column keeps its type and size.
     *
     * @param columns resolves column names to positions in {@code fields}
     * @param fields  the input columns; may be null
     */
    public static DbfField field(ExpressionNode expr, String name, RowExpressionEvaluator columns,
            List<DbfField> fields) {
        DbfField source = sourceField(expr, columns, fields);
        if (source != null) {
            return field(name, source.getType(), source.getLength(), source.getDecimalCount());
        }
        switch (typeOf(expr, columns, fields)) {
            case 'N': return field(name, 'N', 18, 4);
            case 'D': return field(name, 'D', 8, 0);
            case 'T': return field(name, 'T', 23, 0);
            case 'L': return field(name, 'L', 1, 0);
            default:  return field(name, 'C', 254, 0);
        }
    }

    public static DbfField field(String name, char type, int length, int decimals) {
        DbfField f = new DbfField();
        f.setName(name);
        f.setType(type);
        f.setLength(length);
        f.setDecimalCount(decimals);
        return f;
    }

    private static boolean isRecno(ExpressionNode expr) {
        return expr.isRecno() || (expr.isColumn() && "RECNO".equalsIgnoreCase(expr.getColumnName()));
    }

    private static DbfField sourceField(ExpressionNode expr, RowExpressionEvaluator columns,
            List<DbfField> fields) {
        if (expr == null || fields == null || !expr.isColumn() || isRecno(expr)) {
            return null;
        }
        int i = columns.columnIndex(expr.getTableName(), expr.getColumnName());
        return i >= 0 && i < fields.size() ? fields.get(i) : null;
    }

    private static char typeOf(ExpressionNode expr, RowExpressionEvaluator columns, List<DbfField> fields) {
        if (expr == null) {
            return UNKNOWN;
        }
        if (isRecno(expr)) {
            return 'N';
        }
        if (expr.isAggregate()) {
            switch (expr.getAggregateFunction()) {
                case "COUNT":
                case "SUM":
                case "AVG":
                    return 'N';
                default: // MIN, MAX, FIRST, LAST
                    return typeOf(expr.getAggregateArg(), columns, fields);
            }
        }
        if (expr.isFunction()) {
            return functionType(expr, columns, fields);
        }
        if (expr.isLiteral()) {
            return literalType(expr);
        }
        if (expr.isColumn()) {
            DbfField source = sourceField(expr, columns, fields);
            return source == null ? 'C' : general(source.getType());
        }
        switch (expr.getType()) {
            case EQ: case NE: case LT: case GT: case LE: case GE:
            case AND: case OR: case NOT: case LIKE:
                return 'L';
            case PLUS: {
                // + also joins text
                char l = typeOf(expr.getLeft(), columns, fields);
                char r = typeOf(expr.getRight(), columns, fields);
                return (l == 'N' || l == UNKNOWN) && (r == 'N' || r == UNKNOWN) ? 'N' : 'C';
            }
            case MINUS: case MULTIPLY: case STAR: case DIVIDE:
                return 'N';
            default:
                return 'C';
        }
    }

    private static char functionType(ExpressionNode call, RowExpressionEvaluator columns,
            List<DbfField> fields) {
        List<ExpressionNode> args = call.getArguments();
        int n = args == null ? 0 : args.size();
        char type = UNKNOWN;
        switch (call.getFunctionName().toUpperCase(Locale.ROOT)) {
            // the result is one of the arguments
            case "ISNULL":
                if (n == 1) {
                    return 'L';
                }
                return common(args, 0, 1, columns, fields);
            case "NVL":
            case "COALESCE":
            case "GREATEST":
            case "LEAST":
                return common(args, 0, 1, columns, fields);
            case "IIF":
            case "NVL2":
                return common(args, 1, 1, columns, fields);
            case "NULLIF":
                return n == 0 ? 'C' : typeOf(args.get(0), columns, fields);
            case "DECODE": // DECODE(expr, search, result, ..., [default])
                type = common(args, 2, 2, columns, fields);
                return n % 2 == 0 && n > 0
                    ? common(type, typeOf(args.get(n - 1), columns, fields)) : type;
            case "CAST":
                return n < 2 ? 'C' : FunctionLibrary.castType(args.get(1).getValue());
            default:
                return FunctionLibrary.resultType(call.getFunctionName());
        }
    }

    /** Common type of the arguments {@code from}, {@code from + step}, ... */
    private static char common(List<ExpressionNode> args, int from, int step,
            RowExpressionEvaluator columns, List<DbfField> fields) {
        char type = UNKNOWN;
        for (int i = from; args != null && i < args.size(); i += step) {
            type = common(type, typeOf(args.get(i), columns, fields));
        }
        return type;
    }

    private static char common(char a, char b) {
        return a == UNKNOWN ? b : b == UNKNOWN || a == b ? a : 'C';
    }

    private static char literalType(ExpressionNode expr) {
        Object value = expr.getLiteralValue();
        if (value instanceof Boolean) {
            return 'L';
        }
        if (value instanceof Number || expr.getType() == TokenType.NUMBER) {
            return 'N';
        }
        return expr.getType() == TokenType.NULL ? UNKNOWN : 'C';
    }

    /** C, N, D, T or L for any DBF type code. */
    private static char general(char dbfType) {
        switch (DbfType.sqlType(dbfType)) {
            case Types.NUMERIC:   return 'N';
            case Types.DATE:      return 'D';
            case Types.TIMESTAMP: return 'T';
            case Types.BOOLEAN:   return 'L';
            default:              return 'C';
        }
    }
}
