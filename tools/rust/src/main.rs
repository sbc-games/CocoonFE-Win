//! cocoon-tools: the build's own helper steps (they were Python scripts before).
//!
//!   cocoon-tools extract-apk <apk or unpacked folder> <out>
//!   cocoon-tools fix-ctors <smali_in_root> <smali_out_root>
//!   cocoon-tools package-inputs <translated_dir>
//!
//! See each module for what the step does.
mod extract;
mod fixctor;
mod package;
mod util;
mod zipio;

use std::path::Path;
use std::process::ExitCode;

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().collect();
    let usage = "usage: cocoon-tools extract-apk <apk> <out> | fix-ctors <smali_in> <smali_out> | package-inputs <translated_dir>";
    let result = match (args.get(1).map(String::as_str), args.len()) {
        (Some("extract-apk"), 4) => extract::run(Path::new(&args[2]), Path::new(&args[3])),
        (Some("fix-ctors"), 4) => fixctor::run(Path::new(&args[2]), Path::new(&args[3])),
        (Some("package-inputs"), 3) => package::run(Path::new(&args[2])),
        _ => {
            eprintln!("{usage}");
            return ExitCode::from(64);
        }
    };
    match result {
        Ok(code) => ExitCode::from(code),
        Err(e) => {
            eprintln!("error: {e}");
            ExitCode::FAILURE
        }
    }
}
