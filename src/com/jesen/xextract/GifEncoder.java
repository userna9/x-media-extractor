package com.jesen.xextract;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 纯 Java GIF89a 编码器（无第三方依赖）。
 * 每帧用中位切分（median cut）量化到 256 色 + Floyd-Steinberg 抖动，
 * 再用 LZW 压缩写入。给「X 动图 MP4 转真 GIF」用。
 */
public class GifEncoder {

    private OutputStream out;
    private int width, height;
    private int delayMs = 80;
    private boolean started = false;

    public void start(OutputStream out, int width, int height, int delayMs) throws IOException {
        this.out = out;
        this.width = width;
        this.height = height;
        this.delayMs = delayMs;
        writeString("GIF89a");
        writeShort(width);
        writeShort(height);
        out.write(0x70); // 无全局调色板，颜色深度 8
        out.write(0);    // 背景色索引
        out.write(0);    // 像素宽高比
        // NETSCAPE2.0 无限循环
        out.write(0x21); out.write(0xFF); out.write(11);
        writeString("NETSCAPE2.0");
        out.write(3); out.write(1); writeShort(0); out.write(0);
        started = true;
    }

    /** pixels: ARGB 数组，长度 width*height */
    public void addFrame(int[] pixels) throws IOException {
        if (!started) throw new IOException("not started");
        int[][] palette = medianCut(pixels, 256); // [256][3]，不足补黑
        byte[] indices = mapToPalette(pixels, palette);

        // 图形控制扩展（帧延时）
        out.write(0x21); out.write(0xF9); out.write(4);
        out.write(0); // 无透明、无处置方式
        writeShort(Math.max(2, delayMs / 10));
        out.write(0); out.write(0);
        // 图像描述符 + 本地调色板
        out.write(0x2C);
        writeShort(0); writeShort(0); writeShort(width); writeShort(height);
        out.write(0x87); // 有本地调色板，256 色
        for (int i = 0; i < 256; i++) {
            out.write(palette[i][0]);
            out.write(palette[i][1]);
            out.write(palette[i][2]);
        }
        lzwEncode(indices);
    }

    public void finish() throws IOException {
        if (!started) return;
        out.write(0x3B);
        out.flush();
        started = false;
    }

    // ---------- 中位切分量化 ----------
    private int[][] medianCut(int[] pixels, int maxColors) {
        // 5bit/通道直方图
        int[] hist = new int[32768];
        for (int p : pixels) {
            int r = (p >> 19) & 31, g = (p >> 11) & 31, b = (p >> 3) & 31;
            hist[(r << 10) | (g << 5) | b]++;
        }
        List<int[]> colors = new ArrayList<>();
        for (int i = 0; i < 32768; i++) {
            if (hist[i] > 0) colors.add(new int[]{(i >> 10) & 31, (i >> 5) & 31, i & 31, hist[i]});
        }
        int[][] palette = new int[256][3];
        if (colors.isEmpty()) return palette;

        List<List<int[]>> boxes = new ArrayList<>();
        boxes.add(colors);
        while (boxes.size() < maxColors) {
            // 挑像素最多且可再切的盒子
            int best = -1; long bestCount = -1;
            for (int i = 0; i < boxes.size(); i++) {
                List<int[]> box = boxes.get(i);
                if (box.size() < 2) continue;
                long cnt = 0;
                for (int[] c : box) cnt += c[3];
                if (cnt > bestCount) { bestCount = cnt; best = i; }
            }
            if (best < 0) break;
            List<int[]> box = boxes.remove(best);
            // 找跨度最大的通道
            int[] mn = {31, 31, 31}, mx = {0, 0, 0};
            for (int[] c : box) for (int ch = 0; ch < 3; ch++) {
                mn[ch] = Math.min(mn[ch], c[ch]);
                mx[ch] = Math.max(mx[ch], c[ch]);
            }
            int ch = 0;
            for (int i = 1; i < 3; i++) if (mx[i] - mn[i] > mx[ch] - mn[ch]) ch = i;
            final int fch = ch;
            box.sort((a, b) -> Integer.compare(a[fch], b[fch]));
            long total = 0;
            for (int[] c : box) total += c[3];
            long acc = 0; int split = box.size() / 2;
            for (int i = 0; i < box.size(); i++) {
                acc += box.get(i)[3];
                if (acc >= total / 2) { split = Math.max(1, Math.min(box.size() - 1, i + 1)); break; }
            }
            boxes.add(new ArrayList<>(box.subList(0, split)));
            boxes.add(new ArrayList<>(box.subList(split, box.size())));
        }
        for (int i = 0; i < boxes.size() && i < 256; i++) {
            long r = 0, g = 0, b = 0, cnt = 0;
            for (int[] c : boxes.get(i)) {
                r += (long) c[0] * c[3]; g += (long) c[1] * c[3]; b += (long) c[2] * c[3];
                cnt += c[3];
            }
            if (cnt == 0) continue;
            palette[i][0] = (int) (r / cnt) * 255 / 31;
            palette[i][1] = (int) (g / cnt) * 255 / 31;
            palette[i][2] = (int) (b / cnt) * 255 / 31;
        }
        return palette;
    }

