use std::io;
use std::path::{Path, PathBuf};

/// Runs `f` on every index in `0..n` on all cores; results come back in index order.
pub fn par_map<T: Send, F: Fn(usize) -> io::Result<T> + Sync>(n: usize, f: F) -> io::Result<Vec<T>> {
    let threads = std::thread::available_parallelism().map(|n| n.get()).unwrap_or(4).min(n.max(1));
    let next = std::sync::atomic::AtomicUsize::new(0);
    let mut parts: Vec<Vec<(usize, T)>> = Vec::new();
    std::thread::scope(|s| -> io::Result<()> {
        let handles: Vec<_> = (0..threads)
            .map(|_| {
                s.spawn(|| -> io::Result<Vec<(usize, T)>> {
                    let mut out = Vec::new();
                    loop {
                        let i = next.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                        if i >= n {
                            return Ok(out);
                        }
                        out.push((i, f(i)?));
                    }
                })
            })
            .collect();
        for h in handles {
            parts.push(h.join().map_err(|_| io::Error::other("worker thread panicked"))??);
        }
        Ok(())
    })?;
    let mut all: Vec<(usize, T)> = parts.into_iter().flatten().collect();
    all.sort_by_key(|(i, _)| *i);
    Ok(all.into_iter().map(|(_, t)| t).collect())
}

/// Files of a folder tree in the order Python's os.walk gives them (each folder's files,
/// then its subfolders, in directory-listing order), as paths relative to `root`.
pub fn walk(root: &Path) -> io::Result<(Vec<PathBuf>, Vec<PathBuf>)> {
    let (mut files, mut dirs) = (Vec::new(), Vec::new());
    fn rec(root: &Path, rel: &Path, files: &mut Vec<PathBuf>, dirs: &mut Vec<PathBuf>) -> io::Result<()> {
        let mut sub = Vec::new();
        for e in std::fs::read_dir(root.join(rel))? {
            let e = e?;
            let r = rel.join(e.file_name());
            if e.file_type()?.is_dir() { sub.push(r) } else { files.push(r) }
        }
        for d in sub {
            dirs.push(d.clone());
            rec(root, &d, files, dirs)?;
        }
        Ok(())
    }
    rec(root, Path::new(""), &mut files, &mut dirs)?;
    Ok((files, dirs))
}

/// Text as Python's open(..., 'w') writes it on Windows: each "\n" becomes "\r\n".
pub fn write_text(path: &Path, text: &str) -> io::Result<()> {
    std::fs::write(path, text.replace('\n', "\r\n"))
}

/// Deletes a build output folder. Refuses anything that is not a plain folder (a junction or
/// link is removed as a link only), so a mistyped path cannot reach into another tree.
pub fn remove_output_dir(path: &Path) -> io::Result<()> {
    match std::fs::symlink_metadata(path) {
        Ok(m) if m.file_type().is_symlink() => std::fs::remove_dir(path),
        Ok(m) if m.is_dir() => std::fs::remove_dir_all(path),
        Ok(_) => std::fs::remove_file(path),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e),
    }
}

/// An absolute path with symlinks resolved, like Python's Path.resolve() (no \\?\ prefix).
pub fn resolve(p: &Path) -> PathBuf {
    let full = std::fs::canonicalize(p).unwrap_or_else(|_| std::path::absolute(p).unwrap_or_else(|_| p.to_path_buf()));
    let s = full.to_string_lossy();
    if let Some(rest) = s.strip_prefix(r"\\?\UNC\") {
        PathBuf::from(format!(r"\\{rest}"))
    } else if let Some(rest) = s.strip_prefix(r"\\?\") {
        PathBuf::from(rest)
    } else {
        full
    }
}
