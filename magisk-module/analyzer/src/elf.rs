// SPDX-License-Identifier: GPL-2.0-only
// Minimal, bounds-checked ELF32 little-endian ARM relocatable parser/patcher.

use crate::sha256::sha256_hex;
use std::collections::BTreeMap;

pub const VERMAGIC_SLOT: usize = 128;
pub const SENTINELS: [(&str, u32); 4] = [
    ("qin_addr_host_connect", 0xdead_0001),
    ("qin_addr_host_disconnect", 0xdead_0002),
    ("qin_addr_set_vbus", 0xdead_0003),
    ("qin_addr_typec_control", 0xdead_0004),
];
pub const PLACEHOLDER_CRC: u32 = 0xdead_beef;

#[derive(Debug, Clone)]
pub struct Section {
    pub name: String,
    pub sh_type: u32,
    pub sh_flags: u32,
    pub sh_offset: u32,
    pub sh_size: u32,
    pub sh_link: u32,
    pub sh_entsize: u32,
}

#[derive(Debug, Clone)]
pub struct Symbol {
    pub name: String,
    pub value: u32,
    pub size: u32,
    pub shndx: u16,
}

#[derive(Debug)]
pub struct Elf {
    pub data: Vec<u8>,
    pub sections: Vec<Section>,
    pub syms: Vec<Symbol>,
}

