//! Repair R8 "constructor shortcut" sites so the code is valid JVM bytecode.
//!
//! R8 (the app's optimizer) may replace `new T(args)` with
//!
//!     new-instance vX, T
//!     invoke-direct {vX, ...}, S-><init>(D)V      # S = an ancestor of T
//!
//! when T's own constructor did nothing beyond calling S's. ART accepts this, but the
//! JVM requires the constructor called on a fresh `new T` to be T's own, and dex2jar
//! mistranslates it into `new S` (silently changing the object's type).
//!
//! This pass restores the original meaning: it points each such call at T-><init>(D)V
//! and, where T no longer has that constructor, re-creates the trivial one R8 removed
//! (calling up the chain until S). Nothing else in the code is touched.
//!
//! The output is byte-for-byte what the original Python version (fix_ctor_shortcuts.py)
//! wrote: classes are visited in the same order, so added methods get the same names.
use crate::util::{par_map, remove_output_dir, walk, write_text};
use regex::Regex;
use std::collections::{HashMap, HashSet};
use std::io;
use std::path::{Path, PathBuf};

const MARK: &str = "Ljava/lang/Void;";
const WRITES_NOT: [&str; 14] = [
    "invoke", "if-", "return", "throw", "goto", "packed-switch", "sparse-switch", "fill-array-data", "monitor", "iput", "sput",
    "aput", "filled-new-array", "check-cast",
];
const WRITES_NOT_NOP: &str = "nop";

struct Class {
    ty: String,
    path: PathBuf,
    sup: Option<String>,
    text: String,
    dirty: bool,
}

struct Fixer {
    classes: Vec<Class>,
    index: HashMap<String, usize>,
    added: Vec<String>,
    problems: Vec<String>,
    factories: HashMap<(String, String, String), String>,
    factory_count: HashMap<String, usize>,
    invoke_re: Regex,
}

fn none_or(s: &Option<String>) -> &str {
    s.as_deref().unwrap_or("None")
}

/// Every `.method` ... `.end method` of a class: (head start, head end, body start, body end),
/// matching the regex `^\.method ([^\n]*)\n(.*?)^\.end method` (multi-line, dot-all).
fn methods(text: &str) -> Vec<(usize, usize, usize, usize)> {
    let mut out = Vec::new();
    let mut pos = 0;
    loop {
        let start = if pos == 0 && text.starts_with(".method ") {
            0
        } else if pos > 0 && text.as_bytes()[pos - 1] == b'\n' && text[pos..].starts_with(".method ") {
            pos
        } else {
            match text[pos..].find("\n.method ") {
                Some(k) => pos + k + 1,
                None => break,
            }
        };
        let hs = start + ".method ".len();
        let Some(k) = text[hs..].find('\n') else { break };
        let (he, bs) = (hs + k, hs + k + 1);
        let end = if text[bs..].starts_with(".end method") {
            bs
        } else {
            match text[bs..].find("\n.end method") {
                Some(k) => bs + k + 1,
                None => break,
            }
        };
        out.push((hs, he, bs, end));
        pos = end + ".end method".len();
    }
    out
}

fn ctor_body<'a>(text: &'a str, desc: &str) -> Option<&'a str> {
    let want = format!("<init>({desc})V");
    methods(text)
        .into_iter()
        .find(|&(hs, he, _, _)| text[hs..he].split_whitespace().last() == Some(want.as_str()))
        .map(|(_, _, bs, be)| &text[bs..be])
}

fn arg_words(desc: &str) -> usize {
    let b = desc.as_bytes();
    let (mut n, mut i) = (0, 0);
    let after_semi = |i: usize| desc[i..].find(';').map(|k| i + k + 1).unwrap_or(b.len());
    while i < b.len() {
        match b[i] {
            b'J' | b'D' => { n += 2; i += 1; }
            b'L' => { n += 1; i = after_semi(i); }
            b'[' => {
                while i < b.len() && b[i] == b'[' { i += 1; }
                if i < b.len() && b[i] == b'L' { i = after_semi(i); } else { i += 1; }
                n += 1;
            }
            _ => { n += 1; i += 1; }
        }
    }
    n
}