    private byte[] mapToPalette(int[] pixels, int[][] palette) {
        byte[] indices = new byte[pixels.length];
        int[] cache = new int[32768];
        Arrays.fill(cache, -1);
        // Floyd-Steinberg 误差缓冲（当前行 + 下一行，每通道）
        int w = width;
        int[][] errCur = new int[w + 2][3];
        int[][] errNext = new int[w + 2][3];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < w; x++) {
                int p = pixels[y * w + x];
                int r = clamp(((p >> 16) & 255) + errCur[x + 1][0]);
                int g = clamp(((p >> 8) & 255) + errCur[x + 1][1]);
                int b = clamp((p & 255) + errCur[x + 1][2]);
                int key = ((r >> 3) << 10) | ((g >> 3) << 5) | (b >> 3);
                int idx = cache[key];
                if (idx < 0) {
                    idx = nearest(palette, r, g, b);
                    cache[key] = idx;
                }
                indices[y * w + x] = (byte) idx;
                int er = r - palette[idx][0], eg = g - palette[idx][1], eb = b - palette[idx][2];
                errCur[x + 2][0] += er * 7 / 16; errCur[x + 2][1] += eg * 7 / 16; errCur[x + 2][2] += eb * 7 / 16;
                errNext[x][0] += er * 3 / 16;     errNext[x][1] += eg * 3 / 16;     errNext[x][2] += eb * 3 / 16;
                errNext[x + 1][0] += er * 5 / 16; errNext[x + 1][1] += eg * 5 / 16; errNext[x + 1][2] += eb * 5 / 16;
                errNext[x + 2][0] += er / 16;     errNext[x + 2][1] += eg / 16;     errNext[x + 2][2] += eb / 16;
            }
            int[][] tmp = errCur; errCur = errNext; errNext = tmp;
            for (int[] row : errNext) Arrays.fill(row, 0);
        }
        return indices;
    }

    private int nearest(int[][] palette, int r, int g, int b) {
        int best = 0; int bestDist = Integer.MAX_VALUE;
        for (int i = 0; i < 256; i++) {
            int dr = r - palette[i][0], dg = g - palette[i][1], db = b - palette[i][2];
            int d = dr * dr + dg * dg + db * db;
            if (d < bestDist) { bestDist = d; best = i; if (d == 0) break; }
        }
        return best;
    }

    private int clamp(int v) { return v < 0 ? 0 : Math.min(v, 255); }

    // ---------- LZW ----------
    private void lzwEncode(byte[] indices) throws IOException {
        final int minCodeSize = 8;
        out.write(minCodeSize);
        final int clearCode = 1 << minCodeSize;       // 256
        final int eoiCode = clearCode + 1;            // 257
        LzwWriter w = new LzwWriter(out);
        int codeSize = minCodeSize + 1;
        int nextCode = eoiCode + 1;
        // 字典: (前缀码 << 8 | 下一字节) -> 码，开放寻址哈希表
        int[] tableKeys = new int[8192];
        int[] tableVals = new int[8192];
        Arrays.fill(tableKeys, -1);

        w.write(clearCode, codeSize);
        int prefix = indices[0] & 255;
        for (int i = 1; i < indices.length; i++) {
            int k = indices[i] & 255;
            int key = (prefix << 8) | k;
            int slot = (key * 0x9E3779B1) >>> 19 & 8191;
            int found = -1;
            while (tableKeys[slot] != -1) {
                if (tableKeys[slot] == key) { found = tableVals[slot]; break; }
                slot = (slot + 1) & 8191;
            }
            if (found >= 0) {
                prefix = found;
            } else {
                w.write(prefix, codeSize);
                if (nextCode < 4096) {
                    tableKeys[slot] = key;
                    tableVals[slot] = nextCode++;
                    if (nextCode > (1 << codeSize) && codeSize < 12) codeSize++;
                } else {
                    w.write(clearCode, codeSize);
                    Arrays.fill(tableKeys, -1);
                    codeSize = minCodeSize + 1;
                    nextCode = eoiCode + 1;
                }
                prefix = k;
            }
        }
        w.write(prefix, codeSize);
        w.write(eoiCode, codeSize);
        w.flush();
        out.write(0); // 块终止符
    }

    private static class LzwWriter {
        private final OutputStream out;
        private int bitBuffer = 0, bitCount = 0;
        private final byte[] block = new byte[255];
        private int blockLen = 0;

        LzwWriter(OutputStream out) { this.out = out; }

        void write(int code, int size) throws IOException {
            bitBuffer |= code << bitCount;
            bitCount += size;
            while (bitCount >= 8) {
                block[blockLen++] = (byte) (bitBuffer & 255);
                bitBuffer >>>= 8;
                bitCount -= 8;
                if (blockLen == 255) flushBlock();
            }
        }

        void flush() throws IOException {
            if (bitCount > 0) block[blockLen++] = (byte) (bitBuffer & 255);
            bitBuffer = 0; bitCount = 0;
            if (blockLen > 0) flushBlock();
        }

        private void flushBlock() throws IOException {
            out.write(blockLen);
            out.write(block, 0, blockLen);
            blockLen = 0;
        }
    }

    private void writeShort(int v) throws IOException {
        out.write(v & 255);
        out.write((v >> 8) & 255);
    }

    private void writeString(String s) throws IOException {
        for (int i = 0; i < s.length(); i++) out.write((byte) s.charAt(i));
    }
}