fn rd_u16(d: &[u8], o: usize) -> Result<u16, String> {
    let s = d.get(o..o + 2).ok_or_else(|| "truncated ELF".to_string())?;
    Ok(u16::from_le_bytes([s[0], s[1]]))
}
fn rd_u32(d: &[u8], o: usize) -> Result<u32, String> {
    let s = d.get(o..o + 4).ok_or_else(|| "truncated ELF".to_string())?;
    Ok(u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
}
fn wr_u32(d: &mut [u8], o: usize, v: u32) -> Result<(), String> {
    let s = d.get_mut(o..o + 4).ok_or_else(|| "truncated ELF".to_string())?;
    s.copy_from_slice(&v.to_le_bytes());
    Ok(())
}
fn cstr_at(d: &[u8], off: usize, max: usize) -> Result<String, String> {
    if off >= d.len() || max == 0 {
        return Err("string table offset out of bounds".into());
    }
    let end = (off + max).min(d.len());
    let slice = &d[off..end];
    let n = slice.iter().position(|&b| b == 0).unwrap_or(slice.len());
    Ok(String::from_utf8_lossy(&slice[..n]).to_string())
}

impl Elf {
    pub fn parse(data: &[u8]) -> Result<Self, String> {
        if data.len() < 52 {
            return Err("ELF too small".into());
        }
        if &data[..4] != b"\x7fELF" {
            return Err("not an ELF file".into());
        }
        if data[4] != 1 || data[5] != 1 || data[6] != 1 {
            return Err("unsupported ELF class/endianness/version (need ELF32 LSB)".into());
        }
        let e_type = rd_u16(data, 16)?;
        let e_machine = rd_u16(data, 18)?;
        if e_type != 1 {
            return Err(format!("ELF is not ET_REL (e_type={})", e_type));
        }
        if e_machine != 40 {
            return Err(format!("ELF is not ARM (e_machine={})", e_machine));
        }
        let e_shoff = rd_u32(data, 32)? as usize;
        let e_shentsize = rd_u16(data, 46)? as usize;
        let e_shnum = rd_u16(data, 48)? as usize;
        let e_shstrndx = rd_u16(data, 50)? as usize;
        if e_shnum == 0 || e_shentsize < 40 {
            return Err("ELF has no section headers".into());
        }
        if e_shnum > 4096 {
            return Err("ELF has too many section headers".into());
        }
        let sh_end = e_shoff
            .checked_add(e_shnum.checked_mul(e_shentsize).ok_or("ELF section overflow")?)
            .ok_or("ELF section overflow")?;
        if sh_end > data.len() {
            return Err("ELF section headers exceed file size".into());
        }
        // Borrow shstrtab.
        if e_shstrndx >= e_shnum {
            return Err("ELF section name table index out of range".into());
        }
        let shstr_hdr = e_shoff + e_shstrndx * e_shentsize;
        let shstr_off = rd_u32(data, shstr_hdr + 16)? as usize;
        let shstr_size = rd_u32(data, shstr_hdr + 20)? as usize;
        if shstr_off.checked_add(shstr_size).map_or(true, |e| e > data.len()) {
            return Err("ELF shstrtab out of bounds".into());
        }
        let mut sections = Vec::with_capacity(e_shnum);
        for i in 0..e_shnum {
            let h = e_shoff + i * e_shentsize;
            let sh_name = rd_u32(data, h)? as usize;
            let sh_type = rd_u32(data, h + 4)?;
            let sh_flags = rd_u32(data, h + 8)?;
            let sh_offset = rd_u32(data, h + 16)?;
            let sh_size = rd_u32(data, h + 20)?;
            let sh_link = rd_u32(data, h + 24)?;
            let sh_entsize = rd_u32(data, h + 36)?;
            let name = if i == 0 {
                String::new()
            } else {
                cstr_at(
                    &data[shstr_off..shstr_off + shstr_size],
                    sh_name,
                    shstr_size.saturating_sub(sh_name),
                )
                .map_err(|e| format!("bad section name: {}", e))?
            };
            if sh_type != 8 {
                // SHT_NOBITS has no file bytes.
                let end = (sh_offset as usize)
                    .checked_add(sh_size as usize)
                    .ok_or("ELF section overflow")?;
                if end > data.len() {
                    return Err(format!("ELF section {} exceeds file size", name));
                }
            }
            sections.push(Section {
                name,
                sh_type,
                sh_flags,
                sh_offset,
                sh_size,
                sh_link,
                sh_entsize,
            });
        }
        // Parse .symtab
        let mut syms = Vec::new();
        if let Some(sec) = sections.iter().find(|s| s.name == ".symtab") {
            let link = sec.sh_link as usize;
            let strtab = sections
                .get(link)
                .ok_or("ELF symtab strtab link out of range")?;
            let str_off = strtab.sh_offset as usize;
            let str_size = strtab.sh_size as usize;
            if str_off.checked_add(str_size).map_or(true, |e| e > data.len()) {
                return Err("ELF strtab out of bounds".into());
            }
            let entsize = if sec.sh_entsize == 16 { 16 } else { 16 };
            let count = sec.sh_size as usize / entsize;
            if count > 65536 {
                return Err("ELF has too many symbols".into());
            }
            for i in 0..count {
                let o = sec.sh_offset as usize + i * entsize;
                let st_name = rd_u32(data, o)? as usize;
                let st_value = rd_u32(data, o + 4)?;
                let st_size = rd_u32(data, o + 8)?;
                let st_shndx = rd_u16(data, o + 14)?;
                let name = cstr_at(&data[str_off..str_off + str_size], st_name, str_size)
                    .map_err(|e| format!("bad symbol name: {}", e))?;
                syms.push(Symbol { name, value: st_value, size: st_size, shndx: st_shndx });
            }
        }
        Ok(Elf { data: data.to_vec(), sections, syms })
    }

    pub fn section(&self, name: &str) -> Option<&Section> {
        self.sections.iter().find(|s| s.name == name)
    }

    pub fn section_index(&self, name: &str) -> Option<usize> {
        self.sections.iter().position(|s| s.name == name)
    }

    pub fn sec_bytes(&self, name: &str) -> Option<&[u8]> {
        let s = self.section(name)?;
        self.data.get(s.sh_offset as usize..s.sh_offset as usize + s.sh_size as usize)
    }

    pub fn sym(&self, name: &str) -> Option<&Symbol> {
        self.syms.iter().find(|s| s.name == name)
    }

    pub fn sha256(&self) -> String {
        sha256_hex(&self.data)
    }

    pub fn modinfo_entries(&self) -> Result<Vec<(String, String)>, String> {
        let s = self.section(".modinfo").ok_or("ELF missing .modinfo section")?;
        let b = self.sec_bytes(".modinfo").ok_or("bad .modinfo")?;
        let mut out = Vec::new();
        let mut start = 0usize;
        while start < b.len() {
            let end = b[start..]
                .iter()
                .position(|&c| c == 0)
                .map(|n| start + n)
                .unwrap_or(b.len());
            if end > start {
                let sval = String::from_utf8_lossy(&b[start..end]).to_string();
                if let Some((k, v)) = sval.split_once('=') {
                    out.push((k.to_string(), v.to_string()));
                }
            }
            start = end + 1;
        }
        let _ = s;
        Ok(out)
    }

    pub fn modinfo_get(&self, key: &str) -> Result<Option<String>, String> {
        let entries = self.modinfo_entries()?;
        Ok(entries.into_iter().find(|(k, _)| k == key).map(|(_, v)| v))
    }

    /// Parse 64-byte 4.14 `struct modversion_info` entries.
    pub fn versions(&self) -> Result<Vec<(String, u32)>, String> {
        let b = self.sec_bytes("__versions").ok_or("ELF missing __versions section")?;
        if b.len() % 64 != 0 {
            return Err("__versions size is not a multiple of 64 bytes".into());
        }
        let mut out = Vec::new();
        for chunk in b.chunks_exact(64) {
            let crc = u32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]);
            let name_bytes = &chunk[4..64];
            let n = name_bytes
                .iter()
                .position(|&c| c == 0)
                .ok_or("__versions entry name is not NUL-terminated")?;
            let name = String::from_utf8_lossy(&name_bytes[..n]).to_string();
            if name.is_empty() {
                return Err("__versions entry has empty symbol name".into());
            }
            out.push((name, crc));
        }
        Ok(out)
    }

    pub fn undefined_symbols(&self) -> Vec<String> {
        self.syms
            .iter()
            .filter(|s| !s.name.is_empty() && s.shndx == 0)
            .map(|s| s.name.clone())
            .collect()
    }

    pub fn sym_value(&self, sec_name: &str, sym_name: &str) -> Result<u32, String> {
        let idx = self.section_index(sec_name).ok_or_else(|| format!("missing section {}", sec_name))?;
        let sym = self.sym(sym_name).ok_or_else(|| format!("missing symbol {}", sym_name))?;
        if sym.shndx as usize != idx {
            return Err(format!("symbol {} is not in {}", sym_name, sec_name));
        }
        let s = &self.sections[idx];
        if sym.value >= s.sh_size || sym.value % 4 != 0 {
            return Err(format!("symbol {} value out of range/alignment", sym_name));
        }
        Ok(sym.value)
    }
}

