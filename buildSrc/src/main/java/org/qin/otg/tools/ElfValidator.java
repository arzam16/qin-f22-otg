package org.qin.otg.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Pure-Java ELF validation for the analyzer binary and kernel module template. */
public final class ElfValidator {
    private static final long PLACEHOLDER_CRC = 0xDEADBEEFL;
    private static final int VERMAGIC_SLOT = 128;

    private static final Map<String, Long> SENTINELS = new LinkedHashMap<>();
    static {
        SENTINELS.put("qin_addr_host_connect", 0xDEAD0001L);
        SENTINELS.put("qin_addr_host_disconnect", 0xDEAD0002L);
        SENTINELS.put("qin_addr_set_vbus", 0xDEAD0003L);
        SENTINELS.put("qin_addr_typec_control", 0xDEAD0004L);
    }

    private ElfValidator() {}

    public static String validateAnalyzer(Path path) {
        try {
            return validateAnalyzer(Files.readAllBytes(path), path.toString());
        } catch (IOException e) {
            throw new IllegalStateException("cannot read analyzer " + path + ": " + e.getMessage(), e);
        }
    }

    public static String validateAnalyzer(byte[] data, String label) {
        require(data.length >= 52, label + ": too small to be ELF32");
        require(data[0] == 0x7f && data[1] == 'E' && data[2] == 'L' && data[3] == 'F',
                label + ": not ELF");
        require(data[4] == 1 && data[5] == 1, label + ": not ELF32 little-endian");
        int eType = u16(data, 16);
        int eMachine = u16(data, 18);
        require(eType == 2, label + ": not ET_EXEC (e_type=" + eType + ")");
        require(eMachine == 40, label + ": not ARM (e_machine=" + eMachine + ")");

        long phoff = u32(data, 28);
        int phentsize = u16(data, 42);
        int phnum = u16(data, 44);
        if (phnum > 0) {
            require(phentsize >= 32, label + ": bad program header entry size");
            for (int i = 0; i < phnum; i++) {
                long off = phoff + (long) i * phentsize;
                require(off + 4 <= data.length, label + ": program header out of range");
                long pType = u32(data, (int) off);
                require(pType != 3, label + ": has PT_INTERP (not static)");
                require(pType != 2, label + ": has PT_DYNAMIC (not static)");
            }
        }

        // Also reject a .dynamic section even if the program header table is odd.
        long shoff = u32(data, 32);
        int shentsize = u16(data, 46);
        int shnum = u16(data, 48);
        if (shoff > 0 && shnum > 0 && shentsize >= 40) {
            require(shoff + (long) shnum * shentsize <= data.length,
                    label + ": section header table out of range");
            for (int i = 0; i < shnum; i++) {
                long off = shoff + (long) i * shentsize;
                long shType = u32(data, (int) off + 4);
                require(shType != 6, label + ": has SHT_DYNAMIC section (not static)");
            }
        }

        return "ELF32 LSB ARM ET_EXEC static (no PT_INTERP/PT_DYNAMIC), "
                + data.length + " bytes, sha256=" + sha256(data);
    }

    public static String validateTemplate(Path path) {
        try {
            return validateTemplate(Files.readAllBytes(path), path.toString());
        } catch (IOException e) {
            throw new IllegalStateException("cannot read template " + path + ": " + e.getMessage(), e);
        }
    }

