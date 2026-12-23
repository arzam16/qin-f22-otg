// SPDX-License-Identifier: GPL-2.0-only
use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::path::Path;

pub fn atomic_write(path: &Path, data: &[u8], mode: u32) -> Result<(), String> {
    let parent = path.parent().ok_or("path has no parent")?;
    fs::create_dir_all(parent).map_err(|e| format!("create_dir_all {}: {}", parent.display(), e))?;
    let pid = std::process::id();
    let tmp = parent.join(format!(
        ".{}.tmp.{}",
        path.file_name().and_then(|s| s.to_str()).unwrap_or("status"),
        pid
    ));
    {
        let mut f = OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .open(&tmp)
            .map_err(|e| format!("open {}: {}", tmp.display(), e))?;
        f.write_all(data).map_err(|e| format!("write {}: {}", tmp.display(), e))?;
        f.sync_all().ok();
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(&tmp, fs::Permissions::from_mode(mode));
    }
    fs::rename(&tmp, path).map_err(|e| {
        let _ = fs::remove_file(&tmp);
        format!("rename {}: {}", path.display(), e)
    })
}

pub fn format_status(lines: &[(String, String)]) -> String {
    let mut s = String::new();
    for (k, v) in lines {
        let clean_v = v.replace(['\n', '\r'], " ");
        s.push_str(k);
        s.push_str(": ");
        s.push_str(&clean_v);
        s.push('\n');
    }
    s
}

pub fn write_status(path: &Path, lines: &[(String, String)]) -> Result<(), String> {
    atomic_write(path, format_status(lines).as_bytes(), 0o644)
}

pub fn parse_status_text(text: &str) -> Vec<(String, String)> {
    let mut out = Vec::new();
    for raw in text.lines() {
        if let Some((k, v)) = raw.split_once(':') {
            out.push((k.trim().to_string(), v.trim().to_string()));
        }
    }
    out
}

pub fn read_status(path: &Path) -> Vec<(String, String)> {
    match fs::read_to_string(path) {
        Ok(t) => parse_status_text(&t),
        Err(_) => Vec::new(),
    }
}

pub fn get<'a>(lines: &'a [(String, String)], key: &str) -> Option<&'a str> {
    lines
        .iter()
        .find(|(k, _)| k.eq_ignore_ascii_case(key))
        .map(|(_, v)| v.as_str())
}

pub fn set(lines: &mut Vec<(String, String)>, key: &str, val: String) {
    if let Some(item) = lines.iter_mut().find(|(k, _)| k == key) {
        item.1 = val;
    } else {
        lines.push((key.to_string(), val));
    }
}

pub fn remove(lines: &mut Vec<(String, String)>, key: &str) {
    lines.retain(|(k, _)| k != key);
}

pub fn unix_time() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn status_roundtrip() {
        let dir = std::env::temp_dir().join(format!("qin_status_test_{}", std::process::id()));
        let p = dir.join("analysis.status");
        let lines = vec![
            ("analysis".to_string(), "ok".to_string()),
            ("missing".to_string(), "none".to_string()),
        ];
        write_status(&p, &lines).unwrap();
        let got = read_status(&p);
        assert_eq!(get(&got, "analysis"), Some("ok"));
        assert_eq!(get(&got, "missing"), Some("none"));
        let _ = fs::remove_dir_all(&dir);
    }
}
