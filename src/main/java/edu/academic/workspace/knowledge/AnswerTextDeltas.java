package edu.academic.workspace.knowledge;

import java.util.function.Consumer;

final class AnswerTextDeltas implements Consumer<String> {
    private final Consumer<String> output;
    private final StringBuilder key = new StringBuilder();
    private final StringBuilder escape = new StringBuilder();
    private int depth;
    private boolean quoted;
    private boolean keyExpected;
    private boolean readingKey;
    private boolean answerNext;
    private boolean readingAnswer;
    private boolean done;
    private boolean escaped;
    private char highSurrogate;

    AnswerTextDeltas(Consumer<String> output) {
        this.output = output;
    }

    @Override
    public void accept(String part) {
        var visible = new StringBuilder();
        for (int i = 0; i < part.length() && !done; i++) {
            char ch = part.charAt(i);
            if (readingAnswer) {
                appendAnswer(ch, visible);
            } else if (quoted) {
                if (!escaped && ch == '"') {
                    quoted = false;
                    if (readingKey) answerNext = key.toString().equals("answer");
                } else {
                    if (readingKey) key.append(ch);
                    escaped = !escaped && ch == '\\';
                }
            } else {
                scan(ch);
            }
        }
        if (!visible.isEmpty()) output.accept(visible.toString());
    }

    private void scan(char ch) {
        switch (ch) {
            case '{', '[' -> {
                depth++;
                keyExpected = depth == 1 && ch == '{';
                answerNext = false;
            }
            case '}', ']' -> depth--;
            case ',' -> {
                keyExpected = depth == 1;
                answerNext = false;
            }
            case '"' -> {
                if (depth == 1 && answerNext) {
                    readingAnswer = true;
                } else {
                    quoted = true;
                    readingKey = depth == 1 && keyExpected;
                    keyExpected = false;
                    key.setLength(0);
                }
            }
            default -> {
                if (!Character.isWhitespace(ch) && ch != ':') answerNext = false;
            }
        }
    }

    private void appendAnswer(char ch, StringBuilder visible) {
        if (!escape.isEmpty()) {
            escape.append(ch);
            if (escape.length() == 5) {
                try {
                    appendChar((char) Integer.parseInt(escape.substring(1), 16), visible);
                } catch (NumberFormatException ex) {
                    done = true;
                }
                escape.setLength(0);
            }
        } else if (escaped) {
            escaped = false;
            switch (ch) {
                case 'u' -> escape.append(ch);
                case '"', '\\', '/' -> appendChar(ch, visible);
                case 'b' -> appendChar('\b', visible);
                case 'f' -> appendChar('\f', visible);
                case 'n' -> appendChar('\n', visible);
                case 'r' -> appendChar('\r', visible);
                case 't' -> appendChar('\t', visible);
                default -> done = true;
            }
        } else if (ch == '\\') {
            escaped = true;
        } else if (ch == '"') {
            done = true;
        } else {
            appendChar(ch, visible);
        }
    }

    private void appendChar(char ch, StringBuilder visible) {
        if (highSurrogate != 0) {
            if (Character.isLowSurrogate(ch)) visible.append(highSurrogate);
            highSurrogate = 0;
        }
        if (Character.isHighSurrogate(ch)) highSurrogate = ch;
        else visible.append(ch);
    }
}
