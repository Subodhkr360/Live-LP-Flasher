package com.subodhkr360.liveflasher;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class RootFlasher {
    private static final String SUPER_DEV = "/dev/block/by-name/super";
    private static final int LP_GEOMETRY_MAGIC = 0x616c4467;
    private static final int LP_HEADER_MAGIC = 0x414C5030;
    private static final int SPARSE_HEADER_MAGIC = 0xED26FF3A;
    private static final int ALIGN_SECTORS = 2048; // 1 MiB alignment

    static class Range {
        long start;
        long end; // exclusive
        String label;

        Range(long start, long end, String label) {
            this.start = start;
            this.end = end;
            this.label = label;
        }
    }

    static class ExtentInfo {
        long numSectors;
        int targetType;
        long startSector;
        int targetSource;
    }

    static class PartInfo {
        int index;
        String name;
        String group;
        int groupIndex;
        int firstExtentIndex;
        int numExtents;
        long startSector;
        long numSectors;
        List<ExtentInfo> extents = new ArrayList<>();
    }

    public static void main(String[] args) {
        try {
            if (args.length < 1) {
                System.err.println("Usage: RootFlasher <info|flash|backup-part|backup-super> ...");
                System.exit(1);
            }
            if ("info".equals(args[0])) {
                cmdInfo();
            } else if ("flash".equals(args[0])) {
                if (args.length < 4) throw new RuntimeException("Missing args for flash");
                cmdFlash(args[1], args[2], args[3]);
            } else if ("backup-part".equals(args[0])) {
                if (args.length < 3) throw new RuntimeException("Missing args for backup-part");
                cmdBackupPart(args[1], args[2]);
            } else if ("backup-super".equals(args[0])) {
                if (args.length < 2) throw new RuntimeException("Missing args for backup-super");
                cmdBackupSuper(args[1]);
            } else {
                throw new RuntimeException("Unknown command: " + args[0]);
            }
        } catch (Throwable t) {
            System.out.println("ERROR|" + t.getMessage());
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static byte[] sha256(byte[] data, int offset, int len) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(data, offset, len);
        return md.digest();
    }

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte v : b) {
            sb.append(String.format("%02x", v & 0xff));
        }
        return sb.toString();
    }

    private static String readCString(byte[] buf, int off, int maxLen) {
        int end = off;
        while (end < off + maxLen && buf[end] != 0) end++;
        return new String(buf, off, end - off, StandardCharsets.UTF_8);
    }

    private static String timestamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }

    private static String getProp(String key) {
        try {
            Process p = new ProcessBuilder("getprop", key).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line = br.readLine();
                p.waitFor();
                return line != null ? line.trim() : "";
            }
        } catch (Exception e) {
            return "";
        }
    }

    private static List<Range> getActiveDmRanges() {
        List<Range> ranges = new ArrayList<>();
        try {
            String superReal = new File(SUPER_DEV).getCanonicalPath();
            Process st = new ProcessBuilder("stat", "-c", "%t:%T", superReal).start();
            String majMin = "";
            try (BufferedReader br = new BufferedReader(new InputStreamReader(st.getInputStream()))) {
                String line = br.readLine();
                st.waitFor();
                if (line != null && line.contains(":")) {
                    String[] p = line.trim().split(":");
                    majMin = Integer.parseInt(p[0], 16) + ":" + Integer.parseInt(p[1], 16);
                }
            }

            Process lp = new ProcessBuilder("dmctl", "list", "devices").start();
            List<String> dmNames = new ArrayList<>();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(lp.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("Available")) continue;
                    String[] parts = line.split("\\s+");
                    if (parts.length >= 1) dmNames.add(parts[0]);
                }
            }
            lp.waitFor();

            for (String dm : dmNames) {
                Process tp = new ProcessBuilder("dmctl", "table", dm).start();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(tp.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.contains("linear,")) {
                            String[] colon = line.split(":");
                            if (colon.length >= 2) {
                                String[] span = colon[0].trim().split("-");
                                long len = Long.parseLong(span[1]) - Long.parseLong(span[0]);
                                String rhs = line.substring(line.indexOf("linear,") + 7).trim();
                                String[] tok = rhs.split("\\s+");
                                if (tok.length >= 2 && (majMin.isEmpty() || tok[0].equals(majMin))) {
                                    long startSec = Long.parseLong(tok[1]);
                                    ranges.add(new Range(startSec, startSec + len, "dm:" + dm));
                                }
                            }
                        }
                    }
                }
                tp.waitFor();
            }
        } catch (Exception ignored) {
        }
        return ranges;
    }

    private static byte[] readSuperHeader1M(RandomAccessFile raf) throws Exception {
        byte[] hdr1M = new byte[1048576];
        raf.seek(0);
        raf.readFully(hdr1M);
        return hdr1M;
    }

    private static List<Range> mergeRanges(List<Range> raw) {
        if (raw.isEmpty()) return raw;
        List<Range> sorted = new ArrayList<>(raw);
        Collections.sort(sorted, new Comparator<Range>() {
            @Override
            public int compare(Range a, Range b) {
                return Long.compare(a.start, b.start);
            }
        });
        List<Range> merged = new ArrayList<>();
        Range cur = new Range(sorted.get(0).start, sorted.get(0).end, sorted.get(0).label);
        for (int i = 1; i < sorted.size(); i++) {
            Range r = sorted.get(i);
            if (r.start <= cur.end) {
                if (r.end > cur.end) cur.end = r.end;
            } else {
                merged.add(cur);
                cur = new Range(r.start, r.end, r.label);
            }
        }
        merged.add(cur);
        return merged;
    }

    private static List<Range> computeFreeGaps(List<Range> blocked, long firstSector, long lastAllowedSector) {
        List<Range> merged = mergeRanges(blocked);
        List<Range> gaps = new ArrayList<>();
        long cursor = ((firstSector + ALIGN_SECTORS - 1) / ALIGN_SECTORS) * ALIGN_SECTORS;
        for (Range r : merged) {
            if (r.end <= cursor) continue;
            long gapEnd = (r.start / 8L) * 8L;
            if (gapEnd > cursor) {
                gaps.add(new Range(cursor, gapEnd, "free"));
            }
            long next = ((r.end + ALIGN_SECTORS - 1) / ALIGN_SECTORS) * ALIGN_SECTORS;
            if (next > cursor) cursor = next;
        }
        if (lastAllowedSector > cursor) {
            gaps.add(new Range(cursor, (lastAllowedSector / 8L) * 8L, "free"));
        }
        return gaps;
    }

    /**
     * Prefer a single contiguous free gap if available; otherwise split across multiple unmounted gaps.
     */
    private static List<ExtentInfo> allocateSafeExtents(List<Range> blocked, long firstSector, long lastAllowedSector, long neededSectors) {
        List<Range> gaps = computeFreeGaps(blocked, firstSector, lastAllowedSector);
        for (Range g : gaps) {
            if (g.end - g.start >= neededSectors) {
                ExtentInfo ex = new ExtentInfo();
                ex.startSector = g.start;
                ex.numSectors = neededSectors;
                ex.targetType = 0;
                ex.targetSource = 0;
                return Collections.singletonList(ex);
            }
        }
        List<Range> bySize = new ArrayList<>(gaps);
        Collections.sort(bySize, new Comparator<Range>() {
            @Override
            public int compare(Range a, Range b) {
                return Long.compare(b.end - b.start, a.end - a.start);
            }
        });
        List<ExtentInfo> alloc = new ArrayList<>();
        long rem = neededSectors;
        for (Range g : bySize) {
            long avail = ((g.end - g.start) / 8L) * 8L;
            if (avail < ALIGN_SECTORS) continue;
            long take = Math.min(avail, rem);
            ExtentInfo ex = new ExtentInfo();
            ex.startSector = g.start;
            ex.numSectors = take;
            ex.targetType = 0;
            ex.targetSource = 0;
            alloc.add(ex);
            rem -= take;
            if (rem == 0) break;
        }
        if (rem > 0) return null;
        return alloc;
    }

    private static void cmdInfo() throws Exception {
        String slot = getProp("ro.boot.slot_suffix");
        boolean isAOnly = slot.isEmpty();
        try (RandomAccessFile raf = new RandomAccessFile(SUPER_DEV, "r")) {
            byte[] hdr1M = readSuperHeader1M(raf);
            ByteBuffer bb = ByteBuffer.wrap(hdr1M).order(ByteOrder.LITTLE_ENDIAN);

            int gMagic = bb.getInt(4096);
            if (gMagic != LP_GEOMETRY_MAGIC) {
                throw new RuntimeException("Invalid LP geometry magic: 0x" + Integer.toHexString(gMagic));
            }
            int maxMeta = bb.getInt(4096 + 40);
            int slotCount = bb.getInt(4096 + 44);

            int slotOff = 12288;
            int hMagic = bb.getInt(slotOff);
            if (hMagic != LP_HEADER_MAGIC) {
                throw new RuntimeException("Invalid LP header magic at slot 0");
            }
            int hsz = bb.getInt(slotOff + 8);
            int pOff = bb.getInt(slotOff + 80);
            int pNum = bb.getInt(slotOff + 84);
            int pSz = bb.getInt(slotOff + 88);
            int eOff = bb.getInt(slotOff + 92);
            int eSz = bb.getInt(slotOff + 100);
            int gOff = bb.getInt(slotOff + 104);
            int gNum = bb.getInt(slotOff + 108);
            int gSz = bb.getInt(slotOff + 112);
            int bOff = bb.getInt(slotOff + 116);

            int tblBase = slotOff + hsz;
            long firstLogicalSector = bb.getLong(tblBase + bOff);
            long superSize = bb.getLong(tblBase + bOff + 16);

            String[] groupNames = new String[gNum];
            for (int i = 0; i < gNum; i++) {
                int go = tblBase + gOff + i * gSz;
                groupNames[i] = readCString(hdr1M, go, 36);
            }

            long maxUsedEnd = firstLogicalSector;
            long totalUsedSectors = 0;
            List<PartInfo> parts = new ArrayList<>();
            for (int i = 0; i < pNum; i++) {
                int po = tblBase + pOff + i * pSz;
                PartInfo pi = new PartInfo();
                pi.index = i;
                pi.name = readCString(hdr1M, po, 36);
                pi.firstExtentIndex = bb.getInt(po + 40);
                pi.numExtents = bb.getInt(po + 44);
                pi.groupIndex = bb.getInt(po + 48);
                pi.group = pi.groupIndex < gNum ? groupNames[pi.groupIndex] : "unknown";
                for (int j = 0; j < pi.numExtents; j++) {
                    int eo = tblBase + eOff + (pi.firstExtentIndex + j) * eSz;
                    long nsec = bb.getLong(eo);
                    int ttype = bb.getInt(eo + 8);
                    long tdata = bb.getLong(eo + 12);
                    if (j == 0) pi.startSector = tdata;
                    pi.numSectors += nsec;
                    if (ttype == 0) {
                        totalUsedSectors += nsec;
                        if (tdata + nsec > maxUsedEnd) maxUsedEnd = tdata + nsec;
                    }
                }
                parts.add(pi);
            }

            long totalSectors = superSize / 512L;
            long freeTailBytes = Math.max(0L, (totalSectors - 4096L - maxUsedEnd) * 512L);
            long totalFreeBytes = Math.max(0L, (totalSectors - 4096L - totalUsedSectors) * 512L);

            System.out.println("SLOT_MODE=" + (isAOnly ? "A-Only" : "A/B"));
            System.out.println("ACTIVE_SLOT=" + (isAOnly ? "none" : slot));
            System.out.println("SUPER_SIZE=" + superSize);
            System.out.println("MAX_USED_SECTOR=" + maxUsedEnd);
            System.out.println("FREE_TAIL_BYTES=" + freeTailBytes);
            System.out.println("TOTAL_FREE_BYTES=" + totalFreeBytes);
            System.out.println("META_SLOTS=" + slotCount + ",MAX_META=" + maxMeta);
            for (PartInfo pi : parts) {
                if (isAOnly) {
                    if (pi.numExtents > 0 || !pi.name.endsWith("_b")) {
                        System.out.println("PART|" + pi.name + "|" + pi.group + "|" + pi.startSector + "|" + pi.numSectors + "|" + (pi.numSectors * 512L));
                    }
                } else {
                    if (pi.numExtents > 0 || pi.name.endsWith(slot)) {
                        System.out.println("PART|" + pi.name + "|" + pi.group + "|" + pi.startSector + "|" + pi.numSectors + "|" + (pi.numSectors * 512L));
                    }
                }
            }
        }
    }

    private static void cmdFlash(String partName, String imgPath, String backupDir) throws Exception {
        File imgFile = new File(imgPath);
        if (!imgFile.exists() || !imgFile.isFile()) {
            throw new RuntimeException("Image file not found: " + imgPath);
        }
        long imgSize = imgFile.length();
        if (imgSize <= 0 || imgSize % 4096 != 0) {
            throw new RuntimeException("Image size (" + imgSize + ") must be > 0 and 4096-byte aligned");
        }
        long neededSectors = imgSize / 512L;

        byte[] magicBuf = new byte[4];
        try (FileInputStream fis = new FileInputStream(imgFile)) {
            if (fis.read(magicBuf) == 4) {
                int m = ByteBuffer.wrap(magicBuf).order(ByteOrder.LITTLE_ENDIAN).getInt(0);
                if (m == SPARSE_HEADER_MAGIC) {
                    throw new RuntimeException("Android sparse image detected! Convert to raw .img first (simg2img).");
                }
            }
        }

        System.out.println("LOG|Computing SHA-256 of " + imgFile.getName() + " (" + (imgSize / (1024 * 1024)) + " MB)...");
        MessageDigest srcMd = MessageDigest.getInstance("SHA-256");
        byte[] ioBuf = new byte[4 * 1024 * 1024];
        long hashed = 0;
        int lastPct = -1;
        try (FileInputStream fis = new FileInputStream(imgFile)) {
            int n;
            while ((n = fis.read(ioBuf)) > 0) {
                srcMd.update(ioBuf, 0, n);
                hashed += n;
                int pct = (int) ((hashed * 100L) / imgSize);
                if (pct != lastPct && (pct % 5 == 0 || pct == 100)) {
                    System.out.println("PROGRESS|Hashing|" + pct);
                    lastPct = pct;
                }
            }
        }
        String srcSha = toHex(srcMd.digest());
        System.out.println("LOG|Source SHA-256: " + srcSha);

        List<Range> dmRanges = getActiveDmRanges();
        System.out.println("LOG|Protected active dm-linear mappings: " + dmRanges.size());

        try (RandomAccessFile raf = new RandomAccessFile(SUPER_DEV, "rw")) {
            byte[] hdr1M = readSuperHeader1M(raf);
            ByteBuffer bb = ByteBuffer.wrap(hdr1M).order(ByteOrder.LITTLE_ENDIAN);

            int gMagic = bb.getInt(4096);
            if (gMagic != LP_GEOMETRY_MAGIC) {
                throw new RuntimeException("Invalid LP geometry magic");
            }
            int gSize = bb.getInt(4096 + 4);
            byte[] gChk = Arrays.copyOfRange(hdr1M, 4096 + 8, 4096 + 40);
            byte[] gCopy = Arrays.copyOfRange(hdr1M, 4096, 4096 + gSize);
            Arrays.fill(gCopy, 8, 40, (byte) 0);
            if (!Arrays.equals(sha256(gCopy, 0, gCopy.length), gChk)) {
                throw new RuntimeException("LP geometry SHA-256 mismatch!");
            }

            int maxMeta = bb.getInt(4096 + 40);
            int slotCount = bb.getInt(4096 + 44);

            File bDir = new File(backupDir);
            if (!bDir.exists()) bDir.mkdirs();
            File bFile = new File(bDir, "super_lp_backup_" + partName + "_" + timestamp() + ".bin");
            try (FileOutputStream fos = new FileOutputStream(bFile)) {
                fos.write(hdr1M);
                fos.getFD().sync();
            }
            System.out.println("LOG|Backed up LP header to " + bFile.getAbsolutePath());

            int s0 = 12288;
            int hsz0 = bb.getInt(s0 + 8);
            int pOff0 = bb.getInt(s0 + 80);
            int pNum0 = bb.getInt(s0 + 84);
            int pSz0 = bb.getInt(s0 + 88);
            int eOff0 = bb.getInt(s0 + 92);
            int eSz0 = bb.getInt(s0 + 100);
            int gOff0 = bb.getInt(s0 + 104);
            int gSz0 = bb.getInt(s0 + 112);
            int bOff0 = bb.getInt(s0 + 116);
            int tbl0 = s0 + hsz0;

            long firstLogicalSector = bb.getLong(tbl0 + bOff0);
            long superSize = bb.getLong(tbl0 + bOff0 + 16);
            long lastAllowedSector = (superSize / 512L) - 4096L;

            List<Range> blocked = new ArrayList<>(dmRanges);
            int targetPartIdx = -1;
            int targetGroupIdx = -1;

            for (int i = 0; i < pNum0; i++) {
                int po = tbl0 + pOff0 + i * pSz0;
                String name = readCString(hdr1M, po, 36);
                int fei = bb.getInt(po + 40);
                int nei = bb.getInt(po + 44);
                int gi = bb.getInt(po + 48);
                if (name.equals(partName)) {
                    targetPartIdx = i;
                    targetGroupIdx = gi;
                } else {
                    for (int j = 0; j < nei; j++) {
                        int eo = tbl0 + eOff0 + (fei + j) * eSz0;
                        long nsec = bb.getLong(eo);
                        int ttype = bb.getInt(eo + 8);
                        long tdata = bb.getLong(eo + 12);
                        if (ttype == 0 && nsec > 0) {
                            blocked.add(new Range(tdata, tdata + nsec, "lp:" + name));
                        }
                    }
                }
            }

            if (targetPartIdx < 0) {
                throw new RuntimeException("Partition not found in super: " + partName);
            }

            long groupMaxBytes = bb.getLong(tbl0 + gOff0 + targetGroupIdx * gSz0 + 40);
            if (groupMaxBytes > 0) {
                long groupUsedBytes = imgSize;
                for (int i = 0; i < pNum0; i++) {
                    if (i == targetPartIdx) continue;
                    int po = tbl0 + pOff0 + i * pSz0;
                    if (bb.getInt(po + 48) == targetGroupIdx) {
                        int fei = bb.getInt(po + 40);
                        int nei = bb.getInt(po + 44);
                        for (int j = 0; j < nei; j++) {
                            groupUsedBytes += bb.getLong(tbl0 + eOff0 + (fei + j) * eSz0) * 512L;
                        }
                    }
                }
                if (groupUsedBytes > groupMaxBytes) {
                    throw new RuntimeException("Exceeds group max size (" + (groupUsedBytes / (1024 * 1024)) + " MB > " + (groupMaxBytes / (1024 * 1024)) + " MB)");
                }
            }

            List<ExtentInfo> newExtents = allocateSafeExtents(blocked, firstLogicalSector, lastAllowedSector, neededSectors);
            if (newExtents == null || newExtents.isEmpty()) {
                throw new RuntimeException("Not enough unmounted free space in super for " + (imgSize / (1024 * 1024)) + " MB (reboot first to release old mounted sectors).");
            }
            for (int k = 0; k < newExtents.size(); k++) {
                ExtentInfo ex = newExtents.get(k);
                System.out.println("LOG|Allocated extent #" + (k + 1) + ": sectors " + ex.startSector + " .. " + (ex.startSector + ex.numSectors));
            }

            long written = 0;
            lastPct = -1;
            try (FileInputStream fis = new FileInputStream(imgFile)) {
                for (ExtentInfo ex : newExtents) {
                    long exBytes = ex.numSectors * 512L;
                    raf.seek(ex.startSector * 512L);
                    long rem = exBytes;
                    while (rem > 0) {
                        int toRead = (int) Math.min(ioBuf.length, rem);
                        int n = fis.read(ioBuf, 0, toRead);
                        if (n <= 0) throw new RuntimeException("Unexpected EOF reading " + imgPath);
                        raf.write(ioBuf, 0, n);
                        rem -= n;
                        written += n;
                        int pct = (int) ((written * 100L) / imgSize);
                        if (pct != lastPct && (pct % 5 == 0 || pct == 100)) {
                            System.out.println("PROGRESS|Writing|" + pct);
                            lastPct = pct;
                        }
                    }
                }
            }
            raf.getFD().sync();

            System.out.println("LOG|Verifying written image SHA-256...");
            MessageDigest devMd = MessageDigest.getInstance("SHA-256");
            long verified = 0;
            lastPct = -1;
            for (ExtentInfo ex : newExtents) {
                long exBytes = ex.numSectors * 512L;
                raf.seek(ex.startSector * 512L);
                long rem = exBytes;
                while (rem > 0) {
                    int toRead = (int) Math.min(ioBuf.length, rem);
                    raf.readFully(ioBuf, 0, toRead);
                    devMd.update(ioBuf, 0, toRead);
                    rem -= toRead;
                    verified += toRead;
                    int pct = (int) ((verified * 100L) / imgSize);
                    if (pct != lastPct && (pct % 5 == 0 || pct == 100)) {
                        System.out.println("PROGRESS|Verifying|" + pct);
                        lastPct = pct;
                    }
                }
            }
            String devSha = toHex(devMd.digest());
            if (!devSha.equals(srcSha)) {
                throw new RuntimeException("SHA-256 mismatch! Aborting metadata update. expected=" + srcSha + " got=" + devSha);
            }
            System.out.println("LOG|Write verified! SHA-256 matches.");

            int totalSlots = slotCount * 2;
            for (int s = 0; s < totalSlots; s++) {
                int off = 12288 + s * maxMeta;
                if (off + 256 > hdr1M.length) break;
                int hm = bb.getInt(off);
                if (hm != LP_HEADER_MAGIC) continue;

                int hsz = bb.getInt(off + 8);
                int tsz = bb.getInt(off + 44);
                byte[] origTchk = Arrays.copyOfRange(hdr1M, off + 48, off + 80);
                int tblStart = off + hsz;
                if (!Arrays.equals(sha256(hdr1M, tblStart, tsz), origTchk)) {
                    throw new RuntimeException("Table checksum mismatch in slot " + s + " before patch");
                }

                int pOff = bb.getInt(off + 80);
                int pNum = bb.getInt(off + 84);
                int pSz = bb.getInt(off + 88);
                int eOff = bb.getInt(off + 92);
                int eSz = bb.getInt(off + 100);
                int gOff = bb.getInt(off + 104);
                int gNum = bb.getInt(off + 108);
                int gSz = bb.getInt(off + 112);
                int bOff = bb.getInt(off + 116);
                int bNum = bb.getInt(off + 120);
                int bSz = bb.getInt(off + 124);

                byte[] partsBytes = Arrays.copyOfRange(hdr1M, tblStart + pOff, tblStart + pOff + pNum * pSz);
                byte[] groupsBytes = Arrays.copyOfRange(hdr1M, tblStart + gOff, tblStart + gOff + gNum * gSz);
                byte[] bdevsBytes = Arrays.copyOfRange(hdr1M, tblStart + bOff, tblStart + bOff + bNum * bSz);

                ByteBuffer pBuf = ByteBuffer.wrap(partsBytes).order(ByteOrder.LITTLE_ENDIAN);
                List<ExtentInfo> rebuiltExtents = new ArrayList<>();
                for (int i = 0; i < pNum; i++) {
                    int po = i * pSz;
                    int oldFei = pBuf.getInt(po + 40);
                    int oldNei = pBuf.getInt(po + 44);
                    int newFei = rebuiltExtents.size();
                    if (i == targetPartIdx) {
                        rebuiltExtents.addAll(newExtents);
                        pBuf.putInt(po + 40, newFei);
                        pBuf.putInt(po + 44, newExtents.size());
                    } else {
                        for (int j = 0; j < oldNei; j++) {
                            int eo = tblStart + eOff + (oldFei + j) * eSz;
                            ExtentInfo ex = new ExtentInfo();
                            ex.numSectors = bb.getLong(eo);
                            ex.targetType = bb.getInt(eo + 8);
                            ex.startSector = bb.getLong(eo + 12);
                            ex.targetSource = bb.getInt(eo + 20);
                            rebuiltExtents.add(ex);
                        }
                        pBuf.putInt(po + 40, newFei);
                        pBuf.putInt(po + 44, oldNei);
                    }
                }

                byte[] extBytes = new byte[rebuiltExtents.size() * eSz];
                ByteBuffer eBuf = ByteBuffer.wrap(extBytes).order(ByteOrder.LITTLE_ENDIAN);
                for (int j = 0; j < rebuiltExtents.size(); j++) {
                    ExtentInfo ex = rebuiltExtents.get(j);
                    int eo = j * eSz;
                    eBuf.putLong(eo, ex.numSectors);
                    eBuf.putInt(eo + 8, ex.targetType);
                    eBuf.putLong(eo + 12, ex.startSector);
                    eBuf.putInt(eo + 20, ex.targetSource);
                }

                int newPOff = 0;
                int newEOff = newPOff + partsBytes.length;
                int newGOff = newEOff + extBytes.length;
                int newBOff = newGOff + groupsBytes.length;
                int newTsz = newBOff + bdevsBytes.length;
                if (hsz + newTsz > maxMeta) {
                    throw new RuntimeException("New LP metadata exceeds maxMeta (" + maxMeta + ")");
                }

                Arrays.fill(hdr1M, tblStart, off + maxMeta, (byte) 0);
                System.arraycopy(partsBytes, 0, hdr1M, tblStart + newPOff, partsBytes.length);
                System.arraycopy(extBytes, 0, hdr1M, tblStart + newEOff, extBytes.length);
                System.arraycopy(groupsBytes, 0, hdr1M, tblStart + newGOff, groupsBytes.length);
                System.arraycopy(bdevsBytes, 0, hdr1M, tblStart + newBOff, bdevsBytes.length);

                bb.putInt(off + 44, newTsz);
                bb.putInt(off + 80, newPOff);
                bb.putInt(off + 92, newEOff);
                bb.putInt(off + 96, rebuiltExtents.size());
                bb.putInt(off + 104, newGOff);
                bb.putInt(off + 116, newBOff);

                byte[] newTchk = sha256(hdr1M, tblStart, newTsz);
                System.arraycopy(newTchk, 0, hdr1M, off + 48, 32);

                Arrays.fill(hdr1M, off + 12, off + 44, (byte) 0);
                byte[] newHchk = sha256(hdr1M, off, hsz);
                System.arraycopy(newHchk, 0, hdr1M, off + 12, 32);
            }

            int metaBytesLen = totalSlots * maxMeta;
            byte[] metaSlice = Arrays.copyOfRange(hdr1M, 12288, 12288 + metaBytesLen);
            raf.seek(12288);
            raf.write(metaSlice);
            raf.getFD().sync();

            byte[] rb = new byte[metaBytesLen];
            raf.seek(12288);
            raf.readFully(rb);
            if (!Arrays.equals(rb, metaSlice)) {
                throw new RuntimeException("Metadata readback mismatch!");
            }
        }

        Process lpd = new ProcessBuilder("lpdump", SUPER_DEV).start();
        int rc = lpd.waitFor();
        if (rc != 0) {
            throw new RuntimeException("lpdump verification failed with exit code " + rc);
        }
        System.out.println("DONE|Successfully flashed " + partName + " (" + (imgSize / (1024 * 1024)) + " MB). Reboot to apply!");
    }

    private static void cmdBackupPart(String partName, String outDirPath) throws Exception {
        File outDir = new File(outDirPath);
        if (!outDir.exists() && !outDir.mkdirs()) {
            throw new RuntimeException("Cannot create backup directory: " + outDirPath);
        }

        try (RandomAccessFile raf = new RandomAccessFile(SUPER_DEV, "r")) {
            byte[] hdr1M = readSuperHeader1M(raf);
            ByteBuffer bb = ByteBuffer.wrap(hdr1M).order(ByteOrder.LITTLE_ENDIAN);

            int s0 = 12288;
            if (bb.getInt(s0) != LP_HEADER_MAGIC) {
                throw new RuntimeException("Invalid LP header magic");
            }
            int hsz = bb.getInt(s0 + 8);
            int pOff = bb.getInt(s0 + 80);
            int pNum = bb.getInt(s0 + 84);
            int pSz = bb.getInt(s0 + 88);
            int eOff = bb.getInt(s0 + 92);
            int eSz = bb.getInt(s0 + 100);
            int tbl = s0 + hsz;

            List<ExtentInfo> extents = new ArrayList<>();
            long totalBytes = 0;
            boolean found = false;
            for (int i = 0; i < pNum; i++) {
                int po = tbl + pOff + i * pSz;
                String name = readCString(hdr1M, po, 36);
                if (name.equals(partName)) {
                    found = true;
                    int fei = bb.getInt(po + 40);
                    int nei = bb.getInt(po + 44);
                    for (int j = 0; j < nei; j++) {
                        int eo = tbl + eOff + (fei + j) * eSz;
                        ExtentInfo ex = new ExtentInfo();
                        ex.numSectors = bb.getLong(eo);
                        ex.targetType = bb.getInt(eo + 8);
                        ex.startSector = bb.getLong(eo + 12);
                        extents.add(ex);
                        totalBytes += ex.numSectors * 512L;
                    }
                    break;
                }
            }
            if (!found) throw new RuntimeException("Partition not found: " + partName);
            if (totalBytes <= 0) throw new RuntimeException("Partition " + partName + " is empty (0 bytes)");

            long freeSpace = outDir.getUsableSpace();
            if (freeSpace < totalBytes + (16L * 1024L * 1024L)) {
                throw new RuntimeException("Insufficient storage space! Need " + (totalBytes / (1024 * 1024)) + " MB");
            }

            File outFile = new File(outDir, partName + "_" + timestamp() + ".img");
            System.out.println("LOG|Backing up " + partName + " (" + String.format(Locale.US, "%.1f", totalBytes / (1024.0 * 1024.0)) + " MB) -> " + outFile.getAbsolutePath());

            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[4 * 1024 * 1024];
            long copied = 0;
            int lastPct = -1;

            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                for (ExtentInfo ex : extents) {
                    long exBytes = ex.numSectors * 512L;
                    if (ex.targetType == 0) {
                        raf.seek(ex.startSector * 512L);
                        long rem = exBytes;
                        while (rem > 0) {
                            int n = (int) Math.min(buf.length, rem);
                            raf.readFully(buf, 0, n);
                            fos.write(buf, 0, n);
                            md.update(buf, 0, n);
                            rem -= n;
                            copied += n;
                            int pct = (int) ((copied * 100L) / totalBytes);
                            if (pct != lastPct && (pct % 5 == 0 || pct == 100)) {
                                System.out.println("PROGRESS|Backing up|" + pct);
                                lastPct = pct;
                            }
                        }
                    } else {
                        Arrays.fill(buf, (byte) 0);
                        long rem = exBytes;
                        while (rem > 0) {
                            int n = (int) Math.min(buf.length, rem);
                            fos.write(buf, 0, n);
                            md.update(buf, 0, n);
                            rem -= n;
                            copied += n;
                        }
                    }
                }
                fos.getFD().sync();
            }
            System.out.println("LOG|Backup SHA-256: " + toHex(md.digest()));
            System.out.println("DONE|Saved " + outFile.getName());
        }
    }

    private static void cmdBackupSuper(String outDirPath) throws Exception {
        File outDir = new File(outDirPath);
        if (!outDir.exists() && !outDir.mkdirs()) {
            throw new RuntimeException("Cannot create backup directory: " + outDirPath);
        }

        try (RandomAccessFile raf = new RandomAccessFile(SUPER_DEV, "r")) {
            byte[] hdr1M = readSuperHeader1M(raf);
            ByteBuffer bb = ByteBuffer.wrap(hdr1M).order(ByteOrder.LITTLE_ENDIAN);
            int s0 = 12288;
            if (bb.getInt(s0) != LP_HEADER_MAGIC) {
                throw new RuntimeException("Invalid LP header magic");
            }
            int hsz = bb.getInt(s0 + 8);
            int bOff = bb.getInt(s0 + 116);
            long superSize = bb.getLong(s0 + hsz + bOff + 16);

            long freeSpace = outDir.getUsableSpace();
            if (freeSpace < superSize + (64L * 1024L * 1024L)) {
                throw new RuntimeException("Insufficient storage space! Need " + String.format(Locale.US, "%.2f", superSize / (1024.0 * 1024.0 * 1024.0)) + " GB");
            }

            File outFile = new File(outDir, "super_" + timestamp() + ".img");
            System.out.println("LOG|Backing up full super (" + String.format(Locale.US, "%.2f", superSize / (1024.0 * 1024.0 * 1024.0)) + " GB) -> " + outFile.getAbsolutePath());

            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[4 * 1024 * 1024];
            raf.seek(0);
            long rem = superSize;
            long copied = 0;
            int lastPct = -1;

            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                while (rem > 0) {
                    int n = (int) Math.min(buf.length, rem);
                    raf.readFully(buf, 0, n);
                    fos.write(buf, 0, n);
                    md.update(buf, 0, n);
                    rem -= n;
                    copied += n;
                    int pct = (int) ((copied * 100L) / superSize);
                    if (pct != lastPct && (pct % 2 == 0 || pct == 100)) {
                        System.out.println("PROGRESS|Backing up super|" + pct);
                        lastPct = pct;
                    }
                }
                fos.getFD().sync();
            }
            System.out.println("LOG|super.img SHA-256: " + toHex(md.digest()));
            System.out.println("DONE|Saved " + outFile.getName());
        }
    }
}
