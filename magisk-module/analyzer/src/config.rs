// SPDX-License-Identifier: GPL-2.0-only
use crate::inflate;
use std::collections::BTreeMap;

#[derive(Debug, Clone)]
pub struct KernelConfig {
    values: BTreeMap<String, String>,
}

impl KernelConfig {
    pub fn parse(data: &[u8]) -> Result<Self, String> {
        let text = if data.starts_with(&[0x1f, 0x8b, 0x08]) {
            let out = inflate::gunzip(data)
                .map_err(|e| format!("failed to decompress kernel config: {:?}", e))?;
            String::from_utf8(out).map_err(|_| "kernel config is not UTF-8/ASCII".to_string())?
        } else {
            String::from_utf8(data.to_vec())
                .map_err(|_| "kernel config is not UTF-8/ASCII".to_string())?
        };
        let mut values = BTreeMap::new();
        for line in text.lines() {
            let line = line.trim();
            if let Some(rest) = line.strip_prefix("# ") {
                if let Some(name) = rest.strip_suffix(" is not set") {
                    values.insert(name.trim().to_string(), "n".to_string());
                }
            } else if let Some((k, v)) = line.split_once('=') {
                let k = k.trim();
                if k.starts_with("CONFIG_") {
                    values.insert(k.to_string(), v.trim().to_string());
                }
            }
        }
        if values.is_empty() {
            return Err("kernel config contains no CONFIG_ entries".into());
        }
        Ok(KernelConfig { values })
    }

    pub fn get(&self, key: &str) -> Option<&str> {
        self.values.get(key).map(|s| s.as_str())
    }

    pub fn is_y(&self, key: &str) -> bool {
        self.get(key) == Some("y")
    }

    /// Fail closed on configurations our analyzer/patched template cannot safely handle.
    pub fn validate_supported(&self) -> Result<(), String> {
        if self.is_y("CONFIG_RANDOMIZE_BASE") || self.is_y("CONFIG_ARM_KASLR") {
            return Err("KASLR enabled (CONFIG_RANDOMIZE_BASE/ARM_KASLR); slide derivation unsupported".into());
        }
        if self.is_y("CONFIG_THUMB2_KERNEL") {
            return Err("Thumb-2 kernel enabled (CONFIG_THUMB2_KERNEL); analyzer supports ARM mode only".into());
        }
        if self.is_y("CONFIG_MODULE_SIG") || self.is_y("CONFIG_MODULE_SIG_FORCE") {
            return Err("module signature enforcement enabled (CONFIG_MODULE_SIG); refusing to build/load signed module".into());
        }
        if !self.is_y("CONFIG_MODULES") {
            return Err("CONFIG_MODULES is not enabled".into());
        }
        if !self.is_y("CONFIG_MODVERSIONS") {
            return Err("CONFIG_MODVERSIONS is not enabled; module_layout CRC unavailable".into());
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn accepts_stock_subset() {
        let cfg = KernelConfig::parse(
            b"CONFIG_MODULES=y\nCONFIG_MODVERSIONS=y\n# CONFIG_THUMB2_KERNEL is not set\n# CONFIG_MODULE_SIG is not set\n",
        )
        .unwrap();
        cfg.validate_supported().unwrap();
    }

    #[test]
    fn rejects_kaslr_and_thumb() {
        let c = KernelConfig::parse(b"CONFIG_MODULES=y\nCONFIG_MODVERSIONS=y\nCONFIG_RANDOMIZE_BASE=y\n").unwrap();
        assert!(c.validate_supported().unwrap_err().contains("KASLR"));
        let c = KernelConfig::parse(b"CONFIG_MODULES=y\nCONFIG_MODVERSIONS=y\nCONFIG_THUMB2_KERNEL=y\n").unwrap();
        assert!(c.validate_supported().unwrap_err().contains("Thumb"));
        let c = KernelConfig::parse(b"CONFIG_MODULES=y\nCONFIG_MODVERSIONS=y\nCONFIG_MODULE_SIG=y\n").unwrap();
        assert!(c.validate_supported().unwrap_err().contains("signature"));
    }
}
