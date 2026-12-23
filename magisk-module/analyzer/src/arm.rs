// SPDX-License-Identifier: GPL-2.0-only
// Kallsyms-independent ARM32 kernel image analysis for the Qin/MTK usb20 host
// OTG trigger addresses. Uses string references, cross-references, function
// prologues and call-graph/crib patterns, with multi-clue cross-validation.

use std::collections::BTreeMap;

#[derive(Debug, Clone)]
pub struct Derived {
    pub host_work: u32,
    pub typec_control: u32,
    pub typec_req_host: u32,
    pub host_connect: u32,
    pub host_disconnect: u32,
    pub set_vbus: u32,
    pub mt_usb_set_vbus: u32,
}

pub struct Image<'a> {
    pub data: &'a [u8],
    pub base: u32,
    consts: Vec<ConstRef>,
}

#[derive(Debug, Clone, Copy)]
struct ConstRef {
    addr: u32, // movt instruction address
    reg: u8,
    val: u32,
}

fn rd_u32(d: &[u8], off: usize) -> Option<u32> {
    let s = d.get(off..off + 4)?;
    Some(u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
}

fn cond(w: u32) -> u32 {
    (w >> 28) & 0xf
}

fn reg_name_to_num(r: u8) -> u8 {
    r
}

fn movw_parts(w: u32) -> Option<(u8, u32)> {
    if (w & 0x0ff0_0000) == 0x0300_0000 {
        let rd = ((w >> 12) & 0xf) as u8;
        let imm4 = (w >> 16) & 0xf;
        let imm12 = w & 0xfff;
        Some((rd, (imm4 << 12) | imm12))
    } else {
        None
    }
}

fn movt_parts(w: u32) -> Option<(u8, u32)> {
    if (w & 0x0ff0_0000) == 0x0340_0000 {
        let rd = ((w >> 12) & 0xf) as u8;
        let imm4 = (w >> 16) & 0xf;
        let imm12 = w & 0xfff;
        Some((rd, (imm4 << 12) | imm12))
    } else {
        None
    }
}

fn is_prologue(w: u32) -> bool {
    cond(w) != 0xf && (w & 0xffff_0000) == 0xe92d_0000 && (w & 0x4000) != 0
}

fn is_branch(w: u32) -> bool {
    ((w >> 25) & 7) == 5
}
fn is_bl(w: u32) -> bool {
    ((w >> 25) & 7) == 5 && ((w >> 24) & 1) == 1
}
fn branch_target(w: u32, addr: u32) -> u32 {
    let mut imm = (w & 0x00ff_ffff) as i32;
    if imm & 0x800000 != 0 {
        imm -= 0x1000000;
    }
    addr.wrapping_add(8).wrapping_add((imm as u32).wrapping_mul(4))
}

fn rd_of(w: u32) -> u8 {
    ((w >> 12) & 0xf) as u8
}

fn writes_reg(w: u32, reg: u8) -> bool {
    if is_branch(w) {
        return false;
    }
    let op = (w >> 25) & 7;
    if (w >> 26) & 3 == 0 {
        // Data processing immediate/register, multiply/swap also live here.
        let opcode = (w >> 21) & 0xf;
        if (8..=11).contains(&opcode) {
            return false;
        }
        // Multiply/swap: bits 27:22 = 000000 and bits 7:4 in {9,0xb} etc.
        if ((w >> 22) & 0x3f) == 0 && matches!((w >> 4) & 0xf, 9 | 0xb | 0xd | 0xf) {
            return ((w >> 12) & 0xf) as u8 == reg || ((w >> 16) & 0xf) as u8 == reg;
        }
        return rd_of(w) == reg;
    }
    if op == 4 {
        // LDM/STM (bits27:25=100)
        let l = (w >> 20) & 1;
        if l == 1 {
            if reg == 15 {
                return ((w >> 15) & 1) != 0;
            }
            return ((w >> reg) & 1) != 0;
        }
        return false;
    }
    if (w >> 26) & 3 == 1 {
        // Single data transfer/load/store, including register offset.
        let l = (w >> 20) & 1;
        return l == 1 && rd_of(w) == reg;
    }
    let _ = reg_name_to_num(reg);
    false
}

impl<'a> Image<'a> {
    pub fn new(data: &'a [u8], base: u32) -> Self {
        let mut consts = Vec::new();
        let words = data.len() / 4;
        for i in 0..words {
            let w = rd_u32(data, i * 4).unwrap_or(0);
            if cond(w) == 0xf {
                continue;
            }
            if let Some((rd, lo)) = movw_parts(w) {
                let maxj = (i + 13).min(words);
                for j in (i + 1)..maxj {
                    let w2 = rd_u32(data, j * 4).unwrap_or(0);
                    if let Some((rd2, hi)) = movt_parts(w2) {
                        if rd2 == rd {
                            let val = (hi << 16) | lo;
                            consts.push(ConstRef {
                                addr: base.wrapping_add((j * 4) as u32),
                                reg: rd,
                                val,
                            });
                            break;
                        }
                    }
                    if let Some((rd2, _)) = movw_parts(w2) {
                        if rd2 == rd {
                            break;
                        }
                    }
                }
            }
        }
        Image { data, base, consts }
    }

    fn word_at(&self, addr: u32) -> Option<u32> {
        if addr < self.base {
            return None;
        }
        let off = (addr - self.base) as usize;
        if off % 4 != 0 {
            return None;
        }
        rd_u32(self.data, off)
    }

    fn find_sub(&self, needle: &[u8]) -> Option<(u32, u32)> {
        let pos = self.data.windows(needle.len()).position(|w| w == needle)?;
        let mut s = pos;
        while s > 0 && self.data[s - 1] != 0 && pos - s < 128 {
            s -= 1;
        }
        let mut e = pos;
        while e < self.data.len() && self.data[e] != 0 {
            e += 1;
        }
        Some((
            self.base.wrapping_add(s as u32),
            self.base.wrapping_add(e as u32),
        ))
    }

    fn refs_to(&self, needle: &[u8]) -> Option<Vec<(u32, u32, u8)>> {
        let (lo, hi) = self.find_sub(needle)?;
        let mut out = Vec::new();
        for c in &self.consts {
            if c.val >= lo && c.val <= hi {
                out.push((c.addr, c.val, c.reg));
            }
        }
        // Literal-pool LDR references: ldr rt, [pc, #+/-imm] whose word lies in range.
        let words = self.data.len() / 4;
        for i in 0..words {
            let addr = self.base.wrapping_add((i * 4) as u32);
            let w = match rd_u32(self.data, i * 4) {
                Some(w) => w,
                None => break,
            };
            if cond(w) == 0xf || is_branch(w) {
                continue;
            }
            // Single data transfer immediate, L=1, Rn=15, P=1.
            if (w >> 26) & 3 == 1 && ((w >> 25) & 1) == 0 && ((w >> 20) & 1) == 1 && ((w >> 24) & 1) == 1 && ((w >> 16) & 0xf) == 15 {
                let imm = w & 0xfff;
                let lit = if ((w >> 23) & 1) != 0 {
                    addr.wrapping_add(8).wrapping_add(imm)
                } else {
                    addr.wrapping_add(8).wrapping_sub(imm)
                };
                if let Some(v) = self.word_at(lit) {
                    if v >= lo && v <= hi {
                        out.push((addr, v, rd_of(w)));
                    }
                }
            }
        }
        out.sort_by_key(|r| r.0);
        out.dedup_by_key(|r| r.0);
        Some(out)
    }

    fn func_start(&self, addr: u32) -> Option<u32> {
        if addr < self.base {
            return None;
        }
        let off = (addr - self.base) as usize;
        let mut o = (off & !3) as isize;
        for _ in 0..(0x4000 / 4) {
            if o < 0 {
                break;
            }
            if let Some(w) = rd_u32(self.data, o as usize) {
                if is_prologue(w) {
                    return Some(self.base.wrapping_add(o as u32));
                }
            }
            o -= 4;
        }
        None
    }

    fn func_end(&self, start: u32) -> u32 {
        let max_end = self.base.wrapping_add(self.data.len() as u32);
        let mut a = start.wrapping_add(4);
        while a < max_end && a < start.wrapping_add(0x8000) {
            if let Some(w) = self.word_at(a) {
                if is_prologue(w) {
                    return a;
                }
            }
            a = a.wrapping_add(4);
        }
        start.wrapping_add(0x8000).min(max_end)
    }

    fn func_insns(&self, start: u32) -> Vec<(u32, u32)> {
        let end = self.func_end(start);
        let mut out = Vec::new();
        let mut a = start;
        while a < end {
            if let Some(w) = self.word_at(a) {
                out.push((a, w));
            } else {
                break;
            }
            a = a.wrapping_add(4);
        }
        out
    }

    fn bl_targets(&self, start: u32) -> Vec<u32> {
        let mut v: Vec<u32> = self
            .func_insns(start)
            .into_iter()
            .filter(|(a, w)| is_bl(*w) && branch_target(*w, *a) < self.base.wrapping_add(self.data.len() as u32))
            .map(|(a, w)| branch_target(w, a))
            .collect();
        v.sort_unstable();
        v.dedup();
        v
    }

    fn unique_func_from_refs(&self, needle: &[u8]) -> Result<u32, String> {
        let refs = self
            .refs_to(needle)
            .ok_or_else(|| format!("string '{}' not found", String::from_utf8_lossy(needle)))?;
        let mut funcs = Vec::new();
        for (a, _, _) in refs {
            if let Some(f) = self.func_start(a) {
                if !self.func_insns(f).iter().any(|(x, w)| *x == a && is_prologue(*w)) {
                    funcs.push(f);
                }
            }
        }
        funcs.sort_unstable();
        funcs.dedup();
        match funcs.len() {
            1 => Ok(funcs[0]),
            0 => Err(format!(
                "string '{}' has no xref inside a recognized function prologue",
                String::from_utf8_lossy(needle)
            )),
            _ => Err(format!(
                "string '{}' xrefs multiple candidate functions: {}",
                String::from_utf8_lossy(needle),
                funcs.iter().map(|f| format!("0x{:08x}", f)).collect::<Vec<_>>().join(",")
            )),
        }
    }

    fn find_select(&self, func_start: u32) -> Result<(u32, Vec<u32>), String> {
        let ins = self.func_insns(func_start);
        if ins.len() < 4 {
            return Err("candidate host_work function has no instructions".into());
        }
        // Materializations inside this function.
        let mut pairs: Vec<(usize, usize, u8, u32)> = Vec::new();
        for i in 0..ins.len() {
            let (a, w) = ins[i];
            let _ = a;
            if let Some((rd, lo)) = movw_parts(w) {
                for j in (i + 1)..(i + 12).min(ins.len()) {
                    let w2 = ins[j].1;
                    if let Some((rd2, hi)) = movt_parts(w2) {
                        if rd2 == rd {
                            pairs.push((i, j, rd, (hi << 16) | lo));
                            break;
                        }
                    }
                    if let Some((rd2, _)) = movw_parts(w2) {
                        if rd2 == rd {
                            break;
                        }
                    }
                }
            }
        }
        let mut cand: Vec<(u32, usize, usize, usize)> = Vec::new(); // val, use_idx, cmp_idx, mov_idx
        for (i, j, reg, val) in pairs {
            if val < self.base || val.wrapping_sub(self.base) >= 0x4000_0000 {
                continue;
            }
            let uses = self.follow_ldr(&ins, j + 1, reg);
            for (use_idx, ldreg) in uses {
                for q in (use_idx + 1)..(use_idx + 25).min(ins.len()) {
                    let (_, wq) = ins[q];
                    if (wq >> 26) & 3 == 0
                        && ((wq >> 25) & 1) == 1
                        && ((wq >> 21) & 0xf) == 0xa
                        && rd_of(wq) == ldreg
                        && (wq & 0xff) == 0
                    {
                        for r in (q + 1)..(q + 6).min(ins.len()) {
                            let (_, wr) = ins[r];
                            if (wr >> 26) & 3 == 0
                                && ((wr >> 21) & 0xf) == 0xd
                                && cond(wr) != 0xe
                            {
                                cand.push((val, use_idx, q, r));
                            }
                        }
                        break;
                    }
                }
            }
        }
        let mut vals: Vec<u32> = cand.iter().map(|c| c.0).collect();
        vals.sort_unstable();
        vals.dedup();
        if vals.len() != 1 {
            return Err(if vals.is_empty() {
                "no inlined musb_is_host() select pattern found in host_work".into()
            } else {
                format!(
                    "ambiguous typec_control select candidates: {}",
                    vals.iter().map(|v| format!("0x{:08x}", v)).collect::<Vec<_>>().join(",")
                )
            });
        }
        let val = vals[0];
        let select = cand.into_iter().find(|c| c.0 == val).unwrap();
        // Collect materialized data addresses loaded in window before the cmp.
        let qi = select.2;
        let mut low_pending: [Option<u32>; 16] = [None; 16];
        let mut vals_reg: [Option<u32>; 16] = [None; 16];
        let mut addrs = Vec::new();
        let lo = qi.saturating_sub(24);
        for &(_, w) in &ins[lo..=qi] {
            if let Some((rd, v)) = movw_parts(w) {
                low_pending[rd as usize] = Some(v);
                vals_reg[rd as usize] = None;
            } else if let Some((rd, hi)) = movt_parts(w) {
                if let Some(lo_v) = low_pending[rd as usize] {
                    let v = (hi << 16) | lo_v;
                    vals_reg[rd as usize] = Some(v);
                    low_pending[rd as usize] = None;
                } else if vals_reg[rd as usize] == Some(val) {
                    // keep
                }
            } else if (w >> 26) & 3 == 1 && ((w >> 25) & 1) == 0 && ((w >> 20) & 1) == 1 && (w & 0xfff) == 0 {
                let rn = (w >> 16) & 0xf;
                if let Some(v) = vals_reg[rn as usize] {
                    addrs.push(v);
                }
            } else {
                for rr in 0..16 {
                    if writes_reg(w, rr as u8) {
                        vals_reg[rr] = None;
                        low_pending[rr] = None;
                    }
                }
            }
        }
        addrs.sort_unstable();
        addrs.dedup();
        let window_addrs: Vec<u32> = addrs.into_iter().filter(|&a| a != val).collect();
        Ok((val, window_addrs))
    }

    fn follow_ldr(&self, ins: &[(u32, u32)], start_idx: usize, reg: u8) -> Vec<(usize, u8)> {
        let mut out = Vec::new();
        let mut seen = vec![false; ins.len()];
        let mut stack = vec![start_idx];
        let mut steps = 0usize;
        while let Some(idx) = stack.pop() {
            steps += 1;
            if steps > 4096 || idx >= ins.len() || seen[idx] {
                continue;
            }
            seen[idx] = true;
            let (addr, w) = ins[idx];
            // ldr rd, [reg, #0] (word, immediate, pre-indexed, L=1)
            if (w >> 26) & 3 == 1
                && ((w >> 25) & 1) == 0
                && ((w >> 24) & 1) == 1
                && ((w >> 20) & 1) == 1
                && ((w >> 22) & 1) == 0
                && ((w >> 16) & 0xf) as u8 == reg
                && (w & 0xfff) == 0
            {
                out.push((idx, rd_of(w)));
            }
            if is_branch(w) {
                if is_bl(w) {
                    // falls through, writes lr
                    if reg != 14 {
                        stack.push(idx + 1);
                    }
                } else if cond(w) != 0xe {
                    stack.push(idx + 1);
                    let t = branch_target(w, addr);
                    self.push_target(ins, t, &mut stack);
                } else {
                    let t = branch_target(w, addr);
                    self.push_target(ins, t, &mut stack);
                }
                continue;
            }
            if writes_reg(w, reg) {
                continue;
            }
            stack.push(idx + 1);
        }
        out.sort_unstable();
        out.dedup();
        out
    }

    fn push_target(&self, ins: &[(u32, u32)], target: u32, stack: &mut Vec<usize>) {
        if let (Some((first_addr, _)), Some((_, last_w))) = (ins.first(), ins.last()) {
            let _ = last_w;
            if target >= *first_addr {
                let d = target - *first_addr;
                if d % 4 == 0 {
                    let idx = (d / 4) as usize;
                    if idx < ins.len() {
                        stack.push(idx);
                    }
                }
            }
        }
    }

    fn byte_writes(&self, addr: u32) -> (Vec<u32>, Vec<u32>) {
        let mut w1 = Vec::new();
        let mut w0 = Vec::new();
        for c in &self.consts {
            if c.val != addr {
                continue;
            }
            let mut regs: [Option<u32>; 16] = [None; 16];
            let mut low: [Option<u32>; 16] = [None; 16];
            regs[c.reg as usize] = Some(addr);
            let mut a = c.addr.wrapping_add(4);
            for _ in 0..16 {
                let w = match self.word_at(a) {
                    Some(w) => w,
                    None => break,
                };
                if let Some((rd, v)) = movw_parts(w) {
                    if rd == c.reg {
                        // Re-materializing the tracked register: stop this window.
                        break;
                    }
                    low[rd as usize] = Some(v);
                    regs[rd as usize] = None;
                } else if let Some((rd, hi)) = movt_parts(w) {
                    if rd == c.reg {
                        // Keep tracked register value (could be same address).
                        a = a.wrapping_add(4);
                        continue;
                    }
                    if let Some(lo_v) = low[rd as usize] {
                        regs[rd as usize] = Some((hi << 16) | lo_v);
                        low[rd as usize] = None;
                    }
                } else if (w >> 26) & 3 == 1
                    && ((w >> 25) & 1) == 0
                    && ((w >> 24) & 1) == 1
                    && ((w >> 20) & 1) == 0
                    && ((w >> 22) & 1) == 1
                    && (w & 0xfff) == 0
                {
                    let rn = (w >> 16) & 0xf;
                    let rt = ((w >> 12) & 0xf) as u8;
                    if regs[rn as usize] == Some(addr) {
                        if let Some(v) = regs[rt as usize] {
                            if v == 1 || v == 0 {
                                if let Some(f) = self.func_start(a) {
                                    if v == 1 {
                                        w1.push(f);
                                    } else {
                                        w0.push(f);
                                    }
                                }
                            }
                        }
                        break;
                    }
                } else if (w >> 26) & 3 == 0
                    && ((w >> 25) & 1) == 1
                    && ((w >> 21) & 0xf) == 0xd
                {
                    let rt = ((w >> 12) & 0xf) as u8;
                    if rt != c.reg {
                        let imm12 = w & 0xfff;
                        let rot = ((imm12 >> 8) & 0xf) * 2;
                        let mut v = imm12 & 0xff;
                        if rot != 0 {
                            v = v.rotate_right(rot);
                        }
                        regs[rt as usize] = Some(v);
                        low[rt as usize] = None;
                    }
                } else {
                    for rr in 0..16 {
                        if writes_reg(w, rr as u8) {
                            regs[rr] = None;
                            low[rr] = None;
                        }
                    }
                }
                a = a.wrapping_add(4);
            }
        }
        w1.sort_unstable();
        w1.dedup();
        w0.sort_unstable();
        w0.dedup();
        (w1, w0)
    }

    fn find_bl_target(&self, func_start: u32, expected: u32) -> bool {
        self.bl_targets(func_start).contains(&expected)
    }
}

pub struct DeriveOutcome {
    pub derived: Option<Derived>,
    pub missing: Vec<String>,
    pub reason: String,
}

fn bmap_derive(d: &Derived) -> BTreeMap<&'static str, u32> {
    let mut m = BTreeMap::new();
    m.insert("musb_typec_host_connect", d.host_connect);
    m.insert("musb_typec_host_disconnect", d.host_disconnect);
    m.insert("_set_vbus", d.set_vbus);
    m.insert("typec_control", d.typec_control);
    m
}