fn split_desc(desc: &str) -> Vec<&str> {
    let b = desc.as_bytes();
    let (mut out, mut i) = (Vec::new(), 0);
    while i < b.len() {
        let mut j = i;
        while j < b.len() && b[j] == b'[' { j += 1; }
        j = if j < b.len() && b[j] == b'L' { desc[j..].find(';').map(|k| j + k + 1).unwrap_or(b.len()) } else { j + 1 };
        let j = j.min(b.len());
        out.push(&desc[i..j]);
        i = j;
    }
    out
}

fn first_reg(regs: &str) -> String {
    let regs = regs.trim();
    if regs.contains("..") { regs.split("..").next().unwrap().trim().to_string() } else { regs.split(',').next().unwrap().trim().to_string() }
}

fn indent_of(line: &str) -> &str {
    &line[..line.len() - line.trim_start().len()]
}

fn is_word(c: char) -> bool {
    c.is_alphanumeric() || c == '_'
}

/// `re.search(r'\b' + re.escape(w) + r'\b', hay)` for a register name such as v12.
fn has_word(hay: &str, w: &str) -> bool {
    let mut from = 0;
    while let Some(k) = hay[from..].find(w) {
        let i = from + k;
        let j = i + w.len();
        let before = hay[..i].chars().next_back().map_or(true, |c| !is_word(c));
        let after = hay[j..].chars().next().map_or(true, |c| !is_word(c));
        if before && after {
            return true;
        }
        from = i + hay[i..].chars().next().map_or(1, char::len_utf8);
    }
    false
}

impl Fixer {
    fn ancestors(&self, t: &str) -> Vec<String> {
        let mut out = Vec::new();
        let mut t = t.to_string();
        while let Some(&i) = self.index.get(&t) {
            match &self.classes[i].sup {
                Some(s) => {
                    t = s.clone();
                    out.push(t.clone());
                }
                None => break,
            }
        }
        out
    }

    fn trivial_call_target(&self, body: &str) -> Option<String> {
        const SKIP: [&str; 10] = [".registers", ".locals", ".line", ".param", ".end param", ".prologue", ":", "#", ".annotation", ".end annotation"];
        let code: Vec<&str> = body.split('\n').map(str::trim).filter(|l| !l.is_empty() && !SKIP.iter().any(|s| l.starts_with(s))).collect();
        if code.len() == 2 && code[1] == "return-void" && code[0].starts_with("invoke-direct") {
            return self.invoke_re.captures(code[0]).map(|c| c[2].to_string());
        }
        None
    }

    /// Make sure t-><init>(desc)V exists and has the effect of target-><init>(desc)V.
    fn ensure_ctor(&mut self, t: &str, desc: &str, target: &str) -> bool {
        let i = self.index[t];
        if let Some(body) = ctor_body(&self.classes[i].text, desc) {
            return self.trivial_call_target(body).is_some();
        }
        let parent = self.classes[i].sup.clone();
        if parent.as_deref() != Some(target) {
            match parent.as_deref() {
                Some(p) if self.index.contains_key(p) => {
                    if !self.ensure_ctor(p, desc, target) {
                        return false;
                    }
                }
                _ => {
                    self.problems.push(format!("{t}: chain to {target} leaves app classes at {}", none_or(&parent)));
                    return false;
                }
            }
        }
        let n = 1 + arg_words(desc);
        let m = format!(
            "\n.method public synthetic constructor <init>({desc})V\n    .registers {n}\n    \
             # re-created by fix_ctor_shortcuts (trivial constructor removed by R8)\n    \
             invoke-direct/range {{p0 .. p{}}}, {}-><init>({desc})V\n    return-void\n.end method\n",
            n - 1,
            none_or(&parent)
        );
        let c = &mut self.classes[i];
        c.text.push_str(&m);
        c.dirty = true;
        self.added.push(format!("{t}-><init>({desc})V"));
        true
    }

