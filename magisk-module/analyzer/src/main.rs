// SPDX-License-Identifier: GPL-2.0-only
mod arm;
mod bootimg;
mod config;
mod elf;
mod inflate;
mod kallsyms;
mod sha256;
mod status;

use std::collections::BTreeMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};

const VERSION: &str = "1.0.0";
const DEFAULT_TEMPLATE: &str = "/data/adb/modules/qin_otg/qin_otg_trigger.ko.template";
const DEFAULT_DATA_DIR: &str = "/data/adb/qin_otg";
const DEFAULT_VENDOR_DIR: &str = "/vendor/lib/modules";
const DEFAULT_CONFIG: &str = "/proc/config.gz";

struct Args {
    boot: Option<PathBuf>,
    image: Option<PathBuf>,
    vendor_dir: PathBuf,
    template: PathBuf,
    out_ko: PathBuf,
    data_dir: PathBuf,
    status: PathBuf,
    config: PathBuf,
    kallsyms: Option<PathBuf>,
    base: u32,
    load: bool,
    load_only: bool,
    force: bool,
}

impl Default for Args {
    fn default() -> Self {
        let data = PathBuf::from(DEFAULT_DATA_DIR);
        Args {
            boot: None,
            image: None,
            vendor_dir: PathBuf::from(DEFAULT_VENDOR_DIR),
            template: PathBuf::from(DEFAULT_TEMPLATE),
            out_ko: data.join("qin_otg_trigger.ko"),
            data_dir: data.clone(),
            status: data.join("analysis.status"),
            config: PathBuf::from(DEFAULT_CONFIG),
            kallsyms: None,
            base: bootimg::DEFAULT_BASE,
            load: false,
            load_only: false,
            force: false,
        }
    }
}

fn die(msg: &str) -> ! {
    eprintln!("qin_otg_analyzer: error: {}", msg);
    std::process::exit(2);
}

fn parse_args() -> Args {
    let mut a = Args::default();
    let argv: Vec<String> = std::env::args().skip(1).collect();
    let mut i = 0;
    while i < argv.len() {
        let key = argv[i].as_str();
        let mut next = |name: &str| -> String {
            i += 1;
            if i >= argv.len() {
                die(&format!("missing value for {}", name));
            }
            argv[i].clone()
        };
        match key {
            "--boot" => a.boot = Some(PathBuf::from(next("--boot"))),
            "--image" => a.image = Some(PathBuf::from(next("--image"))),
            "--vendor-dir" => a.vendor_dir = PathBuf::from(next("--vendor-dir")),
            "--template" => a.template = PathBuf::from(next("--template")),
            "--out-ko" => a.out_ko = PathBuf::from(next("--out-ko")),
            "--data-dir" => {
                let d = PathBuf::from(next("--data-dir"));
                a.data_dir = d.clone();
                a.out_ko = d.join("qin_otg_trigger.ko");
                a.status = d.join("analysis.status");
            }
            "--status" => a.status = PathBuf::from(next("--status")),
            "--config" => a.config = PathBuf::from(next("--config")),
            "--kallsyms" => a.kallsyms = Some(PathBuf::from(next("--kallsyms"))),
            "--base" => {
                let s = next("--base");
                let s = s.trim_start_matches("0x");
                a.base = u32::from_str_radix(s, 16).unwrap_or_else(|_| die("invalid --base"));
            }
            "--load" => a.load = true,
            "--load-only" => a.load_only = true,
            "--force" => a.force = true,
            "--version" => {
                println!("qin_otg_analyzer {}", VERSION);
                std::process::exit(0);
            }
            "--help" | "-h" => {
                println!("qin_otg_analyzer [--boot FILE|--image FILE] [--vendor-dir DIR] [--template FILE] [--out-ko FILE] [--status FILE] [--data-dir DIR] [--config FILE] [--kallsyms FILE] [--load] [--load-only] [--force]");
                std::process::exit(0);
            }
            _ => die(&format!("unknown argument: {}", key)),
        }
        i += 1;
    }
    a
}

struct LockGuard {
    path: PathBuf,
}

impl Drop for LockGuard {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.path);
    }
}

fn pid_cmdline(pid: &str) -> String {
    fs::read(format!("/proc/{}/cmdline", pid))
        .map(|b| String::from_utf8_lossy(&b).replace('\0', " "))
        .unwrap_or_default()
}

