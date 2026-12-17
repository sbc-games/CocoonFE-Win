//! Just enough ZIP for APKs and jars: read any entry (stored or deflated, zip64 archives
//! included), write a new archive, and copy an entry's compressed bytes from one archive to
//! another without recompressing it.
use flate2::{read::DeflateDecoder, write::DeflateEncoder, Compression};
use std::fs::File;
use std::io::{self, BufWriter, Read, Write};
use std::path::Path;

pub const STORED: u16 = 0;
pub const DEFLATED: u16 = 8;

pub struct Entry {
    pub name: String,
    pub method: u16,
    pub crc: u32,
    pub csize: u64,
    pub size: u64,
    data_start: usize,
}

impl Entry {
    pub fn is_dir(&self) -> bool {
        self.name.ends_with('/')
    }
}

pub struct ZipIn {
    data: Vec<u8>,
    pub entries: Vec<Entry>,
}

fn bad(what: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, format!("not a valid zip file: {what}"))
}
fn get<const N: usize>(d: &[u8], at: usize) -> io::Result<[u8; N]> {
    d.get(at..at + N).and_then(|s| s.try_into().ok()).ok_or_else(|| bad("truncated"))
}
fn u16at(d: &[u8], at: usize) -> io::Result<u16> { Ok(u16::from_le_bytes(get(d, at)?)) }
fn u32at(d: &[u8], at: usize) -> io::Result<u32> { Ok(u32::from_le_bytes(get(d, at)?)) }
fn u64at(d: &[u8], at: usize) -> io::Result<u64> { Ok(u64::from_le_bytes(get(d, at)?)) }

impl ZipIn {
    pub fn open(path: &Path) -> io::Result<ZipIn> {
        let data = std::fs::read(path)?;
        if data.len() < 22 {
            return Err(bad("too short"));
        }
        let lowest = data.len().saturating_sub(22 + 0xFFFF);
        let eocd = (lowest..=data.len() - 22)
            .rev()
            .find(|&i| data[i..i + 4] == [0x50, 0x4B, 0x05, 0x06])
            .ok_or_else(|| bad("no end of central directory"))?;
        let mut count = u16at(&data, eocd + 10)? as u64;
        let mut cd = u32at(&data, eocd + 16)? as u64;
        if (count == 0xFFFF || cd == 0xFFFF_FFFF) && eocd >= 20 && u32at(&data, eocd - 20)? == 0x0706_4B50 {
            let z = u64at(&data, eocd - 20 + 8)? as usize;
            if u32at(&data, z)? != 0x0606_4B50 {
                return Err(bad("zip64 record"));
            }
            count = u64at(&data, z + 32)?;
            cd = u64at(&data, z + 48)?;
        }
        let mut entries = Vec::with_capacity(count as usize);
        let mut p = cd as usize;
        for _ in 0..count {
            if u32at(&data, p)? != 0x0201_4B50 {
                return Err(bad("central directory entry"));
            }
            let flags = u16at(&data, p + 8)?;
            let method = u16at(&data, p + 10)?;
            let crc = u32at(&data, p + 16)?;
            let mut csize = u32at(&data, p + 20)? as u64;
            let mut size = u32at(&data, p + 24)? as u64;
            let nlen = u16at(&data, p + 28)? as usize;
            let elen = u16at(&data, p + 30)? as usize;
            let clen = u16at(&data, p + 32)? as usize;
            let mut local = u32at(&data, p + 42)? as u64;
            let raw_name = data.get(p + 46..p + 46 + nlen).ok_or_else(|| bad("name"))?;
            let name = if flags & 0x800 != 0 || raw_name.is_ascii() {
                String::from_utf8_lossy(raw_name).into_owned()
            } else {
                raw_name.iter().map(|&b| cp437(b)).collect()
            };
            // zip64 sizes/offset live in extra field 0x0001, in this order, only where 0xFFFFFFFF.
            let mut x = p + 46 + nlen;
            let xend = x + elen;
            while x + 4 <= xend {
                let (id, len) = (u16at(&data, x)?, u16at(&data, x + 2)? as usize);
                if id == 1 {
                    let mut q = x + 4;
                    for v in [&mut size, &mut csize, &mut local] {
                        if *v == 0xFFFF_FFFF {
                            *v = u64at(&data, q)?;
                            q += 8;
                        }
                    }
                }
                x += 4 + len;
            }
            let l = local as usize;
            if u32at(&data, l)? != 0x0403_4B50 {
                return Err(bad("local header"));
            }
            let data_start = l + 30 + u16at(&data, l + 26)? as usize + u16at(&data, l + 28)? as usize;
            if data_start as u64 + csize > data.len() as u64 {
                return Err(bad("entry data"));
            }
            entries.push(Entry { name, method, crc, csize, size, data_start });
            p += 46 + nlen + elen + clen;
        }
        Ok(ZipIn { data, entries })
    }

    /// The entry's bytes as stored in the archive (still compressed).
    pub fn raw(&self, e: &Entry) -> &[u8] {
        &self.data[e.data_start..e.data_start + e.csize as usize]
    }

    /// The entry's contents, checked against its CRC like Python's zipfile does.
    pub fn read(&self, e: &Entry) -> io::Result<Vec<u8>> {
        let out = match e.method {
            STORED => self.raw(e).to_vec(),
            DEFLATED => {
                let mut v = Vec::with_capacity(e.size as usize);
                DeflateDecoder::new(self.raw(e)).read_to_end(&mut v)?;
                v
            }
            m => return Err(io::Error::other(format!("{}: unsupported compression method {m}", e.name))),
        };
        if out.len() as u64 != e.size || crc32fast::hash(&out) != e.crc {
            return Err(bad(&format!("{} is damaged (size or CRC mismatch)", e.name)));
        }
        Ok(out)
    }
}

