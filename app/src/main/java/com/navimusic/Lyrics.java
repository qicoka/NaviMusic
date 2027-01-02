package com.navimusic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Lyrics {
    public static class Line {
        public final long timeMs;
        public final String text;

        public Line(long timeMs, String text) {
            this.timeMs = timeMs;
            this.text = text;
        }
    }

    private static final Pattern LRC_TAG = Pattern.compile("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?\\]");
    private static final Pattern YRC_TAG = Pattern.compile("\\[(\\d{4,}),\\d+\\]");
    private static final Pattern YRC_SYLLABLE = Pattern.compile("\\(\\d+,\\d+,\\d+\\)");

    private final List<Line> lines;

    private Lyrics(List<Line> lines) {
        this.lines = lines;
    }

    public static Lyrics empty() {
        return new Lyrics(new ArrayList<>());
    }

    public static Lyrics parse(String raw) {
        List<Line> lines = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return new Lyrics(lines);
        for (String row : raw.split("\\r?\\n")) {
            String text = row.trim();
            if (text.isEmpty() || text.startsWith("{")) continue;
            Matcher ym = YRC_TAG.matcher(text);
            if (ym.find()) {
                long time = Long.parseLong(ym.group(1));
                String body = YRC_SYLLABLE.matcher(text.substring(ym.end())).replaceAll("");
                if (!body.trim().isEmpty()) lines.add(new Line(time, body.trim()));
                continue;
            }
            Matcher m = LRC_TAG.matcher(text);
            long last = -1;
            int end = 0;
            while (m.find()) {
                long min = Long.parseLong(m.group(1));
                long sec = Long.parseLong(m.group(2));
                String frac = m.group(3);
                long ms = (frac == null) ? 0 : Long.parseLong(frac) * (frac.length() == 1 ? 100 : frac.length() == 2 ? 10 : 1);
                last = min * 60000 + sec * 1000 + ms;
                end = m.end();
            }
            if (last >= 0 && end < text.length()) {
                String body = text.substring(end).trim();
                if (!body.isEmpty()) lines.add(new Line(last, body));
            }
        }
        // API 22 无 java.util.function，避免 Comparator.comparingLong 脱糖后引用 ToLongFunction
        Collections.sort(lines, new Comparator<Line>() {
            @Override public int compare(Line a, Line b) {
                return Long.compare(a.timeMs, b.timeMs);
            }
        });
        return new Lyrics(lines);
    }

    public int indexAt(long posMs) {
        int lo = 0, hi = lines.size() - 1, ans = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (lines.get(mid).timeMs <= posMs) {
                ans = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return ans;
    }

    public String at(int index) {
        if (index < 0 || index >= lines.size()) return "";
        return lines.get(index).text;
    }

    public long timeAt(int index) {
        if (index < 0 || index >= lines.size()) return 0L;
        return lines.get(index).timeMs;
    }

    public int size() {
        return lines.size();
    }
}