fn acquire_lock(data_dir: &Path) -> Result<LockGuard, String> {
    fs::create_dir_all(data_dir).map_err(|e| format!("create data dir: {}", e))?;
    let path = data_dir.join("analysis.lock");
    for attempt in 0..2 {
        match OpenOptions::new().write(true).create_new(true).open(&path) {
            Ok(mut f) => {
                let _ = writeln!(f, "{}", std::process::id());
                let _ = f.sync_all();
                return Ok(LockGuard { path });
            }
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => {
                let old = fs::read_to_string(&path).unwrap_or_default();
                let pid = old.trim().to_string();
                let live = !pid.is_empty()
                    && pid.chars().all(|c| c.is_ascii_digit())
                    && Path::new(&format!("/proc/{}", pid)).exists()
                    && pid_cmdline(&pid).contains("qin_otg_analyzer");
                if live {
                    return Err(format!("analysis already running (pid {})", pid));
                }
                let _ = fs::remove_file(&path);
                if attempt == 1 {
                    return Err("could not acquire analysis lock".into());
                }
            }
            Err(e) => return Err(format!("open lock {}: {}", path.display(), e)),
        }
    }
    Err("could not acquire analysis lock".into())
}

fn read_file_limited(path: &Path, max: usize) -> Result<Vec<u8>, String> {
    let meta = fs::metadata(path).map_err(|e| format!("stat {}: {}", path.display(), e))?;
    if meta.len() as usize > max {
        return Err(format!("file {} too large ({} bytes)", path.display(), meta.len()));
    }
    fs::read(path).map_err(|e| format!("read {}: {}", path.display(), e))
}

fn base_lines(state: &str, msg: &str) -> Vec<(String, String)> {
    vec![
        ("analysis".into(), state.into()),
        ("analysis message".into(), msg.into()),
        ("missing".into(), "none".into()),
        ("analyzer version".into(), VERSION.into()),
        ("analysis timestamp".into(), status::unix_time().to_string()),
    ]
}

fn write_failure(
    args: &Args,
    state: &str,
    msg: &str,
    missing: &[String],
    details: Option<&[(String, String)]>,
) -> Result<(), String> {
    let mut lines = base_lines(state, msg);
    status::set(
        &mut lines,
        "missing",
        if missing.is_empty() { "none".into() } else { missing.join(", ") },
    );
    if let Some(d) = details {
        for (k, v) in d {
            if !matches!(k.as_str(), "analysis" | "analysis message" | "missing" | "analysis timestamp") {
                lines.push((k.clone(), v.clone()));
            }
        }
    }
    let _ = fs::remove_file(&args.out_ko);
    status::write_status(&args.status, &lines)
}

fn find_default_boot() -> Result<PathBuf, String> {
    for p in [
        "/dev/block/by-name/boot_a",
        "/dev/block/by-name/boot",
        "/dev/block/bootdevice/by-name/boot_a",
        "/dev/block/bootdevice/by-name/boot",
    ] {
        if Path::new(p).exists() {
            return Ok(PathBuf::from(p));
        }
    }
    Err("no boot partition found (tried by-name boot_a/boot); pass --boot".into())
}

fn collect_vendor_target(dir: &Path) -> Result<elf::TargetModule, String> {
    let rd = fs::read_dir(dir).map_err(|e| format!("read vendor modules dir {}: {}", dir.display(), e))?;
    let mut names: Vec<PathBuf> = Vec::new();
    for ent in rd.flatten() {
        let p = ent.path();
        if p.extension().and_then(|s| s.to_str()) == Some("ko") {
            names.push(p);
        }
    }
    names.sort();
    if names.is_empty() {
        return Err(format!("no vendor .ko modules found in {}", dir.display()));
    }
    let mut chosen: Option<(elf::TargetModule, String)> = None;
    let mut parsed = 0usize;
    let mut last_err = String::new();
    for p in names {
        if parsed >= 64 {
            break;
        }
        let data = match read_file_limited(&p, 64 * 1024 * 1024) {
            Ok(d) => d,
            Err(e) => {
                last_err = e;
                continue;
            }
        };
        let name = p.file_name().and_then(|s| s.to_str()).unwrap_or("?").to_string();
        match elf::parse_target_module(&data, &name) {
            Ok(t) => {
                parsed += 1;
                if let Some((ref prev, ref prev_name)) = chosen {
                    if prev.vermagic != t.vermagic
                        || prev.module_layout_crc != t.module_layout_crc
                        || prev.this_module_size != t.this_module_size
                    {
                        return Err(format!(
                            "ambiguous/inconsistent vendor module metadata between {} and {}",
                            prev_name, name
                        ));
                    }
                } else {
                    chosen = Some((t, name));
                }
            }
            Err(e) => last_err = e,
        }
    }
    match chosen {
        Some((t, _)) => Ok(t),
        None => Err(format!(
            "no valid vendor module metadata (vermagic/__versions/this_module) in {}: {}",
            dir.display(),
            last_err
        )),
    }
}

