package com.wlist.mobile;

import java.util.List;

/** Run with tests/check-assistant.ps1; no device or external test dependencies required. */
public final class AssistantTextCheck {
    public static void main(String[] args) {
        String ticks = String.valueOf((char) 96).repeat(3);
        String input = "# 你好\n**欢迎回来**，看[使用指南](https://example.com)\n"
                + ticks + "java\nsecretCode();\n" + ticks + "\nhttps://example.com/file\n<think>隐藏推理</think>";
        String spoken = AssistantText.spokenText(input);
        require(spoken.contains("你好") && spoken.contains("欢迎回来") && spoken.contains("使用指南"), "Readable words must survive cleanup");
        require(!spoken.contains("secretCode") && !spoken.contains("隐藏推理"), "Code/reasoning must not be read aloud");
        require(!spoken.contains("https:") && !spoken.contains("*") && !spoken.contains("#"), "Markdown and URLs must be removed");
        require(spoken.contains("代码内容请查看聊天记录"), "Code blocks need a spoken replacement");
        String longText = "你好😀".repeat(2000);
        List<String> chunks = AssistantText.speechChunks(longText, 101);
        StringBuilder combined = new StringBuilder();
        for (String chunk : chunks) {
            require(chunk.length() <= 101, "TTS length limit must be respected");
            require(!Character.isLowSurrogate(chunk.charAt(0)), "Emoji may not start at an isolated low surrogate");
            require(!Character.isHighSurrogate(chunk.charAt(chunk.length() - 1)), "Emoji may not end at an isolated high surrogate");
            combined.append(chunk);
        }
        require(combined.toString().equals(longText), "All spoken text must be preserved across chunks");
        require(AssistantText.speechChunks("", 100).isEmpty(), "Empty input must not create speech");
        require(AssistantText.speechChunks("你好", 100).size() == 1, "Short text is one chunk");
        checkContextText();
        System.out.println("PASS: speech cleanup, code suppression, URL suppression, TTS limits, emoji boundaries and assistant context text.");
    }

    private static void checkContextText() {
        java.util.Calendar when = new java.util.GregorianCalendar(2026, java.util.Calendar.NOVEMBER, 25, 14, 30);
        String date = AssistantContextText.dateLine(when.getTimeInMillis());
        require(date.contains("2026年11月25日 14:30") && date.contains("（周三）"), "Date line must carry the weekday: " + date);
        require(AssistantContextText.placeLine("广东省", "深圳市", "南山区", 22.5, 113.9).equals("广东省·深圳市"),
                "Place line joins subdivision and city");
        require(AssistantContextText.placeLine(null, "", "", 22.5, 113.9).equals("北纬22.5°，东经113.9°"),
                "Place line falls back to coordinates");
        require(AssistantContextText.placeLine(" ", null, "南山区", 1, 2).equals("南山区"),
                "Place line uses the locality when nothing else is there");
        String weather = AssistantContextText.weatherLine(20.2, 47, 3, 11.0, 14.5, 20.3);
        require(weather.equals("阴，20°C（今日15~20°C），湿度47%，风速11公里/时"),
                "Weather line formats every part: " + weather);
        require(AssistantContextText.weatherLine(18, null, 0, null, null, null).equals("晴，18°C"),
                "Weather line tolerates missing parts");
        String line = AssistantContextText.contextLine(date, "广东省·深圳市", weather);
        require(line.startsWith("现在是") && line.contains("；位置：广东省·深圳市") && line.contains("；天气：阴，20°C"),
                "Context line assembles in order: " + line);
        String dateOnly = AssistantContextText.contextLine(date, "", "");
        require(dateOnly.equals("现在是" + date), "Context line works with date alone");
        require(AssistantContextText.wmoText(61).equals("小雨") && AssistantContextText.wmoText(95).equals("雷阵雨"),
                "WMO codes map to plain Chinese");
    }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
