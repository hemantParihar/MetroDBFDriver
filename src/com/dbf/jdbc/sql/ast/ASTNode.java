package com.dbf.jdbc.sql.ast;

import java.util.ArrayList;
import java.util.List;

import com.dbf.jdbc.sql.parser.Token;
import com.dbf.jdbc.sql.parser.TokenType;

/**
 * Abstract Syntax Tree node for parsed SQL
 */
public abstract class ASTNode {
    private final Token token;
    private final List<ASTNode> children = new ArrayList<>();
    
    public ASTNode(Token token) {
        this.token = token;
    }
    
    public Token getToken() {
        return token;
    }
    
    public void addChild(ASTNode child) {
        children.add(child);
    }
    
    public String getValue() {
        return token != null ? token.getValue() : null;
    }
    
    public TokenType getType() {
        return token != null ? token.getType() : TokenType.UNKNOWN;
    }
}