/// Code page 437, the zip default for names without the UTF-8 flag (as Python decodes them).
fn cp437(b: u8) -> char {
    const HIGH: &str = "ÇüéâäàåçêëèïîìÄÅÉæÆôöòûùÿÖÜ¢£¥₧ƒáíóúñÑªº¿⌐¬½¼¡«»░▒▓│┤╡╢╖╕╣║╗╝╜╛┐└┴┬├─┼╞╟╚╔╩╦╠═╬╧╨╤╥╙╘╒╓╫╪┘┌█▄▌▐▀αßΓπΣσµτΦΘΩδ∞φε∩≡±≥≤⌠⌡÷≈°∙·√ⁿ²■\u{a0}";
    if b < 0x80 { b as char } else { HIGH.chars().nth((b - 0x80) as usize).unwrap_or('?') }
}

pub struct ZipOut {
    w: BufWriter<File>,
    pos: u64,
    central: Vec<u8>,
    count: usize,
}

impl ZipOut {
    pub fn create(path: &Path) -> io::Result<ZipOut> {
        Ok(ZipOut { w: BufWriter::with_capacity(1 << 20, File::create(path)?), pos: 0, central: Vec::new(), count: 0 })
    }

    /// Adds an entry from bytes that are already in their final (stored or deflated) form.
    pub fn add_raw(&mut self, name: &str, method: u16, crc: u32, csize: u64, size: u64, data: &[u8]) -> io::Result<()> {
        if csize >= 0xFFFF_FFFF || size >= 0xFFFF_FFFF || self.pos >= 0xFFFF_FFFF {
            return Err(io::Error::other(format!("{name}: archive too large (over 4 GB)")));
        }
        let flags: u16 = if name.is_ascii() { 0 } else { 0x800 };
        let n = name.as_bytes();
        // Fixed date (1980-01-01), as Python's ZipInfo(name) uses: the same input gives the same file.
        let common = |v: &mut Vec<u8>| {
            v.extend_from_slice(&20u16.to_le_bytes());
            v.extend_from_slice(&flags.to_le_bytes());
            v.extend_from_slice(&method.to_le_bytes());
            v.extend_from_slice(&0u16.to_le_bytes());
            v.extend_from_slice(&0x21u16.to_le_bytes());
            v.extend_from_slice(&crc.to_le_bytes());
            v.extend_from_slice(&(csize as u32).to_le_bytes());
            v.extend_from_slice(&(size as u32).to_le_bytes());
            v.extend_from_slice(&(n.len() as u16).to_le_bytes());
            v.extend_from_slice(&0u16.to_le_bytes());
        };
        let mut local = Vec::with_capacity(30 + n.len());
        local.extend_from_slice(&0x0403_4B50u32.to_le_bytes());
        common(&mut local);
        local.extend_from_slice(n);

        self.central.extend_from_slice(&0x0201_4B50u32.to_le_bytes());
        self.central.extend_from_slice(&20u16.to_le_bytes()); // made by: MS-DOS / FAT, zip 2.0
        common(&mut self.central);
        self.central.extend_from_slice(&[0; 8]); // comment length, disk, internal and external attributes
        self.central.extend_from_slice(&[0; 2]);
        self.central.extend_from_slice(&(self.pos as u32).to_le_bytes());
        self.central.extend_from_slice(n);

        self.w.write_all(&local)?;
        self.w.write_all(data)?;
        self.pos += (local.len() + data.len()) as u64;
        self.count += 1;
        Ok(())
    }

    /// Adds an entry from its contents, compressing it if `method` is DEFLATED.
    pub fn add(&mut self, name: &str, data: &[u8], method: u16) -> io::Result<()> {
        let crc = crc32fast::hash(data);
        if method == DEFLATED {
            let mut enc = DeflateEncoder::new(Vec::with_capacity(data.len() / 2), Compression::default());
            enc.write_all(data)?;
            let c = enc.finish()?;
            self.add_raw(name, DEFLATED, crc, c.len() as u64, data.len() as u64, &c)
        } else {
            self.add_raw(name, STORED, crc, data.len() as u64, data.len() as u64, data)
        }
    }

    /// Copies an entry of another archive as it is (no decompress/recompress).
    pub fn copy(&mut self, from: &ZipIn, e: &Entry) -> io::Result<()> {
        self.add_raw(&e.name, e.method, e.crc, e.csize, e.size, from.raw(e))
    }

    pub fn finish(mut self) -> io::Result<()> {
        if self.count > 0xFFFF || self.pos + self.central.len() as u64 >= 0xFFFF_FFFF {
            return Err(io::Error::other("archive too large (over 65535 entries or 4 GB)"));
        }
        self.w.write_all(&self.central)?;
        let mut end = Vec::with_capacity(22);
        end.extend_from_slice(&0x0605_4B50u32.to_le_bytes());
        end.extend_from_slice(&[0; 4]);
        end.extend_from_slice(&(self.count as u16).to_le_bytes());
        end.extend_from_slice(&(self.count as u16).to_le_bytes());
        end.extend_from_slice(&(self.central.len() as u32).to_le_bytes());
        end.extend_from_slice(&(self.pos as u32).to_le_bytes());
        end.extend_from_slice(&0u16.to_le_bytes());
        self.w.write_all(&end)?;
        self.w.flush()
    }
}
