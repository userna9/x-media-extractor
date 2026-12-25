package com.jesen.xextract;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

/**
 * 手写 MP4 解析器：绕开系统 MediaExtractor（部分机型读正常 MP4 报 0 轨道），
 * 直接拆出 H.264 样本表，交给 MediaCodec 解码。
 * 只处理 X 动图这种单视频轨道 MP4（avc1）。
 */
public class Mp4Parser {

    public static class Sample {
        public long offset;
        public int size;
        public long ptsUs;
    }

    public int width, height;
    public long durationUs;
    public byte[] csd0; // SPS（带 00 00 00 01 前缀）
    public byte[] csd1; // PPS（带前缀）
    public final List<Sample> samples = new ArrayList<>();

    private byte[] data;

    public static Mp4Parser parse(File file) throws Exception {
        Mp4Parser p = new Mp4Parser();
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        p.data = new byte[(int) raf.length()];
        raf.readFully(p.data);
        raf.close();
        p.parseBoxes(0, p.data.length, new Track());
        if (p.samples.isEmpty() || p.csd0 == null) {
            throw new Exception("MP4 解析失败: 样本" + p.samples.size()
                    + "个, csd=" + (p.csd0 != null));
        }
        return p;
    }

    public byte[] readSample(Sample s) {
        byte[] out = new byte[s.size];
        System.arraycopy(data, (int) s.offset, out, 0, s.size);
        return out;
    }

    /**
     * MP4 里的样本是 AVCC 格式（4 字节长度前缀），
     * 安卓 MediaCodec 只认 Annex B（00 00 00 01 起始码），喂之前逐个 NAL 转换。
     */
    public byte[] readSampleAnnexB(Sample s) {
        byte[] raw = readSample(s);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(raw.length + 16);
        int i = 0;
        while (i + 4 <= raw.length) {
            int nalLen = ((raw[i] & 255) << 24) | ((raw[i + 1] & 255) << 16)
                    | ((raw[i + 2] & 255) << 8) | (raw[i + 3] & 255);
            i += 4;
            if (nalLen <= 0 || i + nalLen > raw.length) {
                // 长度异常就把剩余原样带上，避免丢数据
                out.write(0); out.write(0); out.write(0); out.write(1);
                out.write(raw, i, raw.length - i);
                break;
            }
            out.write(0); out.write(0); out.write(0); out.write(1);
            out.write(raw, i, nalLen);
            i += nalLen;
        }
        return out.toByteArray();
    }

    private static class Track {
        boolean isVideo;
        long timescale = 0;
        long duration = 0;
        int width, height;
        byte[] sps, pps;
        int[] sampleSizes;
        long[] chunkOffsets;
        int[][] stsc; // [firstChunk, samplesPerChunk]
        long[] dts;   // 每个样本的解码时间（timescale 单位）
        long[] cto;   // 合成偏移
    }

    private void parseBoxes(int start, int end, Track track) throws Exception {
        int i = start;
        while (i + 8 <= end) {
            long size = u32(i);
            String type = str(i + 4, 4);
            int hdr = 8;
            if (size == 1) {
                size = u64(i + 8);
                hdr = 16;
            } else if (size == 0) {
                size = end - i;
            }
            if (size < hdr || i + size > end) break;
            int body = i + hdr;
            int boxEnd = (int) (i + size);
            switch (type) {
                case "moov":
                case "mdia":
                case "minf":
                case "stbl":
                case "edts":
                    parseBoxes(body, boxEnd, track);
                    break;
                case "trak": {
                    Track t = new Track();
                    parseBoxes(body, boxEnd, t);
                    if (t.isVideo && t.sampleSizes != null) buildSamples(t);
                    break;
                }
                case "tkhd": {
                    // 宽高在盒子末尾，各 4 字节定点数
                    track.width = (int) (u32(boxEnd - 8) >> 16);
                    track.height = (int) (u32(boxEnd - 4) >> 16);
                    break;
                }
                case "mdhd": {
                    int version = data[body] & 255;
                    if (version == 1) {
                        track.timescale = u32(body + 4 + 16);
                        track.duration = u64(body + 4 + 20);
                    } else {
                        track.timescale = u32(body + 4 + 8);
                        track.duration = u32(body + 4 + 12);
                    }
                    break;
                }
                case "hdlr": {
                    String handler = str(body + 8, 4);
                    if ("vide".equals(handler)) track.isVideo = true;
                    break;
                }
                case "stsd":
                    parseStsd(body, boxEnd, track);
                    break;
                case "stts": {
                    int count = (int) u32(body + 4);
                    List<Long> dts = new ArrayList<>();
                    long t = 0;
                    for (int e = 0; e < count; e++) {
                        long n = u32(body + 8 + e * 8);
                        long delta = u32(body + 12 + e * 8);
                        for (long k = 0; k < n; k++) {
                            dts.add(t);
                            t += delta;
                        }
                    }
                    track.dts = toLongArray(dts);
                    break;
                }
                case "ctts": {
                    int version = data[body] & 255;
                    int count = (int) u32(body + 4);
                    List<Long> cto = new ArrayList<>();
                    for (int e = 0; e < count; e++) {
                        long n = u32(body + 8 + e * 8);
                        long off = version == 1
                                ? (int) u32(body + 12 + e * 8)
                                : u32(body + 12 + e * 8);
                        for (long k = 0; k < n; k++) cto.add(off);
                    }
                    track.cto = toLongArray(cto);
                    break;
                }
                case "stsc": {
                    int count = (int) u32(body + 4);
                    track.stsc = new int[count][2];
                    for (int e = 0; e < count; e++) {
                        track.stsc[e][0] = (int) u32(body + 8 + e * 12);
                        track.stsc[e][1] = (int) u32(body + 12 + e * 12);
                    }
                    break;
                }
                case "stsz": {
                    int sampleSize = (int) u32(body + 4);
                    int count = (int) u32(body + 8);
                    track.sampleSizes = new int[count];
                    for (int e = 0; e < count; e++) {
                        track.sampleSizes[e] = sampleSize != 0
                                ? sampleSize : (int) u32(body + 12 + e * 4);
                    }
                    break;
                }
                case "stco": {
                    int count = (int) u32(body + 4);
                    track.chunkOffsets = new long[count];
                    for (int e = 0; e < count; e++) {
                        track.chunkOffsets[e] = u32(body + 8 + e * 4);
                    }
                    break;
                }
                case "co64": {
                    int count = (int) u32(body + 4);
                    track.chunkOffsets = new long[count];
                    for (int e = 0; e < count; e++) {
                        track.chunkOffsets[e] = u64(body + 8 + e * 8);
                    }
                    break;
                }
                default:
                    break;
            }
            i += size;
        }
    }