#[cfg(target_arch = "arm")]
const NR_FINIT_MODULE: i64 = 379;
#[cfg(target_arch = "aarch64")]
const NR_FINIT_MODULE: i64 = 273;
#[cfg(target_arch = "x86_64")]
const NR_FINIT_MODULE: i64 = 313;
#[cfg(not(any(target_arch = "arm", target_arch = "aarch64", target_arch = "x86_64")))]
const NR_FINIT_MODULE: i64 = -1;

// Raw finit_module syscall (fd, uargs="", flags=0). Raw kernel syscalls return
// -errno directly on Linux, avoiding libc syscall/errno ABI differences.
#[cfg(target_arch = "arm")]
unsafe fn raw_finit_module(fd: i32, uargs: *const u8) -> isize {
    let ret: isize;
    core::arch::asm!(
        "svc 0",
        in("r7") NR_FINIT_MODULE as usize,
        in("r0") fd as usize,
        in("r1") uargs as usize,
        in("r2") 0usize,
        lateout("r0") ret,
        options(nostack)
    );
    ret
}

#[cfg(target_arch = "aarch64")]
unsafe fn raw_finit_module(fd: i32, uargs: *const u8) -> isize {
    let ret: isize;
    core::arch::asm!(
        "svc 0",
        in("x8") NR_FINIT_MODULE,
        in("x0") fd,
        in("x1") uargs,
        in("x2") 0i32,
        lateout("x0") ret,
        options(nostack)
    );
    ret
}

#[cfg(target_arch = "x86_64")]
unsafe fn raw_finit_module(fd: i32, uargs: *const u8) -> isize {
    let ret: isize;
    core::arch::asm!(
        "syscall",
        in("rax") NR_FINIT_MODULE,
        in("rdi") fd,
        in("rsi") uargs,
        in("rdx") 0i32,
        lateout("rax") ret,
        out("rcx") _,
        out("r11") _,
        options(nostack)
    );
    ret
}

#[cfg(not(any(target_arch = "arm", target_arch = "aarch64", target_arch = "x86_64")))]
unsafe fn raw_finit_module(_fd: i32, _uargs: *const u8) -> isize {
    -38 // ENOSYS
}

fn load_module_file(path: &Path) -> Result<&'static str, String> {
    let f = File::open(path).map_err(|e| format!("open patched module {}: {}", path.display(), e))?;
    use std::os::unix::io::AsRawFd;
    let fd = f.as_raw_fd();
    let rc = unsafe { raw_finit_module(fd, b"\0".as_ptr()) };
    if rc < 0 {
        let e = (-rc) as i32;
        if e == 17 {
            // EEXIST: already loaded
            return Ok("already-loaded");
        }
        return Err(format!(
            "finit_module failed: errno {} ({})",
            e,
            std::io::Error::from_raw_os_error(e)
        ));
    }
    Ok("loaded")
}

fn load_status_value(res: &Result<&'static str, String>) -> String {
    match res {
        Ok(v) => (*v).to_string(),
        Err(e) => format!("failed ({})", e),
    }
}

fn update_load_status(
    args: &Args,
    lines: &mut Vec<(String, String)>,
    res: &Result<&'static str, String>,
) -> Result<bool, String> {
    let ls = load_status_value(res);
    status::set(lines, "load status", ls);
    if let Err(e) = res {
        status::set(lines, "analysis", "failed".into());
        status::set(lines, "analysis message", format!("module load failed: {}", e));
    }
    status::write_status(&args.status, lines)?;
    Ok(res.is_ok())
}

