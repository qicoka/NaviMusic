package com.navimusic;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** 为手机端下载的 MP3 写入 ID3v2.3 标签：标题、艺术家、唱片集、内嵌歌词与封面。 */
public final class Mp3Tagger {
    private Mp3Tagger() {}

    public static byte[] tag(byte[] src, String title, String artist, String album,
                             String lyrics, byte[] cover) {
        try {
            int start = stripId3v2(src);
            byte[] audio = start == 0 ? src : Arrays.copyOfRange(src, start, src.length);
            ByteArrayOutputStream frames = new ByteArrayOutputStream();
            frames.write(preserveOtherFrames(src, start));
            writeText(frames, "TIT2", title);
            writeText(frames, "TPE1", artist);
            writeText(frames, "TALB", album);
            if (lyrics != null && !lyrics.trim().isEmpty()) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                body.write(3); // UTF-8
                body.write("zho\0".getBytes(StandardCharsets.ISO_8859_1));
                body.write(lyrics.trim().getBytes(StandardCharsets.UTF_8));
                writeFrame(frames, "USLT", body.toByteArray());
            }
            if (cover != null && cover.length >= 100) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                body.write(3); // UTF-8
                body.write(detectMime(cover).getBytes(StandardCharsets.ISO_8859_1));
                body.write(0);
                body.write(3); // 正面封面
                body.write(0); // 空描述结束符
                body.write(cover);
                writeFrame(frames, "APIC", body.toByteArray());
            }
            byte[] payload = frames.toByteArray();
            ByteArrayOutputStream out = new ByteArrayOutputStream(payload.length + audio.length + 10);
            out.write("ID3".getBytes(StandardCharsets.US_ASCII));
            out.write(3);
            out.write(0);
            out.write(0);
            out.write(syncsafe(payload.length));
            out.write(payload);
            out.write(audio);
            return out.toByteArray();
        } catch (Exception e) {
            Api.log("mp3 tag failed: " + e.getMessage());
            return src;
        }
    }

    /** 保留上游标签中除 TIT2/TPE1/TALB/USLT/APIC 之外的帧（如 TRCK、TDRC、TYER、TCON）。 */
    private static byte[] preserveOtherFrames(byte[] data, int tagEnd) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (tagEnd < 10 || data[0] != 'I' || data[1] != 'D' || data[2] != '3') return out.toByteArray();
        int ver = data[3];
        if (ver != 3) return out.toByteArray(); // 仅原样保留 ID3v2.3 帧，避免大小编码不一致
        int pos = 10;
        int limit = Math.min(tagEnd, data.length) - ((data[5] & 0x10) != 0 ? 10 : 0);
        while (pos + 10 <= limit) {
            String id = new String(data, pos, 4, StandardCharsets.US_ASCII);
            if (!id.matches("[A-Z0-9]{4}")) break;
            int size = ver >= 4 ? syncsafeInt(data, pos + 4)
                    : ((data[pos + 4] & 0xFF) << 24) | ((data[pos + 5] & 0xFF) << 16)
                    | ((data[pos + 6] & 0xFF) << 8) | (data[pos + 7] & 0xFF);
            int fflags = data[pos + 9];
            int bodyStart = pos + 10;
            int bodyEnd = bodyStart + size;
            if (size < 0 || bodyEnd > limit) break;
            pos = bodyEnd;
            if ((fflags & 0x0E) != 0) continue; // 跳过压缩/加密/unsync 等特殊帧
            if (id.equals("TIT2") || id.equals("TPE1") || id.equals("TALB")
                    || id.equals("USLT") || id.equals("APIC")) continue;
            out.write(data, bodyStart - 10, size + 10);
        }
        return out.toByteArray();
    }

    private static int syncsafeInt(byte[] d, int off) {
        return ((d[off] & 0x7F) << 21) | ((d[off + 1] & 0x7F) << 14)
                | ((d[off + 2] & 0x7F) << 7) | (d[off + 3] & 0x7F);
    }

    private static int stripId3v2(byte[] data) {
        if (data.length < 10 || data[0] != 'I' || data[1] != 'D' || data[2] != '3') return 0;
        int size = unsyncsafe(data, 6);
        int footer = (data[5] & 0x10) != 0 ? 10 : 0;
        return Math.min(data.length, 10 + size + footer);
    }

    private static void writeText(ByteArrayOutputStream out, String id, String text) throws IOException {
        if (text == null || text.trim().isEmpty()) return;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(3); // UTF-8
        body.write(text.trim().getBytes(StandardCharsets.UTF_8));
        writeFrame(out, id, body.toByteArray());
    }

    private static void writeFrame(ByteArrayOutputStream out, String id, byte[] body) throws IOException {
        out.write(id.getBytes(StandardCharsets.US_ASCII));
        int n = body.length;
        out.write((n >>> 24) & 0xFF);
        out.write((n >>> 16) & 0xFF);
        out.write((n >>> 8) & 0xFF);
        out.write(n & 0xFF);
        out.write(0);
        out.write(0);
        out.write(body);
    }

    private static byte[] syncsafe(int v) {
        return new byte[]{
                (byte) ((v >>> 21) & 0x7F), (byte) ((v >>> 14) & 0x7F),
                (byte) ((v >>> 7) & 0x7F), (byte) (v & 0x7F)
        };
    }

    private static int unsyncsafe(byte[] d, int off) {
        return ((d[off] & 0x7F) << 21) | ((d[off + 1] & 0x7F) << 14)
                | ((d[off + 2] & 0x7F) << 7) | (d[off + 3] & 0x7F);
    }

    private static String detectMime(byte[] d) {
        if (d.length > 8 && d[0] == (byte) 0x89 && d[1] == 'P' && d[2] == 'N' && d[3] == 'G') {
            return "image/png";
        }
        return "image/jpeg";
    }
}