#[derive(Debug, Clone)]
pub struct TemplateInfo {
    pub template_sha256: String,
    pub this_module_size: u32,
    pub modinfo_slot_offset: usize,
}

#[derive(Debug, Clone)]
pub struct TargetModule {
    pub vermagic: String,
    pub module_layout_crc: u32,
    pub this_module_size: u32,
}

pub fn parse_target_module(data: &[u8], name: &str) -> Result<TargetModule, String> {
    let elf = Elf::parse(data).map_err(|e| format!("{}: {}", name, e))?;
    let vermagic = elf
        .modinfo_get("vermagic")
        .map_err(|e| format!("{}: {}", name, e))?
        .ok_or_else(|| format!("{}: missing vermagic in .modinfo", name))?;
    if vermagic.is_empty() || vermagic.len() >= VERMAGIC_SLOT {
        return Err(format!("{}: invalid/oversized vermagic (len {})", name, vermagic.len()));
    }
    if vermagic.contains('\0') || vermagic.bytes().any(|b| b < 0x20 || b == 0x7f) {
        return Err(format!("{}: vermagic has control characters", name));
    }
    let versions = elf.versions().map_err(|e| format!("{}: {}", name, e))?;
    let ml: Vec<&(String, u32)> = versions.iter().filter(|(n, _)| n == "module_layout").collect();
    if ml.len() != 1 {
        return Err(format!("{}: expected exactly one module_layout version entry", name));
    }
    let crc = ml[0].1;
    let tm = elf
        .section(".gnu.linkonce.this_module")
        .ok_or_else(|| format!("{}: missing .gnu.linkonce.this_module", name))?;
    if tm.sh_size < 64 || tm.sh_size % 4 != 0 {
        return Err(format!("{}: invalid this_module size 0x{:x}", name, tm.sh_size));
    }
    Ok(TargetModule { vermagic, module_layout_crc: crc, this_module_size: tm.sh_size })
}

