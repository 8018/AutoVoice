package com.autovoice.server.gateway;

import org.commonmark.node.*;
import org.commonmark.parser.Parser;

/** Keep visible words and paragraph breaks, never speak link destinations or markup. */
final class MarkdownSpeech {
    private static final Parser PARSER = Parser.builder().build();

    static String plain(String markdown) {
        String speech = plainFragment(markdown);
        return speech.isBlank() ? "请查看屏幕上的内容。" : speech;
    }

    static String plainFragment(String markdown) {
        StringBuilder words = new StringBuilder();
        Node root = PARSER.parse(markdown);
        for (Node node = root.getFirstChild(); node != null;) {
            if (node instanceof Text text) words.append(text.getLiteral());
            else if (node instanceof Code code) words.append(code.getLiteral());
            else if (node instanceof FencedCodeBlock block) words.append(block.getLiteral());
            else if (node instanceof IndentedCodeBlock block) words.append(block.getLiteral());
            else if (node instanceof SoftLineBreak || node instanceof HardLineBreak) words.append('\n');
            if (node.getFirstChild() != null) {
                node = node.getFirstChild();
                continue;
            }
            while (node != root) {
                if (node instanceof Block) words.append('\n');
                if (node.getNext() != null) break;
                node = node.getParent();
            }
            node = node.getNext();
        }
        String speech = words.toString().replaceAll("(?i)https?://[^\\s，。！？、）]+", "")
                .replaceAll("\\n+", "\n").strip();
        return speech;
    }
}
