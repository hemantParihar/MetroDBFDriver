// ColumnNode.java
package com.dbf.jdbc.sql.ast;

import com.dbf.jdbc.sql.parser.Token;
import com.dbf.jdbc.sql.parser.TokenType;

/**
 * One select-list item: a column, a qualified star (TABLE.*), * or a computed expression, with its alias.
 */
public class ColumnNode extends ASTNode {
    private boolean isStar;
    private String alias;
    private String tableName;
    private String columnName;
    private ExpressionNode expression; // non-null for computed select items (0, ISNULL(x), a+b)

    public ColumnNode(Token token) {
        super(token);
        this.isStar = token.getType() == TokenType.STAR;
    }

    public ExpressionNode getExpression() {
        return expression;
    }

    public void setExpression(ExpressionNode expression) {
        this.expression = expression;
    }

    public boolean isExpression() {
        return expression != null;
    }
    
    public boolean isStar() {
        return isStar;
    }
    
    public String getColumnName() {
        return getValue();
    }
    
    public String getAlias() {
        return alias;
    }
    
    public void setAlias(String alias) {
        this.alias = alias;
    }
    
    public String getTableName() {
        return tableName;
    }
    
    public void setTableName(String tableName) {
        this.tableName = tableName;
    }

	public void setColumnName(String columnName) {
		this.columnName = columnName;
	}
}
