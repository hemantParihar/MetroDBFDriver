// FromNode.java
package com.dbf.jdbc.sql.ast;

/**
 * The FROM source of a query: a table (with optional alias) or a derived table (subquery) with alias.
 */
public class FromNode extends ASTNode {
    private String tableName;
    private String alias;
    // Derived table: FROM (SELECT ...) alias. When set, this FROM source is a
    // subquery whose rows are materialized and exposed under {@code alias}.
    private SelectNode subquery;

    public FromNode() {
        super(null);
    }

    public void setTableName(String tableName) {
        this.tableName = tableName;
    }

    public String getTableName() {
        return tableName;
    }

    /** True when this FROM source is a derived table (subquery) rather than a real table. */
    public boolean isSubquery() {
        return subquery != null;
    }

    public SelectNode getSubquery() {
        return subquery;
    }

    public void setSubquery(SelectNode subquery) {
        this.subquery = subquery;
    }
    
    public String getAlias() {
        return alias;
    }
    
    public void setAlias(String alias) {
        this.alias = alias;
    }
}