pub fn validate_and_locate_template(elf: &Elf) -> Result<TemplateInfo, String> {
    if !elf.undefined_symbols().is_empty() {
        return Err(format!(
            "template has undefined/imported symbols: {}",
            elf.undefined_symbols().join(", ")
        ));
    }
    let versions = elf.versions()?;
    if versions.len() != 1 || versions[0].0 != "module_layout" || versions[0].1 != PLACEHOLDER_CRC {
        return Err(format!(
            "template __versions must contain only module_layout with placeholder CRC 0x{:08x}",
            PLACEHOLDER_CRC
        ));
    }
    let data = elf.sec_bytes(".data").ok_or("template missing .data")?;
    // All sentinels must appear exactly once in .data, and at their symbols.
    for &(sym, sentinel) in SENTINELS.iter() {
        let off = elf.sym_value(".data", sym)? as usize;
        let w = rd_u32(data, off)?;
        if w != sentinel {
            return Err(format!(
                "template symbol {} value 0x{:08x} != designated sentinel 0x{:08x} (refusing foreign/old template)",
                sym, w, sentinel
            ));
        }
        let mut count = 0usize;
        for chunk in data.chunks_exact(4) {
            if u32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]) == sentinel {
                count += 1;
            }
        }
        if count != 1 {
            return Err(format!(
                "template sentinel 0x{:08x} for {} occurs {} times in .data (expected 1)",
                sentinel, sym, count
            ));
        }
    }
    // Ensure sentinels do not appear outside .data as accidental copies.
    for &(sym, sentinel) in SENTINELS.iter() {
        let pat = sentinel.to_le_bytes();
        let data_off = elf.section(".data").unwrap().sh_offset as usize;
        let mut found_elsewhere = false;
        for (i, w) in elf.data.windows(4).enumerate() {
            if i >= data_off && i + 4 <= data_off + elf.section(".data").unwrap().sh_size as usize {
                continue;
            }
            if w == pat {
                found_elsewhere = true;
                break;
            }
        }
        if found_elsewhere {
            return Err(format!("sentinel for {} found outside .data", sym));
        }
    }
    // .modinfo: find unique "vermagic=" followed by zeroed 128-byte slot.
    let mi = elf.section(".modinfo").ok_or("template missing .modinfo")?;
    let mib = elf.sec_bytes(".modinfo").ok_or("bad .modinfo")?;
    let marker = b"vermagic=";
    let mut slot = None;
    for i in 0..mib.len().saturating_sub(marker.len()) {
        if &mib[i..i + marker.len()] == marker {
            if slot.is_some() {
                return Err("template .modinfo has multiple vermagic= entries".into());
            }
            slot = Some(i + marker.len());
        }
    }
    let slot_off = slot.ok_or("template .modinfo missing vermagic= placeholder")?;
    if slot_off + VERMAGIC_SLOT > mib.len() {
        return Err("template vermagic slot truncated".into());
    }
    if mib[slot_off..slot_off + VERMAGIC_SLOT].iter().any(|&b| b != 0) {
        return Err("template vermagic slot is not zeroed placeholder".into());
    }
    let this_module_size = elf
        .section(".gnu.linkonce.this_module")
        .ok_or("template missing .gnu.linkonce.this_module")?
        .sh_size;
    let this_sym = elf.sym("__this_module").ok_or("template missing __this_module symbol")?;
    if this_sym.size != this_module_size {
        return Err(format!(
            "__this_module symbol size 0x{:x} != section size 0x{:x}",
            this_sym.size, this_module_size
        ));
    }
    let _ = mi;
    Ok(TemplateInfo {
        template_sha256: elf.sha256(),
        this_module_size,
        modinfo_slot_offset: mi.sh_offset as usize + slot_off,
    })
}

