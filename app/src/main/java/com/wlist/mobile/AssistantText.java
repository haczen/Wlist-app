package com.wlist.mobile;

import java.util.ArrayList;
import java.util.List;

/** Plain text processing kept independent of Android for focused verification. */
public final class AssistantText {
    private AssistantText() { }

    public static String spokenText(String markdown) {
        return markdown.replaceAll("(?s)<think>.*?</think>", "")
                .replaceAll("(?s)\\x60{3}.*?\\x60{3}", " 代码内容请查看聊天记录。 ")
                .replaceAll("!\\[([^]]*)]\\([^)]*\\)", "$1")
                .replaceAll("\\[([^]]+)]\\([^)]*\\)", "$1")
                .replaceAll("https?://[^\\s<>]+", " 链接请查看聊天记录。 ")
                .replaceAll("(?m)^\\s{0,3}(#{1,6}\\s+|>\\s*|[-*+]\\s+)", "")
                .replaceAll("[*_~\\x60|]", "")
                .replaceAll("\\n{3,}", "\n\n").trim();
    }

    public static List<String> speechChunks(String text, int maximum) {
        if (maximum < 2) throw new IllegalArgumentException("Speech chunk size must allow a surrogate pair.");
        List<String> chunks = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(start + maximum, text.length());
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            if (end < text.length()) {
                for (int cut = end; cut > start + maximum / 2; cut--) {
                    if ("。！？；.!?\n".indexOf(text.charAt(cut - 1)) >= 0) { end = cut; break; }
                }
            }
            String chunk = text.substring(start, end);
            if (!chunk.trim().isEmpty()) chunks.add(chunk);
            start = end;
        }
        return chunks;
    }
}