    private void parseStsd(int body, int boxEnd, Track track) {
        int count = (int) u32(body + 4);
        int entry = body + 8;
        for (int e = 0; e < count && entry + 8 <= boxEnd; e++) {
            long entrySize = u32(entry);
            String entryType = str(entry + 4, 4);
            if ("avc1".equals(entryType) || "avc3".equals(entryType)) {
                track.width = u16(entry + 32);
                track.height = u16(entry + 34);
                // 子盒子从 entry+86 开始找 avcC
                int child = entry + 86;
                int entryEnd = (int) (entry + entrySize);
                while (child + 8 <= entryEnd) {
                    long childSize = u32(child);
                    String childType = str(child + 4, 4);
                    if ("avcC".equals(childType)) {
                        parseAvcC(child + 8, track);
                    }
                    if (childSize < 8) break;
                    child += childSize;
                }
            }
            if (entrySize < 8) break;
            entry += entrySize;
        }
    }

    private void parseAvcC(int body, Track track) {
        int i = body + 5; // 跳过 version/profile/compat/level/lengthSize
        int numSps = data[i++] & 31;
        for (int e = 0; e < numSps; e++) {
            int len = u16(i);
            i += 2;
            if (e == 0) track.sps = slice(i, len);
            i += len;
        }
        int numPps = data[i++] & 255;
        for (int e = 0; e < numPps; e++) {
            int len = u16(i);
            i += 2;
            if (e == 0) track.pps = slice(i, len);
            i += len;
        }
    }

    private void buildSamples(Track t) {
        width = t.width;
        height = t.height;
        if (t.timescale > 0) durationUs = t.duration * 1000000L / t.timescale;
        if (t.sps != null) csd0 = withStartCode(t.sps);
        if (t.pps != null) csd1 = withStartCode(t.pps);

        int total = t.sampleSizes.length;
        long[] offsets = new long[total];
        int sampleIdx = 0;
        for (int chunk = 0; chunk < t.chunkOffsets.length && sampleIdx < total; chunk++) {
            int perChunk = 1;
            for (int e = 0; e < t.stsc.length; e++) {
                if (t.stsc[e][0] <= chunk + 1) perChunk = t.stsc[e][1];
            }
            long off = t.chunkOffsets[chunk];
            for (int k = 0; k < perChunk && sampleIdx < total; k++) {
                offsets[sampleIdx] = off;
                off += t.sampleSizes[sampleIdx];
                sampleIdx++;
            }
        }
        for (int i = 0; i < total; i++) {
            Sample s = new Sample();
            s.offset = offsets[i];
            s.size = t.sampleSizes[i];
            long pts = 0;
            if (t.dts != null && i < t.dts.length) pts = t.dts[i];
            if (t.cto != null && i < t.cto.length) pts += t.cto[i];
            s.ptsUs = t.timescale > 0 ? pts * 1000000L / t.timescale : i * 66666L;
            samples.add(s);
        }
        // edit list 可能让首帧 pts 不为 0，归一化
        long minPts = Long.MAX_VALUE;
        for (Sample s : samples) minPts = Math.min(minPts, s.ptsUs);
        if (minPts > 0 && minPts != Long.MAX_VALUE) {
            for (Sample s : samples) s.ptsUs -= minPts;
        }
        if (durationUs <= 0 && !samples.isEmpty()) {
            long maxPts = 0;
            for (Sample s : samples) maxPts = Math.max(maxPts, s.ptsUs);
            durationUs = maxPts + 66666;
        }
    }

    private byte[] withStartCode(byte[] nal) {
        byte[] out = new byte[nal.length + 4];
        out[2] = 0;
        out[3] = 1;
        System.arraycopy(nal, 0, out, 4, nal.length);
        return out;
    }

    private byte[] slice(int off, int len) {
        byte[] out = new byte[len];
        System.arraycopy(data, off, out, 0, len);
        return out;
    }

    private long u32(int off) {
        return ((long) (data[off] & 255) << 24) | ((data[off + 1] & 255) << 16)
                | ((data[off + 2] & 255) << 8) | (data[off + 3] & 255);
    }

    private long u64(int off) {
        return (u32(off) << 32) | u32(off + 4);
    }

    private int u16(int off) {
        return ((data[off] & 255) << 8) | (data[off + 1] & 255);
    }

    private String str(int off, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i++) sb.append((char) (data[off + i] & 255));
        return sb.toString();
    }

    private long[] toLongArray(List<Long> list) {
        long[] out = new long[list.size()];
        for (int i = 0; i < list.size(); i++) out[i] = list.get(i);
        return out;
    }
}
