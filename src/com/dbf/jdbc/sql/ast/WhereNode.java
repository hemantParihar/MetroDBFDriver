package com.dbf.jdbc.sql.ast;

/**
 * WHERE clause: the row filter condition.
 */
public class WhereNode extends ASTNode {
    private ExpressionNode condition;
    
    public WhereNode() {
        super(null);
    }
    
    public void setCondition(ExpressionNode condition) {
        this.condition = condition;
        addChild(condition);
    }
    
    public ExpressionNode getCondition() {
        return condition;
    }
}
