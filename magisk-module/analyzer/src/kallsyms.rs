// SPDX-License-Identifier: GPL-2.0-only
// Optional /proc/kallsyms parser. Never required: missing/empty/zeroed
// dumps simply yield no symbols and are ignored by the analyzer.

use std::collections::BTreeMap;

pub fn parse(text: &str) -> BTreeMap<String, u32> {
    let mut out = BTreeMap::new();
    for line in text.lines() {
        let mut it = line.split_whitespace();
        let addr_s = match it.next() {
            Some(s) => s,
            None => continue,
        };
        let tok = match it.next() {
            Some(s) => s,
            None => continue,
        };
        let tb = tok.as_bytes();
        if tb.is_empty() || !tb[0].is_ascii_alphabetic() {
            continue;
        }
        let name: String = if tb.len() > 1 {
            tok[1..].to_string()
        } else {
            match it.next() {
                Some(s) => s.to_string(),
                None => continue,
            }
        };
        let addr = match u32::from_str_radix(addr_s, 16) {
            Ok(a) => a,
            Err(_) => continue,
        };
        if addr == 0 {
            continue;
        }
        out.entry(name.to_string()).or_insert(addr);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_and_ignores_zeroes() {
        let t = "00000000 T musb_typec_host_connect\nc0818fdc T musb_typec_host_connect\nc08190b0 Tmusb_typec_host_disconnect\n";
        let m = parse(t);
        assert_eq!(m.get("musb_typec_host_connect"), Some(&0xc0818fdc));
        assert_eq!(m.get("musb_typec_host_disconnect"), Some(&0xc08190b0));
        let z = parse("00000000 T musb_typec_host_connect\n");
        assert!(z.is_empty());
        // Missing, empty and fully zeroed kallsyms dumps yield no symbols.
        assert!(parse("").is_empty());
        assert!(parse("\n  \n").is_empty());
        let all_zero = "00000000 T musb_typec_host_connect\n00000000 T musb_typec_host_disconnect\n00000000 t _set_vbus\n00000000 t typec_control\n";
        assert!(parse(all_zero).is_empty());
    }
}
