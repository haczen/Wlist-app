package com.wlist.mobile;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/**
 * Pure text for the assistant's time-and-weather context. Android-free so
 * tests/check-assistant.ps1 can verify the wording without a device.
 */
public final class AssistantContextText {
    private AssistantContextText() { }

    /** "2026年11月25日 14:30（周三）" */
    public static String dateLine(long nowMillis) {
        Calendar calendar = Calendar.getInstance();
        calendar.setTimeInMillis(nowMillis);
        String weekday = "周" + "日一二三四五六".charAt(calendar.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY);
        return new SimpleDateFormat("yyyy年M月d日 HH:mm", Locale.CHINA).format(new Date(nowMillis))
                + "（" + weekday + "）";
    }

    /** "广东·深圳"; with nothing to go on, "北纬22.5°，东经113.9°". */
    public static String placeLine(String subdivision, String city, String locality, double latitude, double longitude) {
        StringBuilder place = new StringBuilder();
        for (String part : new String[]{subdivision, city}) {
            String value = part == null ? "" : part.trim();
            if (!value.isEmpty()) {
                if (place.length() > 0) place.append('·');
                place.append(value);
            }
        }
        if (place.length() == 0) {
            String fallback = locality == null ? "" : locality.trim();
            if (!fallback.isEmpty()) return fallback;
            return String.format(Locale.CHINA, "北纬%.1f°，东经%.1f°", latitude, longitude);
        }
        return place.toString();
    }

    /** "阴，20°C（今日14~20°C），湿度47%，风速11公里/时" — every optional part may be null. */
    public static String weatherLine(double temperature, Integer humidity, int code, Double wind, Double dayMin, Double dayMax) {
        StringBuilder text = new StringBuilder(wmoText(code)).append("，").append(Math.round(temperature)).append("°C");
        if (dayMin != null && dayMax != null) {
            text.append("（今日").append(Math.round(dayMin)).append("~").append(Math.round(dayMax)).append("°C）");
        }
        if (humidity != null) text.append("，湿度").append(humidity).append("%");
        if (wind != null) text.append("，风速").append(Math.round(wind)).append("公里/时");
        return text.toString();
    }

    /** "现在是…；位置：…；天气：…" — the position and weather parts may be empty. */
    public static String contextLine(String dateLine, String placeLine, String weatherLine) {
        StringBuilder text = new StringBuilder("现在是").append(dateLine);
        if (placeLine != null && !placeLine.isEmpty()) text.append("；位置：").append(placeLine);
        if (weatherLine != null && !weatherLine.isEmpty()) text.append("；天气：").append(weatherLine);
        return text.toString();
    }

    /** WMO weather interpretation codes, as Open-Meteo reports them. */
    public static String wmoText(int code) {
        switch (code) {
            case 0: return "晴";
            case 1: return "基本晴";
            case 2: return "多云";
            case 3: return "阴";
            case 45: case 48: return "雾";
            case 51: case 53: case 55: return "毛毛雨";
            case 56: case 57: return "冻毛毛雨";
            case 61: return "小雨";
            case 63: return "中雨";
            case 65: return "大雨";
            case 66: case 67: return "冻雨";
            case 71: return "小雪";
            case 73: return "中雪";
            case 75: return "大雪";
            case 77: return "雪粒";
            case 80: return "小阵雨";
            case 81: return "阵雨";
            case 82: return "强阵雨";
            case 85: case 86: return "阵雪";
            case 95: return "雷阵雨";
            case 96: case 99: return "雷雨夹冰雹";
            default: return "天气代码" + code;
        }
    }
}