fn cmd_load_only(args: &Args) -> i32 {
    let _lock = match acquire_lock(&args.data_dir) {
        Ok(l) => l,
        Err(e) => {
            eprintln!("qin_otg_analyzer: {}", e);
            return 3;
        }
    };
    let mut lines = status::read_status(&args.status);
    if status::get(&lines, "analysis") != Some("ok") {
        eprintln!("qin_otg_analyzer: load-only refused: analysis is not ok");
        return 1;
    }
    let expect = match status::get(&lines, "patched sha256") {
        Some(s) => s.to_string(),
        None => {
            eprintln!("qin_otg_analyzer: load-only refused: missing patched sha256 in status");
            return 1;
        }
    };
    let data = match fs::read(&args.out_ko) {
        Ok(d) => d,
        Err(e) => {
            eprintln!("qin_otg_analyzer: load-only refused: cannot read patched module: {}", e);
            return 1;
        }
    };
    if sha256::sha256_hex(&data) != expect {
        eprintln!("qin_otg_analyzer: load-only refused: patched module hash mismatch");
        let res: Result<&'static str, String> = Err("patched module hash mismatch".into());
        let _ = update_load_status(args, &mut lines, &res);
        return 1;
    }
    let res = load_module_file(&args.out_ko);
    if let Err(e) = &res {
        eprintln!("qin_otg_analyzer: {}", e);
    }
    match update_load_status(args, &mut lines, &res) {
        Ok(true) => {
            println!("qin_otg_analyzer: load status: {}", load_status_value(&res));
            0
        }
        Ok(false) => 1,
        Err(e) => {
            eprintln!("qin_otg_analyzer: {}", e);
            1
        }
    }
}

fn same_target(a: &elf::TargetModule, b: &elf::TargetModule) -> bool {
    a.vermagic == b.vermagic
        && a.module_layout_crc == b.module_layout_crc
        && a.this_module_size == b.this_module_size
}

