package com.dbf.jdbc.sql.parser;

import java.io.IOException;
import java.io.Reader;
import java.util.*;

/**
 * Tokenizer for the driver's SQL dialect: keywords, identifiers (incl. `quoted` and [quoted]),
 * numbers, 'string' and "string" literals ('' and backslash escapes), MS Access #date#
 * literals (normalised to yyyy-MM-dd) and PreparedStatement parameter markers.
 */
public class Lexer {
    private final Reader reader;
    private int currentChar;
    private int line = 1;
    private int column = 0;
    private final List<Token> tokens = new ArrayList<>();
    private int tokenIndex = 0;

    private static final Map<String, TokenType> keywords = new HashMap<>();

    static {
        // Keywords - WITHOUT parentheses
        keywords.put("select", TokenType.SELECT);
        keywords.put("from", TokenType.FROM);
        keywords.put("where", TokenType.WHERE);
        keywords.put("and", TokenType.AND);
        keywords.put("or", TokenType.OR);
        keywords.put("not", TokenType.NOT);
        keywords.put("order", TokenType.ORDER);
        keywords.put("by", TokenType.BY);
        keywords.put("asc", TokenType.ASC);
        keywords.put("desc", TokenType.DESC);
        keywords.put("insert", TokenType.INSERT);
        keywords.put("into", TokenType.INTO);
        keywords.put("values", TokenType.VALUES);
        keywords.put("update", TokenType.UPDATE);
        keywords.put("set", TokenType.SET);
        keywords.put("delete", TokenType.DELETE);
        keywords.put("like", TokenType.LIKE);
        keywords.put("in", TokenType.IN);
        keywords.put("between", TokenType.BETWEEN);
        keywords.put("is", TokenType.IS);
        keywords.put("null", TokenType.NULL);
        keywords.put("create", TokenType.CREATE);
        keywords.put("drop", TokenType.DROP);
        keywords.put("table", TokenType.TABLE);
        keywords.put("recno", TokenType.RECNO);
        keywords.put("count", TokenType.COUNT);
        keywords.put("sum", TokenType.SUM);
        keywords.put("avg", TokenType.AVG);
        keywords.put("max", TokenType.MAX);
        keywords.put("min", TokenType.MIN);
        keywords.put("join", TokenType.JOIN);
        keywords.put("inner", TokenType.INNER);
        keywords.put("left", TokenType.LEFT);
        keywords.put("right", TokenType.RIGHT);
        keywords.put("full", TokenType.FULL);
        keywords.put("on", TokenType.ON);
        keywords.put("group", TokenType.GROUP);
        keywords.put("having", TokenType.HAVING);
    }

    public Lexer(Reader reader) throws IOException {
        this.reader = reader;
        advance();
        tokenize();
    }

    private void advance() throws IOException {
        currentChar = reader.read();
        if (currentChar != -1) {
            column++;
        }
    }

    private void tokenize() throws IOException {
        while (currentChar != -1) {
            // Skip whitespace
            if (Character.isWhitespace(currentChar)) {
                if (currentChar == '\n') {
                    line++;
                    column = 0;
                }
                advance();
                continue;
            }

            // Identifiers and keywords (letters, underscore, and parentheses for functions)
            if (Character.isLetter(currentChar) || currentChar == '_') {
                readIdentifierOrKeyword();
                continue;
            }

            // Numbers. A leading '-' is part of a negative literal only when a
            // value does NOT immediately precede it; after a value (number,
            // identifier, ')', string) a '-' is the binary subtraction operator,
            // so e.g. MAX(V)-1 and col-1 parse as subtraction, not "value, -1".
            if (Character.isDigit(currentChar)
                    || (currentChar == '-' && lookaheadIsDigit() && !previousIsValue())) {
                readNumber();
                continue;
            }

            // String literals
            if (currentChar == '\'' || currentChar == '"') {
                readString();
                continue;
            }

            // MS-Access date literal: #yyyy-mm-dd# (or #mm/dd/yyyy#)
            if (currentChar == '#') {
                readDateLiteral();
                continue;
            }

            // PreparedStatement parameter marker ?k -> the bound value as a literal token
            if (currentChar == '?' && lookaheadIsDigit()) {
                readParameter();
                continue;
            }

            // Quoted identifiers: `name` (MySQL) or [name] (MS Access / SQL Server).
            // Always an identifier, never a keyword.
            if (currentChar == '`') {
                readQuotedIdentifier('`');
                continue;
            }
            if (currentChar == '[') {
                readQuotedIdentifier(']');
                continue;
            }

            // Single character tokens and operators
            readSymbol();
        }

        tokens.add(new Token(TokenType.EOF, null, line, column));
    }

