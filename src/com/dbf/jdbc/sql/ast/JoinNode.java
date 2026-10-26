package com.dbf.jdbc.sql.ast;

import com.dbf.jdbc.sql.parser.TokenType;

/**
 * One JOIN of the FROM clause: join type, right-hand table or subquery, alias and ON condition.
 */
public class JoinNode extends ASTNode {
    private JoinType joinType;
    private String rightTable;
    private ExpressionNode condition;
    private String rightTableAlias;
    // Derived table on the right side: JOIN (SELECT ...) alias ON ...
    private SelectNode rightSubquery;

    public JoinNode() {
        super(null);
    }

    /** True when the right side of this join is a derived table (subquery). */
    public boolean isSubquery() {
        return rightSubquery != null;
    }

    public SelectNode getRightSubquery() {
        return rightSubquery;
    }

    public void setRightSubquery(SelectNode rightSubquery) {
        this.rightSubquery = rightSubquery;
    }
    
    public JoinType getJoinType() {
        return joinType;
    }
    
    public void setJoinType(JoinType type) {
        this.joinType = type;
    }
    
    // For backward compatibility with parser that uses setType
    public void setType(JoinType type) {
        this.joinType = type;
    }
    
    public String getRightTable() {
        return rightTable;
    }
    
    public void setRightTable(String table) {
        this.rightTable = table;
    }
    
    public ExpressionNode getCondition() {
        return condition;
    }
    
    public void setCondition(ExpressionNode condition) {
        this.condition = condition;
        if (condition != null) addChild(condition);
    }
    
    public String getRightTableAlias() {
        return rightTableAlias;
    }
    
    public void setRightTableAlias(String alias) {
        this.rightTableAlias = alias;
    }
    
    @Override
    public TokenType getType() {
        return TokenType.JOIN;
    }
}

