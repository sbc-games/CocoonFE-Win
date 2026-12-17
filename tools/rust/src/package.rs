//! Package the translated app for the Windows runtime.
//!
//! - app.jar   : all translated dex jars merged. Classes the dex shipped inside android.*
//!               (framework API stubs R8 kept) are dropped, so the real framework from
//!               android-all is used instead. android.support.* stays.
//! - config/com/android/tools/test_config.properties : where the runtime finds the original
//!               manifest, compiled resources (resources.ap_) and assets.
use crate::util::{resolve, write_text};
use crate::zipio::{ZipIn, ZipOut};
use std::collections::HashSet;
use std::io;
use std::path::Path;

pub fn run(dir: &Path) -> io::Result<u8> {
    let out = resolve(dir);
    let mut jars: Vec<(String, std::path::PathBuf)> = std::fs::read_dir(out.join("jars"))?
        .filter_map(|e| e.ok())
        .map(|e| e.path())
        .filter(|p| {
            let n = p.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
            n.starts_with("classes") && n.ends_with(".jar")
        })
        .map(|p| (p.file_stem().unwrap().to_string_lossy().into_owned(), p))
        .collect();
    // classes, classes2, ..., classes10: shorter names first.
    jars.sort_by(|a, b| (a.0.len(), &a.0).cmp(&(b.0.len(), &b.0)));

    let mut seen: HashSet<String> = HashSet::new();
    let mut dropped = 0usize;
    let mut z = ZipOut::create(&out.join("app.jar"))?;
    for (_, j) in &jars {
        let src = ZipIn::open(j)?;
        for e in &src.entries {
            let n = &e.name;
            if n.ends_with('/') {
                continue;
            }
            if n.starts_with("android/") && !n.starts_with("android/support/") {
                dropped += 1;
                continue;
            }
            if !seen.insert(n.clone()) {
                continue;
            }
            src.read(e)?; // checks the entry is intact before copying it as is
            z.copy(&src, e)?;
        }
    }
    z.finish()?;
    println!("app.jar classes: {} dropped framework stubs: {}", seen.len(), dropped);

    let apk = out.join("apk");
    let cfg = out.join("config").join("com").join("android").join("tools");
    std::fs::create_dir_all(&cfg)?;
    let j = |p: std::path::PathBuf| p.to_string_lossy().replace('\\', "/");
    let lines = [
        format!("android_merged_manifest={}", j(out.join("manifest").join("resources").join("AndroidManifest.xml"))),
        format!("android_merged_assets={}", j(apk.join("assets"))),
        format!("android_resource_apk={}", j(apk.join("resources.ap_"))),
        "android_custom_package=rip.moth.cocoonshell".to_string(),
        String::new(),
    ];
    write_text(&cfg.join("test_config.properties"), &lines.join("\n"))?;
    println!("config written");
    Ok(0)
}
