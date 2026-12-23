// SPDX-License-Identifier: GPL-2.0-only
// Small, bounded DEFLATE/gzip decoder (in-house; miniz_oxide-based
// alternatives were measured substantially larger in the release binary).

pub const MAX_OUTPUT: usize = 128 * 1024 * 1024;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum InflateError {
    Truncated,
    BadHeader,
    BadBlockType,
    BadHuffman,
    BadSymbol,
    BadDistance,
    BadStoredLength,
    BadCrc,
    BadLength,
    OutputTooLarge,
}

type R<T> = Result<T, InflateError>;

struct BitReader<'a> {
    data: &'a [u8],
    pos: usize,
    bit: u32,
    nbits: u32,
}

impl<'a> BitReader<'a> {
    fn new(data: &'a [u8], pos: usize) -> Self {
        BitReader { data, pos, bit: 0, nbits: 0 }
    }
    fn need(&mut self, n: u32) -> R<()> {
        while self.nbits < n {
            if self.pos >= self.data.len() {
                return Err(InflateError::Truncated);
            }
            self.bit |= (self.data[self.pos] as u32) << self.nbits;
            self.pos += 1;
            self.nbits += 8;
        }
        Ok(())
    }
    fn bits(&mut self, n: u32) -> R<u32> {
        if n == 0 {
            return Ok(0);
        }
        self.need(n)?;
        let v = self.bit & ((1u32 << n) - 1);
        self.bit >>= n;
        self.nbits -= n;
        Ok(v)
    }
    fn align(&mut self) {
        self.bit = 0;
        self.nbits = 0;
    }
    fn bitpos(&self) -> usize {
        self.pos * 8 - self.nbits as usize
    }
}

struct Huffman {
    counts: [u16; 16],
    symbols: Vec<u16>,
}

impl Huffman {
    fn new(lengths: &[u8]) -> R<Self> {
        let mut counts = [0u16; 16];
        for &l in lengths {
            if l as usize >= 16 {
                return Err(InflateError::BadHuffman);
            }
            if l > 0 {
                counts[l as usize] = counts[l as usize]
                    .checked_add(1)
                    .ok_or(InflateError::BadHuffman)?;
            }
        }
        // Kraft inequality check.
        let mut left: i32 = 1;
        for bits in 1..16 {
            left <<= 1;
            left -= counts[bits] as i32;
            if left < 0 {
                return Err(InflateError::BadHuffman);
            }
        }
        let mut offs = [0u16; 16];
        let mut total: u16 = 0;
        for bits in 1..16 {
            offs[bits] = total;
            total = total
                .checked_add(counts[bits])
                .ok_or(InflateError::BadHuffman)?;
        }
        let mut symbols = vec![0u16; total as usize];
        for (sym, &l) in lengths.iter().enumerate() {
            if l > 0 {
                let idx = offs[l as usize] as usize;
                symbols[idx] = sym as u16;
                offs[l as usize] = offs[l as usize]
                    .checked_add(1)
                    .ok_or(InflateError::BadHuffman)?;
            }
        }
        Ok(Huffman { counts, symbols })
    }

    fn decode(&self, br: &mut BitReader) -> R<u16> {
        let mut code: i32 = 0;
        let mut first: i32 = 0;
        let mut index: i32 = 0;
        for len in 1..16 {
            code |= br.bits(1)? as i32;
            let count = self.counts[len] as i32;
            if code - count < first {
                let idx = (index + (code - first)) as usize;
                return self
                    .symbols
                    .get(idx)
                    .copied()
                    .ok_or(InflateError::BadSymbol);
            }
            index += count;
            first += count;
            first <<= 1;
            code <<= 1;
        }
        Err(InflateError::BadHuffman)
    }
}

fn fixed_tables() -> R<(Huffman, Huffman)> {
    let mut lit = [0u8; 288];
    for i in 0..144 {
        lit[i] = 8;
    }
    for i in 144..256 {
        lit[i] = 9;
    }
    for i in 256..280 {
        lit[i] = 7;
    }
    for i in 280..288 {
        lit[i] = 8;
    }
    let dist = [5u8; 32];
    Ok((Huffman::new(&lit)?, Huffman::new(&dist)?))
}