fn run_analysis(args: &Args) -> i32 {
    let _lock = match acquire_lock(&args.data_dir) {
        Ok(l) => l,
        Err(e) => {
            eprintln!("qin_otg_analyzer: {}", e);
            return 3;
        }
    };
    let old_status = status::read_status(&args.status);
    let _ = status::write_status(&args.status, &base_lines("running", "analyzing kernel image and vendor modules"));
    let mut details: Vec<(String, String)> = Vec::new();

    // 1. Kernel config safety checks.
    let cfg_data = match read_file_limited(&args.config, 8 * 1024 * 1024) {
        Ok(d) => d,
        Err(e) => {
            let msg = format!("kernel config unavailable: {}", e);
            let _ = write_failure(args, "failed", &msg, &[], None);
            return 2;
        }
    };
    let cfg = match config::KernelConfig::parse(&cfg_data) {
        Ok(c) => c,
        Err(e) => {
            let _ = write_failure(args, "failed", &format!("kernel config parse failed: {}", e), &[], None);
            return 2;
        }
    };
    if let Err(e) = cfg.validate_supported() {
        let _ = write_failure(args, "failed", &e, &[], None);
        let _ = fs::remove_file(&args.out_ko);
        return 2;
    }

    // 2. Boot image / kernel image.
    let raw = if let Some(img_path) = &args.image {
        match read_file_limited(img_path, 256 * 1024 * 1024) {
            Ok(d) => match bootimg::extract_raw_image(&d) {
                Ok(v) => v,
                Err(e) => {
                    let _ = write_failure(args, "failed", &format!("kernel image: {}", e), &[], None);
                    return 2;
                }
            },
            Err(e) => {
                let _ = write_failure(args, "failed", &format!("kernel image unreadable: {}", e), &[], None);
                return 2;
            }
        }
    } else {
        let boot_path = match &args.boot {
            Some(p) => p.clone(),
            None => match find_default_boot() {
                Ok(p) => p,
                Err(e) => {
                    let _ = write_failure(args, "failed", &e, &[], None);
                    return 2;
                }
            },
        };
        let d = match read_file_limited(&boot_path, 256 * 1024 * 1024) {
            Ok(d) => d,
            Err(e) => {
                let _ = write_failure(args, "failed", &format!("boot image unreadable: {}", e), &[], None);
                return 2;
            }
        };
        match bootimg::extract_boot_kernel(&d) {
            Ok(v) => v,
            Err(e) => {
                let _ = write_failure(args, "failed", &format!("boot image: {}", e), &[], None);
                return 2;
            }
        }
    };
    let image = match bootimg::build_kernel_image(raw, args.base) {
        Ok(i) => i,
        Err(e) => {
            let _ = write_failure(args, "failed", &e, &[], None);
            return 2;
        }
    };
    details.push(("kernel release".into(), image.release.clone()));
    details.push(("kernel version".into(), image.version.clone()));
    details.push(("image sha256".into(), image.sha256.clone()));
    details.push(("kernel base".into(), format!("0x{:08x}", image.base)));

    // 3. Template + target vendor module metadata.
    let template_data = match read_file_limited(&args.template, 16 * 1024 * 1024) {
        Ok(d) => d,
        Err(e) => {
            let _ = write_failure(args, "failed", &format!("template unreadable: {}", e), &[], Some(&details));
            return 2;
        }
    };
    let template_elf = match elf::Elf::parse(&template_data) {
        Ok(e) => e,
        Err(e) => {
            let _ = write_failure(args, "failed", &format!("template ELF parse failed: {}", e), &[], Some(&details));
            return 2;
        }
    };
    let template_info = match elf::validate_and_locate_template(&template_elf) {
        Ok(i) => i,
        Err(e) => {
            let _ = write_failure(args, "failed", &format!("template validation failed: {}", e), &[], Some(&details));
            return 2;
        }
    };
    let target = match collect_vendor_target(&args.vendor_dir) {
        Ok(t) => t,
        Err(e) => {
            let missing = vec![
                "vermagic".to_string(),
                "module_layout crc".to_string(),
                "this_module size".to_string(),
            ];
            let _ = write_failure(args, "incomplete", &e, &missing, Some(&details));
            let _ = fs::remove_file(&args.out_ko);
            return 1;
        }
    };
    details.push(("vermagic".into(), target.vermagic.clone()));
    details.push(("module_layout crc".into(), format!("0x{:08x}", target.module_layout_crc)));
    details.push(("this_module size".into(), format!("0x{:x}", target.this_module_size)));
    if target.vermagic.split_whitespace().next() != Some(image.release.as_str()) {
        let msg = format!(
            "vermagic release '{}' does not match kernel release '{}'",
            target.vermagic, image.release
        );
        let _ = write_failure(args, "incomplete", &msg, &["vermagic".to_string()], Some(&details));
        let _ = fs::remove_file(&args.out_ko);
        return 1;
    }
    if target.this_module_size != template_info.this_module_size {
        let msg = format!(
            "this_module size mismatch: template 0x{:x}, target 0x{:x}",
            template_info.this_module_size, target.this_module_size
        );
        let _ = write_failure(args, "incomplete", &msg, &["this_module size".to_string()], Some(&details));
        let _ = fs::remove_file(&args.out_ko);
        return 1;
    }

    // 4. Cache check / derivation.
    let mut cached_lines: Option<Vec<(String, String)>> = None;
    if !args.force {
        let old = &old_status;
        let cache_ok = status::get(old, "analysis") == Some("ok")
            && status::get(old, "analyzer version") == Some(VERSION)
            && status::get(old, "image sha256") == Some(image.sha256.as_str())
            && status::get(old, "template sha256") == Some(template_info.template_sha256.as_str())
            && status::get(old, "vermagic") == Some(target.vermagic.as_str())
            && status::get(old, "module_layout crc") == Some(format!("0x{:08x}", target.module_layout_crc).as_str())
            && status::get(old, "this_module size") == Some(format!("0x{:x}", target.this_module_size).as_str());
        if cache_ok {
            if let Some(psha) = status::get(old, "patched sha256") {
                if let Ok(pd) = fs::read(&args.out_ko) {
                    if sha256::sha256_hex(&pd) == psha {
                        cached_lines = Some(old.clone());
                    }
                }
            }
        }
    }

    let mut final_lines: Vec<(String, String)>;
    if let Some(old) = cached_lines {
        // Reuse the previously derived/validated patch for this exact image+template+target.
        final_lines = old;
        status::set(&mut final_lines, "analysis timestamp", status::unix_time().to_string());
        status::set(&mut final_lines, "missing", "none".into());
    } else {
        let img = arm::Image::new(&image.bytes, image.base);
        let outcome = arm::derive_addresses(&img);
        let derived = match outcome.derived {
            Some(d) => d,
            None => {
                let missing = if outcome.missing.is_empty() {
                    vec!["addresses".to_string()]
                } else {
                    outcome.missing
                };
                let msg = if outcome.reason.is_empty() {
                    "required kernel addresses not uniquely derived".to_string()
                } else {
                    outcome.reason
                };
                let _ = write_failure(args, "incomplete", &msg, &missing, Some(&details));
                let _ = fs::remove_file(&args.out_ko);
                return 1;
            }
        };

        // Optional corroborating kallsyms (never required).
        if let Some(kp) = &args.kallsyms {
            if let Ok(text) = fs::read_to_string(kp) {
                let syms = kallsyms::parse(&text);
                if !syms.is_empty() {
                    let checks: [(&str, u32); 4] = [
                        ("musb_typec_host_connect", derived.host_connect),
                        ("musb_typec_host_disconnect", derived.host_disconnect),
                        ("_set_vbus", derived.set_vbus),
                        ("musb_host_work", derived.host_work),
                    ];
                    for (name, got) in checks {
                        if let Some(&kv) = syms.get(name) {
                            if kv != got {
                                let msg = format!(
                                    "kallsyms corroboration mismatch for {}: kallsyms 0x{:08x}, image 0x{:08x}",
                                    name, kv, got
                                );
                                let _ = write_failure(args, "failed", &msg, &[], Some(&details));
                                let _ = fs::remove_file(&args.out_ko);
                                return 2;
                            }
                        }
                    }
                }
            }
        }

        let amap: BTreeMap<&'static str, u32> = arm::derive_map(&derived);
        let patched = match elf::patch_template(&template_data, &amap, &target) {
            Ok(p) => p,
            Err(e) => {
                let _ = write_failure(
                    args,
                    "incomplete",
                    &format!("template patch/validation failed: {}", e),
                    &["template validation".to_string()],
                    Some(&details),
                );
                let _ = fs::remove_file(&args.out_ko);
                return 1;
            }
        };
        let patched_sha = sha256::sha256_hex(&patched);
        if let Ok(d) = fs::read(&args.out_ko) {
            if sha256::sha256_hex(&d) != patched_sha {
                // Will be atomically replaced below.
            }
        }
        if let Err(e) = status::atomic_write(&args.out_ko, &patched, 0o644) {
            let _ = write_failure(
                args,
                "failed",
                &format!("cannot write patched module: {}", e),
                &[],
                Some(&details),
            );
            return 2;
        }
        let verify = match fs::read(&args.out_ko) {
            Ok(d) if sha256::sha256_hex(&d) == patched_sha => true,
            _ => false,
        };
        if !verify {
            let _ = write_failure(args, "failed", "patched module write verification failed", &[], Some(&details));
            let _ = fs::remove_file(&args.out_ko);
            return 2;
        }
        final_lines = base_lines("ok", "analysis complete");
        status::set(&mut final_lines, "missing", "none".into());
        for (k, v) in &details {
            final_lines.push((k.clone(), v.clone()));
        }
        final_lines.push(("template sha256".into(), template_info.template_sha256.clone()));
        final_lines.push(("patched sha256".into(), patched_sha));
        final_lines.push(("address musb_typec_host_connect".into(), format!("0x{:08x}", derived.host_connect)));
        final_lines.push(("address musb_typec_host_disconnect".into(), format!("0x{:08x}", derived.host_disconnect)));
        final_lines.push(("address _set_vbus".into(), format!("0x{:08x}", derived.set_vbus)));
        final_lines.push(("address typec_control".into(), format!("0x{:08x}", derived.typec_control)));
        final_lines.push(("address musb_host_work".into(), format!("0x{:08x}", derived.host_work)));
        final_lines.push(("address mt_usb_set_vbus".into(), format!("0x{:08x}", derived.mt_usb_set_vbus)));
        final_lines.push(("load status".into(), "not requested".into()));
        if let Err(e) = status::write_status(&args.status, &final_lines) {
            eprintln!("qin_otg_analyzer: cannot write status: {}", e);
            return 2;
        }
    }

    // 5. Optional load of the verified patched module.
    if args.load {
        let res = load_module_file(&args.out_ko);
        if let Err(e) = &res {
            eprintln!("qin_otg_analyzer: {}", e);
        }
        let ok = match update_load_status(args, &mut final_lines, &res) {
            Ok(b) => b,
            Err(e) => {
                eprintln!("qin_otg_analyzer: status update failed: {}", e);
                false
            }
        };
        if !ok {
            return 1;
        }
        println!("qin_otg_analyzer: {}", load_status_value(&res));
    }
    println!(
        "qin_otg_analyzer: analysis ok kernel={} vermagic={} crc=0x{:08x}",
        image.release, target.vermagic, target.module_layout_crc
    );
    0
}

fn main() {
    let args = parse_args();
    if args.load_only {
        std::process::exit(cmd_load_only(&args));
    }
    std::process::exit(run_analysis(&args));
}
