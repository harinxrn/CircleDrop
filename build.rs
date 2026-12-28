use std::path::PathBuf;
use std::process::Command;

fn main() {
    println!("cargo:rerun-if-changed=assets/circledrop.ico");
    println!("cargo:rerun-if-changed=assets/circledrop.rc");

    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() != Ok("windows") {
        return;
    }

    // Locate Windows SDK rc.exe without adding any external crate dependency.
    let mut rc_exe: Option<PathBuf> = None;
    if let Ok(entries) = std::fs::read_dir(r"C:\Program Files (x86)\Windows Kits\10\bin") {
        let mut versions: Vec<PathBuf> = entries
            .flatten()
            .map(|e| e.path().join("x64").join("rc.exe"))
            .filter(|p| p.is_file())
            .collect();
        versions.sort();
        rc_exe = versions.pop();
    }
    let Some(rc) = rc_exe else {
        println!("cargo:warning=rc.exe not found; skipping exe icon embedding");
        return;
    };

    let out_dir = PathBuf::from(std::env::var("OUT_DIR").unwrap());
    let res_path = out_dir.join("circledrop.res");
    let status = Command::new(rc)
        .args(["/nologo", "/fo"])
        .arg(&res_path)
        .arg("assets/circledrop.rc")
        .status();
    if let Ok(s) = status
        && s.success()
    {
        println!("cargo:rustc-link-arg-bins={}", res_path.display());
    }
}