    public static String validateTemplate(byte[] data, String label) {
        require(data.length >= 52, label + ": too small to be ELF32");
        require(data[0] == 0x7f && data[1] == 'E' && data[2] == 'L' && data[3] == 'F',
                label + ": not ELF");
        require(data[4] == 1 && data[5] == 1, label + ": not ELF32 little-endian");
        int eType = u16(data, 16);
        int eMachine = u16(data, 18);
        require(eType == 1, label + ": not ET_REL (e_type=" + eType + ")");
        require(eMachine == 40, label + ": not ARM (e_machine=" + eMachine + ")");

        List<Section> sections = parseSections(data, label);
        Map<String, Section> byName = new LinkedHashMap<>();
        for (Section s : sections) {
            if (!s.name.isEmpty()) {
                byName.put(s.name, s);
            }
        }

        Map<String, Symbol> syms = parseSymbols(data, sections, byName, label);
        for (Map.Entry<String, Symbol> e : syms.entrySet()) {
            require(e.getValue().shndx != 0, label + ": undefined symbol: " + e.getKey());
        }

        // __versions must contain exactly the module_layout CRC placeholder.
        Section versions = byName.get("__versions");
        require(versions != null, label + ": missing __versions");
        require(versions.size == 64, label + ": __versions has unexpected size " + versions.size);
        byte[] vb = slice(data, versions);
        long crc = u32(vb, 0);
        require(crc == PLACEHOLDER_CRC,
                label + ": __versions CRC 0x" + String.format("%08x", crc)
                        + " != placeholder 0xdeadbeef");
        byte[] moduleLayout = "module_layout\0".getBytes(StandardCharsets.US_ASCII);
        require(startsWith(vb, 4, moduleLayout),
                label + ": __versions entry is not module_layout");

        // .data sentinels via symbols, each present exactly once in .data.
        Section dataSec = byName.get(".data");
        require(dataSec != null, label + ": missing .data");
        for (Map.Entry<String, Long> entry : SENTINELS.entrySet()) {
            String symName = entry.getKey();
            long want = entry.getValue();
            Symbol s = syms.get(symName);
            require(s != null, label + ": missing symbol " + symName);
            require(s.shndx != 0, label + ": bad symbol section for " + symName);
            require(s.shndx == dataSec.index,
                    label + ": symbol " + symName + " not in .data (shndx=" + s.shndx
                            + ", expected=" + dataSec.index + ")");
            require(s.value % 4 == 0 && s.value + 4 <= dataSec.size,
                    label + ": symbol " + symName + " out of range");
            long val = u32(slice(data, dataSec), (int) s.value);
            require(val == want, label + ": symbol " + symName + " value 0x"
                    + String.format("%08x", val) + " != sentinel 0x" + String.format("%08x", want));
            int count = 0;
            byte[] db = slice(data, dataSec);
            for (int i = 0; i + 4 <= db.length; i += 4) {
                if (u32(db, i) == want) {
                    count++;
                }
            }
            require(count == 1, label + ": sentinel 0x" + String.format("%08x", want)
                    + " occurs " + count + " times in .data");
        }

        // this_module size sanity.
        Section tm = byName.get(".gnu.linkonce.this_module");
        require(tm != null && tm.size >= 64 && tm.size % 4 == 0,
                label + ": bad/missing .gnu.linkonce.this_module");
        Symbol thisModuleSym = syms.get("__this_module");
        require(thisModuleSym != null && thisModuleSym.size == tm.size,
                label + ": __this_module symbol size mismatch");

        // .modinfo must carry exactly one zeroed 128-byte vermagic slot.
        Section mi = byName.get(".modinfo");
        require(mi != null, label + ": missing .modinfo");
        byte[] mb = slice(data, mi);
        byte[] prefix = "vermagic=".getBytes(StandardCharsets.US_ASCII);
        List<Integer> vermagicOffsets = findAll(mb, prefix);
        require(vermagicOffsets.size() == 1,
                label + ": .modinfo must contain exactly one vermagic entry, found "
                        + vermagicOffsets.size());
        int vOff = vermagicOffsets.get(0);
        require(vOff + prefix.length + VERMAGIC_SLOT == mb.length,
                label + ": .modinfo vermagic slot is not at the end of the section");
        for (int i = vOff + prefix.length; i < vOff + prefix.length + VERMAGIC_SLOT; i++) {
            require(mb[i] == 0, label + ": .modinfo vermagic slot is not zeroed");
        }

        // Raw marker checks for the placeholder CRC and address sentinel bytes.
        require(contains(data, new byte[] {(byte) 0xef, (byte) 0xbe, (byte) 0xad, (byte) 0xde}),
                label + ": missing placeholder module_layout CRC 0xdeadbeef bytes");
        require(contains(data, new byte[] {0x04, 0x00, (byte) 0xad, (byte) 0xde}),
                label + ": missing address sentinel 0xdead0004 bytes");

        return "ELF32 LSB ARM ET_REL, " + data.length + " bytes, .modinfo=" + mi.size
                + " bytes (vermagic slot " + VERMAGIC_SLOT + " zeroed), __versions CRC=0xdeadbeef, "
                + "sentinels=4, this_module=" + tm.size + " bytes, no undefined symbols, sha256="
                + sha256(data);
    }