pub fn patch_template(
    template: &[u8],
    addrs: &BTreeMap<&'static str, u32>,
    target: &TargetModule,
) -> Result<Vec<u8>, String> {
    let elf = Elf::parse(template)?;
    let info = validate_and_locate_template(&elf)?;
    if info.this_module_size != target.this_module_size {
        return Err(format!(
            "this_module size mismatch: template 0x{:x}, target 0x{:x}",
            info.this_module_size, target.this_module_size
        ));
    }
    let mut out = template.to_vec();
    // Patch address sentinels in .data via symbol table.
    let data_sec = elf.section(".data").ok_or("missing .data")?.clone();
    for &(sym, sentinel) in SENTINELS.iter() {
        let logical = match sym {
            "qin_addr_host_connect" => "musb_typec_host_connect",
            "qin_addr_host_disconnect" => "musb_typec_host_disconnect",
            "qin_addr_set_vbus" => "_set_vbus",
            "qin_addr_typec_control" => "typec_control",
            _ => continue,
        };
        let addr = *addrs
            .get(logical)
            .ok_or_else(|| format!("missing derived address for {}", logical))?;
        if addr == 0 || addr == sentinel || addr % 4 != 0 {
            return Err(format!("refusing invalid address 0x{:08x} for {}", addr, logical));
        }
        let symoff = elf.sym_value(".data", sym)? as usize;
        let off = data_sec.sh_offset as usize + symoff;
        wr_u32(&mut out, off, addr)?;
    }
    // Patch vermagic slot.
    let verm = target.vermagic.as_bytes();
    if verm.len() >= VERMAGIC_SLOT {
        return Err("target vermagic exceeds template slot".into());
    }
    let slot = info.modinfo_slot_offset;
    for b in &mut out[slot..slot + VERMAGIC_SLOT] {
        *b = 0;
    }
    out[slot..slot + verm.len()].copy_from_slice(verm);
    // Patch module_layout CRC in __versions.
    let vs = elf.section("__versions").ok_or("missing __versions")?.clone();
    let vb = elf.sec_bytes("__versions").ok_or("bad __versions")?;
    let mut crc_off = None;
    for (i, chunk) in vb.chunks_exact(64).enumerate() {
        let name_bytes = &chunk[4..64];
        let n = name_bytes.iter().position(|&c| c == 0).ok_or("bad version name")?;
        if &name_bytes[..n] == b"module_layout" {
            if crc_off.is_some() {
                return Err("template has duplicate module_layout entries".into());
            }
            crc_off = Some(vs.sh_offset as usize + i * 64);
        }
    }
    let crc_off = crc_off.ok_or("template missing module_layout version entry")?;
    wr_u32(&mut out, crc_off, target.module_layout_crc)?;

    // Verify patched image.
    let p = Elf::parse(&out)?;
    validate_patched(&p, addrs, target)?;
    Ok(out)
}

pub fn validate_patched(
    p: &Elf,
    addrs: &BTreeMap<&'static str, u32>,
    target: &TargetModule,
) -> Result<(), String> {
    if !p.undefined_symbols().is_empty() {
        return Err("patched module has undefined symbols".into());
    }
    let versions = p.versions()?;
    if versions.len() != 1
        || versions[0].0 != "module_layout"
        || versions[0].1 != target.module_layout_crc
    {
        return Err("patched __versions validation failed".into());
    }
    let data = p.sec_bytes(".data").ok_or("patched missing .data")?;
    for &(sym, sentinel) in SENTINELS.iter() {
        let logical = match sym {
            "qin_addr_host_connect" => "musb_typec_host_connect",
            "qin_addr_host_disconnect" => "musb_typec_host_disconnect",
            "qin_addr_set_vbus" => "_set_vbus",
            "qin_addr_typec_control" => "typec_control",
            _ => continue,
        };
        let off = p.sym_value(".data", sym)? as usize;
        let w = rd_u32(data, off)?;
        if w != addrs[logical] {
            return Err(format!("patched address mismatch for {}", logical));
        }
        // sentinel must be gone from .data
        for chunk in data.chunks_exact(4) {
            if u32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]) == sentinel {
                return Err(format!("sentinel for {} remains in patched .data", logical));
            }
        }
    }
    let vm = p.modinfo_get("vermagic")?.ok_or("patched module missing vermagic")?;
    if vm != target.vermagic {
        return Err("patched vermagic mismatch".into());
    }
    let tm = p
        .section(".gnu.linkonce.this_module")
        .ok_or("patched missing this_module")?;
    if tm.sh_size != target.this_module_size {
        return Err("patched this_module size mismatch".into());
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_garbage_elf() {
        assert!(Elf::parse(b"").is_err());
        assert!(Elf::parse(b"\x7fELF").is_err());
        let mut d = vec![0u8; 64];
        d[..4].copy_from_slice(b"\x7fELF");
        d[4] = 1;
        d[5] = 1;
        d[6] = 1;
        assert!(Elf::parse(&d).is_err());
    }
}