    /** True if the previously emitted token is a value (so a following '-' is binary minus). */
    private boolean previousIsValue() {
        if (tokens.isEmpty()) {
            return false;
        }
        TokenType t = tokens.get(tokens.size() - 1).getType();
        return t == TokenType.NUMBER || t == TokenType.IDENTIFIER
            || t == TokenType.STRING || t == TokenType.RPAREN || t == TokenType.RECNO;
    }

    private boolean lookaheadIsDigit() throws IOException {
        return Character.isDigit(peek());
    }

    /** The character after the current one, without consuming it (-1 at end). */
    private int peek() throws IOException {
        reader.mark(1);
        int next = reader.read();
        reader.reset();
        return next;
    }

    /**
     * Reads a PreparedStatement marker {@code ?k} and emits the value bound to parameter k
     * (see {@link ParameterBinding}) as a literal token: NULL, a NUMBER in plain decimal form,
     * or a STRING (text as-is; dates as yyyy-MM-dd like #date# literals; booleans as
     * "true"/"false", which is how logical fields compare).
     */
    private void readParameter() throws IOException {
        int startLine = line;
        int startCol = column;
        StringBuilder sb = new StringBuilder("?");
        advance(); // skip '?'
        while (currentChar != -1 && Character.isDigit(currentChar)) {
            sb.append((char) currentChar);
            advance();
        }
        Object value = ParameterBinding.valueOfMarker(sb.toString());
        Token token;
        if (value == null) {
            token = new Token(TokenType.NULL, "NULL", startLine, startCol);
        } else if (value instanceof Number) {
            token = new Token(TokenType.NUMBER, ParameterBinding.numberText((Number) value),
                startLine, startCol);
        } else if (value instanceof java.sql.Time) {
            token = new Token(TokenType.STRING, value.toString(), startLine, startCol);
        } else if (value instanceof java.util.Date) {
            token = new Token(TokenType.STRING, ParameterBinding.dateText((java.util.Date) value),
                startLine, startCol);
        } else if (value instanceof byte[]) {
            token = new Token(TokenType.STRING,
                new String((byte[]) value, java.nio.charset.StandardCharsets.ISO_8859_1),
                startLine, startCol);
        } else {
            token = new Token(TokenType.STRING, value.toString(), startLine, startCol);
        }
        tokens.add(token);
    }

    /** Reads a name; reserved words (SELECT, FROM, ...) become keyword tokens. */
    private void readIdentifierOrKeyword() throws IOException {
        int startLine = line;
        int startCol = column;
        StringBuilder sb = new StringBuilder();

        while (currentChar != -1 && (Character.isLetterOrDigit(currentChar) || currentChar == '_')) {
            sb.append((char) currentChar);
            advance();
        }

        String value = sb.toString();
        String lower = value.toLowerCase(java.util.Locale.ROOT);

        TokenType type = keywords.getOrDefault(lower, TokenType.IDENTIFIER);
        tokens.add(new Token(type, value, startLine, startCol));  // Store the value!
    }

    /**
     * Reads a quoted identifier delimited by {@code close} (e.g. `name` or
     * [name]). The content is taken verbatim and emitted as an IDENTIFIER, so
     * reserved words and spaces inside the quotes are treated as a plain name.
     */
    private void readQuotedIdentifier(char close) throws IOException {
        int startLine = line;
        int startCol = column;
        advance(); // skip the opening quote
        StringBuilder sb = new StringBuilder();
        while (currentChar != -1 && currentChar != close) {
            sb.append((char) currentChar);
            advance();
        }
        if (currentChar == close) {
            advance(); // skip the closing quote
        }
        tokens.add(new Token(TokenType.IDENTIFIER, sb.toString(), startLine, startCol));
    }

    private void readNumber() throws IOException {
        int startLine = line;
        int startCol = column;
        StringBuilder sb = new StringBuilder();
        boolean hasDecimal = false;

        if (currentChar == '-') {
            sb.append((char) currentChar);
            advance();
        }

        while (currentChar != -1 && (Character.isDigit(currentChar) || currentChar == '.')) {
            if (currentChar == '.') {
                if (hasDecimal) break;
                hasDecimal = true;
            }
            sb.append((char) currentChar);
            advance();
        }

        tokens.add(new Token(TokenType.NUMBER, sb.toString(), startLine, startCol));
    }