fn dynamic_tables(br: &mut BitReader) -> R<(Huffman, Huffman)> {
    let hlit = br.bits(5)? as usize + 257;
    let hdist = br.bits(5)? as usize + 1;
    let hclen = br.bits(4)? as usize + 4;
    if hlit > 286 || hdist > 30 {
        return Err(InflateError::BadHuffman);
    }
    const ORDER: [usize; 19] = [
        16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15,
    ];
    let mut clen = [0u8; 19];
    for i in 0..hclen {
        clen[ORDER[i]] = br.bits(3)? as u8;
    }
    let code = Huffman::new(&clen)?;
    let total = hlit + hdist;
    let mut lengths = Vec::with_capacity(total);
    while lengths.len() < total {
        let sym = code.decode(br)?;
        match sym {
            0..=15 => lengths.push(sym as u8),
            16 => {
                let prev = *lengths.last().ok_or(InflateError::BadHuffman)?;
                let rep = br.bits(2)? as usize + 3;
                for _ in 0..rep {
                    if lengths.len() >= total {
                        return Err(InflateError::BadHuffman);
                    }
                    lengths.push(prev);
                }
            }
            17 => {
                let rep = br.bits(3)? as usize + 3;
                for _ in 0..rep {
                    if lengths.len() >= total {
                        return Err(InflateError::BadHuffman);
                    }
                    lengths.push(0);
                }
            }
            18 => {
                let rep = br.bits(7)? as usize + 11;
                for _ in 0..rep {
                    if lengths.len() >= total {
                        return Err(InflateError::BadHuffman);
                    }
                    lengths.push(0);
                }
            }
            _ => return Err(InflateError::BadHuffman),
        }
    }
    let lit = Huffman::new(&lengths[..hlit])?;
    let dist = Huffman::new(&lengths[hlit..])?;
    Ok((lit, dist))
}

const LEN_BASE: [u16; 29] = [
    3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59,
    67, 83, 99, 115, 131, 163, 195, 227, 258,
];
const LEN_EXTRA: [u8; 29] = [
    0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4,
    5, 5, 5, 5, 0,
];
const DIST_BASE: [u16; 30] = [
    1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513,
    769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577,
];
const DIST_EXTRA: [u8; 30] = [
    0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10,
    11, 11, 12, 12, 13, 13,
];

fn inflate_block_into(
    br: &mut BitReader,
    lit: &Huffman,
    dist: &Huffman,
    out: &mut Vec<u8>,
) -> R<()> {
    loop {
        let sym = lit.decode(br)?;
        if sym < 256 {
            if out.len() >= MAX_OUTPUT {
                return Err(InflateError::OutputTooLarge);
            }
            out.push(sym as u8);
        } else if sym == 256 {
            return Ok(());
        } else if sym <= 285 {
            let li = (sym - 257) as usize;
            let len = LEN_BASE[li] as usize + br.bits(LEN_EXTRA[li] as u32)? as usize;
            let dsym = dist.decode(br)? as usize;
            if dsym >= 30 {
                return Err(InflateError::BadDistance);
            }
            let d = DIST_BASE[dsym] as usize + br.bits(DIST_EXTRA[dsym] as u32)? as usize;
            if d == 0 || d > out.len() {
                return Err(InflateError::BadDistance);
            }
            if out.len() + len > MAX_OUTPUT {
                return Err(InflateError::OutputTooLarge);
            }
            for _ in 0..len {
                let b = out[out.len() - d];
                out.push(b);
            }
        } else {
            return Err(InflateError::BadSymbol);
        }
    }
}

fn inflate_raw_into(data: &[u8], start: usize, out: &mut Vec<u8>) -> R<usize> {
    let mut br = BitReader::new(data, start);
    loop {
        let last = br.bits(1)?;
        let btype = br.bits(2)?;
        match btype {
            0 => {
                br.align();
                let p = br.bitpos() / 8;
                if p + 4 > data.len() {
                    return Err(InflateError::Truncated);
                }
                let len = u16::from_le_bytes([data[p], data[p + 1]]) as usize;
                let nlen = u16::from_le_bytes([data[p + 2], data[p + 3]]) as usize;
                if len != (!nlen & 0xffff) {
                    return Err(InflateError::BadStoredLength);
                }
                if p + 4 + len > data.len() {
                    return Err(InflateError::Truncated);
                }
                if out.len() + len > MAX_OUTPUT {
                    return Err(InflateError::OutputTooLarge);
                }
                out.extend_from_slice(&data[p + 4..p + 4 + len]);
                br = BitReader::new(data, p + 4 + len);
            }
            1 => {
                let (lit, dist) = fixed_tables()?;
                inflate_block_into(&mut br, &lit, &dist, out)?;
            }
            2 => {
                let (lit, dist) = dynamic_tables(&mut br)?;
                inflate_block_into(&mut br, &lit, &dist, out)?;
            }
            _ => return Err(InflateError::BadBlockType),
        }
        if last == 1 {
            br.align();
            return Ok(br.bitpos() / 8);
        }
    }
}

