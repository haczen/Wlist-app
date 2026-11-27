package com.wlist.mobile;

import java.util.ArrayList;
import java.util.List;

/** Built-in reading styles built on top of the installed Android TTS engine. */
public final class AssistantVoicePack {
    public static final class Pack {
        public final String key, emoji, name, description, sample;
        public final float pitch, rate;
        public final int preferredGender; // 0 neutral, 1 female, -1 male
        public final int voiceSlot;

        Pack(String key, String emoji, String name, String description, String sample,
             float pitch, float rate, int preferredGender, int voiceSlot) {
            this.key = key; this.emoji = emoji; this.name = name;
            this.description = description; this.sample = sample;
            this.pitch = pitch; this.rate = rate;
            this.preferredGender = preferredGender; this.voiceSlot = voiceSlot;
        }

        public String buttonText() { return emoji + " " + name; }
    }

    private static final List<Pack> PACKS = buildPacks();

    private static List<Pack> buildPacks() {
        ArrayList<Pack> result = new ArrayList<>();
        result.add(new Pack("natural", "🎙️", "自然原声",
                "保持手机引擎原始音色，适合日常播报", "你好，我是你的 WList 守盘助手。",
                1.00f, 1.00f, 0, 0));
        result.add(new Pack("sweet", "🍡", "甜妹团子",
                "音调更亮、更软，适合可爱助手", "嗨嗨，甜妹团子语音包上线啦，之后我就用这个声音陪你守盘。",
                1.38f, 1.02f, 1, 1));
        result.add(new Pack("gentle", "🌊", "温柔姐姐",
                "更慢、更稳，适合夜间陪伴", "别急，我会慢慢说。上传还在继续，我在这儿陪你等结果。",
                1.10f, 0.92f, 1, 2));
        result.add(new Pack("sunshine", "☀️", "阳光少年",
                "清亮有精神，适合白天快速确认", "链接正常，任务已排好，今天也一起加油上传吧。",
                0.90f, 1.04f, -1, 3));
        result.add(new Pack("news", "📰", "新闻播报",
                "字正腔圆，语速稍快", "WList 播报：上传队列已经准备完毕，目标目录确认无误。",
                0.98f, 1.08f, -1, 4));
        result.add(new Pack("radio", "🌙", "深夜电台",
                "低沉舒缓，适合安静环境", "夜深了，文件会慢慢传完，你可以先休息一会儿。",
                0.88f, 0.84f, -1, 5));
        result.add(new Pack("energy", "⚡", "元气快报",
                "明快紧凑，适合连续任务", "元气满满！文件已加入队列，正在全速上传。",
                1.24f, 1.22f, 1, 6));
        result.add(new Pack("story", "📖", "故事讲述",
                "温和叙事，适合长回复", "我把这条回复慢慢讲给你听，你可以边听边做别的事。",
                1.06f, 0.90f, 1, 7));
        result.add(new Pack("robot", "🤖", "电子播报",
                "机械感强，辨识度高", "电子语音包已启用，WList 上传状态将继续同步播报。",
                0.58f, 0.98f, 0, 8));
        return result;
    }

    public static List<Pack> all() { return new ArrayList<>(PACKS); }
    public static Pack find(String key) {
        for (Pack pack : PACKS) if (pack.key.equals(key)) return pack;
        return PACKS.get(0);
    }
    public static int indexOf(String key) {
        for (int i = 0; i < PACKS.size(); i++) if (PACKS.get(i).key.equals(key)) return i;
        return 0;
    }

    private AssistantVoicePack() { }
}