    private static List<Section> parseSections(byte[] data, String label) {
        long shoff = u32(data, 32);
        int shentsize = u16(data, 46);
        int shnum = u16(data, 48);
        int shstrndx = u16(data, 50);
        require(shentsize >= 40 && shnum > 0 && shstrndx < shnum,
                label + ": bad section header table");
        require(shoff + (long) shnum * shentsize <= data.length,
                label + ": section header table out of range");
        List<Section> sections = new ArrayList<>(shnum);
        for (int i = 0; i < shnum; i++) {
            long h = shoff + (long) i * shentsize;
            Section s = new Section();
            s.index = i;
            s.nameOff = u32(data, (int) h);
            s.type = u32(data, (int) h + 4);
            s.offset = u32(data, (int) h + 16);
            s.size = u32(data, (int) h + 20);
            s.link = u32(data, (int) h + 24);
            s.name = "";
            sections.add(s);
        }
        Section shstr = sections.get(shstrndx);
        require(shstr.offset + shstr.size <= data.length, label + ": bad .shstrtab");
        for (Section s : sections) {
            if (s.nameOff >= shstr.size) {
                // The null section has name offset 0 and an empty name.
                if (s.index == 0 && s.nameOff == 0) {
                    continue;
                }
                throw new IllegalStateException(label + ": bad section name offset");
            }
            int start = (int) (shstr.offset + s.nameOff);
            int end = start;
            int limit = (int) (shstr.offset + shstr.size);
            while (end < limit && data[end] != 0) {
                end++;
            }
            require(end < limit, label + ": bad section name");
            s.name = new String(data, start, end - start, StandardCharsets.UTF_8);
            if (s.index != 0 && s.type != 8) { // SHT_NOBITS has no file contents
                require(s.offset + s.size <= data.length,
                        label + ": section " + s.name + " out of range");
            }
        }
        return sections;
    }

    private static Map<String, Symbol> parseSymbols(
            byte[] data, List<Section> sections, Map<String, Section> byName, String label) {
        Section sym = byName.get(".symtab");
        require(sym != null, label + ": missing .symtab");
        require(sym.link < sections.size(), label + ": bad .symtab link");
        Section strtab = sections.get((int) sym.link);
        require(strtab.offset + strtab.size <= data.length, label + ": bad .strtab");
        Map<String, Symbol> out = new LinkedHashMap<>();
        for (int i = 0; i < sym.size / 16; i++) {
            int o = (int) (sym.offset + (long) i * 16);
            require(o + 16 <= data.length, label + ": symbol table out of range");
            long stName = u32(data, o);
            if (stName == 0) {
                continue;
            }
            require(stName < strtab.size, label + ": bad symbol name offset");
            int so = (int) (strtab.offset + stName);
            int end = so;
            int limit = (int) (strtab.offset + strtab.size);
            while (end < limit && data[end] != 0) {
                end++;
            }
            require(end < limit, label + ": unterminated symbol name");
            String name = new String(data, so, end - so, StandardCharsets.UTF_8);
            Symbol s = new Symbol();
            s.value = u32(data, o + 4);
            s.size = u32(data, o + 8);
            s.shndx = u16(data, o + 14);
            out.put(name, s);
        }
        return out;
    }

    private static byte[] slice(byte[] data, Section s) {
        return Arrays.copyOfRange(data, (int) s.offset, (int) (s.offset + s.size));
    }

    private static boolean startsWith(byte[] data, int off, byte[] prefix) {
        if (off + prefix.length > data.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (data[off + i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean contains(byte[] data, byte[] needle) {
        return !findAll(data, needle).isEmpty();
    }

    private static List<Integer> findAll(byte[] data, byte[] needle) {
        List<Integer> result = new ArrayList<>();
        if (needle.length == 0 || data.length < needle.length) {
            return result;
        }
        outer:
        for (int i = 0; i <= data.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j]) {
                    continue outer;
                }
            }
            result.add(i);
        }
        return result;
    }

    public static String sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b & 0xff));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha256(Path path) {
        try {
            return sha256(Files.readAllBytes(path));
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + path + ": " + e.getMessage(), e);
        }
    }

    private static int u16(byte[] d, int o) {
        return (d[o] & 0xff) | ((d[o + 1] & 0xff) << 8);
    }

    private static long u32(byte[] d, int o) {
        return ((long) (d[o] & 0xff))
                | ((long) (d[o + 1] & 0xff) << 8)
                | ((long) (d[o + 2] & 0xff) << 16)
                | ((long) (d[o + 3] & 0xff) << 24);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException("validation failed: " + message);
        }
    }

    private static final class Section {
        int index;
        long nameOff;
        long type;
        long offset;
        long size;
        long link;
        String name;
    }

    private static final class Symbol {
        long value;
        long size;
        int shndx;
    }
}