    /// t-><init>(desc, Void)V whose only effect is target-><init>(desc)V (used when t
    /// already owns a different <init>(desc)V, e.g. after R8 class merging).
    fn ensure_marker_ctor(&mut self, t: &str, desc: &str, target: &str) -> bool {
        let i = self.index[t];
        if ctor_body(&self.classes[i].text, &format!("{desc}{MARK}")).is_some() {
            return true;
        }
        let parent = self.classes[i].sup.clone();
        let n = 1 + arg_words(desc) + 1;
        let call = if parent.as_deref() == Some(target) {
            format!("invoke-direct/range {{p0 .. p{}}}, {target}-><init>({desc})V", n - 2)
        } else {
            let ok = match parent.as_deref() {
                Some(p) if self.index.contains_key(p) => self.ensure_marker_ctor(p, desc, target),
                _ => false,
            };
            if !ok {
                self.problems.push(format!("{t}: marker chain to {target} failed at {}", none_or(&parent)));
                return false;
            }
            format!("invoke-direct/range {{p0 .. p{}}}, {}-><init>({desc}{MARK})V", n - 1, none_or(&parent))
        };
        let m = format!(
            "\n.method public synthetic constructor <init>({desc}{MARK})V\n    .registers {n}\n    \
             # re-created by fix_ctor_shortcuts (marker form)\n    {call}\n    return-void\n.end method\n"
        );
        let c = &mut self.classes[i];
        c.text.push_str(&m);
        c.dirty = true;
        self.added.push(format!("{t}-><init>({desc}{MARK})V"));
        true
    }

    fn ensure_factory(&mut self, t: &str, desc: &str, target: &str) -> Option<String> {
        let key = (t.to_string(), desc.to_string(), target.to_string());
        if let Some(name) = self.factories.get(&key) {
            return Some(name.clone());
        }
        if !self.ensure_marker_ctor(t, desc, target) {
            return None;
        }
        let count = self.factory_count.entry(t.to_string()).or_insert(0);
        let name = format!("cocoon$shortcutNew${count}");
        *count += 1;
        let k = arg_words(desc);
        let locals = 1 + k + 1;
        let (mut lines, mut dst, mut src) = (Vec::new(), 1, locals);
        for a in split_desc(desc) {
            let w = if a == "J" || a == "D" { 2 } else { 1 };
            let op = if w == 2 { "move-wide/from16" } else if a.starts_with('L') || a.starts_with('[') { "move-object/from16" } else { "move/from16" };
            lines.push(format!("    {op} v{dst}, v{src}"));
            dst += w;
            src += w;
        }
        let mut body = format!(
            "\n.method public static synthetic {name}({desc}){t}\n    .registers {}\n    \
             # factory for an R8 constructor shortcut (fix_ctor_shortcuts)\n    new-instance v0, {t}\n",
            locals + k
        );
        body += &lines.join("\n");
        if !lines.is_empty() {
            body.push('\n');
        }
        body += &if locals - 1 < 16 { format!("    const/4 v{}, 0x0\n", locals - 1) } else { format!("    const/16 v{}, 0x0\n", locals - 1) };
        body += &format!("    invoke-direct/range {{v0 .. v{}}}, {t}-><init>({desc}{MARK})V\n    return-object v0\n.end method\n", locals - 1);
        let i = self.index[t];
        self.classes[i].text.push_str(&body);
        self.classes[i].dirty = true;
        self.factories.insert(key, name.clone());
        Some(name)
    }
}