fn crc32_table() -> [u32; 256] {
    let mut table = [0u32; 256];
    let mut i = 0usize;
    while i < 256 {
        let mut c = i as u32;
        let mut k = 0;
        while k < 8 {
            c = if c & 1 != 0 { 0xedb8_8320 ^ (c >> 1) } else { c >> 1 };
            k += 1;
        }
        table[i] = c;
        i += 1;
    }
    table
}

fn crc32(data: &[u8]) -> u32 {
    static TABLE: std::sync::OnceLock<[u32; 256]> = std::sync::OnceLock::new();
    let t = TABLE.get_or_init(crc32_table);
    let mut crc: u32 = 0xffff_ffff;
    for &b in data {
        crc = t[((crc ^ b as u32) & 0xff) as usize] ^ (crc >> 8);
    }
    !crc
}

pub fn gunzip(data: &[u8]) -> R<Vec<u8>> {
    if data.len() < 18 || data[0] != 0x1f || data[1] != 0x8b || data[2] != 8 {
        return Err(InflateError::BadHeader);
    }
    let flg = data[3];
    if flg & 0xe0 != 0 {
        return Err(InflateError::BadHeader);
    }
    let mut pos = 10usize;
    if flg & 0x04 != 0 {
        if pos + 2 > data.len() {
            return Err(InflateError::Truncated);
        }
        let xlen = u16::from_le_bytes([data[pos], data[pos + 1]]) as usize;
        pos += 2;
        if pos + xlen > data.len() {
            return Err(InflateError::Truncated);
        }
        pos += xlen;
    }
    for mask in [0x08u8, 0x10u8] {
        if flg & mask != 0 {
            loop {
                if pos >= data.len() {
                    return Err(InflateError::Truncated);
                }
                let b = data[pos];
                pos += 1;
                if b == 0 {
                    break;
                }
            }
        }
    }
    if flg & 0x02 != 0 {
        if pos + 2 > data.len() {
            return Err(InflateError::Truncated);
        }
        pos += 2;
    }
    let mut out = Vec::new();
    let end = inflate_raw_into(data, pos, &mut out)?;
    if end + 8 > data.len() {
        return Err(InflateError::Truncated);
    }
    let want_crc = u32::from_le_bytes([data[end], data[end + 1], data[end + 2], data[end + 3]]);
    let want_len = u32::from_le_bytes([data[end + 4], data[end + 5], data[end + 6], data[end + 7]]);
    if want_len != (out.len() as u32 & 0xffff_ffff) {
        return Err(InflateError::BadLength);
    }
    if crc32(&out) != want_crc {
        return Err(InflateError::BadCrc);
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    // gzip of b"hello hello hello hello\n" (mtime 0).
    const HELLO_GZ: &[u8] = &[
        0x1f, 0x8b, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02, 0xff, 0xcb, 0x48, 0xcd, 0xc9,
        0xc9, 0x57, 0xc8, 0x40, 0x27, 0xb9, 0x00, 0x00, 0x88, 0x59, 0x0b, 0x18, 0x00, 0x00,
        0x00,
    ];

    #[test]
    fn decodes_valid_gzip() {
        assert_eq!(gunzip(HELLO_GZ).unwrap(), b"hello hello hello hello\n");
    }

    #[test]
    fn rejects_bad_crc_and_length() {
        let mut bad_crc = HELLO_GZ.to_vec();
        let n = bad_crc.len();
        bad_crc[n - 8] ^= 0xff;
        assert_eq!(gunzip(&bad_crc), Err(InflateError::BadCrc));

        let mut bad_len = HELLO_GZ.to_vec();
        let n = bad_len.len();
        bad_len[n - 4] ^= 0xff;
        assert_eq!(gunzip(&bad_len), Err(InflateError::BadLength));

        let mut truncated = HELLO_GZ.to_vec();
        truncated.pop();
        assert_eq!(gunzip(&truncated), Err(InflateError::Truncated));
    }

    #[test]
    fn crc32_known_vector() {
        assert_eq!(crc32(b"123456789"), 0xcbf4_3926);
    }

    #[test]
    fn rejects_bad_gzip() {
        assert!(gunzip(&[]).is_err());
        assert!(gunzip(b"\x1f\x8b\x08\x00\x00\x00\x00\x00\x00\x03").is_err());
        let mut g = vec![0x1f, 0x8b, 0x08, 0, 0, 0, 0, 0, 0, 3, 0x03, 0];
        g.extend_from_slice(&[0xff; 8]);
        assert!(gunzip(&g).is_err());
    }
}