pub fn derive_addresses(image: &Image) -> DeriveOutcome {
    let mut missing = Vec::new();
    let mut reasons = Vec::new();

    // 1. musb_host_work via unique format-string xrefs, cross-checked across 3 strings.
    let host_work = match image.unique_func_from_refs(b"musb is as %s") {
        Ok(f) => {
            let mut ok = true;
            for needle in [&b"work start, is_host=%d"[..], &b"work end, is_host=%d"[..]] {
                match image.unique_func_from_refs(needle) {
                    Ok(f2) if f2 == f => {}
                    Ok(f2) => {
                        ok = false;
                        reasons.push(format!(
                            "host_work string xref mismatch: '{}' -> 0x{:08x} vs 0x{:08x}",
                            String::from_utf8_lossy(needle),
                            f2,
                            f
                        ));
                    }
                    Err(e) => {
                        ok = false;
                        reasons.push(format!("cross-check string: {}", e));
                    }
                }
            }
            if ok {
                Some(f)
            } else {
                missing.push("typec_control".into());
                None
            }
        }
        Err(e) => {
            reasons.push(format!("musb_host_work: {}", e));
            missing.push("typec_control".into());
            None
        }
    };

    // 2. typec_control via inlined musb_is_host select pattern inside host_work.
    let mut typec_control = None;
    let mut select_addrs: Vec<u32> = Vec::new();
    if let Some(hw) = host_work {
        match image.find_select(hw) {
            Ok((val, addrs)) => {
                typec_control = Some(val);
                select_addrs = addrs;
            }
            Err(e) => {
                reasons.push(format!("typec_control: {}", e));
                missing.push("typec_control".into());
            }
        }
    }

    // 3. connect/disconnect: functions writing constant 1/0 to typec_req_host.
    let mut host_connect = None;
    let mut host_disconnect = None;
    let mut typec_req_host = None;
    if typec_control.is_some() {
        let mut valid = Vec::new();
        for a in &select_addrs {
            if *a == 0 {
                continue;
            }
            let (w1, w0) = image.byte_writes(*a);
            if w1.len() == 1 && w0.len() == 1 {
                let f1 = w1[0];
                let f0 = w0[0];
                if f1 == f0 {
                    continue;
                }
                let sz1 = image.func_end(f1).wrapping_sub(f1);
                let sz0 = image.func_end(f0).wrapping_sub(f0);
                if !(0x20..=0x800).contains(&sz1) || !(0x20..=0x800).contains(&sz0) {
                    continue;
                }
                let b1 = image.bl_targets(f1);
                let b0 = image.bl_targets(f0);
                if b1.len() >= 2 && b1 == b0 {
                    valid.push((*a, f1, f0));
                }
            }
        }
        valid.sort_unstable();
        valid.dedup();
        if valid.len() == 1 {
            let (a, f1, f0) = valid[0];
            typec_req_host = Some(a);
            host_connect = Some(f1);
            host_disconnect = Some(f0);
        } else {
            if valid.is_empty() {
                reasons.push(
                    "connect/disconnect: no adjacent queue_delayed_work-shaped writers of typec_req_host=1/0 found".into(),
                );
            } else {
                reasons.push(format!(
                    "connect/disconnect: ambiguous candidate writers for typec_req_host: {}",
                    valid.iter().map(|v| format!("0x{:08x}", v.0)).collect::<Vec<_>>().join(",")
                ));
            }
            missing.push("musb_typec_host_connect".into());
            missing.push("musb_typec_host_disconnect".into());
        }
    } else {
        missing.push("musb_typec_host_connect".into());
        missing.push("musb_typec_host_disconnect".into());
    }

    // 4. _set_vbus via string xref + cross-check with mt_usb_set_vbus call target.
    let mut set_vbus = None;
    let mut mt_usb_set_vbus = None;
    match image.unique_func_from_refs(b"op<%d>, status<%d>") {
        Ok(sv) => match image.unique_func_from_refs(b"is_on<%d>, control<%d>") {
            Ok(mt) => {
                if mt == sv {
                    reasons.push("_set_vbus and mt_usb_set_vbus resolved to same function".into());
                    missing.push("_set_vbus".into());
                } else if !image.find_bl_target(mt, sv) {
                    reasons.push(format!(
                        "cross-check failed: mt_usb_set_vbus 0x{:08x} does not call _set_vbus 0x{:08x}",
                        mt, sv
                    ));
                    missing.push("_set_vbus".into());
                } else {
                    set_vbus = Some(sv);
                    mt_usb_set_vbus = Some(mt);
                }
            }
            Err(e) => {
                reasons.push(format!("mt_usb_set_vbus: {}", e));
                missing.push("_set_vbus".into());
            }
        },
        Err(e) => {
            reasons.push(format!("_set_vbus: {}", e));
            missing.push("_set_vbus".into());
        }
    }

    missing.sort();
    missing.dedup();
    let _ = typec_req_host;
    let _ = bmap_derive;
    if missing.is_empty() {
        if let (Some(hw), Some(tc), Some(hc), Some(hd), Some(sv), Some(mt)) = (
            host_work,
            typec_control,
            host_connect,
            host_disconnect,
            set_vbus,
            mt_usb_set_vbus,
        ) {
            let d = Derived {
                host_work: hw,
                typec_control: tc,
                typec_req_host: typec_req_host.unwrap_or(0),
                host_connect: hc,
                host_disconnect: hd,
                set_vbus: sv,
                mt_usb_set_vbus: mt,
            };
            let _ = &d;
            return DeriveOutcome {
                derived: Some(d),
                missing,
                reason: "ok".into(),
            };
        }
    }
    DeriveOutcome {
        derived: None,
        missing,
        reason: reasons.join("; "),
    }
}

pub fn derive_map(d: &Derived) -> BTreeMap<&'static str, u32> {
    bmap_derive(d)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decoder_basics() {
        assert_eq!(movw_parts(0xe307_0349), Some((0, 0x7349)));
        assert_eq!(movt_parts(0xe34c_016d), Some((0, 0xc16d)));
        assert!(is_prologue(0xe92d_4ff0));
        assert!(!is_prologue(0xe8bd_8ff0));
        assert_eq!(branch_target(0x1a000014, 0xc081a700), 0xc081a758);
    }

    #[test]
    fn fails_closed_on_empty_image() {
        let data = vec![0u8; 4096];
        let img = Image::new(&data, 0xc0008000);
        let out = derive_addresses(&img);
        assert!(out.derived.is_none());
        assert!(!out.missing.is_empty());
    }
}