pub fn run(src: &Path, dst: &Path) -> io::Result<u8> {
    let class_re = Regex::new(r"(?m)^\.class .*?(L[^;]+;)\s*$").unwrap();
    let super_re = Regex::new(r"(?m)^\.super (L[^;]+;)\s*$").unwrap();
    let insn_re = Regex::new(r"^\s+([a-z][a-z0-9\-/]*)\s*(.*)$").unwrap();
    let invoke_re = Regex::new(r"\{([^}]*)\},\s*(L[^;]+;)->(<init>)\(([^)]*)\)V").unwrap();
    let registers_re = Regex::new(r"\.registers (\d+)").unwrap();

    let clock = std::time::Instant::now();
    let lap = |what: &str| if std::env::var_os("COCOON_TOOLS_TIMING").is_some() { eprintln!("[{:>6} ms] {what}", clock.elapsed().as_millis()) };
    // Read every .smali file (in parallel), in the order Python's os.walk visits them.
    let (files, dirs) = walk(src)?;
    let parsed = par_map(files.len(), |i| -> io::Result<(Vec<u8>, Option<(String, Option<String>, String)>)> {
        let bytes = std::fs::read(src.join(&files[i]))?;
        if files[i].extension().and_then(|e| e.to_str()) != Some("smali") {
            return Ok((bytes, None));
        }
        let text = String::from_utf8(bytes.clone()).map_err(|e| io::Error::new(io::ErrorKind::InvalidData, format!("{}: {e}", files[i].display())))?;
        // Python's text mode: \r\n and lone \r both read as \n.
        let text = if text.contains('\r') { text.replace("\r\n", "\n").replace('\r', "\n") } else { text };
        let class = class_re.captures(&text).map(|c| {
            let ty = c[1].to_string();
            let sup = super_re.captures(&text).map(|s| s[1].to_string());
            (ty, sup, text.clone())
        });
        Ok((bytes, class))
    })?;
    let (original, parsed): (Vec<Vec<u8>>, Vec<_>) = parsed.into_iter().unzip();

    lap("read");
    let mut fx = Fixer {
        classes: Vec::new(),
        index: HashMap::new(),
        added: Vec::new(),
        problems: Vec::new(),
        factories: HashMap::new(),
        factory_count: HashMap::new(),
        invoke_re: invoke_re.clone(),
    };
    for (i, p) in parsed.into_iter().enumerate() {
        if let Some((ty, sup, text)) = p {
            let c = Class { ty: ty.clone(), path: files[i].clone(), sup, text, dirty: false };
            match fx.index.get(&ty) {
                Some(&k) => fx.classes[k] = c, // a later file with the same class wins, in the first one's place
                None => {
                    fx.index.insert(ty, fx.classes.len());
                    fx.classes.push(c);
                }
            }
        }
    }

    lap("index");
    let (mut sites, mut fsites, mut skipsites) = (0usize, 0usize, 0usize);
    for ci in 0..fx.classes.len() {
        let t = fx.classes[ci].ty.clone();
        let sup_t = fx.classes[ci].sup.clone();
        let text = fx.classes[ci].text.clone();
        let mut new_parts: Vec<String> = Vec::new();
        let mut last = 0;
        for (hs, he, bs, be) in methods(&text) {
            let head = &text[hs..he];
            let body = &text[bs..be];
            let mut regtype: HashMap<String, String> = HashMap::new();
            let mut newidx: HashMap<String, usize> = HashMap::new();
            let is_ctor = format!(" {head}").contains(" constructor <init>(");
            let mut need_extra: Vec<usize> = Vec::new();
            let mut this_alias: HashSet<String> = if is_ctor { HashSet::from(["p0".to_string()]) } else { HashSet::new() };
            let mut out_lines: Vec<String> = Vec::new();
            let mut changed = false;
            for raw in body.split('\n') {
                let mut line = raw.to_string();
                if let Some(im) = insn_re.captures(raw) {
                    let (op, rest) = (&im[1], &im[2]);
                    if op == "new-instance" {
                        if let Some((r, ty)) = rest.split_once(',') {
                            regtype.insert(r.trim().to_string(), ty.trim().to_string());
                            newidx.insert(r.trim().to_string(), out_lines.len());
                        }
                    } else if op.starts_with("invoke-direct") {
                        if let Some(inv) = invoke_re.captures(rest) {
                            let regs = inv[1].to_string();
                            let owner = inv[2].to_string();
                            let desc = inv[4].to_string();
                            let r = first_reg(&regs);
                            let nt = regtype.get(&r).cloned();
                            let shortcut = nt.as_ref().is_some_and(|nt| *nt != owner && fx.index.contains_key(nt) && fx.ancestors(nt).contains(&owner));
                            if shortcut {
                                let nt = nt.unwrap();
                                if fx.ensure_ctor(&nt, &desc, &owner) {
                                    line = line.replace(&format!("{owner}-><init>({desc})V"), &format!("{nt}-><init>({desc})V"));
                                    changed = true;
                                    sites += 1;
                                } else {
                                    let fac = fx.ensure_factory(&nt, &desc, &owner);
                                    let ni = newidx.get(&r).copied();
                                    let used = ni.is_some_and(|ni| out_lines[ni + 1..].iter().any(|l| has_word(l, &r)));
                                    match (fac, ni) {
                                        (Some(fac), Some(ni)) if !used => {
                                            let call = if regs.contains("..") {
                                                let mut parts = regs.split("..").map(str::trim);
                                                let (a0, a1) = (parts.next().unwrap(), parts.next().unwrap_or(""));
                                                let pre = &a0[..1];
                                                let n0: i64 = a0[1..].parse::<i64>().unwrap_or(0) + 1;
                                                let rest_regs = if n0 <= a1.get(1..).and_then(|s| s.parse::<i64>().ok()).unwrap_or(-1) {
                                                    format!("{pre}{n0} .. {a1}")
                                                } else {
                                                    String::new()
                                                };
                                                format!("invoke-static/range {{{rest_regs}}}, {nt}->{fac}({desc}){nt}")
                                            } else {
                                                let rr: Vec<&str> = regs.split(',').map(str::trim).skip(1).collect();
                                                format!("invoke-static {{{}}}, {nt}->{fac}({desc}){nt}", rr.join(", "))
                                            };
                                            let indent = indent_of(&line).to_string();
                                            out_lines[ni] = format!("{indent}# new-instance moved into factory: {}", out_lines[ni].trim());
                                            line = format!("{indent}{call}\n\n{indent}move-result-object {r}");
                                            changed = true;
                                            sites += 1;
                                            fsites += 1;
                                        }
                                        _ => fx.problems.push(format!("UNREPAIRED site in {t}: new {nt} / {owner}-><init>({desc})")),
                                    }
                                }
                            } else if is_ctor
                                && this_alias.contains(&r)
                                && nt.is_none()
                                && owner != t
                                && Some(owner.as_str()) != sup_t.as_deref()
                                && fx.ancestors(&t).contains(&owner)
                            {
                                // this-call skipping trivial intermediate constructors
                                let parent = sup_t.clone().unwrap();
                                if fx.ensure_ctor(&parent, &desc, &owner) {
                                    line = line.replace(&format!("{owner}-><init>({desc})V"), &format!("{parent}-><init>({desc})V"));
                                    changed = true;
                                    sites += 1;
                                    skipsites += 1;
                                } else if fx.ensure_marker_ctor(&parent, &desc, &owner) {
                                    // parent's own <init>(desc) does more; call its marker form with a null marker.
                                    let regs = regs.trim();
                                    if regs.contains("..") || regs.matches(',').count() + 1 + 1 > 5 {
                                        fx.problems.push(format!("UNREPAIRED super-skip (range) in {t}"));
                                    } else {
                                        let rr: Vec<&str> = regs.split(',').map(str::trim).collect();
                                        need_extra.push(rr.len() + 1);
                                        let base = "__CTORTMP__";
                                        let indent = indent_of(&line).to_string();
                                        let mut moves: Vec<String> = rr
                                            .iter()
                                            .enumerate()
                                            .map(|(i, a)| {
                                                if i == 0 { format!("{indent}move-object/16 {base}{i}, {a}") } else { format!("{indent}MOVE_ARG {base}{i}, {a}") }
                                            })
                                            .collect();
                                        moves.push(format!("{indent}const/4 {base}{}, 0x0", rr.len()));
                                        line = moves.join("\n")
                                            + &format!("\n{indent}invoke-direct/range {{{base}0 .. {base}{}}}, {parent}-><init>({desc}{MARK})V", rr.len());
                                        changed = true;
                                        sites += 1;
                                        skipsites += 1;
                                    }
                                } else {
                                    fx.problems.push(format!("UNREPAIRED super-skip in {t}: {owner}-><init>({desc})"));
                                }
                            }
                            regtype.remove(&r);
                        }
                    } else if op == "move-object" || op == "move-object/from16" || op == "move-object/16" {
                        let parts: Vec<&str> = rest.split(',').map(str::trim).collect();
                        if let [a, b] = parts[..] {
                            if this_alias.contains(b) { this_alias.insert(a.to_string()); } else { this_alias.remove(a); }
                            match regtype.get(b).cloned() {
                                Some(ty) => { regtype.insert(a.to_string(), ty); }
                                None => { regtype.remove(a); }
                            }
                        }
                    } else if !WRITES_NOT.iter().any(|w| op.starts_with(w)) && !op.starts_with(WRITES_NOT_NOP) && !rest.is_empty() {
                        let d = rest.split(',').next().unwrap().trim();
                        regtype.remove(d);
                        this_alias.remove(d);
                    }
                }
                out_lines.push(line);
            }
            if changed && !need_extra.is_empty() {
                let body2 = out_lines.join("\n");
                match registers_re.captures(&body2) {
                    Some(rm) if !body2.contains("MOVE_ARG") => {
                        let regs_n: i64 = rm[1].parse().unwrap_or(0);
                        let sig = head.split("<init>(").nth(1).unwrap_or("").split(')').next().unwrap_or("");
                        let params = 1 + arg_words(sig) as i64;
                        let locals = regs_n - params;
                        let extra = *need_extra.iter().max().unwrap() as i64;
                        let mut b2 = body2.replacen(&format!(".registers {regs_n}"), &format!(".registers {}", regs_n + extra), 1);
                        for i in 0..extra {
                            b2 = b2.replace(&format!("__CTORTMP__{i}"), &format!("v{}", locals + i));
                        }
                        out_lines = b2.split('\n').map(String::from).collect();
                    }
                    _ => fx.problems.push(format!("UNREPAIRED marker temp alloc in {t}")),
                }
            }
            if changed {
                new_parts.push(text[last..bs].to_string());
                new_parts.push(out_lines.join("\n"));
                last = be;
            }
        }
        if !new_parts.is_empty() {
            new_parts.push(text[last..].to_string());
            // keep any ctor methods appended to this same class during the scan
            let appended = fx.classes[ci].text[text.len()..].to_string();
            fx.classes[ci].text = new_parts.concat() + &appended;
            fx.classes[ci].dirty = true;
        }
    }

    lap("repair");
    // Output: a copy of the input tree, with the changed classes rewritten.
    remove_output_dir(dst)?;
    std::fs::create_dir_all(dst)?;
    for d in &dirs {
        std::fs::create_dir_all(dst.join(d))?;
    }
    let rewritten: HashMap<&Path, &str> = fx.classes.iter().filter(|c| c.dirty).map(|c| (c.path.as_path(), c.text.as_str())).collect();
    par_map(files.len(), |i| -> io::Result<()> {
        let f = &files[i];
        match rewritten.get(f.as_path()) {
            Some(text) => write_text(&dst.join(f), text),
            // Unchanged: a hard link to the input file (no data written, so it is quick even for
            // 25,000 files). Safe because this step deletes the whole output folder first and is
            // the only one writing into it. Other drive or file system: write the bytes instead.
            None => std::fs::hard_link(src.join(f), dst.join(f)).or_else(|_| std::fs::write(dst.join(f), &original[i])),
        }
    })?;

    lap("write");
    println!("constructor shortcut sites repaired: {sites}");
    println!("constructors re-created: {}", fx.added.len());
    println!("factory sites: {fsites}");
    println!("super-skip sites: {skipsites}");
    let problems: Vec<&String> = fx.problems.iter().filter(|p| !p.contains("non-trivial")).collect();
    println!("problems: {}", problems.len());
    for p in problems.iter().take(50) {
        println!("  {p}");
    }
    let mut report = vec!["# re-created".to_string()];
    report.extend(fx.added.iter().cloned());
    report.push("# problems".to_string());
    report.extend(problems.into_iter().cloned());
    write_text(&dst.join("ctor_fix_report.txt"), &report.join("\n"))?;
    Ok(0)
}
