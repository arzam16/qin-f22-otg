// SPDX-License-Identifier: GPL-2.0-only
use crate::inflate;
use crate::sha256::sha256_hex;

pub const DEFAULT_BASE: u32 = 0xc000_8000;

#[derive(Debug)]
pub struct KernelImage {
    pub bytes: Vec<u8>,
    pub base: u32,
    pub release: String,
    pub version: String,
    pub sha256: String,
}

fn le32(data: &[u8], off: usize) -> Option<u32> {
    let s = data.get(off..off + 4)?;
    Some(u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
}

pub fn extract_boot_kernel(data: &[u8]) -> Result<Vec<u8>, String> {
    if data.len() < 4096 {
        return Err("boot image too small (< 4096 bytes)".into());
    }
    if &data[..8] != b"ANDROID!" {
        return Err("not an Android boot image (missing ANDROID! magic)".into());
    }
    let kernel_size = le32(data, 8).ok_or("truncated boot header")? as usize;
    if kernel_size == 0 {
        return Err("boot image kernel_size is zero".into());
    }
    // header_version is at offset 40 in v0-v4 headers.
    let header_version = le32(data, 40).unwrap_or(0);
    let page_size = match header_version {
        0..=2 => {
            let p = le32(data, 36).ok_or("truncated boot header")? as usize;
            if p < 2048 || p > 65536 || (p & (p - 1)) != 0 {
                return Err(format!("unsupported boot image page size: {}", p));
            }
            p
        }
        3 | 4 => 4096usize,
        v => return Err(format!("unsupported Android boot image header version {}", v)),
    };
    let start = page_size;
    let end = start
        .checked_add(kernel_size)
        .ok_or("boot kernel size overflow")?;
    if end > data.len() {
        return Err(format!(
            "boot image kernel ({} bytes at offset {}) exceeds file size {}",
            kernel_size,
            start,
            data.len()
        ));
    }
    let zimage = &data[start..end];
    let gz = b"\x1f\x8b\x08";
    let mut found = None;
    for i in 0..zimage.len().saturating_sub(3) {
        if &zimage[i..i + 3] == gz {
            found = Some(i);
            break;
        }
    }
    let idx = found.ok_or("no embedded gzip payload found in boot zImage (unsupported compression)")?;
    let image = inflate::gunzip(&zimage[idx..])
        .map_err(|e| format!("failed to decompress zImage gzip payload: {:?}", e))?;
    if image.len() < 1024 * 1024 {
        return Err(format!(
            "decompressed kernel image unexpectedly small ({} bytes)",
            image.len()
        ));
    }
    Ok(image)
}

pub fn extract_raw_image(data: &[u8]) -> Result<Vec<u8>, String> {
    if data.starts_with(b"ANDROID!") {
        return Err("input is an Android boot image; use --boot instead of --image".into());
    }
    if data.len() < 1024 * 1024 {
        return Err(format!("raw kernel image too small ({} bytes)", data.len()));
    }
    if data.starts_with(&[0x1f, 0x8b, 0x08]) {
        return inflate::gunzip(data).map_err(|e| format!("gzip decompress failed: {:?}", e));
    }
    Ok(data.to_vec())
}

pub fn find_version_string(image: &[u8]) -> Option<String> {
    let needle = b"Linux version ";
    let pos = image.windows(needle.len()).position(|w| w == needle)?;
    let end = image[pos..]
        .iter()
        .position(|&b| b == 0 || b == b'\n')
        .map(|n| pos + n)
        .unwrap_or(image.len());
    let s = String::from_utf8_lossy(&image[pos..end.min(pos + 512)]).to_string();
    if s.len() < 16 || !s.contains("version") {
        return None;
    }
    Some(s.trim().to_string())
}

pub fn release_from_version(version: &str) -> Option<String> {
    let rest = version.strip_prefix("Linux version ")?;
    let rel = rest.split_whitespace().next()?;
    if rel.is_empty() || rel.len() > 64 {
        return None;
    }
    Some(rel.to_string())
}

pub fn build_kernel_image(bytes: Vec<u8>, base: u32) -> Result<KernelImage, String> {
    let version = find_version_string(&bytes)
        .ok_or("could not locate 'Linux version' banner in kernel image")?;
    let release = release_from_version(&version)
        .ok_or("could not parse kernel release from version banner")?;
    let sha256 = sha256_hex(&bytes);
    Ok(KernelImage { bytes, base, release, version, sha256 })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_bad_boot() {
        assert!(extract_boot_kernel(b"ANDROID!").is_err());
        let mut d = vec![0u8; 4096];
        d[..8].copy_from_slice(b"ANDROID!");
        assert!(extract_boot_kernel(&d).is_err());
    }

    #[test]
    fn version_parse() {
        let mut img = vec![0u8; 512];
        img.extend_from_slice(b"Linux version 4.14.186 (a@b) #1 SMP\0");
        let v = find_version_string(&img).unwrap();
        assert!(v.starts_with("Linux version 4.14.186"));
        assert_eq!(release_from_version(&v).unwrap(), "4.14.186");
    }
}
