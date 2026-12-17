//! Take the original Cocoon APK apart for translation, without changing any bytes.
//!
//! Input: the .apk file (preferred) or a folder it was unpacked into.
//! Output (in <out>):
//!   dex/classesN.dex   the app's bytecode
//!   assets/            the app's assets
//!   resources.ap_      AndroidManifest.xml (binary) + resources.arsc + res/** + assets/**, copied
//!                      zip-to-zip so file names that differ only by case (R8 obfuscates
//!                      resource names to things like res/Ce.xml and res/ce.xml) survive
//!                      on a case-insensitive Windows file system.
//!
//! Exit code 2 if resources referenced by resources.arsc are missing (an unpacked folder on
//! Windows loses one of each case-colliding pair).
use crate::util::{remove_output_dir, resolve};
use crate::zipio::{ZipIn, ZipOut, DEFLATED, STORED};
use std::collections::{BTreeSet, HashMap, HashSet};
use std::io;
use std::path::{Path, PathBuf};

const STORED_EXT: [&str; 13] = [".mp4", ".webm", ".ogg", ".mp3", ".wav", ".png", ".jpg", ".webp", ".arsc", ".m4a", ".aac", ".mid", ".3gp"];

fn method_for(name: &str) -> u16 {
    if STORED_EXT.iter().any(|e| name.ends_with(e)) { STORED } else { DEFLATED }
}

enum Source {
    Apk(ZipIn),
    Dir(PathBuf, Vec<String>),
}

pub fn run(src: &Path, out: &Path) -> io::Result<u8> {
    let src = resolve(src);
    let out = resolve(out);
    let source = if src.is_file() {
        Source::Apk(ZipIn::open(&src)?)
    } else {
        let (files, _) = crate::util::walk(&src)?;
        let names = files
            .iter()
            .map(|p| p.to_string_lossy().replace('\\', "/"))
            .filter(|n| n.split('/').next() != Some("_re"))
            .collect();
        Source::Dir(src.clone(), names)
    };
    remove_output_dir(&out)?;
    std::fs::create_dir_all(out.join("dex"))?;

    let dex_re = regex::Regex::new(r"^classes\d*\.dex$").unwrap();
    let mut rz = ZipOut::create(&out.join("resources.ap_"))?;
    let (mut res_names, mut n_dex, mut n_assets) = (HashSet::new(), 0, 0);
    let mut seen_lower: HashMap<String, String> = HashMap::new();
    let mut arsc: Vec<u8> = Vec::new();

    // (name, index into the APK's entries or None for a folder file)
    let items: Vec<(String, Option<usize>)> = match &source {
        Source::Apk(z) => z.entries.iter().enumerate().filter(|(_, e)| !e.is_dir()).map(|(i, e)| (e.name.clone(), Some(i))).collect(),
        Source::Dir(_, names) => names.iter().map(|n| (n.clone(), None)).collect(),
    };
    let read = |name: &str, i: Option<usize>| -> io::Result<Vec<u8>> {
        match (&source, i) {
            (Source::Apk(z), Some(i)) => z.read(&z.entries[i]),
            (Source::Dir(root, _), _) => std::fs::read(root.join(name)),
            _ => unreachable!(),
        }
    };
    // An APK entry keeps its original compression (copied as is); a folder file gets the
    // compression its type would have in an APK.
    let add = |rz: &mut ZipOut, name: &str, i: Option<usize>, data: Option<&[u8]>| -> io::Result<()> {
        match (&source, i) {
            (Source::Apk(z), Some(i)) => rz.copy(z, &z.entries[i]),
            _ => match data {
                Some(d) => rz.add(name, d, method_for(name)),
                None => rz.add(name, &read(name, i)?, method_for(name)),
            },
        }
    };

    for (name, i) in &items {
        let name = name.as_str();
        if dex_re.is_match(name) {
            std::fs::write(out.join("dex").join(name), read(name, *i)?)?;
            n_dex += 1;
        } else if name.starts_with("assets/") {
            let low = name.to_lowercase();
            if let Some(prev) = seen_lower.get(&low) {
                if prev != name {
                    println!("warning: asset case collision {name} / {prev}");
                }
            }
            seen_lower.insert(low, name.to_string());
            let p = out.join(name);
            if let Some(parent) = p.parent() {
                std::fs::create_dir_all(parent)?;
            }
            let data = read(name, *i)?;
            std::fs::write(&p, &data)?;
            n_assets += 1;
            // The runtime's asset manager reads assets from the resource package, as from an APK.
            add(&mut rz, name, *i, Some(&data))?;
        } else if name == "resources.arsc" {
            arsc = read(name, *i)?;
            rz.add("resources.arsc", &arsc, STORED)?;
        } else if name == "AndroidManifest.xml" || name.starts_with("res/") {
            // Keep each entry's original compression: media must stay STORED so it can be
            // opened as a file descriptor (openRawResourceFd), exactly as from the APK.
            add(&mut rz, name, *i, None)?;
            if name.starts_with("res/") {
                res_names.insert(name.to_string());
            }
        }
    }
    rz.finish()?;

    let res_re = regex::bytes::Regex::new(r"res/[A-Za-z0-9_\-]+(?:/[A-Za-z0-9_\-]+)?\.[a-z0-9.]+").unwrap();
    let wanted: HashSet<String> = res_re.find_iter(&arsc).map(|m| String::from_utf8_lossy(m.as_bytes()).into_owned()).collect();
    let missing: BTreeSet<&String> = wanted.iter().filter(|w| !res_names.contains(*w)).collect();
    println!("dex files: {n_dex}, assets: {n_assets}, res files: {}, referenced by arsc: {}", res_names.len(), wanted.len());
    if !missing.is_empty() {
        let first: Vec<String> = missing.iter().take(5).map(|m| format!("'{m}'")).collect();
        println!("MISSING {} resource files (e.g. [{}]).", missing.len(), first.join(", "));
        println!(
            "This happens when the APK was unpacked on Windows: names differing only by case overwrite \
             each other. Point the build at the original .apk file instead (-Pcocoon.apk=...)."
        );
        return Ok(2);
    }
    Ok(0)
}