    private void readString() throws IOException {
        int startLine = line;
        int startCol = column;
        char quote = (char) currentChar;
        StringBuilder sb = new StringBuilder();
        advance(); // Skip opening quote

        while (currentChar != -1) {
            if (currentChar == quote) {
                // SQL/Jet escape: a doubled quote inside the literal is one quote character
                if (peek() != quote) {
                    break;
                }
                advance();
                sb.append(quote);
            } else {
                // a backslash is an ordinary character, as in standard SQL and Jet
                sb.append((char) currentChar);
            }
            advance();
        }

        if (currentChar != quote) {
            throw new SqlSyntaxException("Unterminated string literal starting at line " + startLine
                + ", column " + startCol);
        }
        advance(); // Skip closing quote

        tokens.add(new Token(TokenType.STRING, sb.toString(), startLine, startCol));
    }

    /**
     * Reads a MS-Access date literal delimited by '#'. The value is emitted
     * as a STRING token normalised to ISO yyyy-MM-dd, which compares
     * correctly against java.sql.Date values (whose toString() is ISO).
     */
    private void readDateLiteral() throws IOException {
        int startLine = line;
        int startCol = column;
        StringBuilder sb = new StringBuilder();
        advance(); // skip opening '#'
        while (currentChar != -1 && currentChar != '#') {
            sb.append((char) currentChar);
            advance();
        }
        if (currentChar == '#') {
            advance(); // skip closing '#'
        }
        tokens.add(new Token(TokenType.STRING, normalizeDate(sb.toString().trim()),
            startLine, startCol));
    }

    /** Normalises common date formats to ISO yyyy-MM-dd; leaves others as-is. */
    private static String normalizeDate(String text) {
        // Already ISO?
        if (text.matches("\\d{4}-\\d{1,2}-\\d{1,2}")) {
            String[] p = text.split("-");
            return String.format(java.util.Locale.ROOT, "%04d-%02d-%02d",
                Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]));
        }
        // US mm/dd/yyyy
        if (text.matches("\\d{1,2}/\\d{1,2}/\\d{4}")) {
            String[] p = text.split("/");
            return String.format(java.util.Locale.ROOT, "%04d-%02d-%02d",
                Integer.parseInt(p[2]), Integer.parseInt(p[0]), Integer.parseInt(p[1]));
        }
        return text;
    }

    private void readSymbol() throws IOException {
        int startLine = line;
        int startCol = column;
        char c = (char) currentChar;
        TokenType type;

        switch (c) {
            case '*': type = TokenType.STAR; advance(); break;
            case ',': type = TokenType.COMMA; advance(); break;
            case '.': type = TokenType.DOT; advance(); break;
            case '(': type = TokenType.LPAREN; advance(); break;
            case ')': type = TokenType.RPAREN; advance(); break;
            case '=': type = TokenType.EQ; advance(); break;
            case '<':
                advance();
                if (currentChar == '=') {
                    type = TokenType.LE;
                    advance();
                } else if (currentChar == '>') {
                    type = TokenType.NE;
                    advance();
                } else {
                    type = TokenType.LT;
                }
                break;
            case '>':
                advance();
                if (currentChar == '=') {
                    type = TokenType.GE;
                    advance();
                } else {
                    type = TokenType.GT;
                }
                break;
            case '!':
                advance();
                if (currentChar == '=') {
                    type = TokenType.NE;
                    advance();
                } else {
                    type = TokenType.UNKNOWN;
                }
                break;
            case '+': type = TokenType.PLUS; advance(); break;
            case '-': type = TokenType.MINUS; advance(); break;
            case '/': type = TokenType.DIVIDE; advance(); break;
            default:
                type = TokenType.UNKNOWN;
                advance();
                break;
        }

        tokens.add(new Token(type, String.valueOf(c), startLine, startCol));
    }

    /** Text that cannot be split into tokens. */
    public static final class SqlSyntaxException extends IOException {
        private static final long serialVersionUID = 1L;

        SqlSyntaxException(String message) {
            super(message);
        }
    }

    public Token nextToken() {
        if (tokenIndex >= tokens.size()) {
            return new Token(TokenType.EOF, null, line, column);
        }
        return tokens.get(tokenIndex++);
    }

    public void reset() {
        tokenIndex = 0;
    }

    public List<Token> getAllTokens() {
        return new ArrayList<>(tokens);
    }
}